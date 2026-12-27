package com.shieldrj.civic5mt.data

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The trip history surviving a lost phone.
 *
 * Every case here goes out to files and comes back into an empty database, because that is the
 * only direction in which a backup that does not work is ever discovered.
 */
class TripArchiveTest {

    private val september = 1_788_900_000_000L // 2026-09-08
    private val october = 1_791_500_000_000L // 2026-10-08

    private class MemoryFolder : BackupFolder {
        val files = mutableMapOf<String, ByteArray>()
        val writes = mutableListOf<String>()
        var readable = true

        override fun names(): Set<String>? = files.keys.toSet().takeIf { readable }
        override fun read(name: String): InputStream? = files[name]?.let(::ByteArrayInputStream)
        override fun write(name: String, block: (OutputStream) -> Unit): Boolean {
            files[name] = ByteArrayOutputStream().also(block).toByteArray()
            writes += name
            return true
        }
    }

    private suspend fun MemoryTripDao.drive(startedAt: Long, seconds: Int, ended: Boolean = true): Long {
        val id = insertTrip(
            TripEntity(
                startedAt = startedAt,
                endedAt = if (ended) startedAt + seconds * 1000L else null,
                distanceMiles = 39.553, fuelGallons = 1.0421, avgMpg = 37.95, durationSec = 2896.76,
                idleSec = 210.5, coastingSec = 95.2, maxSpeedMph = 71.4, maxRpm = 3410.0,
                ecoScore = 97,
            )
        )
        insertSamples(
            (0 until seconds).map {
                TripSampleEntity(
                    tripId = id, at = startedAt + it * 1000L, speedMph = 30.0 + it / 7.0,
                    rpm = 2100.25, mpg = 41.2, coolantC = 88.0, throttlePct = 17.6,
                    lambda = if (it % 2 == 0) 0.998 else null,
                    mafGps = 21.5, loadPct = 63.1, stft = if (it % 5 == 0) -1.6 else null,
                    ltft = if (it % 5 == 0) 7.8 else null, fuelStatus = 2,
                    volts = if (it % 10 == 0) 14.21 else null, postCatVolts = 0.705,
                )
            }
        )
        return id
    }

    /** What a drive holds, without the ids, which are the phone's own business. */
    private suspend fun MemoryTripDao.contents() = getAllTrips().map { trip ->
        trip.copy(id = 0) to getSamples(trip.id).map { it.copy(id = 0, tripId = 0) }
    }

    private fun throughJson(trips: List<TripEntity>) =
        TripArchive.parseTrips(JSONArray(TripArchive.tripsToJson(trips).toString()))

    @Test
    @DisplayName("every drive and every reading comes back on a new phone, under new ids")
    fun roundTrip() = runBlocking {
        val old = MemoryTripDao().apply {
            drive(september, 1201)
            drive(september + 40_000_000, 30, ended = false)
            drive(october, 700)
        }
        val folder = MemoryFolder()
        val written = TripArchive(old, folder).writeTraces(emptyMap())
        assertTrue(written.complete)
        assertEquals(mapOf("2026-09" to 1231, "2026-10" to 700), written.ledger)

        val new = MemoryTripDao(nextId = 900)
        val result = TripArchive(new, folder).restore(throughJson(old.getAllTrips()))

        assertEquals(TripArchive.RestoreResult(trips = 3, samples = 1931), result)
        assertEquals(old.contents(), new.contents())
    }

    @Test
    @DisplayName("restoring twice, or onto the phone it came from, adds nothing")
    fun restoreIsIdempotent() = runBlocking {
        val dao = MemoryTripDao().apply { drive(september, 20) }
        val folder = MemoryFolder()
        TripArchive(dao, folder).writeTraces(emptyMap())
        val before = dao.contents()
        assertEquals(TripArchive.RestoreResult(0, 0), TripArchive(dao, folder).restore(throughJson(dao.getAllTrips())))
        assertEquals(before, dao.contents())
    }

    @Test
    @DisplayName("only the month that gained readings is written again")
    fun unchangedMonthsAreLeftAlone() = runBlocking {
        val dao = MemoryTripDao().apply { drive(september, 20); drive(october, 20) }
        val folder = MemoryFolder()
        val first = TripArchive(dao, folder).writeTraces(emptyMap())
        folder.writes.clear()

        dao.drive(october + 9_000_000, 15)
        TripArchive(dao, folder).writeTraces(first.ledger)
        assertEquals(listOf("civic5mt-trace-2026-10.csv.gz"), folder.writes)
    }

