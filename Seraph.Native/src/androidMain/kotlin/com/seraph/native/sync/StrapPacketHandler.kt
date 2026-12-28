package com.seraph.native.sync

import co.touchlab.kermit.Logger
import com.seraph.native.parsers.PacketRouter
import com.seraph.native.protocol.Framing
import com.seraph.native.protocol.PacketMetadata
import com.seraph.native.protocol.PacketType
import com.seraph.native.protocol.R24Packet

private val log = Logger.withTag("StrapPacketHandler")

/**
 * Turns one raw BLE notification into what it means: a command response, a device event,
 * a sync event (history packets, batch markers, CRC failures) or a realtime HR sample.
 * Packets too short or malformed for their type are logged and dropped.
 */
class StrapPacketHandler(
    private val router: PacketRouter,
    private val onCommandResponse: (cmdNum: Byte, raw: ByteArray) -> Unit,
    private val onDeviceEvent: (DeviceEvent) -> Unit,
    private val onSyncEvent: (SyncEvent) -> Unit,
    private val onRealtimeHR: (hr: Int) -> Unit,
    private val onRawHistoricalPacket: ((type: String, raw: ByteArray) -> Unit)? = null,
) {
    fun handle(raw: ByteArray) {
        if (raw.size < 5) {
            log.w { "Packet too short (${raw.size}b)" }
            return
        }
        val parsed = Framing.parsePacket(raw)
        if (parsed.status == Framing.ParseStatus.CRC_FAILED) {
            log.w { "CRC failure on incoming packet — requesting batch retry" }
            onSyncEvent(SyncEvent.CrcFailed)
            return
        }
        val payload = parsed.payload
        if (!parsed.valid || payload == null || payload.isEmpty()) {
            log.w { "Frame invalid" }
            return
        }
        when (payload[0]) {
            PacketType.COMMAND_RESPONSE ->
                if (payload.size >= 3) onCommandResponse(payload[2], raw)
            PacketType.EVENT ->
                if (router.route(payload) != null) onDeviceEvent(DeviceEvent(payload[2], payload))
            PacketType.HISTORICAL_DATA -> {
                val result = router.route(payload) ?: return
                when (result.eventType) {
                    "historicalR24Data" -> {
                        val packet = result.data as? R24Packet ?: return
                        result.rawPayload?.let { onRawHistoricalPacket?.invoke("R24", it) }
                        onSyncEvent(SyncEvent.R24(packet))
                    }
                    "historicalR25Data" -> {
                        result.rawPayload?.let { onRawHistoricalPacket?.invoke("R25", it) }
                        onSyncEvent(SyncEvent.R25)
                    }
                }
            }
            PacketType.METADATA -> {
                val meta = router.route(payload)?.data as? PacketMetadata ?: return
                onSyncEvent(SyncEvent.Metadata(meta))
            }
            PacketType.REALTIME_DATA ->
                if (payload.size >= 9) onRealtimeHR(payload[8].toInt() and 0xFF)
            else -> log.d { "Unhandled payload type 0x${payload[0].toInt().and(0xFF).toString(16)}" }
        }
    }
}
