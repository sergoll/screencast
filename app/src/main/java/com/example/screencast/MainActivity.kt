package com.example.screencast

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.UUID

class MainActivity : Activity() {

    private val REQ_CAPTURE = 100
    private lateinit var qrView: ImageView
    private lateinit var urlView: TextView
    private lateinit var hint: TextView
    private lateinit var startBtn: Button
    private lateinit var stopBtn: Button
    private lateinit var wEdit: EditText
    private lateinit var hEdit: EditText
    private lateinit var fillBox: CheckBox
    private lateinit var resumeBtn: Button
    private lateinit var eventView: TextView
    private lateinit var hideBtn: Button
    private lateinit var a11yStatus: TextView
    private lateinit var netStatus: TextView
    private var ipWarn = false
    private var resuming = false
    private var startedAt = 0L
    private val ui = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() { refreshState(); ui.postDelayed(this, 1000) }
    }
    private lateinit var updEdit: EditText
    private lateinit var updStatus: TextView
    private var pendingUrl = ""
    private var pendingToken = ""
    private val prefs by lazy { getSharedPreferences("cast", MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (16 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(pad, pad * 2, pad, pad)
        }
        root.addView(TextView(this).apply { text = "Трансляция на планшеты"; textSize = 22f; gravity = Gravity.CENTER })
        // Версия и номер сборки: сразу видно, какая версия установлена
        root.addView(TextView(this).apply {
            text = "Версия " + currentVersion() + " (сборка " + currentCode() + ")"
            textSize = 12f; gravity = Gravity.CENTER
        })

        wEdit = EditText(this).apply { inputType = InputType.TYPE_CLASS_NUMBER; setText(prefs.getInt("w", 1340).toString()); minEms = 4; gravity = Gravity.CENTER }
        hEdit = EditText(this).apply { inputType = InputType.TYPE_CLASS_NUMBER; setText(prefs.getInt("h", 800).toString()); minEms = 4; gravity = Gravity.CENTER }
        fillBox = CheckBox(this).apply {
            text = "Заполнять экран планшета (обрезать края горизонтального видео)"
            isChecked = prefs.getBoolean("fill", true)
        }
        val sizeRow = LinearLayout(this).apply {
            gravity = Gravity.CENTER
            addView(TextView(context).apply { text = "Разрешение планшета: " })
            addView(wEdit)
            addView(TextView(context).apply { text = " × " })
            addView(hEdit)
        }

        startBtn = Button(this).apply { text = "Создать сессию и начать трансляцию"; setOnClickListener { onStartClicked() } }
        stopBtn = Button(this).apply { text = "Остановить"; setOnClickListener { onStopClicked() } }
        resumeBtn = Button(this).apply {
            text = "Возобновить трансляцию"; visibility = android.view.View.GONE
            setOnClickListener { onResumeClicked() }
        }
        eventView = TextView(this).apply { textSize = 12f; gravity = Gravity.CENTER; setTextIsSelectable(true) }
        netStatus = TextView(this).apply { textSize = 13f; gravity = Gravity.CENTER }
        val ipBtn = Button(this).apply { text = "Адрес телефона: выбрать вручную…"; setOnClickListener { chooseIp() } }
        qrView = ImageView(this).apply { adjustViewBounds = true }
        urlView = TextView(this).apply { textSize = 14f; gravity = Gravity.CENTER; setTextIsSelectable(true) }
        hint = TextView(this).apply {
            text = "Наведите камеру планшета на QR-код и откройте ссылку в Chrome. " +
                "В окне доступа к экрану выберите «Весь экран»."
            gravity = Gravity.CENTER
        }
        root.addView(sizeRow); root.addView(fillBox); root.addView(startBtn); root.addView(qrView, LinearLayout.LayoutParams(-1, -2))
        root.addView(urlView); root.addView(netStatus); root.addView(ipBtn); root.addView(hint); root.addView(resumeBtn); root.addView(stopBtn); root.addView(eventView)

        hideBtn = Button(this).apply {
            text = "Скрыть экран от планшетов"; visibility = android.view.View.GONE
            setTextColor(Color.rgb(211, 47, 47))
            setOnClickListener {
                CastService.manualHidden = !CastService.manualHidden
                CastService.refreshHidden()
                refreshState()
            }
        }
        a11yStatus = TextView(this).apply { textSize = 12f; gravity = Gravity.CENTER }
        val a11yBtn = Button(this).apply {
            text = "Включить автоскрытие паролей"
            setOnClickListener { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        }
        val appsBtn = Button(this).apply {
            text = "Скрывать при открытии приложений…"
            setOnClickListener { chooseBlockedApps() }
        }
        root.addView(hideBtn); root.addView(a11yStatus); root.addView(a11yBtn); root.addView(appsBtn)

        updEdit = EditText(this).apply {
            hint = "Адрес обновлений (GitHub Releases или JSON)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setText(prefs.getString("upd", Updater.DEFAULT_URL))
            textSize = 12f
        }
        updStatus = TextView(this).apply { text = "Версия " + currentVersion(); gravity = Gravity.CENTER }
        val updBtn = Button(this).apply { text = "Проверить обновления"; setOnClickListener { checkUpdates(true) } }
        root.addView(updEdit, LinearLayout.LayoutParams(-1, -2)); root.addView(updBtn); root.addView(updStatus)
        setContentView(ScrollView(this).apply { addView(root) })

        if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        if (updEdit.text.isNotBlank()) checkUpdates(false)   // тихая проверка при запуске
    }

    override fun onResume() {
        super.onResume()
        tick.run()
    }

    override fun onPause() {
        super.onPause()
        ui.removeCallbacks(tick)
    }

    private fun refreshState() {
        val url = prefs.getString("url", null)
        val grace = SystemClock.elapsedRealtime() - startedAt < 5000
        if (CastService.running && url != null) {
            if (qrView.visibility != android.view.View.VISIBLE) showSession(url)
        } else if (!grace) {
            showIdle()
        }
        // Домашняя сеть: следим за адресом телефона и числом подключённых планшетов
        val ip = ipAddress()
        val sessionUrl = prefs.getString("url", null)
        if (CastService.running && sessionUrl != null && ip != null) {
            val sessionIp = Uri.parse(sessionUrl).host
            if (sessionIp != ip) {
                // Роутер выдал телефону новый адрес: обновляем ссылку и QR
                val newUrl = "http://" + ip + ":" + CastService.PORT + "/?t=" + (prefs.getString("token", "") ?: "")
                prefs.edit().putString("url", newUrl).apply()
                ipWarn = true
                showSession(newUrl)
            }
        }
        netStatus.text = when {
            !CastService.running -> ""
            ip == null -> "Нет Wi-Fi: подключите телефон к домашнему роутеру"
            else -> "Сеть: " + ip + " · планшетов подключено: " + CastService.clientCount() +
                (if (ipWarn) "\nАдрес телефона изменился. Отсканируйте новый QR-код на планшетах." else "") +
                (if (!isPrivate(ip)) "\nАдрес не похож на домашнюю сеть (VPN?). Отключите VPN или выберите адрес вручную." else "")
        }
        resumeBtn.visibility =
            if (CastService.running && CastService.paused) android.view.View.VISIBLE else android.view.View.GONE
        val ev = prefs.getString("event", null)
        eventView.text = if (ev.isNullOrEmpty()) "" else "Последнее событие: " + ev
        hideBtn.visibility = if (CastService.running) android.view.View.VISIBLE else android.view.View.GONE
        hideBtn.text = if (CastService.manualHidden) "Показать экран планшетам" else "Скрыть экран от планшетов"
        a11yStatus.text = if (PrivacyService.connected) "Автоскрытие паролей: включено"
        else "Автоскрытие паролей: выключено. Включите службу «ScreenCast: скрытие паролей» в специальных возможностях."
    }

    @Suppress("DEPRECATION")
    private fun chooseBlockedApps() {
        val launch = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = packageManager.queryIntentActivities(launch, 0)
            .map { it.activityInfo.packageName to it.loadLabel(packageManager).toString() }
            .filter { it.first != packageName }
            .distinctBy { it.first }
            .sortedBy { it.second.lowercase() }
        val saved = prefs.getStringSet("block", emptySet()) ?: emptySet()
        val checked = BooleanArray(apps.size) { apps[it].first in saved }
        AlertDialog.Builder(this)
            .setTitle("Скрывать экран в приложениях")
            .setMultiChoiceItems(apps.map { it.second }.toTypedArray(), checked) { _, i, v -> checked[i] = v }
            .setPositiveButton("Готово") { _, _ ->
                val set = apps.indices.filter { checked[it] }.map { apps[it].first }.toSet()
                prefs.edit().putStringSet("block", set).apply()
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun onResumeClicked() {
        resuming = true
        val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        @Suppress("DEPRECATION")
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE)
    }

    private fun onStartClicked() {
        val ip = ipAddress()
        if (ip == null) {
            Toast.makeText(this, "Телефон не подключён к Wi-Fi. Подключите его к тому же роутеру, что и планшеты (мобильный интернет не подходит).", Toast.LENGTH_LONG).show()
            return
        }
        val w = wEdit.text.toString().toIntOrNull()?.coerceIn(200, 4000) ?: 1340
        val h = hEdit.text.toString().toIntOrNull()?.coerceIn(200, 4000) ?: 800
        prefs.edit().putInt("w", w).putInt("h", h).putBoolean("fill", fillBox.isChecked).apply()
        ipWarn = false
        pendingToken = UUID.randomUUID().toString().replace("-", "").take(10)
        pendingUrl = "http://$ip:${CastService.PORT}/?t=$pendingToken"
        val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        @Suppress("DEPRECATION")
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE)
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val isResume = resuming
        resuming = false
        if (requestCode != REQ_CAPTURE || resultCode != RESULT_OK || data == null) return
        if (!isResume) stopService(Intent(this, CastService::class.java))
        val i = Intent(this, CastService::class.java)
            .putExtra(CastService.EXTRA_CODE, resultCode)
            .putExtra(CastService.EXTRA_DATA, data)
            .putExtra(CastService.EXTRA_TOKEN, if (isResume) (prefs.getString("token", "") ?: "") else pendingToken)
            .putExtra(CastService.EXTRA_W, prefs.getInt("w", 1340))
            .putExtra(CastService.EXTRA_H, prefs.getInt("h", 800))
            .putExtra(CastService.EXTRA_FILL, prefs.getBoolean("fill", true))
        startForegroundService(i)
        startedAt = SystemClock.elapsedRealtime()
        if (!isResume) {
            prefs.edit().putString("url", pendingUrl).putString("token", pendingToken).apply()
            showSession(pendingUrl)
        }
    }

    private fun onStopClicked() {
        stopService(Intent(this, CastService::class.java))
        showIdle()
    }

    private fun showSession(url: String) {
        qrView.setImageBitmap(makeQr(url))
        urlView.text = url
        qrView.visibility = android.view.View.VISIBLE
        urlView.visibility = android.view.View.VISIBLE
        hint.visibility = android.view.View.VISIBLE
        stopBtn.visibility = android.view.View.VISIBLE
        startBtn.text = "Новая сессия"
    }

    private fun showIdle() {
        qrView.visibility = android.view.View.GONE
        urlView.visibility = android.view.View.GONE
        hint.visibility = android.view.View.GONE
        stopBtn.visibility = android.view.View.GONE
        startBtn.text = "Создать сессию и начать трансляцию"
    }

    @Suppress("DEPRECATION")
    private fun currentCode(): Long {
        val pi = packageManager.getPackageInfo(packageName, 0)
        return if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode else pi.versionCode.toLong()
    }

    @Suppress("DEPRECATION")
    private fun currentVersion(): String =
        packageManager.getPackageInfo(packageName, 0).versionName ?: "0"

    private fun checkUpdates(manual: Boolean) {
        val url = updEdit.text.toString().trim()
        if (url.isEmpty()) {
            if (manual) Toast.makeText(this, "Укажите адрес обновлений", Toast.LENGTH_LONG).show()
            return
        }
        prefs.edit().putString("upd", url).apply()
        if (manual) updStatus.text = "Проверка…"
        Thread {
            val info = try { Updater.fetchInfo(url) } catch (e: Exception) { null }
            runOnUiThread {
                if (info == null) {
                    if (manual) updStatus.text = "Не удалось проверить обновления"
                } else if (Updater.isNewer(info.versionName, currentVersion())) {
                    updStatus.text = "Доступна версия " + info.versionName
                    askInstall(info)
                } else if (manual) {
                    updStatus.text = "Установлена последняя версия (" + currentVersion() + ")"
                }
            }
        }.start()
    }

    private fun askInstall(info: Updater.Info) {
        AlertDialog.Builder(this)
            .setTitle("Доступна версия " + info.versionName)
            .setMessage(info.notes.take(500).ifBlank { "Установить обновление?" })
            .setPositiveButton("Обновить") { _, _ -> startUpdate(info) }
            .setNegativeButton("Позже", null)
            .show()
    }

    private fun startUpdate(info: Updater.Info) {
        if (!packageManager.canRequestPackageInstalls()) {
            Toast.makeText(this, "Разрешите установку из этого приложения и нажмите «Обновить» снова", Toast.LENGTH_LONG).show()
            startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + packageName)))
            return
        }
        updStatus.text = "Загрузка…"
        Thread {
            try {
                val f = File(cacheDir, "update.apk")
                Updater.download(info.apkUrl, f) { p -> runOnUiThread { updStatus.text = "Загрузка… " + p + "%" } }
                runOnUiThread {
                    updStatus.text = "Установка…"
                    try { Updater.install(this, f) } catch (e: Exception) { updStatus.text = "Ошибка установки: " + e.message }
                }
            } catch (e: Exception) {
                runOnUiThread { updStatus.text = "Ошибка загрузки: " + e.message }
            }
        }.start()
    }

    private fun makeQr(text: String, size: Int = 700): Bitmap {
        val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size)
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.RGB_565)
        for (x in 0 until size) for (y in 0 until size)
            bmp.setPixel(x, y, if (m.get(x, y)) Color.BLACK else Color.WHITE)
        return bmp
    }

    /** IPv4 телефона в домашней сети: Wi-Fi или кабель. VPN и мобильная сеть не используются. */
    private fun ipAddress(): String? {
        // Адрес, выбранный вручную, если он ещё есть на телефоне
        val o = prefs.getString("ip_override", null)
        if (o != null && allAddresses().any { it.second == o }) return o
        try {
            val cm = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
            @Suppress("DEPRECATION")
            for (n in cm.allNetworks) {
                val caps = cm.getNetworkCapabilities(n) ?: continue
                if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) continue   // VPN пропускаем
                if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                    !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) continue
                val lp = cm.getLinkProperties(n) ?: continue
                val addrs = lp.linkAddresses.map { it.address }.filterIsInstance<Inet4Address>()
                    .filter { !it.isLoopbackAddress && !it.isLinkLocalAddress }
                val a = addrs.firstOrNull { it.isSiteLocalAddress } ?: addrs.firstOrNull()
                if (a != null) return a.hostAddress
            }
        } catch (_: Exception) {}
        return ipFromInterfaces()   // запасной способ (например, при раздаче Wi-Fi с телефона)
    }

    /** Запасной способ: только Wi-Fi, точка доступа и кабель. Мобильная сеть и VPN не подходят. */
    private fun ipFromInterfaces(): String? {
        val ok = Regex("^(wlan|swlan|ap|softap|eth|bridge|wigig)\\d*$")
        for (ni in NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()) {
            if (!ni.isUp || ni.isLoopback || !ok.matches(ni.name)) continue
            for (a in ni.inetAddresses.toList()) {
                if (a is Inet4Address && a.isSiteLocalAddress) return a.hostAddress
            }
        }
        return null
    }

    /** Все IPv4-адреса телефона с именами интерфейсов (для ручного выбора). */
    private fun allAddresses(): List<Pair<String, String>> {
        val res = mutableListOf<Pair<String, String>>()
        for (ni in NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()) {
            if (!ni.isUp || ni.isLoopback) continue
            for (a in ni.inetAddresses.toList()) {
                if (a is Inet4Address && !a.isLinkLocalAddress) res.add(ni.name to a.hostAddress!!)
            }
        }
        return res
    }

    private fun isPrivate(ip: String): Boolean =
        try { java.net.InetAddress.getByName(ip).isSiteLocalAddress } catch (e: Exception) { true }

    private fun chooseIp() {
        val list = allAddresses()
        val labels = mutableListOf("Автоматически (рекомендуется)")
        list.forEach { labels.add(it.first + " — " + it.second) }
        AlertDialog.Builder(this)
            .setTitle("Адрес телефона в сети")
            .setItems(labels.toTypedArray()) { _, i ->
                if (i == 0) prefs.edit().remove("ip_override").apply()
                else prefs.edit().putString("ip_override", list[i - 1].second).apply()
                refreshState()
            }
            .setNegativeButton("Отмена", null)
            .show()
    }
}
