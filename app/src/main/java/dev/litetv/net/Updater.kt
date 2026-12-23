package dev.litetv.net

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.core.content.FileProvider
import dev.litetv.BuildConfig
import dev.litetv.data.Store
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject
import java.io.File

/** Checks GitHub Releases for a newer APK and installs it. */
object Updater {
    class Release(val version: String, val apkUrl: String, val notes: String)

    private fun parts(v: String) = v.trimStart('v', 'V').split('.', '-').map { it.toIntOrNull() ?: 0 }

    fun isNewer(remote: String, local: String): Boolean {
        val a = parts(remote)
        val b = parts(local)
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    suspend fun latest(): Release? = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder()
                .url("https://api.github.com/repos/${BuildConfig.GITHUB_REPO}/releases/latest")
                .header("Accept", "application/vnd.github+json")
                .build()
            Http.client.newCall(req).execute().use { r ->
                if (!r.isSuccessful) return@use null
                val o = JSONObject(r.body?.string() ?: return@use null)
                val assets = o.optJSONArray("assets") ?: return@use null
                val apk = (0 until assets.length()).map { assets.getJSONObject(it) }
                    .firstOrNull { it.optString("name").endsWith(".apk") } ?: return@use null
                Release(o.optString("tag_name"), apk.optString("browser_download_url"), o.optString("body"))
            }
        }.getOrNull()
    }

    /** Silent check (at most every 12 h). Shows a dialog only if an update exists. */
    suspend fun checkInBackground(a: Activity) {
        if (System.currentTimeMillis() - Store.lastUpdateCheck < 12 * 3600_000L) return
        Store.lastUpdateCheck = System.currentTimeMillis()
        val r = latest() ?: return
        if (isNewer(r.version, BuildConfig.VERSION_NAME) && !a.isFinishing) offer(a, r)
    }

    /** Manual check from Settings. */
    suspend fun checkNow(a: Activity) {
        Toast.makeText(a, "Checking for updates…", Toast.LENGTH_SHORT).show()
        val r = latest()
        when {
            r == null -> Toast.makeText(a, "Couldn't reach GitHub", Toast.LENGTH_LONG).show()
            isNewer(r.version, BuildConfig.VERSION_NAME) -> offer(a, r)
            else -> Toast.makeText(a, "You're up to date (${BuildConfig.VERSION_NAME})", Toast.LENGTH_LONG).show()
        }
    }

    private fun offer(a: Activity, r: Release) {
        dev.litetv.ui.GlassAlert.Builder(a)
            .setTitle("Update available: ${r.version}")
            .setMessage("You have ${BuildConfig.VERSION_NAME}." +
                // GitHub's generated notes are often just a link to a list of changes; not worth showing.
                r.notes.lines().filterNot { "Full Changelog" in it }.joinToString("\n").trim().take(600)
                    .let { if (it.isEmpty()) "" else "\n\n$it" })
            .setPositiveButton("Download & install") { _, _ -> download(a, r) }
            .setNegativeButton("Later", null)
            .show()
    }

    private fun download(a: Activity, r: Release) {
        Toast.makeText(a, "Downloading update…", Toast.LENGTH_LONG).show()
        Thread {
            val result = runCatching {
                val dir = a.getExternalFilesDir(null) ?: a.cacheDir
                val file = File(dir, "update.apk")
                Http.client.newCall(Request.Builder().url(r.apkUrl).build()).execute().use { resp ->
                    if (!resp.isSuccessful) error("HTTP ${resp.code}")
                    file.outputStream().use { out -> resp.body!!.byteStream().copyTo(out) }
                }
                file
            }
            a.runOnUiThread {
                result.onSuccess { install(a, it) }
                    .onFailure { Toast.makeText(a, "Download failed: ${it.message}", Toast.LENGTH_LONG).show() }
            }
        }.start()
    }

    private fun install(a: Activity, file: File) {
        if (Build.VERSION.SDK_INT >= 26 && !a.packageManager.canRequestPackageInstalls()) {
            Toast.makeText(a, "Allow LiteTV to install apps, then try again.", Toast.LENGTH_LONG).show()
            runCatching {
                a.startActivity(
                    Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${a.packageName}"))
                )
            }
            return
        }
        val uri = if (Build.VERSION.SDK_INT >= 24)
            FileProvider.getUriForFile(a, "${a.packageName}.files", file)
        else Uri.fromFile(file)
        val i = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { a.startActivity(i) }
            .onFailure { Toast.makeText(a, "No installer found: ${it.message}", Toast.LENGTH_LONG).show() }
    }
}
