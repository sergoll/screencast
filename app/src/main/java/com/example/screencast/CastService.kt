package com.example.screencast

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.Display
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class CastService : Service() {

    companion object {
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        const val EXTRA_TOKEN = "token"
        const val EXTRA_W = "w"            // ширина экрана планшета
        const val EXTRA_H = "h"            // высота экрана планшета
        const val EXTRA_FILL = "fill"      // заполнять экран планшета (обрезка краёв)
        const val PORT = 8080
        private const val FPS = 25
        private const val JPEG_QUALITY = 60
        @Volatile var running = false      // сессия активна (сервер работает)
        @Volatile var paused = false       // захват экрана остановлен системой, ждём возобновления
        const val ACTION_TOGGLE_HIDE = "com.example.screencast.TOGGLE_HIDE"
        @Volatile var autoHidden = false   // пароли / приложения из списка (служба PrivacyService)
        @Volatile var manualHidden = false // кнопка «Скрыть экран»
        @Volatile private var instance: CastService? = null
        fun refreshHidden() { instance?.let { s -> s.handler.post { s.applyHidden() } } }
        fun clientCount(): Int = instance?.server?.clientCount ?: 0
    }

    private val thread = HandlerThread("cast").apply { start() }
    private val handler = Handler(thread.looper)
    private var projection: MediaProjection? = null
    private var projCallback: MediaProjection.Callback? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var server: CastServer? = null
    private lateinit var displayManager: DisplayManager
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private var boxW = 1340                // кадр вписывается в прямоугольник boxW x boxH
    private var boxH = 800
    private var fill = true                // горизонтальный экран: обрезаем по пропорциям планшета
    private var cropW = 0
    private var cropH = 0
    private var curW = 0
    private var curH = 0
    private var lastSent = 0L
    private var pending = false
    private var lastErr = ""
    private var shownHidden = false
    private var awaitFrame = false          // ждём первый кадр после смены размера
    private var bmp: Bitmap? = null
    private val out = ByteArrayOutputStream(256 * 1024)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        autoHidden = false
        manualHidden = false
        // Если приложение упадёт, причина сохранится и будет видна на главном экране.
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try { event("Сбой приложения: " + e.javaClass.simpleName + ": " + e.message) } catch (_: Throwable) {}
            prev?.uncaughtException(t, e)
        }
    }

    @Suppress("DEPRECATION")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) { stopSelf(); return START_NOT_STICKY }
        if (intent.action == ACTION_TOGGLE_HIDE) {      // кнопка в уведомлении
            if (!running) { stopSelf(); return START_NOT_STICKY }
            manualHidden = !manualHidden
            handler.post { applyHidden() }
            return START_NOT_STICKY
        }
        startForegroundCompat(buildNotification())

        val code = intent.getIntExtra(EXTRA_CODE, 0)
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33)
            intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        else intent.getParcelableExtra(EXTRA_DATA)
        val token = intent.getStringExtra(EXTRA_TOKEN) ?: ""
        boxW = intent.getIntExtra(EXTRA_W, 1340)
        boxH = intent.getIntExtra(EXTRA_H, 800)
        fill = intent.getBooleanExtra(EXTRA_FILL, true)
        if (data == null) { stopSelf(); return START_NOT_STICKY }

        // При возобновлении сервер уже работает: планшеты переподключатся сами, адрес и токен те же.
        if (server == null) {
            try {
                val html = assets.open("player.html").bufferedReader().use { it.readText() }
                server = CastServer(PORT, token, html).also { it.start(0, false) }
            } catch (e: IOException) {
                event("Не удалось запустить сервер: " + e.message)
                stopSelf(); return START_NOT_STICKY
            }
        }
        server?.paused = false

        displayManager = getSystemService(DISPLAY_SERVICE) as DisplayManager
        stopCapture()
        try {
            val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val proj = mpm.getMediaProjection(code, data)
            projection = proj
            val cb = object : MediaProjection.Callback() {
                override fun onStop() { handler.post { onProjectionStopped() } }
            }
            projCallback = cb
            proj.registerCallback(cb, handler)   // Android 14+: до createVirtualDisplay
            startCapture()
        } catch (e: Exception) {
            event("Не удалось начать захват экрана: " + e.message)
            stopSelf(); return START_NOT_STICKY
        }
        paused = false
        running = true
        updateNotification()
        acquireLocks()
        event("Трансляция запущена")
        return START_NOT_STICKY
    }

    @Suppress("DEPRECATION")
    private fun buildNotification(): Notification {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel("cast", "Трансляция", NotificationManager.IMPORTANCE_LOW)
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val toggle = PendingIntent.getService(
            this, 1, Intent(this, CastService::class.java).setAction(ACTION_TOGGLE_HIDE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val text = when {
            paused -> "Трансляция приостановлена. Нажмите, чтобы возобновить"
            shownHidden -> "Экран скрыт от планшетов"
            else -> "Идёт трансляция экрана на планшеты"
        }
        return Notification.Builder(this, "cast")
            .setContentTitle("ScreenCast")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentIntent(open)
            .addAction(
                android.R.drawable.ic_menu_view,
                if (shownHidden) "Показать экран" else "Скрыть экран", toggle
            )
            .setOngoing(true)
            .build()
    }

    private fun updateNotification() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(1, buildNotification())
    }

    /** Скрытие экрана: пароли и приложения из списка (автоматически) либо кнопка (вручную). */
    private fun applyHidden() {
        val h = manualHidden || autoHidden
        if (h == shownHidden) return
        shownHidden = h
        if (h) {
            server?.changeHidden(true)
        } else {
            lastSent = 0
            server?.changeHidden(false)
            forceFrame()
        }
        updateNotification()
    }

    /** Новый ImageReader заставляет систему прислать свежий кадр, даже если экран не менялся. */
    private fun forceFrame() {
        try {
            if (virtualDisplay == null) return
            val old = reader
            val r = newReader(curW, curH)
            reader = r
            virtualDisplay?.surface = r.surface
            old?.close()
        } catch (e: Exception) {
            event("Ошибка обновления кадра: " + e.message)
        }
    }

    private fun startForegroundCompat(n: Notification) {
        if (Build.VERSION.SDK_INT >= 29)
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        else startForeground(1, n)
    }

    /** Система остановила захват экрана (звонок, блокировка и т. п.): сервер оставляем, ждём возобновления. */
    private fun onProjectionStopped() {
        if (projection == null) return
        event("Система остановила захват экрана")
        stopCapture()
        paused = true
        server?.paused = true
        server?.broadcastText("paused")
        updateNotification()
    }

    private fun computeSize(): Triple<Int, Int, Int> {
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        displayManager.getDisplay(Display.DEFAULT_DISPLAY).getRealMetrics(dm)
        val pw = dm.widthPixels
        val ph = dm.heightPixels
        val cover = fill && pw >= ph      // заполнение только для горизонтального экрана
        val scale = if (cover)
            minOf(1f, maxOf(boxW.toFloat() / pw, boxH.toFloat() / ph))      // покрыть весь планшет
        else
            minOf(1f, boxW.toFloat() / pw, boxH.toFloat() / ph)             // вписать целиком
        val w = maxOf(2, (pw * scale).toInt() and 1.inv())
        val h = maxOf(2, (ph * scale).toInt() and 1.inv())
        if (cover) {
            cropW = maxOf(2, minOf(w, (h * boxW.toFloat() / boxH).toInt()) and 1.inv())
            cropH = maxOf(2, minOf(h, (w * boxH.toFloat() / boxW).toInt()) and 1.inv())
        } else {
            cropW = w; cropH = h
        }
        return Triple(w, h, dm.densityDpi)
    }

    private fun newReader(w: Int, h: Int): ImageReader =
        ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2).also { r ->
            r.setOnImageAvailableListener({ onFrame(it) }, handler)
        }

    private fun startCapture() {
        pending = false
        val (w, h, dpi) = computeSize()
        curW = w; curH = h
        val r = newReader(w, h)
        reader = r
        virtualDisplay = projection!!.createVirtualDisplay(
            "cast", w, h, dpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, handler
        )
        displayManager.registerDisplayListener(displayListener, handler)
        handler.postDelayed(watchdog, 1000)
    }

    private fun stopCapture() {
        handler.removeCallbacks(watchdog)
        handler.removeCallbacks(reconfigure)
        if (::displayManager.isInitialized) {
            try { displayManager.unregisterDisplayListener(displayListener) } catch (_: Exception) {}
        }
        try { virtualDisplay?.release() } catch (_: Exception) {}
        virtualDisplay = null
        try { reader?.close() } catch (_: Exception) {}
        reader = null
        val p = projection
        val cb = projCallback
        projection = null
        projCallback = null
        if (p != null) {
            try { if (cb != null) p.unregisterCallback(cb) } catch (_: Exception) {}
            try { p.stop() } catch (_: Exception) {}
        }
    }

    private val reconfigure = Runnable { reconfigureIfNeeded() }

    /** Раз в секунду сверяем размер экрана: если событие поворота потерялось, кадр всё равно исправится. */
    private val watchdog = object : Runnable {
        override fun run() {
            if (projection == null) return
            reconfigureIfNeeded()
            handler.postDelayed(this, 1000)
        }
    }

    /** Поворот экрана: события склеиваем (пауза 200 мс), затем меняем размер того же VirtualDisplay. */
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(id: Int) {}
        override fun onDisplayRemoved(id: Int) {}
        override fun onDisplayChanged(id: Int) {
            if (id != Display.DEFAULT_DISPLAY) return
            handler.removeCallbacks(reconfigure)
            handler.postDelayed(reconfigure, 200)
        }
    }

    private fun reconfigureIfNeeded() {
        if (virtualDisplay == null) return
        try {
            val (w, h, dpi) = computeSize()
            if (w == curW && h == curH) return
            curW = w; curH = h
            val old = reader
            val r = newReader(w, h)
            reader = r
            virtualDisplay?.resize(w, h, dpi)
            virtualDisplay?.surface = r.surface
            old?.close()
            pending = false
            lastSent = 0
            awaitFrame = true
            event("Размер кадра: " + w + "×" + h)
            // забираем кадр после поворота; если его нет, просим систему прислать новый
            handler.postDelayed({ reader?.let { onFrame(it) } }, 150)
            handler.postDelayed({ if (awaitFrame) forceFrame() }, 800)
        } catch (e: Exception) {
            event("Ошибка смены размера: " + e.message)
        }
    }

    private fun onFrame(r: ImageReader) {
        if (r !== reader) return            // кадр от старого ImageReader
        // Ограничение частоты кадров. Если планшетов нет, обновляем кадр раз в секунду.
        val interval = if (shownHidden) 500L else if (server?.hasClients == true) 1000L / FPS else 1000L
        val wait = interval - (SystemClock.elapsedRealtime() - lastSent)
        if (wait > 0) {
            if (!pending) {
                pending = true
                handler.postDelayed({ pending = false; reader?.let { onFrame(it) } }, wait)
            }
            return
        }
        val img = try { r.acquireLatestImage() } catch (e: IllegalStateException) { null } ?: return
        try {
            lastSent = SystemClock.elapsedRealtime()
            val p = img.planes[0]
            val bw = p.rowStride / p.pixelStride
            var b = bmp
            if (b == null || b.width != bw || b.height != img.height) {
                b?.recycle()
                b = Bitmap.createBitmap(bw, img.height, Bitmap.Config.ARGB_8888)
                bmp = b
            }
            b!!.copyPixelsFromBuffer(p.buffer)
            val cw = minOf(cropW, img.width)
            val ch = minOf(cropH, img.height)
            val x0 = (img.width - cw) / 2
            val y0 = (img.height - ch) / 2
            val cropped = if (bw != cw || b.height != ch) Bitmap.createBitmap(b, x0, y0, cw, ch) else b
            out.reset()
            cropped.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
            if (cropped !== b) cropped.recycle()
            val bytes = out.toByteArray()
            if (shownHidden) server?.hold(bytes) else server?.broadcast(bytes)
            awaitFrame = false
        } catch (e: Exception) {
            val m = e.javaClass.simpleName + ": " + e.message
            if (m != lastErr) { lastErr = m; event("Ошибка кадра: " + m) }
        } finally {
            img.close()
        }
    }

    // Не даём процессору и Wi-Fi засыпать, когда экран выключается (например, во время разговора).
    @Suppress("DEPRECATION")
    private fun acquireLocks() {
        if (wakeLock == null) {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "screencast:cpu").apply {
                setReferenceCounted(false); acquire()
            }
        }
        if (wifiLock == null) {
            val wm = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
            val mode = if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            else WifiManager.WIFI_MODE_FULL_HIGH_PERF
            wifiLock = wm.createWifiLock(mode, "screencast:wifi").apply {
                setReferenceCounted(false); acquire()
            }
        }
    }

    private fun releaseLocks() {
        try { wakeLock?.release() } catch (_: Exception) {}
        try { wifiLock?.release() } catch (_: Exception) {}
        wakeLock = null
        wifiLock = null
    }

    /** Последнее событие показывается на главном экране приложения (для диагностики). */
    private fun event(msg: String) {
        val t = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        getSharedPreferences("cast", MODE_PRIVATE).edit().putString("event", t + " " + msg).commit()
    }

    override fun onDestroy() {
        running = false
        paused = false
        instance = null
        autoHidden = false
        manualHidden = false
        stopCapture()
        server?.stop()
        server = null
        releaseLocks()
        bmp?.recycle()
        thread.quitSafely()
        super.onDestroy()
    }
}
