package cz.osp.player.library

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.util.Log
import cz.osp.player.core.NativeCore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Jedna skladba ve frontě. Identifikátorem je URI dokumentu (a v knihovně [id]), ne název.
 * Fronta je kopie – změna playlistu ani knihovny ji za běhu nemění.
 */
data class Track(
    val uri: Uri,
    val displayName: String,
    val extension: String,
    val id: Long? = null,
    val tagTitle: String? = null,
    val artist: String? = null,
    val album: String? = null,
    val albumId: Long? = null,
    /** Verze obalu alba (0 = bez obalu). */
    val cover: Int = 0,
    val rgTrackGain: Float? = null,
    val rgTrackPeak: Float? = null,
    val rgAlbumGain: Float? = null,
    val rgAlbumPeak: Float? = null,
    /** Lokální text `.lrc` se stejným jménem ve stejné složce. */
    val lrcUri: Uri? = null,
    val durationMs: Long = -1,
) {
    /** Název z tagu, jinak název souboru bez přípony. */
    val title: String get() = tagTitle ?: displayName.substringBeforeLast('.', displayName)
}

/** Průběh skenu pro UI. */
data class ScanProgress(
    val running: Boolean,
    val rootName: String = "",
    val phase: String = "",
    val found: Int = 0,
    val read: Int = 0,
    val failed: Int = 0,
    val message: String? = null,
)

/**
 * Hudební knihovna. Index (SQLite) a čtení tagů vlastní Rust; Kotlin prochází složky přes
 * Storage Access Framework (jen ty, které uživatel povolil) a předává Rustu otevřené soubory.
 *
 * - Sken běží na vlastním vlákně, jde zrušit a opakovat. Zrušený nebo selhaný sken nic neskryje.
 * - Obal alba: vložený obrázek → cover.jpg (cover.png, folder.jpg) ve složce → typografická karta v UI.
 *   Ukládají se jen náhledy (malý pro řádky, velký pro přehrávač), ne plné obrázky.
 */
class MusicLibrary(context: Context) {
    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val scanExecutor = Executors.newSingleThreadExecutor { Thread(it, "osp-scan") }
    private val cancel = AtomicBoolean(false)
    private val listeners = CopyOnWriteArraySet<(ScanProgress) -> Unit>()
    private val changeListeners = CopyOnWriteArraySet<() -> Unit>()

    val coversDir: File = File(app.filesDir, "covers").apply { mkdirs() }

    @Volatile var progress = ScanProgress(running = false)
        private set

    init {
        NativeCore.nativeLibOpen(File(app.filesDir, "library.db").absolutePath)
    }

    fun addScanListener(l: (ScanProgress) -> Unit) = listeners.add(l)
    fun removeScanListener(l: (ScanProgress) -> Unit) = listeners.remove(l)
    fun addChangeListener(l: () -> Unit) = changeListeners.add(l)
    fun removeChangeListener(l: () -> Unit) = changeListeners.remove(l)

    /** Volání knihovny; vrací JSON text. Na hlavním vlákně nevolat. */
    fun call(method: String, args: JSONObject = JSONObject()): String {
        if (!args.has("now")) args.put("now", System.currentTimeMillis())
        val t0 = SystemClock.elapsedRealtimeNanos()
        val out = NativeCore.nativeLibCall(method, args.toString())
        val ms = (SystemClock.elapsedRealtimeNanos() - t0) / 1_000_000.0
        if (method !in QUIET) Log.i(TAG, String.format(Locale.ROOT, "lib %s %.1f ms, %d B", method, ms, out.length))
        return out
    }

    fun tracksByIds(ids: List<Long>): List<Track> {
        val arr = JSONArray(call("tracks_by_ids", JSONObject().put("ids", JSONArray(ids))))
        return (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            Track(
                uri = Uri.parse(o.getString("uri")),
                displayName = o.getString("fileName"),
                extension = o.getString("ext"),
                id = o.getLong("id"),
                tagTitle = o.getString("title"),
                artist = o.optString("artist").takeIf { o.has("artist") && !o.isNull("artist") },
                album = o.optString("album").takeIf { o.has("album") && !o.isNull("album") },
                albumId = if (o.isNull("albumId")) null else o.getLong("albumId"),
                cover = o.optInt("cover", 0),
                rgTrackGain = o.optFloatOrNull("rgTrackGain"),
                rgTrackPeak = o.optFloatOrNull("rgTrackPeak"),
                rgAlbumGain = o.optFloatOrNull("rgAlbumGain"),
                rgAlbumPeak = o.optFloatOrNull("rgAlbumPeak"),
                lrcUri = if (o.isNull("lrcUri")) null else Uri.parse(o.getString("lrcUri")),
                durationMs = if (o.isNull("durationMs")) -1 else o.getLong("durationMs"),
            )
        }
    }

