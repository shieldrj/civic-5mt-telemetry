package com.shieldrj.civic5mt.core

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * What the engine was doing when a fuel trim was read.
 *
 * One trim figure says the mixture is being corrected. Where it is worst says why, and that is
 * the comparison a mechanic makes first: a vacuum leak lets in a fixed trickle of air, which is
 * a large share of what an idling engine breathes and almost nothing at full pull, while a weak
 * fuel supply keeps up at idle and falls behind on a hill.
 */
enum class EngineCondition { IDLE, CRUISE, CLIMB }

object FuelTrimRules {
    /**
     * Air per crank revolution (g) above which the engine is pulling hard.
     *
     * Measured on this car: over 2026-08 to 2026-12, 0.55 g/rev is passed for 23% of warm
     * driving above 40 mph and is what the long morning climbs hold; full throttle reads 0.91.
     */
    const val CLIMB_AIR_GRAMS_PER_REV: Double = 0.55

    /** Below this road speed (km/h) a turning engine is idling, or is pulling away and unjudged. */
    const val MOVING_KMH: Double = 10.0
    const val IDLE_MAX_RPM: Double = 1150.0

    /** An average correction smaller than this is ordinary wear and fuel variation. */
    const val NOTABLE_PERCENT: Double = 10.0

    /** How much worse one condition must be than another before the difference means anything. */
    const val CONTRAST_PERCENT: Double = 5.0

    /** Readings needed in a condition before its average is used, and drives behind the verdict. */
    const val MIN_READINGS: Int = 30
    const val MIN_DRIVES: Int = 2

    /** Drives the verdict is taken over, so a repair shows up within about a week. */
    const val RECENT_DRIVES: Int = 10
    const val KEPT_DRIVES: Int = 60

    /** Pump receipts within this of the air meter's fuel figure clear the air meter. */
    const val AIR_METER_AGREES: Double = 0.05

    const val SAVE_INTERVAL_MS: Long = 30_000

    fun conditionOf(rpm: Double, speedKmh: Double, mafGramsPerSec: Double?): EngineCondition? {
        if (rpm < CivicSpecs.ENGINE_RUNNING_RPM) return null
        if (speedKmh < 1.0) return if (rpm <= IDLE_MAX_RPM) EngineCondition.IDLE else null
        if (speedKmh < MOVING_KMH || mafGramsPerSec == null) return null
        val airPerRev = mafGramsPerSec * 60.0 / rpm
        return if (airPerRev >= CLIMB_AIR_GRAMS_PER_REV) EngineCondition.CLIMB else EngineCondition.CRUISE
    }

    /** Whether a trim means anything now: warm, and correcting from the sensor. */
    fun isJudgeable(coolantF: Int, fuelSystemStatus: Int?): Boolean =
        coolantF >= 158 && (fuelSystemStatus == null || isClosedLoop(fuelSystemStatus))
}

/** Total trim (short plus long term) summed over the readings taken in one condition. */
data class TrimTally(val count: Int = 0, val sumPercent: Double = 0.0) {
    val average: Double get() = if (count > 0) sumPercent / count else 0.0
    operator fun plus(other: TrimTally) = TrimTally(count + other.count, sumPercent + other.sumPercent)
}

/** The moment a mixture warning came up. Positive is fuel being added. */
data class TrimAlert(
    val atMillis: Long,
    val trimPercent: Int,
    val condition: EngineCondition?,
    val rpm: Int,
    val speedMph: Int,
)

data class TrimDrive(
    val startedAtMillis: Long,
    val tallies: Map<EngineCondition, TrimTally> = emptyMap(),
    val alert: TrimAlert? = null,
)

data class FuelTrimHistory(val drives: List<TrimDrive> = emptyList()) {
    private val recent: List<TrimDrive> get() = drives.takeLast(FuelTrimRules.RECENT_DRIVES)

    val recentDriveCount: Int get() = recent.size

    /**
     * The last [FuelTrimRules.RECENT_DRIVES] drives, reaching further back only while those hold
     * too few readings to average.
     *
     * With a fixed window, a week of errands after a few freeway drives pushed the climb readings
     * out and a figure already on screen went back to "not enough yet".
     */
    fun recentTally(condition: EngineCondition): TrimTally {
        var total = TrimTally()
        drives.asReversed().forEachIndexed { age, drive ->
            if (age >= FuelTrimRules.RECENT_DRIVES && total.count >= FuelTrimRules.MIN_READINGS) return total
            drive.tallies[condition]?.let { total += it }
        }
        return total
    }

