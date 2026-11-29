package com.samdori93.yeoksadam.feature.notification.geofence

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.google.android.gms.location.Geofence
import com.google.android.gms.location.GeofencingEvent

/**
 * 지오펜스 진입 → 로컬 알림 + 알림 목록 기록.
 *  - 500m: 「○○ 근처예요」
 *  - 100m: 그 유적의 인물(여럿이면 무작위 1명)이 말을 걸어온다 — 예) 채제공 「어서 오시게, 수원 화성행궁에는 둘러보셨는가?」
 */
class GeofenceReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val event = GeofencingEvent.fromIntent(intent) ?: return
        if (event.hasError()) return
        if (event.geofenceTransition != Geofence.GEOFENCE_TRANSITION_ENTER) return

        val fences = event.triggeringGeofences.orEmpty().map { GeofenceManager.parse(it.requestId) }
        // 수원 화성 · 화성행궁 · 화령전처럼 붙어 있는 유적이 한꺼번에 들어오면 알림 하나로 —
        // 인물이 말을 거는 100m 가 있으면 그쪽을, 아니면 인물이 가장 많은 유적의 500m 를
        val pick = fences.filter { it.kind == GeofenceManager.Kind.HERE }.maxByOrNull { it.site.people.size }
            ?: fences.maxByOrNull { it.site.people.size }
            ?: return
        if (!due(context, pick)) return
        val (title, body) = message(pick)
        AppNotifications.post(context, title, body)
        NotificationStore.add(context, NotificationStore.Event(title, body, System.currentTimeMillis(), pick.site.id))
    }

    /**
     * 너무 자주 울리지 않게 — 근처(500m) 알림은 [NEAR_GAP_MS] 안에 한 번(붙어 있는 유적을 걸어 다녀도),
     * 인물이 말을 거는(100m) 알림은 같은 유적에서 [HERE_GAP_MS] 안에 한 번.
     */
    private fun due(context: Context, fence: GeofenceManager.Fence): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val key = if (fence.kind == GeofenceManager.Kind.NEAR) "near" else "here:${fence.site.id}"
        val gap = if (fence.kind == GeofenceManager.Kind.NEAR) NEAR_GAP_MS else HERE_GAP_MS
        val now = System.currentTimeMillis()
        if (now - prefs.getLong(key, 0L) < gap) return false
        prefs.edit().putLong(key, now).apply()
        return true
    }

    private fun message(fence: GeofenceManager.Fence): Pair<String, String> {
        val site = fence.site.name
        val people = fence.site.people
        if (fence.kind == GeofenceManager.Kind.NEAR) {
            val body = if (people.isNotEmpty()) {
                val names = people.joinToString(", ") { it.name }
                "500m 안에 ${site}${subject(site)} 있어요. 가까이 가면 $names${subject(names)} 말을 걸어올 거예요."
            } else {
                "500m 안에 ${site}${subject(site)} 있어요. 들러서 AR 로 둘러보세요."
            }
            return "📍 $site 근처예요" to body
        }
        val person = people.randomOrNull()
            ?: return "📍 ${site}에 도착했어요" to "AR 로 주변을 둘러보고 해설사와 이야기해 보세요."
        return "${person.name} · $site" to greeting(person.style, site)
    }

    /** 인물이 먼저 건네는 말 — 말투는 인물 종류를 따른다 (앱 안 AR 대화 첫인사와 같은 결) */
    private fun greeting(style: String, site: String): String = when (style) {
        "king" -> "그대가 ${site}${obj(site)} 찾아왔구나. 과인과 이야기를 나눠 보겠느냐?"
        "general" -> "어서 오시오. ${site}에 잘 왔소. 이곳에 얽힌 이야기를 들어 보겠소?"
        "lady" -> "어서 오세요. ${site}에서 뵙게 되어 반갑습니다. 잠시 이야기를 나눠 볼까요?"
        else -> "어서 오시게, ${site}에는 둘러보셨는가?"
    }

    /** 받침에 맞는 주격 조사 (이/가) */
    private fun subject(word: String) = if (hasBatchim(word)) "이" else "가"

    /** 받침에 맞는 목적격 조사 (을/를) */
    private fun obj(word: String) = if (hasBatchim(word)) "을" else "를"

    private fun hasBatchim(word: String): Boolean {
        val last = word.lastOrNull { it in '가'..'힣' } ?: return false
        return (last - '가') % 28 != 0
    }

    private companion object {
        const val PREFS = "yeoksadam_geofence"
        const val NEAR_GAP_MS = 30 * 60 * 1000L
        const val HERE_GAP_MS = 6 * 60 * 60 * 1000L
    }
}
