package com.samdori93.yeoksadam.core.network.worker

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import okhttp3.RequestBody
import okhttp3.ResponseBody
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.Header
import retrofit2.http.POST
import retrofit2.http.PUT
import retrofit2.http.Path
import retrofit2.http.Query
import retrofit2.http.Streaming
import retrofit2.http.Url

/**
 * 역사담 대화·음성·인식 서버 (Cloudflare Worker, BuildConfig.WORKER_BASE_URL).
 * 웹앱과 같은 서버를 쓰며, 앱은 X-App-Key 헤더로 들어간다([AppKeyInterceptor]).
 */
interface WorkerApi {
    /** 기본 대화 — 인물에 연결된 유적 설명을 근거로 */
    @POST("chat")
    suspend fun chat(@Body body: TalkBody): TalkResponse

    /** RAG 대화 — 질문마다 유적 자료를 검색해 근거로, 출처 표시 */
    @POST("rag")
    suspend fun rag(@Body body: TalkBody): TalkResponse

    /** 인물 목소리 (Azure 신경망 음성, audio/mpeg) */
    @Streaming
    @POST("tts")
    suspend fun tts(@Body body: TtsBody): ResponseBody

    /** 사진 속 문화재 판별 (Claude 비전) */
    @POST("vision")
    suspend fun vision(@Body body: VisionBody): VisionResponse

    /** 외부 RAG 서버 (historydam backend: POST /v1/chat {figureId, question}) */
    @POST
    suspend fun external(@Url url: String, @Body body: ExternalBody): ExternalResponse

    // ---------- 서버 저장소 (3D 모델 · RAG 자료 · 외부 RAG 인물 설정) ----------
    @GET("store/models.json")
    suspend fun storeModels(): StoreModelsDto

    @GET("store/docs.json")
    suspend fun storeDocs(): StoreDocsDto

    @GET("store/personas.json")
    suspend fun storePersonas(): StorePersonasDto

    /** 인물에 연결된 업로드 자료 조각 (백엔드 RAG 참고 자료) */
    @GET("store/context/{figureId}")
    suspend fun storeContext(@Path("figureId") figureId: String): StoreContextDto

    /** 3D 모델 내려받기 — [fileName] 은 「이순신.glb」 처럼 확장자 포함 */
    @Streaming
    @GET("model/{fileName}")
    suspend fun model(@Path("fileName") fileName: String): ResponseBody

    @PUT("model/{fileName}")
    suspend fun putModel(
        @Path("fileName") fileName: String,
        @Header("X-Content-SHA256") sha256: String,
        @Header("X-Height-M") heightM: String?,
        @Body body: RequestBody,
    ): StorePutDto

    // ---------- 전체 사용자 공용 유사 역사 질문 캐시 ----------
    @GET("shared-cache")
    suspend fun sharedCache(@Query("figureId") figureId: String): SharedCacheResponseDto

    @POST("shared-cache")
    suspend fun putSharedCache(@Body body: SharedCacheUpBody): OkDto

    // ---------- 회원 · 사용자별 저장 · 퀴즈 ----------
    @POST("auth/signup")
    suspend fun signup(@Body body: SignupBody): AuthDto

    @POST("auth/login")
    suspend fun login(@Body body: LoginBody): AuthDto

    @POST("auth/logout")
    suspend fun logout(): OkDto

    @GET("me")
    suspend fun me(): MeDto

    /** 질문·답 기록. RAG 근거 없이 답했으면 서버가 이 사용자의 RAG 자료로 배운다 */
    @POST("me/log")
    suspend fun log(@Body body: LogBody): LogDto

    @GET("me/context/{figureId}")
    suspend fun meContext(@Path("figureId") figureId: String): StoreContextDto

    /** 서버에 저장된 내 대화 기록 (다른 기기에서 로그인했을 때 되살리기) */
    @GET("me/chats")
    suspend fun meChats(): MeChatsDto

