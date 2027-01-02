package io.github.goropai.chytanka.data

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

enum class ReaderTheme(val title: String, val bg: String, val fg: String, val link: String, val dark: Boolean) {
    DAY("День", "#FFFFFF", "#1B1B1B", "#1565C0", false),
    SEPIA("Сепія", "#F4ECD8", "#4A3B28", "#8A5A1E", false),
    GREY("Сіра", "#3A3D40", "#D5D7D9", "#8AB4F8", true),
    NIGHT("Ніч", "#121212", "#EBEBEB", "#8AB4F8", true),
    CONSOLE("Консоль", "#000000", "#4CD964", "#7FE0FF", true),
}

data class Settings(
    val theme: ReaderTheme = ReaderTheme.DAY, val appDark: String = "system",
    val fontSize: Int = 18, val lineHeight: Int = 150, val margin: Int = 20, val font: String = "serif", val justify: Boolean = true, val hyphens: Boolean = true,
    val publisherStyles: Boolean = true, val scroll: Boolean = false, val brightness: Int = -1, val keepScreen: Boolean = true, val volumeKeys: Boolean = true, val orientation: String = "auto",
    val sort: String = "opened", val grid: Boolean = false, val allAudio: Boolean = false, val servicePages: Boolean = false,
    /** Рівень швидкості автопрокрутки: на сторінках PDF текст дрібніший, тож і рівень окремий. */
    val autoText: Int = 12, val autoPdf: Int = 8,
    val ttsSpeed: Float = 1f, val ttsPitch: Float = 1f, val ttsVoices: Map<String, String> = emptyMap(),
    /** geminiFree | geminiPaid | claude */
    val engine: String = "geminiFree", val geminiFreeModel: String = "gemini-helium", val geminiPaidModel: String = "gemini-4-carbon", val geminiFlex: Boolean = true, val geminiThinking: String = "medium", val claudeModel: String = "claude-opus-5-6",
    val offlineFallback: Boolean = true, val target: String = "uk", val review: Boolean = false,
    /** «Співрозмовник». [chatModel] порожня, коли безкоштовні моделі перебираємо автоматично. */
    val chatModel: String = "", val chatLength: String = "normal", val chatGeneral: Boolean = true, val chatInstruction: String = "", val chatExcerpts: Int = 8, /** Групи в історії розмов: time або book. */ val chatGroup: String = "time", /** Власні готові запити. */ val chatPresets: List<String> = emptyList(),
    val autoUpdate: Boolean = true, val skippedVersion: String = "",
)

class Prefs(context: Context) {
    private val p: SharedPreferences = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val secrets: SharedPreferences = context.getSharedPreferences("secrets", Context.MODE_PRIVATE)
    private val state = MutableStateFlow(load())
    val flow: StateFlow<Settings> = state
    val now get() = state.value

    private fun load(): Settings {
        val d = Settings()
        return Settings(
            theme = runCatching { ReaderTheme.valueOf(p.getString("theme", null)!!) }.getOrDefault(d.theme), appDark = p.getString("appDark", d.appDark)!!,
            fontSize = p.getInt("fontSize", d.fontSize), lineHeight = p.getInt("lineHeight", d.lineHeight), margin = p.getInt("margin", d.margin), font = p.getString("font", d.font)!!,
            justify = p.getBoolean("justify", d.justify), hyphens = p.getBoolean("hyphens", d.hyphens), publisherStyles = p.getBoolean("publisherStyles", d.publisherStyles), scroll = p.getBoolean("scroll", d.scroll),
            brightness = p.getInt("brightness", d.brightness), keepScreen = p.getBoolean("keepScreen", d.keepScreen), volumeKeys = p.getBoolean("volumeKeys", d.volumeKeys), orientation = p.getString("orientation", d.orientation)!!,
            sort = p.getString("sort", d.sort)!!, grid = p.getBoolean("grid", d.grid), allAudio = p.getBoolean("allAudio", d.allAudio), servicePages = p.getBoolean("servicePages", d.servicePages), autoText = p.getInt("autoText", d.autoText), autoPdf = p.getInt("autoPdf", d.autoPdf),
            ttsSpeed = p.getFloat("ttsSpeed", d.ttsSpeed), ttsPitch = p.getFloat("ttsPitch", d.ttsPitch),
            ttsVoices = p.getStringSet("ttsVoices", emptySet())!!.filter { '=' in it }.associate { it.substringBefore('=') to it.substringAfter('=') },
            engine = p.getString("engine", d.engine)!!, geminiFreeModel = p.getString("geminiFreeModel", d.geminiFreeModel)!!, geminiPaidModel = p.getString("geminiPaidModel", d.geminiPaidModel)!!, geminiFlex = p.getBoolean("geminiFlex", d.geminiFlex), geminiThinking = p.getString("geminiThinking", d.geminiThinking)!!, claudeModel = p.getString("claudeModel", d.claudeModel)!!,
            offlineFallback = p.getBoolean("offlineFallback", d.offlineFallback), target = p.getString("target", d.target)!!, review = p.getBoolean("review", d.review),
            chatModel = p.getString("chatModel", d.chatModel)!!, chatLength = p.getString("chatLength", d.chatLength)!!, chatGeneral = p.getBoolean("chatGeneral", d.chatGeneral), chatInstruction = p.getString("chatInstruction", d.chatInstruction)!!, chatExcerpts = p.getInt("chatExcerpts", d.chatExcerpts), chatGroup = p.getString("chatGroup", d.chatGroup)!!, chatPresets = runCatching { kotlinx.serialization.json.Json.decodeFromString<List<String>>(p.getString("chatPresets", "[]")!!) }.getOrDefault(emptyList()),
            autoUpdate = p.getBoolean("autoUpdate", d.autoUpdate), skippedVersion = p.getString("skippedVersion", "")!!,
        )
    }

