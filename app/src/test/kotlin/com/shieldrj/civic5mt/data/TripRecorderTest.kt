package com.shieldrj.civic5mt.data

import com.shieldrj.civic5mt.core.HealthLevel
import com.shieldrj.civic5mt.core.LiveMetrics
import com.shieldrj.civic5mt.core.TripAnalytics
import com.shieldrj.civic5mt.core.VehicleHealthStatus
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TripRecorderTest {

    private val start = 1_798_000_000_000L
    private val lean = VehicleHealthStatus(HealthLevel.ADVISORY, "LEAN FUEL MIXTURE · +16%", "why")
    private val drive = TripAnalytics(distanceMiles = 12.0, tripDurationSec = 900.0)

    /** Trims come round every five seconds, as the slow poll delivers them. */
    private fun metrics(second: Int, rpm: Double = 2600.0, warnings: List<VehicleHealthStatus> = emptyList()) =
        LiveMetrics(
            rpm = rpm, speedMph = 62.0, coolantTempC = 86.0, throttlePosPercent = 30.0,
            equivalenceRatio = 0.998, mafGramsPerSec = 21.5, engineLoadPercent = 63.0,
            shortTermFuelTrim = 3.1, longTermFuelTrim = 7.0,
            fuelTrimSampledAtMillis = (second / 5).toLong(), fuelSystemStatus = 2,
            batteryVoltage = 14.2, timingAdvanceDeg = 24.0, outsideAirTempC = 18.0,
            fuelLevelPercent = 55.0, o2Sensor2Voltage = 0.71, warnings = warnings,
        )

    private suspend fun TripRecorder.run(seconds: IntRange, at: (Int) -> LiveMetrics) =
        seconds.forEach { record(start + it * 1000L, at(it), drive) }

    @Test
    @DisplayName("diagnostic readings are saved when fresh, and not before the car has given them")
    fun diagnostics() = runBlocking {
        val dao = MemoryTripDao()
        val recorder = TripRecorder(dao)
        recorder.start(start, simulated = false)
        recorder.run(1..5) { metrics(it, rpm = 0.0) }
        recorder.run(6..65) { metrics(it) }
        recorder.finish(start + 66_000, drive)

        val rows = dao.samples
        assertEquals(65, rows.size)
        assertTrue(rows.take(15).all { it.mafGps == null && it.volts == null && it.stft == null })
        val settled = rows.drop(15)
        assertEquals(50, settled.size)
        assertTrue(settled.all { it.mafGps == 21.5 && it.loadPct == 63.0 && it.fuelStatus == 2 })
        assertEquals(11, settled.count { it.stft != null }, "one per trim reading, not one per second")
        assertEquals(settled.count { it.stft != null }, settled.count { it.ltft != null })
        assertEquals(5, settled.count { it.volts != null })
    }

    @Test
    @DisplayName("a reconnection starts the wait again, since the readings start again too")
    fun afterReconnect() = runBlocking {
        val dao = MemoryTripDao()
        val recorder = TripRecorder(dao)
        recorder.start(start, simulated = false)
        recorder.run(0..20) { metrics(it) }
        recorder.run(50..65) { metrics(it) }
        recorder.finish(start + 66_000, drive)
        assertEquals(
            (10..20).toList() + (60..65),
            dao.samples.filter { it.mafGps != null }.map { ((it.at - start) / 1000).toInt() },
        )
    }

    @Test
    @DisplayName("a warning is saved during the drive, so a dead phone does not lose it")
    fun warningSaved() = runBlocking {
        val dao = MemoryTripDao()
        val recorder = TripRecorder(dao)
        recorder.start(start, simulated = false)
        recorder.run(0..40) { metrics(it, warnings = listOf(lean)) }
        assertEquals(1, dao.warnings.size, "written before the drive ended")
        recorder.finish(start + 41_000, drive)

        val saved = dao.warnings.values.single()
        assertEquals(40_000L, saved.lastSeenAt - saved.startedAt)
        assertEquals(62, saved.speedMph)
        assertEquals(7.0, saved.ltft)
    }

    @Test
    @DisplayName("a drive too short to keep still keeps its warnings; the bench keeps none")
    fun shortAndSimulated() = runBlocking {
        val short = MemoryTripDao()
        TripRecorder(short).apply {
            start(start, simulated = false)
            run(0..10) { metrics(it, warnings = listOf(lean)) }
            finish(start + 11_000, TripAnalytics())
        }
        assertEquals(0, short.trips.size)
        assertEquals(1, short.warnings.size)

        val bench = MemoryTripDao()
        TripRecorder(bench).apply {
            start(start, simulated = true)
            run(0..30) { metrics(it, warnings = listOf(lean)) }
            finish(start + 31_000, drive)
        }
        assertEquals(0, bench.warnings.size)
        assertNotNull(bench.trips.single().endedAt)
        assertNull(bench.samples.first().mafGps)
    }
}
