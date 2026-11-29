package com.samdori93.yeoksadam.feature.voice.viewmodel

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.navigation.toRoute
import com.samdori93.yeoksadam.core.common.result.Result
import com.samdori93.yeoksadam.core.domain.model.ChatMessage
import com.samdori93.yeoksadam.core.domain.model.NearbyFigure
import com.samdori93.yeoksadam.core.domain.model.Role
import com.samdori93.yeoksadam.core.domain.repository.ChatRepository
import com.samdori93.yeoksadam.core.domain.usecase.GetFigureWithSiteUseCase
import com.samdori93.yeoksadam.feature.voice.navigation.Voice
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale
import java.util.UUID
import javax.inject.Inject

enum class VoiceStatus { IDLE, LISTENING, THINKING, SPEAKING }

data class VoiceUiState(
    val figure: NearbyFigure? = null,
    /** 대화 기록 (텍스트 대화와 공유) — 기록이 없으면 첫인사 한 줄 */
    val lines: List<ChatMessage> = emptyList(),
    val status: VoiceStatus = VoiceStatus.IDLE,
    /** 듣는 중인 내 말 (실시간 자막) */
    val partial: String = "",
    /** 말하는 중인 줄과 지금까지 보여 줄 글자 수 (음성에 맞춰 한 글자씩) */
    val speakingText: String? = null,
    val revealed: Int = 0,
    /** 연속 대화: 답을 마치면 다시 듣기 */
    val conversing: Boolean = false,
    val muted: Boolean = false,
    /** 저장하지 않는 안내 (오류·권한) */
    val notice: String? = null,
    /** 이어 온 대화면 마지막으로 이야기한 기록이 있다는 표시 */
    val resumed: Boolean = false,
)

/**
 * 인물과 마주 보는 AR 대화 (웹앱 talk 화면과 같은 흐름).
 * 마이크 → 음성 인식(실시간 자막) → 서버 답변 → 인물 목소리(서버 Azure, 실패 시 기기 TTS) + 자막 → 다시 듣기.
 * 대화는 텍스트 대화와 같은 기록(Room)에 저장된다.
 */
