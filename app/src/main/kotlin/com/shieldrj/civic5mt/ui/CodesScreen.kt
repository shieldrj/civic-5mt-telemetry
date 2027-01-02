package com.shieldrj.civic5mt.ui

import android.text.format.DateUtils
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.shieldrj.civic5mt.core.ConnectionStatus
import com.shieldrj.civic5mt.core.DtcSeverity
import com.shieldrj.civic5mt.core.EcuSoftware
import com.shieldrj.civic5mt.core.EcuSoftwareId
import com.shieldrj.civic5mt.core.EngineCondition
import com.shieldrj.civic5mt.core.FuelTrimHistory
import com.shieldrj.civic5mt.core.FuelTrimRules
import com.shieldrj.civic5mt.core.HealthLevel
import com.shieldrj.civic5mt.core.MixtureVerdict
import com.shieldrj.civic5mt.core.MonitorState
import com.shieldrj.civic5mt.core.ScannedDtc
import com.shieldrj.civic5mt.core.TirePressures
import com.shieldrj.civic5mt.core.diagnoseMixture
import com.shieldrj.civic5mt.core.dtcHealthStatus
import com.shieldrj.civic5mt.service.TelemetryService
import com.shieldrj.civic5mt.service.TelemetryState
import com.shieldrj.civic5mt.service.TireFinderState

/**
 * Engine health verdict, fault codes, and emissions readiness.
 *
 * The app scans for codes automatically at the start of every drive and watches fuel trims,
 * thermostat warm-up, warm idle stability, charging voltage, oil life, and clutch slip in the
 * background. This screen states the plain-English verdict first and only expands individual
 * codes or incomplete emissions monitors when something needs attention.
 */
