package com.deptheos.app.model

import android.content.Context
import android.net.Uri
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import com.deptheos.app.engine.AppLog

private val log = AppLog("files")

/**
 * What a folder or file picked through the Storage Access Framework is
 * on, told by its provider's authority (ADR-173): the device's shared
 * storage, a card or USB drive (both the external storage provider's), or
 * any other provider: a cloud service or another app, whose descriptors
 * may not stay valid, so its frames are copied in.
 */
sealed interface FileSource {
    /** The device's own shared storage. */
    data object Device : FileSource

    /** An SD card or USB drive, by the system's name for it. */
    data class Removable(val name: String?) : FileSource

    /** A cloud service or another app's provider. */
    data object Provider : FileSource

    /** Its frames can be read where they are. */
    val readsInPlace: Boolean get() = this !is Provider

    /** Off the device, a folder's frames are copied unless chosen otherwise. */
    val copiesByDefault: Boolean get() = this is Provider

    /** Named when shown: a drive, else nothing. */
    val place: Place? get() = (this as? Removable)?.let { Place(it.name) }

    /** Where Add remembers the Copy into Deptheos choice for this kind of place. */
    val preferenceKey: String
        get() = when (this) {
            Device -> "CopyFromDevice"
            is Removable -> "CopyFromRemovable"
            Provider -> "CopyFromProvider"
        }

    val logName: String
        get() = when (this) {
            Device -> "device"
            is Removable -> "removable"
            Provider -> "provider"
        }

    companion object {
        /** The system's provider of shared storage, cards and USB drives. */
        const val EXTERNAL_STORAGE = "com.android.externalstorage.documents"

        /** What `uri`, a tree or a document, is on. Asks the system for a volume's name. */
        fun of(context: Context, uri: Uri): FileSource {
            val volume = Documents.volume(uri)
            val source = when (volume) {
                null -> Provider
                "primary", "home" -> Device
                else -> Removable(volumeName(context, volume))
            }
            // The provider, never the path.
            log.debug { "picked: ${source.logName} through ${uri.authority}" }
            return source
        }

        /** A card's or drive's description ("SanDisk SD card"), while mounted. */
        fun volumeName(context: Context, uuid: String): String? =
            context.getSystemService(StorageManager::class.java).storageVolumes
                .firstOrNull { it.uuid.equals(uuid, ignoreCase = true) }
                ?.getDescription(context)

        /** Whether the card or drive `uuid` is mounted now. */
        fun mounted(context: Context, uuid: String): Boolean =
            context.getSystemService(StorageManager::class.java).storageVolumes
                .any { it.uuid.equals(uuid, ignoreCase = true) }
    }
}

/**
 * A drive frames are read from in place (`FileSource.Removable`), by its
 * name when known. Each sentence naming it is whole per case, so no
 * English noun phrase is slotted into another.
 */
data class Place(val name: String?) {
    companion object {
        /** What the root kept with `bookmark` is on; nothing on the device or unknown. */
        fun of(context: Context, bookmark: ByteArray?): Place? {
            val tree = bookmark?.let { TreeBookmark.uri(it) } ?: return null
            val volume = Documents.volume(tree) ?: return null
            if (volume == "primary" || volume == "home") return null
            return Place(FileSource.volumeName(context, volume))
        }
    }
}

/** One child of a folder, as its provider lists it. */
data class Document(val uri: Uri, val name: String, val mime: String?, val bytes: Long) {
    val isFolder: Boolean get() = mime == DocumentsContract.Document.MIME_TYPE_DIR
}

/**
 * The Storage Access Framework's queries the app makes, each blocking:
 * called through `Blocking` only.
 */
object Documents {
    /** The volume of a document of the external storage provider (`primary`, a card's UUID); else none. */
    fun volume(uri: Uri): String? {
        if (uri.authority != FileSource.EXTERNAL_STORAGE) return null
        return id(uri)?.substringBefore(':', missingDelimiterValue = "")?.takeIf { it.isNotEmpty() }
    }

    /** A tree's own document id, or a document's. */
    fun id(uri: Uri): String? = try {
        if (DocumentsContract.isTreeUri(uri) && !isTreeDocument(uri)) {
            DocumentsContract.getTreeDocumentId(uri)
        } else {
            DocumentsContract.getDocumentId(uri)
        }
    } catch (e: IllegalArgumentException) {
        null
    }

