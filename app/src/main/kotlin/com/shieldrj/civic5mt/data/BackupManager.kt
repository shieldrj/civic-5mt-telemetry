package com.shieldrj.civic5mt.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import com.shieldrj.civic5mt.service.loadBackupTreeUri
import com.shieldrj.civic5mt.service.loadTraceLedger
import com.shieldrj.civic5mt.service.markBackedUp
import com.shieldrj.civic5mt.service.publishStoredRecords
import com.shieldrj.civic5mt.service.restoreRecords
import com.shieldrj.civic5mt.service.saveBackupTreeUri
import com.shieldrj.civic5mt.service.saveTraceLedger
import com.shieldrj.civic5mt.service.snapshotRecords
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.InputStream
import java.io.OutputStream

/**
 * Copies the irreplaceable records out of the app's private storage to a folder of the
 * driver's choosing, and back.
 *
 * The mechanism is the Storage Access Framework rather than a database export or a cloud:
 * plain files in a folder the driver picked once, written silently after every drive. They can
 * be read on a computer without this app installed, and restoring them needs no trust in
 * anyone's servers - which matters when the payload is a lifetime of real driving that cannot
 * be measured twice. See [TripArchive] for how the trip history is laid out.
 */
object BackupManager {

    private const val FILE_NAME = "civic5mt-backup.json"
    private const val KEY_TRIPS = "trips"
    private const val KEY_WARNINGS = "warnings"

    /**
     * Where the work runs, and deliberately not the caller's scope.
     *
     * A receipt typed in at home starts the service, saves, and stops it again at once, which
     * cancels everything the service launched. A backup cancelled between truncating its file
     * and filling it is worse than no backup, so it is awaited by the caller but not owned.
     */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val gate = Mutex()

    private suspend fun <T> exclusively(block: suspend () -> T): T =
        scope.async { gate.withLock { block() } }.await()

    /**
     * Called once, with the folder the driver picked in the system picker.
     *
     * Reads before it writes. On a replacement phone the folder already holds the old phone's
     * backup, and that file is the only copy: writing this phone's nearly empty records over
     * it, which is what this used to do, would destroy the thing it was picked for.
     *
     * @return what to tell the driver.
     */
    suspend fun onFolderPicked(context: Context, treeUri: Uri): String = exclusively {
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        val folder = SafFolder(context, treeUri)
        val granted = runCatching {
            context.contentResolver.takePersistableUriPermission(treeUri, flags)
        }.isSuccess
        val names = if (granted) folder.names() else null
        if (names == null) return@exclusively "Could not use that folder for backups"

        var restored: String? = null
        if (FILE_NAME in names) {
            val text = readText(folder)
            if (text == null || (text.isNotBlank() && parse(text) == null)) {
                return@exclusively "The backup in that folder could not be read, so it was left alone"
            }
            restored = parse(text)?.let { restoreFrom(context, folder, it) }
        }

        saveBackupTreeUri(context, treeUri.toString())
        saveTraceLedger(context, emptyMap())
        val saved = write(context, folder)
        when {
            !saved -> "Could not write a backup there"
            restored != null -> restored
            else -> "Backup saved"
        }
    }

    /**
     * Writes the current records to the chosen folder.
     *
     * Safe to call from anywhere at any time: with no location configured it does nothing. A
     * failed backup must never become a crash at the end of a drive.
     *
     * @return whether everything was actually written.
     */
    suspend fun runBackup(context: Context): Boolean = exclusively {
        val tree = loadBackupTreeUri(context)?.let(Uri::parse) ?: return@exclusively false
        write(context, SafFolder(context, tree))
    }

    /**
     * Reads the backup and fills in whatever this phone is missing.
     *
     * @return a human-readable summary of what was restored, or null when there was nothing
     *   to do - no location configured, unreadable file, or a phone already holding every
     *   record the backup has.
     */
    suspend fun restore(context: Context): String? = exclusively {
        val tree = loadBackupTreeUri(context)?.let(Uri::parse) ?: return@exclusively null
        val folder = SafFolder(context, tree)
        readText(folder)?.let(::parse)?.let { restoreFrom(context, folder, it) }
    }

