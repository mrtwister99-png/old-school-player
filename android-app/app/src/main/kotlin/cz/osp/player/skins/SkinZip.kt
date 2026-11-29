package cz.osp.player.skins

import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.Locale
import java.util.zip.ZipException
import java.util.zip.ZipInputStream

/** Manifest skinu (`skin.json`). Formát v0.1 – veřejný formát v1 se ustálí ve fázi 3. */
data class SkinManifest(val id: String, val name: String, val author: String?, val version: String?)

class SkinRejected(message: String) : Exception(message)

/**
 * Bezpečné načtení uživatelského skinu ze ZIPu.
 *
 * Skin je deklarativní balíček: `skin.json`, `style.css`, obrázky a fonty.
 * Odmítá se: JavaScript/HTML/SVG a jiné neznámé soubory, úniky cest (`..`, absolutní cesty,
 * `\`), příliš mnoho souborů, příliš velký rozbalený obsah (počítá se skutečně přečtené,
 * ne údaj z hlavičky), `@import`, externí `url(...)` a jiné aktivní konstrukce v CSS.
 */
object SkinZip {
    const val MAX_ENTRIES = 64
    const val MAX_FILE_BYTES = 2L * 1024 * 1024
    const val MAX_TOTAL_BYTES = 8L * 1024 * 1024
    const val MAX_PATH_DEPTH = 4

    val ALLOWED_EXTENSIONS = setOf(
        "json", "css", "png", "jpg", "jpeg", "webp", "gif", "woff", "woff2", "ttf", "otf", "txt", "md",
    )
    val RESERVED_IDS = setOf("raster", "sleeve", "default")
    private val ID_PATTERN = Regex("^[a-z0-9][a-z0-9-]{1,39}$")

    /** Přečte ZIP do paměti a ověří ho. Vrací manifest a soubory (cesta → obsah). */
    fun read(input: InputStream): Pair<SkinManifest, Map<String, ByteArray>> {
        val raw = LinkedHashMap<String, ByteArray>()
        var total = 0L
        var entries = 0
        try {
            ZipInputStream(input).use { zip ->
                while (true) {
                    val e = zip.nextEntry ?: break
                    entries++
                    if (entries > MAX_ENTRIES * 2) throw SkinRejected("Archiv obsahuje příliš mnoho položek (max. $MAX_ENTRIES souborů)")
                    val name = e.name
                    checkPath(name)
                    if (e.isDirectory) continue
                    if (isJunk(name)) continue
                    if (raw.size >= MAX_ENTRIES) throw SkinRejected("Archiv obsahuje příliš mnoho souborů (max. $MAX_ENTRIES)")
                    val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
                    if (ext !in ALLOWED_EXTENSIONS) {
                        throw SkinRejected("Soubor „$name“ má nepovolený typ (.$ext). Skin smí obsahovat jen CSS, JSON, obrázky a fonty – žádný JavaScript ani HTML.")
                    }
                    val bytes = readLimited(zip, name, MAX_TOTAL_BYTES - total)
                    total += bytes.size
                    if (raw.put(name, bytes) != null) throw SkinRejected("Soubor „$name“ je v archivu dvakrát")
                }
            }
        } catch (e: ZipException) {
            throw SkinRejected("Soubor není platný ZIP (${e.message})")
        } catch (e: IOException) {
            throw SkinRejected("Archiv nelze přečíst (${e.message})")
        }
        if (raw.isEmpty()) throw SkinRejected("Archiv je prázdný nebo to není ZIP")

        val files = stripSingleTopFolder(raw)
        val manifestBytes = files["skin.json"] ?: throw SkinRejected("V archivu chybí skin.json (musí být v kořeni nebo v jediné složce)")
        val css = files["style.css"] ?: throw SkinRejected("V archivu chybí style.css")
        val manifest = parseManifest(manifestBytes)
        checkCss(String(css, Charsets.UTF_8), files.keys)
        return manifest to files
    }

    /** Zapíše ověřený skin do `dir` (adresář nesmí existovat). */
    fun writeTo(dir: File, files: Map<String, ByteArray>) {
        val root = dir.canonicalFile
        for ((path, bytes) in files) {
            val target = File(root, path).canonicalFile
            if (!target.path.startsWith(root.path + File.separator)) throw SkinRejected("Neplatná cesta „$path“")
            target.parentFile?.mkdirs()
            target.writeBytes(bytes)
        }
    }

    private fun isJunk(name: String): Boolean =
        name.startsWith("__MACOSX/") || name.substringAfterLast('/') in setOf(".DS_Store", "Thumbs.db", "desktop.ini")

