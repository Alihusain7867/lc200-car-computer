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

    /** Downloads the new app and hands it to Android's installer. */
    fun install(onProgress: (String) -> Unit) {
        Thread {
            try {
                act.runOnUiThread { onProgress("Downloading update…") }
                val file = File(act.cacheDir, "update.apk")
                open(BASE + "LC200-Car-Computer.apk").inputStream.use { inp -> file.outputStream().use { inp.copyTo(it) } }

                val installer = act.packageManager.packageInstaller
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
                val id = installer.createSession(params)
                installer.openSession(id).use { session ->
                    session.openWrite("app", 0, file.length()).use { out ->
                        file.inputStream().use { it.copyTo(out) }
                        session.fsync(out)
                    }
                    val intent = Intent(ACTION_STATUS).setPackage(act.packageName)
                    val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
                    val pending = PendingIntent.getBroadcast(act, id, intent, flags)
                    session.commit(pending.intentSender)
                }
                act.runOnUiThread { onProgress("Confirm the update on the next screen") }
            } catch (e: Exception) {
                act.runOnUiThread { onProgress("Update failed: ${e.message}") }
            }
        }.start()
    }
}