    /** 서버에 저장된 내 도감 */
    @GET("me/discoveries")
    suspend fun meDiscoveries(): MeDiscoveriesDto

    /** 폰의 도감을 통째로 보낸다 — 서버가 새로 찾은 것만 더한다 (모두의 랜덤 퀴즈 재료) */
    @POST("me/discoveries")
    suspend fun putDiscoveries(@Body body: DiscoveriesBody): SavedDto

    @GET("me/quiz")
    suspend fun quiz(): QuizStateDto

    @POST("me/quiz")
    suspend fun newQuiz(@Body body: NewQuizBody): QuizStateDto

    @POST("me/quiz/answer")
    suspend fun answerQuiz(@Body body: QuizAnswerBody): QuizAnswerDto

    /** 오답 다시 풀기 — 맞히면 그 문제는 오답 목록에서 빠진다 */
    @POST("me/quiz/retry")
    suspend fun retryQuiz(@Body body: QuizRetryBody): QuizRetryDto

    @PUT("doc/{fileName}")
    suspend fun putDoc(
        @Path("fileName") fileName: String,
        @Body body: RequestBody,
    ): StorePutDto
}

@Serializable
data class SharedCitationDto(
    val source: String = "",
    val excerpt: String = "",
    val refId: String? = null,
)

@Serializable
data class SharedCacheItemDto(
    val question: String = "",
    val answer: String = "",
    val citations: List<SharedCitationDto> = emptyList(),
)

@Serializable
data class SharedCacheResponseDto(
    val items: List<SharedCacheItemDto> = emptyList(),
)

@Serializable
data class SharedCacheUpBody(
    val figureId: String,
    val question: String,
    val answer: String,
    val citations: List<SharedCitationDto> = emptyList(),
)

@Serializable
data class StoreModelDto(
    val name: String,
    val key: String,
    val id: String? = null,
    val size: Long = 0,
    val sha256: String = "",
    val heightM: Float = 1.65f,
    val uploadedAt: String = "",
)

@Serializable
data class StoreModelsDto(val models: List<StoreModelDto> = emptyList())

@Serializable
data class StoreRefDto(val id: String, val name: String)

@Serializable
data class StoreDocDto(
    val name: String,
    val key: String,
    val size: Long = 0,
    val sha256: String = "",
    val uploadedAt: String = "",
    val target: StoreRefDto? = null,
    val link: StoreRefDto? = null,
)

@Serializable
data class StoreDocsDto(val docs: List<StoreDocDto> = emptyList())

@Serializable
data class StorePersonaDto(
    val name: String,
    val era: String = "",
    val maxYear: Int = 2026,
    val keyword: String,
    val persona: String,
)

@Serializable
data class StorePersonasDto(val figures: Map<String, StorePersonaDto> = emptyMap())

@Serializable
data class StoreChunkDto(val source: String = "", val text: String = "")

@Serializable
data class StoreContextDto(val chunks: List<StoreChunkDto> = emptyList())

@Serializable
data class StorePutDto(val warning: String? = null, val error: String? = null)

@Serializable
data class SignupBody(val id: String, val password: String, val name: String)

@Serializable
data class LoginBody(val id: String, val password: String)

@Serializable
data class UserDto(val id: String, val name: String, val createdAt: String = "")

@Serializable
data class AuthDto(val token: String, val user: UserDto)

@Serializable
data class OkDto(val ok: Boolean = true)

@Serializable
data class StatsDto(
    val figures: Int = 0,
    val questions: Int = 0,
    val learned: Int = 0,
    val quizzes: Int = 0,
    val bestScore: Int = 0,
)

@Serializable
data class MeDto(val user: UserDto, val stats: StatsDto = StatsDto())

@Serializable
data class LogBody(
    val figureId: String,
    val figureName: String? = null,
    val mode: String,
    val question: String,
    val answer: String,
    val grounded: Boolean,
    val died: Int? = null,
)

@Serializable
data class LogDto(val saved: Boolean = false, val learned: Boolean = false)

@Serializable
data class NewQuizBody(val count: Int = 5, val scope: String = "mine")

