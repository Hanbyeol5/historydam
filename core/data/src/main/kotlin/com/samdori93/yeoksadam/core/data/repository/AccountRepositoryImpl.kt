package com.samdori93.yeoksadam.core.data.repository

import android.content.Context
import com.samdori93.yeoksadam.core.database.dao.ChatDao
import com.samdori93.yeoksadam.core.database.entity.ChatMessageEntity
import com.samdori93.yeoksadam.core.datastore.AuthStore
import com.samdori93.yeoksadam.core.domain.model.Discovery
import com.samdori93.yeoksadam.core.domain.model.DiscoveryType
import com.samdori93.yeoksadam.core.domain.model.Quiz
import com.samdori93.yeoksadam.core.domain.model.QuizItem
import com.samdori93.yeoksadam.core.domain.model.QuizRetry
import com.samdori93.yeoksadam.core.domain.model.QuizRound
import com.samdori93.yeoksadam.core.domain.model.QuizScope
import com.samdori93.yeoksadam.core.domain.model.QuizState
import com.samdori93.yeoksadam.core.domain.model.Role
import com.samdori93.yeoksadam.core.domain.model.StoreContext
import com.samdori93.yeoksadam.core.domain.model.UserAccount
import com.samdori93.yeoksadam.core.domain.model.UserStats
import com.samdori93.yeoksadam.core.domain.repository.AccountRepository
import com.samdori93.yeoksadam.core.domain.repository.DiscoveryRepository
import com.samdori93.yeoksadam.core.network.worker.AuthDto
import com.samdori93.yeoksadam.core.network.worker.AuthToken
import com.samdori93.yeoksadam.core.network.worker.DiscoveriesBody
import com.samdori93.yeoksadam.core.network.worker.DiscoveryUpDto
import com.samdori93.yeoksadam.core.network.worker.LogBody
import com.samdori93.yeoksadam.core.network.worker.LoginBody
import com.samdori93.yeoksadam.core.network.worker.NewQuizBody
import com.samdori93.yeoksadam.core.network.worker.QuizAnswerBody
import com.samdori93.yeoksadam.core.network.worker.QuizDto
import com.samdori93.yeoksadam.core.network.worker.QuizItemDto
import com.samdori93.yeoksadam.core.network.worker.QuizRetryBody
import com.samdori93.yeoksadam.core.network.worker.QuizRoundDto
import com.samdori93.yeoksadam.core.network.worker.SignupBody
import com.samdori93.yeoksadam.core.network.worker.WorkerApi
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import retrofit2.HttpException
import java.io.File
import java.io.IOException
import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 회원 · 사용자별 서버 저장 (역사담 Worker). 서버는 사용자마다 JSON 파일(users/<아이디>/…)로 저장한다.
 * 토큰은 DataStore 에 두고, 앱이 켜지면 [AuthToken] 에 실어 모든 Worker 요청에 붙인다.
 *
 * 다른 기기에서 같은 계정으로 로그인해도 이어지도록, 로그인할 때(와 로그인한 채 앱을 켤 때) 서버의 대화 기록과
 * 도감을 폰(Room · DataStore)에 되살리고, 폰의 도감은 바뀔 때마다 서버에 올린다(모두의 랜덤 퀴즈 재료).
 *
 * 폰의 대화 · 도감은 「지금 로그인한 계정」의 것만 둔다 — 로그인 · 로그아웃할 때 먼저 비워서
 * 다른 계정(또는 로그인 전 손님)의 기록이 보이거나 새 계정의 서버로 올라가지 않게 한다.
 * 로그아웃할 때는 그 계정의 기록을 폰에 따로 보관해 두었다가(files/accounts/<아이디>.json),
 * 같은 계정으로 다시 로그인하면 그대로(출처까지) 꺼내 온다. 그 뒤 서버 기록으로 빠진 것을 채운다.
 */
