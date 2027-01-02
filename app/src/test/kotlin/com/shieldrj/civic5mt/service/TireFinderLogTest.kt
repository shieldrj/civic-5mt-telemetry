package com.shieldrj.civic5mt.service

import com.shieldrj.civic5mt.core.CarModule
import com.shieldrj.civic5mt.core.ModuleReply
import com.shieldrj.civic5mt.core.ModuleRequest
import com.shieldrj.civic5mt.core.TireFinderResult
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.test.assertTrue

class TireFinderLogTest {
    @Test
    @DisplayName("an unreadable reply is written out in full on one line")
    fun unreadableReply() {
        val text = TireFinderResult(
            pressures = null,
            modules = listOf(CarModule(0x7C, "39350-TR0-A03"), CarModule(0x41, null)),
            replies = listOf(ModuleReply(ModuleRequest(0x7C, "2105"), "00A\r0:610520212223\r1:24252627555555\r\r>")),
            stoppedEarly = false,
        ).toLogText(1_800_000_000_000)

        assertTrue("Pressures (kPa): not found" in text)
        assertTrue("- 7C 39350-TR0-A03" in text)
        assertTrue("- 41 no part number" in text)
        assertTrue("7C 2105 -> 00A 0:610520212223 1:24252627555555\n" in text.replace("\r\n", "\n"))
    }
}
