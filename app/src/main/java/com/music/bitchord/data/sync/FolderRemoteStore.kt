package com.music.bitchord.data.sync

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * "Folder on this device": a document tree the user picked (the automatic
 * backup folder), through the content resolver. Flat: only the folder's own
 * files. Useful on its own for backups, and for sync when something else
 * (Syncthing, a cloud app's synced folder) carries the folder between devices.
 */
class FolderRemoteStore(context: Context, private val tree: Uri) : RemoteStore {

    private val resolver = context.applicationContext.contentResolver

    private data class Child(val id: String, val name: String, val size: Long, val modified: Long)

    private fun children(): List<Child> {
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val out = mutableListOf<Child>()
        val cursor = try {
            resolver.query(
                uri,
                arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_SIZE,
                    DocumentsContract.Document.COLUMN_LAST_MODIFIED,
                    DocumentsContract.Document.COLUMN_MIME_TYPE,
                ),
                null,
                null,
                null,
            )
        } catch (e: SecurityException) {
            throw RemoteStoreException(RemoteStoreException.Kind.NEEDS_SIGN_IN, "NiffMusic can no longer open that folder. Pick it again.", e)
        } catch (e: Exception) {
            throw RemoteStoreException(RemoteStoreException.Kind.NOT_FOUND, "That folder is not there any more", e)
        }
        cursor?.use {
            while (it.moveToNext()) {
                val id = it.getString(0) ?: continue
                val name = it.getString(1) ?: continue
                if (it.getString(4) == DocumentsContract.Document.MIME_TYPE_DIR) continue
                out += Child(id, name, if (it.isNull(2)) 0L else it.getLong(2), if (it.isNull(3)) 0L else it.getLong(3))
            }
        } ?: throw RemoteStoreException(RemoteStoreException.Kind.NOT_FOUND, "That folder is not there any more")
        return out
    }

    private fun find(name: String): Child? = children().firstOrNull { it.name == name }

    private fun docUri(id: String): Uri = DocumentsContract.buildDocumentUriUsingTree(tree, id)

    override suspend fun list(): List<RemoteFile> = withContext(Dispatchers.IO) {
        children().map { RemoteFile(it.name, it.size, it.modified) }
    }

    override suspend fun read(name: String): ByteArray = withContext(Dispatchers.IO) {
        val child = find(name) ?: throw RemoteStoreException(RemoteStoreException.Kind.NOT_FOUND, "$name is missing")
        resolver.openInputStream(docUri(child.id))?.use { it.readBytes() }
            ?: throw RemoteStoreException(RemoteStoreException.Kind.OTHER, "Could not open $name")
    }

    override suspend fun write(name: String, bytes: ByteArray) = withContext(Dispatchers.IO) {
        val target = find(name)?.let { docUri(it.id) } ?: run {
            val parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
            DocumentsContract.createDocument(resolver, parent, "application/octet-stream", name)
                ?: throw RemoteStoreException(RemoteStoreException.Kind.OTHER, "Could not create $name in that folder")
        }
        try {
            resolver.openOutputStream(target, "wt")?.use { it.write(bytes) }
                ?: throw RemoteStoreException(RemoteStoreException.Kind.OTHER, "Could not write $name")
        } catch (e: java.io.IOException) {
            if (e is RemoteStoreException) throw e
            val full = e.message.orEmpty().contains("ENOSPC") || e.message.orEmpty().contains("No space", true)
            throw RemoteStoreException(
                if (full) RemoteStoreException.Kind.NO_SPACE else RemoteStoreException.Kind.OTHER,
                if (full) "There is no space left in that folder" else "Could not write $name",
                e,
            )
        }
        Unit
    }

    override suspend fun delete(name: String) = withContext(Dispatchers.IO) {
        find(name)?.let { runCatching { DocumentsContract.deleteDocument(resolver, docUri(it.id)) } }
        Unit
    }
}
