package com.fabrice.spaceskysea.update

import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.net.Uri
import android.os.Build
import android.os.Environment
import androidx.core.content.FileProvider
import java.io.File
import java.security.MessageDigest

object AutoUpdater {

    private const val PREFS = "spaceskysea_update"
    private const val KEY_ID = "download_id"
    private const val KEY_VERSION = "version"
    private const val KEY_SHA = "sha256"

    /** Téléchargement lancé par l'application, seul autorisé à déclencher une installation. */
    data class Pending(val downloadId: Long, val version: String, val sha256: String?)

    /** Downloads the APK via DownloadManager. Returns the download id. */
    fun download(context: Context, url: String, version: String, sha256: String?): Long {
        val dm = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        val request = DownloadManager.Request(Uri.parse(url))
            .setTitle("SpaceSkySea Radar v$version")
            .setDescription("Téléchargement de la mise à jour…")
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationInExternalFilesDir(context, Environment.DIRECTORY_DOWNLOADS, "spaceskysea-radar-v$version.apk")
        val id = dm.enqueue(request)
        // Sans cette mémoire, UpdateReceiver installait n'importe quel
        // téléchargement terminé du package (rapport §4.3).
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putLong(KEY_ID, id)
            .putString(KEY_VERSION, version)
            .putString(KEY_SHA, sha256.orEmpty())
            .apply()
        return id
    }

    /** Téléchargement que l'application a demandé, ou null. */
    fun pending(context: Context): Pending? {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val id = p.getLong(KEY_ID, -1L)
        if (id == -1L) return null
        return Pending(
            downloadId = id,
            version = p.getString(KEY_VERSION, "").orEmpty(),
            sha256 = p.getString(KEY_SHA, "").orEmpty().ifBlank { null },
        )
    }

    fun clearPending(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().apply()
    }

    /**
     * Contrôles avant installation (rapport §4.2) : fichier attendu, dans le
     * dossier de l'app, empreinte SHA-256 publiée par GitHub, package courant
     * et surtout même certificat de signature que l'application installée.
     *
     * @return null si l'APK peut être installé, sinon le motif du refus.
     */
    fun verifyDownloadedApk(context: Context, file: File): String? {
        if (!file.isFile || file.length() == 0L) return "fichier absent"
        if (!file.name.startsWith("spaceskysea-radar-")) return "nom de fichier inattendu"

        val dossier = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)?.canonicalFile
            ?: return "dossier de téléchargement indisponible"
        if (file.canonicalFile.parentFile != dossier) return "chemin hors du dossier de téléchargement"

        pending(context)?.sha256?.let { attendu ->
            if (!sha256(file).equals(attendu, ignoreCase = true)) {
                return "empreinte SHA-256 différente de celle publiée"
            }
        }

        val pm = context.packageManager
        val archive = pm.getPackageArchiveInfo(file.absolutePath, packageFlags())
            ?: return "APK illisible"
        if (archive.packageName != context.packageName) return "APK d'une autre application"

        val signatairesApk = certificats(archive)
        if (signatairesApk.isEmpty()) return "APK non signé"
        val signatairesInstalles = certificats(pm.getPackageInfo(context.packageName, packageFlags()))
        if (signatairesInstalles.isEmpty()) return "signature de l'application illisible"
        if (signatairesApk.intersect(signatairesInstalles).isEmpty()) {
            return "APK signé par une autre clé"
        }
        return null
    }

    /** Installs the downloaded APK (FileProvider + ACTION_VIEW). */
    fun install(context: Context, file: File) {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    @Suppress("DEPRECATION")
    private fun packageFlags(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            PackageManager.GET_SIGNATURES
        }

    @Suppress("DEPRECATION")
    private fun certificats(info: PackageInfo): Set<String> {
        val signatures: Array<Signature>? =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.signingInfo?.apkContentsSigners
            } else {
                info.signatures
            }
        return signatures.orEmpty().map { sha256(it.toByteArray()) }.toSet()
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().toHex()
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).toHex()

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
}
