package tv.own.owntv.core.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.util.Log
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Observes network reachability so the UI can warn the user when they're offline (playback / sync
 * won't work). Emits the current state immediately and on every change.
 */
class ConnectivityObserver(private val context: Context) {

    private val cm: ConnectivityManager?
        get() = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

    /** Last successful verdict. A system_server restart must not turn a transient binder failure into
     *  an app crash or a false offline banner; the next callback/poll replaces this value. */
    @Volatile private var lastKnownOnline = true

    /**
     * A best-effort snapshot of whether the active network has validated internet.
     *
     * Both capabilities are required. `NET_CAPABILITY_INTERNET` only says the interface is *meant* to
     * carry internet — a TV with the Ethernet cable plugged into a dead router reports it forever.
     * `NET_CAPABILITY_VALIDATED` is the platform's own verdict that traffic actually reached the
     * outside, which is the thing the offline warning is about.
     */
    fun isOnlineNow(): Boolean {
        return try {
            val manager = cm ?: return true
            val network = manager.activeNetwork
            val online = network != null &&
                manager.getNetworkCapabilities(network)?.hasInternet() == true
            lastKnownOnline = online
            online
        } catch (e: RuntimeException) {
            if (!e.isTransientConnectivityFailure()) throw e
            // Some TV firmwares restart system_server while the app is polling; others answer
            // getNetworkCapabilities with SecurityException ("Package android does not belong to
            // <uid>") while the service is in a bad state. Either way keep the last good verdict and
            // let the next 20-second poll recover instead of killing the app over a banner query.
            Log.w(TAG, "connectivity query failed; using last known online=$lastKnownOnline", e)
            lastKnownOnline
        }
    }

    /**
     * Whether the network carrying traffic right now costs the user money — what the data saver acts
     * on. Unknown counts as unmetered: a wrong "yes" blocks playback on a connection that was working
     * a moment ago, which is the one outcome a saver setting must never produce by accident.
     */
    fun isMeteredNow(): Boolean {
        return try {
            val manager = cm ?: return false
            val caps = manager.getNetworkCapabilities(manager.activeNetwork ?: return false) ?: return false
            !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        } catch (e: RuntimeException) {
            if (!e.isTransientConnectivityFailure()) throw e
            Log.w(TAG, "connectivity query failed; treating network as unmetered", e)
            false
        }
    }

    /** [isMeteredNow] now, then again whenever the network carrying traffic changes (Wi-Fi ⇄ mobile). */
    val isMetered: Flow<Boolean> = callbackFlow {
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) { trySend(isMeteredNow()) }
            override fun onLost(network: Network) { trySend(isMeteredNow()) }
        }
        trySend(isMeteredNow())
        val manager = cm
        // Some Android TV ROMs reject registerDefaultNetworkCallback with a SecurityException.
        // Never let that escape on a collection thread; fall back to the same polling isOnline uses.
        // registerDefaultNetworkCallback is API 24; on API 23 skip straight to polling.
        val registered = if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.N || manager == null) {
            false
        } else {
            runCatching { manager.registerDefaultNetworkCallback(callback) }
                .onFailure { Log.w(TAG, "could not watch the default network", it) }
                .isSuccess
        }
        val pollJob = if (registered) null else launch {
            while (isActive) { delay(20_000); trySend(isMeteredNow()) }
        }
        awaitClose {
            pollJob?.cancel()
            runCatching { manager?.unregisterNetworkCallback(callback) }
        }
    }.distinctUntilChanged()

    private fun NetworkCapabilities.hasInternet(): Boolean =
        hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)

    val isOnline: Flow<Boolean> = callbackFlow {
        val callback = object : ConnectivityManager.NetworkCallback() {
            // Every branch answers with isOnlineNow(), for two reasons: it applies the same
            // two-capability test (a callback reporting plain reachability would overwrite the poll's
            // correct verdict), and it answers for the ACTIVE network. The request below matches every
            // network with internet, so on a TV with the Ethernet cable in AND Wi-Fi joined, reporting
            // the callback's own capabilities let the idle interface's state overwrite the one actually
            // carrying traffic — an offline banner over a working connection until the 20 s poll
            // corrected it.
            override fun onAvailable(network: Network) { trySend(isOnlineNow()) }
            override fun onLost(network: Network) { trySend(isOnlineNow()) }
            override fun onUnavailable() { trySend(false) }
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                trySend(isOnlineNow())
            }
        }
        trySend(isOnlineNow())
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        val manager = cm
        runCatching { manager?.registerNetworkCallback(request, callback) }
            .onFailure { Log.w(TAG, "could not watch the network", it) }
        // Poll every 20s — on devices where a network interface stays "up" forever
        // (Ethernet without cable, some TV firmwares), callbacks never fire. This
        // ensures the offline banner still appears when internet is unreachable.
        val pollJob = launch { while (isActive) { delay(20_000); trySend(isOnlineNow()) } }
        awaitClose { pollJob.cancel(); runCatching { manager?.unregisterNetworkCallback(callback) } }
    }.distinctUntilChanged()

    private companion object {
        const val TAG = "ConnectivityObserver"
    }
}

private const val DEAD_SYSTEM_EXCEPTION = "android.os.DeadSystemException"
private const val MAX_CAUSE_DEPTH = 10

/** ConnectivityManager wraps a dead system_server in RuntimeException on some Android versions.
 *  Match by name to keep this loadable on API 23, and inspect causes to catch that wrapper. */
internal fun Throwable.hasDeadSystemException(): Boolean =
    hasCause { it.javaClass.name == DEAD_SYSTEM_EXCEPTION }

/**
 * A connectivity query can fail for reasons that belong to the system, not the app: a restarted
 * system_server, or TV firmware whose getNetworkCapabilities throws SecurityException
 * ("Package android does not belong to <uid>") while the service is in a bad state — seen on
 * UGOOS AM8 (Android 11). Both are transient; retry on the next poll instead of dying over a
 * banner/metered query.
 */
internal fun Throwable.isTransientConnectivityFailure(): Boolean =
    hasCause { it.javaClass.name == DEAD_SYSTEM_EXCEPTION || it is SecurityException }

private fun Throwable.hasCause(predicate: (Throwable) -> Boolean): Boolean {
    var current: Throwable? = this
    var depth = 0
    while (current != null && depth <= MAX_CAUSE_DEPTH) {
        if (predicate(current)) return true
        current = current.cause
        depth++
    }
    return false
}
