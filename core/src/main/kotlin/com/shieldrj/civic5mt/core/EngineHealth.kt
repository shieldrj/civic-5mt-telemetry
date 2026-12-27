package com.shieldrj.civic5mt.core

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Watches whether the engine is running right across a drive, and stays quiet while it is.
 *
 * The Drive screen has one health banner (`ALL SYSTEMS OK`). Putting five live sensor numbers
 * on a dashboard - fuel trims, coolant regulation, idle stability, readiness bits - asks the
 * driver to be the diagnostician while driving a manual car. On the other hand, waiting for a
 * check engine light waits until a fault has failed two full drive cycles in a row, and misses
 * the things that never light the dash at all (a thermostat stuck slightly open at 158°F, a
 * throttle body hunting at warm idle, or a +13% fuel trim from a cracked intake boot).
 *
 * Like [ChargingMonitor], every check here is a duration rather than a single sample:
 *
 *  - **Pending or confirmed fault codes** ([dtcHealthStatus]): a Mode 07 pending code is a
 *    fault the ECU has already spotted once before lighting the dashboard.
 *  - **Sustained fuel trim drift**: a single frame at +18% happens on a throttle tip-in and
 *    means nothing. Holding +12% long-term trim (or ±16% total trim) for forty-five seconds of
 *    warm closed-loop running means the ECU is continuously compensating for unmetered air or
 *    fuel delivery drift. "Holding" is counted in readings, not ticks: the trims are polled
 *    every forty-two cycles, and the first version counted every tick a single carried-forward
 *    snapshot sat in the field. It warned "+16%" on 2026-10-26 in stop-and-go traffic while
 *    the wideband read λ 0.99 and the fuel system monitor had passed.
 *  - **Thermostat regulation**: the R18Z1 thermostat opens around 172–180°F and holds
 *    178–198°F. Failing to reach 162°F after twelve minutes at road speed, or dropping back
 *    under 160°F for ninety seconds on the highway after warming up, is a thermostat stuck
 *    open - which rarely sets a code and quietly costs MPG and oil life.
 *  - **Warm idle stability**: once warmed up and stopped in neutral for more than three
 *    seconds, the R18Z1 idles near 700 RPM within ±15 RPM. Hunting across a 180+ RPM band for
 *    twenty seconds points to throttle-body carbon buildup, a vacuum leak, or worn plugs.
 */
object EngineHealthRules {

    /** Long-term trim at or beyond ±12% in warm closed loop is a real mixture offset. */
    const val LTFT_WARN_PERCENT: Double = 12.0

    /** Combined short + long trim at or beyond ±16% in warm closed loop. */
    const val TOTAL_TRIM_WARN_PERCENT: Double = 16.0

    /** Seconds of warm closed-loop running before a trim offset becomes a warning. */
    const val TRIM_SUSTAIN_SEC: Double = 45.0

    /**
     * Fresh trim readings in a row, every one of them out of range, before the time above
     * counts. Without it one snapshot carried forward through a slow poll is the whole streak.
     */
    const val TRIM_MIN_READINGS: Int = 3

    /** Coolant temperature (°F) at which the R18Z1 is considered warmed up. */
    const val WARM_COOLANT_F: Int = 175

    /** Below this (°F) after twelve minutes of road-speed driving is a cold-running thermostat. */
    const val COLD_THERMOSTAT_F: Int = 162

    /** Below this (°F) for ninety seconds after already warming up means temperature collapsed. */
    const val DROPPED_THERMOSTAT_F: Int = 160

    /** Road-speed driving seconds before judging that the engine never reached operating temp. */
    const val WARMUP_ROAD_DRIVE_SEC: Double = 720.0

    /** Highway overcooling sustain seconds after the engine had already reached [WARM_COOLANT_F]. */
    const val OVERCOOL_SUSTAIN_SEC: Double = 90.0

    /** Seconds stopped at warm idle before measuring RPM hunting, so declutch settling is ignored. */
    const val IDLE_SETTLE_SEC: Double = 3.0

    /** Seconds of continuous hunting at warm idle before reporting rough idle. */
    const val IDLE_ROUGH_SUSTAIN_SEC: Double = 20.0

    /** Average sample-to-sample RPM swing during warm idle that counts as hunting. */
    const val IDLE_HUNT_AVG_DELTA_RPM: Double = 45.0

    /** Min-to-max RPM spread during warm idle that counts as hunting. */
    const val IDLE_HUNT_SPAN_RPM: Double = 180.0

