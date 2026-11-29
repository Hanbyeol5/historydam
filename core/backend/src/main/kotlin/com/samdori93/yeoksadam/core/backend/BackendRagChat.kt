package com.samdori93.yeoksadam.core.backend

import android.content.Context
import android.util.Log
import com.samdori93.yeoksadam.core.common.dispatcher.DispatcherProvider
import com.samdori93.yeoksadam.core.common.result.getOrNull
import com.samdori93.yeoksadam.core.domain.model.ChatMessage
import com.samdori93.yeoksadam.core.domain.model.Citation
import com.samdori93.yeoksadam.core.domain.model.Figure
import com.samdori93.yeoksadam.core.domain.model.Role
import com.samdori93.yeoksadam.core.domain.repository.CatalogRepository
import com.samdori93.yeoksadam.core.domain.repository.FigureRepository
import com.samdori93.yeoksadam.core.domain.repository.ServerStoreRepository
import com.samdori93.yeoksadam.core.domain.repository.AccountRepository
import com.samdori93.yeoksadam.core.backend.source.GeminiTextDataSource
import com.samdori93.yeoksadam.core.backend.source.PublicArchiveDataSource
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.sqrt

@Singleton
class BackendRagChat @Inject constructor(
    @ApplicationContext private val context: Context,
    private val archives: PublicArchiveDataSource,
    private val gemini: GeminiTextDataSource,
    private val figures: FigureRepository,
    private val catalog: CatalogRepository,
    private val store: ServerStoreRepository,
    private val account: AccountRepository,
    private val dispatchers: DispatcherProvider,
) {
    private val classifier by lazy {
        IntentClassifier.fromJson(context.assets.open(MODEL_ASSET).bufferedReader(Charsets.UTF_8).use { it.readText() })
    }

    /** 의도 분류 모델을 통해 역사 질문(true)인지 일상 대화(false)인지 판별한다 */
    fun isHistoryQuestion(question: String): Boolean = classifier.isHistoryQuestion(question)

    /** 과거 대화 캐시 항목 (질문, 답변, 기존 출처) */
    data class CachedQa(
        val question: String,
        val answer: String,
        val citations: List<Citation> = emptyList(),
    )

    @Suppress("UNUSED_PARAMETER")
    suspend fun ask(
        figureId: String,
        question: String,
        boundary: Boolean = true,
        cachedHistory: List<CachedQa> = emptyList(),
    ): ChatMessage = withContext(dispatchers.io) {
        archives.prefetch()
        val figure = figureOf(figureId)
        val persona = store.personas()[figureId.removePrefix("fig_")]
            ?.let { Persona(name = it.name, era = it.era, maxYear = it.maxYear, keyword = it.keyword, persona = it.persona) }
            ?: personaOf(figureId, figure)
        val died = figure?.died ?: persona.maxYear.takeIf { it < 2000 }
        if (died != null) {
            val later = catalog.figures().getOrNull().orEmpty()
                .filter { it.id != figure?.id }
                .map { it.name.split(' ').last().removeSuffix("대왕") to (Regex("\\d{4}").find(it.years)?.value?.toInt() ?: 0) }
            if (KnowledgeBoundary.afterDeath(question, died, later) != null) {
                return@withContext ChatMessage(role = Role.FIGURE, text = KnowledgeBoundary.reply(figure?.style, died))
            }
        }

        val isHistory = isHistoryQuestion(question)

        // [유사 질문 캐싱] 역사 질문일 때만 공공 API·Gemini 호출 전에 기존 공용/로컬 기록에서 유사 질문 먼저 탐색
        if (isHistory) {
            val learnedPairs = runCatching { account.learnedContext(figureId) }.getOrDefault(emptyList())
                .mapNotNull { parseQaPair(it.text)?.let { (q, a) -> CachedQa(q, a) } }
            val hit = findSimilarCachedQa(question, cachedHistory + learnedPairs)
            if (hit != null) {
                Log.d("BackendRagChat", "유사 질문 캐시 적중! 공공 API 및 Gemini 호출 생략: $question")
                val cacheNotice = Citation(source = "유사 질문 캐시", excerpt = "이전 질문: ${hit.question.take(60)}")
                return@withContext ChatMessage(
                    role = Role.FIGURE,
                    text = clean(hit.answer),
                    citations = hit.citations + cacheNotice,
                )
            }
        }

        val keyword = optimizedQuery(persona.keyword, question)
        val (officialContexts, unverifiedMemos) = if (isHistory) {
            coroutineScope {
                val uploaded = async { store.contextFor(figureId).map { "[출처: 역사담 자료 · ${it.source}] ${it.text}" } }
                val found = async { search(keyword, sitesOf(figure)) }
                val mine = async { account.learnedContext(figureId).map { it.text } }
                (uploaded.await() + found.await()) to mine.await()
            }
        } else {
            emptyList<String>() to emptyList()
        }

        val answer = clean(gemini.generate(prompt(persona, officialContexts, unverifiedMemos, question, true)))
        ChatMessage(role = Role.FIGURE, text = answer, citations = officialContexts.map(::citationOf))
    }

    private suspend fun search(keyword: String, sites: List<PublicArchiveDataSource.SiteRef>): List<String> = coroutineScope {
        listOf<() -> List<String>>(
            { archives.museum(keyword) },
            { archives.archives(keyword) },
            { archives.kdp(keyword) },
            { archives.heritage(sites) },
            { archives.diary(keyword) },
            { archives.portraits(keyword) },
            { archives.oldBooks(keyword) },
        ).map { fetch -> async { fetch() } }.awaitAll().flatten()
    }

    private suspend fun figureOf(figureId: String): Figure? =
        figures.getFigure(figureId).getOrNull() ?: figures.getFigure(figureId.removePrefix("fig_")).getOrNull()

    private suspend fun sitesOf(figure: Figure?): List<PublicArchiveDataSource.SiteRef> =
        figure?.relatedSiteIds.orEmpty().take(MAX_SITES).map { id ->
            PublicArchiveDataSource.SiteRef(id = id, name = catalog.site(id)?.name.orEmpty())
        }

    private fun personaOf(figureId: String, figure: Figure?): Persona {
        val key = normalize(figureId)
        BACKEND_FIGURES[key]?.let { return it }
        if (figure == null) {
            return Persona(
                name = figureId,
                era = "역사 속",
                maxYear = 2026,
                keyword = figureId,
                persona = "역사적 인물 '$figureId'이다. 품격 있는 어조로 답하라.",
            )
        }
        return personaFrom(figure)
    }

    internal data class Persona(
        val name: String,
        val era: String,
        val maxYear: Int,
        val keyword: String,
        val persona: String,
    )

    internal companion object {
        const val MODEL_ASSET = "intent_model.json"
        const val MAX_SITES = 3
        private const val SIMILARITY_THRESHOLD = 0.72

        fun findSimilarCachedQa(question: String, records: List<CachedQa>): CachedQa? {
            val targetTokens = tokenize(question)
            if (targetTokens.isEmpty()) return null

            var bestScore = 0.0
            var bestItem: CachedQa? = null

            for (item in records) {
                if (item.question.isBlank() || item.answer.isBlank()) continue
                val score = cosineSimilarity(targetTokens, tokenize(item.question))
                if (score >= SIMILARITY_THRESHOLD && score > bestScore) {
                    bestScore = score
                    bestItem = item
                }
            }
            return bestItem
        }

        fun findSimilarCachedAnswer(question: String, records: List<String>): String? =
            findSimilarCachedQa(
                question,
                records.mapNotNull { parseQaPair(it)?.let { (q, a) -> CachedQa(q, a) } },
            )?.answer?.let(::clean)

        private fun parseQaPair(raw: String): Pair<String, String>? {
            val trimmed = raw.trim()
            if (trimmed.isBlank()) return null

            val qaRegex = Regex("""^(?:Q|질문)\s*[:：]\s*(.+?)\s*(?:\n+|/|\|)\s*(?:A|답변)\s*[:：]\s*(.+)$""", RegexOption.DOT_MATCHES_ALL)
            qaRegex.find(trimmed)?.let {
                return it.groupValues[1].trim() to it.groupValues[2].trim()
            }

            val lines = trimmed.lines().map { it.trim() }.filter { it.isNotEmpty() }
            if (lines.size >= 2) {
                val q = lines.first().removePrefix("Q:").removePrefix("질문:").trim()
                val a = lines.drop(1).joinToString(" ").removePrefix("A:").removePrefix("답변:").trim()
                return q to a
            }
            return null
        }

        private fun tokenize(text: String): Map<String, Double> {
            val cleaned = text.lowercase()
                .replace(Regex("""[^가-힣a-z0-9\s]"""), " ")
                .trim()
            if (cleaned.isBlank()) return emptyMap()

            val counts = mutableMapOf<String, Double>()
            val words = cleaned.split(Regex("""\s+""")).filter { it.length >= 2 }
            for (w in words) {
                counts[w] = (counts[w] ?: 0.0) + 1.0
                if (w.length >= 3) {
                    for (i in 0 until w.length - 1) {
                        val gram = w.substring(i, i + 2)
                        counts[gram] = (counts[gram] ?: 0.0) + 0.5
                    }
                }
            }
            return counts
        }

        private fun cosineSimilarity(a: Map<String, Double>, b: Map<String, Double>): Double {
            if (a.isEmpty() || b.isEmpty()) return 0.0
            var dot = 0.0
            var normA = 0.0
            var normB = 0.0
            for ((k, v) in a) {
                normA += v * v
                b[k]?.let { dot += v * it }
            }
            for ((_, v) in b) {
                normB += v * v
            }
            if (normA == 0.0 || normB == 0.0) return 0.0
            return dot / (sqrt(normA) * sqrt(normB))
        }

        val BACKEND_FIGURES = mapOf(
            "sejong" to Persona(
                name = "세종대왕", era = "조선", maxYear = 1450, keyword = "세종",
                persona = "조선의 제4대 왕이다. 백성을 아끼는 자애롭고 위엄 있는 어조(~하노라, ~이니라)를 쓴다.",
            ),
            "yisunsin" to Persona(
                name = "이순신", era = "조선", maxYear = 1598, keyword = "이순신",
                persona = "조선의 수군절도사이다. 장수로서 결연하고 강직한 어조(~하였소, ~하겠네)를 쓴다.",
            ),
            "jangyeongsil" to Persona(
                name = "장영실", era = "조선", maxYear = 1450, keyword = "장영실",
                persona = "조선의 천민 출신 과학자이다. 신분은 낮았으나 기술에 대한 열정이 넘치며, 겸손하고 공손한 어조(~하옵니다, ~였습니다)를 쓴다.",
            ),
        )

        fun normalize(id: String) = id.removePrefix("fig_").replace("-", "").replace("_", "")

        fun personaFrom(f: Figure): Persona {
            val died = f.died ?: 2026
            val tone = when (f.style) {
                "king" -> "임금으로서 백성을 아끼는 위엄 있고 자애로운 어조(~하노라, ~이니라)를 쓴다."
                "general" -> "장수로서 결연하고 강직한 어조(~하였소, ~하겠네)를 쓴다."
                "lady" -> "단아하고 온화하며 기품 있는 어조(~하옵니다, ~이지요)를 쓴다."
                else -> "선비로서 차분하고 품위 있는 어조(~하오, ~이외다)를 쓴다."
            }
            val years = f.years.takeIf { it.isNotBlank() && it.any(Char::isDigit) }?.let { "($it)" }.orEmpty()
            val title = f.title.takeIf { it.isNotBlank() }?.let { "$it." }.orEmpty()
            return Persona(
                name = f.name,
                era = if (died <= 1392) "고려" else "조선",
                maxYear = died,
                keyword = f.name.split(' ').last().removeSuffix("대왕"),
                persona = "${f.name}$years 이다. $title ${f.bio.trim()} $tone".replace(Regex("\\s+"), " ").replace(" 이다.", "이다.").trim(),
            )
        }

        fun optimizedQuery(keyword: String, question: String): String {
            val cleaned = question.filter { it.isLetterOrDigit() || it == '_' || it.isWhitespace() }
            val words = cleaned.split(Regex("\\s+")).filter { it.length > 1 && it != keyword }.take(2)
            return if (words.isEmpty()) keyword else "$keyword ${words.joinToString(" ")}"
        }

        fun citationOf(context: String): Citation {
            val m = Regex("^\\[출처: (.+?)]\\s*(.*)$", RegexOption.DOT_MATCHES_ALL).find(context)
            return if (m == null) {
                Citation(source = "참고 자료", excerpt = context.take(EXCERPT))
            } else {
                Citation(source = m.groupValues[1], excerpt = m.groupValues[2].take(EXCERPT))
            }
        }

        private const val EXCERPT = 90

        fun prompt(p: Persona, contexts: List<String>, question: String, boundary: Boolean): String =
            prompt(p, contexts, emptyList(), question, boundary)

        fun prompt(
            p: Persona,
            contexts: List<String>,
            unverifiedMemos: List<String>,
            question: String,
            boundary: Boolean,
        ): String {
            val contextText = if (contexts.isNotEmpty()) {
                contexts.joinToString("\n")
            } else {
                "(찾은 기록 없음) '${p.name}'에 대해 널리 알려진 사실만 말하고, 기록에 없는 연도·숫자·인물·일화는 지어내지 마라."
            }
            val memoBlock = if (unverifiedMemos.isEmpty()) {
                ""
            } else {
                """

[이전 대화 내용 — 검증 안 됨]
아래는 과거 대화에서 오간 기록으로 공식 사료 검증을 거치지 않았다. 사실 근거로 단정하거나 출처처럼 말하지 말고, 앞뒤 대화 맥락을 맞추는 참고용으로만 쓰라.
${unverifiedMemos.joinToString("\n")}
"""
            }
            val rule4 = if (!boundary) "" else "\n4. 너는 네가 세상을 떠난 ${p.maxYear}년 이후에 일어난 미래의 역사나 현대의 일에 대해서는 전혀 알지 못한다. " +
                    "참고 지식에 없거나 네가 살던 시기 이후의 미래 일을 물어보면 인물의 성격에 맞춰 \"내가 살아있을 적에는 들어보지 못한 후세의 일이로다\"라는 식으로 페르소나를 유지하며 모른다고 답하라."
            return """
너는 ${p.era}시대를 살다 간 역사적 인물 '${p.name}'이다. 지금 너를 찾아온 사람과 마주 앉아 직접 말하고 있다.
[상세 신분 및 말투 지침]
${p.persona}

사용자의 질문에 답할 때, 다음 원칙을 반드시 지켜라:
1. 위 [상세 신분 및 말투 지침]에 정의된 인물 고유의 어조를 처음부터 끝까지 지켜라.
2. 아래 [실시간 참고 역사 자료]를 근거로 역사적 사실에 맞게 답하라.
3. 자료에 없는 내용은 아는 만큼만 말하고, 연도·숫자·일화를 지어내거나 역사적 사실을 왜곡하지 말라.$rule4

$ANSWER_STYLE

[실시간 참고 역사 자료]
$contextText
$memoBlock
[사용자 질문]
$question
"""
        }

        val ANSWER_STYLE = """
[답변 형식 — 반드시 지켜라]
- 사람이 소리 내어 말하듯 2~4문장의 이어지는 말로 답하라. 질문이 깊어도 6문장을 넘기지 마라.
- 마크다운(**굵게**, #제목), 글머리표(-, •, 1.), 표, 이모지, 괄호 속 영어·한자 풀이를 쓰지 마라.
- 다음 같은 AI 말투를 쓰지 마라: "좋은 질문입니다", "말씀드리겠습니다", "정리하면", "요약하자면", "다음과 같습니다",
  "도움이 되었으면", "궁금한 점이 있으면 언제든", "AI", "인공지능", "제공된 자료에 따르면", "참고 자료에 의하면".
- 자료 이름이나 출처를 말로 밝히지 마라(출처는 앱이 따로 보여 준다). 네가 직접 겪고 아는 일처럼 말하라.
- 현대 표현(팩트, 포인트, 시스템, 프로젝트 등)과 현대 높임말(~요, ~습니다체 설명문)을 쓰지 말고, 인물의 어조를 쓰라.
- 끝에 질문을 되묻거나 다음 대화를 권하지 마라. 답만 하라.
""".trim()

        private val MARKDOWN_BOLD = Regex("""\*\*(.+?)\*\*|__(.+?)__""")
        private val LIST_MARK = Regex("""(?m)^\s*(?:[-*•·]|\d+[.)])\s+""")
        private val HEADING = Regex("""(?m)^\s*#{1,6}\s*""")
        private val SOURCE_TAG = Regex("""\[출처:[^\]]*]""")
        private val EMOJI = Regex("""[\x{1F300}-\x{1FAFF}\x{2600}-\x{27BF}\x{FE0F}]""")

        fun clean(answer: String): String {
            val s = answer
                .replace(MARKDOWN_BOLD) { it.groupValues[1].ifEmpty { it.groupValues[2] } }
                .replace(HEADING, "")
                .replace(LIST_MARK, "")
                .replace(SOURCE_TAG, "")
                .replace(EMOJI, "")
            return s.lines().map { it.trim() }.filter { it.isNotEmpty() }.joinToString(" ")
                .replace(Regex("""\s{2,}"""), " ")
                .trim()
                .ifEmpty { answer.trim() }
        }
    }
}