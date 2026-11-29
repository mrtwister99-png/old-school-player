package cz.osp.player.playback

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

enum class RepeatMode { OFF, ALL, ONE }

enum class ReplayGainMode { OFF, TRACK, ALBUM }

/**
 * Nastavení zvuku. Patří přehrávači, ne skinu – skin zvuk měnit nemůže.
 * Výchozí: crossfade vypnutý, ReplayGain vypnutý, EQ vypnutý.
 */
data class AudioSettings(
    /** 0 = vypnuto, jinak 1 000–10 000 ms. */
    val crossfadeMs: Int = 0,
    val replayGain: ReplayGainMode = ReplayGainMode.OFF,
    /** Předzesílení ReplayGain (dB), typicky 0. */
    val replayGainPreampDb: Float = 0f,
    val eqEnabled: Boolean = false,
    val eqPreset: String = "flat",
    val eqPreampDb: Float = 0f,
    val eqGainsDb: FloatArray = FloatArray(10),
) {
    fun toJson(): JSONObject = JSONObject()
        .put("crossfadeMs", crossfadeMs)
        .put("replayGain", replayGain.name.lowercase())
        .put("replayGainPreampDb", replayGainPreampDb.toDouble())
        .put("eqEnabled", eqEnabled)
        .put("eqPreset", eqPreset)
        .put("eqPreampDb", eqPreampDb.toDouble())
        .put("eqGainsDb", JSONArray(eqGainsDb.map { it.toDouble() }))
        .put("presets", JSONObject(PRESETS.mapValues { (_, v) -> JSONArray(v.map { it.toDouble() }) }))

    override fun equals(other: Any?) = other is AudioSettings && toJson().toString() == other.toJson().toString()
    override fun hashCode() = toJson().toString().hashCode()

    companion object {
        /** Vlastní presety (dB pro 31 Hz … 16 kHz). */
        val PRESETS: Map<String, FloatArray> = linkedMapOf(
            "flat" to floatArrayOf(0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f),
            "bass" to floatArrayOf(6f, 5f, 4f, 2f, 0f, 0f, 0f, 0f, 0f, 0f),
            "treble" to floatArrayOf(0f, 0f, 0f, 0f, 0f, 0f, 2f, 4f, 5f, 6f),
            "voice" to floatArrayOf(-4f, -3f, -1f, 1f, 3f, 4f, 3f, 1f, 0f, -2f),
            "loudness" to floatArrayOf(5f, 4f, 2f, 0f, -1f, -1f, 0f, 2f, 4f, 5f),
            "warm" to floatArrayOf(3f, 3f, 2f, 1f, 0f, 0f, -1f, -2f, -3f, -3f),
        )

        fun fromJson(o: JSONObject): AudioSettings {
            val gains = FloatArray(10)
            o.optJSONArray("eqGainsDb")?.let { a -> for (i in 0 until minOf(10, a.length())) gains[i] = a.optDouble(i, 0.0).toFloat().coerceIn(-12f, 12f) }
            return AudioSettings(
                crossfadeMs = o.optInt("crossfadeMs", 0).coerceIn(0, 10_000).let { if (it in 1..999) 1000 else it },
                replayGain = runCatching { ReplayGainMode.valueOf(o.optString("replayGain", "off").uppercase()) }.getOrDefault(ReplayGainMode.OFF),
                replayGainPreampDb = o.optDouble("replayGainPreampDb", 0.0).toFloat().coerceIn(-12f, 12f),
                eqEnabled = o.optBoolean("eqEnabled", false),
                eqPreset = o.optString("eqPreset", "flat"),
                eqPreampDb = o.optDouble("eqPreampDb", 0.0).toFloat().coerceIn(-12f, 6f),
                eqGainsDb = gains,
            )
        }

        fun load(context: Context): AudioSettings =
            context.getSharedPreferences("audio", Context.MODE_PRIVATE).getString("settings", null)
                ?.let { runCatching { fromJson(JSONObject(it)) }.getOrNull() } ?: AudioSettings()

        fun save(context: Context, s: AudioSettings) {
            context.getSharedPreferences("audio", Context.MODE_PRIVATE).edit().putString("settings", s.toJson().toString()).apply()
        }
    }
}
