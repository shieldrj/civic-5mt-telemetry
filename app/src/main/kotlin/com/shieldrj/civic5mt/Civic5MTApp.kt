package com.shieldrj.civic5mt

import android.app.Application
import android.util.Log
import com.shieldrj.civic5mt.service.importRescuedRecordsOnce
import com.shieldrj.civic5mt.service.publishStoredRecords

/**
 * Runs before any Activity or Service, which is the only place the migration belongs.
 *
 * It used to sit in the service, and that was wrong in a way worth recording: the service
 * only starts when you connect to an adapter, so on a phone that had never managed a
 * connection the rescued lifetime record was sitting in res/raw un-imported, and the screen
 * had nothing to show. Storage-level work that must happen before anything reads storage
 * happens here, once per process.
 *
 * What to publish, and how each record has to be read, lives in [publishStoredRecords]
 * rather than here, over a function that takes stores rather than a Context so that a JVM test
 * can hold it to the rule this class exists to enforce.
 */
class Civic5MTApp : Application() {

    override fun onCreate() {
        super.onCreate()

        importRescuedRecordsOnce(this)?.let { Log.i(TAG, it) }

        publishStoredRecords(this)
    }

    private companion object {
        const val TAG = "Civic5MT"
    }
}