    /** A document reached through a tree (`…/tree/…/document/…`). */
    private fun isTreeDocument(uri: Uri): Boolean = uri.pathSegments.size >= 4 && uri.pathSegments[2] == "document"

    /** The document a tree URI stands for. */
    fun treeDocument(tree: Uri): Uri =
        DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))

    /** `uri`'s display name and size; `null` when the provider doesn't answer. */
    fun describe(context: Context, uri: Uri): Pair<String, Long>? = try {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
            ?.use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                val name = cursor.getString(0) ?: uri.lastPathSegment ?: return@use null
                val size = if (cursor.isNull(1)) 0L else cursor.getLong(1)
                name to size
            }
    } catch (e: Exception) {
        log.info { "a document couldn't be described: ${e.javaClass.simpleName}" }
        null
    }

    /** A document's MIME type, as its provider says. */
    fun mime(context: Context, uri: Uri): String? = try {
        context.contentResolver.getType(uri)
    } catch (e: Exception) {
        null
    }

    /** The children of `tree`'s folder; throws when the provider can't list it. */
    fun children(context: Context, tree: Uri): List<Document> {
        val folder = DocumentsContract.getTreeDocumentId(tree)
        val listing = DocumentsContract.buildChildDocumentsUriUsingTree(tree, folder)
        val columns = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
        )
        val cursor = context.contentResolver.query(listing, columns, null, null, null)
            ?: error("the provider listed nothing")
        return cursor.use {
            buildList {
                while (it.moveToNext()) {
                    val id = it.getString(0) ?: continue
                    val name = it.getString(1) ?: continue
                    val size = if (it.isNull(3)) 0L else it.getLong(3)
                    add(Document(DocumentsContract.buildDocumentUriUsingTree(tree, id), name, it.getString(2), size))
                }
            }
        }
    }

    /** Whether the app holds a lasting read grant to `tree`. */
    fun granted(context: Context, tree: Uri): Boolean =
        context.contentResolver.persistedUriPermissions.any { it.uri == tree && it.isReadPermission }

    /** Every folder the app holds a lasting read grant to. */
    fun grantedTrees(context: Context): List<Uri> =
        context.contentResolver.persistedUriPermissions
            .filter { it.isReadPermission && DocumentsContract.isTreeUri(it.uri) }
            .map { it.uri }

    /**
     * The granted folder `document` sits directly in, for the external
     * storage provider, whose ids are paths; else none. Only a folder's
     * own images are read where they are.
     */
    fun coveringTree(document: Uri, trees: List<Uri>): Uri? {
        if (document.authority != FileSource.EXTERNAL_STORAGE) return null
        val id = id(document) ?: return null
        val parent = parentId(id) ?: return null
        return trees.firstOrNull { tree ->
            tree.authority == FileSource.EXTERNAL_STORAGE && DocumentsContract.getTreeDocumentId(tree) == parent
        }
    }

    /** The folder holding `document`, as a document URI the folder picker can open at. */
    fun parent(document: Uri): Uri? {
        if (document.authority != FileSource.EXTERNAL_STORAGE) return null
        val parent = id(document)?.let(::parentId) ?: return null
        return DocumentsContract.buildDocumentUri(FileSource.EXTERNAL_STORAGE, parent)
    }

    /** The last name in a document's id (`primary:DCIM/Bee` → `Bee`), the folder's as the user sees it. */
    fun folderName(document: Uri): String {
        val id = id(document) ?: return ""
        return id.substringAfterLast('/', id.substringAfter(':'))
    }

    /**
     * Whether two trees are one, or one holds the other: by id for the
     * external storage provider, whose ids are paths; else only the same.
     */
    fun related(a: Uri, b: Uri): Boolean {
        if (a == b) return true
        if (a.authority != b.authority) return false
        val x = id(a) ?: return false
        val y = id(b) ?: return false
        if (x == y) return true
        if (a.authority != FileSource.EXTERNAL_STORAGE) return false
        fun inside(id: String, top: String) = if (top.endsWith(':')) id.startsWith(top) else id.startsWith("$top/")
        return inside(x, y) || inside(y, x)
    }

    /** `primary:DCIM/Bee/IMG.CR2` → `primary:DCIM/Bee`; `primary:IMG.CR2` → `primary:`. */
    private fun parentId(id: String): String? {
        val slash = id.lastIndexOf('/')
        if (slash >= 0) return id.substring(0, slash)
        val colon = id.indexOf(':')
        return if (colon >= 0) id.substring(0, colon + 1) else null
    }
}
