package com.samdori93.yeoksadam.feature.profile.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.samdori93.yeoksadam.core.designsystem.theme.DancheongColors
import com.samdori93.yeoksadam.core.designsystem.theme.NanumMyeongjo
import com.samdori93.yeoksadam.core.designsystem.theme.YeoksadamTheme
import com.samdori93.yeoksadam.core.domain.model.Quiz
import com.samdori93.yeoksadam.core.domain.model.QuizItem
import com.samdori93.yeoksadam.core.domain.model.QuizRetry
import com.samdori93.yeoksadam.core.domain.model.QuizRound
import com.samdori93.yeoksadam.core.domain.model.QuizScope
import com.samdori93.yeoksadam.core.domain.model.QuizState
import com.samdori93.yeoksadam.core.domain.repository.AccountRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.inject.Inject

/** 역사 퀴즈 안의 화면 */
sealed interface QuizPage {
    /** 첫 화면 — 내 질문 퀴즈 · 통합 퀴즈 · 오답 다시 풀기 · 나의 퀴즈 과정 */
    data object Home : QuizPage

    /** 퀴즈 풀기 (진행 중인 것이 있으면 이어서) */
    data class Play(val scope: QuizScope) : QuizPage

    /** 다 푼 퀴즈 다시 보기 */
    data class Review(val roundId: String) : QuizPage

    /** 오답 다시 풀기 */
    data object Wrong : QuizPage
}

/**
 * 역사 퀴즈 — 내 질문 퀴즈 · 통합 퀴즈를 풀고, 다 푼 퀴즈(문제·내 답)와 오답을 서버에 저장해 다시 보고 다시 푼다.
 * 화면을 나갔다 들어와도, 다른 기기에서 로그인해도 서버의 기록으로 이어진다.
 */
@HiltViewModel
class QuizViewModel @Inject constructor(
    private val repo: AccountRepository,
) : ViewModel() {
    private val _page = MutableStateFlow<QuizPage>(QuizPage.Home)
    val page: StateFlow<QuizPage> = _page.asStateFlow()
    private val _state = MutableStateFlow(QuizState())
    val state: StateFlow<QuizState> = _state.asStateFlow()
    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()
    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    /** 오답 다시 풀기에서 이번에 고른 답 ("퀴즈 id:문제 번호" → 고른 번호 · 결과) */
    private val _retries = MutableStateFlow<Map<String, Pair<Int, QuizRetry>>>(emptyMap())
    val retries: StateFlow<Map<String, Pair<Int, QuizRetry>>> = _retries.asStateFlow()

    fun load() {
        viewModelScope.launch {
            _error.value = null
            repo.quizState().onSuccess { _state.value = it }.onFailure { _error.value = it.message }
        }
    }

    fun open(page: QuizPage) {
        _error.value = null
        if (page == QuizPage.Wrong) _retries.value = emptyMap()
        _page.value = page
    }

    /** 뒤로 — 첫 화면이면 true(창 닫기) */
    fun back(): Boolean {
        if (_page.value == QuizPage.Home) return true
        _page.value = QuizPage.Home
        load()
        return false
    }

    fun newQuiz(scope: QuizScope) {
        viewModelScope.launch {
            _busy.value = true
            _error.value = null
            repo.newQuiz(scope, QUIZ_SIZE)
                .onSuccess { q -> _state.update { if (scope == QuizScope.ALL) it.copy(all = q) else it.copy(mine = q) } }
                .onFailure { _error.value = it.message }
            _busy.value = false
        }
    }

    fun answer(scope: QuizScope, index: Int, choice: Int) {
        viewModelScope.launch {
            repo.answer(scope, index, choice).onSuccess { q ->
                _state.update { if (scope == QuizScope.ALL) it.copy(all = q) else it.copy(mine = q) }
                if (q.finished) load() // 다 풀면 서버가 나의 퀴즈 과정에 남긴다
            }.onFailure { _error.value = it.message }
        }
    }

    fun retry(round: QuizRound, index: Int, choice: Int) {
        viewModelScope.launch {
            repo.retry(round.id, index, choice).onSuccess { r ->
                _retries.update { it + ("${round.id}:$index" to (choice to r)) }
            }.onFailure { _error.value = it.message }
        }
    }

    private companion object {
        const val QUIZ_SIZE = 5
    }
}

