package cz.osp.player.library

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import java.text.Collator
import java.util.Locale

/** Jedna skladba ve frontě. Identifikátorem je URI dokumentu, ne název. */
data class Track(val uri: Uri, val displayName: String, val extension: String) {
    /** Název souboru bez přípony – první fallback názvu skladby. */
    val title: String get() = displayName.substringBeforeLast('.', displayName)
}

/**
 * v0.1: jen soubory přímo ve vybrané složce (bez rekurze), MP3 a FLAC, seřazené podle názvu.
 * Pracuje s `content://` URI ze Storage Access Framework – nikdy je nepřevádí na cesty.
 */
object FolderScanner {
    private val SUPPORTED_EXT = setOf("mp3", "flac")
    private val SUPPORTED_MIME = setOf("audio/mpeg", "audio/mp3", "audio/flac", "audio/x-flac")

    fun scan(context: Context, treeUri: Uri): List<Track> {
        val parentId = DocumentsContract.getTreeDocumentId(treeUri)
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
        )
        val result = ArrayList<Track>()
        context.contentResolver.query(childrenUri, projection, null, null, null)?.use { c ->
            while (c.moveToNext()) {
                val id = c.getString(0) ?: continue
                val name = c.getString(1) ?: continue
                val mime = c.getString(2) ?: ""
                if (mime == DocumentsContract.Document.MIME_TYPE_DIR) continue
                val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
                val extOk = ext in SUPPORTED_EXT
                if (!extOk && mime !in SUPPORTED_MIME) continue
                val hint = if (extOk) ext else if (mime.contains("flac")) "flac" else "mp3"
                result += Track(DocumentsContract.buildDocumentUriUsingTree(treeUri, id), name, hint)
            }
        }
        val collator = Collator.getInstance().apply { strength = Collator.SECONDARY }
        result.sortWith { a, b -> collator.compare(a.displayName, b.displayName) }
        return result
    }
}
