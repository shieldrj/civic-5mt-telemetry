package com.shieldrj.civic5mt.widget

import com.shieldrj.civic5mt.service.WidgetSnapshot
import kotlin.test.Test
import kotlin.test.assertEquals

class TankProviderTest {
    @Test
    fun `shares both ranges in the order of the columns`() {
        assertEquals(listOf("miles_to_gauge_empty", "miles_to_dry"), TankProvider.COLUMNS.toList())
        assertEquals(
            listOf<Int?>(54, 130),
            TankProvider.row(WidgetSnapshot(rangeMiles = 130, rangeToGaugeEmptyMiles = 54)).toList(),
        )
    }

    @Test
    fun `an unmeasured range stays unmeasured`() {
        assertEquals(listOf<Int?>(null, null), TankProvider.row(WidgetSnapshot()).toList())
    }
}
