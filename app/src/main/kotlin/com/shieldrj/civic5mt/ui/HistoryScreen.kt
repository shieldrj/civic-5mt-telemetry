package com.shieldrj.civic5mt.ui

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.shieldrj.civic5mt.data.CarReport
import com.shieldrj.civic5mt.data.TripDatabase
import com.shieldrj.civic5mt.data.WarningEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Every warning the car has given, newest first, and the way to hand the whole history over. */
@Composable
fun HistorySection(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val dao = remember { TripDatabase.get(context).tripDao() }
    val warnings by dao.observeWarnings().collectAsStateWithLifecycle(null)
    var preparing by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<String?>(null) }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 20.dp),
    ) {
        item(key = "share") {
            PanelCard {
                Text(
                    text = "Ask an AI about the car",
                    color = CivicColors.Ink,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    text = "Makes one text file with the car's warnings, codes, fuel mixture, " +
                        "monthly averages, fill-ups and recent drives. It includes drive times, " +
                        "but no locations. You choose where it goes.",
                    color = CivicColors.Ink2,
                    fontSize = 14.sp,
                    lineHeight = 20.sp,
                )
                Spacer(Modifier.height(6.dp))
                Box(
                    contentAlignment = Alignment.CenterStart,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .clickable(enabled = !preparing) {
                            preparing = true
                            failure = null
                            scope.launch {
                                runCatching { shareCarHistory(context) }
                                    .onFailure { failure = "Could not make the file. Try again." }
                                preparing = false
                            }
                        },
                ) {
                    Text(
                        text = if (preparing) "Preparing…" else "Share car history",
                        color = CivicColors.Ink,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }
                failure?.let { Text(it, color = CivicColors.Warn, fontSize = 13.sp) }
            }
            Spacer(Modifier.height(24.dp))
            Text(
                text = "WARNINGS",
                color = CivicColors.Ink3,
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
                letterSpacing = 2.sp,
            )
            Spacer(Modifier.height(6.dp))
        }

        val shown = warnings
        if (shown != null && shown.isEmpty()) {
            item(key = "empty") {
                Text(
                    text = "None yet. Every warning from now on is kept here, with what the car " +
                        "was doing when it came up. Earlier ones were not saved.",
                    color = CivicColors.Ink2,
                    fontSize = 14.sp,
                    lineHeight = 20.sp,
                )
            }
        }
        items(shown.orEmpty(), key = { it.kind + it.startedAt }) { WarningRow(it) }
    }
}

@Composable
private fun WarningRow(warning: WarningEntity) {
    Column(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(vertical = 14.dp)) {
            Text(
                text = warning.summary,
                color = if (warning.critical) CivicColors.Accent else CivicColors.Warn,
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium,
            )
            Spacer(Modifier.height(4.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(
                    text = SimpleDateFormat("EEE, MMM d, h:mm a", Locale.getDefault())
                        .format(Date(warning.startedAt)),
                    color = CivicColors.Ink2,
                    fontSize = 13.sp,
                )
                Text(
                    text = "lasted " + CarReport.formatLasted(warning.lastSeenAt - warning.startedAt),
                    color = CivicColors.Ink3,
                    fontSize = 13.sp,
                )
            }
            Spacer(Modifier.height(2.dp))
            Text(
                text = conditionsLine(warning),
                color = CivicColors.Ink3,
                fontSize = 13.sp,
            )
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(CivicColors.Hairline))
    }
}

private fun conditionsLine(w: WarningEntity): String = listOfNotNull(
    if (w.speedMph < 1) "Stopped" else "${w.speedMph} mph",
    "${w.rpm} rpm",
    "engine ${w.coolantF}°F",
    w.volts?.let { "%.1f V".format(it) },
).joinToString(" · ")

/** Written to the cache and handed over by permission, so no other file is ever exposed. */
private suspend fun shareCarHistory(context: Context) {
    val file = withContext(Dispatchers.IO) {
        File(context.cacheDir, "shared").apply { mkdirs() }
            .resolve(CarReport.FILE_NAME)
            .apply { writeText(CarReport.build(context)) }
    }
    val uri = FileProvider.getUriForFile(context, context.packageName + ".files", file)
    val send = Intent(Intent.ACTION_SEND)
        .setType("text/plain")
        .putExtra(Intent.EXTRA_STREAM, uri)
        .putExtra(Intent.EXTRA_SUBJECT, "2013 Honda Civic history")
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    send.clipData = android.content.ClipData.newRawUri(null, uri)
    context.startActivity(Intent.createChooser(send, "Share car history"))
}