@Composable
fun QuizDialog(onClose: () -> Unit, viewModel: QuizViewModel = hiltViewModel()) {
    val page by viewModel.page.collectAsStateWithLifecycle()
    val state by viewModel.state.collectAsStateWithLifecycle()
    val busy by viewModel.busy.collectAsStateWithLifecycle()
    val error by viewModel.error.collectAsStateWithLifecycle()
    val retries by viewModel.retries.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) {
        viewModel.open(QuizPage.Home)
        viewModel.load()
    }
    val back = { if (viewModel.back()) onClose() }

    Dialog(onDismissRequest = back, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Column(Modifier.fillMaxSize().background(DancheongColors.Hanji)) {
            QuizTopBar(
                title = when (val p = page) {
                    QuizPage.Home -> "역사 퀴즈"
                    is QuizPage.Play -> scopeLabel(p.scope)
                    is QuizPage.Review -> "지난 퀴즈"
                    QuizPage.Wrong -> "오답 다시 풀기"
                },
                home = page == QuizPage.Home,
                onBack = back,
            )
            Column(
                modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 18.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                when (val p = page) {
                    QuizPage.Home -> QuizHome(state, onOpen = viewModel::open)
                    is QuizPage.Play -> QuizPlay(
                        scope = p.scope,
                        state = state,
                        busy = busy,
                        onNew = { viewModel.newQuiz(p.scope) },
                        onAnswer = { i, c -> viewModel.answer(p.scope, i, c) },
                    )
                    is QuizPage.Review -> state.rounds.firstOrNull { it.id == p.roundId }?.let { QuizReview(it) }
                    QuizPage.Wrong -> QuizWrong(state.rounds, retries, onRetry = viewModel::retry)
                }
                error?.let {
                    Text(
                        it,
                        fontSize = 12.5.sp,
                        color = DancheongColors.JujakDeep,
                        modifier = Modifier.fillMaxWidth().background(DancheongColors.Jujak.copy(alpha = 0.08f), RoundedCornerShape(12.dp)).padding(12.dp),
                    )
                }
                Spacer(Modifier.height(28.dp))
            }
        }
    }
}

@Composable
private fun QuizTopBar(title: String, home: Boolean, onBack: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier.size(38.dp).clip(CircleShape).background(DancheongColors.HanjiCard).clickable(onClick = onBack),
            contentAlignment = Alignment.Center,
        ) {
            Text(if (home) "✕" else "‹", fontSize = if (home) 16.sp else 24.sp, color = DancheongColors.Meok, fontWeight = FontWeight.Bold)
        }
        Text(title, modifier = Modifier.weight(1f), textAlign = TextAlign.Center, fontFamily = NanumMyeongjo, fontWeight = FontWeight.Bold, fontSize = 17.sp, color = DancheongColors.Meok)
        Spacer(Modifier.size(38.dp))
    }
}

// ---------------------------------------------------------------- 첫 화면

