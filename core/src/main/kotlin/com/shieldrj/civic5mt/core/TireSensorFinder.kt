package com.shieldrj.civic5mt.core

import kotlinx.coroutines.delay

/** One question for one of the car's computers. */
data class ModuleRequest(val address: Int, val command: String)

/** A computer that answered, and the Honda part number it gave, if any. */
data class CarModule(val address: Int, val partNumber: String?)

data class ModuleReply(val request: ModuleRequest, val reply: String)

/**
 * Four pressures in the order the tire computer lists them.
 *
 * Numbered, not placed: on the 2012-13 Civic the service manual identifies "TIRE 1" to
 * "TIRE 4" by sensor, and they move when the tires are rotated. Null is a sensor with no
 * reading yet, which is normal until the car has passed about 28 mph.
 */
data class TirePressures(val kpa: List<Int?>, val celsius: List<Int?>) {
    val psi: List<Double?> get() = kpa.map { it?.let { k -> k * PSI_PER_KPA } }

    private companion object {
        const val PSI_PER_KPA = 0.1450377
    }
}

data class TireFinderResult(
    val pressures: TirePressures?,
    val modules: List<CarModule>,
    /** Everything that was answered, so a reply nobody understands yet can be studied later. */
    val replies: List<ModuleReply>,
    /** The car moved or the link dropped before the search was over. */
    val stoppedEarly: Boolean,
)

object TireSensors {
    /** Where newer Hondas and Acuras keep the tire computer. A 2013 Civic may differ. */
    const val USUAL_ADDRESS = 0x26
    const val PRESSURE_COMMAND = "226001"

    private const val FIRST_PRESSURE_BYTE = 8
    private const val FIRST_TEMPERATURE_BYTE = 24
    private const val TIRES = 4
    private val PLAUSIBLE_KPA = 50..500

    /**
     * Reads the reply other Hondas give to [PRESSURE_COMMAND].
     *
     * The layout comes from replies recorded on real cars by the OBDb project
     * (github.com/OBDb, CC BY-SA 4.0), none of them a 2013 Civic. Anything that does not look
     * like four tire pressures is therefore null rather than a number.
     */
    fun parsePressures(resp: String): TirePressures? {
        val hex = ModuleReplies.hex(resp, "62" + PRESSURE_COMMAND.substring(2)) ?: return null
        val bytes = hex.chunked(2).drop(3).map { it.toInt(16) }
        if (bytes.size < FIRST_TEMPERATURE_BYTE + TIRES) return null

        val kpa = List(TIRES) { i ->
            val at = FIRST_PRESSURE_BYTE + i * 2
            (bytes[at] shl 8) or bytes[at + 1]
        }
        if (kpa.all { it == 0 } || kpa.any { it != 0 && it !in PLAUSIBLE_KPA }) return null
        return TirePressures(
            kpa = kpa.map { it.takeIf { k -> k != 0 } },
            celsius = List(TIRES) { i ->
                bytes[FIRST_TEMPERATURE_BYTE + i].toByte().toInt().takeIf { kpa[i] != 0 }
            },
        )
    }
}

/** Reading replies from any of the car's computers, one frame or several. */
internal object ModuleReplies {
    private val HEX = Regex("[0-9A-F]+")
    private val LENGTH_LINE = Regex("[0-9A-F]{3}")
    private val FRAME_LINE = Regex("([0-9A-F]):([0-9A-F]*)")
    private val PART_NUMBER = Regex("[0-9A-Z]{5}-[0-9A-Z]{3}-[0-9A-Z]{3,5}")

    private fun lines(resp: String): List<String> = resp.uppercase().split('\r', '\n', '>')
        .map { line -> line.filterNot { it.isWhitespace() } }
        .filter { it.isNotEmpty() }

    /**
     * The whole reply as hex, or null unless it is complete and starts with [prefix].
     *
     * A reply over seven bytes arrives as a length line and numbered frames. Anything missing or
     * out of order gives null: half an answer must not be shown as a whole one.
     */
    fun hex(resp: String, prefix: String): String? {
        val lines = lines(resp)
        val frames = lines.mapNotNull { FRAME_LINE.matchEntire(it)?.destructured }
        val hex = if (frames.isEmpty()) {
            lines.firstOrNull { it.startsWith(prefix) && HEX.matches(it) } ?: return null
        } else {
            val length = lines.singleOrNull { LENGTH_LINE.matches(it) }?.toInt(16) ?: return null
            val inOrder = frames.withIndex().all { (i, f) -> f.component1().toInt(16) == i % 16 }
            val joined = frames.joinToString("") { it.component2() }
            if (!inOrder || joined.length < length * 2) return null
            joined.take(length * 2)
        }
        return hex.takeIf { it.startsWith(prefix) && it.length % 2 == 0 }
    }

    /** True for any answer from the car, a refusal included: a refusal still has a sender. */
    fun isAnswer(resp: String): Boolean =
        lines(resp).any { FRAME_LINE.matches(it) || (it.length >= 6 && HEX.matches(it)) }

    fun isRefusal(resp: String): Boolean = lines(resp).any { it.startsWith("7F") && HEX.matches(it) }

    fun partNumber(resp: String, command: String): String? {
        val hex = hex(resp, "62" + command.substring(2)) ?: return null
        val text = hex.chunked(2).map { it.toInt(16).toChar() }.joinToString("")
        return PART_NUMBER.find(text)?.value
    }
}

