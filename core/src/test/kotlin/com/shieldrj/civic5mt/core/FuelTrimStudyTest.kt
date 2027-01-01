package com.shieldrj.civic5mt.core

import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FuelTrimStudyTest {

    private fun history(
        idle: Double?,
        cruise: Double?,
        climb: Double?,
        drives: Int = 3,
        alert: TrimAlert? = null,
    ) = FuelTrimHistory(
        List(drives) { n ->
            TrimDrive(
                startedAtMillis = n.toLong(),
                tallies = listOf(
                    EngineCondition.IDLE to idle,
                    EngineCondition.CRUISE to cruise,
                    EngineCondition.CLIMB to climb,
                ).mapNotNull { (c, avg) -> avg?.let { c to TrimTally(20, 20 * it) } }.toMap(),
                alert = alert,
            )
        },
    )

    private fun verdict(idle: Double?, cruise: Double?, climb: Double?) =
        diagnoseMixture(history(idle, cruise, climb), null).verdict

    @Test
    @DisplayName("tells idling, cruising and climbing apart, and leaves pulling away unjudged")
    fun conditions() {
        assertEquals(EngineCondition.IDLE, FuelTrimRules.conditionOf(720.0, 0.0, 2.2))
        assertEquals(EngineCondition.CRUISE, FuelTrimRules.conditionOf(2600.0, 105.0, 13.0))
        assertEquals(EngineCondition.CLIMB, FuelTrimRules.conditionOf(2600.0, 105.0, 30.0))
        assertNull(FuelTrimRules.conditionOf(1500.0, 5.0, 10.0))
        assertNull(FuelTrimRules.conditionOf(2600.0, 105.0, null))
        assertNull(FuelTrimRules.conditionOf(0.0, 0.0, 2.2))
    }

    @Test
    @DisplayName("names the cause from where the correction is worst")
    fun verdicts() {
        assertEquals(MixtureVerdict.LEAN_AT_IDLE, verdict(idle = 16.0, cruise = 7.0, climb = 3.0))
        assertEquals(MixtureVerdict.LEAN_UNDER_LOAD, verdict(idle = 3.0, cruise = 7.0, climb = 15.0))
        assertEquals(MixtureVerdict.LEAN_EVERYWHERE, verdict(idle = 13.0, cruise = 14.0, climb = 15.0))
        assertEquals(MixtureVerdict.NORMAL, verdict(idle = 2.0, cruise = 5.0, climb = 9.0))
        assertEquals(MixtureVerdict.RICH, verdict(idle = -14.0, cruise = -4.0, climb = -2.0))
    }

    @Test
    @DisplayName("gives no verdict without both idle and climb, or from a single drive")
    fun notEnough() {
        assertEquals(MixtureVerdict.GATHERING, verdict(idle = null, cruise = 14.0, climb = 15.0))
        assertEquals(MixtureVerdict.GATHERING, verdict(idle = 15.0, cruise = 14.0, climb = null))
        assertEquals(MixtureVerdict.GATHERING, diagnoseMixture(FuelTrimHistory(), null).verdict)
        val oneLongDrive = FuelTrimHistory(
            listOf(TrimDrive(0, EngineCondition.entries.associateWith { TrimTally(500, 7_500.0) })),
        )
        assertEquals(MixtureVerdict.GATHERING, diagnoseMixture(oneLongDrive, null).verdict)
    }

    @Test
    @DisplayName("uses pump receipts to clear or accuse the air-flow sensor")
    fun receipts() {
        val underLoad = history(idle = 3.0, cruise = 7.0, climb = 15.0)
        assertTrue("fuel-pressure test" in diagnoseMixture(underLoad, 1.01).detail)
        assertTrue("agree with the air-flow sensor" in diagnoseMixture(underLoad, 1.01).detail)
        assertTrue("check that sensor first" in diagnoseMixture(underLoad, 1.14).detail)
        assertFalse("receipts" in diagnoseMixture(underLoad, null).detail)
    }

    @Test
    @DisplayName("says when warnings came up although the average is small")
    fun normalWithAlerts() {
        val alert = TrimAlert(1L, 16, EngineCondition.CLIMB, 3000, 62)
        val finding = diagnoseMixture(history(2.0, 4.0, 8.0, alert = alert), 1.01)
        assertEquals(MixtureVerdict.NORMAL, finding.verdict)
        assertTrue("3 of the last 3 drives, 3 of them while climbing" in finding.detail)
    }

    private fun drive(n: Int, idle: Int, climb: Int, percent: Double = 8.0) = TrimDrive(
        startedAtMillis = n.toLong(),
        tallies = mapOf(
            EngineCondition.IDLE to TrimTally(idle, idle * percent),
            EngineCondition.CLIMB to TrimTally(climb, climb * percent),
        ),
    )

    @Test
    @DisplayName("a run of errands does not take the climb figure away again")
    fun errandsKeepTheClimbFigure() {
        var h = FuelTrimHistory(listOf(drive(0, 20, 40), drive(1, 20, 40)))
        repeat(20) { n ->
            h = FuelTrimHistory(h.drives + drive(n + 2, 20, 1))
            assertTrue(h.recentTally(EngineCondition.CLIMB).count >= FuelTrimRules.MIN_READINGS, "errand $n")
        }
        assertEquals(200, h.recentTally(EngineCondition.IDLE).count, "still the last ten where those are enough")
    }

    @Test
    @DisplayName("once recent drives hold enough climbs, older ones stop counting")
    fun repairShowsUp() {
        val h = FuelTrimHistory(List(10) { drive(it, 20, 40, 15.0) } + List(10) { drive(10 + it, 20, 4, 2.0) })
        assertEquals(TrimTally(40, 80.0), h.recentTally(EngineCondition.CLIMB))
    }

    private fun FuelTrimStudy.read(at: Long, coolantF: Int = 186, status: Int? = 0x02) = observe(
        rpm = 2600.0, speedKmh = 105.0, mafGramsPerSec = 30.0, coolantF = coolantF,
        stft = 4.0, ltft = 8.0, fuelSystemStatus = status, trimSampledAtMillis = at,
    )

    @Test
    @DisplayName("counts a reading once, skips cold and open-loop ones, and keeps drives apart")
    fun recording() {
        val store = InMemoryFuelTrimStore()
        val study = FuelTrimStudy(store, MutableClock(1_000_000L))

        repeat(50) { study.read(at = 1L) }
        study.read(at = 2L, coolantF = 120)
        study.read(at = 3L, status = 0x01)
        assertEquals(TrimTally(1, 12.0), study.history.recentTally(EngineCondition.CLIMB))

        study.startDrive()
        assertEquals(1, study.history.drives.size, "a drive with no readings leaves no entry")
        study.read(at = 4L)
        assertEquals(2, study.history.drives.size)

        study.flush()
        assertEquals(study.history, FuelTrimStudy(store).history)
    }

    @Test
    @DisplayName("keeps one warning per drive, with where it happened")
    fun alerts() {
        val study = FuelTrimStudy(clock = MutableClock(5_000L))
        study.noteIssue(EngineIssue.RoughIdle(500, 800), 700.0, 0.0)
        assertEquals(0, study.history.drives.size)

        study.noteIssue(EngineIssue.LeanFuelTrim(16, EngineCondition.CLIMB), 3000.0, 100.0)
        study.noteIssue(EngineIssue.LeanFuelTrim(19, EngineCondition.CRUISE), 2000.0, 80.0)
        assertEquals(
            listOf(TrimAlert(5_000L, 16, EngineCondition.CLIMB, 3000, 62)),
            study.history.recentAlerts,
        )
    }

    @Test
    @DisplayName("a warning raised on a climb says so, and does not blame a vacuum leak")
    fun warningNamesTheCondition() {
        val monitor = EngineHealthMonitor()
        for (sec in 0 until 60) {
            monitor.observe(
                rpm = 2600.0, speedKmh = 105.0, coolantF = 186, throttlePos = 40.0,
                stft = 4.0, ltft = 13.0, fuelSystemStatus = 0x02,
                trimSampledAtMillis = sec / 5 * 5_000L, outsideAirC = 20.0, dtSec = 1.0,
                mafGramsPerSec = 30.0,
            )
        }
        val issue = assertIs<EngineIssue.LeanFuelTrim>(monitor.activeIssue)
        assertEquals(EngineCondition.CLIMB, issue.condition)
        assertTrue("rather than a vacuum leak" in engineIssueHealthStatus(issue)!!.detail!!)
    }

    @Test
    @DisplayName("a simulated drive leaves the history alone; a real one is recorded")
    fun simulatedDrivesAreNotRecorded() {
        val clock = MutableClock(10_000L)
        val manager = TelemetryManager(clock = clock)
        fun raw() = RawObdData(
            rpm = 2600.0, speedKmh = 105.0, maf = 30.0, coolantC = 86.0, stft = 4.0, ltft = 8.0,
            fuelSystemStatus = 0x02, motionSampledAtMillis = clock.nowMillis(),
            fuelTrimSampledAtMillis = clock.nowMillis(),
        )
        manager.tick(raw(), 0.1, ConnectionStatus.SIMULATING)
        assertEquals(0, manager.fuelTrims.history.drives.size)
        manager.tick(raw(), 0.1, ConnectionStatus.CONNECTED)
        assertEquals(1, manager.fuelTrims.history.recentTally(EngineCondition.CLIMB).count)
    }
}
