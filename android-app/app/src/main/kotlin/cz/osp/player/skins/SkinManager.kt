package cz.osp.player.skins

import android.content.Context
import android.net.Uri
import cz.osp.player.core.NativeCore
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Skin odmítnutý validátorem; [code] je stabilní kód z docs/SKINS.md. */
class SkinRejected(val code: String, message: String, val file: String? = null, val line: Int? = null) :
    Exception(
        when {
            file != null && line != null -> "$file, řádek $line: $message"
            file != null -> "$file: $message"
            else -> message
        },
    ) {
    companion object {
        /** Z JSON odpovědi validátoru (`{"ok":false,"code",…,"file","line"}`). */
        fun from(r: JSONObject) = SkinRejected(
            r.optString("code"),
            r.optString("message"),
            r.optString("file").takeIf { !r.isNull("file") && it.isNotEmpty() },
            if (r.has("line") && !r.isNull("line")) r.optInt("line") else null,
        )
    }
}

data class SkinEntry(
    val id: String,
    val name: String,
    val builtin: Boolean,
    /** Cesta ke style.css ve WebView. */
    val href: String,
    val version: String = "",
    val author: String? = null,
    val description: String? = null,
    /** Cesta k náhledu ve WebView, je-li ve skinu. */
    val previewHref: String? = null,
    /** Barvy widgetu ze skin.json (background, foreground, accent), jsou-li. */
    val widget: Map<String, String>? = null,
) {
    fun toJson(active: Boolean): JSONObject = JSONObject()
        .put("id", id).put("name", name).put("builtin", builtin).put("version", version)
        .put("author", author ?: JSONObject.NULL).put("description", description ?: JSONObject.NULL)
        .put("preview", previewHref ?: JSONObject.NULL).put("active", active)
}

/**
 * Vestavěné skiny leží v assets (`/assets/skins/<id>/`), importované v interním úložišti
 * (`files/skins/<id>/`, ve WebView pod `/userskins/<id>/`). Validaci dělá Rust
 * (`player-core/src/skin.rs`) – stejný kontrakt jako nástroj `skin-check`.
 * Aktivní skin se uloží teprve poté, co ho stránka úspěšně načetla ([confirmApplied]).
 */
class SkinManager(context: Context) {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("skins", Context.MODE_PRIVATE)
    val userSkinsDir: File = File(app.filesDir, "skins").apply { mkdirs() }

    val builtins: List<SkinEntry> = BUILTIN_IDS.mapNotNull { id ->
        val json = runCatching { app.assets.open("skins/$id/skin.json").use { String(it.readBytes()) } }.getOrNull()
            ?: return@mapNotNull null
        val r = JSONObject(NativeCore.nativeSkinManifest(json, true))
        if (!r.optBoolean("ok")) return@mapNotNull null
        val preview = PREVIEWS.firstOrNull { p -> runCatching { app.assets.open("skins/$id/$p").close() }.isSuccess }
        entryFrom(r.getJSONObject("manifest"), true, "/assets/skins/$id/style.css", preview?.let { "/assets/skins/$id/$it" })
    }
    val defaultSkin get() = builtins.first()

    private fun entryFrom(m: JSONObject, builtin: Boolean, href: String, preview: String?) = SkinEntry(
        id = m.getString("id"),
        name = m.getString("name"),
        builtin = builtin,
        href = href,
        version = m.optString("version"),
        author = m.optString("author").takeIf { !m.isNull("author") && it.isNotEmpty() },
        description = m.optString("description").takeIf { !m.isNull("description") && it.isNotEmpty() },
        previewHref = preview,
        widget = m.optJSONObject("widget")?.let { w -> w.keys().asSequence().associateWith { w.getString(it) } },
    )

    fun list(): List<SkinEntry> = builtins + installed()

    fun installed(): List<SkinEntry> =
        userSkinsDir.listFiles { f -> f.isDirectory && !f.name.startsWith(".") }
            .orEmpty()
            .mapNotNull { dir ->
                val json = runCatching { File(dir, "skin.json").readText() }.getOrNull() ?: return@mapNotNull null
                val r = JSONObject(NativeCore.nativeSkinManifest(json, false))
                if (!r.optBoolean("ok")) return@mapNotNull null
                val m = r.getJSONObject("manifest")
                if (m.getString("id") != dir.name) return@mapNotNull null
                val stamp = File(dir, "style.css").lastModified()
                val preview = PREVIEWS.firstOrNull { File(dir, it).isFile }
                entryFrom(m, false, "/userskins/${dir.name}/style.css?v=$stamp", preview?.let { "/userskins/${dir.name}/$it?v=$stamp" })
            }
            .sortedBy { it.name.lowercase() }

    fun find(id: String): SkinEntry? = list().firstOrNull { it.id == id }

    /** Skin, který se má zobrazit (uložená volba, jinak výchozí). */
    fun active(): SkinEntry = prefs.getString("active", null)?.let(::find) ?: defaultSkin

