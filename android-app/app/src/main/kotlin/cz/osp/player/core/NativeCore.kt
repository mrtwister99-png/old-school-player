package cz.osp.player.core

import android.os.ParcelFileDescriptor
import java.io.Closeable
import java.io.IOException

/** JNI vstupy do Rust knihovny `liboldschool_core.so` (player-core/src/jni_api.rs). */
object NativeCore {
    init {
        System.loadLibrary("oldschool_core")
    }

    @JvmStatic external fun nativeHello(name: String): String

    /** Vlastnictví [fd] přechází na Rust – i při výjimce ho zavře Rust. */
    @JvmStatic external fun nativeOpen(fd: Int, extension: String): Long

    /** [sampleRate, channels, totalFrames nebo -1]. */
    @JvmStatic external fun nativeInfo(handle: Long): LongArray

    /** Počet zapsaných vzorků; 0 = konec souboru. Chyba = IOException. */
    @JvmStatic external fun nativeRead(handle: Long, out: FloatArray): Int

    @JvmStatic external fun nativeClose(handle: Long)

    // ---- knihovna (player-core/src/library.rs) ----

    /** Otevře/migruje databázi knihovny. */
    @JvmStatic external fun nativeLibOpen(path: String)

    /** Metoda knihovny s JSON argumenty → JSON. Chyba = IOException se srozumitelnou zprávou. */
    @JvmStatic external fun nativeLibCall(method: String, argsJson: String): String

    /** Přečte tagy z [fd] a zapíše skladbu. Vlastnictví fd přechází na Rust. */
    @JvmStatic external fun nativeLibScanFile(fd: Int, argsJson: String): String

    /** Vložený obal z [fd], nebo null. Vlastnictví fd přechází na Rust. */
    @JvmStatic external fun nativeLibCover(fd: Int): ByteArray?
}

/**
 * Jeden otevřený dekodér. Deskriptor patří Rustu od chvíle, kdy se zavolá [open];
 * zavře se přesně jednou – v [close] (nebo v Rustu, pokud otevření selže).
 * Používat jen z jednoho vlákna (přehrávací smyčka).
 */
class NativeDecoder private constructor(private var handle: Long) : Closeable {
    val sampleRate: Int
    val channels: Int
    /** -1 pokud délka není známá. */
    val totalFrames: Long

    init {
        val info = NativeCore.nativeInfo(handle)
        sampleRate = info[0].toInt()
        channels = info[1].toInt()
        totalFrames = info[2]
    }

    /** Vrací počet vzorků (prokládaně), 0 = konec souboru. */
    @Throws(IOException::class)
    fun read(out: FloatArray): Int {
        check(handle != 0L) { "Dekodér je zavřený" }
        return NativeCore.nativeRead(handle, out)
    }

    override fun close() {
        val h = handle
        handle = 0
        if (h != 0L) NativeCore.nativeClose(h)
    }

    companion object {
        /** Převezme deskriptor z [pfd] (detachFd) a předá ho Rustu. */
        @Throws(IOException::class)
        fun open(pfd: ParcelFileDescriptor, extension: String): NativeDecoder {
            val fd = pfd.detachFd()
            return NativeDecoder(NativeCore.nativeOpen(fd, extension))
        }
    }
}
