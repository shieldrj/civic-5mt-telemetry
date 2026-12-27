package com.shieldrj.civic5mt.data

import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream
import java.io.OutputStream
import java.time.Instant
import java.time.ZoneOffset
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/** The folder backups live in, reduced to what the backup needs so a test can supply one. */
interface BackupFolder {
    /** Every file name in the folder, or null when the folder cannot be read at all. */
    fun names(): Set<String>?

    fun read(name: String): InputStream?

    /** Replaces the file's contents, creating it if needed. False when it could not be written. */
    fun write(name: String, block: (OutputStream) -> Unit): Boolean
}

/**
 * The trip history, in and out of the backup folder.
 *
 * Two shapes for two sizes. The drives themselves are a few hundred short rows and travel
 * inside the main JSON document. The 1 Hz trace is half a million rows after four months, so
 * it goes out as one compressed file per month, and only a month that has gained rows since it
 * was last written is written again - which at the end of a drive is one file, not all of them.
 *
 * Everything is keyed by when a drive started rather than by its row id. Ids are handed out by
 * whichever phone inserted the row, so on a replacement phone they mean something else.
 */
class TripArchive(private val dao: TripDao, private val folder: BackupFolder) {

    data class WriteResult(val ledger: Map<String, Int>, val complete: Boolean)

    data class RestoreResult(val trips: Int, val samples: Int)

    /**
     * Writes every month whose trace has changed.
     *
     * @param ledger how many rows this install last wrote for each month
     */
    suspend fun writeTraces(ledger: Map<String, Int>): WriteResult {
        val existing = folder.names() ?: return WriteResult(ledger, complete = false)
        val next = ledger.toMutableMap()
        var complete = true

        dao.getAllTrips().groupBy { monthOf(it.startedAt) }.forEach { (month, trips) ->
            val name = traceFileName(month)
            val rows = trips.sumOf { dao.countSamples(it.id) }
            val onDisk = name in existing
            if (rows == 0 || (onDisk && ledger[month] == rows)) return@forEach

            // A file this install never wrote came from another one - an older phone, usually.
            // It is only replaced by a trace at least as long as the one it holds.
            if (onDisk && month !in ledger && countRows(name) > rows) return@forEach

            // Read before the file is opened: opening truncates it, and the block below is
            // not a place a database call can be made from.
            val lines = trips.flatMap { trip ->
                dao.getSamples(trip.id).map { sampleLine(trip.startedAt, it) }
            }
            val written = folder.write(name) { out ->
                GZIPOutputStream(out).bufferedWriter().use { writer ->
                    writer.append(TRACE_HEADER).append('\n')
                    lines.forEach { writer.append(it).append('\n') }
                }
            }
            if (written) next[month] = lines.size else complete = false
        }
        return WriteResult(next, complete)
    }

    /** Adds the drives this phone does not have, and the trace that belongs to each. */
    suspend fun restore(backedUp: List<TripEntity>): RestoreResult {
        val known = dao.getAllTrips().map { it.startedAt }.toSet()
        val missing = backedUp.filter { it.startedAt !in known }.distinctBy { it.startedAt }
        if (missing.isEmpty()) return RestoreResult(0, 0)

        val newIds = missing.associate { it.startedAt to dao.insertTrip(it.copy(id = 0)) }
        var samples = 0

        missing.map { monthOf(it.startedAt) }.distinct().forEach { month ->
            val batch = mutableListOf<TripSampleEntity>()
            // A damaged file gives up the rows before the damage rather than none of them.
            val stream = folder.read(traceFileName(month)) ?: return@forEach
            stream.use { raw ->
                val lines = readableLines(raw).iterator()
                while (lines.hasNext()) {
                    val sample = parseSampleLine(lines.next(), newIds) ?: continue
                    batch += sample
                    if (batch.size >= INSERT_BATCH) {
                        dao.insertSamples(batch.toList())
                        samples += batch.size
                        batch.clear()
                    }
                }
            }
            if (batch.isNotEmpty()) {
                dao.insertSamples(batch.toList())
                samples += batch.size
            }
        }
        return RestoreResult(missing.size, samples)
    }

    private fun countRows(name: String): Int =
        folder.read(name)?.use { raw -> readableLines(raw).count { !it.startsWith(HEADER_START) } } ?: 0

    private fun readableLines(raw: InputStream): Sequence<String> = sequence {
        val reader = runCatching { GZIPInputStream(raw).bufferedReader() }.getOrNull()
            ?: return@sequence
        while (true) yield(runCatching { reader.readLine() }.getOrNull() ?: break)
    }

