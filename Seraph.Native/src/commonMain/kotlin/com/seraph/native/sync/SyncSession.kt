package com.seraph.native.sync

import co.touchlab.kermit.Logger
import com.seraph.native.aggregation.AggregationResult
import com.seraph.native.aggregation.AggregationRunner
import com.seraph.native.protocol.Commands
import com.seraph.native.protocol.MetadataType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private val log = Logger.withTag("SyncSession")

private const val EVENT_TIMEOUT_MS = 30_000L

/**
 * One historical sync, start to finish, in a single coroutine.
 *
 * Flow: send command → HISTORY_START → R24 packets → HISTORY_END → write batch → ACK →
 *       HISTORY_START → ... → HISTORY_COMPLETE
 *
 * Every packet arrives through [events] in order, and all state lives in this coroutine,
 * so nothing is shared between threads. A batch is written to the DB before it is ACKed,
 * so an ACKed batch is never lost. Aggregation runs once, at the end, whether the sync
 * completed or stopped early (timeout, disconnect, abort); the strap re-sends anything
 * not ACKed next time.
 */
class SyncSession(
    private val commandChannel: CommandChannel,
    private val events: ReceiveChannel<SyncEvent>,
    private val batch: SyncBatch,
    private val aggregationRunner: AggregationRunner,
) {
    data class Result(
        val dates: List<String>,
        val closedActivityStartTs: List<Long>,
        val newSleepStartTs: List<Long>,
        val lastTrim: Int?,
    )

    /**
     * Returns when the strap reports HISTORY_COMPLETE; throws if it stops answering,
     * disconnects, or the sync is cancelled. Either way the days received are written
     * and aggregated first.
     */
    suspend fun run(
        onBatchComplete: (packets: Int, latestDate: String?) -> Unit,
        onAggregating: () -> Unit = {},
        onDateComplete: ((String) -> Unit)? = null,
        onTrimAcked: ((trim: Int, latestTimestampMs: Long?) -> Unit)? = null,
    ): Result {
        var lastAckedTrim: Int? = null
        var aggregated = AggregationResult()
        commandChannel.syncActive = true
        try {
            commandChannel.send(Commands.sendHistoricalData())
            while (true) {
                // A timeout is a sync failure, not a cancellation, so it doesn't use withTimeout.
                val event =
                    withTimeoutOrNull(EVENT_TIMEOUT_MS) { events.receive() }
                        ?: throw SyncTimeoutException()
                if (event is SyncEvent.Metadata && event.meta.type == MetadataType.HISTORY_COMPLETE) break
                when (event) {
                    is SyncEvent.R24 -> batch.add(event.packet)
                    SyncEvent.R25 -> batch.countR25()
                    SyncEvent.CrcFailed -> batch.markCorrupt()
                    SyncEvent.Disconnected -> throw SyncDisconnectedException()
                    is SyncEvent.Metadata ->
                        if (event.meta.type == MetadataType.HISTORY_END) {
                            val trim = event.meta.trimValue
                            if (batch.corrupt) {
                                val retryTrim = lastAckedTrim ?: trim
                                log.w { "Batch had CRC failures — re-requesting from trim=$retryTrim" }
                                batch.discard()
                                commandChannel.send(Commands.sendHistoricalDataResult(retryTrim))
                            } else {
                                log.i {
                                    "Batch end — trim=$trim packets=${batch.packetsReceived} " +
                                        "latest=${batch.latestDate}"
                                }
                                batch.write()
                                lastAckedTrim = trim
                                onTrimAcked?.invoke(trim, batch.latestTimestampMs)
                                commandChannel.send(Commands.sendHistoricalDataResult(trim))
                                onBatchComplete(batch.packetsReceived, batch.latestDate)
                            }
                        }
                }
            }
            log.i { "History complete — ${batch.packetsReceived} packets, ${batch.dates.size} day(s)" }
        } finally {
            commandChannel.syncActive = false
            withContext(NonCancellable) {
                try {
                    batch.write()
                    val dates = batch.dates
                    if (dates.isNotEmpty()) {
                        onAggregating()
                        log.i { "Aggregating ${dates.size} day(s): $dates" }
                        aggregated =
                            withContext(Dispatchers.Default) {
                                aggregationRunner.run(dates, onDateComplete = onDateComplete)
                            }
                    }
                } catch (e: Exception) {
                    log.e(e) { "Writing or aggregating synced data failed" }
                }
                commandChannel.flushAll()
            }
        }
        return Result(batch.dates, aggregated.closedActivityStartTs, aggregated.newSleepStartTs, lastAckedTrim)
    }
}
