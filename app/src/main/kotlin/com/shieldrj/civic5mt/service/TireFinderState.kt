package com.shieldrj.civic5mt.service

import com.shieldrj.civic5mt.core.TireFinderResult
import java.util.Locale

/** Where the one-off search for the tire pressure computer has got to. */
sealed interface TireFinderState {
    data object Idle : TireFinderState
    data class Searching(val progress: Float) : TireFinderState
    data class Done(val result: TireFinderResult) : TireFinderState
    data class Failed(val message: String) : TireFinderState
}

/**
 * The search as text, kept in the app's own folder so the replies can be studied at a desk.
 *
 * Part numbers and raw replies only. The VIN is never asked for.
 */
internal fun TireFinderResult.toLogText(finishedAtMillis: Long): String = buildString {
    appendLine("Tire sensor search, finished at $finishedAtMillis")
    appendLine("Stopped early: $stoppedEarly")
    appendLine("Pressures (kPa): ${pressures?.kpa ?: "not found"}")
    appendLine("Temperatures (C): ${pressures?.celsius ?: "not found"}")
    appendLine("Computers that answered:")
    modules.forEach {
        appendLine(String.format(Locale.US, "- %02X %s", it.address, it.partNumber ?: "no part number"))
    }
    appendLine("Replies:")
    replies.forEach { (request, reply) ->
        val oneLine = reply.trim().removeSuffix(">").trim().replace(Regex("[\r\n]+"), " ")
        appendLine(String.format(Locale.US, "%02X %s -> %s", request.address, request.command, oneLine))
    }
}