/** 첫 화면 (시안: 역사 퀴즈 / 내 질문 퀴즈 · 통합 퀴즈 / 오답 다시 풀기 / 나의 퀴즈 과정) */
@Composable
private fun QuizHome(state: QuizState, onOpen: (QuizPage) -> Unit) {
    val solved = state.rounds.sumOf { it.items.size }
    val correct = state.rounds.sumOf { it.score }
    val wrong = state.rounds.sumOf { it.wrong.size }

    // 머리 — 주작 레드 띠
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(22.dp))
            .background(Brush.linearGradient(listOf(DancheongColors.JujakBright, DancheongColors.JujakDeep)))
            .padding(horizontal = 20.dp, vertical = 20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("歷史 問答", fontFamily = NanumMyeongjo, fontSize = 12.sp, color = Color.White.copy(alpha = 0.75f), letterSpacing = 3.sp)
                Text("역사 퀴즈", fontFamily = NanumMyeongjo, fontWeight = FontWeight.Bold, fontSize = 26.sp, color = Color.White)
                Text("인물과 나눈 대화, 찾아본 유물·유적으로 복습해요", fontSize = 12.sp, color = Color.White.copy(alpha = 0.85f))
            }
            Seal("問", size = 54.dp, fill = Color.White.copy(alpha = 0.16f), stroke = Color.White.copy(alpha = 0.55f))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            HeroStat("푼 퀴즈", "${state.rounds.size}", Modifier.weight(1f))
            HeroStat("정답률", if (solved > 0) "${correct * 100 / solved}%" else "-", Modifier.weight(1f))
            HeroStat("남은 오답", "$wrong", Modifier.weight(1f))
        }
    }

    // 퀴즈 고르기
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxWidth()) {
        QuizScope.entries.forEach { scope ->
            ModeCard(scope, state.of(scope), Modifier.weight(1f)) { onOpen(QuizPage.Play(scope)) }
        }
    }

    // 오답 다시 풀기
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(50))
            .background(if (wrong > 0) DancheongColors.HanjiCard else DancheongColors.HanjiDim)
            .border(1.5.dp, if (wrong > 0) DancheongColors.Jujak else DancheongColors.Meok.copy(alpha = 0.12f), RoundedCornerShape(50))
            .clickable(enabled = wrong > 0) { onOpen(QuizPage.Wrong) }
            .padding(horizontal = 20.dp, vertical = 15.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        Text("↻  오답 다시 풀기", fontFamily = NanumMyeongjo, fontWeight = FontWeight.Bold, fontSize = 16.sp, color = if (wrong > 0) DancheongColors.Jujak else DancheongColors.MeokSoft.copy(alpha = 0.6f))
        if (wrong > 0) {
            Spacer(Modifier.width(8.dp))
            Text(
                "$wrong",
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                color = Color.White,
                modifier = Modifier.background(DancheongColors.Jujak, RoundedCornerShape(50)).padding(horizontal = 9.dp, vertical = 2.dp),
            )
        }
    }

    // 나의 퀴즈 과정
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 6.dp)) {
        Box(Modifier.size(width = 4.dp, height = 18.dp).background(DancheongColors.Jujak, RoundedCornerShape(2.dp)))
        Spacer(Modifier.width(8.dp))
        Text("나의 퀴즈 과정", fontFamily = NanumMyeongjo, fontWeight = FontWeight.Bold, fontSize = 17.sp, color = DancheongColors.Meok, modifier = Modifier.weight(1f))
        if (state.rounds.isNotEmpty()) Text("${state.rounds.size}회", fontSize = 12.sp, color = DancheongColors.MeokSoft)
    }
    if (state.rounds.isEmpty()) {
        Column(
            modifier = Modifier.fillMaxWidth().background(DancheongColors.HanjiCard, RoundedCornerShape(18.dp)).padding(vertical = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Seal("始", size = 44.dp, fill = DancheongColors.Jujak.copy(alpha = 0.08f), stroke = DancheongColors.Jujak.copy(alpha = 0.35f), color = DancheongColors.Jujak)
            Text("아직 다 푼 퀴즈가 없어요", fontFamily = NanumMyeongjo, fontWeight = FontWeight.Bold, fontSize = 14.sp, color = DancheongColors.Meok)
            Text("퀴즈를 끝까지 풀면 여기에 남아요", fontSize = 12.sp, color = DancheongColors.MeokSoft)
        }
    }
    state.rounds.forEach { r -> RoundRow(r) { onOpen(QuizPage.Review(r.id)) } }
}