    /** Oil life at or below this percentage surfaces a service advisory on the banner. */
    const val OIL_SERVICE_DUE_PERCENT: Double = 10.0
}

sealed interface EngineIssue {
    /** [condition] is what the engine was doing for most of the readings, when that is known. */
    data class LeanFuelTrim(val trimPercent: Int, val condition: EngineCondition? = null) : EngineIssue
    data class RichFuelTrim(val trimPercent: Int, val condition: EngineCondition? = null) : EngineIssue
    data class ThermostatCold(val coolantF: Int) : EngineIssue
    data class RoughIdle(val minRpm: Int, val maxRpm: Int) : EngineIssue
}

class EngineHealthMonitor {
    private var lastTrimSampleAt: Long? = null
    private var leanReadings: Int = 0
    private var richReadings: Int = 0
    private var leanSustainSec: Double = 0.0
    private var richSustainSec: Double = 0.0
    private var lastReportedTrimPct: Int = 0
    private var trimIssue: EngineIssue? = null

    /** What the engine was doing at each reading of the streak being counted. */
    private val streakConditions = mutableListOf<EngineCondition?>()

    private var roadDriveSec: Double = 0.0
    private var reachedOperatingTemp: Boolean = false
    private var overcooledSec: Double = 0.0

    private var stationaryIdleSec: Double = 0.0
    private var huntingIdleSec: Double = 0.0
    private var lastIdleRpm: Double? = null
    private var idleDeltaEma: Double = 0.0
    private var idleMinRpm: Double = Double.MAX_VALUE
    private var idleMaxRpm: Double = 0.0

    /** Everything wrong right now, the mixture first. */
    var activeIssues: List<EngineIssue> = emptyList()
        private set

    val activeIssue: EngineIssue? get() = activeIssues.firstOrNull()

