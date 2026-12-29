package io.github.goropai.chytanka.core.update

import io.github.goropai.chytanka.core.translate.await
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.Request

data class Release(val version: String, val notes: String, val apkUrl: String, val size: Long, val sha256: String?)

/** Оновлення з GitHub Releases. */
class Updates(private val http: OkHttpClient, private val repo: String, private val api: String = "https://api.github.com") {
    suspend fun latest(): Release? {
        val (code, text) = http.await(Request.Builder().url("$api/repos/$repo/releases/latest").header("Accept", "application/vnd.github+json").build())
        if (code == 404) return null
        if (code != 200) throw java.io.IOException("GitHub: HTTP $code")
        val o = Json.parseToJsonElement(text).jsonObject
        val apk = o["assets"]?.jsonArray.orEmpty().map { it.jsonObject }.firstOrNull { it["name"]!!.jsonPrimitive.content.endsWith(".apk") } ?: return null
        return Release(
            o["tag_name"]!!.jsonPrimitive.content.removePrefix("v"), o["body"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            apk["browser_download_url"]!!.jsonPrimitive.content, apk["size"]?.jsonPrimitive?.longOrNull ?: 0,
            apk["digest"]?.jsonPrimitive?.contentOrNull?.removePrefix("sha256:"),
        )
    }

    companion object {
        fun isNewer(candidate: String, current: String): Boolean {
            fun parts(v: String) = v.removePrefix("v").substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
            val a = parts(candidate); val b = parts(current)
            for (i in 0 until maxOf(a.size, b.size)) { val d = a.getOrElse(i) { 0 } - b.getOrElse(i) { 0 }; if (d != 0) return d > 0 }
            return false
        }
    }
}