@Composable
private fun HeroStat(label: String, value: String, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier.background(Color.White.copy(alpha = 0.14f), RoundedCornerShape(14.dp)).padding(vertical = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(value, fontSize = 18.sp, fontWeight = FontWeight.Bold, color = Color.White)
        Text(label, fontSize = 11.sp, color = Color.White.copy(alpha = 0.8f))
    }
}

@Composable
private fun ModeCard(scope: QuizScope, current: Quiz?, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val going = current?.takeIf { !it.finished && it.items.isNotEmpty() }
    Column(
        modifier = modifier
            .shadow(3.dp, RoundedCornerShape(20.dp), ambientColor = DancheongColors.Jujak.copy(alpha = 0.2f), spotColor = DancheongColors.Jujak.copy(alpha = 0.2f))
            .clip(RoundedCornerShape(20.dp))
            .background(DancheongColors.HanjiCard)
            .clickable(onClick = onClick)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Seal(if (scope == QuizScope.MINE) "我" else "共", size = 40.dp, fill = DancheongColors.Jujak, color = Color.White)
        Column {
            Text(scopeLabel(scope), fontFamily = NanumMyeongjo, fontWeight = FontWeight.Bold, fontSize = 16.sp, color = DancheongColors.Meok)
            Text(if (scope == QuizScope.MINE) "내 대화 · 내 도감" else "모두의 대화 · 도감", fontSize = 11.5.sp, color = DancheongColors.MeokSoft)
        }
        if (going != null) {
            // 푼 만큼 칸을 채운 진행 막대
            Row(horizontalArrangement = Arrangement.spacedBy(3.dp), modifier = Modifier.fillMaxWidth()) {
                repeat(going.items.size) { i ->
                    Box(
                        Modifier.weight(1f).height(5.dp).clip(RoundedCornerShape(50))
                            .background(if (i < going.answered) DancheongColors.Jujak else DancheongColors.Jujak.copy(alpha = 0.12f)),
                    )
                }
            }
            Text("이어서 풀기 ${going.answered}/${going.items.size} →", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = DancheongColors.Jujak)
        } else {
            Text("시작하기 →", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = DancheongColors.Jujak)
        }
    }
}

@Composable
private fun RoundRow(r: QuizRound, onClick: () -> Unit) {
    val perfect = r.score == r.items.size
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(DancheongColors.HanjiCard)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // 점수 원
        Box(
            modifier = Modifier
                .size(50.dp)
                .clip(CircleShape)
                .background(if (perfect) DancheongColors.Jujak else DancheongColors.Jujak.copy(alpha = 0.08f))
                .border(1.5.dp, DancheongColors.Jujak.copy(alpha = if (perfect) 0f else 0.5f), CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Text("${r.score}/${r.items.size}", fontSize = 14.sp, fontWeight = FontWeight.Bold, color = if (perfect) Color.White else DancheongColors.Jujak)
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(scopeLabel(r.scope), fontFamily = NanumMyeongjo, fontWeight = FontWeight.Bold, fontSize = 15.sp, color = DancheongColors.Meok)
            Text(
                when {
                    perfect -> "모두 맞혔어요"
                    r.wrong.isEmpty() -> "오답을 모두 다시 맞혔어요"
                    else -> "오답 ${r.wrong.size}문제 남음"
                },
                fontSize = 11.5.sp,
                color = if (r.wrong.isNotEmpty()) DancheongColors.Jujak else DancheongColors.CheongnokDeep,
            )
        }
        Text(quizTime(r.finishedAt), fontSize = 12.sp, lineHeight = 17.sp, textAlign = TextAlign.End, color = DancheongColors.MeokSoft)
        Text("  ›", fontSize = 20.sp, color = DancheongColors.MeokSoft.copy(alpha = 0.5f))
    }
}

// ---------------------------------------------------------------- 풀기

