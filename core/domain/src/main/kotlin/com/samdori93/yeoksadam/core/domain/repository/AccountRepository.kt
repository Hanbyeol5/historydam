package com.samdori93.yeoksadam.core.domain.repository

import com.samdori93.yeoksadam.core.domain.model.Quiz
import com.samdori93.yeoksadam.core.domain.model.QuizRetry
import com.samdori93.yeoksadam.core.domain.model.QuizScope
import com.samdori93.yeoksadam.core.domain.model.QuizState
import com.samdori93.yeoksadam.core.domain.model.StoreContext
import com.samdori93.yeoksadam.core.domain.model.UserAccount
import com.samdori93.yeoksadam.core.domain.model.UserStats
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * 회원가입 · 로그인과 사용자별 서버 저장 (역사담 Worker /auth · /me).
 * 로그인하면 질문·답이 서버의 사용자 파일에 저장되고, RAG 자료 없이 답한 내용은 그 사용자의 RAG 자료가 된다.
 * 실패는 kotlin.Result 의 예외 메시지(한국어)로 돌려준다.
 */
interface AccountRepository {
    /** 로그인한 사용자 (없으면 null) */
    val account: StateFlow<UserAccount?>

    /**
     * 로그인 · 로그아웃으로 계정이 바뀌었다 — 폰의 대화 · 도감은 이미 비웠다(로그인이면 그 계정의 서버 기록을 되살리는 중).
     * 앱은 이때 위치 알림 목록처럼 이 저장소 밖에 있는 사용자 기록도 비운다.
     */
    val switched: SharedFlow<Unit>

    suspend fun signup(id: String, password: String, name: String): kotlin.Result<UserAccount>
    suspend fun login(id: String, password: String): kotlin.Result<UserAccount>
    suspend fun logout()

    suspend fun stats(): UserStats?

    /** 질문·답 하나를 서버에 기록 (로그인했을 때만, 실패해도 대화에는 영향 없음) */
    fun log(figureId: String, figureName: String?, mode: String, question: String, answer: String, grounded: Boolean, died: Int?)

    /** 이 사용자가 이 인물에게 물어 배운 자료 (백엔드 RAG 참고 자료) */
    suspend fun learnedContext(figureId: String): List<StoreContext>

    // ---------- 퀴즈 ----------
    /** 진행 중인 퀴즈(종류별)와 다 푼 퀴즈 기록 — 서버에 저장되어 다른 기기에서도 이어진다 */
    suspend fun quizState(): kotlin.Result<QuizState>
    suspend fun newQuiz(scope: QuizScope, count: Int = 5): kotlin.Result<Quiz>
    suspend fun answer(scope: QuizScope, index: Int, choice: Int): kotlin.Result<Quiz>

    /** 다 푼 퀴즈의 틀린 문제를 다시 푼다 (맞히면 오답 목록에서 빠진다) */
    suspend fun retry(roundId: String, index: Int, choice: Int): kotlin.Result<QuizRetry>
}