    fun confirmApplied(id: String) {
        if (find(id) != null) prefs.edit().putString("active", id).apply()
    }

    fun resetToDefault(): SkinEntry {
        prefs.edit().putString("active", defaultSkin.id).apply()
        return defaultSkin
    }

    /**
     * Importuje ZIP: Rust ho ověří a rozbalí do dočasné složky; funkční starou verzi stejného
     * skinu nahradí až po úspěchu (při chybě zůstane původní verze beze změny).
     */
    fun import(uri: Uri): SkinEntry {
        val bytes = app.contentResolver.openInputStream(uri)?.use { readLimited(it, MAX_ZIP_BYTES) }
            ?: throw SkinRejected("not-found", "soubor nelze otevřít")
        val tmp = File(userSkinsDir, ".tmp-" + UUID.randomUUID())
        try {
            val r = JSONObject(NativeCore.nativeSkinInstall(bytes, tmp.absolutePath))
            if (!r.optBoolean("ok")) {
                throw SkinRejected.from(r)
            }
            val id = r.getJSONObject("manifest").getString("id")
            val target = File(userSkinsDir, id)
            val backup = File(userSkinsDir, ".old-$id")
            backup.deleteRecursively()
            if (target.exists() && !target.renameTo(backup)) throw SkinRejected("io", "starou verzi skinu nelze nahradit")
            if (!tmp.renameTo(target)) {
                backup.renameTo(target)
                throw SkinRejected("io", "skin nelze uložit")
            }
            backup.deleteRecursively()
            return find(id) ?: throw SkinRejected("io", "skin se po uložení nepodařilo načíst")
        } finally {
            tmp.deleteRecursively()
        }
    }

    /** Smaže importovaný skin. Byl-li aktivní, vrátí výchozí. Vestavěné smazat nejde. */
    fun delete(id: String): Boolean {
        if (builtins.any { it.id == id }) return false
        val dir = File(userSkinsDir, id)
        if (!dir.canonicalPath.startsWith(userSkinsDir.canonicalPath + File.separator)) return false
        val wasActive = prefs.getString("active", null) == id
        val ok = dir.deleteRecursively()
        if (wasActive) resetToDefault()
        return ok
    }

    // ------------------------------------------------------------ vývojový náhled
    // Jen debug build: `osp-skin device` zapíše přes `adb run-as` do files/devskin-in/ skin.zip
    // a status.json a pošle broadcast vývojovému přijímači (existuje jen v src/debug).
    // Skin se znovu ověří tady stejným validátorem a rozbalí do files/devskin/<čas>/.
    // Nikdy se neuloží jako aktivní skin – po restartu aplikace platí normální volba.

    val devInDir: File = File(app.filesDir, "devskin-in")
    val devDir: File = File(app.filesDir, "devskin")

    fun loadDevSkin(): SkinEntry {
        val status = JSONObject(File(devInDir, "status.json").readText())
        if (!status.optBoolean("ok")) throw SkinRejected.from(status)
        val bytes = File(devInDir, "skin.zip").readBytes()
        devDir.mkdirs()
        val stamp = System.currentTimeMillis().toString()
        val target = File(devDir, stamp)
        val r = JSONObject(NativeCore.nativeSkinInstall(bytes, target.absolutePath))
        if (!r.optBoolean("ok")) {
            target.deleteRecursively()
            throw SkinRejected.from(r)
        }
        // Předchozí verzi nechat (stránka ji používá, dokud se nová nenačte), starší smazat.
        devDir.listFiles().orEmpty().sortedByDescending { it.name }.drop(2).forEach { it.deleteRecursively() }
        val m = r.getJSONObject("manifest")
        val preview = PREVIEWS.firstOrNull { File(target, it).isFile }
        return entryFrom(m, false, "/devskin/$stamp/style.css", preview?.let { "/devskin/$stamp/$it" })
            .copy(id = DEV_PREFIX + m.getString("id"))
    }

    /** Zapíše vzorový skin (assets/skins/starter) jako ZIP. */
    fun exportStarter(out: OutputStream) {
        ZipOutputStream(out).use { zip ->
            for (name in app.assets.list("skins/starter").orEmpty().sorted()) {
                zip.putNextEntry(ZipEntry(name))
                app.assets.open("skins/starter/$name").use { it.copyTo(zip) }
                zip.closeEntry()
            }
        }
    }

    private fun readLimited(s: InputStream, max: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = s.read(buf)
            if (n < 0) break
            if (out.size() + n > max) throw SkinRejected("too-large", "archiv je větší než ${max / 1024 / 1024} MB")
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    companion object {
        /** Pořadí = pořadí v nabídce; první je výchozí. */
        val BUILTIN_IDS = listOf("raster", "sleeve", "deck")
        /** Id vývojového náhledu ve stránce; takový skin se nikdy neuloží jako aktivní. */
        const val DEV_PREFIX = "dev:"
        private val PREVIEWS = listOf("preview.png", "preview.jpg", "preview.webp")
        private const val MAX_ZIP_BYTES = 8 * 1024 * 1024
    }
}
