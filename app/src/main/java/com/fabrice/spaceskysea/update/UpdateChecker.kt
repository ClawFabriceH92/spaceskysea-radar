package com.fabrice.spaceskysea.update

import com.fabrice.spaceskysea.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL

/**
 * Checks GitHub Releases for a newer APK. Public repo required for
 * unauthenticated asset downloads.
 */
object UpdateChecker {

    const val REPO = "ClawFabriceH92/spaceskysea-radar"

    data class UpdateInfo(
        val version: String,
        val apkUrl: String,
        val notes: String = "",
        /** Empreinte SHA-256 publiée par GitHub (`digest`), si disponible. */
        val sha256: String? = null,
    )

    /** Returns the newest release with an .apk asset, or null if none / up-to-date. */
    suspend fun checkForUpdate(): UpdateInfo? = withContext(Dispatchers.IO) {
        try {
            val conn = URL("https://api.github.com/repos/$REPO/releases").openConnection() as HttpURLConnection
            conn.connectTimeout = 10_000
            conn.readTimeout = 10_000
            conn.setRequestProperty("Accept", "application/vnd.github+json")
            conn.setRequestProperty("User-Agent", "SpaceSkySeaRadar")
            if (conn.responseCode != 200) return@withContext null
            val body = conn.inputStream.bufferedReader().readText()
            val releases = JSONArray(body)
            for (i in 0 until releases.length()) {
                val release = releases.getJSONObject(i)
                if (release.optBoolean("draft")) continue
                val tag = release.optString("tag_name", "")
                val assets = release.optJSONArray("assets") ?: JSONArray()
                var apkUrl: String? = null
                var apkSha256: String? = null
                for (j in 0 until assets.length()) {
                    val asset = assets.getJSONObject(j)
                    if (asset.optString("name", "").endsWith(".apk")) {
                        apkUrl = asset.optString("browser_download_url")
                        // GitHub publie "sha256:<hex>" ; absent sur les vieilles releases
                        apkSha256 = asset.optString("digest", "")
                            .takeIf { it.startsWith("sha256:", ignoreCase = true) }
                            ?.substringAfter(':')
                            ?.lowercase()
                            ?.ifBlank { null }
                        break
                    }
                }
                if (apkUrl == null) continue
                val version = tag.removePrefix("v")
                if (compareVersions(version, BuildConfig.VERSION_NAME) > 0) {
                    return@withContext UpdateInfo(
                        version = version,
                        apkUrl = apkUrl,
                        notes = release.optString("body", ""),
                        sha256 = apkSha256,
                    )
                }
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    /** 1 if a > b, -1 if a < b, 0 if equal. Segment-by-segment numeric compare. */
    fun compareVersions(a: String, b: String): Int {
        val pa = normaliser(a).split(".").map { it.toIntOrNull() ?: 0 }
        val pb = normaliser(b).split(".").map { it.toIntOrNull() ?: 0 }
        val n = maxOf(pa.size, pb.size)
        for (i in 0 until n) {
            val va = pa.getOrElse(i) { 0 }
            val vb = pb.getOrElse(i) { 0 }
            if (va > vb) return 1
            if (va < vb) return -1
        }
        return 0
    }

    /**
     * Forme comparable d'une version : « v1.3.0 », « 1.3.0-debug » et
     * « 1.3.0 » doivent être égales, sinon un build debug se re-télécharge à
     * chaque lancement (rapport §1.3, §8.4).
     */
    private fun normaliser(version: String): String {
        var v = version.trim()
        if (v.startsWith("v", ignoreCase = true)) v = v.substring(1)
        return v.substringBefore('-').substringBefore('+')
    }
}
