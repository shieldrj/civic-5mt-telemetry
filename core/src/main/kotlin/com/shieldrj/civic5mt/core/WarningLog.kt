package com.shieldrj.civic5mt.core

import kotlin.math.max
import kotlin.math.roundToInt

/**
 * One warning, from when it came up to when it was last true, with what the car was doing when
 * it started. Readings the car had not given yet are null, as everywhere else.
 */
data class WarningEvent(
    /** What it is, without the number that changes: "LEAN FUEL MIXTURE", "PENDING FAULT · P0171". */
    val kind: String,
    val startedAtMillis: Long,
    val lastSeenAtMillis: Long,
    val level: HealthLevel,
    val summary: String,
    val detail: String?,
    val rpm: Int,
    val speedMph: Int,
    val coolantF: Int,
    val loadPercent: Int?,
    val shortTrimPercent: Double?,
    val longTrimPercent: Double?,
    val volts: Double?,
) {
    val durationSec: Long get() = (lastSeenAtMillis - startedAtMillis) / 1000
}

object WarningLogRules {
    /** A warning has to last this long to be kept; one bad reading is not a warning. */
    const val MIN_HOLD_MS: Long = 3_000

    /** One that goes and comes back within this is the same warning, not a second one. */
    const val MERGE_GAP_MS: Long = 60_000

    /** How often one that is still up is written out, so a dead phone loses little. */
    const val SAVE_INTERVAL_MS: Long = 15_000

    /** Service reminders. True for weeks at a time, so logging them would bury the faults. */
    private val REMINDERS = setOf("OIL CHANGE DUE", "CLUTCH SERVICE DUE")

    fun kindOf(status: VehicleHealthStatus): String {
        val prefix = status.summary.substringBefore("·").trim()
        // For a fault code the part after the dot is which fault it is, not a reading.
        val isCode = prefix == "FAULT CODE" || prefix == "PENDING FAULT"
        return if (isCode) status.summary.substringBefore(" (").trim() else prefix
    }

    fun isLogged(status: VehicleHealthStatus): Boolean =
        status.level != HealthLevel.OK && kindOf(status) !in REMINDERS
}

/**
 * Turns the warnings active on each tick into events with a start and an end.
 *
 * It reads [LiveMetrics.warnings] rather than the banner. The banner shows only the most urgent
 * one, so a fault code that stays up all drive would hide everything beneath it from the log.
 */
class WarningTracker {
    private class Open(var event: WarningEvent, var savedAt: Long? = null, var ended: Boolean = false)

    private val open = mutableMapOf<String, Open>()

    /** Returns the events that need writing now. Same kind and start means the same event. */
    fun observe(nowMillis: Long, metrics: LiveMetrics): List<WarningEvent> {
        val active = metrics.warnings.filter(WarningLogRules::isLogged)
            .associateBy(WarningLogRules::kindOf)

        for ((kind, status) in active) {
            val current = open[kind]
            if (current == null ||
                nowMillis - current.event.lastSeenAtMillis > WarningLogRules.MERGE_GAP_MS
            ) {
                open[kind] = Open(newEvent(kind, nowMillis, status, metrics))
            } else {
                val worse = status.level > current.event.level
                current.event = current.event.copy(
                    lastSeenAtMillis = nowMillis,
                    level = if (worse) status.level else current.event.level,
                )
                current.ended = false
            }
        }

        return open.entries.mapNotNull { (kind, o) ->
            val saved = o.savedAt
            val due = when {
                o.event.lastSeenAtMillis - o.event.startedAtMillis < WarningLogRules.MIN_HOLD_MS -> false
                kind !in active -> !o.ended.also { o.ended = true }
                else -> saved == null || nowMillis - saved >= WarningLogRules.SAVE_INTERVAL_MS
            }
            if (due) o.event.also { o.savedAt = nowMillis } else null
        }
    }

    /** Closes the drive: everything worth keeping, with its last-seen time brought up to date. */
    fun finish(): List<WarningEvent> = open.values.map { it.event }
        .filter { it.lastSeenAtMillis - it.startedAtMillis >= WarningLogRules.MIN_HOLD_MS }
        .also { open.clear() }

    private fun newEvent(kind: String, now: Long, status: VehicleHealthStatus, m: LiveMetrics): WarningEvent {
        val running = m.rpm >= CivicSpecs.ENGINE_RUNNING_RPM
        val trims = m.fuelTrimSampledAtMillis != null
        return WarningEvent(
            kind = kind,
            startedAtMillis = now,
            lastSeenAtMillis = now,
            level = status.level,
            summary = status.summary,
            detail = status.detail,
            rpm = max(0.0, m.rpm).roundToInt(),
            speedMph = m.speedMph.roundToInt(),
            coolantF = m.coolantTempF,
            loadPercent = if (running) m.engineLoadPercent.roundToInt() else null,
            shortTrimPercent = if (trims) m.shortTermFuelTrim else null,
            longTrimPercent = if (trims) m.longTermFuelTrim else null,
            volts = m.batteryVoltage,
        )
    }
}
