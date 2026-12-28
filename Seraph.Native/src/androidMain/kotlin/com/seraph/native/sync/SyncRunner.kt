@file:OptIn(kotlin.time.ExperimentalTime::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.seraph.native.sync

import co.touchlab.kermit.Logger
import com.seraph.native.aggregation.AggregationRunner
import com.seraph.native.db.R24Dao
import com.seraph.native.db.SeraphDb
import com.seraph.native.parsers.PacketRouter
import com.seraph.native.protocol.Commands
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlin.time.Clock

private val log = Logger.withTag("SyncRunner")

data class DeviceEvent(
    val eventNum: Byte,
    val payload: ByteArray,
)

/**
 * Owns BLE sync, aggregation state, and device state cache.
 * Receives raw BLE notifications via [onNotification].
 */
class SyncRunner(
    private val orchestrator: WorkOrchestrator,
    private val r24Dao: R24Dao,
    private val db: SeraphDb,
    private val aggregationRunner: AggregationRunner,
    private val scope: CoroutineScope,
    private val onMonthRollover: (() -> Unit)? = null,
) {
    // BLE dependencies — set on attachBle
    lateinit var device: Device
        private set
    lateinit var commandChannel: CommandChannel
        private set
    private lateinit var packetHandler: StrapPacketHandler

    // In-memory device state cache
    @Volatile var cachedBattery: Double? = null

    @Volatile var cachedOnWrist: Boolean? = null

    @Volatile var cachedCharging: Boolean? = null

    @Volatile var cachedAlarm: Int? = null

    private val _state = MutableStateFlow<SyncState>(SyncState.Idle)
    val state: StateFlow<SyncState> = _state.asStateFlow()

    // Sync packets, in arrival order, for the one session running. Unlimited so a packet
    // is never dropped; the session drains it as fast as packets come.
    private val syncEvents = Channel<SyncEvent>(Channel.UNLIMITED)

    @Volatile private var sessionOpen = false

    private val _deviceEvents = MutableSharedFlow<DeviceEvent>(extraBufferCapacity = 64)
    val deviceEvents: SharedFlow<DeviceEvent> = _deviceEvents.asSharedFlow()

    private val _realtimeHR = MutableSharedFlow<Int>(extraBufferCapacity = 64)
    val realtimeHR: SharedFlow<Int> = _realtimeHR.asSharedFlow()

    private val _trimAcked = MutableSharedFlow<Int>(extraBufferCapacity = 16)
    val trimAcked: SharedFlow<Int> = _trimAcked.asSharedFlow()

    fun hasDevice(): Boolean = ::device.isInitialized

    @Volatile private var syncJob: Job? = null

    @Volatile private var syncing = false

    fun attachBle(
        device: Device,
        channel: CommandChannel,
        router: PacketRouter,
        onRawPacket: ((String, ByteArray) -> Unit)? = null,
        onRealtimeHR: ((hr: Int) -> Unit)? = null,
    ) {
        this.device = device
        this.commandChannel = channel
        this.packetHandler =
            StrapPacketHandler(
                router = router,
                onCommandResponse = channel::onCommandResponse,
                onDeviceEvent = { _deviceEvents.tryEmit(it) },
                onSyncEvent = { if (sessionOpen) syncEvents.trySend(it) },
                onRealtimeHR = { hr ->
                    _realtimeHR.tryEmit(hr)
                    onRealtimeHR?.invoke(hr)
                },
                onRawHistoricalPacket = onRawPacket,
            )
    }

    suspend fun onConnectReady(checkAlarm: suspend () -> Unit) {
        val token = orchestrator.acquireToken()
        try {
            fetchDeviceState()
            checkAlarm()
            requestSync()
        } finally {
            token.release()
        }
    }

    suspend fun fetchDeviceState() {
        try {
            val hello = device.getHello()
            if (hello != null) {
                cachedOnWrist = hello.onWrist
                cachedCharging = hello.charging
            }
        } catch (_: Exception) {
        }
        try {
            val battery = device.getBattery()
            if (battery != null) cachedBattery = battery.level.toDouble()
        } catch (_: Exception) {
        }
        try {
            cachedAlarm = device.getAlarm()
        } catch (_: Exception) {
        }
    }

    /**
     * Handles one BLE notification. Never throws: a malformed packet is logged and dropped,
     * because this runs in the notification collector and an exception there ends the app.
     */
    fun onNotification(raw: ByteArray) {
        try {
            packetHandler.handle(raw)
        } catch (e: Exception) {
            log.e(e) { "Dropped a packet that failed to parse (${raw.size}b)" }
        }
    }

    /** The strap disconnected: ends a running sync now instead of at its timeout. */
    fun onDisconnected() {
        if (sessionOpen) syncEvents.trySend(SyncEvent.Disconnected)
    }

    /**
     * Runs one sync, unless one is already running or no strap is attached. Returns when it
     * has finished; never throws. [abortSync] cancels just the sync, not the caller.
     */
    suspend fun requestSync(lastTrim: Int? = null) {
        if (syncing || aggregationRunner.isRunning || !hasDevice()) {
            log.d { "requestSync ignored — already syncing or aggregating, or no strap yet" }
            return
        }
        syncing = true
        val token = orchestrator.acquireToken()
        try {
            coroutineScope { syncJob = launch { sync(lastTrim) } }
        } finally {
            syncJob = null
            syncing = false
            token.release()
        }
    }

    private suspend fun sync(lastTrim: Int?) {
        try {
            val nowSec = (Clock.System.now().toEpochMilliseconds() / 1000).toInt()
            device.setClock(nowSec)
            if (lastTrim != null) commandChannel.send(Commands.forceTrim(lastTrim))

            _state.value = SyncState.Syncing(0)
            while (syncEvents.tryReceive().isSuccess) {
                // Drop anything left over from an earlier sync.
            }
            sessionOpen = true
            val batch = SyncBatch(r24Dao, r24Dao.loadGranularityMs(db))
            val session = SyncSession(commandChannel, syncEvents, batch, aggregationRunner)
            val result =
                session.run(
                    onBatchComplete = { packets, latestDate -> _state.value = SyncState.Syncing(packets, latestDate) },
                    onAggregating = { _state.value = SyncState.Aggregating },
                    onDateComplete = { date -> _state.value = SyncState.AggregatingDate(date) },
                    onTrimAcked = { trim, tsMs ->
                        val now = Clock.System.now().toEpochMilliseconds()
                        db.seraphDbQueries.setAppParameter("lastTrim", trim.toString(), now)
                        if (tsMs != null) db.seraphDbQueries.setAppParameter("lastTrimTs", tsMs.toString(), now)
                        _trimAcked.tryEmit(trim)
                    },
                )
            log.i {
                "Sync complete — ${result.dates.size} date(s): ${result.dates}, " +
                    "${result.closedActivityStartTs.size} closed activities, " +
                    "${result.newSleepStartTs.size} new sleep, lastTrim=${result.lastTrim}"
            }
            _state.value = SyncState.Complete(result.dates, result.closedActivityStartTs, result.newSleepStartTs)

            if (isFirstOfMonth()) {
                scope.launch(Dispatchers.Default) {
                    try {
                        onMonthRollover?.invoke()
                    } catch (e: Exception) {
                        log.e(e) { "Month rollover failed" }
                    }
                }
            }
        } catch (e: CancellationException) {
            log.i { "Sync aborted" }
            _state.value = SyncState.Error("Sync aborted")
            throw e
        } catch (e: Exception) {
            log.e(e) { "Sync error" }
            _state.value = SyncState.Error(e.message ?: "Sync error")
        } finally {
            sessionOpen = false
        }
    }

    suspend fun abortSync() {
        log.i { "abortSync" }
        try {
            commandChannel.sendImmediate(Commands.abortHistoricalTransmits())
        } catch (_: Exception) {
        }
        syncJob?.cancel()
    }

    suspend fun forceTrim(trimValue: Int) {
        log.i { "forceTrim — value=$trimValue" }
        device.forceTrim(trimValue)
        db.seraphDbQueries.setAppParameter("lastTrim", trimValue.toString(), Clock.System.now().toEpochMilliseconds())
    }

    fun getLastTrim(): Triple<Int?, Long?, Long?> {
        val row =
            db.seraphDbQueries.getAppParameterRow("lastTrim").executeAsOneOrNull()
                ?: return Triple(null, null, null)
        val trimVal = row.paramValue.toIntOrNull()
        val savedAt = row.updated_at
        val r24Ts =
            db.seraphDbQueries
                .getAppParameter("lastTrimTs")
                .executeAsOneOrNull()
                ?.toLongOrNull()
        return Triple(trimVal, savedAt, r24Ts)
    }

    fun resetState() {
        _state.value = SyncState.Idle
    }

    private fun isFirstOfMonth(): Boolean {
        val cal = java.util.Calendar.getInstance()
        return cal.get(java.util.Calendar.DAY_OF_MONTH) == 1
    }
}
