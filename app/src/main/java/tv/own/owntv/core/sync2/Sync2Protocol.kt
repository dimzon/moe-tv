package tv.own.owntv.core.sync2

import tv.own.owntv.core.backup.BackupManager
import tv.own.owntv.core.settings.SyncMatrix

/**
 * The rewritten LAN sync protocol (v1): one listener, one port, signed requests, per-peer
 * give/read ticks. Deliberately unrelated to the legacy buses — the old manual sync (companion
 * port 8089, secret sent as a header) and the old automatic sync (port 8090) are not listened to
 * by this stack, so an old build neither finds nor is found by a new one: mixed-version pairs
 * simply stay invisible to each other until every device is updated.
 *
 * Handshake carries [PROTOCOL_VERSION]; a peer answering with a different major is rejected at
 * hello time with an explicit reason instead of failing late at import.
 */
object Sync2Protocol {
    const val PORT = 8091
    const val SERVICE_TYPE = "_owntv-sync._tcp"
    const val PROTOCOL_VERSION = 1

    const val PATH_HELLO = "/sync2/hello"
    const val PATH_PAIR = "/sync2/pair"
    const val PATH_WHOAMI = "/sync2/whoami"
    const val PATH_UNPAIR = "/sync2/unpair"

    fun exportPath(kind: String) = "/sync2/sections/$kind/export"
    fun importPath(kind: String) = "/sync2/sections/$kind/import"

    /** The one-time pairing PIN travels in this header on the pair request only — never a credential. */
    const val HEADER_PIN = "x-sync2-pin"

    /**
     * Conditional pull: the caller sends the checksum of the section payload it last applied from
     * this device; an unchanged section answers 304 instead of re-sending (and re-merging) it all.
     */
    const val HEADER_HASH = "x-sync2-hash"

    const val REASON_SECTION_NOT_GRANTED = "section-not-granted"
    const val REASON_UNSUPPORTED_PROTOCOL = "unsupported-protocol"
    const val REASON_UNPAIRED = "unpaired"
    const val REASON_NOT_LAN = "not-lan"
    const val REASON_BUSY = "busy"
    const val REASON_BAD_PIN = "bad-pin"
    const val REASON_NO_HOSTING = "no-hosting"
    const val REASON_BAD_REQUEST = "bad-request"
    const val REASON_SELF_PAIRING = "self-pairing"

    /** The four syncable kinds, in contract order (the payload kind strings). */
    val KINDS: List<String> = listOf(
        SyncMatrix.KIND_FAVORITES,
        SyncMatrix.KIND_ORDER,
        SyncMatrix.KIND_HISTORY,
        SyncMatrix.KIND_REMINDERS,
    )

    fun sectionFor(kind: String): BackupManager.Section? = when (kind) {
        SyncMatrix.KIND_FAVORITES -> BackupManager.Section.FAVORITES
        SyncMatrix.KIND_ORDER -> BackupManager.Section.MANUAL_REORDER
        SyncMatrix.KIND_HISTORY -> BackupManager.Section.HISTORY
        SyncMatrix.KIND_REMINDERS -> BackupManager.Section.REMINDERS
        else -> null
    }

    fun kindFor(section: BackupManager.Section): String = when (section) {
        BackupManager.Section.FAVORITES -> SyncMatrix.KIND_FAVORITES
        BackupManager.Section.MANUAL_REORDER -> SyncMatrix.KIND_ORDER
        BackupManager.Section.HISTORY -> SyncMatrix.KIND_HISTORY
        BackupManager.Section.REMINDERS -> SyncMatrix.KIND_REMINDERS
    }

    /** Kind extracted from a `/sync2/sections/<kind>/...` path, or null when the path is not one. */
    fun kindOfPath(path: String): String? {
        val prefix = "/sync2/sections/"
        if (!path.startsWith(prefix)) return null
        val kind = path.substring(prefix.length).substringBefore('/')
        return kind.takeIf { it in KINDS }
    }

    /**
     * Whether a hello's protocol version is one this build speaks. A missing/garbled version
     * reads as 0 — i.e. a foreign service answering on our port, refused like any other mismatch.
     */
    fun supported(helloProtocol: Int): Boolean = helloProtocol == PROTOCOL_VERSION
}