    /** Warnings raised in the recent drives, oldest first. */
    val recentAlerts: List<TrimAlert> get() = recent.mapNotNull { it.alert }
}

interface FuelTrimStore {
    fun load(): FuelTrimHistory?
    fun save(history: FuelTrimHistory)
}

class InMemoryFuelTrimStore(private var stored: FuelTrimHistory? = null) : FuelTrimStore {
    override fun load(): FuelTrimHistory? = stored
    override fun save(history: FuelTrimHistory) {
        stored = history
    }
}

/**
 * Sorts every trim reading by what the engine was doing, and keeps the totals across drives.
 *
 * Until this existed a mixture warning left nothing behind: the trims were not in the trip
 * record, so the only advice the app could give was the full list of possible causes.
 */
class FuelTrimStudy(
    private val store: FuelTrimStore = InMemoryFuelTrimStore(),
    private val clock: MillisClock = SystemMillisClock,
) {
    var history: FuelTrimHistory = store.load() ?: FuelTrimHistory()
        private set

    /** Null until this drive has a reading worth keeping, so an empty drive leaves no entry. */
    private var current: TrimDrive? = null
    private var lastSampleAt: Long? = null
    private var savedAt: Long = 0
    private var dirty = false

    fun observe(
        rpm: Double,
        speedKmh: Double,
        mafGramsPerSec: Double,
        coolantF: Int,
        stft: Double,
        ltft: Double,
        fuelSystemStatus: Int?,
        trimSampledAtMillis: Long?,
    ) {
        if (trimSampledAtMillis == null || trimSampledAtMillis == lastSampleAt) return
        lastSampleAt = trimSampledAtMillis
        if (!FuelTrimRules.isJudgeable(coolantF, fuelSystemStatus)) return
        val condition = FuelTrimRules.conditionOf(rpm, speedKmh, mafGramsPerSec) ?: return

        val drive = current ?: TrimDrive(startedAtMillis = clock.nowMillis())
        val tally = (drive.tallies[condition] ?: TrimTally()) + TrimTally(1, stft + ltft)
        put(drive.copy(tallies = drive.tallies + (condition to tally)))
        if (clock.nowMillis() - savedAt >= FuelTrimRules.SAVE_INTERVAL_MS) flush()
    }

    /** Keeps the first mixture warning of a drive. */
    fun noteIssue(issue: EngineIssue?, rpm: Double, speedKmh: Double) {
        val (percent, condition) = when (issue) {
            is EngineIssue.LeanFuelTrim -> issue.trimPercent to issue.condition
            is EngineIssue.RichFuelTrim -> issue.trimPercent to issue.condition
            else -> return
        }
        val drive = current ?: TrimDrive(startedAtMillis = clock.nowMillis())
        if (drive.alert != null) return
        put(
            drive.copy(
                alert = TrimAlert(
                    atMillis = clock.nowMillis(),
                    trimPercent = percent,
                    condition = condition,
                    rpm = rpm.roundToInt(),
                    speedMph = (speedKmh * KM_PER_HOUR_TO_MPH).roundToInt(),
                ),
            ),
        )
        flush()
    }

    fun startDrive() {
        flush()
        current = null
        lastSampleAt = null
    }

    fun flush() {
        if (!dirty) return
        store.save(history)
        savedAt = clock.nowMillis()
        dirty = false
    }

    private fun put(drive: TrimDrive) {
        val earlier = if (current != null) history.drives.dropLast(1) else history.drives
        current = drive
        history = FuelTrimHistory((earlier + drive).takeLast(FuelTrimRules.KEPT_DRIVES))
        dirty = true
    }
}

enum class MixtureVerdict { GATHERING, NORMAL, LEAN_AT_IDLE, LEAN_UNDER_LOAD, LEAN_EVERYWHERE, RICH }

data class MixtureFinding(val verdict: MixtureVerdict, val headline: String, val detail: String)