    internal fun checkPath(name: String) {
        val bad = name.isEmpty() ||
            name.length > 200 ||
            name.startsWith("/") ||
            name.contains('\\') ||
            name.contains(':') ||
            name.any { it.code < 0x20 } ||
            name.split('/').any { it == ".." || it == "." }
        if (bad) throw SkinRejected("Nepovolená cesta v archivu: „$name“")
        if (name.trimEnd('/').count { it == '/' } >= MAX_PATH_DEPTH) {
            throw SkinRejected("Cesta „$name“ je příliš hluboko (max. $MAX_PATH_DEPTH úrovně)")
        }
    }

    private fun readLimited(input: InputStream, name: String, remainingTotal: Long): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var size = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            size += n
            if (size > MAX_FILE_BYTES) throw SkinRejected("Soubor „$name“ je po rozbalení větší než ${MAX_FILE_BYTES / 1024 / 1024} MB")
            if (size > remainingTotal) throw SkinRejected("Rozbalený skin je větší než ${MAX_TOTAL_BYTES / 1024 / 1024} MB")
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    /** Když autor zabalil celou složku, jsou soubory v jediném podadresáři. */
    private fun stripSingleTopFolder(files: Map<String, ByteArray>): Map<String, ByteArray> {
        if ("skin.json" in files) return files
        val tops = files.keys.map { it.substringBefore('/', "") }.toSet()
        if (tops.size != 1 || tops.first().isEmpty()) return files
        val prefix = tops.first() + "/"
        return files.mapKeys { it.key.removePrefix(prefix) }
    }

    internal fun parseManifest(bytes: ByteArray): SkinManifest {
        val json = try {
            JSONObject(String(bytes, Charsets.UTF_8))
        } catch (e: JSONException) {
            throw SkinRejected("skin.json není platný JSON (${e.message})")
        }
        val id = json.optString("id", "")
        if (!ID_PATTERN.matches(id)) {
            throw SkinRejected("skin.json: „id“ musí mít 2–40 znaků a-z, 0-9 nebo pomlčku a začínat písmenem/číslicí")
        }
        if (id in RESERVED_IDS) throw SkinRejected("skin.json: id „$id“ je vyhrazené pro vestavěný skin")
        val name = json.optString("name", "").trim()
        if (name.isEmpty() || name.length > 60) throw SkinRejected("skin.json: „name“ je povinný (max. 60 znaků)")
        return SkinManifest(
            id = id,
            name = name,
            author = json.optString("author", "").trim().take(80).ifEmpty { null },
            version = json.optString("version", "").trim().take(20).ifEmpty { null },
        )
    }

    private val COMMENT = Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL)
    private val URL_FN = Regex("url\\(\\s*(['\"]?)(.*?)\\1\\s*\\)", RegexOption.IGNORE_CASE)
    private val DATA_IMAGE = Regex("^data:image/(png|jpeg|gif|webp)[;,]", RegexOption.IGNORE_CASE)

    internal fun checkCss(cssWithComments: String, files: Set<String>) {
        val css = COMMENT.replace(cssWithComments, " ")
        val lower = css.lowercase(Locale.ROOT)
        if ("@import" in lower) throw SkinRejected("style.css: @import není povolen – vše dej do jednoho souboru")
        for (bad in listOf("expression(", "javascript:", "-moz-binding", "behavior:", "vbscript:")) {
            if (bad in lower) throw SkinRejected("style.css: konstrukce „$bad“ není povolena")
        }
        // Pozor: „content:“ je běžná CSS vlastnost, schéma je až „content://“.
        Regex("\\b(https?|ftp|wss?|file|blob|intent):|\\bcontent://").find(lower)?.let {
            throw SkinRejected("style.css: odkaz se schématem „${it.value}“ není povolen – skin nesmí komunikovat se sítí ani číst soubory")
        }
        if (Regex("(^|[^a-z-])src\\(").containsMatchIn(lower)) {
            throw SkinRejected("style.css: funkce src() není povolena – použij url() s relativní cestou")
        }
        for (m in URL_FN.findAll(css)) {
            val ref = m.groupValues[2].trim()
            if (ref.isEmpty() || ref.startsWith("#")) continue
            if (DATA_IMAGE.containsMatchIn(ref)) continue
            if (Regex("^[a-z][a-z0-9+.-]*:", RegexOption.IGNORE_CASE).containsMatchIn(ref) || ref.startsWith("//")) {
                throw SkinRejected("style.css: externí odkaz „${ref.take(60)}“ není povolen – skin nesmí komunikovat se sítí")
            }
            val path = ref.substringBefore('?').substringBefore('#').removePrefix("./")
            if (path.startsWith("/") || path.split('/').any { it == ".." }) {
                throw SkinRejected("style.css: odkaz „$ref“ míří mimo skin")
            }
            if (path !in files) throw SkinRejected("style.css: odkazovaný soubor „$path“ v archivu chybí")
        }
    }
}
