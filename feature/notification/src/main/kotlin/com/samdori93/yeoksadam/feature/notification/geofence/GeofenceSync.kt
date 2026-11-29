package com.samdori93.yeoksadam.feature.notification.geofence

import android.content.Context
import com.samdori93.yeoksadam.core.common.geo.GeoMath
import com.samdori93.yeoksadam.core.common.result.getOrNull
import com.samdori93.yeoksadam.core.domain.repository.CatalogRepository
import com.samdori93.yeoksadam.core.domain.repository.LocationRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

/**
 * 지오펜스에 넣을 유적 고르기 — 인물이 연결된 대표 유적(수원 화성행궁 · 남한산성 · 여주 영릉 …)만, 가까운 순으로.
 * 주변의 다른 문화재(학교 건물 · 비석 등)는 알리지 않는다.
 * 유적마다 500m(근처 알림)와 100m(인물이 말을 거는 알림)를 둔다 (최대 [GeofenceManager.MAX_FENCES] 개).
 * 앱을 열 때마다 다시 등록해 재부팅·업데이트로 지워진 지오펜스를 복구하고, 위치가 바뀐 만큼 주변 유적을 바꾼다.
 */
@Singleton
class GeofenceSync @Inject constructor(
    @ApplicationContext private val context: Context,
    private val catalog: CatalogRepository,
    private val location: LocationRepository,
) {
    suspend fun sync(): Boolean {
        if (!GeofenceManager.hasLocationPermission(context)) return false
        val figures = catalog.figures().getOrNull().orEmpty()
        // 유적 id → 그 유적에서 만날 수 있는 인물들
        val peopleAt = HashMap<String, MutableList<GeofenceManager.Person>>()
        figures.forEach { f -> f.relatedSiteIds.forEach { peopleAt.getOrPut(it) { mutableListOf() } += GeofenceManager.Person(f.name, f.style) } }

        val here = location.currentLocation()
        val candidates = peopleAt.keys.mapNotNull { catalog.site(it) }
            .sortedBy { GeoMath.distanceMeters(here.lat, here.lng, it.lat, it.lng) }

        // 가까운 대표 유적부터 지오펜스 2개씩 (500m · 100m)
        val fences = candidates.take(GeofenceManager.MAX_FENCES / 2).flatMap { s ->
            val site = GeofenceManager.Site(s.id, s.name, s.lat, s.lng, peopleAt[s.id].orEmpty())
            listOf(GeofenceManager.Fence(GeofenceManager.Kind.NEAR, site), GeofenceManager.Fence(GeofenceManager.Kind.HERE, site))
        }
        return suspendCoroutine { cont -> GeofenceManager.register(context, fences) { cont.resume(it) } }
    }
}
