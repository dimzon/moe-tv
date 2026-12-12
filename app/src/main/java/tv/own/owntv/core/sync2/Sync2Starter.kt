package tv.own.owntv.core.sync2

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.util.Log
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The moments a sync2 pass is tried: OwnTV to the front (incl. cold start), to the back (a few
 * seconds later, cancelled by a quick return), and when the local network comes back. The listener
 * itself is condition-driven inside [Sync2Server.watch] (up while any peer is paired).
 *
 * Main thread, once per process, from application start — never from the `:autostart`/`:restart`
 * side processes, which is the same rule the legacy starter followed.
 */
class Sync2Starter(
    context: Context,
    private val engine: Sync2Engine,
    private val server: Sync2Server,
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var started = false
    private var backgroundPass: Job? = null
    private var wasLan = false

    fun start() {
        if (started) return
        started = true
        server.watch()
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                backgroundPass?.cancel()
                run("foreground")
            }

            override fun onStop(owner: LifecycleOwner) {
                backgroundPass?.cancel()
                backgroundPass = scope.launch {
                    delay(BACKGROUND_DELAY_MS)
                    engine.runDue()
                }
            }
        })
        watchNetwork()
    }

    private fun watchNetwork() {
        val manager = appContext.getSystemService(ConnectivityManager::class.java) ?: return
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                val lan = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                val before = wasLan
                wasLan = lan
                if (lan && !before) run("network")
            }

            override fun onLost(network: Network) {
                wasLan = false
            }
        }
        // registerDefaultNetworkCallback is API 24; foreground/background triggers still cover API 23.
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N) {
            runCatching { manager.registerDefaultNetworkCallback(callback) }
                .onFailure { Log.w(TAG, "could not watch the network", it) }
        }
    }

    private fun run(reason: String) {
        scope.launch { engine.runDue() }
    }

    private companion object {
        const val TAG = "Sync2Starter"
        const val BACKGROUND_DELAY_MS = 3_000L
    }
}
