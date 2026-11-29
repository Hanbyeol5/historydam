package com.samdori93.yeoksadam.feature.camera.viewmodel

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import java.io.File
import com.samdori93.yeoksadam.core.domain.repository.RelatedPeopleRepository
import com.samdori93.yeoksadam.core.domain.usecase.FindRelatedFiguresUseCase
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.samdori93.yeoksadam.core.common.result.Result
import com.samdori93.yeoksadam.core.domain.model.Discovery
import com.samdori93.yeoksadam.core.domain.model.DiscoveryType
import com.samdori93.yeoksadam.core.domain.model.PhotoRecognition
import com.samdori93.yeoksadam.core.domain.usecase.GetHeritageDetailUseCase
import com.samdori93.yeoksadam.core.domain.usecase.RecognizeHeritagePhotoUseCase
import com.samdori93.yeoksadam.core.domain.usecase.RecordDiscoveryUseCase
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * 유물/건물 인식 카메라 ViewModel.
 * 셔터로 촬영 → AI 비전 판별(+국가유산청 보강) → 후보로 보정 가능.
 * 도감 사진은 국가유산청 공식 사진을 먼저, 없으면 이때 찍은 사진(폰에 저장)을 쓴다.
 */
@HiltViewModel
class CameraViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val recognizePhoto: RecognizeHeritagePhotoUseCase,
    private val getHeritageDetail: GetHeritageDetailUseCase,
    private val recordDiscovery: RecordDiscoveryUseCase,
    private val findRelatedFigures: FindRelatedFiguresUseCase,
    private val relatedPeople: RelatedPeopleRepository,
) : ViewModel() {

    private var relatedJob: Job? = null

    private val _uiState = MutableStateFlow(CameraUiState())
    val uiState: StateFlow<CameraUiState> = _uiState.asStateFlow()

    fun onEvent(event: CameraUiEvent) {
        when (event) {
            is CameraUiEvent.Recognize -> recognize(event.imageJpeg)
            is CameraUiEvent.Select -> selectHeritage(event.id)
            CameraUiEvent.Retake -> _uiState.value = CameraUiState()
        }
    }

    private fun recognize(imageJpeg: ByteArray) {
        _uiState.update { it.copy(phase = CamPhase.RECOGNIZING, errorMessage = null) }
        viewModelScope.launch {
            when (val result = recognizePhoto(imageJpeg)) {
                is Result.Success -> {
                    val data = result.data
                    _uiState.update {
                        it.copy(
                            phase = CamPhase.RESULT,
                            identification = data.identification,
                            candidates = data.candidates,
                            official = data.official,
                            selectedId = data.identification.matchedHeritageId,
                            errorMessage = null,
                        )
                    }
                    // 실제 문화재로 확인된 경우에만 역사의 전당(도감)에 기록 — 공식 사진이 없으면 찍은 사진으로
                    if (data.identification.isHeritage) {
                        val d = toDiscovery(data)
                        val photo = if (d.imageUrl == null) runCatching { savePhoto(d.refId, imageJpeg) }.getOrNull() else null
                        recordDiscovery(if (photo != null) d.copy(imageUrl = photo) else d)
                    }
                    refreshRelatedFigures()
                }

                is Result.Failure -> _uiState.update {
                    it.copy(
                        phase = CamPhase.PREVIEW,
                        errorMessage = result.error.message ?: "인식에 실패했습니다. 네트워크·API 키를 확인해 주세요.",
                    )
                }
            }
        }
    }

    private fun selectHeritage(id: String) {
        _uiState.update { it.copy(selectedId = id, loadingDetail = true) }
        viewModelScope.launch {
            when (val result = getHeritageDetail(id)) {
                is Result.Success -> {
                    _uiState.update {
                        if (it.selectedId == id) it.copy(official = result.data, loadingDetail = false) else it
                    }
                    refreshRelatedFigures()
                }

                is Result.Failure -> _uiState.update {
                    if (it.selectedId == id) {
                        it.copy(loadingDetail = false, errorMessage = result.error.message ?: "상세를 불러오지 못했습니다.")
                    } else {
                        it
                    }
                }
            }
        }
    }

    /**
     * 인식한(또는 고른) 유적·유물과 관련된 인물.
     *  1) 앱 인물: 관련 유적 연결 + 이름·해설 속 인물 이름 (바로 대화 가능)
     *  2) 그 밖의 역사 인물: Gemini 가 해설을 보고 알려 준 인물 (AI 추정, 앱 인물과 이름이 같으면 뺌)
     */
    private fun refreshRelatedFigures() {
        relatedJob?.cancel()
        val s = _uiState.value
        val subject = s.displayName
        val description = s.description.orEmpty()
        val texts = listOfNotNull(s.official?.name, s.official?.description, s.identification?.name, s.identification?.description)
        _uiState.update { it.copy(relatedFigures = emptyList(), relatedPeople = emptyList(), loadingRelated = true) }
        relatedJob = viewModelScope.launch {
            val figures = findRelatedFigures(siteId = s.official?.id ?: s.selectedId, texts = texts)
            _uiState.update { it.copy(relatedFigures = figures) }
            val known = figures.map { it.figure.name }
            val people = relatedPeople.suggest(subject, description)
                .filter { p -> known.none { k -> p.name.contains(k) || k.contains(p.name) } }
            _uiState.update { it.copy(relatedPeople = people, loadingRelated = false) }
        }
    }

    /**
     * 찍은 사진을 도감용으로 폰에 저장 (files/discoveries, 긴 변 [PHOTO_MAX_PX] 로 줄인 JPEG) → Coil 이 읽는 file 주소.
     * 같은 유물을 다시 찍으면 새 사진으로 바꾼다.
     */
    private suspend fun savePhoto(refId: String, jpeg: ByteArray): String = withContext(Dispatchers.IO) {
        val src = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: error("사진을 읽지 못했어요")
        val scale = PHOTO_MAX_PX.toFloat() / maxOf(src.width, src.height)
        val bmp = if (scale < 1f) Bitmap.createScaledBitmap(src, (src.width * scale).toInt(), (src.height * scale).toInt(), true) else src
        val dir = File(context.filesDir, "discoveries").apply { mkdirs() }
        val file = File(dir, refId.replace(Regex("[^0-9A-Za-z가-힣_-]"), "_").take(80) + ".jpg")
        file.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, PHOTO_QUALITY, it) }
        // 같은 파일 이름이라도 새 사진이 보이도록 주소에 저장 시각을 붙인다 (Coil 캐시)
        "${file.toURI()}?v=${file.lastModified()}"
    }

    /** 인식 결과를 도감 항목으로 변환(공식 국가유산청 데이터 우선). */
    private fun toDiscovery(data: PhotoRecognition): Discovery {
        val id = data.identification
        val official = data.official
        val name = official?.name ?: id.name
        val kind = official?.kind ?: id.kind
        val era = official?.era ?: id.era
        val description = official?.description?.ifBlank { null } ?: id.description
        return Discovery(
            type = typeOf(id.category, name, kind),
            refId = official?.id ?: "vision:$name",
            name = name,
            subtitle = listOfNotNull(kind.ifBlank { null }, era.ifBlank { null }).joinToString(" · "),
            description = description,
            imageUrl = official?.imageUrl,
            discoveredAt = System.currentTimeMillis(),
        )
    }

    /** AI 카테고리(인물/유적지/유물) 우선, 없으면 키워드로 유적지/유물 분류. */
    private fun typeOf(category: String, name: String, kind: String): DiscoveryType =
        when (category) {
            "figure" -> DiscoveryType.FIGURE
            "site" -> DiscoveryType.SITE
            "relic" -> DiscoveryType.RELIC
            else -> classify(name, kind)
        }

    /** 건물·유적성 키워드면 유적지(SITE), 아니면 유물(RELIC). */
    private fun classify(name: String, kind: String): DiscoveryType {
        val text = "$name $kind"
        return if (SITE_KEYWORDS.any { text.contains(it) }) DiscoveryType.SITE else DiscoveryType.RELIC
    }

    private companion object {
        const val PHOTO_MAX_PX = 512
        const val PHOTO_QUALITY = 85
        val SITE_KEYWORDS = listOf(
            "사적", "명승", "유적", "성곽", "성", "궁", "문", "전", "탑", "사지",
            "능", "묘", "서원", "향교", "건조물", "요지", "고분", "누각", "정자",
        )
    }
}
