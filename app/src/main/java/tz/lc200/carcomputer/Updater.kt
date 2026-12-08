package tz.lc200.carcomputer

import android.app.Activity
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Checks the GitHub Releases page for a newer build and installs it.
 * Only uses the internet for this; everything else in the app works offline.
 * Android always shows its own "Update this app?" screen, so you confirm each install.
 */
class Updater(private val act: Activity) {
    companion object {
        const val ACTION_STATUS = "tz.lc200.carcomputer.INSTALL_STATUS"
        private const val BASE = "https://github.com/Alihusain7867/lc200-car-computer/releases/download/app-latest/"
    }

    /** Newer version number waiting to be installed, or 0. */
    @Volatile var available = 0
        private set

    private fun currentVersion(): Long {
        val info = act.packageManager.getPackageInfo(act.packageName, 0)
        return if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else {
            @Suppress("DEPRECATION")
            info.versionCode.toLong()
        }
    }

    private fun open(url: String): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000
            readTimeout = 30_000
            instanceFollowRedirects = true
        }

    /** Quietly asks GitHub for the latest version number; calls [onNewer] (on the UI thread) if it is newer. */
    fun check(onNewer: (Int) -> Unit) {
        Thread {
            try {
                val c = open(BASE + "version.txt")
                val v = c.inputStream.bufferedReader().use { it.readText().trim().toInt() }
                if (v > currentVersion()) {
                    available = v
                    act.runOnUiThread { onNewer(v) }
                }
            } catch (_: Exception) {
                // No internet, or GitHub unreachable: try again later.
            }
        }.start()
    }

    /**
     * Downloads the new app and opens Android's own installer screen for it.
     * The first time, Android asks you to allow this app to install updates.
     */
    fun install(onProgress: (String) -> Unit) {
        if (Build.VERSION.SDK_INT >= 26 && !act.packageManager.canRequestPackageInstalls()) {
            onProgress("Allow updates, then tap Install app update again")
            act.startActivity(
                Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, android.net.Uri.parse("package:" + act.packageName))
            )
            return
        }
        Thread {
            try {
                act.runOnUiThread { onProgress("Downloading update…") }
                val file = File(act.cacheDir, "update.apk")
                val tmp = File(act.cacheDir, "update.apk.part")
                open(BASE + "LC200-Car-Computer.apk").inputStream.use { inp -> tmp.outputStream().use { inp.copyTo(it) } }
                if (tmp.length() < 1_000_000) throw Exception("download incomplete")
                if (!tmp.renameTo(file)) throw Exception("can't save the download")
                val uri = androidx.core.content.FileProvider.getUriForFile(act, "tz.lc200.carcomputer.files", file)
                val intent = Intent(Intent.ACTION_VIEW)
                    .setDataAndType(uri, "application/vnd.android.package-archive")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                act.runOnUiThread {
                    onProgress("Tap Update on the next screen")
                    act.startActivity(intent)
                }
            } catch (e: Exception) {
                act.runOnUiThread { onProgress("Update failed, ${e.message}") }
            }
        }.start()
    }
}