    private fun JSONObject.optFloatOrNull(key: String): Float? =
        if (!has(key) || isNull(key)) null else getDouble(key).toFloat()

    /** Přečte lokální text (.lrc) a rozparsuje ho v Rustu. Velikost omezena. */
    fun lyrics(uri: Uri): JSONArray {
        val bytes = app.contentResolver.openInputStream(uri)?.use { readLimited(it, MAX_LRC_BYTES) }
            ?: throw IllegalStateException("text nelze přečíst nebo je příliš velký")
        val text = String(bytes, Charsets.UTF_8)
        return JSONArray(call("parse_lrc", JSONObject().put("text", text)))
    }

    // ------------------------------------------------------------ kořenové složky

    /** Přidá složku (uživatel ji vybral v systémovém dialogu) a hned ji proskenuje. */
    fun addRoot(treeUri: Uri) {
        scanExecutor.execute {
            val name = runCatching { displayName(treeUri) }.getOrNull() ?: "Složka"
            runCatching {
                call("root_add", JSONObject().put("uri", treeUri.toString()).put("name", name))
            }.onFailure { publish(ScanProgress(false, message = "Složku nelze přidat: ${it.message}")) }
            notifyChanged()
        }
        scanAll()
    }

    fun removeRoot(id: Long) {
        scanExecutor.execute {
            val roots = JSONArray(call("roots"))
            for (i in 0 until roots.length()) {
                val r = roots.getJSONObject(i)
                if (r.getLong("id") == id) {
                    runCatching {
                        app.contentResolver.releasePersistableUriPermission(
                            Uri.parse(r.getString("uri")), android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                }
            }
            call("root_remove", JSONObject().put("id", id))
            notifyChanged()
        }
    }

    // ---------------------------------------------------------------------- sken

    fun cancelScan() {
        if (progress.running) cancel.set(true)
    }

    /** Naplánuje sken všech složek. Probíhá-li sken, další se zařadí za něj. */
    fun scanAll() {
        scanExecutor.execute {
            cancel.set(false)
            val roots = JSONArray(call("roots"))
            var summary = ""
            for (i in 0 until roots.length()) {
                if (cancel.get()) break
                val r = roots.getJSONObject(i)
                summary = scanRoot(r.getLong("id"), Uri.parse(r.getString("uri")), r.getString("name"))
            }
            if (roots.length() == 0) summary = "Žádná složka – přidej ji tlačítkem Přidat složku."
            if (cancel.get()) summary = "Sken zrušen – knihovna zůstala beze změn ve skrývání souborů."
            publish(ScanProgress(false, message = summary))
            cancel.set(false)
            notifyChanged()
        }
    }

    private class Entry(val docId: String, val name: String, val mime: String, val size: Long, val mtime: Long)

    private fun children(tree: Uri, docId: String): List<Entry>? {
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId)
        val proj = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
                           Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED)
        return app.contentResolver.query(uri, proj, null, null, null)?.use { c ->
            buildList {
                while (c.moveToNext()) {
                    add(Entry(c.getString(0) ?: continue, c.getString(1) ?: continue, c.getString(2) ?: "",
                              if (c.isNull(3)) -1 else c.getLong(3), if (c.isNull(4)) 0 else c.getLong(4)))
                }
            }
        }
    }