@Singleton
class AccountRepositoryImpl @Inject constructor(
    @ApplicationContext private val context: Context,
    private val api: WorkerApi,
    private val store: AuthStore,
    private val chatDao: ChatDao,
    private val discoveries: DiscoveryRepository,
) : AccountRepository {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _account = MutableStateFlow<UserAccount?>(null)
    override val account: StateFlow<UserAccount?> = _account.asStateFlow()
    private val _switched = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    override val switched: SharedFlow<Unit> = _switched

    init {
        scope.launch {
            store.session.first()?.let { s ->
                AuthToken.value = s.token
                _account.value = UserAccount(s.id, s.name)
                restore()
            }
        }
        // 로그인한 동안 도감이 바뀌면 (잠깐 모았다가) 통째로 서버에 올린다 — 서버가 새 것만 더한다
        scope.launch {
            combine(_account, discoveries.observeDiscoveries()) { a, list -> if (a == null) emptyList() else list }
                .collectLatest { list ->
                    if (list.isEmpty()) return@collectLatest
                    delay(UPLOAD_DELAY_MS)
                    call { api.putDiscoveries(DiscoveriesBody(list.take(MAX_UPLOAD).map { it.toUp() })) }
                }
        }
    }

    /** 서버의 대화 기록 · 도감을 폰에 되살린다 (폰에 이미 있는 것은 그대로). 실패해도 조용히 넘어간다 */
    private suspend fun restore() {
        call { api.meChats() }.onSuccess { r ->
            r.figures.forEach { (figureId, f) ->
                f.messages.forEach { line ->
                    val at = runCatching { Instant.parse(line.at).toEpochMilli() }.getOrDefault(0L)
                    if (chatDao.countSame(figureId, Role.USER.name, line.q) == 0) {
                        chatDao.insertMessage(ChatMessageEntity(figureId = figureId, role = Role.USER.name, text = line.q, timestamp = at))
                    }
                    if (chatDao.countSame(figureId, Role.FIGURE.name, line.a) == 0) {
                        chatDao.insertMessage(ChatMessageEntity(figureId = figureId, role = Role.FIGURE.name, text = line.a, timestamp = at + 1))
                    }
                }
            }
        }
        call { api.meDiscoveries() }.onSuccess { r ->
            val have = discoveries.observeDiscoveries().first().map { it.type.name to it.refId }.toSet()
            r.items.filter { (it.type to it.refId) !in have }.forEach { d ->
                val type = runCatching { DiscoveryType.valueOf(d.type) }.getOrNull() ?: return@forEach
                discoveries.record(
                    Discovery(
                        type = type,
                        refId = d.refId,
                        name = d.name,
                        subtitle = d.subtitle,
                        description = d.description,
                        discoveredAt = runCatching { Instant.parse(d.at).toEpochMilli() }.getOrDefault(System.currentTimeMillis()),
                    ),
                )
            }
        }
    }

    private fun Discovery.toUp() = DiscoveryUpDto(
        type = type.name,
        refId = refId,
        name = name.take(80),
        subtitle = subtitle.take(120),
        description = description.take(1500),
        discoveredAt = discoveredAt.takeIf { it > 0 },
    )

    private suspend fun <T> call(block: suspend () -> T): kotlin.Result<T> = withContext(Dispatchers.IO) {
        try {
            kotlin.Result.success(block())
        } catch (e: HttpException) {
            if (e.code() == 401 && AuthToken.value != null && !e.isAuthPath()) expire()
            kotlin.Result.failure(IllegalStateException(errorMessage(e)))
        } catch (e: IOException) {
            kotlin.Result.failure(IllegalStateException("네트워크 연결을 확인해 주세요."))
        }
    }

    private fun HttpException.isAuthPath() = response()?.raw()?.request?.url?.encodedPath?.startsWith("/auth/") == true

    private fun errorMessage(e: HttpException): String {
        val raw = runCatching { e.response()?.errorBody()?.string() }.getOrNull().orEmpty()
        return Regex("\"error\"\\s*:\\s*\"([^\"]+)\"").find(raw)?.groupValues?.get(1) ?: "서버 오류 ${e.code()}"
    }

    /** 로그아웃(세션 만료 포함) — 그 계정의 기록을 보관한 뒤, 계정을 비우고 폰의 대화 · 도감도 비운다 */
    private suspend fun expire() {
        val was = _account.value
        if (was != null) runCatching { keep(was.id) }
        AuthToken.value = null
        _account.value = null
        store.clear()
        if (was != null) clearLocal()
    }

    /**
     * 로그인 — 폰에 남은 기록(다른 계정 · 손님)을 먼저 비우고 계정을 바꾼다.
     * (계정을 먼저 바꾸면 남은 도감이 새 계정의 서버로 올라간다) 그다음 이 계정의 서버 기록을 되살린다.
     */
    private suspend fun signedIn(r: AuthDto): UserAccount {
        clearLocal()
        store.save(AuthStore.Session(r.token, r.user.id, r.user.name))
        AuthToken.value = r.token
        // 이 폰에 보관해 둔 이 계정의 기록을 먼저 꺼내고 (계정을 바꾸기 전에 — 도감이 다시 올라가도 서버가 겹친 것은 뺀다)
        runCatching { bringBack(r.user.id) }
        val user = UserAccount(r.user.id, r.user.name).also { _account.value = it }
        scope.launch { restore() }
        return user
    }

    @Serializable
    private data class Kept(val chats: List<KeptChat> = emptyList(), val discoveries: List<KeptFound> = emptyList())

    @Serializable
    private data class KeptChat(val figureId: String, val role: String, val text: String, val citationsJson: String = "", val timestamp: Long = 0)

    @Serializable
    private data class KeptFound(
        val type: String,
        val refId: String,
        val name: String,
        val subtitle: String = "",
        val description: String = "",
        val imageUrl: String? = null,
        val discoveredAt: Long = 0,
    )

    private val keptJson = Json { ignoreUnknownKeys = true }

    private fun keptFile(id: String) = File(File(context.filesDir, "accounts").apply { mkdirs() }, "${id.filter { it.isLetterOrDigit() || it == '_' }}.json")

    /** 이 계정의 폰 기록(대화 · 도감)을 따로 보관 */
    private suspend fun keep(id: String) = withContext(Dispatchers.IO) {
        val kept = Kept(
            chats = chatDao.all().map { KeptChat(it.figureId, it.role, it.text, it.citationsJson, it.timestamp) },
            discoveries = discoveries.observeDiscoveries().first().map {
                KeptFound(it.type.name, it.refId, it.name, it.subtitle, it.description, it.imageUrl, it.discoveredAt)
            },
        )
        keptFile(id).writeText(keptJson.encodeToString(Kept.serializer(), kept))
    }

    /** 보관해 둔 이 계정의 기록을 폰에 다시 넣는다 */
    private suspend fun bringBack(id: String) = withContext(Dispatchers.IO) {
        val f = keptFile(id)
        if (!f.exists()) return@withContext
        val kept = keptJson.decodeFromString(Kept.serializer(), f.readText())
        chatDao.insertAll(kept.chats.map { ChatMessageEntity(figureId = it.figureId, role = it.role, text = it.text, citationsJson = it.citationsJson, timestamp = it.timestamp) })
        kept.discoveries.forEach { d ->
            val type = runCatching { DiscoveryType.valueOf(d.type) }.getOrNull() ?: return@forEach
            discoveries.record(Discovery(type, d.refId, d.name, d.subtitle, d.description, d.imageUrl, d.discoveredAt))
        }
    }

    /** 폰의 대화 기록 · 도감을 비우고, 계정이 바뀌었다고 알린다 */
    private suspend fun clearLocal() {
        chatDao.clearAll()
        discoveries.clear()
        _switched.tryEmit(Unit)
    }

    override suspend fun signup(id: String, password: String, name: String) =
        call { signedIn(api.signup(SignupBody(id.trim().lowercase(), password, name.trim()))) }

    override suspend fun login(id: String, password: String) =
        call { signedIn(api.login(LoginBody(id.trim().lowercase(), password))) }

    override suspend fun logout() {
        runCatching { withContext(Dispatchers.IO) { api.logout() } }
        expire()
    }

    override suspend fun stats(): UserStats? {
        if (AuthToken.value == null) return null
        return call { api.me().stats }.getOrNull()?.let { UserStats(it.figures, it.questions, it.learned, it.quizzes, it.bestScore) }
    }

    override fun log(figureId: String, figureName: String?, mode: String, question: String, answer: String, grounded: Boolean, died: Int?) {
        if (AuthToken.value == null) return
        scope.launch {
            call { api.log(LogBody(figureId.removePrefix("fig_"), figureName, mode, question.take(500), answer.take(2000), grounded, died)) }
        }
    }

    override suspend fun learnedContext(figureId: String): List<StoreContext> {
        if (AuthToken.value == null) return emptyList()
        return call { api.meContext(figureId.removePrefix("fig_")).chunks.map { StoreContext(it.source, it.text) } }.getOrDefault(emptyList())
    }

    override suspend fun quizState() = call {
        val r = api.quiz()
        QuizState(mine = r.current?.toDomain(), all = r.common?.toDomain(), rounds = r.rounds.map { it.toDomain() }.reversed())
    }

    override suspend fun retry(roundId: String, index: Int, choice: Int) =
        call { api.retryQuiz(QuizRetryBody(roundId, index, choice)).let { QuizRetry(it.correct, it.answer, it.explanation) } }

    override suspend fun newQuiz(scope: QuizScope, count: Int) = call { api.newQuiz(NewQuizBody(count, scope.key)).current!!.toDomain() }

    override suspend fun answer(scope: QuizScope, index: Int, choice: Int) =
        call { api.answerQuiz(QuizAnswerBody(index, choice, scope.key)).quiz.toDomain() }

    private companion object {
        const val UPLOAD_DELAY_MS = 2_000L
        const val MAX_UPLOAD = 500
    }

    private fun QuizItemDto.toDomain() = QuizItem(question, choices, figureName, chosen, answer, explanation)

    private fun QuizDto.toDomain() = Quiz(
        id = id,
        items = items.map { it.toDomain() },
        score = score,
        answered = answered,
    )

    private fun QuizRoundDto.toDomain() = QuizRound(
        id = id,
        scope = QuizScope.entries.firstOrNull { it.key == scope } ?: QuizScope.MINE,
        finishedAt = finishedAt,
        items = items.map { it.toDomain() },
        score = score,
        resolved = resolved,
    )
}
