package com.shieldrj.civic5mt.data

import android.content.Context
import com.shieldrj.civic5mt.core.ClutchProfile
import com.shieldrj.civic5mt.core.DtcScanReport
import com.shieldrj.civic5mt.core.EngineCondition
import com.shieldrj.civic5mt.core.FuelCalibrationState
import com.shieldrj.civic5mt.core.FuelTrimHistory
import com.shieldrj.civic5mt.core.FuelTrimRules
import com.shieldrj.civic5mt.core.LifetimeStats
import com.shieldrj.civic5mt.core.OilLifeProfile
import com.shieldrj.civic5mt.core.diagnoseMixture
import com.shieldrj.civic5mt.service.PrefsClutchProfileStore
import com.shieldrj.civic5mt.service.PrefsDtcReportStore
import com.shieldrj.civic5mt.service.PrefsFuelCalibrationStore
import com.shieldrj.civic5mt.service.PrefsFuelTrimStore
import com.shieldrj.civic5mt.service.PrefsLifetimeStore
import com.shieldrj.civic5mt.service.PrefsOilProfileStore
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Everything the car's written history is made from. */
data class CarHistory(
    val writtenAt: Long,
    val lifetime: LifetimeStats? = null,
    val oil: OilLifeProfile? = null,
    val clutch: ClutchProfile? = null,
    val calibration: FuelCalibrationState? = null,
    val trims: FuelTrimHistory? = null,
    val scan: DtcScanReport? = null,
    val warnings: List<WarningEntity> = emptyList(),
    val trips: List<TripEntity> = emptyList(),
    val months: List<MonthlyCondition> = emptyList(),
)

/**
 * The car's history as one text file, for an AI or a mechanic to read.
 *
 * The full trace is half a million rows, which no chat will take, so this carries the averages
 * a diagnosis starts from and says where the rest is. It also says what the figures cannot
 * show: a reader who does not know the clutch figure is modelled will quote it as a measurement.
 */
object CarReport {
    const val FILE_NAME = "civic5mt-car-history.txt"
    private const val MAX_WARNINGS = 200
    private const val MAX_TRIPS = 60

    suspend fun build(context: Context): String {
        val dao = TripDatabase.get(context).tripDao()
        return render(
            CarHistory(
                writtenAt = System.currentTimeMillis(),
                lifetime = PrefsLifetimeStore(context).load(),
                oil = PrefsOilProfileStore(context).load(),
                clutch = PrefsClutchProfileStore(context).load(),
                calibration = PrefsFuelCalibrationStore(context).load(),
                trims = PrefsFuelTrimStore(context).load(),
                scan = PrefsDtcReportStore(context).load(),
                warnings = dao.getAllWarnings(),
                trips = dao.getAllTrips().filter { !it.simulated && it.endedAt != null },
                months = dao.monthlyConditions(),
            ),
        )
    }

