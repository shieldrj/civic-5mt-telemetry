package com.shieldrj.civic5mt.data

import com.shieldrj.civic5mt.core.LifetimeStats
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CarReportTest {

    @Test
    @DisplayName("a phone with no records says so instead of printing zeros")
    fun empty() {
        val text = CarReport.render(CarHistory(writtenAt = 1_798_000_000_000L), ZoneOffset.UTC)
        assertTrue("Never scanned." in text)
        assertTrue("All times are in the Z time zone" in text)
        assertTrue("None recorded." in text)
        assertTrue("- climb: no readings" in text)
        assertTrue("null" !in text && "NaN" !in text)
    }

    @Test
    @DisplayName("warnings and monthly averages come through with their readings")
    fun filled() {
        val text = CarReport.render(
            CarHistory(
                writtenAt = 1_798_000_000_000L,
                lifetime = LifetimeStats(totalMiles = 6368.3, totalFuelGallons = 170.0),
                warnings = listOf(
                    WarningEntity(
                        kind = "LEAN FUEL MIXTURE", startedAt = 1_798_000_000_000L,
                        lastSeenAt = 1_798_000_150_000L, critical = false,
                        summary = "LEAN FUEL MIXTURE · +16%", detail = null, rpm = 3010,
                        speedMph = 62, coolantF = 190, loadPct = 78, stft = 3.9, ltft = 12.5,
                        volts = null,
                    ),
                ),
                months = listOf(
                    MonthlyCondition("2026-12", "idle", 3341, 723.4, 1.0171, null, null, null, 88.0, 95.0),
                ),
            ),
            ZoneOffset.UTC,
        )
        val warning = text.lines().single { "+16%" in it }
        assertTrue(warning.endsWith("| 2 min | LEAN FUEL MIXTURE · +16% | 62 | 3010 | 190 | 78 | +3.9 | +12.5 | - |"), warning)
        assertTrue("| 2026-12 | idle | 56 | 723 | 1.017 | - | - | - | 190 | 203 |" in text)
    }

    @Test
    @DisplayName("every table row has as many cells as its heading")
    fun tablesLineUp() {
        val text = CarReport.render(
            CarHistory(
                writtenAt = 1L,
                trips = listOf(TripEntity(id = 1, startedAt = 5L, endedAt = 9L, distanceMiles = 40.0)),
                months = listOf(MonthlyCondition("2026-12", "town", 60, 1500.0, null, 1.0, 14.0, 12.4, 88.0, 90.0)),
            ),
            ZoneOffset.UTC,
        )
        text.split("\n\n").forEach { block ->
            val rows = block.lines().filter { it.startsWith("|") }
            assertEquals(rows.size, rows.count { it.count { c -> c == '|' } == rows.first().count { c -> c == '|' } })
        }
    }
}
