package com.seraph.native.sync

import com.seraph.native.protocol.PacketMetadata
import com.seraph.native.protocol.R24Packet

/** Everything the strap sends during a sync, in the order it arrived. */
sealed class SyncEvent {
    data class R24(
        val packet: R24Packet,
    ) : SyncEvent()

    object R25 : SyncEvent()

    data class Metadata(
        val meta: PacketMetadata,
    ) : SyncEvent()

    /** A packet failed its CRC; the current batch must be requested again. */
    object CrcFailed : SyncEvent()

    /** The BLE link dropped; nothing more will arrive. */
    object Disconnected : SyncEvent()
}

class SyncDisconnectedException : Exception("Strap disconnected during sync")

class SyncTimeoutException : Exception("Strap stopped sending during sync")