    private fun displayName(tree: Uri): String? {
        val doc = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        return app.contentResolver.query(doc, arrayOf(Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }

    /** Projde jednu povolenou složku rekurzivně. Vrací shrnutí pro uživatele. */
    private fun scanRoot(rootId: Long, tree: Uri, rootName: String): String {
        val t0 = SystemClock.elapsedRealtime()
        val granted = app.contentResolver.persistedUriPermissions.any { it.uri == tree && it.isReadPermission }
        val scanId = JSONObject(call("scan_begin", JSONObject().put("rootId", rootId))).getLong("scanId")
        var found = 0
        var read = 0
        var failed = 0
        var completed = false
        // složka (relativní cesta) → id dokumentu; pro hledání cover.jpg
        val folderDocs = HashMap<String, String>()
        val folderCovers = HashMap<String, String>()
        var lastPublish = 0L
        fun report(phase: String, force: Boolean = false) {
            val now = SystemClock.elapsedRealtime()
            if (force || now - lastPublish > 200) {
                lastPublish = now
                publish(ScanProgress(true, rootName, phase, found, read, failed))
            }
        }
        try {
            if (!granted) throw SecurityException("oprávnění ke složce vypršelo – vyber ji znovu")
            val rootDoc = DocumentsContract.getTreeDocumentId(tree)
            val stack = ArrayDeque<Pair<String, String>>() // (docId, relativní cesta)
            stack.addLast(rootDoc to "")
            report("Procházím složky", force = true)
            while (stack.isNotEmpty()) {
                if (cancel.get()) break
                val (docId, path) = stack.removeLast()
                folderDocs[path] = docId
                val kids = children(tree, docId)
                    ?: if (path.isEmpty()) throw IllegalStateException("složku nelze přečíst") else { failed++; continue }
                val lrcByBase = kids.filter { it.name.lowercase(Locale.ROOT).endsWith(".lrc") }
                    .associate { it.name.substring(0, it.name.length - 4).lowercase(Locale.ROOT) to it.docId }
                for (e in kids) {
                    if (cancel.get()) break
                    if (e.name.startsWith(".")) continue
                    if (e.mime == Document.MIME_TYPE_DIR) {
                        if (path.count { it == '/' } < MAX_DEPTH) stack.addLast(e.docId to (if (path.isEmpty()) e.name else "$path/${e.name}"))
                        continue
                    }
                    val lower = e.name.lowercase(Locale.ROOT)
                    if (lower in COVER_NAMES && path !in folderCovers) folderCovers[path] = e.docId
                    val ext = lower.substringAfterLast('.', "")
                    if (ext !in AUDIO_EXT && e.mime !in AUDIO_MIME) continue
                    found++
                    val docUri = DocumentsContract.buildDocumentUriUsingTree(tree, e.docId)
                    val args = JSONObject()
                        .put("uri", docUri.toString()).put("rootId", rootId).put("scanId", scanId)
                        .put("size", e.size).put("mtime", e.mtime).put("folder", path)
                        .put("fileName", e.name).put("ext", if (ext in AUDIO_EXT) ext else if (e.mime.contains("flac")) "flac" else "mp3")
                        .put("now", System.currentTimeMillis())
                    lrcByBase[lower.substringBeforeLast('.')]?.let {
                        args.put("lrcUri", DocumentsContract.buildDocumentUriUsingTree(tree, it).toString())
                    }
                    try {
                        val needs = JSONObject(NativeCore.nativeLibCall("scan_check", args.toString())).getBoolean("needsRead")
                        if (needs) {
                            val pfd = app.contentResolver.openFileDescriptor(docUri, "r") ?: throw IllegalStateException("nelze otevřít")
                            val fd = pfd.use { it.detachFd() }
                            NativeCore.nativeLibScanFile(fd, args.toString())
                            read++
                        }
                    } catch (ex: Exception) {
                        failed++
                        Log.w(TAG, "sken ${e.name}: ${ex.message}")
                    }
                    report("Čtu skladby")
                }
            }
            completed = !cancel.get()
        } catch (ex: Exception) {
            Log.w(TAG, "sken $rootName selhal", ex)
            publish(ScanProgress(false, rootName, message = "Sken složky $rootName selhal: ${ex.message}. Knihovna zůstala beze změny."))
        }
        val fin = JSONObject(call("scan_finish", JSONObject().put("rootId", rootId).put("scanId", scanId).put("completed", completed)))
        notifyChanged()
        if (completed) {
            report("Hledám obaly", force = true)
            processCovers(tree, rootId, folderDocs, folderCovers)
        }
        val secs = (SystemClock.elapsedRealtime() - t0) / 1000.0
        Log.i(TAG, String.format(Locale.ROOT, "sken %s: %d souborů, přečteno %d, chyb %d, skryto %d, %.1f s, dokončen=%b",
            rootName, found, read, failed, fin.optInt("hidden"), secs, completed))
        return if (completed) {
            "Hotovo: $rootName – $found skladeb" + (if (failed > 0) ", $failed nečitelných" else "") +
                (if (fin.optInt("hidden") > 0) ", ${fin.optInt("hidden")} už nenalezeno" else "")
        } else progress.message ?: "Sken nedokončen"
    }

    // ------------------------------------------------------------ nastavení

    private val settingsPrefs = app.getSharedPreferences("library_settings", Context.MODE_PRIVATE)

    /** Limit cache obalů v MB (0 = bez limitu). */
    var coverLimitMb: Int
        get() = settingsPrefs.getInt("coverLimitMb", 0)
        set(v) {
            settingsPrefs.edit().putInt("coverLimitMb", v.coerceIn(0, 4096)).apply()
            scanExecutor.execute { enforceCoverLimit() }
        }

    /** Přeskenovat povolené složky při každém spuštění aplikace (výchozí vypnuto). */
    var scanOnStart: Boolean
        get() = settingsPrefs.getBoolean("scanOnStart", false)
        set(v) = settingsPrefs.edit().putBoolean("scanOnStart", v).apply()

    data class CacheInfo(val bytes: Long, val files: Int)

    fun coverCacheInfo(): CacheInfo {
        val files = coversDir.listFiles().orEmpty().filter { it.isFile }
        return CacheInfo(files.sumOf { it.length() }, files.size)
    }

    /** Smaže všechny náhledy obalů; při dalším skenu se vytvoří znovu. */
    fun clearCoverCache() {
        scanExecutor.execute {
            coversDir.listFiles().orEmpty().forEach { it.delete() }
            call("covers_reset")
            notifyChanged()
        }
    }

    /**
     * Drží cache pod limitem: nejdřív maže nejstarší velké náhledy (přehrávač pak ukáže
     * typografickou kartu), teprve potom malé. Volá se po skenu a po změně limitu.
     */
    private fun enforceCoverLimit() {
        val limit = coverLimitMb.toLong() * 1024 * 1024
        if (limit <= 0) return
        var files = coversDir.listFiles().orEmpty().filter { it.isFile }
        var total = files.sumOf { it.length() }
        if (total <= limit) return
        val order = files.sortedWith(compareBy<File>({ !it.name.endsWith("-l.jpg") }, { it.lastModified() }))
        var removed = 0
        for (f in order) {
            if (total <= limit) break
            total -= f.length()
            if (f.delete()) removed++
        }
        Log.i(TAG, "cache obalů nad limitem ${coverLimitMb} MB – smazáno $removed souborů")
        notifyChanged()
    }

    // ---------------------------------------------------------------------- obaly

    private fun processCovers(tree: Uri, rootId: Long, folderDocs: Map<String, String>, folderCovers: Map<String, String>) {
        val needed = JSONArray(call("covers_needed"))
        for (i in 0 until needed.length()) {
            if (cancel.get()) return
            val n = needed.getJSONObject(i)
            if (n.optLong("rootId", -1) != rootId) continue
            val albumId = n.getLong("albumId")
            var bytes: ByteArray? = null
            if (!n.isNull("embeddedUri")) {
                bytes = runCatching {
                    app.contentResolver.openFileDescriptor(Uri.parse(n.getString("embeddedUri")), "r")?.use { NativeCore.nativeLibCover(it.detachFd()) }
                }.getOrNull()
            }
            if (bytes == null && !n.isNull("folder")) {
                folderCovers[n.getString("folder")]?.let { docId ->
                    bytes = runCatching {
                        app.contentResolver.openInputStream(DocumentsContract.buildDocumentUriUsingTree(tree, docId))?.use { s ->
                            readLimited(s, MAX_COVER_BYTES)
                        }
                    }.getOrNull()
                }
            }
            val ok = bytes?.let { writeThumbs(albumId, it) } ?: false
            call("cover_set", JSONObject().put("albumId", albumId).put("found", ok))
        }
        if (needed.length() > 0) notifyChanged()
        enforceCoverLimit()
    }

    private fun readLimited(s: java.io.InputStream, max: Int): ByteArray? {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = s.read(buf)
            if (n < 0) break
            if (out.size() + n > max) return null
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    /** Vytvoří náhledy; obří obrázky se dekódují zmenšené (inSampleSize), nikdy celé. */
    private fun writeThumbs(albumId: Long, bytes: ByteArray): Boolean = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return false
        for ((suffix, size) in listOf("s" to THUMB_SMALL, "l" to THUMB_LARGE)) {
            var sample = 1
            while (minOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= size) sample *= 2
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
                ?: return false
            val side = minOf(bmp.width, bmp.height)
            val square = Bitmap.createBitmap(bmp, (bmp.width - side) / 2, (bmp.height - side) / 2, side, side)
            val target = if (side > size) Bitmap.createScaledBitmap(square, size, size, true) else square
            val tmp = File(coversDir, "$albumId-$suffix.jpg.tmp")
            tmp.outputStream().use { target.compress(Bitmap.CompressFormat.JPEG, 85, it) }
            tmp.renameTo(File(coversDir, "$albumId-$suffix.jpg"))
            if (target !== square) target.recycle()
            if (square !== bmp) square.recycle()
            bmp.recycle()
        }
        true
    }.getOrElse { Log.w(TAG, "obal alba $albumId", it); false }

    // ------------------------------------------------------------------ události

    private fun publish(p: ScanProgress) {
        progress = p
        main.post { listeners.forEach { it(p) } }
    }

    private fun notifyChanged() {
        main.post { changeListeners.forEach { it() } }
    }

    companion object {
        private const val TAG = "OSP-Library"
        private const val MAX_DEPTH = 24
        private const val THUMB_SMALL = 160
        private const val THUMB_LARGE = 720
        private const val MAX_COVER_BYTES = 20 * 1024 * 1024
        private const val MAX_LRC_BYTES = 512 * 1024
        private val AUDIO_EXT = setOf("mp3", "flac")
        private val AUDIO_MIME = setOf("audio/mpeg", "audio/mp3", "audio/flac", "audio/x-flac")
        private val COVER_NAMES = setOf("cover.jpg", "cover.jpeg", "cover.png", "folder.jpg", "folder.png")
        private val QUIET = setOf("scan_check")
    }
}
