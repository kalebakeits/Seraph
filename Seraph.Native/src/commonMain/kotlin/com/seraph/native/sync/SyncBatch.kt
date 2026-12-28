package com.seraph.native.sync

import co.touchlab.kermit.Logger
import com.seraph.native.aggregation.DateUtils
import com.seraph.native.db.R24Dao
import com.seraph.native.protocol.R24Packet
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val log = Logger.withTag("SyncBatch")

/**
 * The packets of the batch being received, and the days written so far. Used by one
 * coroutine only, the [SyncSession]'s.
 */
class SyncBatch(
    private val r24Dao: R24Dao,
    private val granularityMs: Long,
) {
    private val packets = mutableListOf<R24Packet>()
    private val writtenDates = mutableSetOf<String>()

    /** Days with at least one packet written to the DB. */
    val dates: List<String> get() = writtenDates.sorted()

    var packetsReceived = 0
        private set
    var latestDate: String? = null
        private set
    var latestTimestampMs: Long? = null
        private set

    /** A packet of this batch failed its CRC, so the batch can't be trusted. */
    var corrupt = false
        private set

    fun add(packet: R24Packet) {
        packets.add(packet)
        latestDate = DateUtils.epochMsToDateString(packet.timestampMs)
        latestTimestampMs = packet.timestampMs
        packetsReceived++
    }

    fun countR25() {
        packetsReceived++
    }

    fun markCorrupt() {
        corrupt = true
    }

    /** Drops the batch so the strap can send it again. */
    fun discard() {
        packets.clear()
        corrupt = false
    }

    /**
     * Writes the batch to the DB. Rows are keyed by sequence, so writing a batch the strap
     * later re-sends is harmless. A corrupt batch is discarded instead.
     */
    suspend fun write() {
        if (corrupt) {
            discard()
            return
        }
        if (packets.isEmpty()) return
        val toWrite = packets.toList()
        packets.clear()
        withContext(Dispatchers.Default) { r24Dao.insertBatch(toWrite, granularityMs) }
        toWrite.mapTo(writtenDates) { DateUtils.epochMsToDateString(it.timestampMs) }
        log.i { "Wrote ${toWrite.size} packets to DB" }
    }
}
