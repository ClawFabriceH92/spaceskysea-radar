package com.fabrice.spaceskysea.update

import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.widget.Toast
import java.io.File

/** Listens for DownloadManager completion and fires the install intent. */
class UpdateReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != DownloadManager.ACTION_DOWNLOAD_COMPLETE) return
        val id = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1L)
        if (id == -1L) return
        // Seul le téléchargement demandé par l'application peut mener à une
        // installation : un téléchargement concurrent ou relancé à la main est
        // ignoré (rapport §4.3).
        val pending = AutoUpdater.pending(context) ?: return
        if (id != pending.downloadId) return

        val dm = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        var status = DownloadManager.STATUS_FAILED
        var file: File? = null
        dm.query(DownloadManager.Query().setFilterById(id)).use { cursor ->
            if (cursor != null && cursor.moveToFirst()) {
                status = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                if (status == DownloadManager.STATUS_SUCCESSFUL) {
                    val uri = cursor.getString(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_LOCAL_URI))
                    file = UriUtils.toFile(uri)
                }
            }
        }
        val apk = file
        val refus = if (status == DownloadManager.STATUS_SUCCESSFUL) {
            if (apk == null) "téléchargement introuvable" else AutoUpdater.verifyDownloadedApk(context, apk)
        } else {
            null
        }
        AutoUpdater.clearPending(context)

        if (status != DownloadManager.STATUS_SUCCESSFUL) return
        // Signature, package, empreinte : rien d'autre n'est installé (§4.2)
        if (apk == null || refus != null) {
            Toast.makeText(context, "Mise à jour refusée : $refus", Toast.LENGTH_LONG).show()
            return
        }
        AutoUpdater.install(context, apk)
    }
}

private object UriUtils {
    fun toFile(uri: String): File? = runCatching {
        File(android.net.Uri.parse(uri).path.orEmpty())
    }.getOrNull()
}