    @Synchronized fun update(change: (Settings) -> Settings) {
        val s = change(state.value); state.value = s
        p.edit().putString("theme", s.theme.name).putString("appDark", s.appDark).putInt("fontSize", s.fontSize).putInt("lineHeight", s.lineHeight).putInt("margin", s.margin).putString("font", s.font)
            .putBoolean("justify", s.justify).putBoolean("hyphens", s.hyphens).putBoolean("publisherStyles", s.publisherStyles).putBoolean("scroll", s.scroll).putInt("brightness", s.brightness).putBoolean("keepScreen", s.keepScreen)
            .putBoolean("volumeKeys", s.volumeKeys).putString("orientation", s.orientation).putString("sort", s.sort).putBoolean("grid", s.grid).putBoolean("allAudio", s.allAudio).putBoolean("servicePages", s.servicePages).putInt("autoText", s.autoText).putInt("autoPdf", s.autoPdf).putFloat("ttsSpeed", s.ttsSpeed).putFloat("ttsPitch", s.ttsPitch)
            .putStringSet("ttsVoices", s.ttsVoices.map { "${it.key}=${it.value}" }.toSet()).putString("engine", s.engine).putString("geminiFreeModel", s.geminiFreeModel).putString("geminiPaidModel", s.geminiPaidModel).putBoolean("geminiFlex", s.geminiFlex).putString("geminiThinking", s.geminiThinking)
            .putString("claudeModel", s.claudeModel).putBoolean("offlineFallback", s.offlineFallback).putString("target", s.target).putBoolean("review", s.review)
            .putString("chatModel", s.chatModel).putString("chatLength", s.chatLength).putBoolean("chatGeneral", s.chatGeneral).putString("chatInstruction", s.chatInstruction).putInt("chatExcerpts", s.chatExcerpts).putString("chatGroup", s.chatGroup).putString("chatPresets", kotlinx.serialization.json.Json.encodeToString(s.chatPresets))
            .putBoolean("autoUpdate", s.autoUpdate).putString("skippedVersion", s.skippedVersion).apply()
    }

    /** Ключі API шифруються ключем з Android Keystore і не потрапляють у резервні копії. */
    fun key(name: String): String = secrets.getString(name, null)?.let { stored ->
        runCatching {
            val raw = Base64.decode(stored, Base64.NO_WRAP)
            val c = Cipher.getInstance(ALGORITHM); c.init(Cipher.DECRYPT_MODE, master(), GCMParameterSpec(128, raw, 0, 12))
            String(c.doFinal(raw, 12, raw.size - 12))
        }.getOrNull()
    }.orEmpty()

    fun setKey(name: String, value: String) {
        if (value.isBlank()) { secrets.edit().remove(name).apply(); return }
        val c = Cipher.getInstance(ALGORITHM); c.init(Cipher.ENCRYPT_MODE, master())
        secrets.edit().putString(name, Base64.encodeToString(c.iv + c.doFinal(value.trim().toByteArray()), Base64.NO_WRAP)).apply()
    }

    private fun master(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT).setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }

    private companion object { const val ALIAS = "chytanka"; const val ALGORITHM = "AES/GCM/NoPadding" }
}
