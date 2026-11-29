package com.samdori93.yeoksadam.core.data.repository

import com.samdori93.yeoksadam.core.common.error.AppError
import com.samdori93.yeoksadam.core.common.result.Result
import com.samdori93.yeoksadam.core.backend.BackendRagChat
import com.samdori93.yeoksadam.core.database.dao.ChatDao
import com.samdori93.yeoksadam.core.database.entity.ChatMessageEntity
import com.samdori93.yeoksadam.core.domain.model.ChatMessage
import com.samdori93.yeoksadam.core.domain.model.ChatMode
import com.samdori93.yeoksadam.core.domain.model.Citation
import com.samdori93.yeoksadam.core.domain.model.Discovery
import com.samdori93.yeoksadam.core.domain.model.DiscoveryType
import com.samdori93.yeoksadam.core.domain.model.Figure
import com.samdori93.yeoksadam.core.domain.model.Role
import com.samdori93.yeoksadam.core.domain.repository.AccountRepository
import com.samdori93.yeoksadam.core.domain.repository.CatalogRepository
import com.samdori93.yeoksadam.core.domain.repository.ChatRepository
import com.samdori93.yeoksadam.core.domain.repository.DiscoveryRepository
import com.samdori93.yeoksadam.core.domain.repository.SettingsRepository
import com.samdori93.yeoksadam.core.network.worker.ExternalBody
import com.samdori93.yeoksadam.core.network.worker.SharedCacheUpBody
import com.samdori93.yeoksadam.core.network.worker.SharedCitationDto
import com.samdori93.yeoksadam.core.network.worker.TalkBody
import com.samdori93.yeoksadam.core.network.worker.TalkLine
import com.samdori93.yeoksadam.core.network.worker.TtsBody
import com.samdori93.yeoksadam.core.network.worker.WorkerApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import retrofit2.HttpException
import java.io.IOException
import java.net.SocketTimeoutException
import javax.inject.Inject