    fun observe(
        rpm: Double,
        speedKmh: Double,
        coolantF: Int,
        throttlePos: Double,
        stft: Double,
        ltft: Double,
        fuelSystemStatus: Int?,
        trimSampledAtMillis: Long?,
        outsideAirC: Double?,
        dtSec: Double,
        mafGramsPerSec: Double? = null,
    ): EngineIssue? {
        if (rpm < CivicSpecs.ENGINE_RUNNING_RPM || dtSec <= 0.0) {
            stationaryIdleSec = 0.0
            lastIdleRpm = null
            return activeIssue
        }

        // 1. Thermostat & warm-up tracking
        if (coolantF >= EngineHealthRules.WARM_COOLANT_F) {
            reachedOperatingTemp = true
        }
        val movingOnRoad = speedKmh >= 40.0 && rpm >= 1200.0
        val notExtremeFreeze = outsideAirC == null || outsideAirC >= -9.0
        if (movingOnRoad && notExtremeFreeze) {
            roadDriveSec += dtSec
        }

        if (reachedOperatingTemp && movingOnRoad && notExtremeFreeze &&
            coolantF in 33..EngineHealthRules.DROPPED_THERMOSTAT_F
        ) {
            overcooledSec += dtSec
        } else if (coolantF >= EngineHealthRules.WARM_COOLANT_F - 5) {
            overcooledSec = 0.0
        }

        // 2. Sustained closed-loop fuel trim tracking. Only a fresh reading is evidence; the
        // ticks between readings add time to a streak but never start or extend one.
        if (trimSampledAtMillis != null && trimSampledAtMillis != lastTrimSampleAt) {
            lastTrimSampleAt = trimSampledAtMillis
            val totalTrim = stft + ltft
            val judged = FuelTrimRules.isJudgeable(coolantF, fuelSystemStatus)
            val isLean = judged && (ltft >= EngineHealthRules.LTFT_WARN_PERCENT ||
                totalTrim >= EngineHealthRules.TOTAL_TRIM_WARN_PERCENT)
            val isRich = judged && (ltft <= -EngineHealthRules.LTFT_WARN_PERCENT ||
                totalTrim <= -EngineHealthRules.TOTAL_TRIM_WARN_PERCENT)

            if (!isLean) {
                leanReadings = 0
                leanSustainSec = 0.0
            }
            if (!isRich) {
                richReadings = 0
                richSustainSec = 0.0
            }
            // A streak starting now must not inherit the conditions of the one before it.
            if (leanReadings == 0 && richReadings == 0) streakConditions.clear()
            if (isLean || isRich) {
                streakConditions += FuelTrimRules.conditionOf(rpm, speedKmh, mafGramsPerSec)
            }
            if (isLean) {
                leanReadings++
                lastReportedTrimPct = max(ltft, totalTrim).roundToInt()
            } else if (isRich) {
                richReadings++
                lastReportedTrimPct = min(ltft, totalTrim).roundToInt()
            } else if (judged && abs(ltft) < 8.0 && abs(totalTrim) < 10.0) {
                // Hysteresis: a raised warning stays up until a reading is plainly normal.
                trimIssue = null
            }
        }
        if (leanReadings > 0) leanSustainSec += dtSec
        if (richReadings > 0) richSustainSec += dtSec

        if (leanReadings >= EngineHealthRules.TRIM_MIN_READINGS &&
            leanSustainSec >= EngineHealthRules.TRIM_SUSTAIN_SEC
        ) {
            trimIssue = EngineIssue.LeanFuelTrim(lastReportedTrimPct, streakCondition())
        } else if (richReadings >= EngineHealthRules.TRIM_MIN_READINGS &&
            richSustainSec >= EngineHealthRules.TRIM_SUSTAIN_SEC
        ) {
            trimIssue = EngineIssue.RichFuelTrim(lastReportedTrimPct, streakCondition())
        }

        // 3. Warm idle stability tracking
        val isWarmStationaryIdle = coolantF >= EngineHealthRules.WARM_COOLANT_F &&
            speedKmh < 1.0 &&
            throttlePos < 18.0 &&
            rpm in 420.0..1150.0

        if (isWarmStationaryIdle) {
            stationaryIdleSec += dtSec
            if (stationaryIdleSec >= EngineHealthRules.IDLE_SETTLE_SEC) {
                val prev = lastIdleRpm
                if (prev != null && dtSec <= 1.0) {
                    val delta = abs(rpm - prev)
                    idleDeltaEma = if (idleDeltaEma == 0.0) delta else idleDeltaEma * 0.8 + delta * 0.2
                }
                lastIdleRpm = rpm
                idleMinRpm = min(idleMinRpm, rpm)
                idleMaxRpm = max(idleMaxRpm, rpm)

                val span = if (idleMaxRpm >= idleMinRpm) idleMaxRpm - idleMinRpm else 0.0
                val isHunting = (idleDeltaEma >= EngineHealthRules.IDLE_HUNT_AVG_DELTA_RPM &&
                    span >= EngineHealthRules.IDLE_HUNT_SPAN_RPM) || rpm < 520.0

                if (isHunting) {
                    huntingIdleSec += dtSec
                } else if (idleDeltaEma < 20.0) {
                    huntingIdleSec = max(0.0, huntingIdleSec - dtSec * 0.5)
                }
            }
        } else {
            stationaryIdleSec = 0.0
            lastIdleRpm = null
            idleDeltaEma = 0.0
            idleMinRpm = Double.MAX_VALUE
            idleMaxRpm = 0.0
        }

        activeIssues = listOfNotNull(
            trimIssue,
            EngineIssue.ThermostatCold(coolantF).takeIf {
                overcooledSec >= EngineHealthRules.OVERCOOL_SUSTAIN_SEC ||
                    (!reachedOperatingTemp &&
                        roadDriveSec >= EngineHealthRules.WARMUP_ROAD_DRIVE_SEC &&
                        coolantF in 33..EngineHealthRules.COLD_THERMOSTAT_F)
            },
            if (huntingIdleSec >= EngineHealthRules.IDLE_ROUGH_SUSTAIN_SEC && idleMaxRpm > idleMinRpm) {
                EngineIssue.RoughIdle(idleMinRpm.roundToInt(), idleMaxRpm.roundToInt())
            } else {
                null
            },
        )

        return activeIssue
    }

    /** The condition behind more than half of the streak, or null when it was a mixture. */
    private fun streakCondition(): EngineCondition? =
        EngineCondition.entries.firstOrNull { c ->
            streakConditions.count { it == c } * 2 > streakConditions.size
        }

    fun resetForDrive() {
        lastTrimSampleAt = null
        streakConditions.clear()
        leanReadings = 0
        richReadings = 0
        leanSustainSec = 0.0
        richSustainSec = 0.0
        lastReportedTrimPct = 0
        trimIssue = null
        roadDriveSec = 0.0
        reachedOperatingTemp = false
        overcooledSec = 0.0
        stationaryIdleSec = 0.0
        huntingIdleSec = 0.0
        lastIdleRpm = null
        idleDeltaEma = 0.0
        idleMinRpm = Double.MAX_VALUE
        idleMaxRpm = 0.0
        activeIssues = emptyList()
    }
}