@Composable
private fun QuizPlay(scope: QuizScope, state: QuizState, busy: Boolean, onNew: () -> Unit, onAnswer: (Int, Int) -> Unit) {
    val q = state.of(scope)
    when {
        busy -> Column(
            modifier = Modifier.fillMaxWidth().background(DancheongColors.HanjiCard, RoundedCornerShape(22.dp)).padding(vertical = 44.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            CircularProgressIndicator(color = DancheongColors.Jujak, strokeWidth = 3.dp)
            Text("퀴즈를 만드는 중이에요", fontFamily = NanumMyeongjo, fontWeight = FontWeight.Bold, fontSize = 15.sp, color = DancheongColors.Meok)
            Text("10~20초 걸려요", fontSize = 12.sp, color = DancheongColors.MeokSoft)
        }
        q == null || q.items.isEmpty() -> Column(
            modifier = Modifier.fillMaxWidth().background(DancheongColors.HanjiCard, RoundedCornerShape(22.dp)).padding(horizontal = 20.dp, vertical = 30.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Seal(if (scope == QuizScope.MINE) "我" else "共", size = 56.dp, fill = DancheongColors.Jujak, color = Color.White)
            Text(scopeLabel(scope), fontFamily = NanumMyeongjo, fontWeight = FontWeight.Bold, fontSize = 19.sp, color = DancheongColors.Meok)
            Text(
                if (scope == QuizScope.MINE) {
                    "내가 인물에게 물었던 대화와 내가 찾아본 유물·인물·유적으로 4지선다 5문제를 만들어요."
                } else {
                    "모든 사용자의 대화와 모두가 찾아본 유물·인물·유적에서 무작위로 골라 4지선다 5문제를 만들어요."
                },
                fontSize = 12.5.sp,
                lineHeight = 18.sp,
                textAlign = TextAlign.Center,
                color = DancheongColors.MeokSoft,
            )
            Spacer(Modifier.height(4.dp))
            RedButton("새 퀴즈 만들기", onClick = onNew)
        }
        else -> QuizRun(q, onAnswer = onAnswer, onNew = onNew)
    }
}

/** 한 문제씩 — 고르면 채점 · 해설, 「다음 문제」로 넘어간다. 다 풀면 결과 */
@Composable
private fun QuizRun(q: Quiz, onAnswer: (Int, Int) -> Unit, onNew: () -> Unit) {
    val firstOpen = q.items.indexOfFirst { it.chosen == null }.let { if (it < 0) q.items.size else it }
    var focus by rememberSaveable(q.id) { mutableIntStateOf(firstOpen) }

    if (focus >= q.items.size) {
        QuizResult(q.score, q.items.size)
        RedButton("새 퀴즈 만들기", onClick = onNew)
        SectionLabel("문제 다시 보기")
        q.items.forEachIndexed { i, item -> QuestionCard(i + 1, q.items.size, item, item.chosen, item.answer, item.explanation, onChoose = null) }
        return
    }

    val item = q.items[focus]
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("문제 ${focus + 1}", fontFamily = NanumMyeongjo, fontWeight = FontWeight.Bold, fontSize = 15.sp, color = DancheongColors.Jujak)
        Text(" / ${q.items.size}", fontSize = 13.sp, color = DancheongColors.MeokSoft, modifier = Modifier.weight(1f))
        Text("맞힌 문제 ${q.score}", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = DancheongColors.CheongnokDeep)
    }
    Row(horizontalArrangement = Arrangement.spacedBy(5.dp), modifier = Modifier.fillMaxWidth()) {
        q.items.forEachIndexed { i, it ->
            val c = when {
                it.correct == true -> DancheongColors.Cheongnok
                it.correct == false -> DancheongColors.Jujak
                i == focus -> DancheongColors.Jujak.copy(alpha = 0.45f)
                else -> DancheongColors.Meok.copy(alpha = 0.1f)
            }
            Box(Modifier.weight(1f).height(6.dp).clip(RoundedCornerShape(50)).background(c))
        }
    }
    QuestionCard(focus + 1, q.items.size, item, item.chosen, item.answer, item.explanation, onChoose = { onAnswer(focus, it) })
    if (item.chosen != null) {
        RedButton(if (focus + 1 < q.items.size) "다음 문제 →" else "결과 보기", onClick = { focus += 1 })
    }
}

@Composable
private fun QuizResult(score: Int, total: Int) {
    val pct = if (total > 0) score * 100 / total else 0
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(22.dp))
            .background(Brush.linearGradient(listOf(DancheongColors.JujakBright, DancheongColors.JujakDeep)))
            .padding(vertical = 26.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(contentAlignment = Alignment.Center, modifier = Modifier.size(104.dp)) {
            CircularProgressIndicator(
                progress = { pct / 100f },
                modifier = Modifier.fillMaxSize(),
                color = Color.White,
                trackColor = Color.White.copy(alpha = 0.2f),
                strokeWidth = 7.dp,
            )
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text("$score/$total", fontSize = 26.sp, fontWeight = FontWeight.Bold, color = Color.White)
                Text("$pct%", fontSize = 12.sp, color = Color.White.copy(alpha = 0.8f))
            }
        }
        Text(
            when {
                score == total -> "모두 맞혔어요!"
                pct >= 60 -> "잘했어요! 틀린 문제는 오답 노트에 담았어요"
                else -> "틀린 문제는 「오답 다시 풀기」로 다시 풀어 보세요"
            },
            fontFamily = NanumMyeongjo,
            fontWeight = FontWeight.Bold,
            fontSize = 14.sp,
            color = Color.White,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(horizontal = 16.dp),
        )
        Text("나의 퀴즈 과정에 저장했어요", fontSize = 11.5.sp, color = Color.White.copy(alpha = 0.75f))
    }
}

