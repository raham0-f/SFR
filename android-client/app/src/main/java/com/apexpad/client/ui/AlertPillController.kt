package com.apexpad.client.ui

/**
 * Pure Kotlin, JVM-testable state machine governing the Top-Right In-App Alert Pill (v2.4 Part 2).
 *
 * Guarantees:
 *  - Priority ordering: INFO (1) < WARNING (2) < CRITICAL (3) — lower-priority alerts never
 *    override an active higher-priority alert.
 *  - Per-key rate-limiting / cooldown so thermal warnings (>=85°C / >=92°C) NEVER spam every second.
 *  - Auto-dismiss after `autoDismissMs` (4000ms default for info/warning) plus manual tap-to-dismiss.
 */
class AlertPillController {

    enum class Severity(val priority: Int) {
        NONE(0),
        INFO(1),
        WARNING(2),
        CRITICAL(3)
    }

    data class ActiveAlert(
        val key: String,
        val severity: Severity,
        val message: String,
        val shownAtMs: Long,
        val expiresAtMs: Long
    )

    var activeAlert: ActiveAlert? = null
        private set

    private val lastShownByKey = HashMap<String, Long>(8)

    fun postAlert(
        key: String,
        severity: Severity,
        message: String,
        nowMs: Long,
        cooldownMs: Long = DEFAULT_COOLDOWN_MS,
        autoDismissMs: Long = DEFAULT_AUTO_DISMISS_MS
    ): Boolean {
        if (severity == Severity.NONE || message.isBlank()) return false

        // Expire stale current alert first
        tick(nowMs)

        // Enforce per-key rate-limiting cooldown
        val prevMs = lastShownByKey[key]
        if (prevMs != null && nowMs >= prevMs && (nowMs - prevMs) < cooldownMs) {
            return false
        }

        // Priority check: do not let a lower-priority alert displace a higher-priority active alert
        val cur = activeAlert
        if (cur != null && severity.priority < cur.severity.priority) {
            return false
        }

        lastShownByKey[key] = nowMs
        val expires = if (autoDismissMs > 0L) nowMs + autoDismissMs else 0L
        activeAlert = ActiveAlert(key, severity, message, nowMs, expires)
        return true
    }

    /** Evaluates auto-dismiss deadline. Returns true if an alert just expired. */
    fun tick(nowMs: Long): Boolean {
        val cur = activeAlert ?: return false
        if (cur.expiresAtMs > 0L && nowMs >= cur.expiresAtMs) {
            activeAlert = null
            return true
        }
        return false
    }

    fun dismiss() {
        activeAlert = null
    }

    fun clearAll() {
        activeAlert = null
        lastShownByKey.clear()
    }

    companion object {
        const val DEFAULT_COOLDOWN_MS: Long = 15_000L
        const val DEFAULT_AUTO_DISMISS_MS: Long = 4_000L
    }
}