class ChatRepositoryImpl @Inject constructor(
    private val worker: WorkerApi,
    private val chatDao: ChatDao,
    private val settingsRepository: SettingsRepository,
    private val backendRag: BackendRagChat,
    private val account: AccountRepository,
    private val catalog: CatalogRepository,
    private val discoveries: DiscoveryRepository,
    private val json: Json,
) : ChatRepository {

    @Serializable
    private data class StoredCitation(val source: String, val excerpt: String, val refId: String? = null)

    override fun sendMessage(figureId: String, message: String): Flow<ChatMessage> = flow {
        chatDao.insertMessage(ChatMessageEntity(figureId = figureId, role = Role.USER.name, text = message))
        val settings = settingsRepository.settings.first()
        val isHistory = backendRag.isHistoryQuestion(message)
        val reply = try {
            when (settings.mode) {
                ChatMode.EXTERNAL -> external(settings.externalUrl, figureId, message)
                ChatMode.BACKEND -> {
                    val pastPairs = if (isHistory) {
                        val shared = fetchSharedCache(figureId)
                        val local = buildCachedQaPairs(figureId)
                        shared + local
                    } else {
                        emptyList()
                    }
                    backendRag.ask(figureId, message, cachedHistory = pastPairs)
                }
                else -> {
                    val lines = chatDao.recent(figureId, HISTORY_LIMIT)
                        .map { TalkLine(mine = it.role == Role.USER.name, text = it.text) }
                    val body = TalkBody(figureId = figureId, lines = lines, boundary = true)
                    val r = if (settings.mode == ChatMode.RAG) worker.rag(body) else worker.chat(body)
                    ChatMessage(
                        role = Role.FIGURE,
                        text = r.text.ifBlank { "…" },
                        citations = r.sources.map { Citation(source = it.name, excerpt = it.quote, refId = it.id) },
                    )
                }
            }
        } catch (e: HttpException) {
            systemMessage(serverError(e))
        } catch (e: SocketTimeoutException) {
            systemMessage("답이 너무 늦어요. 잠시 뒤 다시 물어봐 주세요.")
        } catch (e: IOException) {
            systemMessage("네트워크 연결을 확인해 주세요.")
        } catch (e: IllegalStateException) {
            systemMessage(e.message ?: "대답을 받지 못했습니다.")
        }
        if (!reply.system) {
            chatDao.insertMessage(
                ChatMessageEntity(
                    figureId = figureId,
                    role = Role.FIGURE.name,
                    text = reply.text,
                    citationsJson = if (reply.citations.isEmpty()) "" else json.encodeToString(
                        reply.citations.map { StoredCitation(it.source, it.excerpt, it.refId) },
                    ),
                ),
            )
            val figure = catalog.figure(figureId.removePrefix("fig_"))
            account.log(figureId, figure?.name, settings.mode.name, message, reply.text, reply.citations.isNotEmpty(), figure?.died)

            // 의도 분류 모델이 '역사 질문(1)'으로 판정했고 캐시 재사용이 아닌 신규 답변일 때만 전체 공용 캐시에 업로드 (일상 대화 제외)
            val wasCached = reply.citations.any { it.source == "유사 질문 캐시" }
            if (isHistory && !wasCached && settings.mode == ChatMode.BACKEND) {
                runCatching {
                    worker.putSharedCache(
                        SharedCacheUpBody(
                            figureId = figureId.removePrefix("fig_"),
                            question = message,
                            answer = reply.text,
                            citations = reply.citations.map { SharedCitationDto(it.source, it.excerpt, it.refId) },
                        ),
                    )
                }
            }
            // 대화를 나눈 인물은 역사의 전당 도감에 (챗봇 · 음성 · AR 대화 모두)
            figure?.let { runCatching { recordMet(it) } }
        }
        emit(reply)
    }

    /** 서버 전체 사용자 공용 캐시(GET /shared-cache) 조회 — 서버 배포 전이라도 오류 없이 빈 목록 반환 */
    private suspend fun fetchSharedCache(figureId: String): List<BackendRagChat.CachedQa> =
        runCatching {
            worker.sharedCache(figureId.removePrefix("fig_")).items.map { item ->
                BackendRagChat.CachedQa(
                    question = item.question,
                    answer = item.answer,
                    citations = item.citations.map { Citation(it.source, it.excerpt, it.refId) },
                )
            }
        }.getOrDefault(emptyList())

    /** 로컬 DB(서버 동기화 기록 포함)에서 과거 USER 질문 -> FIGURE 답변 쌍을 추출한다 */
    private suspend fun buildCachedQaPairs(figureId: String): List<BackendRagChat.CachedQa> {
        val entities = chatDao.recent(figureId, CACHE_SCAN_LIMIT).dropLast(1)
        val pairs = mutableListOf<BackendRagChat.CachedQa>()
        var pendingQuestion: String? = null
        for (e in entities) {
            when (e.role) {
                Role.USER.name -> pendingQuestion = e.text
                Role.FIGURE.name -> {
                    val q = pendingQuestion
                    if (!q.isNullOrBlank() && e.text.isNotBlank()) {
                        val citations = if (e.citationsJson.isBlank()) {
                            emptyList()
                        } else {
                            runCatching { json.decodeFromString<List<StoredCitation>>(e.citationsJson) }
                                .getOrDefault(emptyList())
                                .filter { it.source != "유사 질문 캐시" }
                                .map { Citation(it.source, it.excerpt, it.refId) }
                        }
                        pairs.add(BackendRagChat.CachedQa(question = q, answer = e.text, citations = citations))
                    }
                    pendingQuestion = null
                }
            }
        }
        return pairs
    }
    /** 처음 대화한 인물이면 도감에 기록 — 이미 있으면(인물 시트에서 만났으면) 그 기록을 그대로 둔다 */
    private suspend fun recordMet(f: Figure) {
        if (discoveries.observeDiscoveries().first().any { it.type == DiscoveryType.FIGURE && it.refId == f.id }) return
        discoveries.record(
            Discovery(
                type = DiscoveryType.FIGURE,
                refId = f.id,
                name = f.name,
                subtitle = listOf(f.title, f.years).filter { it.isNotBlank() }.joinToString(" · "),
                description = "${f.bio} — 직접 대화를 나눈 역사 인물입니다.".trimStart(' ', '—'),
                imageUrl = f.portraitUrl.ifBlank { null },
                discoveredAt = System.currentTimeMillis(),
            ),
        )
    }

    /** 외부 RAG 서버 — historydam 새 주소 /v1/chat 을 먼저, 없으면(404·405) 예전 /chat */
    private suspend fun external(base: String, figureId: String, question: String): ChatMessage {
        check(base.startsWith("https://") || base.startsWith("http://")) { "메뉴 설정에서 외부 RAG 서버 주소를 입력해 주세요." }
        val body = ExternalBody(figureId = figureId.removePrefix("fig_").replace('-', '_'), question = question)
        val r = try {
            worker.external("$base/v1/chat", body)
        } catch (e: HttpException) {
            if (e.code() == 404 || e.code() == 405) worker.external("$base/chat", body) else throw e
        }
        check(r.answer.isNotBlank()) { "외부 RAG 서버가 답하지 않았어요." }
        return ChatMessage(
            role = Role.FIGURE,
            text = r.answer,
            citations = r.referencedData.map { Citation(source = "참고 자료", excerpt = it.take(90)) },
        )
    }

    override fun getChatHistory(figureId: String): Flow<List<ChatMessage>> =
        chatDao.getMessagesByFigureId(figureId).map { entities ->
            entities.map { e ->
                ChatMessage(
                    role = Role.valueOf(e.role),
                    text = e.text,
                    citations = if (e.citationsJson.isBlank()) {
                        emptyList()
                    } else {
                        runCatching { json.decodeFromString<List<StoredCitation>>(e.citationsJson) }
                            .getOrDefault(emptyList())
                            .map { Citation(it.source, it.excerpt, it.refId) }
                    },
                )
            }
        }

    override suspend fun clearHistory(figureId: String?) {
        if (figureId == null) chatDao.clearAll() else chatDao.clearHistory(figureId)
    }

    override fun observeRoomCount(): Flow<Int> = chatDao.roomCount()

    override suspend fun speech(figureId: String, text: String): Result<ByteArray> = try {
        Result.Success(worker.tts(TtsBody(figureId, text.take(TTS_MAX))).bytes())
    } catch (e: HttpException) {
        Result.Failure(AppError.Server(e.code(), e.message()))
    } catch (e: IOException) {
        Result.Failure(AppError.Network(e))
    }

    private fun systemMessage(text: String) = ChatMessage(role = Role.FIGURE, text = text, system = true)

    private fun serverError(e: HttpException): String {
        val msg = runCatching {
            json.parseToJsonElement(e.response()?.errorBody()?.string().orEmpty()).jsonObject["error"]?.jsonPrimitive?.content
        }.getOrNull()
        return msg ?: "대답을 받지 못했습니다. (${e.code()})"
    }

    private companion object {
        const val HISTORY_LIMIT = 20
        const val CACHE_SCAN_LIMIT = 200
        const val TTS_MAX = 600
    }
}