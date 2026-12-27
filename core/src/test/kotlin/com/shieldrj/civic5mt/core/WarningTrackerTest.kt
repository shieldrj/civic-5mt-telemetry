package com.shieldrj.civic5mt.core

import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WarningTrackerTest {

    private fun lean(percent: Int) =
        VehicleHealthStatus(HealthLevel.ADVISORY, "LEAN FUEL MIXTURE · +$percent%", "why")

    private val code = VehicleHealthStatus(HealthLevel.ADVISORY, "PENDING FAULT · P0171 (+1 more)", "why")

    private fun metrics(vararg warnings: VehicleHealthStatus) = LiveMetrics(
        rpm = 2600.4, speedMph = 61.7, coolantTempF = 187, engineLoadPercent = 71.2,
        shortTermFuelTrim = 4.0, longTermFuelTrim = 12.5, fuelTrimSampledAtMillis = 1L,
        batteryVoltage = 14.1, warnings = warnings.toList(),
    )

    /** Runs one tick a second and keeps the last write of each event, as the database does. */
    private class Log {
        val tracker = WarningTracker()
        val rows = linkedMapOf<Pair<String, Long>, WarningEvent>()
        var writes = 0
        fun save(events: List<WarningEvent>) = events.forEach {
            rows[it.kind to it.startedAtMillis] = it
            writes++
        }
        fun run(seconds: IntRange, metrics: LiveMetrics) =
            seconds.forEach { save(tracker.observe(it * 1000L, metrics)) }
    }

    @Test
    @DisplayName("one warning is one event, with its start, its length and the car's readings")
    fun oneEvent() {
        val log = Log()
        log.run(10..70, metrics(lean(16)))
        log.run(71..200, metrics())

        val event = log.rows.values.single()
        assertEquals("LEAN FUEL MIXTURE", event.kind)
        assertEquals("LEAN FUEL MIXTURE · +16%", event.summary)
        assertEquals(10_000L, event.startedAtMillis)
        assertEquals(60L, event.durationSec)
        assertEquals(listOf<Any?>(2600, 62, 187, 71, 4.0, 12.5, 14.1), event.run {
            listOf(rpm, speedMph, coolantF, loadPercent, shortTrimPercent, longTrimPercent, volts)
        })
        assertTrue(log.writes <= 6, "written every tick: ${log.writes}")
    }

    @Test
    @DisplayName("a changing number or a short gap is the same warning; a long gap is a new one")
    fun merging() {
        val log = Log()
        log.run(0..20, metrics(lean(16)))
        log.run(21..50, metrics())
        log.run(51..60, metrics(lean(19)))
        assertEquals(1, log.rows.size)
        log.run(61..180, metrics())
        assertEquals(60L, log.rows.values.single().durationSec, "the second stretch was not saved")

        log.run(181..200, metrics(lean(17)))
        assertEquals(2, log.rows.size)
    }

    @Test
    @DisplayName("a momentary flicker and a service reminder are not logged")
    fun notLogged() {
        val log = Log()
        log.run(0..1, metrics(lean(16)))
        log.run(2..30, metrics(VehicleHealthStatus(HealthLevel.ADVISORY, "OIL CHANGE DUE · 8%")))
        log.save(log.tracker.finish())
        assertEquals(0, log.rows.size)
    }

    @Test
    @DisplayName("a fault code that stays up all drive does not hide another warning")
    fun severalAtOnce() {
        val log = Log()
        log.run(0..100, metrics(code))
        log.run(101..130, metrics(code, lean(16)))
        log.save(log.tracker.finish())

        assertEquals(setOf("PENDING FAULT · P0171", "LEAN FUEL MIXTURE"), log.rows.values.map { it.kind }.toSet())
        assertEquals(130L, log.rows.values.first().durationSec)
        assertEquals(29L, log.rows.values.last().durationSec)
    }

    @Test
    @DisplayName("readings the car has not given are left empty, not filled with a default")
    fun unknownReadings() {
        val tracker = WarningTracker()
        val early = LiveMetrics(rpm = 0.0, warnings = listOf(code))
        tracker.observe(0, early)
        tracker.observe(5_000, early)
        val event = tracker.finish().single()
        assertNull(event.loadPercent)
        assertNull(event.shortTrimPercent)
        assertNull(event.volts)
    }

    @Test
    @DisplayName("the manager lists every active warning, and the banner is the first")
    fun managerListsAll() {
        val clock = MutableClock(1_000_000L)
        val manager = TelemetryManager(clock = clock)
        manager.setDtcReport(
            DtcScanReport(
                timestamp = 1L,
                milOn = false,
                pendingCodes = listOf(
                    ScannedDtc("P0171", DtcStatusType.PENDING, HONDA_DTC_DATABASE["P0171"]!!),
                ),
            ),
        )
        val metrics = manager.tick(
            RawObdData(rpm = 2000.0, speedKmh = 80.0, coolantC = 104.0, motionSampledAtMillis = 1_000_000L),
            0.1,
            ConnectionStatus.CONNECTED,
        ).metrics
        assertEquals(
            listOf("COOLANT TEMP HIGH", "PENDING FAULT · P0171"),
            metrics.warnings.map(WarningLogRules::kindOf),
        )
        assertEquals(metrics.warnings.first(), metrics.healthStatus)
    }
}