    fun render(h: CarHistory, zone: ZoneId = ZoneId.systemDefault()): String = buildString {
        val day = DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.ROOT).withZone(zone)
        val minute = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.ROOT).withZone(zone)
        fun day(ms: Long) = day.format(Instant.ofEpochMilli(ms))
        fun minute(ms: Long) = minute.format(Instant.ofEpochMilli(ms))
        fun n(v: Double?, digits: Int = 1) = v?.let { "%.${digits}f".format(Locale.ROOT, it) } ?: "-"
        fun signed(v: Double?) = v?.let { "%+.1f".format(Locale.ROOT, it) } ?: "-"
        fun row(vararg cells: Any?) = appendLine(cells.joinToString(" | ", "| ", " |") { "${it ?: "-"}" })
        fun head(vararg cells: String) {
            row(*cells)
            row(*Array(cells.size) { "---" })
        }

        appendLine("# 2013 Honda Civic LX: car history")
        appendLine()
        appendLine("Written ${minute(h.writtenAt)} by the owner's OBD-II logging app.")
        appendLine("All times are in the ${zone.id} time zone, where the phone was when this was written.")
        appendLine()
        appendLine("If you are an AI reading this: help the owner, who is not a mechanic, understand")
        appendLine("how the car is doing. Rank likely causes, start with the cheapest check, say how")
        appendLine("sure you are, and say when the data cannot settle something. Read the limits at")
        appendLine("the end before relying on a figure.")

        appendLine()
        appendLine("## The car")
        appendLine("- 2013 Honda Civic LX sedan, 5-speed manual, 1.8L R18Z1 SOHC i-VTEC, timing chain")
        h.calibration?.fills?.lastOrNull { it.odometerAtFill != null }?.let {
            appendLine("- Odometer: ${n(it.odometerAtFill, 0)} mi at the fill on ${day(it.detectedAtMillis)}")
        }
        h.lifetime?.let {
            appendLine("- Recorded by the app: ${n(it.totalMiles, 0)} mi at ${n(it.lifetimeMpg)} mpg")
        }
        h.oil?.let { appendLine("- Oil life: ${n(it.oilLifePercent, 0)}% (calculated, not tested)") }
        h.clutch?.let {
            appendLine(
                "- Clutch: ${n(it.clutchHealthPercent, 0)}% (modelled" +
                    (if (it.baselineKnown) "" else "; wear before the app was installed is unknown") +
                    "), ${it.abnormalSlipCount} abnormal slips seen",
            )
        }

        appendLine()
        appendLine("## Trouble codes")
        val scan = h.scan
        if (scan == null) {
            appendLine("Never scanned.")
        } else {
            appendLine("Last scan ${minute(scan.timestamp)}. Check engine light ${if (scan.milOn) "ON" else "off"}.")
            listOf(
                "Pending" to scan.pendingCodes,
                "Confirmed" to scan.confirmedCodes,
                "Permanent" to scan.permanentCodes,
            ).forEach { (label, codes) ->
                val text = codes.joinToString { c ->
                    c.code + " " + c.details.title + (c.freezeFrame?.let { f ->
                        " (stored at ${f.rpm} rpm, ${f.speedMph} mph, ${f.coolantTempF}F, load " +
                            "${f.calcLoad}%, trims ${f.fuelTrimSt}/${f.fuelTrimLt}%)"
                    } ?: "")
                }
                appendLine("- $label: ${text.ifEmpty { "none" }}")
            }
            scan.software?.let {
                appendLine("- Engine computer software: ${it.calibrationId}, checksum (CVN) ${it.checksum ?: "not given"}")
            }
        }

        appendLine()
        appendLine("## Fuel mixture")
        val factor = h.calibration?.takeIf { it.fuelCalibrated }?.fuelCorrectionFactor
        val trims = h.trims ?: FuelTrimHistory()
        appendLine("Average total fuel trim (short + long) over the last ${trims.recentDriveCount} drives, or further")
        appendLine("back for a condition with under ${FuelTrimRules.MIN_READINGS} readings in them. Positive")
        appendLine("means fuel is being added. Honda's P0171 test calls short-term trim of +25% too high.")
        EngineCondition.entries.forEach { c ->
            val t = trims.recentTally(c)
            appendLine("- ${c.name.lowercase()}: " + if (t.count == 0) "no readings" else "${signed(t.average)}% from ${t.count} readings")
        }
        diagnoseMixture(trims, factor).let { appendLine("App's reading: ${it.headline}. ${it.detail}") }
        factor?.let { appendLine("Pump gallons come to ${n(it, 3)} times what the air-flow sensor implies.") }

        appendLine()
        appendLine("## Warnings")
        if (h.warnings.isEmpty()) {
            appendLine("None recorded. Warnings before this log was added were not saved.")
        } else {
            val shown = h.warnings.sortedByDescending { it.startedAt }.take(MAX_WARNINGS)
            appendLine("${h.warnings.size} recorded, newest first. Readings are from the moment each one started.")
            appendLine()
            head("Started", "Lasted", "Warning", "mph", "rpm", "coolant F", "load %", "short trim %", "long trim %", "volts")
            shown.forEach {
                row(
                    minute(it.startedAt), formatLasted(it.lastSeenAt - it.startedAt), it.summary,
                    it.speedMph, it.rpm, it.coolantF, it.loadPct, signed(it.stft), signed(it.ltft),
                    n(it.volts),
                )
            }
        }

        appendLine()
        appendLine("## Warm-engine averages by month")
        appendLine("Coolant above 175F, real drives only, one reading a second. \"climb\" is hard pulling and")
        appendLine("exists only where airflow was saved; before that, hard pulling is inside town and highway.")
        appendLine()
        head("Month", "Condition", "Minutes", "rpm", "lambda", "total trim %", "volts avg", "volts min", "coolant F avg", "coolant F max")
        h.months.forEach {
            row(
                it.month, it.condition, n(it.seconds / 60.0, 0), n(it.rpm, 0), n(it.lambda, 3),
                signed(it.trim), n(it.volts, 2), n(it.voltsMin, 2), n(toF(it.coolantC), 0), n(toF(it.coolantMaxC), 0),
            )
        }

        val fills = h.calibration?.fills.orEmpty()
        if (fills.isNotEmpty()) {
            appendLine()
            appendLine("## Fill-ups")
            appendLine()
            head("Date", "Pump gallons", "Filled to click", "Odometer", "Miles watched since last", "Gallons the app counted")
            fills.asReversed().forEach {
                row(
                    day(it.detectedAtMillis), n(it.pumpGallons, 3), if (it.filledToShutoff) "yes" else "no",
                    n(it.odometerAtFill, 0), n(it.spanRawMiles, 0), n(it.spanRawGallons, 2),
                )
            }
        }

        appendLine()
        appendLine("## Drives")
        val recent = h.trips.sortedByDescending { it.startedAt }.take(MAX_TRIPS)
        appendLine("${h.trips.size} recorded. The latest ${recent.size}:")
        appendLine()
        head("Started", "Miles", "Minutes", "mpg", "Idle min", "Top mph", "Top rpm")
        recent.forEach {
            row(
                minute(it.startedAt), n(it.distanceMiles), n(it.durationSec / 60, 0), n(it.avgMpg),
                n(it.idleSec / 60, 0), n(it.maxSpeedMph, 0), n(it.maxRpm, 0),
            )
        }

        appendLine()
        appendLine("## Limits")
        appendLine("- The app misses the first seconds of a drive and any drive the phone was not on.")
        appendLine("- Clutch and oil life are calculated. Nobody has measured either.")
        appendLine("- 12.4 to 12.7 V at a steady warm cruise is normal: Honda rests the alternator on purpose.")
        appendLine("- Lambda above 1.2 is fuel cut while coasting and is left out of the averages.")
        appendLine("- Warm idle is about 700 to 750 rpm. Repairs and symptoms are not recorded here; ask the owner.")
        appendLine("- The second-by-second data is in the civic5mt-trace-YYYY-MM.csv.gz files in the backup folder.")
    }

    private fun toF(c: Double?): Double? = c?.let { it * 9 / 5 + 32 }

    internal fun formatLasted(ms: Long): String {
        val s = ms / 1000
        return when {
            s < 60 -> "$s sec"
            s < 3600 -> "${s / 60} min"
            else -> "${s / 3600} h ${s % 3600 / 60} min"
        }
    }
}
