package com.yazid882.netwatch

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException

/**
 * Minimal read-only provider serving exported files from
 * cacheDir/shared/ to the Android share sheet, so no AndroidX
 * FileProvider dependency is needed. Declared not-exported with
 * grantUriPermissions; receivers get access only through the per-URI
 * grant on the share intent.
 */
class ShareProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    private fun fileFor(uri: Uri): File {
        val ctx = context ?: throw FileNotFoundException("No context")
        val name = uri.lastPathSegment ?: throw FileNotFoundException("No file name")
        // Reject any traversal: the shared file name is a single segment.
        if (name.contains('/') || name.contains('\\') || name == "." || name == "..") {
            throw FileNotFoundException("Invalid file name")
        }
        val dir = File(ctx.cacheDir, SHARED_DIR)
        val file = File(dir, name)
        val canonicalDir = dir.canonicalPath
        if (!file.canonicalPath.startsWith(canonicalDir + File.separator)) {
            throw FileNotFoundException("Invalid path")
        }
        if (!file.isFile) throw FileNotFoundException("File not found: $name")
        return file
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw FileNotFoundException("Read-only provider")
        return ParcelFileDescriptor.open(fileFor(uri), ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun getType(uri: Uri): String {
        val name = uri.lastPathSegment?.lowercase() ?: return "application/octet-stream"
        return when {
            name.endsWith(".pdf") -> "application/pdf"
            name.endsWith(".json") -> "application/json"
            name.endsWith(".csv") -> "text/csv"
            else -> "application/octet-stream"
        }
    }

    override fun query(
        uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?
    ): Cursor {
        val file = try {
            fileFor(uri)
        } catch (e: Exception) {
            return MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE))
        }
        val cursor = MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE))
        cursor.addRow(arrayOf<Any>(file.name, file.length()))
        return cursor
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(
        uri: Uri, values: ContentValues?, selection: String?,
        selectionArgs: Array<out String>?
    ): Int = 0

    companion object {
        const val AUTHORITY = "com.yazid882.netwatch.files"
        const val SHARED_DIR = "shared"

        fun uriFor(fileName: String): Uri =
            Uri.parse("content://$AUTHORITY/$SHARED_DIR/${Uri.encode(fileName)}")
    }
}
