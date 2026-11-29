package com.samdori93.yeoksadam.feature.notification.geofence

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.google.android.gms.location.Geofence
import com.google.android.gms.location.GeofencingRequest
import com.google.android.gms.location.LocationServices

/**
 * 유적지 지오펜스 등록 (CLAUDE.md §10) — 앱이 닫혀 있어도 유적 가까이 오면 알림.
 *  - [Kind.NEAR] 500m 안에 들어서면 「○○ 근처예요」
 *  - [Kind.HERE] 100m 안에 들어서면 그 유적의 인물(여럿이면 무작위 1명)이 말을 거는 알림
 * 안드로이드는 앱당 100곳까지라, 지금 위치에서 가까운 유적부터 골라 등록한다.
 */
object GeofenceManager {

    enum class Kind(val code: String, val radiusM: Float) {
        NEAR("N", 500f),
        HERE("H", 100f),
    }

    /** 유적에서 만날 수 있는 인물 — 말투를 고르려고 종류(임금 · 선비 · 장수 · 여인)를 함께 둔다 */
    data class Person(val name: String, val style: String)

    data class Site(val id: String, val name: String, val lat: Double, val lng: Double, val people: List<Person> = emptyList())

    /** 등록할 지오펜스 하나 (유적 · 반경 종류) */
    data class Fence(val kind: Kind, val site: Site)

    const val MAX_FENCES = 95
    private const val SEP = "\u001F"
    private const val PERSON_SEP = ";"
    private const val STYLE_SEP = "^"
    private const val MAX_ID = 100

    private val STYLE_CODE = mapOf("king" to "k", "scholar" to "s", "general" to "g", "lady" to "l")

    /** 지오펜스 id 에 유적 · 인물 정보를 담는다 (수신기가 DB 없이 알림 문구를 만든다). 길면 인물을 뒤에서부터 덜어 낸다 */
    fun requestId(fence: Fence): String {
        val s = fence.site
        var people = s.people
        while (true) {
            val packed = people.joinToString(PERSON_SEP) { it.name + STYLE_SEP + (STYLE_CODE[it.style] ?: "s") }
            val id = listOf(fence.kind.code, s.id, s.name, packed).joinToString(SEP)
            if (id.length <= MAX_ID || people.isEmpty()) return id.take(MAX_ID)
            people = people.dropLast(1)
        }
    }

    /** [requestId] 를 되읽는다 — 예전 형식(유적 id · 이름 · 인물 이름)은 500m 알림으로 본다 */
    fun parse(requestId: String): Fence {
        val p = requestId.split(SEP)
        val kind = Kind.entries.firstOrNull { it.code == p.getOrNull(0) }
        val (id, name, packed) = if (kind != null) {
            Triple(p.getOrElse(1) { "" }, p.getOrElse(2) { "유적지" }, p.getOrNull(3).orEmpty())
        } else {
            Triple(p.getOrElse(0) { "" }, p.getOrElse(1) { "유적지" }, p.getOrNull(2).orEmpty())
        }
        val people = packed.split(PERSON_SEP).filter { it.isNotBlank() }.map { token ->
            val name = token.substringBefore(STYLE_SEP)
            val code = token.substringAfter(STYLE_SEP, "s")
            Person(name, STYLE_CODE.entries.firstOrNull { it.value == code }?.key ?: "scholar")
        }
        return Fence(kind ?: Kind.NEAR, Site(id, name, 0.0, 0.0, people))
    }

    private fun pendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, GeofenceReceiver::class.java)
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        return PendingIntent.getBroadcast(context, 0, intent, flags)
    }

    fun hasLocationPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    /** 앱이 닫혀 있을 때도 알림을 받으려면 「항상 허용」(Android 10+) */
    fun hasBackgroundPermission(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED

    /** 기존 지오펜스를 지우고 다시 등록. 권한이 없으면 false. */
    @SuppressLint("MissingPermission")
    fun register(context: Context, fences: List<Fence>, onResult: (Boolean) -> Unit = {}) {
        if (!hasLocationPermission(context) || fences.isEmpty()) {
            onResult(false)
            return
        }
        val client = LocationServices.getGeofencingClient(context)
        val geofences = fences.take(MAX_FENCES).map { f ->
            Geofence.Builder()
                .setRequestId(requestId(f))
                .setCircularRegion(f.site.lat, f.site.lng, f.kind.radiusM)
                .setExpirationDuration(Geofence.NEVER_EXPIRE)
                .setTransitionTypes(Geofence.GEOFENCE_TRANSITION_ENTER)
                .build()
        }
        val request = GeofencingRequest.Builder()
            // 이미 안에 있을 때는 알리지 않는다 (앱을 열 때마다 같은 알림이 쌓이지 않게)
            .setInitialTrigger(0)
            .addGeofences(geofences)
            .build()
        client.removeGeofences(pendingIntent(context)).addOnCompleteListener {
            client.addGeofences(request, pendingIntent(context))
                .addOnSuccessListener { onResult(true) }
                .addOnFailureListener { onResult(false) }
        }
    }
}