/**
 * Converts a stored or newly scanned [DtcScanReport] into a banner status when a code is present.
 * Returns null when there are no confirmed or pending codes and the MIL is off.
 */
fun dtcHealthStatus(report: DtcScanReport?): VehicleHealthStatus? {
    if (report == null) return null

    val confirmed = report.confirmedCodes.firstOrNull()
    if (confirmed != null) {
        val level = if (confirmed.details.severity == DtcSeverity.CRITICAL || report.milOn) {
            HealthLevel.CRITICAL
        } else {
            HealthLevel.ADVISORY
        }
        val extraCount = report.confirmedCodes.size - 1
        val suffix = if (extraCount > 0) " (+$extraCount more)" else ""
        return VehicleHealthStatus(
            level = level,
            summary = "FAULT CODE · ${confirmed.code}$suffix",
            detail = "${confirmed.details.title}. " +
                (confirmed.details.civicSpecificNotes ?: confirmed.details.description),
        )
    }

    if (report.milOn) {
        return VehicleHealthStatus(
            level = HealthLevel.CRITICAL,
            summary = "CHECK ENGINE LIGHT ON",
            detail = "The ECU has lit the check engine light. Tap to view diagnostics.",
        )
    }

    val pending = report.pendingCodes.firstOrNull()
    if (pending != null) {
        val extraCount = report.pendingCodes.size - 1
        val suffix = if (extraCount > 0) " (+$extraCount more)" else ""
        return VehicleHealthStatus(
            level = HealthLevel.ADVISORY,
            summary = "PENDING FAULT · ${pending.code}$suffix",
            detail = "Early warning (no dash light yet): ${pending.details.title}. " +
                (pending.details.civicSpecificNotes ?: pending.details.description),
        )
    }

    return null
}

/**
 * Converts a sustained [EngineIssue] into a banner status and plain-English explanation.
 */
fun engineIssueHealthStatus(issue: EngineIssue?): VehicleHealthStatus? = when (issue) {
    is EngineIssue.LeanFuelTrim -> VehicleHealthStatus(
        level = HealthLevel.ADVISORY,
        summary = "LEAN FUEL MIXTURE · +${issue.trimPercent}%",
        detail = "The engine has too little fuel for the air it is getting, so the computer is " +
            "adding ${issue.trimPercent}% more. " + when (issue.condition) {
            EngineCondition.IDLE ->
                "It is happening at idle, which points to a small air leak such as a cracked " +
                    "intake boot or vacuum hose."
            EngineCondition.CLIMB ->
                "It is happening while the engine works hard, which points to fuel supply or a " +
                    "dirty air-flow sensor rather than a vacuum leak."
            EngineCondition.CRUISE, null ->
                "The cause could be an air leak, a dirty air-flow sensor or fuel supply."
        } + " Health → Codes compares it across recent drives.",
    )

    is EngineIssue.RichFuelTrim -> VehicleHealthStatus(
        level = HealthLevel.ADVISORY,
        summary = "RICH FUEL MIXTURE · ${issue.trimPercent}%",
        detail = "The engine is getting more fuel than it needs, so the computer is removing " +
            "${abs(issue.trimPercent)}%. Check for a purge valve stuck open or a leaking " +
            "fuel injector.",
    )

    is EngineIssue.ThermostatCold -> VehicleHealthStatus(
        level = HealthLevel.ADVISORY,
        summary = "RUNNING TOO COLD · ${issue.coolantF}°F",
        detail = "Coolant stayed at ${issue.coolantF}°F instead of 178–198°F after driving at " +
            "road speed. A thermostat stuck open reduces MPG and increases engine wear.",
    )

    is EngineIssue.RoughIdle -> VehicleHealthStatus(
        level = HealthLevel.ADVISORY,
        summary = "ROUGH WARM IDLE · ${issue.minRpm}–${issue.maxRpm} RPM",
        detail = "Warm idle is hunting between ${issue.minRpm} and ${issue.maxRpm} RPM instead " +
            "of holding a steady ~700 RPM. Check for throttle body carbon buildup or worn spark plugs.",
    )

    null -> null
}

/**
 * Persists the last [DtcScanReport] so the Health -> Codes screen remembers the last scan
 * after the ignition is switched off.
 */
interface DtcReportStore {
    fun load(): DtcScanReport?
    fun save(report: DtcScanReport)
}

class InMemoryDtcReportStore(private var stored: DtcScanReport? = null) : DtcReportStore {
    override fun load(): DtcScanReport? = stored
    override fun save(report: DtcScanReport) {
        stored = report
    }
}
