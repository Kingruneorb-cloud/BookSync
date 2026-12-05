package com.booksync.app

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import org.json.JSONObject
import java.io.FileNotFoundException

/**
 * Book covers for the car. Android Auto draws its lists itself and cannot open files inside
 * this app, so each cover gets an address it can read: content://com.booksync.app.covers/<bookId>.
 * Covers are all this gives out, and only for reading.
 */
class CoverProvider : ContentProvider() {
    override fun onCreate() = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val ctx = context ?: throw FileNotFoundException()
        val id = uri.lastPathSegment.orEmpty()
        if (mode != "r" || !Regex("[A-Za-z0-9_-]+").matches(id)) throw FileNotFoundException(uri.toString())
        val meta = BookStore.meta(ctx, id) ?: throw FileNotFoundException(uri.toString())
        val file = BookStore.cover(ctx, id, meta) ?: throw FileNotFoundException(uri.toString())
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun getType(uri: Uri) = "image/*"
    override fun query(uri: Uri, p: Array<String>?, s: String?, a: Array<String>?, o: String?): Cursor? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, s: String?, a: Array<String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, s: String?, a: Array<String>?) = 0

    companion object {
        /** The cover's address, or null for a book without one. It changes when the cover does. */
        fun uri(ctx: Context, id: String, meta: JSONObject): Uri? {
            val file = BookStore.cover(ctx, id, meta) ?: return null
            return Uri.parse("content://${ctx.packageName}.covers/$id?v=${file.lastModified() / 1000}")
        }
    }
}
