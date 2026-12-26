package com.example.screencast

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Автоскрытие: пока на экране телефона есть поле ввода пароля или открыто приложение из списка,
 * планшеты получают сообщение «скрыто», кадры не отправляются.
 * Анализ идёт только на телефоне, данные нигде не сохраняются и не передаются.
 */
class PrivacyService : AccessibilityService() {

    companion object {
        @Volatile var connected = false
    }

    private val h = Handler(Looper.getMainLooper())
    private val rescan = Runnable { scan() }
    private var lastScan = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        connected = true
    }

    override fun onUnbind(intent: Intent?): Boolean {
        connected = false
        CastService.autoHidden = false
        CastService.refreshHidden()
        return super.onUnbind(intent)
    }

    override fun onInterrupt() {}

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val urgent = event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            event.eventType == AccessibilityEvent.TYPE_VIEW_FOCUSED
        val now = SystemClock.elapsedRealtime()
        h.removeCallbacks(rescan)
        if (urgent || now - lastScan >= 250) scan()
        else h.postDelayed(rescan, 260)      // последняя проверка после серии событий
    }

    private fun scan() {
        lastScan = SystemClock.elapsedRealtime()
        if (!CastService.running) {
            if (CastService.autoHidden) { CastService.autoHidden = false; CastService.refreshHidden() }
            return
        }
        val sensitive = try { isSensitive() } catch (e: Exception) { CastService.autoHidden }
        if (sensitive != CastService.autoHidden) {
            CastService.autoHidden = sensitive
            CastService.refreshHidden()
        }
    }

    private fun isSensitive(): Boolean {
        val root = rootInActiveWindow ?: return CastService.autoHidden   // переход между окнами: состояние не меняем
        val pkg = root.packageName?.toString() ?: ""
        if (pkg == packageName) return false
        val blocked = getSharedPreferences("cast", MODE_PRIVATE).getStringSet("block", emptySet()) ?: emptySet()
        if (pkg in blocked) return true
        return hasPassword(root, 0)
    }

    private fun hasPassword(n: AccessibilityNodeInfo?, depth: Int): Boolean {
        if (n == null || depth > 40) return false
        if (n.isPassword && n.isVisibleToUser) return true
        for (i in 0 until n.childCount) {
            val c = n.getChild(i) ?: continue
            val r = hasPassword(c, depth + 1)
            @Suppress("DEPRECATION") c.recycle()
            if (r) return true
        }
        return false
    }
}
