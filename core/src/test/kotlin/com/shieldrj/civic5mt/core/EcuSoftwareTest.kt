package com.shieldrj.civic5mt.core

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EcuSoftwareTest {

    // 49 04 01, then "37805-R1A-A090" padded to 16 bytes: 19 (0x13) bytes in three frames.
    private val idReply =
        "013\r0:490401333738\r1:30352D5231412D\r2:41303930000000\r\r>"

    @Test
    @DisplayName("reads the software ID from a reply split over several frames")
    fun calibrationId() {
        assertEquals("37805-R1A-A090", EcuSoftware.parseCalibrationId(idReply))
        val spaced = "013 \r0: 49 04 01 33 37 38 \r1: 30 35 2D 52 31 41 2D \r2: 41 30 39 30 00 00 00 \r>"
        assertEquals("37805-R1A-A090", EcuSoftware.parseCalibrationId(spaced))
    }

    @Test
    @DisplayName("shows nothing rather than part of an ID")
    fun brokenReplies() {
        assertNull(EcuSoftware.parseCalibrationId("013\r0:490401333738\r2:41303930000000\r>"), "a frame is missing")
        assertNull(EcuSoftware.parseCalibrationId("013\r0:490401333738\r1:30352D5231412D\r>"), "cut short")
        assertNull(
            EcuSoftware.parseCalibrationId(
                "013\r0:490401333738\r013\r0:490401333738\r1:30352D5231412D\r1:30352D5231412D\r>",
            ),
            "two computers answering at once cannot be told apart",
        )
        assertNull(EcuSoftware.parseCalibrationId("NO DATA\r>"))
        assertNull(EcuSoftware.parseCalibrationId("7F0912\r>"))
        assertNull(EcuSoftware.parseCalibrationId(""))
    }

    @Test
    @DisplayName("reads the checksum, also after the car asks for more time")
    fun checksum() {
        assertEquals("0A1B2C3D", EcuSoftware.parseChecksum("4906010A1B2C3D\r>"))
        assertEquals("0A1B2C3D", EcuSoftware.parseChecksum("7F0978\r4906010A1B2C3D\r>"))
        assertNull(EcuSoftware.parseChecksum("7F0978\r>"))
        assertNull(EcuSoftware.parseChecksum("4906010A1B\r>"))
    }

    @Test
    @DisplayName("says which factory version it is, and admits when it does not know")
    fun describes() {
        assertTrue("newest" in EcuSoftware.describe("37805-R1A-A310"))
        assertTrue("37805-R1A-A310" in EcuSoftware.describe("37805-R1A-A090"))
        assertTrue("not one of" in EcuSoftware.describe("37805-RNA-A830"))
    }

    private fun scanner(replies: Map<String, String>): DtcScanner {
        val t = FakeObdTransport()
        t.autoRespond = { cmd -> replies[cmd] ?: "NO DATA\r>" }
        return DtcScanner(Elm327Client(t), MutableClock(1_800_000_000_000))
    }

    @Test
    @DisplayName("a scan reads it, and a scan that gets no answer keeps what was known")
    fun scanning() = runTest {
        val first = scanner(mapOf("0904" to idReply, "0906" to "4906010A1B2C3D\r>")).performFullScan()
        assertEquals(EcuSoftwareId("37805-R1A-A090", "0A1B2C3D"), first.software)

        val silent = scanner(emptyMap()).performFullScan()
        assertNull(silent.software)
        assertEquals(first.software, silent.keepingSoftwareFrom(first).software)

        val noChecksum = scanner(mapOf("0904" to idReply)).performFullScan()
        assertEquals(first.software, noChecksum.keepingSoftwareFrom(first).software)

        val updated = first.copy(software = EcuSoftwareId("37805-R1A-A310"))
        assertEquals(updated.software, updated.keepingSoftwareFrom(first).software, "no old checksum on a new version")
    }
}
