package tv.own.myowntv.features.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import tv.own.owntv.core.sync2.Sync2Engine
import tv.own.owntv.core.sync2.Sync2Found
import tv.own.owntv.core.sync2.Sync2PassOutcome
import tv.own.owntv.core.sync2.Sync2Peer
import tv.own.owntv.core.sync2.Sync2PeerStore
import tv.own.owntv.core.sync2.Sync2PinSession
import tv.own.owntv.core.sync2.Sync2Server

/**
 * The rewritten Local sync screen's state: paired TVs with their per-peer give/read ticks, the
 * scan results, and the pairing PIN session. All wire work lives in [Sync2Engine]; this is only
 * the screen's view of it.
 */
class Sync2ViewModel(
    private val engine: Sync2Engine,
    store: Sync2PeerStore,
    pinSession: Sync2PinSession,
    server: Sync2Server,
) : ViewModel() {

    val peers: StateFlow<List<Sync2Peer>> = store.peers
        .catch { emit(emptyList()) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val listening: StateFlow<Boolean> = server.listening
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    val pin: StateFlow<String?> = pinSession.pin
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** The store-wide default pull gap, for peers without their own frequency set. */
    val defaultGapMs: StateFlow<Long> = store.gapMs
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), tv.own.owntv.core.sync2.Sync2PeerStore.DEFAULT_GAP_MS)

    private val _found = MutableStateFlow<List<Sync2Found>>(emptyList())
    val found: StateFlow<List<Sync2Found>> = _found.asStateFlow()

    private val _scanning = MutableStateFlow(false)
    val scanning: StateFlow<Boolean> = _scanning.asStateFlow()

    private val _busyPeer = MutableStateFlow<String?>(null)
    val busyPeer: StateFlow<String?> = _busyPeer.asStateFlow()

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    fun showMessage(text: String?) {
        _message.value = text
    }

    /** Opens (or refreshes) the pairing PIN session shown on this TV. */
    fun newPin() {
        engine.newPairingPin()
    }

    fun closePinSession() {
        engine.closePairingPin()
    }

    fun scan() {
        if (_scanning.value) return
        _scanning.value = true
        viewModelScope.launch {
            runCatching { engine.scan() }
                .onSuccess { _found.value = it }
                .onFailure { _message.value = it.message }
            _scanning.value = false
        }
    }

    fun addByAddress(address: String) {
        val clean = address.trim().substringBefore(':').substringBefore('/').removePrefix("http://").trim()
        if (clean.isBlank()) return
        _scanning.value = true
        viewModelScope.launch {
            runCatching { engine.probe(clean) }
                .onSuccess { f ->
                    if (f == null) {
                        _message.value = "no-sync2-device"
                    } else {
                        _found.value = (_found.value.filterNot { it.deviceId == f.deviceId } + f)
                    }
                }
                .onFailure { _message.value = it.message }
            _scanning.value = false
        }
    }

    fun pair(found: Sync2Found, pin: String) {
        viewModelScope.launch {
            runCatching { engine.pair(found.address, tv.own.owntv.core.sync2.Sync2Protocol.PORT, pin) }
                .onSuccess {
                    _found.value = _found.value.filterNot { f -> f.deviceId == found.deviceId }
                    _message.value = "paired"
                }
                .onFailure { _message.value = it.message }
        }
    }

    fun setTicks(peer: Sync2Peer, give: Set<String>, read: Set<String>) {
        viewModelScope.launch { engine.setTicks(peer.id, give, read) }
    }

    fun toggleGive(peer: Sync2Peer, kind: String) {
        setTicks(peer, peer.give.toggle(kind), peer.read)
    }

    fun toggleRead(peer: Sync2Peer, kind: String) {
        setTicks(peer, peer.give, peer.read.toggle(kind))
    }

    fun setPullGap(peer: Sync2Peer, gapMs: Long) {
        viewModelScope.launch { engine.setPullGap(peer.id, gapMs) }
    }

    fun syncNow(peer: Sync2Peer) {
        if (_busyPeer.value != null) return
        _busyPeer.value = peer.id
        viewModelScope.launch {
            val outcome = runCatching { engine.pass(peer.id) }.getOrDefault(Sync2PassOutcome.FAILED)
            _message.value = "pass:$outcome"
            _busyPeer.value = null
        }
    }

    fun unpair(peer: Sync2Peer) {
        viewModelScope.launch { engine.unpair(peer.id) }
    }

    private fun Set<String>.toggle(kind: String): Set<String> =
        if (kind in this) this - kind else this + kind
}
