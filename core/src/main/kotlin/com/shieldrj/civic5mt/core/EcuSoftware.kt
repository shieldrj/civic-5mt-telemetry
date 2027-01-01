package com.shieldrj.civic5mt.core

/**
 * Which program the engine computer is running, as it reports it.
 *
 * [calibrationId] is Honda's name for the version, like 37805-R1A-A090. [checksum] is a figure
 * the computer works out over its own program (the CVN), so it changes if the program does.
 * California's smog check compares the same two figures.
 */
data class EcuSoftwareId(val calibrationId: String, val checksum: String? = null)

object EcuSoftware {
    const val CALIBRATION_ID_COMMAND = "0904"
    const val CHECKSUM_COMMAND = "0906"

    /** Longer than a gauge reading: the reply is several frames, and the checksum is computed. */
    const val TIMEOUT_MS: Long = 2_000

    /**
     * The versions Honda's own update file for the 2013 5-speed lists, oldest first. The last is
     * the one it installs. Read from the header of 37805-R1A-A310-M1.rwd on 2027-01-01.
     */
    val FACTORY_VERSIONS: List<String> =
        listOf("37805-R1A-A070", "37805-R1A-A080", "37805-R1A-A090", "37805-R1A-A310")

    private const val CALIBRATION_ID_BYTES = 16
    private const val CHECKSUM_BYTES = 4
    private val HEX = Regex("[0-9A-F]+")
    private val LENGTH_LINE = Regex("[0-9A-F]{3}")
    private val FRAME_LINE = Regex("([0-9A-F]):([0-9A-F]*)")

    fun parseCalibrationId(resp: String): String? {
        val id = payload(resp, CALIBRATION_ID_COMMAND)?.take(CALIBRATION_ID_BYTES) ?: return null
        val text = id.takeWhile { it != 0 }
        if (text.isEmpty() || text.any { it !in 0x20..0x7E }) return null
        return text.map { it.toChar() }.joinToString("").trim().ifEmpty { null }
    }

    fun parseChecksum(resp: String): String? {
        val bytes = payload(resp, CHECKSUM_COMMAND) ?: return null
        if (bytes.size < CHECKSUM_BYTES) return null
        return bytes.take(CHECKSUM_BYTES).joinToString("") { "%02X".format(it) }
    }

    /** What the version means, for someone who has never heard of one. */
    fun describe(calibrationId: String): String = when (calibrationId) {
        FACTORY_VERSIONS.last() ->
            "This is Honda's own software, and the newest version found for your car."
        in FACTORY_VERSIONS ->
            "This is Honda's own software. Honda later replaced it with ${FACTORY_VERSIONS.last()}."
        else ->
            "This is not one of the four versions found for the 2013 5-speed, so look it up " +
                "before assuming anything about it."
    }

    /**
     * The data bytes of a Mode 09 reply, after the mode, the item and the count.
     *
     * A reply over seven bytes arrives as a length line and numbered frames. Anything missing or
     * out of order gives null: half an identifier must not be shown as a whole one.
     */
    private fun payload(resp: String, command: String): List<Int>? {
        val lines = resp.uppercase().split('\r', '\n', '>')
            .map { line -> line.filterNot { it.isWhitespace() } }
            .filter { it.isNotEmpty() }
        val prefix = "49" + command.substring(2)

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
        if (!hex.startsWith(prefix) || hex.length % 2 != 0) return null
        return hex.chunked(2).drop(3).map { it.toInt(16) }.ifEmpty { null }
    }
}

/** This scan, keeping the software ID already known when the car did not answer that part. */
fun DtcScanReport.keepingSoftwareFrom(previous: DtcScanReport?): DtcScanReport {
    val known = previous?.software ?: return this
    val read = software ?: return copy(software = known)
    return if (read.checksum == null && read.calibrationId == known.calibrationId) {
        copy(software = known)
    } else {
        this
    }
}