// ---------------------------------------------------------------- 다시 보기 · 오답

@Composable
private fun QuizReview(r: QuizRound) {
    Text("${scopeLabel(r.scope)} · ${quizTime(r.finishedAt).replace('\n', ' ')}", fontSize = 12.sp, color = DancheongColors.MeokSoft)
    QuizResult(r.score, r.items.size)
    SectionLabel("문제 다시 보기")
    r.items.forEachIndexed { i, item ->
        QuestionCard(
            number = i + 1,
            total = r.items.size,
            item = item,
            chosen = item.chosen,
            answer = item.answer,
            explanation = item.explanation,
            note = if (item.correct == false && r.resolved.getOrNull(i) == true) "✓ 오답 다시 풀기에서 맞혔어요" else null,
            onChoose = null,
        )
    }
}

@Composable
private fun QuizWrong(rounds: List<QuizRound>, retries: Map<String, Pair<Int, QuizRetry>>, onRetry: (QuizRound, Int, Int) -> Unit) {
    // 이번에 다시 푼 문제는 맞혔어도 결과를 보여 주려고 목록에 남긴다
    val list = rounds.flatMap { r ->
        r.items.indices.filter { r.items[it].correct == false && (r.resolved.getOrNull(it) != true || "${r.id}:$it" in retries) }.map { r to it }
    }
    Row(
        modifier = Modifier.fillMaxWidth().background(DancheongColors.Jujak.copy(alpha = 0.07f), RoundedCornerShape(16.dp)).padding(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Seal("誤", size = 36.dp, fill = DancheongColors.Jujak, color = Color.White)
        Spacer(Modifier.width(12.dp))
        Text("틀렸던 문제를 다시 풀어요. 맞히면 오답 목록에서 빠져요.", fontSize = 12.5.sp, lineHeight = 18.sp, color = DancheongColors.Meok)
    }
    if (list.isEmpty()) {
        Text("다시 풀 오답이 없어요 👏", fontFamily = NanumMyeongjo, fontWeight = FontWeight.Bold, fontSize = 15.sp, color = DancheongColors.CheongnokDeep, modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center)
    }
    list.forEachIndexed { n, (r, i) ->
        val item = r.items[i]
        val tried = retries["${r.id}:$i"]
        QuestionCard(
            number = n + 1,
            total = list.size,
            item = item,
            chosen = tried?.first,
            // 다시 고르기 전에는 정답을 숨긴다
            answer = tried?.second?.answer,
            explanation = tried?.second?.explanation,
            note = "${scopeLabel(r.scope)} · ${quizTime(r.finishedAt).replace('\n', ' ')} · 그때 고른 답 ${item.chosen?.let { CHOICE_MARKS[it] } ?: "-"}",
            onChoose = if (tried == null) { c -> onRetry(r, i, c) } else null,
        )
    }
}

// ---------------------------------------------------------------- 문제 카드 · 공통

/** 문제 한 장 — [answer] 가 있으면 채점된 모습, [onChoose] 가 있으면 보기를 고를 수 있다 */
@Composable
private fun QuestionCard(
    number: Int,
    total: Int,
    item: QuizItem,
    chosen: Int?,
    answer: Int?,
    explanation: String?,
    note: String? = null,
    onChoose: ((Int) -> Unit)?,
) {
    val graded = answer != null
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .shadow(2.dp, RoundedCornerShape(22.dp), ambientColor = DancheongColors.Meok.copy(alpha = 0.15f), spotColor = DancheongColors.Meok.copy(alpha = 0.15f))
            .clip(RoundedCornerShape(22.dp))
            .background(DancheongColors.HanjiCard)
            .padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "Q$number",
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                color = Color.White,
                modifier = Modifier.background(DancheongColors.Jujak, RoundedCornerShape(8.dp)).padding(horizontal = 8.dp, vertical = 3.dp),
            )
            if (item.figureName.isNotBlank()) {
                Spacer(Modifier.width(8.dp))
                Text(item.figureName, fontSize = 12.sp, color = DancheongColors.MeokSoft, maxLines = 1, modifier = Modifier.weight(1f))
            } else {
                Spacer(Modifier.weight(1f))
            }
            if (total > 1) Text("$number/$total", fontSize = 11.sp, color = DancheongColors.MeokSoft.copy(alpha = 0.7f))
        }
        Text(item.question, fontFamily = NanumMyeongjo, fontWeight = FontWeight.Bold, fontSize = 17.sp, lineHeight = 25.sp, color = DancheongColors.Meok)
        note?.let { Text(it, fontSize = 11.5.sp, color = DancheongColors.MeokSoft) }
        Spacer(Modifier.height(2.dp))
        item.choices.forEachIndexed { c, choice ->
            val isAnswer = graded && answer == c
            val isWrongPick = graded && chosen == c && answer != c
            val border = when {
                isAnswer -> DancheongColors.Cheongnok
                isWrongPick -> DancheongColors.Jujak
                else -> DancheongColors.Meok.copy(alpha = 0.1f)
            }
            val bg = when {
                isAnswer -> DancheongColors.Cheongnok.copy(alpha = 0.12f)
                isWrongPick -> DancheongColors.Jujak.copy(alpha = 0.09f)
                else -> DancheongColors.Hanji
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(bg)
                    .border(1.5.dp, border, RoundedCornerShape(14.dp))
                    .clickable(enabled = !graded && onChoose != null) { onChoose?.invoke(c) }
                    .padding(horizontal = 12.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(26.dp)
                        .clip(CircleShape)
                        .background(
                            when {
                                isAnswer -> DancheongColors.Cheongnok
                                isWrongPick -> DancheongColors.Jujak
                                else -> DancheongColors.HanjiCard
                            },
                        )
                        .border(1.dp, if (isAnswer || isWrongPick) Color.Transparent else DancheongColors.Meok.copy(alpha = 0.15f), CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        when {
                            isAnswer -> "✓"
                            isWrongPick -> "✕"
                            else -> "${c + 1}"
                        },
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        color = if (isAnswer || isWrongPick) Color.White else DancheongColors.MeokSoft,
                    )
                }
                Spacer(Modifier.width(10.dp))
                Text(choice, fontSize = 14.sp, lineHeight = 20.sp, color = DancheongColors.Meok, modifier = Modifier.weight(1f))
                if (isAnswer) Text("정답", fontSize = 11.5.sp, fontWeight = FontWeight.Bold, color = DancheongColors.CheongnokDeep)
                if (isWrongPick) Text("내 답", fontSize = 11.5.sp, fontWeight = FontWeight.Bold, color = DancheongColors.Jujak)
            }
        }
        explanation?.takeIf { it.isNotBlank() }?.let {
            Row(Modifier.fillMaxWidth().background(DancheongColors.HanjiDim, RoundedCornerShape(14.dp)).padding(12.dp)) {
                Text("풀이", fontSize = 11.5.sp, fontWeight = FontWeight.Bold, color = DancheongColors.Hwangto, modifier = Modifier.padding(end = 8.dp, top = 1.dp))
                Text(it, fontSize = 12.5.sp, lineHeight = 19.sp, color = DancheongColors.MeokSoft)
            }
        }
    }
}

