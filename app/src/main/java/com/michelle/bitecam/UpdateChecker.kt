package com.michelle.bitecam

import android.app.Activity
import android.app.AlertDialog
import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.widget.Toast
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Checks the GitHub repository for a newer release, then downloads and
 * opens the installer. Every push to GitHub builds a new release automatically.
 */
object UpdateChecker {

    fun check(act: Activity, silent: Boolean) {
        if (!silent) Toast.makeText(act, "Checking for updates…", Toast.LENGTH_SHORT).show()
        Thread {
            try {
                val url = URL("https://api.github.com/repos/${BuildConfig.GITHUB_REPO}/releases/latest")
                val c = url.openConnection() as HttpURLConnection
                c.setRequestProperty("Accept", "application/vnd.github+json")
                c.connectTimeout = 10_000
                c.readTimeout = 10_000
                val code = c.responseCode
                if (code != 200) throw IllegalStateException("HTTP $code")
                val json = JSONObject(c.inputStream.bufferedReader().use { it.readText() })
                c.disconnect()

                val tag = json.optString("tag_name")
                val latest = Regex("(\\d+)$").find(tag)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                var apkUrl: String? = null
                val assets = json.optJSONArray("assets")
                if (assets != null) {
                    for (i in 0 until assets.length()) {
                        val a = assets.getJSONObject(i)
                        if (a.optString("name").endsWith(".apk")) { apkUrl = a.optString("browser_download_url"); break }
                    }
                }
                val page = json.optString("html_url")

                act.runOnUiThread {
                    if (act.isFinishing || act.isDestroyed) return@runOnUiThread
                    if (latest > BuildConfig.VERSION_CODE && apkUrl != null) {
                        AlertDialog.Builder(act, android.R.style.Theme_Material_Dialog_Alert)
                            .setTitle("Update available")
                            .setMessage("BiteCam $tag is ready (you have v${BuildConfig.VERSION_NAME}).\n\nDownload and install it now?")
                            .setPositiveButton("Update") { _, _ -> download(act, apkUrl, tag, page) }
                            .setNegativeButton("Later", null)
                            .show()
                    } else if (!silent) {
                        Toast.makeText(act, "You're up to date (v${BuildConfig.VERSION_NAME})", Toast.LENGTH_LONG).show()
                    }
                }
            } catch (e: Exception) {
                if (!silent) act.runOnUiThread {
                    Toast.makeText(act, "Couldn't check for updates. Check your internet connection.", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    private fun download(act: Activity, apkUrl: String, tag: String, page: String) {
        try {
            val dm = act.getSystemService(DownloadManager::class.java)
            val req = DownloadManager.Request(Uri.parse(apkUrl))
                .setTitle("BiteCam $tag")
                .setMimeType("application/vnd.android.package-archive")
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalFilesDir(act, Environment.DIRECTORY_DOWNLOADS, "BiteCam-$tag.apk")
            val id = dm.enqueue(req)
            Toast.makeText(act, "Downloading update…", Toast.LENGTH_SHORT).show()

            val appCtx = act.applicationContext
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context, intent: Intent) {
                    if (intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1) != id) return
                    try { appCtx.unregisterReceiver(this) } catch (_: Exception) {}
                    val uri = dm.getUriForDownloadedFile(id)
                    if (uri == null) {
                        openPage(appCtx, page); return
                    }
                    val install = Intent(Intent.ACTION_VIEW)
                        .setDataAndType(uri, "application/vnd.android.package-archive")
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                    try { appCtx.startActivity(install) } catch (_: Exception) { openPage(appCtx, page) }
                }
            }
            val filter = IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE)
            if (Build.VERSION.SDK_INT >= 33) appCtx.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            else appCtx.registerReceiver(receiver, filter)
        } catch (e: Exception) {
            openPage(act, page)
        }
    }

    private fun openPage(ctx: Context, page: String) {
        if (page.isEmpty()) return
        try {
            ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(page)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) {}
    }
}