/**
 * Looks for the computer that knows the tire pressures.
 *
 * Honda's own tool shows four pressures through the same port, but where it asks is not
 * published for this car, and the request that works on newer Hondas is recorded as unanswered on
 * a 2012 and a 2013 Civic. So this asks each address for its part number, then asks the ones that
 * exist for the tire list.
 *
 * It only ever reads: every request is "read data" (22, or the older 21), and the search stops if
 * the car moves. The brakes, steering and airbags share this network. Their usual Honda addresses
 * are skipped, and one found elsewhere by its part number is asked nothing further.
 */
class TireSensorFinder(
    private val client: Elm327Client,
    private val mayContinue: () -> Boolean,
) {
    private val replies = mutableListOf<ModuleReply>()
    private var stopped = false

    suspend fun find(onProgress: (Float) -> Unit = {}): TireFinderResult {
        replies.clear()
        stopped = false

        val sweep = ADDRESSES.map { ModuleRequest(it, PART_NUMBER_COMMAND) }
        val found = ask(sweep) { onProgress(it * SWEEP_SHARE) }
            .map { CarModule(it.request.address, ModuleReplies.partNumber(it.reply, PART_NUMBER_COMMAND)) }
        val modules = withOlderPartNumbers(found)

        val candidates = modules.filter { it.address !in ENGINE && !it.isSafetySystem() }
            .sortedBy { if (it.looksLikeTires()) 0 else 1 }
        var pressures = pressuresFrom(ask(candidates.map { ModuleRequest(it.address, TireSensors.PRESSURE_COMMAND) }))

        if (pressures == null) {
            val wider = ask(candidates.flatMap(::widerQuestions)) {
                onProgress(SWEEP_SHARE + it * (1 - SWEEP_SHARE))
            }
            pressures = pressuresFrom(wider)
        }
        if (!stopped) onProgress(1f)
        return TireFinderResult(pressures, modules, replies.toList(), stopped)
    }

    private fun pressuresFrom(answers: List<ModuleReply>): TirePressures? =
        answers.firstNotNullOfOrNull { TireSensors.parsePressures(it.reply) }

    private suspend fun withOlderPartNumbers(found: List<CarModule>): List<CarModule> {
        val unnamed = found.filter { it.partNumber == null }
        val older = ask(unnamed.map { ModuleRequest(it.address, OLDER_PART_NUMBER_COMMAND) })
            .associate { it.request.address to ModuleReplies.partNumber(it.reply, OLDER_PART_NUMBER_COMMAND) }
        return found.map { if (it.partNumber == null) it.copy(partNumber = older[it.address]) else it }
    }

    private fun CarModule.isSafetySystem() =
        SAFETY_PART_PREFIXES.any { partNumber?.startsWith(it) == true }

    private fun CarModule.looksLikeTires() =
        address == TireSensors.USUAL_ADDRESS || partNumber?.startsWith(TIRE_PART_PREFIX) == true

    private fun widerQuestions(module: CarModule): List<ModuleRequest> {
        val last = if (module.looksLikeTires()) 0x60FF else 0x601F
        return (0x6000..last).map { ModuleRequest(module.address, "22%04X".format(it)) } +
            (0x01..0x20).map { ModuleRequest(module.address, "21%02X".format(it)) }
    }

    /** Asks in short batches so the gauges, and the check that the car is parked, keep running. */
    private suspend fun ask(
        requests: List<ModuleRequest>,
        onProgress: (Float) -> Unit = {},
    ): List<ModuleReply> {
        val answers = mutableListOf<ModuleReply>()
        var done = 0
        for (batch in requests.chunked(BATCH)) {
            if (stopped || !mayContinue()) {
                stopped = true
                break
            }
            answers += client.askModules(batch).filter { ModuleReplies.isAnswer(it.reply) }
            done += batch.size
            onProgress(done.toFloat() / requests.size)
            delay(GAP_MS)
        }
        // A refusal says "not that question". It proves the computer exists and is worth nothing
        // else, so only the sweep's are kept.
        replies += answers.filter {
            it.request.command == PART_NUMBER_COMMAND || !ModuleReplies.isRefusal(it.reply)
        }
        return answers
    }

    companion object {
        /** Where Hondas keep the brakes (three units), power steering and airbags. Never asked anything. */
        val NEVER_ASKED: Set<Int> = setOf(0x28, 0x2A, 0x2B, 0x30, 0x53)

        /** Honda part families for brakes, power steering and airbags. */
        private val SAFETY_PART_PREFIXES = listOf("57114", "39990", "77959")

        /** The engine computer's possible addresses, which other Civics of these years use. */
        private val ENGINE = setOf(0x0E, 0x10, 0x11)

        /** Every address except the above and F1, which is the adapter itself. The likely one first. */
        private val ADDRESSES: List<Int> = listOf(TireSensors.USUAL_ADDRESS) +
            (0x00..0xFF).filter { it != TireSensors.USUAL_ADDRESS && it != 0xF1 && it !in NEVER_ASKED }

        private const val PART_NUMBER_COMMAND = "22F181"
        private const val OLDER_PART_NUMBER_COMMAND = "22F112"

        /** Honda's part family for tire pressure computers. Only decides who is asked first. */
        private const val TIRE_PART_PREFIX = "39350"

        private const val BATCH = 8
        private const val GAP_MS = 300L
        private const val SWEEP_SHARE = 0.6f
    }
}