@HiltViewModel
class VoiceViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    @ApplicationContext private val context: Context,
    private val chatRepository: ChatRepository,
    getFigure: GetFigureWithSiteUseCase,
) : ViewModel() {

    val figureId: String = savedStateHandle.toRoute<Voice>().figureId

    private val _uiState = MutableStateFlow(VoiceUiState())
    val uiState: StateFlow<VoiceUiState> = _uiState.asStateFlow()

    private var recognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var player: MediaPlayer? = null
    private var speakJob: Job? = null
    /** 들어올 때 인물이 먼저 건넨 인사 (저장하지 않고, 그때까지의 대화 바로 뒤에 둔다) */
    private var hello: ChatMessage? = null

    /** 인사를 건넬 때까지 있던 대화 수 — 인사는 이 뒤에 끼운다 */
    private var helloAfter = 0

    /** 인물 · 지난 대화를 다 읽었는지, 화면에 인물이 나타났는지, 이미 인사했는지 */
    private var loaded = false
    private var shown = false
    private var greeted = false

    init {
        openDeviceVoice(GOOGLE_TTS)
        viewModelScope.launch {
            val nf = getFigure(figureId)
            _uiState.update { it.copy(figure = nf) }
            val history = chatRepository.getChatHistory(figureId).first()
            _uiState.update { it.copy(lines = history, resumed = history.isNotEmpty()) }
            loaded = true
            // 인물이 이미 화면에 나타났으면 바로 말을 건다 (아니면 나타날 때 [onFigureShown])
            if (shown) greet()
            chatRepository.getChatHistory(figureId).collect { list ->
                _uiState.update { it.copy(lines = withHello(list)) }
            }
        }
    }

    /**
     * 인물이 화면에 나타났다 — AR 은 카메라 화면에 3D 인물이 세워져 보일 때, 2D · 초상화는 화면이 열릴 때.
     * 이때 처음 한 번 인물이 먼저 말을 건다 (처음 만남 · 다시 만남 · 유적 현장인지에 따라).
     */
    fun onFigureShown() {
        shown = true
        if (loaded) greet()
    }

    private fun greet() {
        if (greeted) return
        val nf = _uiState.value.figure ?: return
        greeted = true
        val history = _uiState.value.lines
        val h = ChatMessage(Role.FIGURE, greeting(nf, returning = history.isNotEmpty()))
        hello = h
        helloAfter = history.size
        _uiState.update { it.copy(lines = history + h) }
        speak(h.text)
    }

    /** 마이크: 연속 대화 시작 / 멈춤 */
    fun onMic() {
        val s = _uiState.value
        if (s.conversing || s.status == VoiceStatus.LISTENING) {
            _uiState.update { it.copy(conversing = false) }
            recognizer?.cancel()
            stopSpeaking()
            _uiState.update { it.copy(status = VoiceStatus.IDLE, partial = "") }
            return
        }
        _uiState.update { it.copy(conversing = true, notice = null) }
        if (s.status == VoiceStatus.IDLE || s.status == VoiceStatus.SPEAKING) {
            stopSpeaking()
            startListening()
        }
    }

    /** 글로 묻기 */
    fun onType(text: String) {
        val q = text.trim()
        if (q.isEmpty() || _uiState.value.status == VoiceStatus.THINKING) return
        stopSpeaking()
        ask(q)
    }

    fun onMute() {
        val muted = !_uiState.value.muted
        _uiState.update { it.copy(muted = muted) }
        if (muted) stopSpeaking()
    }

    /** 이 인물과 새로 시작 */
    fun onReset() {
        viewModelScope.launch {
            stopSpeaking()
            chatRepository.clearHistory(figureId)
            val nf = _uiState.value.figure ?: return@launch
            val h = ChatMessage(Role.FIGURE, greeting(nf, returning = false))
            greeted = true
            hello = h
            helloAfter = 0
            _uiState.update { it.copy(lines = listOf(h), resumed = false) }
            speak(h.text)
        }
    }

    fun onPermissionDenied() {
        _uiState.update { it.copy(conversing = false, notice = "마이크 권한이 없어요. ⌨ 버튼으로 글을 입력해 주세요.") }
    }

    private fun ask(question: String) {
        _uiState.update { it.copy(status = VoiceStatus.THINKING, partial = "", notice = null) }
        viewModelScope.launch {
            var reply: ChatMessage? = null
            chatRepository.sendMessage(figureId, question).collect { reply = it }
            val r = reply ?: return@launch
            if (r.system) {
                _uiState.update { it.copy(status = VoiceStatus.IDLE, notice = r.text, conversing = false) }
                return@launch
            }
            speak(r.text)
        }
    }

    private fun speak(text: String) {
        speakJob?.cancel()
        speakJob = viewModelScope.launch {
            _uiState.update { it.copy(status = VoiceStatus.SPEAKING, speakingText = text, revealed = 0) }
            if (_uiState.value.muted) {
                revealByTime(text, (text.length / CHARS_PER_SEC * 1000).toLong())
            } else {
                val played = playServerVoice(text)
                if (!played) speakWithDevice(text)
            }
            _uiState.update { it.copy(status = VoiceStatus.IDLE, speakingText = null) }
            if (_uiState.value.conversing) {
                delay(600)
                if (_uiState.value.conversing && _uiState.value.status == VoiceStatus.IDLE) startListening()
            }
        }
    }

    /** 서버 신경망 음성 — 재생 위치에 맞춰 자막을 드러낸다 */
    private suspend fun playServerVoice(text: String): Boolean {
        val bytes = (chatRepository.speech(figureId, text) as? Result.Success)?.data ?: return false
        val file = File(context.cacheDir, "voice-${UUID.randomUUID()}.mp3").apply { writeBytes(bytes) }
        val done = CompletableDeferred<Unit>()
        val mp = try {
            MediaPlayer().apply {
                setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                setDataSource(file.absolutePath)
                setOnCompletionListener { done.complete(Unit) }
                setOnErrorListener { _, _, _ ->
                    done.complete(Unit)
                    true
                }
                prepare()
                start()
            }
        } catch (e: Exception) {
            file.delete()
            return false
        }
        player = mp
        try {
            while (!done.isCompleted) {
                val dur = mp.duration.coerceAtLeast(1)
                val pos = runCatching { mp.currentPosition }.getOrDefault(0)
                _uiState.update { it.copy(revealed = (text.length * pos / dur.toFloat() * 1.08f).toInt().coerceAtMost(text.length)) }
                delay(80)
            }
        } finally {
            runCatching { mp.release() }
            player = null
            file.delete()
        }
        _uiState.update { it.copy(revealed = text.length) }
        return true
    }

    /** 기기 음성 (서버 음성을 못 받았을 때) */
    private suspend fun speakWithDevice(text: String) {
        val engine = tts
        if (engine == null || !ttsReady) {
            revealByTime(text, (text.length / CHARS_PER_SEC * 1000).toLong())
            return
        }
        val done = CompletableDeferred<Unit>()
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) = Unit
            override fun onDone(utteranceId: String?) {
                done.complete(Unit)
            }

            @Deprecated("deprecated")
            override fun onError(utteranceId: String?) {
                done.complete(Unit)
            }
        })
        applyDeviceVoice(engine)
        engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, "reply")
        val start = System.currentTimeMillis()
        while (!done.isCompleted) {
            val n = ((System.currentTimeMillis() - start) / 1000f * CHARS_PER_SEC).toInt()
            _uiState.update { it.copy(revealed = n.coerceAtMost(text.length)) }
            delay(80)
        }
        _uiState.update { it.copy(revealed = text.length) }
    }

    /**
     * 기기 음성 엔진을 연다 — 남성·여성 한국어 음성을 이름으로 고를 수 있는 구글 음성을 먼저, 없으면 기기 기본 엔진.
     * (삼성 기본 엔진은 음성 이름으로 성별을 알 수 없다)
     */
    private fun openDeviceVoice(engine: String?) {
        tts = TextToSpeech(context, { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.language = Locale.KOREAN
                ttsReady = true
            } else if (engine != null) {
                tts?.shutdown()
                openDeviceVoice(null)
            }
        }, engine)
    }

    /**
     * 기기 음성을 이 인물에 맞춘다 (서버 인물 음성이 안 될 때도 인물마다 다르게 들리도록).
     *  - 목소리: 기기에 있는 한국어 음성 가운데 남성/여성을 고르고, 같은 성별이 여럿이면 인물마다 다른 것
     *  - 높낮이 · 빠르기: 인물 종류(임금은 낮고 느리게, 장수는 낮고 힘차게, 여인은 높게) + 나이(노년은 더 낮고 느리게) + 인물별 차이
     */
    private fun applyDeviceVoice(engine: TextToSpeech) {
        val f = _uiState.value.figure?.figure ?: return
        val seed = (f.id.hashCode() and Int.MAX_VALUE)
        val female = f.style == "lady"

        runCatching {
            val korean = engine.voices.orEmpty()
                .filter { it.locale.language == "ko" && !it.features.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) }
                .sortedBy { it.name }
            // 구글 음성 이름: ko-kr-x-ism · kob = 여성, koc · kod = 남성 (다른 엔진은 이름으로 알 수 없어 그대로 둔다)
            val wanted = korean.filter { v -> (if (female) FEMALE_VOICES else MALE_VOICES).any { v.name.contains(it, ignoreCase = true) } }
            wanted.takeIf { it.isNotEmpty() }?.let { engine.voice = it[seed % it.size] }
        }

        val (basePitch, baseRate) = when (f.style) {
            "king" -> 0.80f to 0.88f
            "general" -> 0.78f to 0.98f
            "lady" -> 1.10f to 0.95f
            "guide" -> 1.00f to 1.00f
            else -> 0.90f to 0.92f
        }
        val born = Regex("\\d{4}").find(f.years)?.value?.toIntOrNull()
        val age = born?.let { b -> f.died?.let { it - b } }
        val old = age != null && age >= OLD_AGE
        // 인물별로 조금씩 다르게 (-0.04 ~ +0.04)
        val jitter = ((seed % 9) - 4) / 100f
        engine.setPitch((basePitch + jitter - if (old) 0.06f else 0f).coerceIn(0.6f, 1.3f))
        engine.setSpeechRate((baseRate - if (old) 0.06f else 0f).coerceIn(0.7f, 1.1f))
    }

    private suspend fun revealByTime(text: String, ms: Long) {
        val start = System.currentTimeMillis()
        while (System.currentTimeMillis() - start < ms) {
            _uiState.update { it.copy(revealed = (text.length * (System.currentTimeMillis() - start) / ms.toFloat()).toInt()) }
            delay(80)
        }
        _uiState.update { it.copy(revealed = text.length) }
    }

    private fun stopSpeaking() {
        speakJob?.cancel()
        runCatching { player?.stop() }
        runCatching { player?.release() }
        player = null
        tts?.stop()
        _uiState.update { if (it.status == VoiceStatus.SPEAKING) it.copy(status = VoiceStatus.IDLE, speakingText = null) else it }
    }

    private fun startListening() {
        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            _uiState.update { it.copy(conversing = false, notice = "이 기기는 음성 인식을 지원하지 않아요. ⌨ 버튼으로 글을 입력해 주세요.") }
            return
        }
        recognizer?.destroy()
        recognizer = SpeechRecognizer.createSpeechRecognizer(context).apply { setRecognitionListener(listener) }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ko-KR")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        }
        _uiState.update { it.copy(status = VoiceStatus.LISTENING, partial = "") }
        recognizer?.startListening(intent)
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) = Unit
        override fun onBeginningOfSpeech() = Unit
        override fun onRmsChanged(rmsdB: Float) = Unit
        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEndOfSpeech() = Unit

        override fun onError(error: Int) {
            // 말이 없으면 연속 대화를 멈춘다
            _uiState.update { it.copy(status = VoiceStatus.IDLE, partial = "", conversing = false) }
        }

        override fun onPartialResults(partialResults: Bundle?) {
            val text = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
            if (text.isNotBlank()) _uiState.update { it.copy(partial = text) }
        }

        override fun onResults(results: Bundle?) {
            val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
            if (text.isBlank()) {
                _uiState.update { it.copy(status = VoiceStatus.IDLE, partial = "", conversing = false) }
                return
            }
            ask(text)
        }

        override fun onEvent(eventType: Int, params: Bundle?) = Unit
    }

    /** 웹앱과 같은 첫인사 */
    /** 그때까지의 대화 + 인물이 먼저 건넨 인사 + 그 뒤의 대화 */
    private fun withHello(list: List<ChatMessage>): List<ChatMessage> {
        val h = hello ?: return list
        val at = helloAfter.coerceAtMost(list.size)
        return list.take(at) + h + list.drop(at)
    }

    /**
     * 인물이 먼저 건네는 말 — 유적 현장([AT_SITE_M] 안)이면 그 자리를 짚고, 전에 나눈 대화가 있으면 다시 반긴다.
     * 말씨는 인물 종류(임금 · 장수 · 여인 · 선비 · 해설사)를 따른다.
     */
    private fun greeting(nf: NearbyFigure, returning: Boolean): String {
        val site = nf.site.name
        val here = nf.distanceM in 0f..AT_SITE_M
        return when (nf.figure.style) {
            "guide" -> when {
                returning -> "다시 오셨네요. 지난번 이야기에 이어 ${site}의 무엇이 더 궁금하세요?"
                here -> "${site}에 잘 오셨어요. 저는 이곳을 안내하는 해설사입니다. 지금 서 계신 곳에 얽힌 이야기부터 들려드릴까요?"
                else -> "어서 오세요. 저는 ${josa(site, "을", "를")} 안내하는 해설사입니다. 궁금한 것을 편하게 물어보세요."
            }
            "king" -> when {
                returning -> "그대가 또 왔구나. 지난번에 나눈 이야기는 잘 새겨 두었느냐? 오늘은 무엇이 궁금한고?"
                here -> "그대가 ${site}까지 나를 찾아왔구나. 이곳은 과인에게도 뜻깊은 곳이니라. 무엇이 궁금한고?"
                else -> "그대가 ${josa(site, "을", "를")} 찾아왔구나. 무엇이 궁금한고?"
            }
            "general" -> when {
                returning -> "다시 왔구려. 지난 이야기에 이어 무엇을 묻고 싶소?"
                here -> "${site}에 잘 왔소. 이곳에 얽힌 일을 들려주겠네. 무엇이 궁금하오?"
                else -> "어서 오시오. 무엇이든 물어보시오."
            }
            "lady" -> when {
                returning -> "또 뵙는군요. 지난번 이야기에 이어 무엇을 나눠 볼까요?"
                here -> "${site}에서 뵙게 되어 반갑습니다. 이곳에 깃든 이야기를 들려드릴까요?"
                else -> "어서 오세요. ${site}에서 뵙게 되어 반갑습니다."
            }
            else -> when {
                returning -> "다시 찾아오셨구려. 지난번 이야기에 이어 무엇이 궁금하오?"
                here -> "${site}까지 잘 오셨소. 이곳에 얽힌 이야기를 들려드리리다. 무엇이 궁금하시오?"
                else -> "어서 오시게. ${site}에는 들러보셨는가?"
            }
        }
    }

    private fun josa(word: String, withBatchim: String, without: String): String {
        val last = word.lastOrNull { it in '가'..'힣' } ?: return word + without
        return word + if ((last - '가') % 28 != 0) withBatchim else without
    }

    override fun onCleared() {
        stopSpeaking()
        recognizer?.destroy()
        tts?.shutdown()
    }

    private companion object {
        /** 한국어 음성 대략적인 속도(글자/초) — 기기 음성 자막용 */
        const val CHARS_PER_SEC = 7f

        const val GOOGLE_TTS = "com.google.android.tts"

        /** 기기(구글) 한국어 음성 이름의 성별 */
        val MALE_VOICES = listOf("koc", "kod")
        val FEMALE_VOICES = listOf("ism", "kob")

        /** 이 나이 이상 살았으면 노년 목소리로 (더 낮고 느리게) */
        const val OLD_AGE = 65

        /** 이 거리 안이면 유적 현장에 와 있다고 보고 그 자리를 짚어 인사한다 (지오펜스 도착 반경과 같음) */
        const val AT_SITE_M = 150f
    }
}
