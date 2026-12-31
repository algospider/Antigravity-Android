package dev.algospider.agent.config

import android.Manifest
import android.app.Activity
import android.app.ActivityManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.os.StatFs
import android.provider.Settings
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import dev.algospider.agent.workspace.LocalStoragePaths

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

    fun inspectDeviceReadiness(
        context: Context,
        adrenoChipHex: String? = null,
        isLargeScreen: Boolean = false,
    ): DeviceReadinessProfile {
        val supportedAbis = Build.SUPPORTED_ABIS?.toList().orEmpty().ifEmpty { listOf("unknown") }
        val primaryAbi = supportedAbis.firstOrNull() ?: "unknown"
        val manufacturer =
            Build.MANUFACTURER.orEmpty()
                .ifBlank { "Android" }
                .replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
        val brand = Build.BRAND.orEmpty()
        val model = Build.MODEL.orEmpty().ifBlank { "Device" }

        val totalRamMb =
            runCatching {
                    val am = context.getSystemService(ActivityManager::class.java)
                    val mem = ActivityManager.MemoryInfo()
                    am?.getMemoryInfo(mem)
                    mem.totalMem / (1024L * 1024L)
                }
                .getOrDefault(0L)

        val freeStorageMb =
            runCatching {
                    val stat = StatFs(context.filesDir.absolutePath)
                    (stat.availableBlocksLong * stat.blockSizeLong) / (1024L * 1024L)
                }
                .getOrDefault(0L)

        return DeviceReadinessProfile(
            manufacturer = manufacturer,
            model = model,
            androidVersionName = Build.VERSION.RELEASE.orEmpty().ifBlank { "API ${Build.VERSION.SDK_INT}" },
            sdkInt = Build.VERSION.SDK_INT,
            primaryAbi = primaryAbi,
            supportedAbis = supportedAbis,
            cpuCores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1),
            ramTotalMb = totalRamMb,
            freeStorageMb = freeStorageMb,
            oemFamily = DeviceSetupCatalog.classifyOem(manufacturer, brand),
            supportsNativeProotRs = supportedAbis.any { it.equals("arm64-v8a", ignoreCase = true) },
            adrenoChipHex = adrenoChipHex,
            isLargeScreen = isLargeScreen,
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

    /** Full set of runtime permissions offered during the guided onboarding step. */
    fun missingAllRuntimePermissionsForGuide(context: Context): Array<String> {
        val snap = inspect(context)
        val needed = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !snap.notificationsGranted) {
            needed += Manifest.permission.POST_NOTIFICATIONS
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !snap.mediaGranted && !snap.storageGranted) {
            needed += Manifest.permission.READ_MEDIA_IMAGES
            needed += Manifest.permission.READ_MEDIA_VIDEO
            needed += Manifest.permission.READ_MEDIA_AUDIO
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                needed += Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
            }
        }
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.Q && !snap.storageGranted) {
            needed += Manifest.permission.READ_EXTERNAL_STORAGE
            needed += Manifest.permission.WRITE_EXTERNAL_STORAGE
        }
        if (Build.VERSION.SDK_INT >= 36 && !snap.localNetworkGranted) {
            needed += PERM_ACCESS_LOCAL_NETWORK
        }
        return needed.distinct().toTypedArray()
    }

    fun createAppDetailsIntent(context: Context): Intent =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:${context.packageName}".toUri())

    fun createDeveloperOptionsIntent(context: Context): Intent {
        val dev = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
        return if (dev.resolveActivity(context.packageManager) != null) dev else createAppDetailsIntent(context)
    }

    fun createMediaPermissionsSettingsIntent(context: Context): Intent = createAppDetailsIntent(context)

    fun createAllFilesAccessIntent(context: Context): Intent =
        LocalStoragePaths.createManageStorageIntent(context) ?: createAppDetailsIntent(context)

    fun openAllFilesAccessSettings(context: Context): Boolean =
        LocalStoragePaths.safeLaunchManageStorageSettings(context)

    fun launchIntentSafely(context: Context, intent: Intent, fallback: Intent? = null): Boolean {
        val candidates = listOfNotNull(intent, fallback)
        for (candidate in candidates) {
            if (context !is Activity) {
                candidate.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val started =
                try {
                    if (candidate.resolveActivity(context.packageManager) != null) {
                        context.startActivity(candidate)
                        true
                    } else {
                        false
                    }
                } catch (_: ActivityNotFoundException) {
                    false
                } catch (_: SecurityException) {
                    false
                }
            if (started) return true
        }
        return false
    }

    fun createBatteryOptimizationIntent(context: Context): Intent {
        val direct =
            Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, "package:${context.packageName}".toUri())
        return if (direct.resolveActivity(context.packageManager) != null) {
            direct
        } else {
            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
        }
    }

    fun createNotificationSettingsIntent(context: Context): Intent =
        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
}
