package moe.chenxy.headphones.protocol.oppo.session

import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import moe.chenxy.headphones.core.device.TransportKind
import moe.chenxy.headphones.core.driver.DriverSessionContext
import moe.chenxy.headphones.core.driver.HeadphoneSession
import moe.chenxy.headphones.core.feature.DeviceProfile
import moe.chenxy.headphones.core.feature.DeviceReport
import moe.chenxy.headphones.core.feature.EvidenceLevel
import moe.chenxy.headphones.core.feature.FeatureId
import moe.chenxy.headphones.core.feature.HeadphoneState
import moe.chenxy.headphones.core.feature.HeadphoneStateReducer
import moe.chenxy.headphones.core.feature.StateUpdate
import moe.chenxy.headphones.core.feature.ValueSource
import moe.chenxy.headphones.core.operation.FailureReason
import moe.chenxy.headphones.core.operation.FeatureCommand
import moe.chenxy.headphones.core.operation.OperationEvent
import moe.chenxy.headphones.core.operation.OperationPhase
import moe.chenxy.headphones.core.operation.OperationResult
import moe.chenxy.headphones.core.operation.RequestId
import moe.chenxy.headphones.core.session.DisconnectCause
import moe.chenxy.headphones.core.session.FailureCategory
import moe.chenxy.headphones.core.session.SessionEvent
import moe.chenxy.headphones.core.session.SessionMachine
import moe.chenxy.headphones.core.session.SessionState
import moe.chenxy.headphones.core.transport.ByteTransport
import moe.chenxy.headphones.core.transport.TransportSpec
import moe.chenxy.headphones.core.transport.TransportState
import moe.chenxy.headphones.core.transport.TransportWriteResult
import moe.chenxy.headphones.protocol.oppo.compatibility.OppoCompatibilityOverrides
import moe.chenxy.headphones.protocol.oppo.compatibility.OppoCompatibilityProfile
import moe.chenxy.headphones.protocol.oppo.compatibility.OppoCompatibilityRegistry
import moe.chenxy.headphones.protocol.oppo.feature.OppoBatchStatusParser
import moe.chenxy.headphones.protocol.oppo.feature.OppoCapabilityParser
import moe.chenxy.headphones.protocol.oppo.feature.OppoComponent
import moe.chenxy.headphones.protocol.oppo.feature.OppoFirmwareParser
import moe.chenxy.headphones.protocol.oppo.feature.OppoNotificationSupportParser
import moe.chenxy.headphones.protocol.oppo.feature.OppoWearParser
import moe.chenxy.headphones.protocol.oppo.feature.OppoWearState
import moe.chenxy.headphones.protocol.oppo.feature.battery.OppoBatteryFeature
import moe.chenxy.headphones.protocol.oppo.feature.equalizer.OppoCustomEqualizerFeature
import moe.chenxy.headphones.protocol.oppo.feature.equalizer.OppoCustomEqualizerSlot
import moe.chenxy.headphones.protocol.oppo.feature.equalizer.OppoEqualizerFeature
import moe.chenxy.headphones.protocol.oppo.feature.noisecontrol.OppoNoiseControlFeature
import moe.chenxy.headphones.protocol.oppo.frame.OppoFrameStreamDecoder
import moe.chenxy.headphones.protocol.oppo.mapping.OppoDomainMapper
import moe.chenxy.headphones.protocol.oppo.message.OppoCommand
import moe.chenxy.headphones.protocol.oppo.message.OppoFeature
import moe.chenxy.headphones.protocol.oppo.message.OppoMessage
import moe.chenxy.headphones.protocol.oppo.message.OppoMessageCodec

sealed interface OppoSessionEvent {
    data class TxFrame(val bytes: ByteArray) : OppoSessionEvent
    data class RawChunk(val bytes: ByteArray) : OppoSessionEvent
    data class Message(val message: OppoMessage) : OppoSessionEvent
    data class WearReport(val values: Map<OppoComponent, OppoWearState>) : OppoSessionEvent
    data class UnknownMessage(val message: OppoMessage) : OppoSessionEvent
}