/**
 * What the pattern across recent drives points to, in words for someone who is not a mechanic.
 *
 * [pumpFuelFactor] is [FuelCalibrationState.fuelCorrectionFactor] when receipts back it, else
 * null. It is an independent check on the air meter: the app works out fuel from metered air, so
 * a meter reading 15% low would leave the pump selling 15% more than the app counted.
 */
fun diagnoseMixture(history: FuelTrimHistory, pumpFuelFactor: Double?): MixtureFinding {
    fun average(c: EngineCondition): Double? =
        history.recentTally(c).takeIf { it.count >= FuelTrimRules.MIN_READINGS }?.average

    val idle = average(EngineCondition.IDLE)
    val cruise = average(EngineCondition.CRUISE)
    val climb = average(EngineCondition.CLIMB)
    val known = listOfNotNull(idle, cruise, climb)

    if (history.recentDriveCount < FuelTrimRules.MIN_DRIVES || idle == null || climb == null) {
        return MixtureFinding(
            MixtureVerdict.GATHERING,
            "Still collecting readings",
            "The app is comparing how much fuel the engine computer adds while idling, cruising " +
                "and climbing. A few normal drives are enough. Where the number is highest " +
                "points to the cause.",
        )
    }

    val highest = known.max()
    val lowest = known.min()

    if (lowest <= -FuelTrimRules.NOTABLE_PERCENT && abs(lowest) > highest) {
        return MixtureFinding(
            MixtureVerdict.RICH,
            "Computer is removing fuel",
            "The engine is getting more fuel than it needs, so the computer takes some away. " +
                "Usual causes are a leaking injector, a purge valve stuck open, or fuel " +
                "pressure that is too high.",
        )
    }

    if (highest < FuelTrimRules.NOTABLE_PERCENT) {
        val alerts = history.recentAlerts
        return MixtureFinding(
            MixtureVerdict.NORMAL,
            "Average correction is normal",
            if (alerts.isEmpty()) {
                "The computer is making only small adjustments. Nothing here needs a repair."
            } else {
                val climbing = alerts.count { it.condition == EngineCondition.CLIMB }
                "A warning came up on ${alerts.size} of the last ${history.recentDriveCount} " +
                    "drives" + (if (climbing > 0) ", $climbing of them while climbing" else "") +
                    ", but the average stays small. Keep an eye on whether it grows."
            },
        )
    }

    val other = min(cruise ?: climb, climb)
    if (idle >= FuelTrimRules.NOTABLE_PERCENT && idle - other >= FuelTrimRules.CONTRAST_PERCENT) {
        return MixtureFinding(
            MixtureVerdict.LEAN_AT_IDLE,
            "Looks like a small air leak",
            "The computer adds the most fuel at idle and less when the engine works hard. That " +
                "is the pattern of air leaking in after the air filter. Check the rubber intake " +
                "boot and the small vacuum hoses for cracks.",
        )
    }

    val airMeterCleared = pumpFuelFactor != null &&
        abs(pumpFuelFactor - 1.0) <= FuelTrimRules.AIR_METER_AGREES
    val airMeterLow = pumpFuelFactor != null &&
        pumpFuelFactor - 1.0 > FuelTrimRules.AIR_METER_AGREES
    val receipts = when {
        airMeterCleared -> " Your pump receipts agree with the air-flow sensor, so fuel supply " +
            "(a tired pump or clogged filter) is the better suspect. A shop can settle it with " +
            "a fuel-pressure test."
        airMeterLow -> " Your pump receipts show more fuel used than the air-flow sensor " +
            "accounts for, so check that sensor first. It may only need cleaning."
        else -> " The two usual causes are a dirty air-flow sensor, which is cheap to clean, " +
            "and weak fuel supply, which a shop can check with a fuel-pressure test."
    }

    if (climb - min(idle, cruise ?: idle) >= FuelTrimRules.CONTRAST_PERCENT) {
        return MixtureFinding(
            MixtureVerdict.LEAN_UNDER_LOAD,
            "Short of fuel when working hard",
            "The computer adds the most fuel on climbs and less at idle. A vacuum leak does the " +
                "opposite, so that is unlikely.$receipts",
        )
    }

    return MixtureFinding(
        MixtureVerdict.LEAN_EVERYWHERE,
        "Adding fuel all the time",
        "The computer adds about ${max(highest, 0.0).roundToInt()}% whether idling or climbing. " +
            "That is not how a small vacuum leak behaves.$receipts",
    )
}
