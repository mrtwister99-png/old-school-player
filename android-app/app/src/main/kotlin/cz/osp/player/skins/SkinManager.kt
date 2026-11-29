package cz.osp.player.skins

import android.content.Context
import android.net.Uri
import java.io.File
import java.util.UUID

data class SkinEntry(val id: String, val name: String, val builtin: Boolean, val href: String)

/**
 * Vestavěné skiny leží v assets (`/assets/skins/<id>/`), importované v interním úložišti
 * (`files/skins/<id>/`, ve WebView pod `/userskins/<id>/`). Aktivní skin se uloží teprve
 * poté, co ho stránka úspěšně načetla ([confirmApplied]).
 */
class SkinManager(context: Context) {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("skins", Context.MODE_PRIVATE)
    val userSkinsDir: File = File(app.filesDir, "skins").apply { mkdirs() }

    val builtins = listOf(
        SkinEntry("raster", "Raster", true, "/assets/skins/raster/style.css"),
        SkinEntry("sleeve", "Sleeve", true, "/assets/skins/sleeve/style.css"),
    )
    val defaultSkin get() = builtins.first()

    fun list(): List<SkinEntry> = builtins + installed()

    fun installed(): List<SkinEntry> =
        userSkinsDir.listFiles { f -> f.isDirectory && !f.name.startsWith(".") }
            .orEmpty()
            .mapNotNull { dir ->
                val manifest = runCatching { SkinZip.parseManifest(File(dir, "skin.json").readBytes()) }.getOrNull()
                    ?: return@mapNotNull null
                if (manifest.id != dir.name) return@mapNotNull null
                val stamp = File(dir, "style.css").lastModified()
                SkinEntry(manifest.id, manifest.name, false, "/userskins/${manifest.id}/style.css?v=$stamp")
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
     * Importuje ZIP. Nejdřív vše ověří a rozbalí do dočasné složky; funkční starou verzi
     * stejného skinu nahradí až po úspěchu.
     */
    fun import(uri: Uri): SkinEntry {
        val (manifest, files) = app.contentResolver.openInputStream(uri)?.use { SkinZip.read(it) }
            ?: throw SkinRejected("Soubor nelze otevřít")
        val tmp = File(userSkinsDir, ".tmp-" + UUID.randomUUID())
        val target = File(userSkinsDir, manifest.id)
        val backup = File(userSkinsDir, ".old-" + manifest.id)
        try {
            SkinZip.writeTo(tmp, files)
            backup.deleteRecursively()
            if (target.exists() && !target.renameTo(backup)) throw SkinRejected("Starou verzi skinu nelze nahradit")
            if (!tmp.renameTo(target)) {
                backup.renameTo(target)
                throw SkinRejected("Skin nelze uložit")
            }
            backup.deleteRecursively()
        } finally {
            tmp.deleteRecursively()
        }
        return find(manifest.id) ?: throw SkinRejected("Skin se po uložení nepodařilo načíst")
    }
}
