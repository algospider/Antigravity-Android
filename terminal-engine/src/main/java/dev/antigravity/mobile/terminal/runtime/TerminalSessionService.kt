package dev.antigravity.mobile.terminal.runtime

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import dev.antigravity.mobile.terminal.R
import dev.antigravity.mobile.terminal.pty.TerminalSession
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap

class TerminalSessionService : Service() {

    private val sessions = ConcurrentHashMap<String, TerminalSession>()

    inner class LocalBinder(svc: TerminalSessionService) : Binder() {
        private val ref = WeakReference(svc)

        fun getService(): TerminalSessionService? = ref.get()
    }

    private val binder = LocalBinder(this)

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
        val notification = buildNotification(activeCount = 0)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    fun trackSession(id: String, session: TerminalSession) {
        sessions[id] = session
        updateNotification()
    }

    fun untrackSession(id: String) {
        sessions.remove(id)?.finishIfRunning()
        updateNotification()
    }

    override fun onDestroy() {
        sessions.values.forEach { runCatching { it.finishIfRunning() } }
        sessions.clear()
        super.onDestroy()
    }

    private fun updateNotification() {
        val mgr = getSystemService(NotificationManager::class.java) ?: return
        mgr.notify(NOTIF_ID, buildNotification(sessions.size))
    }

    private fun ensureChannel() {
        val mgr = getSystemService(NotificationManager::class.java) ?: return
        val channel =
            NotificationChannel(CHANNEL_ID, "Antigravity Terminal Sessions", NotificationManager.IMPORTANCE_LOW)
        mgr.createNotificationChannel(channel)
    }

    private fun buildNotification(activeCount: Int): Notification {
        val launchIntent =
            packageManager.getLaunchIntentForPackage(packageName)?.apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            } ?: Intent()
        val pi =
            PendingIntent.getActivity(
                this,
                0,
                launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        val text =
            if (activeCount == 0) {
                "Antigravity runtime idle"
            } else {
                "$activeCount terminal session${if (activeCount > 1) "s" else ""} active"
            }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_terminal_notification)
            .setContentTitle("Antigravity")
            .setContentText(text)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "antigravity_terminal_service"
        private const val NOTIF_ID = 4201
    }
}
