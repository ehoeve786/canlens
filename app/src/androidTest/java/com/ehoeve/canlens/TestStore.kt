package com.ehoeve.canlens

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import androidx.test.platform.app.InstrumentationRegistry

/** Files the tests put in, list and remove under `Download/CANLens/`, through MediaStore as the app does. */
object TestStore {
    val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val collection: Uri get() = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL)

    fun relativePath(folder: String) = Environment.DIRECTORY_DOWNLOADS + "/CANLens/" + folder + "/"

    /** A file in `Download/CANLens/<folder>/`; [pending] leaves it as a recording still being written. */
    fun put(folder: String, name: String, bytes: ByteArray, pending: Boolean = false): Uri {
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, "application/octet-stream")
            put(MediaStore.Downloads.RELATIVE_PATH, relativePath(folder))
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: error("can't create $name")
        resolver.openOutputStream(uri)!!.use { it.write(bytes) }
        if (!pending) resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        return uri
    }

    class Entry(val name: String, val uri: Uri, val pending: Boolean)

    /** Everything in [folder], pending files included, by name. */
    fun list(folder: String): List<Entry> {
        val args = Bundle().apply {
            putString(android.content.ContentResolver.QUERY_ARG_SQL_SELECTION, "${MediaStore.MediaColumns.RELATIVE_PATH} = ?")
            putStringArray(android.content.ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, arrayOf(relativePath(folder)))
            putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
        }
        val out = ArrayList<Entry>()
        context.contentResolver.query(collection, arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.IS_PENDING), args, null)?.use { c ->
            while (c.moveToNext()) out += Entry(c.getString(1), android.content.ContentUris.withAppendedId(collection, c.getLong(0)), c.getInt(2) == 1)
        }
        return out.sortedBy { it.name }
    }

    fun delete(folder: String) {
        for (e in list(folder)) runCatching { context.contentResolver.delete(e.uri, null, null) }
    }

    fun read(uri: Uri): ByteArray = context.contentResolver.openInputStream(uri)!!.use { it.readBytes() }

    /** Polls [done] until it holds or [timeoutMs] passes. */
    fun waitFor(timeoutMs: Long, what: String, done: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (!done()) {
            if (System.currentTimeMillis() > end) throw AssertionError("timed out after $timeoutMs ms: $what")
            Thread.sleep(50)
        }
    }
}