/** 도장 모양 한자 표식 */
@Composable
private fun Seal(text: String, size: Dp, fill: Color, stroke: Color = Color.Transparent, color: Color = Color.White) {
    Box(
        modifier = Modifier.size(size).clip(RoundedCornerShape(size / 4)).background(fill).border(1.5.dp, stroke, RoundedCornerShape(size / 4)),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, fontFamily = NanumMyeongjo, fontWeight = FontWeight.Bold, fontSize = (size.value * 0.48f).sp, color = color)
    }
}

@Composable
private fun RedButton(label: String, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .shadow(4.dp, RoundedCornerShape(50), ambientColor = DancheongColors.Jujak, spotColor = DancheongColors.Jujak)
            .clip(RoundedCornerShape(50))
            .background(Brush.horizontalGradient(listOf(DancheongColors.JujakBright, DancheongColors.Jujak)))
            .clickable(onClick = onClick)
            .padding(vertical = 15.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(text, fontFamily = NanumMyeongjo, fontWeight = FontWeight.Bold, fontSize = 15.sp, color = DancheongColors.Meok, modifier = Modifier.padding(top = 6.dp))
}

private const val CHOICE_MARKS = "①②③④"

private fun scopeLabel(scope: QuizScope) = if (scope == QuizScope.MINE) "내 질문 퀴즈" else "통합 퀴즈"

private val QUIZ_TIME = DateTimeFormatter.ofPattern("yyyy년 M월 d일\nH시 m분")

/** 서버 시각(ISO-8601) → 폰 시간대의 「2026년 11월 28일 \n 14시 22분」 */
private fun quizTime(iso: String): String =
    runCatching { QUIZ_TIME.format(Instant.parse(iso).atZone(ZoneId.systemDefault())) }.getOrDefault(iso.take(10))

@Preview(showBackground = true, backgroundColor = 0xFFF4EAD9)
@Composable
private fun QuizHomePreview() {
    val items = listOf(
        QuizItem("정약용이 수원 화성을 쌓을 때 만든 기구는?", listOf("거중기", "자격루", "측우기", "혼천의"), "정약용", chosen = 0, answer = 0, explanation = "도르래로 무거운 돌을 들었어요."),
        QuizItem("백자 달항아리는 어느 시대 유물인가요?", listOf("고려", "조선", "삼국", "근대"), "백자 달항아리", chosen = 0, answer = 1, explanation = "조선 18세기 백자예요."),
    )
    YeoksadamTheme {
        Column(Modifier.background(DancheongColors.Hanji).padding(18.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            QuizHome(
                QuizState(
                    mine = Quiz("m", items.map { it.copy(chosen = null, answer = null, explanation = null) }, score = 0, answered = 0),
                    rounds = listOf(QuizRound("r1", QuizScope.MINE, "2026-11-28T05:22:00Z", items, score = 1, resolved = listOf(false, false))),
                ),
                onOpen = {},
            )
        }
    }
}
