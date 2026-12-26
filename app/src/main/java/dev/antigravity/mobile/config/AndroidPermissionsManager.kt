package dev.antigravity.mobile.config

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.content.ContextCompat
import dev.antigravity.mobile.workspace.LocalStoragePaths

data class PermissionStatusSnapshot(
    val storageGranted: Boolean,
    val notificationsGranted: Boolean,
    val mediaGranted: Boolean,
    val localNetworkGranted: Boolean,
    val batteryUnrestricted: Boolean,
) {
    val allCriticalGranted: Boolean
        get() = storageGranted && notificationsGranted && localNetworkGranted
}

/**
 * Centralized Android 8–17 permission checker and Settings intent builder for Storage (`MANAGE_EXTERNAL_STORAGE`),
 * Notifications (`POST_NOTIFICATIONS`), Local Network (`ACCESS_LOCAL_NETWORK` on Android 16+), Scoped Media, and
 * Battery Optimization exemption for long-running terminal/server sessions.
 */
object AndroidPermissionsManager {
    private const val PERM_ACCESS_LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK"

    fun inspect(context: Context): PermissionStatusSnapshot {
        val storageGranted = LocalStoragePaths.hasFullStorageAccess(context)

        val notificationsGranted =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                    PackageManager.PERMISSION_GRANTED
            } else {
                true
            }

        val mediaGranted =
            when {
                storageGranted -> true
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> {
                    listOf(
                            Manifest.permission.READ_MEDIA_IMAGES,
                            Manifest.permission.READ_MEDIA_VIDEO,
                            Manifest.permission.READ_MEDIA_AUDIO,
                        )
                        .any { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED } ||
                        (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                            ContextCompat.checkSelfPermission(
                                context,
                                Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED,
                            ) == PackageManager.PERMISSION_GRANTED)
                }
                else -> false
            }

        val localNetworkGranted =
            if (Build.VERSION.SDK_INT >= 36) {
                ContextCompat.checkSelfPermission(context, PERM_ACCESS_LOCAL_NETWORK) ==
                    PackageManager.PERMISSION_GRANTED
            } else {
                true
            }

        val batteryUnrestricted =
            runCatching {
                    val pm = context.getSystemService(PowerManager::class.java)
                    pm?.isIgnoringBatteryOptimizations(context.packageName) ?: true
                }
                .getOrDefault(true)

        return PermissionStatusSnapshot(
            storageGranted = storageGranted,
            notificationsGranted = notificationsGranted,
            mediaGranted = mediaGranted,
            localNetworkGranted = localNetworkGranted,
            batteryUnrestricted = batteryUnrestricted,
        )
    }

    fun missingRuntimePermissionsForPrompt(context: Context): Array<String> {
        val snap = inspect(context)
        val needed = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !snap.notificationsGranted) {
            needed += Manifest.permission.POST_NOTIFICATIONS
        }
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.Q && !snap.storageGranted) {
            needed += Manifest.permission.READ_EXTERNAL_STORAGE
            needed += Manifest.permission.WRITE_EXTERNAL_STORAGE
        }
        if (Build.VERSION.SDK_INT >= 36 && !snap.localNetworkGranted) {
            needed += PERM_ACCESS_LOCAL_NETWORK
        }
        return needed.toTypedArray()
    }

    fun createAllFilesAccessIntent(context: Context): Intent =
        LocalStoragePaths.createManageStorageIntent(context)
            ?: Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))

    fun createBatteryOptimizationIntent(context: Context): Intent {
        val direct =
            Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${context.packageName}"))
        return if (direct.resolveActivity(context.packageManager) != null) {
            direct
        } else {
            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
        }
    }

    fun createNotificationSettingsIntent(context: Context): Intent =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
        }
}