    companion object {
        private const val INSERT_BATCH = 500
        private const val HEADER_START = "trip_started_ms"
        internal const val TRACE_HEADER =
            "trip_started_ms,at_ms,speed_mph,rpm,mpg,coolant_c,throttle_pct,lambda," +
                "maf_gps,load_pct,stft,ltft,fuel_status,volts,timing_deg,outside_c," +
                "fuel_level_pct,post_cat_volts"

        /** Months written before 2026-12-27 stop at lambda, and must still restore. */
        private const val ORIGINAL_COLUMNS = 8
        private const val ALL_COLUMNS = 18

        /** UTC, so a file name does not depend on where the phone was when it was written. */
        internal fun monthOf(millis: Long): String =
            Instant.ofEpochMilli(millis).atZone(ZoneOffset.UTC)
                .let { "%04d-%02d".format(java.util.Locale.ROOT, it.year, it.monthValue) }

        internal fun traceFileName(month: String): String = "civic5mt-trace-$month.csv.gz"

        internal fun sampleLine(tripStartedAt: Long, s: TripSampleEntity): String = listOf(
            tripStartedAt, s.at, s.speedMph, s.rpm, s.mpg, s.coolantC, s.throttlePct,
            // Empty rather than zero: this car may have no reading, and zero is a reading.
            s.lambda ?: "",
            s.mafGps ?: "", s.loadPct ?: "", s.stft ?: "", s.ltft ?: "", s.fuelStatus ?: "",
            s.volts ?: "", s.timingDeg ?: "", s.outsideC ?: "", s.fuelLevelPct ?: "",
            s.postCatVolts ?: "",
        ).joinToString(",")

        /** Null for the header, a malformed line, or a drive that is not being restored. */
        internal fun parseSampleLine(line: String, tripIds: Map<Long, Long>): TripSampleEntity? {
            val f = line.split(',')
            if (f.size != ORIGINAL_COLUMNS && f.size != ALL_COLUMNS) return null
            fun extra(i: Int): Double? = f.getOrNull(i)?.toDoubleOrNull()
            return TripSampleEntity(
                tripId = f[0].toLongOrNull()?.let(tripIds::get) ?: return null,
                at = f[1].toLongOrNull() ?: return null,
                speedMph = f[2].toDoubleOrNull() ?: return null,
                rpm = f[3].toDoubleOrNull() ?: return null,
                mpg = f[4].toDoubleOrNull() ?: return null,
                coolantC = f[5].toDoubleOrNull() ?: return null,
                throttlePct = f[6].toDoubleOrNull() ?: return null,
                lambda = f[7].toDoubleOrNull(),
                mafGps = extra(8), loadPct = extra(9), stft = extra(10), ltft = extra(11),
                fuelStatus = f.getOrNull(12)?.toIntOrNull(), volts = extra(13),
                timingDeg = extra(14), outsideC = extra(15), fuelLevelPct = extra(16),
                postCatVolts = extra(17),
            )
        }

        fun tripsToJson(trips: List<TripEntity>): JSONArray = JSONArray().also { array ->
            trips.forEach { t ->
                array.put(
                    JSONObject()
                        .put("startedAt", t.startedAt)
                        .put("endedAt", t.endedAt ?: JSONObject.NULL)
                        .put("distanceMiles", t.distanceMiles)
                        .put("fuelGallons", t.fuelGallons)
                        .put("avgMpg", t.avgMpg)
                        .put("durationSec", t.durationSec)
                        .put("idleSec", t.idleSec)
                        .put("coastingSec", t.coastingSec)
                        .put("maxSpeedMph", t.maxSpeedMph)
                        .put("maxRpm", t.maxRpm)
                        .put("ecoScore", t.ecoScore)
                        .put("simulated", t.simulated)
                )
            }
        }

        fun warningsToJson(warnings: List<WarningEntity>): JSONArray = JSONArray().also { array ->
            warnings.forEach { w ->
                array.put(
                    JSONObject()
                        .put("kind", w.kind)
                        .put("startedAt", w.startedAt)
                        .put("lastSeenAt", w.lastSeenAt)
                        .put("critical", w.critical)
                        .put("summary", w.summary)
                        .put("detail", w.detail ?: JSONObject.NULL)
                        .put("rpm", w.rpm)
                        .put("speedMph", w.speedMph)
                        .put("coolantF", w.coolantF)
                        .put("loadPct", w.loadPct ?: JSONObject.NULL)
                        .put("stft", w.stft ?: JSONObject.NULL)
                        .put("ltft", w.ltft ?: JSONObject.NULL)
                        .put("volts", w.volts ?: JSONObject.NULL)
                )
            }
        }

        fun parseWarnings(array: JSONArray?): List<WarningEntity> {
            if (array == null) return emptyList()
            fun JSONObject.number(key: String): Double? = if (isNull(key)) null else optDouble(key)
            return (0 until array.length()).mapNotNull { i ->
                val j = array.optJSONObject(i) ?: return@mapNotNull null
                val startedAt = j.optLong("startedAt").takeIf { it > 0 } ?: return@mapNotNull null
                WarningEntity(
                    kind = j.optString("kind").ifEmpty { return@mapNotNull null },
                    startedAt = startedAt,
                    lastSeenAt = j.optLong("lastSeenAt", startedAt),
                    critical = j.optBoolean("critical"),
                    summary = j.optString("summary"),
                    detail = if (j.isNull("detail")) null else j.optString("detail"),
                    rpm = j.optInt("rpm"),
                    speedMph = j.optInt("speedMph"),
                    coolantF = j.optInt("coolantF"),
                    loadPct = j.number("loadPct")?.toInt(),
                    stft = j.number("stft"),
                    ltft = j.number("ltft"),
                    volts = j.number("volts"),
                )
            }
        }

        fun parseTrips(array: JSONArray?): List<TripEntity> {
            if (array == null) return emptyList()
            return (0 until array.length()).mapNotNull { i ->
                val j = array.optJSONObject(i) ?: return@mapNotNull null
                TripEntity(
                    startedAt = j.optLong("startedAt").takeIf { it > 0 } ?: return@mapNotNull null,
                    endedAt = if (j.isNull("endedAt")) null else j.optLong("endedAt"),
                    distanceMiles = j.optDouble("distanceMiles", 0.0),
                    fuelGallons = j.optDouble("fuelGallons", 0.0),
                    avgMpg = j.optDouble("avgMpg", 0.0),
                    durationSec = j.optDouble("durationSec", 0.0),
                    idleSec = j.optDouble("idleSec", 0.0),
                    coastingSec = j.optDouble("coastingSec", 0.0),
                    maxSpeedMph = j.optDouble("maxSpeedMph", 0.0),
                    maxRpm = j.optDouble("maxRpm", 0.0),
                    ecoScore = j.optInt("ecoScore", 0),
                    simulated = j.optBoolean("simulated", false),
                )
            }
        }
    }
}