@Serializable
data class QuizItemDto(
    val question: String,
    val choices: List<String>,
    val figureName: String = "",
    val chosen: Int? = null,
    val answer: Int? = null,
    val explanation: String? = null,
    val correct: Boolean? = null,
)

@Serializable
data class QuizDto(
    val id: String,
    val createdAt: String = "",
    val items: List<QuizItemDto> = emptyList(),
    val score: Int = 0,
    val answered: Int = 0,
)

@Serializable
data class QuizHistoryDto(val id: String, val at: String, val score: Int, val total: Int, val scope: String = "mine")

@Serializable
data class QuizStateDto(
    val current: QuizDto? = null,
    val common: QuizDto? = null,
    val rounds: List<QuizRoundDto> = emptyList(),
    val history: List<QuizHistoryDto> = emptyList(),
)

@Serializable
data class QuizRoundDto(
    val id: String,
    val scope: String = "mine",
    val createdAt: String = "",
    val finishedAt: String = "",
    val items: List<QuizItemDto> = emptyList(),
    val score: Int = 0,
    val total: Int = 0,
    val resolved: List<Boolean> = emptyList(),
)

@Serializable
data class QuizRetryBody(val roundId: String, val index: Int, val choice: Int)

@Serializable
data class QuizRetryDto(val correct: Boolean, val answer: Int, val explanation: String = "")

@Serializable
data class QuizAnswerBody(val index: Int, val choice: Int, val scope: String = "mine")

@Serializable
data class ChatLineDto(val q: String, val a: String, val mode: String = "", val grounded: Boolean = false, val at: String = "")

@Serializable
data class FigureChatsDto(val name: String = "", val messages: List<ChatLineDto> = emptyList())

@Serializable
data class MeChatsDto(val figures: Map<String, FigureChatsDto> = emptyMap())

@Serializable
data class DiscoveryDto(
    val type: String,
    val refId: String,
    val name: String,
    val subtitle: String = "",
    val description: String = "",
    val at: String = "",
)

@Serializable
data class MeDiscoveriesDto(val items: List<DiscoveryDto> = emptyList())

@Serializable
data class DiscoveryUpDto(
    val type: String,
    val refId: String,
    val name: String,
    val subtitle: String = "",
    val description: String = "",
    val discoveredAt: Long? = null,
)

@Serializable
data class DiscoveriesBody(val items: List<DiscoveryUpDto>)

@Serializable
data class SavedDto(val saved: Int = 0)

@Serializable
data class QuizAnswerDto(val correct: Boolean, val answer: Int, val explanation: String = "", val quiz: QuizDto)

@Serializable
data class TalkLine(val mine: Boolean, val text: String, val system: Boolean? = null)

@Serializable
data class TalkBody(
    val figureId: String,
    val siteId: String? = null,
    val lines: List<TalkLine>,
    val boundary: Boolean? = null,
)

@Serializable
data class SourceDto(val id: String? = null, val name: String = "", val quote: String = "")

@Serializable
data class TalkResponse(
    val text: String = "",
    val sources: List<SourceDto> = emptyList(),
    val retrieved: List<String> = emptyList(),
    val error: String? = null,
)

@Serializable
data class TtsBody(val figureId: String, val text: String)

@Serializable
data class VisionCandidate(val id: String, val name: String, val kind: String, val city: String? = null)

@Serializable
data class VisionBody(val image: String, val candidates: List<VisionCandidate>)

@Serializable
data class VisionResponse(
    val matchedId: String? = null,
    val name: String = "",
    val kind: String = "",
    val era: String = "",
    val description: String = "",
    val confidence: Int = 0,
    val isHeritage: Boolean = false,
    val category: String = "relic",
)

@Serializable
data class ExternalBody(val figureId: String, val question: String, val figureName: String? = null)

@Serializable
data class ExternalResponse(
    val answer: String = "",
    @SerialName("referenced_data") val referencedData: List<String> = emptyList(),
)