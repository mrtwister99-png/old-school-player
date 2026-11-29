package cz.osp.player.skins

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class SkinZipTest {
    private val manifest = """{"id":"amber","name":"Amber","author":"Test","version":"1.0"}"""
    private val css = ".display { color: #ffb000; content: \"x\"; background: url(img/bg.png); }"

    private fun zip(vararg entries: Pair<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z ->
            for ((name, bytes) in entries) {
                z.putNextEntry(ZipEntry(name))
                z.write(bytes)
                z.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun valid(prefix: String = "") = arrayOf(
        "${prefix}skin.json" to manifest.toByteArray(),
        "${prefix}style.css" to css.toByteArray(),
        "${prefix}img/bg.png" to byteArrayOf(1, 2, 3),
    )

    private fun read(bytes: ByteArray) = SkinZip.read(ByteArrayInputStream(bytes))

    private fun assertRejected(bytes: ByteArray, fragment: String) {
        try {
            read(bytes)
            fail("mělo být odmítnuto: $fragment")
        } catch (e: SkinRejected) {
            assertTrue("„${e.message}“ neobsahuje „$fragment“", e.message!!.contains(fragment))
        }
    }

    @Test fun acceptsValidSkin() {
        val (m, files) = read(zip(*valid()))
        assertEquals("amber", m.id)
        assertEquals(setOf("skin.json", "style.css", "img/bg.png"), files.keys)
    }

    @Test fun stripsSingleTopFolder() {
        val (_, files) = read(zip(*valid("amber/")))
        assertTrue("skin.json" in files)
    }

    @Test fun rejectsZipSlip() = assertRejected(zip(*valid(), "../evil.css" to byteArrayOf(1)), "Nepovolená cesta")

    @Test fun rejectsAbsolutePath() = assertRejected(zip(*valid(), "/etc/x.css" to byteArrayOf(1)), "Nepovolená cesta")

    @Test fun rejectsBackslash() = assertRejected(zip(*valid(), "a\\b.css" to byteArrayOf(1)), "Nepovolená cesta")

    @Test fun rejectsJavaScript() = assertRejected(zip(*valid(), "evil.js" to "alert(1)".toByteArray()), "nepovolený typ")

    @Test fun rejectsHtmlAndSvg() {
        assertRejected(zip(*valid(), "x.html" to byteArrayOf(1)), "nepovolený typ")
        assertRejected(zip(*valid(), "x.svg" to byteArrayOf(1)), "nepovolený typ")
    }

    @Test fun rejectsTooManyFiles() {
        val many = (0..SkinZip.MAX_ENTRIES).map { "f$it.txt" to byteArrayOf(1) }.toTypedArray()
        assertRejected(zip(*valid(), *many), "příliš mnoho")
    }

    @Test fun rejectsTooLargeFile() {
        val big = ByteArray((SkinZip.MAX_FILE_BYTES + 1).toInt()) // nuly se zkomprimují na pár kB
        assertRejected(zip(*valid(), "big.png" to big), "větší než")
    }

    @Test fun rejectsMissingCss() = assertRejected(zip("skin.json" to manifest.toByteArray()), "chybí style.css")

    @Test fun rejectsMissingManifest() = assertRejected(zip("style.css" to css.toByteArray()), "chybí skin.json")

    @Test fun rejectsInvalidManifest() {
        assertRejected(zip("skin.json" to "{nope".toByteArray(), "style.css" to "a{}".toByteArray()), "platný JSON")
        assertRejected(zip("skin.json" to """{"id":"Bad Id","name":"x"}""".toByteArray(), "style.css" to "a{}".toByteArray()), "„id“")
        assertRejected(zip("skin.json" to """{"id":"raster","name":"x"}""".toByteArray(), "style.css" to "a{}".toByteArray()), "vyhrazené")
    }

    @Test fun rejectsNotAZip() = assertRejected("ahoj".toByteArray(), "")

    @Test fun cssRules() {
        val files = setOf("img/bg.png")
        fun bad(c: String, frag: String) = try {
            SkinZip.checkCss(c, files); fail("mělo selhat: $c")
        } catch (e: SkinRejected) {
            assertTrue(e.message, e.message!!.contains(frag))
        }
        bad("@import url(other.css);", "@import")
        bad("a{background:url(https://evil.example/x.png)}", "")
        bad("a{background:url(//evil.example/x.png)}", "externí")
        bad("a{background:image-set(\"http://evil.example/x.png\" 1x)}", "schématem")
        bad("a{background:url(../x.png)}", "mimo skin")
        bad("a{background:url(missing.png)}", "chybí")
        bad("a{width:expression(alert(1))}", "expression(")
        // povoleno: komentáře s URL, content:, data obrázky, relativní odkazy
        SkinZip.checkCss("/* https://example.com */ a::before{content:\"▶\"} b{background:url('img/bg.png')} c{background:url(data:image/png;base64,AA==)}", files)
    }

    @Test fun writeToKeepsFilesInside() {
        val dir = Files.createTempDirectory("skin").toFile()
        val target = File(dir, "amber")
        val (_, files) = read(zip(*valid()))
        SkinZip.writeTo(target, files)
        assertTrue(File(target, "img/bg.png").isFile)
        dir.deleteRecursively()
    }
}
