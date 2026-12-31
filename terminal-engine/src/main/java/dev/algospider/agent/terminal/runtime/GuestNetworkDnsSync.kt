package dev.algospider.agent.terminal.runtime

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import androidx.core.content.ContextCompat
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** Keeps Ubuntu PRoot `/etc/resolv.conf` synchronized with Android's active network DNS resolvers. */
internal class GuestNetworkDnsSync(private val context: Context, private val scope: CoroutineScope) {

    @Volatile private var registered = false

    private val callback =
        object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                scope.launch { syncNow() }
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                scope.launch { syncNow(linkProperties) }
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                scope.launch { syncNow() }
            }
        }

    fun register() {
        if (registered) return
        if (
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_NETWORK_STATE) !=
                PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        runCatching {
            val cm = context.getSystemService(ConnectivityManager::class.java) ?: return
            cm.registerDefaultNetworkCallback(callback)
            registered = true
        }
    }

    fun unregister() {
        if (!registered) return
        runCatching {
            val cm = context.getSystemService(ConnectivityManager::class.java)
            cm?.unregisterNetworkCallback(callback)
        }
        registered = false
    }

    fun syncNow(explicitLinkProperties: LinkProperties? = null) {
        val sandbox = TerminalPaths.sandboxDir(context)
        if (!sandbox.exists()) return
        val servers =
            if (
                ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_NETWORK_STATE) ==
                    PackageManager.PERMISSION_GRANTED
            ) {
                runCatching {
                        val cm = context.getSystemService(ConnectivityManager::class.java)
                        val lp = explicitLinkProperties ?: cm?.getLinkProperties(cm.activeNetwork)
                        lp?.dnsServers?.mapNotNull { it.hostAddress }.orEmpty()
                    }
                    .getOrDefault(emptyList())
            } else {
                explicitLinkProperties?.dnsServers?.mapNotNull { it.hostAddress }.orEmpty()
            }
        val content = TerminalStoragePolicy.formatResolvConf(servers)
        runCatching {
            val resolvConf = File(sandbox, "etc/resolv.conf")
            resolvConf.parentFile?.mkdirs()
            val existing = if (resolvConf.isFile) runCatching { resolvConf.readText() }.getOrNull() else null
            if (existing != content) {
                resolvConf.writeText(content)
            }
        }
    }
}