    /** Whether the chosen folder is storage on this phone, and so would be lost along with it. */
    fun isOnThisPhone(context: Context): Boolean =
        loadBackupTreeUri(context)?.let(Uri::parse)?.authority ==
            "com.android.externalstorage.documents"

    private suspend fun restoreFrom(
        context: Context,
        folder: BackupFolder,
        json: JSONObject,
    ): String? {
        val restored = restoreRecords(context, json).toMutableList()
        val dao = TripDatabase.get(context).tripDao()
        val warnings = dao.addMissingWarnings(TripArchive.parseWarnings(json.optJSONArray(KEY_WARNINGS)))
            .count { it != -1L }
        if (warnings > 0) restored += "$warnings warnings"
        val trips = TripArchive(dao, folder)
            .restore(TripArchive.parseTrips(json.optJSONArray(KEY_TRIPS)))
        if (trips.trips > 0) restored += "${trips.trips} drives"
        if (restored.isEmpty()) return null
        publishStoredRecords(context)
        return "Restored " + restored.joinToString(", ")
    }

    private suspend fun write(context: Context, folder: BackupFolder): Boolean = runCatching {
        if (folder.names() == null) return@runCatching false
        val dao = TripDatabase.get(context).tripDao()

        // Built in full before the file is opened, because opening it empties it.
        val document = snapshotRecords(context)
            .put(KEY_TRIPS, TripArchive.tripsToJson(dao.getAllTrips()))
            .put(KEY_WARNINGS, TripArchive.warningsToJson(dao.getAllWarnings()))
            .toString()
            .toByteArray(Charsets.UTF_8)
        val recordsSaved = folder.write(FILE_NAME) { it.write(document) }

        val traces = TripArchive(dao, folder).writeTraces(loadTraceLedger(context))
        saveTraceLedger(context, traces.ledger)

        // A readable copy, not a record: everything in it is in the files above, so failing to
        // write it does not make the backup incomplete.
        runCatching {
            val report = CarReport.build(context).toByteArray(Charsets.UTF_8)
            folder.write(CarReport.FILE_NAME) { it.write(report) }
        }

        val complete = recordsSaved && traces.complete
        if (complete) markBackedUp(context, System.currentTimeMillis())
        complete
    }.getOrDefault(false)

    private fun readText(folder: BackupFolder): String? = runCatching {
        folder.read(FILE_NAME)?.use { it.bufferedReader().readText() }
    }.getOrNull()

    private fun parse(text: String): JSONObject? = runCatching { JSONObject(text) }.getOrNull()
}

/** A folder granted through the system picker. */
private class SafFolder(context: Context, private val treeUri: Uri) : BackupFolder {
    private val resolver = context.contentResolver
    private var documents: MutableMap<String, Uri>? = null

    override fun names(): Set<String>? = list()?.keys

    override fun read(name: String): InputStream? =
        list()?.get(name)?.let { uri -> runCatching { resolver.openInputStream(uri) }.getOrNull() }

    override fun write(name: String, block: (OutputStream) -> Unit): Boolean {
        val known = list() ?: return false
        val uri = known[name] ?: create(name)?.also { known[name] = it } ?: return false
        return runCatching {
            resolver.openOutputStream(uri, "wt")?.use { block(it); true } ?: false
        }.getOrDefault(false)
    }

    private fun create(name: String): Uri? = runCatching {
        DocumentsContract.createDocument(
            resolver,
            DocumentsContract.buildDocumentUriUsingTree(
                treeUri,
                DocumentsContract.getTreeDocumentId(treeUri),
            ),
            when {
                name.endsWith(".gz") -> "application/gzip"
                name.endsWith(".txt") -> "text/plain"
                else -> "application/json"
            },
            name,
        )
    }.getOrNull()

    private fun list(): MutableMap<String, Uri>? {
        documents?.let { return it }
        return runCatching {
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(
                treeUri,
                DocumentsContract.getTreeDocumentId(treeUri),
            )
            resolver.query(
                children,
                arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                ),
                null, null, null,
            )?.use { cursor ->
                buildMap {
                    while (cursor.moveToNext()) {
                        put(
                            cursor.getString(1),
                            DocumentsContract.buildDocumentUriUsingTree(treeUri, cursor.getString(0)),
                        )
                    }
                }.toMutableMap()
            }
        }.getOrNull()?.also { documents = it }
    }
}
