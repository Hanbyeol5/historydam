package com.samdori93.yeoksadam.core.domain.model

/** 로그인한 사용자 (서버의 users/<아이디>.json) */
data class UserAccount(val id: String, val name: String)

/** 서버에 저장된 이 사용자의 기록 요약 */
data class UserStats(
    val figures: Int = 0,
    val questions: Int = 0,
    /** RAG 자료 없이 LLM 이 답해 이 사용자의 RAG 에 더해진 질문·답 수 */
    val learned: Int = 0,
    val quizzes: Int = 0,
    val bestScore: Int = 0,
)

/** 퀴즈 종류 */
enum class QuizScope(val key: String) {
    /** 내 질문 퀴즈 — 내가 물었던 대화 + 내 도감 */
    MINE("mine"),

    /** 통합 퀴즈 — 모든 사용자의 대화 + 모두가 찾아본 도감에서 무작위로 */
    ALL("all"),
}

/** 대화 · 도감 기록으로 만든 퀴즈 */
data class Quiz(
    val id: String,
    val items: List<QuizItem>,
    val score: Int,
    val answered: Int,
) {
    val finished: Boolean get() = answered >= items.size && items.isNotEmpty()
}

data class QuizItem(
    val question: String,
    val choices: List<String>,
    val figureName: String,
    /** 답했으면 고른 번호 · 정답 · 해설 */
    val chosen: Int? = null,
    val answer: Int? = null,
    val explanation: String? = null,
) {
    val correct: Boolean? get() = if (chosen == null || answer == null) null else chosen == answer
}

/** 다 푼 퀴즈 — 문제와 내 답을 그대로 (나의 퀴즈 과정). resolved[i] = 틀렸던 문제를 다시 풀어 맞혔는지 */
data class QuizRound(
    val id: String,
    val scope: QuizScope,
    /** ISO-8601 (서버 시각) */
    val finishedAt: String,
    val items: List<QuizItem>,
    val score: Int,
    val resolved: List<Boolean>,
) {
    /** 아직 다시 풀어 맞히지 못한 오답 문제 번호 */
    val wrong: List<Int> get() = items.indices.filter { items[it].correct == false && resolved.getOrNull(it) != true }
}

/** 진행 중인 퀴즈(종류별)와 다 푼 퀴즈 기록 */
data class QuizState(
    val mine: Quiz? = null,
    val all: Quiz? = null,
    /** 최근에 푼 것부터 */
    val rounds: List<QuizRound> = emptyList(),
) {
    fun of(scope: QuizScope): Quiz? = if (scope == QuizScope.ALL) all else mine
}

/** 오답 다시 풀기 결과 */
data class QuizRetry(val correct: Boolean, val answer: Int, val explanation: String)
