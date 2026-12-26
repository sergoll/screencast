package com.example.screencast

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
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
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.Display
import java.io.ByteArrayOutputStream
import java.io.IOException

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
        @Volatile var running = false
    }

    private val thread = HandlerThread("cast").apply { start() }
    private val handler = Handler(thread.looper)
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var server: CastServer? = null
    private lateinit var displayManager: DisplayManager

    private var boxW = 1340                // кадр вписывается в прямоугольник boxW x boxH
    private var boxH = 800
    private var fill = true                // горизонтальный экран: обрезаем по пропорциям планшета, без чёрных полей
    private var cropW = 0
    private var cropH = 0
    private var curW = 0
    private var curH = 0
    private var lastSent = 0L
    private var pending = false
    private var bmp: Bitmap? = null
    private val out = ByteArrayOutputStream(256 * 1024)

    override fun onBind(intent: Intent?): IBinder? = null

    @Suppress("DEPRECATION")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) { stopSelf(); return START_NOT_STICKY }
        startAsForeground()

        val code = intent.getIntExtra(EXTRA_CODE, 0)
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33)
            intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        else intent.getParcelableExtra(EXTRA_DATA)
        val token = intent.getStringExtra(EXTRA_TOKEN) ?: ""
        boxW = intent.getIntExtra(EXTRA_W, 1340)
        boxH = intent.getIntExtra(EXTRA_H, 800)
        fill = intent.getBooleanExtra(EXTRA_FILL, true)
        if (data == null) { stopSelf(); return START_NOT_STICKY }

        try {
            val html = assets.open("player.html").bufferedReader().use { it.readText() }
            server = CastServer(PORT, token, html).also { it.start(0, false) }
        } catch (e: IOException) {
            stopSelf(); return START_NOT_STICKY
        }

        displayManager = getSystemService(DISPLAY_SERVICE) as DisplayManager
        val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projection = mpm.getMediaProjection(code, data).also {
            // Обязательно на Android 14+: callback до createVirtualDisplay
            it.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() { stopSelf() }
            }, handler)
        }
        startCapture()
        running = true
        return START_NOT_STICKY
    }

    private fun startAsForeground() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel("cast", "Трансляция", NotificationManager.IMPORTANCE_LOW)
        )
        val n = Notification.Builder(this, "cast")
            .setContentTitle("ScreenCast")
            .setContentText("Идёт трансляция экрана на планшеты")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29)
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        else startForeground(1, n)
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
            // центральная часть кадра с пропорциями планшета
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
        val (w, h, dpi) = computeSize()
        curW = w; curH = h
        val r = newReader(w, h)
        reader = r
        virtualDisplay = projection!!.createVirtualDisplay(
            "cast", w, h, dpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, handler
        )
        displayManager.registerDisplayListener(displayListener, handler)
    }

    /** Поворот экрана: меняем размер того же VirtualDisplay (создавать второй нельзя). */
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(id: Int) {}
        override fun onDisplayRemoved(id: Int) {}
        override fun onDisplayChanged(id: Int) {
            if (id != Display.DEFAULT_DISPLAY) return
            val (w, h, dpi) = computeSize()
            if (w == curW && h == curH) return
            curW = w; curH = h
            val old = reader
            val r = newReader(w, h)
            reader = r
            virtualDisplay?.resize(w, h, dpi)
            virtualDisplay?.surface = r.surface
            old?.close()
        }
    }

    private fun onFrame(r: ImageReader) {
        // Ограничение частоты кадров. Если планшетов нет, обновляем кадр раз в секунду.
        val interval = if (server?.hasClients == true) 1000L / FPS else 1000L
        val wait = interval - (SystemClock.elapsedRealtime() - lastSent)
        if (wait > 0) {
            if (!pending) {
                pending = true
                handler.postDelayed({ pending = false; onFrame(r) }, wait)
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
            server?.broadcast(out.toByteArray())
        } finally {
            img.close()
        }
    }

    override fun onDestroy() {
        running = false
        try { displayManager.unregisterDisplayListener(displayListener) } catch (_: Exception) {}
        virtualDisplay?.release()
        reader?.close()
        projection?.stop()
        server?.stop()
        bmp?.recycle()
        thread.quitSafely()
        super.onDestroy()
    }
}
