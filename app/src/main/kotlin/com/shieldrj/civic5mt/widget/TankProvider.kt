package com.shieldrj.civic5mt.widget

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import com.shieldrj.civic5mt.service.WidgetSnapshot
import com.shieldrj.civic5mt.service.loadWidgetSnapshot

/**
 * Lets the My Day card (school-period-complication, `myday`) show how far the tank will go.
 *
 * One row, the same saved figures as [TankWidget], and nothing else: no trips, no places, no way
 * to write. The manifest guards it with a signature permission, so only apps signed with this
 * app's key can ask. An unmeasured figure is null here too - it is never filled in.
 */
class TankProvider : ContentProvider() {
    override fun onCreate() = true

    override fun query(uri: Uri, columns: Array<out String>?, where: String?, args: Array<out String>?, sort: String?): Cursor? {
        val context = context ?: return null
        return MatrixCursor(COLUMNS).apply { addRow(row(loadWidgetSnapshot(context))) }
    }

    override fun getType(uri: Uri) = "vnd.android.cursor.item/vnd.shieldrj.tank"
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun update(uri: Uri, values: ContentValues?, where: String?, args: Array<out String>?) = 0
    override fun delete(uri: Uri, where: String?, args: Array<out String>?) = 0

    companion object {
        /** Both ranges, because they are two numbers: to the gauge's E, and to dry. */
        val COLUMNS = arrayOf("miles_to_gauge_empty", "miles_to_dry")

        fun row(snapshot: WidgetSnapshot): Array<Int?> = arrayOf(snapshot.rangeToGaugeEmptyMiles, snapshot.rangeMiles)
    }
}
