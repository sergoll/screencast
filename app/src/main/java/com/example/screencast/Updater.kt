package com.example.screencast

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Обновление из приложения.
 * Адрес обновлений: либо GitHub  https://api.github.com/repos/ЛОГИН/РЕПО/releases/latest
 * (берётся тег релиза и первый .apk из файлов релиза), либо свой JSON:
 * {"versionName":"1.2","apkUrl":"https://.../ScreenCast.apk","notes":"Что нового"}
 */
object Updater {
    /** Можно прописать адрес по умолчанию, чтобы не вводить его в приложении. */
    const val DEFAULT_URL = ""

    data class Info(val versionName: String, val apkUrl: String, val notes: String)

    fun fetchInfo(url: String): Info? {
        val text = open(url, "application/vnd.github+json, application/json").inputStream
            .bufferedReader().use { it.readText() }
        val j = JSONObject(text)
        if (j.has("assets")) {                       // GitHub Releases
            val assets = j.getJSONArray("assets")
            for (i in 0 until assets.length()) {
                val a = assets.getJSONObject(i)
                if (a.optString("name").endsWith(".apk", ignoreCase = true)) {
                    return Info(j.optString("tag_name"), a.getString("browser_download_url"), j.optString("body"))
                }
            }
            return null
        }
        return Info(j.getString("versionName"), j.getString("apkUrl"), j.optString("notes"))
    }

    fun isNewer(remote: String, local: String): Boolean {
        val r = parts(remote)
        val l = parts(local)
        for (i in 0 until maxOf(r.size, l.size)) {
            val a = r.getOrElse(i) { 0 }
            val b = l.getOrElse(i) { 0 }
            if (a != b) return a > b
        }
        return false
    }

    private fun parts(v: String): List<Int> =
        v.trim().trimStart('v', 'V').split('.', '-', '_').map { it.filter(Char::isDigit).toIntOrNull() ?: 0 }

    fun download(url: String, dest: File, onProgress: (Int) -> Unit) {
        val c = open(url, "*/*")
        val total = c.contentLengthLong
        c.inputStream.use { inp ->
            dest.outputStream().use { out ->
                val buf = ByteArray(64 * 1024)
                var done = 0L
                var last = -1
                while (true) {
                    val n = inp.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    done += n
                    if (total > 0) {
                        val p = (done * 100 / total).toInt()
                        if (p != last) { last = p; onProgress(p) }
                    }
                }
            }
        }
    }

    /** Установка через PackageInstaller: система сама проверит подпись и покажет окно подтверждения. */
    fun install(context: Context, apk: File) {
        val pi = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        val id = pi.createSession(params)
        pi.openSession(id).use { s ->
            apk.inputStream().use { inp ->
                s.openWrite("update", 0, apk.length()).use { out ->
                    inp.copyTo(out)
                    s.fsync(out)
                }
            }
            val intent = Intent(context, InstallReceiver::class.java)
            val pending = PendingIntent.getBroadcast(
                context, id, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            )
            s.commit(pending.intentSender)
        }
    }

    private fun open(url: String, accept: String): HttpURLConnection {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15000
        c.readTimeout = 30000
        c.instanceFollowRedirects = true
        c.setRequestProperty("User-Agent", "ScreenCast-Updater")
        c.setRequestProperty("Accept", accept)
        if (c.responseCode !in 200..299) throw IOException("HTTP " + c.responseCode)
        return c
    }
}
