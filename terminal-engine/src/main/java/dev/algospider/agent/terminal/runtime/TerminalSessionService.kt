package dev.algospider.agent.terminal.runtime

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
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import dev.algospider.agent.terminal.R
import dev.algospider.agent.terminal.pty.TerminalSession
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap

class TerminalSessionService : Service() {

    private val sessions = ConcurrentHashMap<String, TerminalSession>()
    private var wakeLock: PowerManager.WakeLock? = null

    @Volatile private var activeMissionCount: Int = 0
    @Volatile private var activeMissionSummary: String? = null
    @Volatile private var lastNotifiedSnapshot: Triple<Int, Int, String?>? = null

    inner class LocalBinder(svc: TerminalSessionService) : Binder() {
        private val ref = WeakReference(svc)

        fun getService(): TerminalSessionService? = ref.get()
    }

    private val binder = LocalBinder(this)

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
        val pm = getSystemService(PowerManager::class.java)
        wakeLock =
            pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "antigravity:AutonomousExecution")?.apply {
                setReferenceCounted(false)
            }
        val notification = buildNotification(activeSessions = 0, runningMissions = 0, summary = null)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    fun trackSession(id: String, session: TerminalSession) {
        sessions[id] = session
        syncWakeLockAndNotification()
    }

    fun untrackSession(id: String) {
        sessions.remove(id)?.finishIfRunning()
        syncWakeLockAndNotification()
    }

    fun updateActiveMissions(count: Int, summary: String? = null) {
        activeMissionCount = count.coerceAtLeast(0)
        activeMissionSummary = summary
        syncWakeLockAndNotification()
    }

    override fun onDestroy() {
        sessions.values.forEach { runCatching { it.finishIfRunning() } }
        sessions.clear()
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        super.onDestroy()
    }

    private fun syncWakeLockAndNotification() {
        val shouldHold = sessions.isNotEmpty() || activeMissionCount > 0
        runCatching {
            val wl = wakeLock
            if (wl != null) {
                if (shouldHold && !wl.isHeld) {
                    // Hold partial wakelock cleanly while autonomous missions or shells execute
                    wl.acquire(4 * 60 * 60 * 1000L)
                } else if (!shouldHold && wl.isHeld) {
                    wl.release()
                }
            }
        }
        val snapshot = Triple(sessions.size, activeMissionCount, activeMissionSummary)
        if (snapshot == lastNotifiedSnapshot) return
        lastNotifiedSnapshot = snapshot
        val mgr = getSystemService(NotificationManager::class.java) ?: return
        mgr.notify(NOTIF_ID, buildNotification(snapshot.first, snapshot.second, snapshot.third))
    }

    private fun ensureChannel() {
        val mgr = getSystemService(NotificationManager::class.java) ?: return
        val channel =
            NotificationChannel(
                CHANNEL_ID,
                "Botix Terminal & Autonomous Agents",
                NotificationManager.IMPORTANCE_LOW,
            )
        mgr.createNotificationChannel(channel)
    }

    private fun buildNotification(activeSessions: Int, runningMissions: Int, summary: String?): Notification {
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
            buildList {
                    if (runningMissions > 0) {
                        add(
                            summary?.takeIf { it.isNotBlank() }
                                ?: "$runningMissions autonomous mission${if (runningMissions > 1) "s" else ""} running"
                        )
                    }
                    if (activeSessions > 0) {
                        add("$activeSessions terminal session${if (activeSessions > 1) "s" else ""} active")
                    }
                }
                .joinToString(" · ")
                .ifEmpty { "Botix runtime ready" }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_terminal_notification)
            .setContentTitle("Botix")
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