@Composable
fun CodesSection(modifier: Modifier = Modifier) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val report by TelemetryState.dtcReport.collectAsStateWithLifecycle()
    val scanning by TelemetryState.scanning.collectAsStateWithLifecycle()
    val connection by TelemetryState.connection.collectAsStateWithLifecycle()
    val metrics by TelemetryState.metrics.collectAsStateWithLifecycle()
    val fuelTrims by TelemetryState.fuelTrims.collectAsStateWithLifecycle()
    val calibration by TelemetryState.calibration.collectAsStateWithLifecycle()
    val tireFinder by TelemetryState.tireFinder.collectAsStateWithLifecycle()
    var confirmingClear by remember { mutableStateOf(false) }

    val connected = connection == ConnectionStatus.CONNECTED
    val live = connection == ConnectionStatus.CONNECTED || connection == ConnectionStatus.SIMULATING

    val activeIssue = when {
        live && metrics.healthStatus.level != HealthLevel.OK -> metrics.healthStatus
        else -> report?.let { dtcHealthStatus(it) }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 20.dp),
    ) {
        PanelCard {
            when {
                activeIssue != null -> {
                    val issueColor = if (activeIssue.level == HealthLevel.CRITICAL) {
                        CivicColors.Accent
                    } else {
                        CivicColors.Warn
                    }
                    Text(
                        text = activeIssue.summary,
                        color = issueColor,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    activeIssue.detail?.let { detail ->
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = detail,
                            color = CivicColors.Ink2,
                            fontSize = 14.sp,
                            lineHeight = 20.sp,
                        )
                    }
                }

                report != null -> {
                    Text(
                        text = "All systems healthy",
                        color = CivicColors.Good,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = "No check engine light and 0 fault codes stored. Fuel mixture, " +
                            "engine temperature, warm idle, charging voltage, and clutch grip are " +
                            "watched automatically while you drive.",
                        color = CivicColors.Ink2,
                        fontSize = 14.sp,
                        lineHeight = 20.sp,
                    )
                }

                else -> {
                    Text(
                        text = "Watched automatically when you drive",
                        color = CivicColors.Ink,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = "The app scans for fault codes and checks fuel mixture, thermostat " +
                            "warm-up, warm idle, charging voltage, and clutch grip automatically " +
                            "every time the car connects. You will get a notification if a problem " +
                            "appears.",
                        color = CivicColors.Ink2,
                        fontSize = 14.sp,
                        lineHeight = 20.sp,
                    )
                }
            }

            if (scanning) {
                Spacer(Modifier.height(12.dp))
                Text("Scanning ECU…", color = CivicColors.Ink3, fontSize = 13.sp)
            } else {
                report?.let { r ->
                    if (r.timestamp > 0L) {
                        Spacer(Modifier.height(12.dp))
                        Text(
                            text = "Last checked " +
                                DateUtils.getRelativeTimeSpanString(r.timestamp).toString(),
                            color = CivicColors.Ink3,
                            fontSize = 12.sp,
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(16.dp))
        FuelMixtureCard(
            history = fuelTrims,
            pumpFuelFactor = calibration.fuelCorrectionFactor.takeIf { calibration.fuelCalibrated },
        )

        Spacer(Modifier.height(16.dp))
        TireCard(tireFinder, connected) { TelemetryService.findTireSensors(context) }

        report?.let { r ->
            if (r.totalDtcCount > 0) {
                Spacer(Modifier.height(16.dp))
                PanelCard {
                    CodeSection("Pending", r.pendingCodes, CivicColors.Warn)
                    CodeSection("Confirmed", r.confirmedCodes, CivicColors.Accent)
                    CodeSection("Permanent", r.permanentCodes, CivicColors.Ink2)
                }
            }

            val supported = r.monitors.labelled().filter { it.second != MonitorState.NOT_AVAILABLE }
            val incomplete = supported.filter { it.second == MonitorState.NOT_READY }

            if (supported.isNotEmpty()) {
                Spacer(Modifier.height(16.dp))
                PanelCard {
                    Text(
                        text = "EMISSIONS READINESS",
                        color = CivicColors.Ink3,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        letterSpacing = 2.sp,
                    )
                    Spacer(Modifier.height(12.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = "Smog check self-tests",
                            color = CivicColors.Ink2,
                            fontSize = 14.sp,
                        )
                        Text(
                            text = if (incomplete.isEmpty()) {
                                "Passed (${supported.size} of ${supported.size} ready)"
                            } else {
                                "${incomplete.size} of ${supported.size} still running"
                            },
                            color = if (incomplete.isEmpty()) CivicColors.Good else CivicColors.Warn,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                        )
                    }

                    if (incomplete.isNotEmpty()) {
                        Spacer(Modifier.height(10.dp))
                        incomplete.forEach { (label, _) ->
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = label.replaceFirstChar { it.uppercase() },
                                    color = CivicColors.Ink3,
                                    fontSize = 13.sp,
                                )
                                Text(
                                    text = "Not ready yet",
                                    color = CivicColors.Warn,
                                    fontSize = 13.sp,
                                )
                            }
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(16.dp))
        SoftwareCard(report?.software)

        if (connected && !scanning) {
            Spacer(Modifier.height(24.dp))
            Hairline()
            Spacer(Modifier.height(12.dp))

            ActionText(if (report == null) "Scan now" else "Check again now") {
                TelemetryService.scanForCodes(context)
            }

            if ((report?.totalDtcCount ?: 0) > 0) {
                if (!confirmingClear) {
                    ActionText("Clear codes") { confirmingClear = true }
                } else {
                    // Said before the button, not after. Clearing also wipes the readiness
                    // monitors, and a car with monitors reset fails an emissions test until it
                    // has driven a full drive cycle - which is days, not minutes.
                    Text(
                        text = "Clearing puts the light out and wipes the emissions self-tests " +
                            "with it. The car will fail a smog check until it has driven a full " +
                            "drive cycle. It does not fix the fault.",
                        color = CivicColors.Ink2,
                        fontSize = 13.sp,
                        modifier = Modifier.padding(vertical = 8.dp),
                    )
                    ActionText("Clear anyway", CivicColors.Accent) {
                        confirmingClear = false
                        TelemetryService.clearCodes(context)
                    }
                    ActionText("Cancel", CivicColors.Ink3) { confirmingClear = false }
                }
            }
        }
    }
}

/**
 * How much fuel the computer adds while idling, cruising and climbing, and what that points to.
 *
 * The three figures are shown beside the verdict because a mechanic will ask for them, and
 * because the warning on its own never said which of its possible causes fitted.
 */
@Composable
private fun FuelMixtureCard(history: FuelTrimHistory, pumpFuelFactor: Double?) {
    val finding = remember(history, pumpFuelFactor) { diagnoseMixture(history, pumpFuelFactor) }

    PanelCard {
        Text(
            text = "FUEL MIXTURE",
            color = CivicColors.Ink3,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            letterSpacing = 2.sp,
        )
        Spacer(Modifier.height(12.dp))
        Text(
            text = finding.headline,
            color = when (finding.verdict) {
                MixtureVerdict.GATHERING -> CivicColors.Ink
                MixtureVerdict.NORMAL -> CivicColors.Good
                else -> CivicColors.Warn
            },
            fontSize = 17.sp,
            fontWeight = FontWeight.SemiBold,
        )
        Spacer(Modifier.height(8.dp))
        Text(text = finding.detail, color = CivicColors.Ink2, fontSize = 14.sp, lineHeight = 20.sp)

        Spacer(Modifier.height(14.dp))
        Text(
            text = "Extra fuel the computer adds, recent drives",
            color = CivicColors.Ink3,
            fontSize = 12.sp,
        )
        Spacer(Modifier.height(4.dp))
        EngineCondition.entries.forEach { condition ->
            val tally = history.recentTally(condition)
            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(text = condition.label(), color = CivicColors.Ink2, fontSize = 14.sp)
                Text(
                    text = if (tally.count >= FuelTrimRules.MIN_READINGS) {
                        String.format(java.util.Locale.US, "%+.0f%%", tally.average)
                    } else {
                        "${tally.count} of ${FuelTrimRules.MIN_READINGS} readings"
                    },
                    color = if (tally.count >= FuelTrimRules.MIN_READINGS) {
                        CivicColors.Ink
                    } else {
                        CivicColors.Ink3
                    },
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                )
            }
        }

        history.recentAlerts.lastOrNull()?.let { alert ->
            Spacer(Modifier.height(10.dp))
            Text(
                text = "Last warning " +
                    DateUtils.getRelativeTimeSpanString(alert.atMillis).toString() +
                    String.format(java.util.Locale.US, ": %+d%%", alert.trimPercent) +
                    (alert.condition?.let { " while " + it.label().lowercase() } ?: "") +
                    ", ${alert.speedMph} mph, ${alert.rpm} rpm",
                color = CivicColors.Ink3,
                fontSize = 12.sp,
            )
        }
    }
}

/** The search for the four tire pressures, and the pressures themselves once it finds them. */
@Composable
private fun TireCard(state: TireFinderState, connected: Boolean, onFind: () -> Unit) {
    PanelCard {
        Text(
            text = "TIRE PRESSURE",
            color = CivicColors.Ink3,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            letterSpacing = 2.sp,
        )
        Spacer(Modifier.height(12.dp))

        val found = (state as? TireFinderState.Done)?.result?.pressures
        if (found != null) TireRows(found)

        Text(
            text = when (state) {
                TireFinderState.Idle ->
                    "Each wheel has a pressure sensor, but the app does not know how to ask for it " +
                        "yet. Right after a drive, park, leave the engine running, and start the " +
                        "search. It takes a few minutes and changes nothing in the car."
                is TireFinderState.Searching ->
                    "Searching, ${(state.progress * 100).toInt()}% done. Stay parked with the engine running."
                is TireFinderState.Failed -> state.message
                is TireFinderState.Done -> when {
                    found != null ->
                        "Found them. These are not confirmed yet, so check one with a tire gauge. " +
                            "The numbers are the car's own and do not say which wheel is which."
                    state.result.stoppedEarly ->
                        "The search stopped because the car moved or the connection dropped. " +
                            "Park and try again."
                    state.result.modules.isEmpty() ->
                        "No other computer in the car answered. The result is saved on this phone."
                    else ->
                        "${state.result.modules.size} computers answered, but none gave pressures " +
                            "the app can read yet. The replies are saved on this phone to work out."
                }
            },
            color = CivicColors.Ink2,
            fontSize = 14.sp,
            lineHeight = 20.sp,
        )

        if (state !is TireFinderState.Searching) {
            Spacer(Modifier.height(8.dp))
            if (connected) {
                ActionText(if (state is TireFinderState.Idle) "Find my tire sensors" else "Search again", CivicColors.Ink) {
                    onFind()
                }
            } else {
                Text("Connect to the car to search.", color = CivicColors.Ink3, fontSize = 13.sp)
            }
        }
    }
}

@Composable
private fun TireRows(pressures: TirePressures) {
    pressures.psi.forEachIndexed { i, psi ->
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(text = "Tire ${i + 1}", color = CivicColors.Ink2, fontSize = 14.sp)
            Text(
                text = psi?.let { String.format(java.util.Locale.US, "%.0f psi", it) } ?: "No reading yet",
                color = if (psi != null) CivicColors.Ink else CivicColors.Ink3,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
            )
        }
    }
    Spacer(Modifier.height(8.dp))
}

/** Which program the engine computer runs. Shown parked, from the last scan that got an answer. */
@Composable
private fun SoftwareCard(software: EcuSoftwareId?) {
    PanelCard {
        Text(
            text = "ENGINE COMPUTER SOFTWARE",
            color = CivicColors.Ink3,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            letterSpacing = 2.sp,
        )
        Spacer(Modifier.height(12.dp))
        if (software == null) {
            Text(
                text = "Not read yet. The app asks for it each time it checks for codes.",
                color = CivicColors.Ink2,
                fontSize = 14.sp,
                lineHeight = 20.sp,
            )
            return@PanelCard
        }
        SelectionContainer {
            Column {
                listOf(
                    "Software ID" to software.calibrationId,
                    "Checksum" to (software.checksum ?: "Not given"),
                ).forEach { (label, value) ->
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(text = label, color = CivicColors.Ink2, fontSize = 14.sp)
                        Text(
                            text = value,
                            color = CivicColors.Ink,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        Text(
            text = EcuSoftware.describe(software.calibrationId),
            color = CivicColors.Ink2,
            fontSize = 14.sp,
            lineHeight = 20.sp,
        )
    }
}

private fun EngineCondition.label(): String = when (this) {
    EngineCondition.IDLE -> "Idling"
    EngineCondition.CRUISE -> "Cruising"
    EngineCondition.CLIMB -> "Climbing or working hard"
}

@Composable
private fun CodeSection(title: String, codes: List<ScannedDtc>, accent: androidx.compose.ui.graphics.Color) {
    if (codes.isEmpty()) return

    Text(
        text = title.uppercase(),
        color = accent,
        fontSize = 11.sp,
        fontWeight = FontWeight.Medium,
        letterSpacing = 2.sp,
    )
    Spacer(Modifier.height(8.dp))

    codes.forEach { dtc ->
        Column(Modifier.fillMaxWidth().padding(bottom = 16.dp)) {
            Row(verticalAlignment = androidx.compose.ui.Alignment.Bottom) {
                Text(dtc.code, color = CivicColors.Ink, fontSize = 18.sp)
                Spacer(Modifier.height(0.dp))
                Text(
                    text = "  ${dtc.details.severity.name.lowercase()}",
                    color = when (dtc.details.severity) {
                        DtcSeverity.CRITICAL -> CivicColors.Accent
                        DtcSeverity.MODERATE -> CivicColors.Warn
                        else -> CivicColors.Ink3
                    },
                    fontSize = 11.sp,
                    letterSpacing = 1.2.sp,
                )
            }
            Spacer(Modifier.height(4.dp))
            Text(dtc.details.title, color = CivicColors.Ink2, fontSize = 14.sp)

            dtc.details.civicSpecificNotes?.let { note ->
                Spacer(Modifier.height(6.dp))
                // The reason this table exists rather than a generic lookup.
                Text(note, color = CivicColors.Ink3, fontSize = 13.sp)
            }

            dtc.freezeFrame?.let { f ->
                Spacer(Modifier.height(6.dp))
                Text(
                    text = "Stored at ${f.rpm} rpm · ${f.speedMph} mph · ${f.coolantTempF}°F · " +
                        "load ${f.calcLoad}% · trims ${f.fuelTrimSt}/${f.fuelTrimLt}%",
                    color = CivicColors.Ink3,
                    fontSize = 12.sp,
                )
            }
        }
    }
}

@Composable
private fun ActionText(
    label: String,
    color: androidx.compose.ui.graphics.Color = CivicColors.Ink,
    onClick: () -> Unit,
) {
    Text(
        text = label,
        color = color,
        fontSize = 15.sp,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 12.dp),
    )
}

@Composable
private fun Hairline() {
    Box(Modifier.fillMaxWidth().height(1.dp).background(CivicColors.Hairline))
}
