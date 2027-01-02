package com.shieldrj.civic5mt.core

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TireSensorFinderTest {

    /** A 59-byte reply in the layout other Hondas use, split the way the adapter splits it. */
    private fun pressureReply(kpa: List<Int>, celsius: List<Int> = listOf(20, 21, -3, 19)): String {
        val data = IntArray(56)
        kpa.forEachIndexed { i, k ->
            data[8 + i * 2] = k shr 8
            data[9 + i * 2] = k and 0xFF
        }
        celsius.forEachIndexed { i, c -> data[24 + i] = c and 0xFF }
        return multiFrame("626001" + data.joinToString("") { "%02X".format(it) })
    }

    private fun multiFrame(hex: String): String {
        val rest = hex.drop(12).chunked(14)
        return "%03X\r".format(hex.length / 2) + "0:" + hex.take(12) + "\r" +
            rest.withIndex().joinToString("") { (i, f) -> "%X:%s\r".format((i + 1) % 16, f.padEnd(14, '5')) } + "\r>"
    }

    private fun partReply(part: String) =
        multiFrame("62F181" + part.map { "%02X".format(it.code) }.joinToString("") + "0000")

    /** A car whose computers sit at the given addresses; everything else is silence. */
    private class Car(private val modules: Map<Int, Map<String, String>>) {
        val transport = FakeObdTransport()
        val asked = mutableListOf<Pair<Int, String>>()
        private var header = "DB33F1"

        init {
            transport.autoRespond = { cmd ->
                when {
                    cmd.startsWith("AT SH ") -> { header = cmd.removePrefix("AT SH "); "OK\r\r>" }
                    cmd.startsWith("AT") -> "OK\r\r>"
                    header == "DB33F1" -> if (cmd == "0100") "4100BE3FA813\r\r>" else "NO DATA\r\r>"
                    else -> {
                        val address = header.substring(2, 4).toInt(16)
                        asked += address to cmd
                        val module = modules[address]
                        if (module == null) "NO DATA\r\r>" else module[cmd] ?: "7F${cmd.take(2)}31\r\r>"
                    }
                }
            }
        }

        val currentHeader get() = header
    }

    private suspend fun Car.connected() = Elm327Client(transport, MutableClock(1_800_000_000_000)).also { it.connect() }

    @Test
    @DisplayName("reads four pressures and temperatures, and leaves a sleeping sensor blank")
    fun pressures() {
        val p = assertNotNull(TireSensors.parsePressures(pressureReply(listOf(224, 0, 205, 221))))
        assertEquals(listOf(224, null, 205, 221), p.kpa)
        assertEquals(listOf(20, null, -3, 19), p.celsius)
        assertEquals(32.5, p.psi[0]!!, 0.05)
    }

    @Test
    @DisplayName("does not turn an unfamiliar reply into a pressure")
    fun unfamiliar() {
        assertNull(TireSensors.parsePressures(pressureReply(listOf(0, 0, 0, 0))), "nothing read yet")
        assertNull(TireSensors.parsePressures(pressureReply(listOf(224, 9000, 205, 221))))
        assertNull(TireSensors.parsePressures("626001E0E1E2E3\r\r>"), "too short")
        assertNull(TireSensors.parsePressures("7F2231\r\r>"))
        assertNull(TireSensors.parsePressures("NO DATA\r\r>"))
    }

    @Test
    @DisplayName("finds the tire computer at an address nobody predicted")
    fun findsIt() = runTest {
        val car = Car(
            mapOf(
                0x10 to mapOf("22F181" to partReply("37805-R1A-A090")),
                0x7C to mapOf("22F181" to partReply("39350-TR0-A03"), "226001" to pressureReply(listOf(224, 227, 205, 221))),
            ),
        )
        val result = TireSensorFinder(car.connected()) { true }.find()

        assertEquals(listOf(224, 227, 205, 221), result.pressures?.kpa)
        assertEquals(setOf(CarModule(0x10, "37805-R1A-A090"), CarModule(0x7C, "39350-TR0-A03")), result.modules.toSet())
        assertFalse(result.stoppedEarly)
    }

    @Test
    @DisplayName("skips the usual brake, steering and airbag addresses, and only ever reads")
    fun staysAway() = runTest {
        val everywhere = (0x00..0xFF).associateWith { emptyMap<String, String>() }
        val car = Car(everywhere)
        TireSensorFinder(car.connected()) { true }.find()

        assertTrue(car.asked.isNotEmpty())
        assertTrue(car.asked.none { it.first in TireSensorFinder.NEVER_ASKED })
        assertTrue(car.asked.all { it.second.startsWith("22") || it.second.startsWith("21") })
    }

    @Test
    @DisplayName("asks a brake computer at an unexpected address nothing after its part number")
    fun brakesElsewhere() = runTest {
        val car = Car(mapOf(0x44 to mapOf("22F181" to partReply("57114-TR0-A01"))))
        TireSensorFinder(car.connected()) { true }.find()
        assertEquals(listOf("22F181"), car.asked.filter { it.first == 0x44 }.map { it.second })
    }

    @Test
    @DisplayName("keeps a reply it cannot read, so it can be worked out later")
    fun keepsUnknownReplies() = runTest {
        val car = Car(mapOf(0x41 to mapOf("2105" to "610520212223\r\r>")))
        val result = TireSensorFinder(car.connected()) { true }.find()

        assertNull(result.pressures)
        assertTrue(ModuleReply(ModuleRequest(0x41, "2105"), "610520212223\r\r>".trim()) in result.replies)
    }

    @Test
    @DisplayName("stops as soon as the car moves, and hands the adapter back to the gauges")
    fun stopsWhenMoving() = runTest {
        val car = Car(emptyMap())
        var batches = 0
        val result = TireSensorFinder(car.connected()) { ++batches <= 2 }.find()

        assertTrue(result.stoppedEarly)
        assertEquals(16, car.asked.size)
        assertEquals("DB33F1", car.currentHeader)
    }

    @Test
    @DisplayName("hands the adapter back even if a request blows up")
    fun restoresAfterFailure() = runTest {
        val car = Car(emptyMap())
        val client = car.connected()
        val normal = car.transport.autoRespond!!
        car.transport.autoRespond = { cmd -> if (cmd == "22F181") error("link dropped") else normal(cmd) }

        runCatching { client.askModules(listOf(ModuleRequest(0x26, "22F181"))) }
        assertEquals("DB33F1", car.currentHeader)
    }
}