    @Test
    @DisplayName("a month deleted from the folder is written again")
    fun missingFileIsReplaced() = runBlocking {
        val dao = MemoryTripDao().apply { drive(september, 20) }
        val folder = MemoryFolder()
        val first = TripArchive(dao, folder).writeTraces(emptyMap())
        folder.files.clear()
        TripArchive(dao, folder).writeTraces(first.ledger)
        assertEquals(setOf("civic5mt-trace-2026-09.csv.gz"), folder.files.keys.toSet())
    }

    @Test
    @DisplayName("another phone's longer trace is not replaced by a shorter one")
    fun longerForeignTraceIsKept() = runBlocking {
        val folder = MemoryFolder()
        TripArchive(MemoryTripDao().apply { drive(september, 500) }, folder).writeTraces(emptyMap())
        val original = folder.files.values.single()

        val newer = MemoryTripDao().apply { drive(september + 5_000_000, 10) }
        TripArchive(newer, folder).writeTraces(emptyMap())
        assertTrue(original.contentEquals(folder.files.values.single()))
    }

    @Test
    @DisplayName("a file cut off halfway gives back the readings before the cut")
    fun damagedFile() = runBlocking {
        val old = MemoryTripDao().apply { drive(september, 5000) }
        val folder = MemoryFolder()
        TripArchive(old, folder).writeTraces(emptyMap())
        val name = folder.files.keys.single()
        folder.files[name] = folder.files.getValue(name).let { it.copyOf(it.size / 2) }

        val new = MemoryTripDao()
        val result = TripArchive(new, folder).restore(throughJson(old.getAllTrips()))
        assertEquals(1, result.trips)
        assertTrue(result.samples in 1 until 5000, "recovered ${result.samples}")
        assertEquals(old.samples.take(result.samples).map { it.at }, new.samples.map { it.at })
    }

    @Test
    @DisplayName("a folder that cannot be read is a failed backup, not an empty one")
    fun unreadableFolder() = runBlocking {
        val folder = MemoryFolder().apply { readable = false }
        val result = TripArchive(MemoryTripDao().apply { drive(september, 5) }, folder).writeTraces(emptyMap())
        assertFalse(result.complete)
        assertTrue(folder.writes.isEmpty())
    }

    @Test
    @DisplayName("a backup from before trips were included restores no drives and does not fail")
    fun olderBackup() = assertEquals(emptyList(), TripArchive.parseTrips(null))

    @Test
    @DisplayName("a month written before the diagnostic readings were added still restores")
    fun olderTraceFormat() = runBlocking {
        val trip = TripEntity(startedAt = september, endedAt = september + 2000, distanceMiles = 1.0)
        val folder = MemoryFolder()
        folder.write(TripArchive.traceFileName("2026-09")) { out ->
            java.util.zip.GZIPOutputStream(out).bufferedWriter().use {
                it.write("trip_started_ms,at_ms,speed_mph,rpm,mpg,coolant_c,throttle_pct,lambda\n")
                it.write("$september,${september + 1000},61.5,2600.0,38.2,86.0,22.4,0.997\n")
                it.write("$september,${september + 2000},61.0,2590.0,38.0,86.0,22.0,\n")
            }
        }
        val dao = MemoryTripDao()
        assertEquals(TripArchive.RestoreResult(1, 2), TripArchive(dao, folder).restore(listOf(trip)))
        assertEquals(listOf(0.997, null), dao.samples.map { it.lambda })
        assertTrue(dao.samples.all { it.mafGps == null && it.stft == null })
    }

    @Test
    @DisplayName("warnings survive a round-trip, and one already here is left alone")
    fun warningsRoundTrip() = runBlocking {
        val lean = WarningEntity(
            kind = "LEAN FUEL MIXTURE", startedAt = october, lastSeenAt = october + 150_000,
            critical = false, summary = "LEAN FUEL MIXTURE \u00b7 +16%", detail = "why", rpm = 3010,
            speedMph = 62, coolantF = 190, loadPct = 78, stft = 3.9, ltft = 12.5, volts = 14.1,
        )
        val early = lean.copy(kind = "FAULT CODE", detail = null, loadPct = null, stft = null, ltft = null, volts = null)
        val back = TripArchive.parseWarnings(
            JSONArray(TripArchive.warningsToJson(listOf(lean, early)).toString()),
        )
        assertEquals(listOf(lean, early), back)

        val dao = MemoryTripDao()
        dao.saveWarnings(listOf(lean.copy(lastSeenAt = october + 200_000)))
        assertEquals(1, dao.addMissingWarnings(back).count { it != -1L })
        assertEquals(october + 200_000, dao.warnings.getValue(lean.kind to october).lastSeenAt)
    }
}