/**
 * One OPPO protocol authority over one byte transport.
 *
 * It owns framing, subscription, initial synchronization, state reduction and
 * the complete write lifecycle. A successful set status only advances an
 * operation to DEVICE_ACCEPTED; confirmed state can only enter through
 * [handleMessage], which consumes device-originated reports.
 */
class OppoSession(
    private val context: DriverSessionContext,
    overrides: OppoCompatibilityOverrides = OppoCompatibilityOverrides(),
    private val responseTimeoutMillis: Long = DEFAULT_RESPONSE_TIMEOUT_MS,
    private val confirmationTimeoutMillis: Long = DEFAULT_CONFIRMATION_TIMEOUT_MS,
    private val transportSettleDelayMillis: Long = DEFAULT_TRANSPORT_SETTLE_DELAY_MS,
    private val clock: () -> Long = System::currentTimeMillis,
) : HeadphoneSession {

    val compatibility: OppoCompatibilityProfile =
        OppoCompatibilityRegistry.resolve(overrides)

    private val machine = SessionMachine(
        SessionState.Idle(context.candidate.identity.id, generationId = 0),
    )
    private val _connection = MutableStateFlow(machine.state)
    override val connection: StateFlow<SessionState> = _connection.asStateFlow()

    private val _profile = MutableStateFlow<DeviceProfile?>(
        OppoCompatibilityRegistry.initialProfile(context.candidate, compatibility),
    )
    override val profile: StateFlow<DeviceProfile?> = _profile.asStateFlow()

    private val _state = MutableStateFlow(HeadphoneState())
    override val state: StateFlow<HeadphoneState> = _state.asStateFlow()

    private val _operations = MutableSharedFlow<OperationEvent>(
        extraBufferCapacity = 64,
    )
    override val operations: Flow<OperationEvent> = _operations.asSharedFlow()

    private val _events = MutableSharedFlow<OppoSessionEvent>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val events: Flow<OppoSessionEvent> = _events.asSharedFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lifecycleMutex = Mutex()
    private val transactionMutex = Mutex()
    private val requestCounter = AtomicLong()
    // Shared by RX and lifecycle/transaction state. Never held across transport I/O.
    private val guard = Any()
    private var connectJob: Job? = null
    private var transactionJob: Job? = null
    private var sequence = 0

    @Volatile
    private var transport: ByteTransport? = null

    private var responseWaiter: ResponseWaiter? = null

    private var notificationWaiter: NotificationWaiter? = null

    private var customEqualizerCommandSupported = false
    private var customEqualizerSlots: List<OppoCustomEqualizerSlot> = emptyList()
    private var supportedCommands: Set<Int>? = null
    private var spatialSoundSwitchSupported = false

    private var incomingJob: Job? = null
    private var transportStateJob: Job? = null

    override suspend fun connect() {
        try {
            lifecycleMutex.withLock {
                coroutineScope {
                    synchronized(guard) {
                        if (_connection.value.isActive) return@coroutineScope
                        connectJob = coroutineContext[Job]
                        transition(SessionEvent.ConnectRequested)
                    }
                    try {
                        transactionMutex.withLock { establish() }
                    } finally {
                        synchronized(guard) { connectJob = null }
                    }
                }
            }
        } catch (_: DisconnectedTransaction) {
            currentCoroutineContext().ensureActive()
        }
    }

    private suspend fun establish() {
        transition(SessionEvent.DetectionSucceeded(TransportKind.CLASSIC_SPP))

        val created = try {
            context.transportFactory.create(
                context.candidate.identity,
                TransportSpec.Spp(OPPO_SPP_UUID),
            )
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            fail(FailureCategory.TRANSPORT, DisconnectCause.TRANSPORT_ERROR, error.message)
            return
        }
        synchronized(guard) {
            transport = created
            _profile.value = OppoCompatibilityRegistry.initialProfile(context.candidate, compatibility)
            supportedCommands = null
            customEqualizerCommandSupported = false
            customEqualizerSlots = emptyList()
            spatialSoundSwitchSupported = false
        }
        currentCoroutineContext().ensureActive()
        incomingJob?.cancel()
        transportStateJob?.cancel()
        startCollectors(created)
        try {
            created.open()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            fail(FailureCategory.TRANSPORT, DisconnectCause.TRANSPORT_ERROR, error.message)
            return
        }
        val openState = created.state.value
        if (openState !is TransportState.Open) {
            val failure = (openState as? TransportState.Failed)?.failure
            fail(
                FailureCategory.TRANSPORT,
                failure?.cause ?: DisconnectCause.TRANSPORT_ERROR,
                failure?.detail ?: "transport did not open",
            )
            return
        }
        transition(SessionEvent.TransportOpened)
        if (transportSettleDelayMillis > 0) delay(transportSettleDelayMillis)

        val supportReply = sendAndAwait(OppoMessageCodec.encode(OppoCommand.QUERY_NOTIFICATION_SUPPORT))
        val notificationIds = supportReply?.let(OppoNotificationSupportParser::parse)
        if (notificationIds == null) {
            fail(
                FailureCategory.HANDSHAKE,
                DisconnectCause.PROTOCOL_ERROR,
                "notification-support handshake timed out or was rejected",
            )
            created.close(DisconnectCause.PROTOCOL_ERROR)
            return
        }
        transition(SessionEvent.HandshakeCompleted)

        val wantedNotifications = notificationIds.filter { it < 0xF0 }
        if (wantedNotifications.isNotEmpty()) {
            writeOnly(
                OppoMessageCodec.encode(
                    OppoCommand.SUBSCRIBE_NOTIFICATION_BATCH,
                    payload = OppoNotificationSupportParser.subscribePayload(wantedNotifications),
                ),
            )
        }

        val verified = mutableSetOf<FeatureId>()
        val writable = mutableSetOf<FeatureId>()
        val refuted = mutableSetOf<FeatureId>()
        syncCapabilities(verified, writable, refuted)
        if (verified.isEmpty()) {
            fail(
                FailureCategory.CAPABILITY,
                DisconnectCause.PROTOCOL_ERROR,
                "initial state synchronization produced no usable report",
            )
            created.close(DisconnectCause.PROTOCOL_ERROR)
            return
        }
        synchronized(guard) {
            _profile.value = OppoCompatibilityRegistry.withEvidence(
                requireNotNull(_profile.value),
                verified = verified,
                writable = writable,
                refuted = refuted,
                firmware = _state.value.firmware,
            )
        }
        transition(SessionEvent.CapabilitiesLoaded)
        transition(SessionEvent.InitialStateSynchronized)
    }

    override suspend fun refresh(featureIds: Set<FeatureId>) {
        val owner = _connection.value
        if (owner.isProtocolReady) {
            try {
                transaction(owner) { refreshOwned(featureIds) }
            } catch (_: DisconnectedTransaction) {
                currentCoroutineContext().ensureActive()
            }
        }
    }

    private suspend fun refreshOwned(featureIds: Set<FeatureId>) {
        val requested = featureIds.ifEmpty { DEFAULT_REFRESH_FEATURES }
        packetBuilder().queryPackets(requested).forEach { sendAndAwait(it) }
    }

    override suspend fun execute(command: FeatureCommand, requestId: RequestId?): OperationResult {
        val id = requestId ?: nextRequestId()
        val owner = _connection.value
        val result = try {
            if (!owner.isProtocolReady) {
                OperationResult.failed(id, FailureReason.NOT_CONNECTED, "session is not ready")
            } else {
                transaction(owner) {
                    when (command) {
                        FeatureCommand.RefreshAll -> {
                            refreshOwned(emptySet())
                            OperationResult(id, OperationPhase.REFRESH_COMPLETED)
                        }
                        is FeatureCommand.Refresh -> {
                            refreshOwned(setOf(command.featureId))
                            OperationResult(id, OperationPhase.REFRESH_COMPLETED)
                        }
                        else -> writeOwned(id, command)
                    }
                } ?: OperationResult.failed(id, FailureReason.GENERATION_INVALIDATED)
            }
        } catch (_: DisconnectedTransaction) {
            OperationResult(id, OperationPhase.CANCELLED, FailureReason.GENERATION_INVALIDATED)
        } catch (cancelled: CancellationException) {
            emit(id, command, OperationPhase.CANCELLED, FailureReason.CANCELLED, generation = owner.generationId)
            throw cancelled
        }
        emit(id, command, result.phase, result.failure, result.detail, owner.generationId)
        return result
    }

    private suspend fun writeOwned(id: RequestId, command: FeatureCommand): OperationResult {
        val feature = command.featureId
            ?: return OperationResult.failed(id, FailureReason.NOT_SUPPORTED, "extension is not supported")
        val packets = synchronized(guard) {
            val capability = _profile.value?.capability(feature)
            if (capability?.isWritable != true) {
                val reason = if (capability?.canWrite == true) FailureReason.NOT_WRITABLE else FailureReason.NOT_SUPPORTED
                return OperationResult.failed(id, reason, "feature is not writable")
            }
            val builder = packetBuilder()
            if (!builder.isValueSupported(command)) {
                return OperationResult.failed(id, FailureReason.NOT_SUPPORTED, "value is not supported")
            }
            builder
        }
        val writes = packets.packetsFor(command)
            ?: return OperationResult.failed(id, FailureReason.VALUE_OUT_OF_RANGE, "invalid value")
        if (writes.any { !packets.hasCommandEvidence(requireNotNull(OppoMessageCodec.decode(it)).command) }) {
            return OperationResult.failed(id, FailureReason.NOT_WRITABLE, "device did not advertise the write command")
        }
        val queries = packets.readbackPackets(command)
        val notification = if (queries.isEmpty()) NotificationWaiter(command, CompletableDeferred()) else null
        synchronized(guard) {
            notificationWaiter = notification
            apply(StateUpdate.LocalPending(command, clock()))
        }
        try {
            emit(id, command, OperationPhase.QUEUED)
            for (packet in writes) {
                emit(id, command, OperationPhase.SENT)
                val response = sendAndAwait(
                    packet,
                    onWritten = { emit(id, command, OperationPhase.TRANSPORT_ACKNOWLEDGED) },
                ) ?: return timeout(id, "device acknowledgement timed out")
                if (!response.isSuccess) {
                    return OperationResult.failed(id, FailureReason.DEVICE_REJECTED, "device rejected status=${response.status}")
                }
                emit(id, command, OperationPhase.DEVICE_ACCEPTED)
            }
            if (notification != null) {
                return if (withTimeoutOrNull(confirmationTimeoutMillis) { notification.confirmed.await() } != null) {
                    OperationResult(id, OperationPhase.STATE_CONFIRMED)
                } else timeout(id, "accepted write produced no matching notification")
            }

            val replies = queries.map { sendAndAwait(it, feature) }
            if (replies.any { it?.isSuccess != true }) {
                return timeout(id, "accepted write produced no complete readback")
            }
            val reports = replies.filterNotNull().flatMap { OppoReports.decodeReports(it, compatibility) }
            val slots = replies.filterNotNull().firstNotNullOfOrNull(OppoCustomEqualizerFeature::parse)
            return if (OppoReports.confirms(command, reports, slots, packets.customEqualizerSlots)) {
                OperationResult(id, OperationPhase.READ_BACK_CONFIRMED)
            } else timeout(id, "readback did not confirm the requested value")
        } finally {
            synchronized(guard) {
                notificationWaiter = null
                apply(StateUpdate.PendingAbandoned(feature, clock()))
            }
        }
    }

    private fun timeout(id: RequestId, detail: String) =
        OperationResult(id, OperationPhase.TIMED_OUT, FailureReason.TIMEOUT, detail)

    private suspend fun <T> transaction(owner: SessionState, block: suspend (ByteTransport) -> T): T? =
        transactionMutex.withLock {
            coroutineScope {
                val active = synchronized(guard) {
                    if (_connection.value != owner || !owner.isProtocolReady) return@coroutineScope null
                    val current = transport ?: return@coroutineScope null
                    transactionJob = coroutineContext[Job]
                    current
                }
                try {
                    block(active)
                } finally {
                    synchronized(guard) { transactionJob = null }
                }
            }
        }

    override suspend fun disconnect(cause: DisconnectCause) {
        val jobs = synchronized(guard) {
            if (_connection.value is SessionState.Idle || _connection.value is SessionState.Disconnecting) return
            transition(SessionEvent.DisconnectRequested)
            listOfNotNull(connectJob, transactionJob)
        }
        jobs.forEach { it.cancel(DisconnectedTransaction()) }
        withContext(NonCancellable) {
            lifecycleMutex.withLock {
                val active = synchronized(guard) {
                    val current = transport
                    transport = null
                    apply(StateUpdate.Disconnected(clock()))
                    current
                }
                incomingJob?.cancel()
                transportStateJob?.cancel()
                try {
                    active?.close(cause)
                } finally {
                    transition(SessionEvent.Disconnected(cause))
                }
            }
        }
    }

    /** Debug-only facade entry; callers remain responsible for release gating. */
    suspend fun sendDebugFrame(bytes: ByteArray, mayWrite: () -> Boolean = { true }): TransportWriteResult {
        val owner = _connection.value
        return try {
            transaction(owner) { active ->
                if (!mayWrite()) return@transaction null
                _events.tryEmit(OppoSessionEvent.TxFrame(bytes.copyOf()))
                active.write(bytes)
            }
        } catch (_: DisconnectedTransaction) {
            currentCoroutineContext().ensureActive()
            null
        } ?: TransportWriteResult.Rejected(
            moe.chenxy.headphones.core.transport.TransportFailure(
                DisconnectCause.TRANSPORT_ERROR,
                "session transport is absent or no longer ready",
            ),
        )
    }

    private fun packetBuilder() = synchronized(guard) {
        OppoPackets(compatibility, _profile.value, supportedCommands, customEqualizerSlots, spatialSoundSwitchSupported)
    }

    private fun startCollectors(active: ByteTransport) {
        incomingJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val decoder = OppoFrameStreamDecoder()
            active.incoming.collect { chunk ->
                _events.tryEmit(OppoSessionEvent.RawChunk(chunk.copyOf()))
                OppoMessageCodec.decodeStream(decoder, chunk).forEach { handleMessage(active, it) }
            }
        }
        transportStateJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            active.state.collect { state ->
                if (state is TransportState.Failed) {
                    val interrupted = synchronized(guard) {
                        if (transport !== active || !_connection.value.isActive ||
                            _connection.value is SessionState.Disconnecting
                        ) return@collect
                        transition(SessionEvent.Failed(FailureCategory.TRANSPORT, state.failure.cause, state.failure.detail))
                        apply(StateUpdate.Disconnected(clock()))
                        transactionJob
                    }
                    interrupted?.cancel(DisconnectedTransaction())
                }
            }
        }
    }

    private suspend fun syncCapabilities(
        verified: MutableSet<FeatureId>,
        writable: MutableSet<FeatureId>,
        refuted: MutableSet<FeatureId>,
    ) {
        val capabilityReply = sendAndAwait(OppoMessageCodec.encode(OppoCommand.QUERY_CAPABILITY))
        val capabilityBitmap = capabilityReply?.let(OppoCapabilityParser::parse)
        synchronized(guard) {
            supportedCommands = capabilityBitmap?.let(OppoCapabilityParser::commands)
            customEqualizerCommandSupported = hasCommandEvidence(OppoCommand.QUERY_CUSTOM_EQ) &&
                hasCommandEvidence(OppoCommand.SET_CUSTOM_EQ)
        }

        val battery = sendIfSupported(
            OppoCommand.QUERY_BATTERY,
            OppoBatteryFeature.query(),
        )
        if (battery != null && OppoBatteryFeature.parse(battery) != null) {
            verified += FeatureId.BATTERY
        } else if (!canProbe(OppoCommand.QUERY_BATTERY)) {
            refuted += FeatureId.BATTERY
        }

        val anc = sendIfSupported(OppoCommand.QUERY_ANC, OppoNoiseControlFeature.query())
        if (anc != null && OppoNoiseControlFeature.parseNoiseControl(anc, compatibility.ancEncoding) != null) {
            verified += FeatureId.NOISE_CONTROL
            if (hasCommandEvidence(OppoCommand.SET_ANC)) {
                writable += FeatureId.NOISE_CONTROL
            }
        } else if (!canProbe(OppoCommand.QUERY_ANC)) {
            refuted += FeatureId.NOISE_CONTROL
            refuted += FeatureId.TRANSPARENCY_VOCAL_ENHANCEMENT
        }

        val eq = sendIfSupported(OppoCommand.QUERY_EQ, OppoEqualizerFeature.query())
        if (eq != null && OppoEqualizerFeature.parse(eq) != null) {
            verified += FeatureId.EQUALIZER
            if (hasCommandEvidence(OppoCommand.SET_EQ)) writable += FeatureId.EQUALIZER
        } else if (!canProbe(OppoCommand.QUERY_EQ)) {
            refuted += FeatureId.EQUALIZER
        }

        val customEq = sendIfSupported(OppoCommand.QUERY_CUSTOM_EQ, OppoCustomEqualizerFeature.query())
        if (customEq != null && OppoCustomEqualizerFeature.parse(customEq) != null) {
            verified += FeatureId.EQUALIZER
            if (customEqualizerCommandSupported) writable += FeatureId.EQUALIZER
        }

        val batch = sendAndAwait(oppoBatchQuery())
        val values = batch?.let(OppoBatchStatusParser::parse)
        if (values != null) {
            OppoReports.batchFeatures(values).forEach { (feature, present) ->
                if (present) verified += feature else refuted += feature
            }
            synchronized(guard) { spatialSoundSwitchSupported = OppoFeature.SPATIAL_SOUND_SWITCH in values }
            if (hasCommandEvidence(OppoCommand.SET_SWITCH_FEATURE)) {
                setOf(
                    FeatureId.LOW_LATENCY,
                    FeatureId.DUAL_DEVICE_CONNECTION,
                    FeatureId.SPATIAL_SOUND_SWITCH,
                ).filterTo(writable) { it in verified }
            }
        }

        if (hasCommandEvidence(OppoCommand.SET_SPATIAL_AUDIO)) {
            verified += FeatureId.SPATIAL_AUDIO
            writable += FeatureId.SPATIAL_AUDIO
        } else if (_profile.value?.capability(FeatureId.SPATIAL_AUDIO)?.evidence != EvidenceLevel.VERIFIED) {
            refuted += FeatureId.SPATIAL_AUDIO
        }

        val firmware = sendIfSupported(
            OppoCommand.QUERY_FIRMWARE,
            OppoMessageCodec.encode(OppoCommand.QUERY_FIRMWARE),
        )
        if (firmware?.let(OppoFirmwareParser::parse) != null) verified += FeatureId.FIRMWARE_VERSION
        else if (!canProbe(OppoCommand.QUERY_FIRMWARE)) refuted += FeatureId.FIRMWARE_VERSION
    }

    private fun canProbe(command: Int): Boolean = supportedCommands?.contains(command) != false

    private fun hasCommandEvidence(command: Int): Boolean = supportedCommands?.contains(command) == true

    private suspend fun sendIfSupported(command: Int, packet: ByteArray): OppoMessage? =
        if (canProbe(command)) {
            sendAndAwait(packet)
        } else {
            null
        }

    private fun handleMessage(active: ByteTransport, message: OppoMessage) {
        _events.tryEmit(OppoSessionEvent.Message(message))
        val slots = OppoCustomEqualizerFeature.parse(message)
        val reports = OppoReports.decodeReports(message, compatibility)
        val wear = OppoWearParser.parse(message)
        val smart = OppoReports.parseSmartAncLevel(message)
        synchronized(guard) {
            if (transport !== active || !_connection.value.isActive ||
                _connection.value is SessionState.Disconnecting
            ) return
            val matched = responseWaiter?.takeIf { matchesOppoResponse(it.request, message) && !it.deferred.isCompleted }
            if (message.isResponse && matched == null) return
            val source = when (message.command) {
                OppoCommand.NOTIFICATION_EVENT, OppoCommand.SPATIAL_AUDIO_NOTIFICATION,
                OppoCommand.EQ_PRESET_NOTIFICATION -> ValueSource.NOTIFICATION
                else -> ValueSource.QUERY_RESPONSE
            }
            val now = clock()
            if (slots != null) {
                customEqualizerSlots = slots
                _profile.value = _profile.value?.let {
                    OppoReports.reconcileSlots(it, slots, customEqualizerCommandSupported)
                }
            }
            val updates = buildList {
                for (report in reports) {
                    val feature = OppoReports.featureOf(report)
                    // ANC GET can verify an existing voice-focus write without promoting support.
                    val voiceFocusQuery = feature == FeatureId.TRANSPARENCY_VOCAL_ENHANCEMENT &&
                        message.command == OppoCommand.responseOf(OppoCommand.QUERY_ANC)
                    if (feature != null && !voiceFocusQuery) {
                        _profile.value = _profile.value?.let {
                            OppoReports.promoteReportedFeature(it, feature, report, supportedCommands)
                        }
                    }
                    add(StateUpdate.DeviceReported(
                        report,
                        if (matched?.readback != null && matched.readback == feature) ValueSource.READ_BACK else source,
                        now,
                    ))
                    if (report is DeviceReport.Firmware) _profile.value = _profile.value?.copy(firmware = report.version)
                }
                if (wear != null) {
                    add(StateUpdate.DeviceReported(OppoDomainMapper.toWearReport(wear), ValueSource.NOTIFICATION, now))
                    _profile.value = _profile.value?.let {
                        OppoCompatibilityRegistry.withEvidence(it, verified = setOf(FeatureId.WEAR_DETECTION), firmware = it.firmware)
                    }
                }
            }
            var reduced = HeadphoneStateReducer.reduceAll(_state.value, updates)
            if (slots != null) reduced = OppoReports.reduceSlots(
                reduced, slots, if (matched?.readback == FeatureId.EQUALIZER) ValueSource.READ_BACK else source, now,
            )
            if (smart != null) reduced = reduced.copy(noiseControlActiveMode = smart)
            _state.value = reduced
            notificationWaiter?.takeIf {
                message.command == OppoCommand.SPATIAL_AUDIO_NOTIFICATION &&
                    OppoReports.confirms(it.command, reports, null)
            }?.confirmed?.complete(Unit)
            matched?.deferred?.complete(message)
        }
        if (wear != null) _events.tryEmit(OppoSessionEvent.WearReport(wear))
        if (slots == null && reports.isEmpty() && wear == null && smart == null &&
            message.requestCommand !in STATUS_ONLY_COMMANDS
        ) _events.tryEmit(OppoSessionEvent.UnknownMessage(message))
    }

    private suspend fun sendAndAwait(
        packet: ByteArray,
        readback: FeatureId? = null,
        onWritten: () -> Unit = {},
    ): OppoMessage? {
        currentCoroutineContext().ensureActive()
        val active = transport?.takeIf { it.state.value is TransportState.Open } ?: return null
        val template = requireNotNull(OppoMessageCodec.decode(packet))
        val deferred = CompletableDeferred<OppoMessage>()
        val waiter = synchronized(guard) {
            if (transport !== active || !_connection.value.isActive ||
                _connection.value is SessionState.Disconnecting
            ) return null
            check(responseWaiter == null) { "only one OPPO request may await a response" }
            sequence = (sequence + 1) and 0xFF
            val bytes = OppoMessageCodec.encode(template.command, sequence, template.payload)
            ResponseWaiter(template.copy(sequence = sequence, raw = bytes), readback, deferred).also {
                responseWaiter = it
            }
        }
        return try {
            val bytes = waiter.request.raw
            _events.tryEmit(OppoSessionEvent.TxFrame(bytes.copyOf()))
            when (active.write(bytes)) {
                TransportWriteResult.Written -> onWritten()
                is TransportWriteResult.Rejected -> return null
            }
            withTimeoutOrNull(responseTimeoutMillis) { deferred.await() }
        } finally {
            synchronized(guard) {
                if (responseWaiter === waiter) responseWaiter = null
            }
        }
    }

    private suspend fun writeOnly(packet: ByteArray): Boolean {
        currentCoroutineContext().ensureActive()
        val active = transport?.takeIf { it.state.value is TransportState.Open } ?: return false
        _events.tryEmit(OppoSessionEvent.TxFrame(packet.copyOf()))
        return active.write(packet) is TransportWriteResult.Written
    }

    private fun apply(update: StateUpdate) = synchronized(guard) {
        _state.value = HeadphoneStateReducer.reduce(_state.value, update)
    }

    private fun transition(event: SessionEvent) = synchronized(guard) {
        if (_connection.value !is SessionState.Disconnecting || event is SessionEvent.Disconnected) {
            _connection.value = machine.onEvent(event)
        }
    }

    private fun fail(category: FailureCategory, cause: DisconnectCause, detail: String?) {
        transition(SessionEvent.Failed(category, cause, detail))
    }

    private fun nextRequestId(): RequestId =
        RequestId("oppo-${requestCounter.incrementAndGet()}")

    private fun emit(
        requestId: RequestId,
        command: FeatureCommand,
        phase: OperationPhase,
        failure: FailureReason? = null,
        detail: String? = null,
        generation: Long = _connection.value.generationId,
    ) {
        val event = OperationEvent(requestId, command, phase, clock(), generation, failure, detail)
        // Preserve operation delivery even if a subscriber exhausts the flow buffer.
        if (!_operations.tryEmit(event)) {
            scope.launch(start = CoroutineStart.UNDISPATCHED) { _operations.emit(event) }
        }
    }

    private class DisconnectedTransaction : CancellationException("OPPO transport invalidated")

    private data class ResponseWaiter(
        val request: OppoMessage,
        val readback: FeatureId?,
        val deferred: CompletableDeferred<OppoMessage>,
    )

    private data class NotificationWaiter(val command: FeatureCommand, val confirmed: CompletableDeferred<Unit>)

    companion object {
        const val OPPO_SPP_UUID = "0000079A-D102-11E1-9B23-00025B00A5A5"
        const val DEFAULT_RESPONSE_TIMEOUT_MS = 1_500L
        const val DEFAULT_CONFIRMATION_TIMEOUT_MS = 1_000L
        const val DEFAULT_TRANSPORT_SETTLE_DELAY_MS = 300L

        private val STATUS_ONLY_COMMANDS = setOf(
            OppoCommand.QUERY_NOTIFICATION_SUPPORT, OppoCommand.QUERY_CAPABILITY,
            OppoCommand.SUBSCRIBE_NOTIFICATION_BATCH, OppoCommand.SET_SWITCH_FEATURE,
            OppoCommand.SET_ANC, OppoCommand.SET_EQ, OppoCommand.SET_CUSTOM_EQ, OppoCommand.SET_SPATIAL_AUDIO,
        )

        private val DEFAULT_REFRESH_FEATURES = setOf(
            FeatureId.BATTERY,
            FeatureId.NOISE_CONTROL,
            FeatureId.EQUALIZER,
            FeatureId.LOW_LATENCY,
            FeatureId.SPATIAL_SOUND_SWITCH,
            FeatureId.DUAL_DEVICE_CONNECTION,
        )

    }
}
