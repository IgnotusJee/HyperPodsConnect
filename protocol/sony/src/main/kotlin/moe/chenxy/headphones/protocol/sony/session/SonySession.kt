package moe.chenxy.headphones.protocol.sony.session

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
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import moe.chenxy.headphones.core.device.DeviceCandidate
import moe.chenxy.headphones.core.device.TransportKind
import moe.chenxy.headphones.core.driver.DriverSessionContext
import moe.chenxy.headphones.core.driver.HeadphoneSession
import moe.chenxy.headphones.core.feature.DeviceProfile
import moe.chenxy.headphones.core.feature.DeviceReport
import moe.chenxy.headphones.core.feature.FeatureId
import moe.chenxy.headphones.core.feature.HeadphoneState
import moe.chenxy.headphones.core.feature.HeadphoneStateReducer
import moe.chenxy.headphones.core.feature.NoiseControlMode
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
import moe.chenxy.headphones.protocol.sony.feature.SonyHandshake
import moe.chenxy.headphones.protocol.sony.feature.SonyProtocolGeneration
import moe.chenxy.headphones.protocol.sony.feature.SonyProtocolInfo
import moe.chenxy.headphones.protocol.sony.feature.SonySupportInfo
import moe.chenxy.headphones.protocol.sony.feature.battery.SonyBatteryFeature
import moe.chenxy.headphones.protocol.sony.feature.battery.SonyBatteryType
import moe.chenxy.headphones.protocol.sony.feature.equalizer.SonyEqualizerFeature
import moe.chenxy.headphones.protocol.sony.feature.equalizer.SonyEqualizerState
import moe.chenxy.headphones.protocol.sony.feature.equalizer.SonyV1EqualizerFeature
import moe.chenxy.headphones.protocol.sony.feature.noisecontrol.SonyNoiseControlFeature
import moe.chenxy.headphones.protocol.sony.feature.noisecontrol.SonyNoiseControlState
import moe.chenxy.headphones.protocol.sony.feature.noisecontrol.SonyV1NoiseControlFeature
import moe.chenxy.headphones.protocol.sony.feature.wearing.SonyAutoPlayWearingFeature
import moe.chenxy.headphones.protocol.sony.feature.wearing.SonyWearingFeature
import moe.chenxy.headphones.protocol.sony.frame.TandemDecodeResult
import moe.chenxy.headphones.protocol.sony.frame.TandemFrame
import moe.chenxy.headphones.protocol.sony.frame.TandemStreamDecoder
import moe.chenxy.headphones.protocol.sony.message.SonyCommand
import moe.chenxy.headphones.protocol.sony.message.SonyCommandTable
import moe.chenxy.headphones.protocol.sony.message.SonyDataType
import moe.chenxy.headphones.protocol.sony.message.SonyDeviceInfoType
import moe.chenxy.headphones.protocol.sony.message.SonyMdrMessage
import moe.chenxy.headphones.protocol.sony.profile.SonyProfile

sealed interface SonySessionEvent {
    data class TxFrame(val bytes: ByteArray) : SonySessionEvent
    data class RxChunk(val bytes: ByteArray) : SonySessionEvent
    data class RxFrame(val frame: TandemFrame) : SonySessionEvent
    data class DecodeRejected(val reason: String) : SonySessionEvent
    data class AutoPlayTx(val bytes: ByteArray) : SonySessionEvent
    data class AutoPlayRx(val bytes: ByteArray) : SonySessionEvent
    data class AutoPlayUnavailable(val detail: String) : SonySessionEvent
}

/**
 * Sony Tandem session shared by Classic SPP and BLE GATT.
 *
 * Writes are limited to exact dynamic-evidence profiles in [SonyProfile].
 * EQ writes require explicit GET confirmation. NC/ASM may confirm from a matching notification.
 */
class SonySession(
    private val context: DriverSessionContext,
    private val responseTimeoutMillis: Long = DEFAULT_RESPONSE_TIMEOUT_MS,
    private val transportSettleDelayMillis: Long = DEFAULT_TRANSPORT_SETTLE_DELAY_MS,
    private val clock: () -> Long = System::currentTimeMillis,
) : HeadphoneSession {
    private val transportRoute = resolveTransport(context.candidate)
    private val machine = SessionMachine(
        SessionState.Idle(context.candidate.identity.id, generationId = 0),
    )
    private val _connection = MutableStateFlow(machine.state)
    override val connection: StateFlow<SessionState> = _connection.asStateFlow()
    private val _profile = MutableStateFlow<DeviceProfile?>(
        SonyProfile.initial(
            context.candidate,
            transportRoute?.kind ?: TransportKind.CLASSIC_SPP,
            transportRoute?.label ?: "unresolved",
        ),
    )
    override val profile: StateFlow<DeviceProfile?> = _profile.asStateFlow()
    private val _state = MutableStateFlow(HeadphoneState())
    override val state: StateFlow<HeadphoneState> = _state.asStateFlow()
    private val _diagnostics = MutableStateFlow<Map<String, String>>(emptyMap())
    internal val diagnostics: StateFlow<Map<String, String>> = _diagnostics.asStateFlow()
    private val _operations = MutableSharedFlow<OperationEvent>(
        extraBufferCapacity = 64,
    )
    override val operations: Flow<OperationEvent> = _operations.asSharedFlow()
    private val _events = MutableSharedFlow<SonySessionEvent>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val events: Flow<SonySessionEvent> = _events.asSharedFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lifecycleMutex = Mutex()
    private val primaryMutex = Mutex()
    private val autoPlayMutex = Mutex()
    // RX and both lanes share state under this short, non-suspending guard.
    private val guard = Any()
    private val laneJobs = mutableMapOf<Lane, Job>()
    private var connectJob: Job? = null
    private val requestCounter = AtomicLong()
    @Volatile
    private var transport: ByteTransport? = null
    private var incomingJob: Job? = null
    private var transportStateJob: Job? = null
    private var autoPlayTransport: ByteTransport? = null
    private var autoPlayIncomingJob: Job? = null
    private var outgoingSequence = 0

    private var ackWaiter: AckWaiter? = null

    private var responseWaiter: ResponseWaiter? = null

    private var autoPlayResponseWaiter: AutoPlayResponseWaiter? = null

    @Volatile
    private var autoPlayWearingActive = false

    private var protocolInfo: SonyProtocolInfo? = null
    private var supportInfo: SonySupportInfo? = null
    @Volatile
    private var controls = SonyControls()
    private val observedBatteryTypes = linkedSetOf<SonyBatteryType>()

    private var noiseControlState: SonyNoiseControlState? = null
    private var equalizerState: SonyEqualizerState? = null

    override suspend fun connect() {
        try {
            val owner = lifecycleMutex.withLock {
                coroutineScope {
                    synchronized(guard) {
                        if (_connection.value.isActive) return@coroutineScope null
                        connectJob = coroutineContext[Job]
                        transition(SessionEvent.ConnectRequested)
                    }
                    try {
                        primaryMutex.withLock { establishPrimary() }
                    } finally {
                        synchronized(guard) { connectJob = null }
                    }
                }
            } ?: return

            // Auto Play discovery and initialization are owned by its own lane.
            transaction(owner, Lane.AUTO_PLAY) { connectAutoPlayWearing(owner) }
        } catch (_: DisconnectedTransaction) {
            currentCoroutineContext().ensureActive()
        }
    }

    private suspend fun establishPrimary(): SessionState? {
        val generation = _connection.value.generationId
        val route = transportRoute
        if (route == null) {
            transition(
                SessionEvent.DetectionFailed(
                    "Sony hint has neither an advertised SPP UUID nor a bonded GATT validation route",
                ),
            )
            return null
        }
        transition(SessionEvent.DetectionSucceeded(route.kind))
        val created = try {
            context.transportFactory.create(
                context.candidate.identity,
                route.spec,
            )
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            fail(FailureCategory.TRANSPORT, DisconnectCause.TRANSPORT_ERROR, error.message)
            return null
        }
        synchronized(guard) {
            transport = created
            outgoingSequence = 0
            protocolInfo = null
            supportInfo = null
            controls = SonyControls()
            observedBatteryTypes.clear()
            noiseControlState = null
            equalizerState = null
        }
        incomingJob?.cancel()
        transportStateJob?.cancel()
        currentCoroutineContext().ensureActive()
        startCollectors(created, generation)
        try {
            created.open()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            fail(FailureCategory.TRANSPORT, DisconnectCause.TRANSPORT_ERROR, error.message)
            return null
        }
        val open = created.state.value
        if (open !is TransportState.Open) {
            val failure = (open as? TransportState.Failed)?.failure
            fail(
                FailureCategory.TRANSPORT,
                failure?.cause ?: DisconnectCause.TRANSPORT_ERROR,
                failure?.detail ?: "transport did not open",
            )
            return null
        }
        transition(SessionEvent.TransportOpened)
        if (transportSettleDelayMillis > 0) delay(transportSettleDelayMillis)

        var protocol: SonyProtocolInfo? = null
        repeat(INITIAL_PROTOCOL_ATTEMPTS) {
            if (protocol == null) {
                protocol = exchange(
                    SonyHandshake.getProtocolInfo(),
                    expectedCommand = SonyCommand.CONNECT_RET_PROTOCOL_INFO,
                )?.let(SonyHandshake::parseProtocolInfo)
            }
        }
        if (protocol == null) {
            failAndClose(created, FailureCategory.HANDSHAKE, "protocol-info handshake failed")
            return null
        }
        synchronized(guard) {
            protocolInfo = protocol
            controls = SonyControls(generation = protocol.generation)
        }
        transition(SessionEvent.HandshakeCompleted)

        val capability = exchange(
            SonyHandshake.getCapabilityInfo(),
            SonyCommand.CONNECT_RET_CAPABILITY_INFO,
        )?.let(SonyHandshake::parseCapabilityInfo)
        val model = exchange(
            SonyHandshake.getDeviceInfo(SonyDeviceInfoType.MODEL_NAME),
            SonyCommand.CONNECT_RET_DEVICE_INFO,
            responsePredicate = { SonyHandshake.matchesDeviceInfo(it, SonyDeviceInfoType.MODEL_NAME) },
        )?.let { SonyHandshake.parseDeviceInfo(it, SonyDeviceInfoType.MODEL_NAME) }
        val firmware = exchange(
            SonyHandshake.getDeviceInfo(SonyDeviceInfoType.FIRMWARE_VERSION),
            SonyCommand.CONNECT_RET_DEVICE_INFO,
            responsePredicate = { SonyHandshake.matchesDeviceInfo(it, SonyDeviceInfoType.FIRMWARE_VERSION) },
        )?.let { SonyHandshake.parseDeviceInfo(it, SonyDeviceInfoType.FIRMWARE_VERSION) }
        val seriesAndColor = exchange(
            SonyHandshake.getDeviceInfo(SonyDeviceInfoType.SERIES_AND_COLOR),
            SonyCommand.CONNECT_RET_DEVICE_INFO,
            responsePredicate = { SonyHandshake.matchesDeviceInfo(it, SonyDeviceInfoType.SERIES_AND_COLOR) },
        )?.let(SonyHandshake::parseSeriesAndColor)
        val support = exchange(
            SonyHandshake.getSupportFunction(),
            SonyCommand.CONNECT_RET_SUPPORT_FUNCTION,
        )?.let { SonyHandshake.parseSupportFunction(protocol.generation, it) }
        if (capability == null || model == null || firmware == null || support == null) {
            failAndClose(
                created,
                FailureCategory.CAPABILITY,
                "Sony read-only evidence incomplete (capability/model/firmware/support)",
            )
            return null
        }
        synchronized(guard) {
            supportInfo = support
            apply(StateUpdate.DeviceReported(DeviceReport.Firmware(firmware), ValueSource.QUERY_RESPONSE, clock()))
            _state.value = _state.value.copy(deviceColorId = seriesAndColor?.let { "0x%02X".format(it.colorCode) })
            _diagnostics.value = sonyHandshakeDiagnostics(route.kind, protocol, capability, support, seriesAndColor)
        }
        transition(SessionEvent.CapabilitiesLoaded)

        var batteryObserved = false
        SonyProfile.batteryTypes(protocol, support).forEach { type ->
            val response = exchange(
                SonyBatteryFeature.query(protocol.generation, type),
                expectedCommand = sonyBatteryResponse(protocol.generation),
                responsePredicate = { sonyBatteryMatches(it, type) },
            )
            if (response?.let { SonyBatteryFeature.parse(protocol.generation, it) } != null) {
                batteryObserved = true
                observedBatteryTypes += type
            }
        }
        if (!batteryObserved) {
            failAndClose(created, FailureCategory.CAPABILITY, "initial Sony battery read failed")
            return null
        }
        var noiseControlObserved = false
        var equalizerObserved = false
        val tableWearingObserved = if (SonyProfile.shouldQueryWearing(protocol, support)) {
            exchange(
                SonyWearingFeature.query(),
                SonyCommand.SYSTEM_RET_STATUS,
                table = SonyCommandTable.TABLE2,
                responsePredicate = SonyWearingFeature::matches,
            )?.let(SonyWearingFeature::parse) != null
        } else {
            false
        }
        val shouldConnectAutoPlayWearing =
            SonyProfile.shouldQueryAutoPlayWearing(route.kind, protocol, support)
        if (SonyProfile.shouldQueryNoiseControl(protocol, support)) {
            val capability = exchange(
                SonyNoiseControlFeature.queryCapability(),
                SonyCommand.NCASM_RET_CAPABILITY,
                responsePredicate = SonyNoiseControlFeature::capabilityMatches,
            )?.let(SonyNoiseControlFeature::parseCapability)
            controls = controls.copy(v2NoiseControlCapability = capability)
            val statusEnabled = if (capability != null) {
                exchange(
                    SonyNoiseControlFeature.queryStatus(),
                    SonyCommand.NCASM_RET_STATUS,
                    responsePredicate = SonyNoiseControlFeature::statusMatches,
                )?.let(SonyNoiseControlFeature::parseStatusEnabled) == true
            } else {
                false
            }
            if (statusEnabled) {
                val response = exchange(
                    SonyNoiseControlFeature.query(),
                    SonyCommand.NCASM_RET_PARAM,
                    responsePredicate = SonyNoiseControlFeature::matches,
                )
                noiseControlObserved = response?.let(SonyNoiseControlFeature::parse) != null
            }
        } else if (SonyProfile.shouldQueryV1NoiseControl(protocol)) {
            val v1Capability = exchange(
                SonyV1NoiseControlFeature.queryCapability(),
                SonyCommand.NCASM_RET_CAPABILITY,
                responsePredicate = SonyV1NoiseControlFeature::capabilityMatches,
            )?.let(SonyV1NoiseControlFeature::parseCapability)
            controls = controls.copy(v1NoiseControlCapability = v1Capability)
            if (v1Capability != null) {
                noiseControlObserved = exchange(
                    SonyV1NoiseControlFeature.query(),
                    SonyCommand.NCASM_RET_PARAM,
                    responsePredicate = SonyV1NoiseControlFeature::matches,
                )?.let { SonyV1NoiseControlFeature.parse(it, v1Capability) } != null
            }
        }
        if (SonyProfile.shouldQueryEqualizer(protocol)) {
            val v2Capability = exchange(
                SonyEqualizerFeature.queryCapability(),
                SonyCommand.EQEBB_RET_CAPABILITY,
                responsePredicate = SonyEqualizerFeature::capabilityMatches,
            )?.let(SonyEqualizerFeature::parseCapability)
            controls = controls.copy(v2EqualizerCapability = v2Capability)
            if (v2Capability != null) {
                equalizerObserved = exchange(
                    SonyEqualizerFeature.query(),
                    SonyCommand.EQEBB_RET_PARAM,
                    responsePredicate = SonyEqualizerFeature::matches,
                )?.let { SonyEqualizerFeature.parse(it, v2Capability) } != null
            }
        } else if (SonyProfile.shouldQueryV1Equalizer(protocol)) {
            val v1Capability = exchange(
                SonyV1EqualizerFeature.queryCapability(),
                SonyCommand.EQEBB_RET_CAPABILITY,
                responsePredicate = SonyV1EqualizerFeature::capabilityMatches,
            )?.let(SonyV1EqualizerFeature::parseCapability)
            controls = controls.copy(v1EqualizerCapability = v1Capability)
            if (v1Capability != null) {
                equalizerObserved = exchange(
                    SonyV1EqualizerFeature.query(),
                    SonyCommand.EQEBB_RET_PARAM,
                    responsePredicate = SonyV1EqualizerFeature::matches,
                )?.let { SonyV1EqualizerFeature.parse(it, v1Capability) } != null
            }
        }
        return synchronized(guard) {
            if (_connection.value !is SessionState.SynchronizingState) return@synchronized null
            _profile.value = sonyVerifiedProfile(
                requireNotNull(_profile.value), protocol, model, firmware, support,
                controls, noiseControlObserved, equalizerObserved,
                tableWearingObserved, _state.value.batteries.keys,
            )
            transition(SessionEvent.InitialStateSynchronized)
            _connection.value.takeIf { shouldConnectAutoPlayWearing }
        }
    }

    override suspend fun refresh(featureIds: Set<FeatureId>) {
        val owner = _connection.value
        if (owner.isProtocolReady) {
            try {
                refreshLanes(owner, featureIds)
            } catch (_: DisconnectedTransaction) {
                currentCoroutineContext().ensureActive()
            }
        }
    }

    private suspend fun refreshLanes(owner: SessionState, featureIds: Set<FeatureId>): Boolean {
        val requested = featureIds.ifEmpty { _profile.value?.features?.keys.orEmpty() }
        val usesTableWearing = synchronized(guard) {
            val protocol = protocolInfo
            val support = supportInfo
            FeatureId.WEAR_DETECTION in requested && protocol != null && support != null &&
                SonyProfile.shouldQueryWearing(protocol, support)
        }
        if (usesTableWearing || requested.any { it != FeatureId.WEAR_DETECTION }) {
            transaction(owner, Lane.PRIMARY) { refreshPrimary(requested) } ?: return false
        }
        if (FeatureId.WEAR_DETECTION in requested && autoPlayWearingActive) {
            return transaction(owner, Lane.AUTO_PLAY) {
                if (autoPlayWearingActive) {
                    autoPlayExchange(owner, SonyAutoPlayWearingFeature.query(), SonyAutoPlayWearingFeature.HEADPHONE_STATUS_MESSAGE)
                }
                true
            } ?: false
        }
        return _connection.value == owner
    }

    private suspend fun refreshPrimary(requested: Set<FeatureId>) {
        val protocol = protocolInfo ?: return
        val support = supportInfo ?: return
        val codec = controls
        if (FeatureId.FIRMWARE_VERSION in requested) {
            exchange(
                SonyHandshake.getDeviceInfo(SonyDeviceInfoType.FIRMWARE_VERSION),
                SonyCommand.CONNECT_RET_DEVICE_INFO,
                responsePredicate = { SonyHandshake.matchesDeviceInfo(it, SonyDeviceInfoType.FIRMWARE_VERSION) },
            )
        }
        if (FeatureId.BATTERY in requested) {
            observedBatteryTypes.forEach { type ->
                exchange(
                    SonyBatteryFeature.query(protocol.generation, type),
                    sonyBatteryResponse(protocol.generation),
                    responsePredicate = { sonyBatteryMatches(it, type) },
                )
            }
        }
        if (requested.any { it in NOISE_CONTROL_FEATURES } &&
            (protocol.generation == SonyProtocolGeneration.V2 || codec.v1NoiseControlCapability != null)
        ) {
            exchange(codec.noiseControlQuery(), SonyCommand.NCASM_RET_PARAM, responsePredicate = codec::noiseControlMatches)
        }
        if (FeatureId.WEAR_DETECTION in requested &&
            _profile.value?.capability(FeatureId.WEAR_DETECTION)?.canRead == true &&
            SonyProfile.shouldQueryWearing(protocol, support)
        ) {
            exchange(
                SonyWearingFeature.query(), SonyCommand.SYSTEM_RET_STATUS,
                table = SonyCommandTable.TABLE2, responsePredicate = SonyWearingFeature::matches,
            )
        }
        if (FeatureId.EQUALIZER in requested &&
            (codec.v1EqualizerCapability != null || codec.v2EqualizerCapability != null)
        ) {
            exchange(codec.equalizerQuery(), SonyCommand.EQEBB_RET_PARAM, responsePredicate = codec::equalizerMatches)
        }
    }

    override suspend fun execute(command: FeatureCommand, requestId: RequestId?): OperationResult {
        val id = requestId ?: RequestId("sony-${requestCounter.incrementAndGet()}")
        val owner = _connection.value
        val result = try {
            if (!owner.isProtocolReady) {
                OperationResult.failed(id, FailureReason.NOT_CONNECTED, "Sony session is not ready")
            } else when (command) {
                FeatureCommand.RefreshAll -> refreshResult(id, refreshLanes(owner, emptySet()))
                is FeatureCommand.Refresh -> refreshResult(id, refreshLanes(owner, setOf(command.featureId)))
                else -> transaction(owner, Lane.PRIMARY) { writeOwned(id, command) }
                    ?: OperationResult.failed(id, FailureReason.GENERATION_INVALIDATED)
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

    private fun refreshResult(id: RequestId, completed: Boolean): OperationResult =
        if (completed) OperationResult(id, OperationPhase.REFRESH_COMPLETED)
        else OperationResult.failed(id, FailureReason.GENERATION_INVALIDATED)

    private suspend fun <T> transaction(owner: SessionState, lane: Lane, block: suspend () -> T): T? {
        val mutex = if (lane == Lane.PRIMARY) primaryMutex else autoPlayMutex
        return mutex.withLock {
            coroutineScope {
                synchronized(guard) {
                    if (!owner.isProtocolReady || _connection.value != owner || transport == null) return@coroutineScope null
                    laneJobs[lane] = requireNotNull(coroutineContext[Job])
                }
                try {
                    block()
                } finally {
                    synchronized(guard) { laneJobs.remove(lane) }
                }
            }
        }
    }

    override suspend fun disconnect(cause: DisconnectCause) {
        val jobs = synchronized(guard) {
            if (_connection.value is SessionState.Idle || _connection.value is SessionState.Disconnecting) return
            transition(SessionEvent.DisconnectRequested)
            laneJobs.values.toList() + listOfNotNull(connectJob)
        }
        jobs.forEach { it.cancel(DisconnectedTransaction()) }
        withContext(NonCancellable) {
            lifecycleMutex.withLock {
                val (primary, auxiliary) = synchronized(guard) {
                    val transports = transport to detachAutoPlay()
                    transport = null
                    apply(StateUpdate.Disconnected(clock()))
                    transports
                }
                incomingJob?.cancel()
                transportStateJob?.cancel()
                try {
                    auxiliary?.close(cause)
                } finally {
                    try {
                        primary?.close(cause)
                    } finally {
                        transition(SessionEvent.Disconnected(cause))
                    }
                }
            }
        }
    }

    private fun startCollectors(active: ByteTransport, generation: Long) {
        incomingJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val decoder = TandemStreamDecoder()
            active.incoming.collect { chunk ->
                val results = decoder.feed(chunk)
                // An outbound ACK can suspend while another request registers its waiters.
                // Bind the entire chunk before processing any of its frames.
                val (receivedAck, messages) = synchronized(guard) {
                    if (!ownsPrimary(active, generation)) return@collect
                    ackWaiter to results.map { result ->
                        val frame = (result as? TandemDecodeResult.Frame)?.value ?: return@map null
                        val message = SonyMdrMessage.from(frame) ?: return@map null
                        val waiter = responseWaiter?.takeIf {
                            it.table == message.table && it.expectedCommand == message.command &&
                                !it.deferred.isCompleted && it.predicate(message)
                        }
                        ReceivedMessage(message, waiter)
                    }
                }
                _events.tryEmit(SonySessionEvent.RxChunk(chunk.copyOf()))
                results.forEachIndexed { index, result ->
                    when (result) {
                        is TandemDecodeResult.Frame -> {
                            _events.tryEmit(SonySessionEvent.RxFrame(result.value))
                            handleFrame(active, generation, result.value, receivedAck, messages[index])
                        }
                        is TandemDecodeResult.Rejected ->
                            _events.tryEmit(SonySessionEvent.DecodeRejected(result.reason))
                    }
                }
            }
        }
        transportStateJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            active.state.collect { state ->
                if (state is TransportState.Failed) {
                    val (interrupted, auxiliary) = synchronized(guard) {
                        if (!ownsPrimary(active, generation)) return@collect
                        val detached = detachAutoPlay()
                        fail(FailureCategory.TRANSPORT, state.failure.cause, state.failure.detail)
                        apply(StateUpdate.Disconnected(clock()))
                        laneJobs.values.toList() to detached
                    }
                    interrupted.forEach { it.cancel(DisconnectedTransaction()) }
                    withContext(NonCancellable) { auxiliary?.close(state.failure.cause) }
                }
            }
        }
    }

    private fun ownsPrimary(active: ByteTransport, generation: Long = _connection.value.generationId): Boolean =
        transport === active && _connection.value.generationId == generation &&
            _connection.value.isActive && _connection.value !is SessionState.Disconnecting

    private suspend fun handleFrame(
        active: ByteTransport,
        generation: Long,
        frame: TandemFrame,
        receivedAck: AckWaiter?,
        receivedMessage: ReceivedMessage?,
    ) {
        val type = SonyDataType.fromCode(frame.dataType) ?: return
        if (type == SonyDataType.ACK) {
            synchronized(guard) {
                if (!ownsPrimary(active, generation) || frame.payload.isNotEmpty()) return
                receivedAck?.takeIf {
                    ackWaiter === it && !it.deferred.isCompleted && it.expectedSequence == frame.sequence
                }?.let {
                    outgoingSequence = frame.sequence and 1
                    it.deferred.complete(Unit)
                }
            }
            return
        }
        if (type.requiresAcknowledgement) {
            synchronized(guard) { if (!ownsPrimary(active, generation)) return }
            val ack = encodeTandemAck(frame.sequence)
            _events.tryEmit(SonySessionEvent.TxFrame(ack.copyOf()))
            active.write(ack)
        }
        val (message, receivedFor) = receivedMessage ?: return
        synchronized(guard) {
            if (!ownsPrimary(active, generation)) return
            val matched = receivedFor?.takeIf { responseWaiter === it && !it.deferred.isCompleted }
            val source = when (message.command) {
                SonyCommand.POWER_NTFY_STATUS, SonyCommand.COMMON_NTFY_BATTERY_LEVEL,
                SonyCommand.SYSTEM_NTFY_STATUS, SonyCommand.NCASM_NTFY_PARAM,
                SonyCommand.EQEBB_NTFY_PARAM -> ValueSource.NOTIFICATION
                else -> when (matched?.readback) {
                    true -> ValueSource.READ_BACK
                    false -> ValueSource.QUERY_RESPONSE
                    null -> return
                }
            }
            reducePrimaryReport(message, source)
            matched?.deferred?.complete(message)
        }
    }

    // Called under guard. Publish each coupled NC/ASM update as a single reduction.
    private fun reducePrimaryReport(message: SonyMdrMessage, source: ValueSource) {
        val codec = controls
        val reports = buildList {
            val protocol = protocolInfo
            val support = supportInfo
            if (protocol != null && message.table == SonyCommandTable.TABLE1) {
                SonyBatteryFeature.parse(protocol.generation, message)?.let(::add)
            }
            if (protocol != null && support != null && SonyProfile.shouldQueryWearing(protocol, support)) {
                SonyWearingFeature.parse(message)?.let {
                    add(it)
                    _diagnostics.update { values -> values + ("sony.wearing.transport" to "table2") }
                }
            }
            codec.parseNoiseControl(message)?.let {
                noiseControlState = it
                addAll(sonyNoiseControlReports(it))
            }
            codec.parseEqualizer(message, equalizerState?.preset)?.let {
                equalizerState = it
                add(DeviceReport.Equalizer(it.preset, codec.toDomainCurve(it)))
            }
            SonyHandshake.parseDeviceInfo(message, SonyDeviceInfoType.FIRMWARE_VERSION)?.let {
                add(DeviceReport.Firmware(it))
                _profile.value = _profile.value?.copy(firmware = it)
            }
        }
        _state.value = reduceSonyReports(_state.value, reports, source, clock())
    }

    // Primary-lane callers already own the full handshake, refresh, or write.
    private suspend fun exchange(
        payload: ByteArray,
        expectedCommand: Int,
        table: SonyCommandTable = SonyCommandTable.TABLE1,
        responsePredicate: (SonyMdrMessage) -> Boolean = { true },
        readback: Boolean = false,
    ): SonyMdrMessage? = exchangeDetailed(
        payload, expectedCommand, table, responsePredicate, readback = readback,
    )?.response

    private suspend fun exchangeDetailed(
        payload: ByteArray,
        expectedCommand: Int,
        table: SonyCommandTable = SonyCommandTable.TABLE1,
        responsePredicate: (SonyMdrMessage) -> Boolean,
        responseWaitMillis: Long = responseTimeoutMillis,
        readback: Boolean = false,
        onTransportAcknowledged: () -> Unit = {},
    ): SonyExchangeResult? {
        currentCoroutineContext().ensureActive()
        val active = transport ?: return null
        val ack = CompletableDeferred<Unit>()
        val response = CompletableDeferred<SonyMdrMessage>()
        val responseHolder = ResponseWaiter(table, expectedCommand, responsePredicate, response, readback)
        val sequence = synchronized(guard) {
            if (!ownsPrimary(active)) return null
            check(ackWaiter == null && responseWaiter == null)
            val current = outgoingSequence and 1
            ackWaiter = AckWaiter(sonyAckSequence(current), ack)
            responseWaiter = responseHolder
            current
        }
        try {
            val frame = encodeTandemRequest(table, sequence, payload)
            _events.tryEmit(SonySessionEvent.TxFrame(frame.copyOf()))
            if (active.write(frame) !is TransportWriteResult.Written) return null
            if (withTimeoutOrNull(responseTimeoutMillis) { ack.await() } == null) return null
            onTransportAcknowledged()
            return SonyExchangeResult(withTimeoutOrNull(responseWaitMillis) { response.await() })
        } finally {
            synchronized(guard) {
                ackWaiter = null
                responseWaiter = null
            }
        }
    }

    private suspend fun connectAutoPlayWearing(owner: SessionState) {
        val created = try {
            context.transportFactory.create(context.candidate.identity, SonyProfile.autoPlayGattSpec())
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            _events.tryEmit(SonySessionEvent.AutoPlayUnavailable(error.message ?: "Auto Play GATT creation failed"))
            return
        }
        var retained = false
        var registered = false
        try {
            synchronized(guard) {
                if (_connection.value != owner) return
                autoPlayTransport = created
                registered = true
                autoPlayIncomingJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    created.incoming.collect { handleAutoPlayMessage(owner, created, it) }
                }
            }
            currentCoroutineContext().ensureActive()
            created.open()
            val openState = created.state.value
            if (openState !is TransportState.Open) {
                val detail = (openState as? TransportState.Failed)?.failure?.detail ?: "Auto Play GATT did not open"
                _events.tryEmit(SonySessionEvent.AutoPlayUnavailable(detail))
                return
            }
            if (autoPlayExchange(owner, SonyAutoPlayWearingFeature.connect(), SonyAutoPlayWearingFeature.CONNECT_MESSAGE) == null) {
                return
            }
            val status = autoPlayExchange(owner, SonyAutoPlayWearingFeature.query(), SonyAutoPlayWearingFeature.HEADPHONE_STATUS_MESSAGE)
            synchronized(guard) {
                if (autoPlayTransport === created && _connection.value == owner &&
                    status?.let(SonyAutoPlayWearingFeature::parse) != null
                ) {
                    autoPlayWearingActive = true
                    _profile.value = _profile.value?.let(SonyProfile::withWearingEvidence)
                    retained = true
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            _events.tryEmit(SonySessionEvent.AutoPlayUnavailable(error.message ?: "Auto Play GATT initialization failed"))
        } finally {
            if (!retained) {
                val shouldClose = synchronized(guard) {
                    if (_connection.value.generationId == owner.generationId && autoPlayTransport === created) {
                        detachAutoPlay()
                        true
                    } else {
                        // Lifecycle cleanup owns the close once it detaches a registered transport.
                        !registered
                    }
                }
                if (shouldClose) withContext(NonCancellable) { created.close(DisconnectCause.REQUESTED) }
            }
        }
    }

    // Called under guard. The caller that detaches the transport owns its close.
    private fun detachAutoPlay(): ByteTransport? {
        val active = autoPlayTransport
        autoPlayTransport = null
        autoPlayIncomingJob?.cancel()
        autoPlayIncomingJob = null
        autoPlayResponseWaiter = null
        autoPlayWearingActive = false
        return active
    }

    private fun handleAutoPlayMessage(owner: SessionState, active: ByteTransport, bytes: ByteArray) {
        synchronized(guard) {
            if (_connection.value != owner || autoPlayTransport !== active) return
            _events.tryEmit(SonySessionEvent.AutoPlayRx(bytes.copyOf()))
            val report = SonyAutoPlayWearingFeature.parse(bytes)
            if (report != null) {
                _state.value = reduceSonyReports(_state.value, listOf(report), ValueSource.NOTIFICATION, clock())
                _diagnostics.update { it + ("sony.wearing.transport" to "auto-play-ble") }
            }
            autoPlayResponseWaiter?.takeIf {
                SonyAutoPlayWearingFeature.matches(bytes, it.expectedMessageType) &&
                    (it.expectedMessageType != SonyAutoPlayWearingFeature.HEADPHONE_STATUS_MESSAGE || report != null)
            }?.deferred?.complete(bytes.copyOf())
        }
    }

    // Auto Play callers already own the auxiliary lane.
    private suspend fun autoPlayExchange(owner: SessionState, payload: ByteArray, expectedMessageType: Int): ByteArray? {
        currentCoroutineContext().ensureActive()
        val response = CompletableDeferred<ByteArray>()
        val holder = AutoPlayResponseWaiter(expectedMessageType, response)
        val active = synchronized(guard) {
            val current = autoPlayTransport ?: return null
            if (_connection.value != owner || current.state.value !is TransportState.Open) return null
            check(autoPlayResponseWaiter == null)
            autoPlayResponseWaiter = holder
            current
        }
        try {
            _events.tryEmit(SonySessionEvent.AutoPlayTx(payload.copyOf()))
            if (active.write(payload) !is TransportWriteResult.Written) return null
            return withTimeoutOrNull(responseTimeoutMillis) { response.await() }
        } finally {
            synchronized(guard) {
                if (autoPlayResponseWaiter === holder) autoPlayResponseWaiter = null
            }
        }
    }

    private suspend fun writeOwned(id: RequestId, command: FeatureCommand): OperationResult {
        val feature = command.featureId ?: return OperationResult.failed(id, FailureReason.NOT_SUPPORTED)
        val (codec, plan) = synchronized(guard) {
            val capability = _profile.value?.capability(feature)
            if (capability?.isWritable != true) {
                val reason = if (capability?.canWrite == true) FailureReason.NOT_WRITABLE else FailureReason.NOT_SUPPORTED
                return OperationResult.failed(id, reason, "Sony feature is outside the verified write set")
            }
            val noise = noiseControlState
            val eq = equalizerState
            if ((feature in NOISE_CONTROL_FEATURES && noise == null) ||
                (feature == FeatureId.EQUALIZER && eq == null)
            ) return OperationResult.failed(id, FailureReason.NOT_WRITABLE, "Sony control state is not confirmed")
            if ((command is FeatureCommand.SetAmbientSoundLevel || command is FeatureCommand.SetTransparencyVocalEnhancement) &&
                noise?.mode != NoiseControlMode.TRANSPARENCY
            ) return OperationResult.failed(id, FailureReason.NOT_WRITABLE, "Ambient sound must be active")
            if (command is FeatureCommand.SetNoiseControl && command.mode !in SONY_NOISE_CONTROL_MODES) {
                return OperationResult.failed(id, FailureReason.NOT_SUPPORTED, "Sony noise-control value is not supported")
            }
            val codec = controls
            val plan = codec.prepareWrite(command, noise, eq)
                ?: return OperationResult.failed(id, FailureReason.VALUE_OUT_OF_RANGE, "Sony value cannot be encoded")
            codec to plan
        }
        apply(StateUpdate.LocalPending(command, clock()))
        try {
            emit(id, command, OperationPhase.QUEUED)
            emit(id, command, OperationPhase.SENT)
            val isEqualizer = feature == FeatureId.EQUALIZER
            val predicate = if (isEqualizer) codec::equalizerMatches else codec::noiseControlMatches
            val notified = exchangeDetailed(
                plan.payload,
                if (isEqualizer) SonyCommand.EQEBB_NTFY_PARAM else SonyCommand.NCASM_NTFY_PARAM,
                responsePredicate = predicate,
                responseWaitMillis = NOTIFICATION_GRACE_MS,
                onTransportAcknowledged = { emit(id, command, OperationPhase.TRANSPORT_ACKNOWLEDGED) },
            ) ?: return timeout(id, "Sony SET transport acknowledgement timed out")
            if (!isEqualizer && notified.response?.let(plan.confirms) == true) {
                return OperationResult(id, OperationPhase.STATE_CONFIRMED)
            }
            val readback = exchange(
                if (isEqualizer) codec.equalizerQuery() else codec.noiseControlQuery(),
                if (isEqualizer) SonyCommand.EQEBB_RET_PARAM else SonyCommand.NCASM_RET_PARAM,
                responsePredicate = predicate,
                readback = true,
            )
            return if (readback?.let(plan.confirms) == true) {
                OperationResult(id, OperationPhase.READ_BACK_CONFIRMED)
            } else timeout(id, "Sony SET was not confirmed by explicit GET readback")
        } finally {
            apply(StateUpdate.PendingAbandoned(feature, clock()))
        }
    }

    private fun timeout(id: RequestId, detail: String) =
        OperationResult(id, OperationPhase.TIMED_OUT, FailureReason.TIMEOUT, detail)

    private fun apply(update: StateUpdate) = synchronized(guard) {
        _state.value = HeadphoneStateReducer.reduce(_state.value, update)
    }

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

    private suspend fun failAndClose(
        active: ByteTransport,
        category: FailureCategory,
        detail: String,
    ) {
        fail(category, DisconnectCause.PROTOCOL_ERROR, detail)
        active.close(DisconnectCause.PROTOCOL_ERROR)
    }

    private fun transition(event: SessionEvent) = synchronized(guard) {
        if (_connection.value !is SessionState.Disconnecting || event is SessionEvent.Disconnected) {
            _connection.value = machine.onEvent(event)
        }
    }

    private enum class Lane { PRIMARY, AUTO_PLAY }

    private class DisconnectedTransaction : CancellationException("Sony transport invalidated")

    private fun fail(category: FailureCategory, cause: DisconnectCause, detail: String?) {
        transition(SessionEvent.Failed(category, cause, detail))
    }

    private data class AckWaiter(
        val expectedSequence: Int,
        val deferred: CompletableDeferred<Unit>,
    )

    private data class ResponseWaiter(
        val table: SonyCommandTable,
        val expectedCommand: Int,
        val predicate: (SonyMdrMessage) -> Boolean,
        val deferred: CompletableDeferred<SonyMdrMessage>,
        val readback: Boolean,
    )

    private data class ReceivedMessage(val message: SonyMdrMessage, val waiter: ResponseWaiter?)

    private data class AutoPlayResponseWaiter(
        val expectedMessageType: Int,
        val deferred: CompletableDeferred<ByteArray>,
    )

    private data class SonyExchangeResult(
        val response: SonyMdrMessage?,
    )

    companion object {
        const val DEFAULT_RESPONSE_TIMEOUT_MS = 1_500L
        const val DEFAULT_TRANSPORT_SETTLE_DELAY_MS = 300L
        private const val INITIAL_PROTOCOL_ATTEMPTS = 3
        private const val NOTIFICATION_GRACE_MS = 400L
        private val NOISE_CONTROL_FEATURES = setOf(
            FeatureId.NOISE_CONTROL, FeatureId.AMBIENT_SOUND_LEVEL, FeatureId.TRANSPARENCY_VOCAL_ENHANCEMENT,
        )
        private val SONY_NOISE_CONTROL_MODES = setOf(
            NoiseControlMode.OFF,
            NoiseControlMode.NOISE_CANCELLATION,
            NoiseControlMode.TRANSPARENCY,
        )

        fun resolveServiceUuid(candidate: DeviceCandidate): String? {
            val advertised = candidate.advertisedUuids
            return when {
                advertised.any {
                    it.equals(SonyProfile.SONY_SPP_V2_UUID, ignoreCase = true)
                } -> SonyProfile.SONY_SPP_V2_UUID
                advertised.any {
                    it.equals(SonyProfile.SONY_SPP_V1_UUID, ignoreCase = true)
                } -> SonyProfile.SONY_SPP_V1_UUID
                else -> null
            }
        }

        fun resolveTransport(candidate: DeviceCandidate): SonyTransportRoute? {
            val advertisedGatt = candidate.advertisedUuids.any {
                it.equals(
                    SonyProfile.SONY_GATT_TANDEM_V2_HPC_SERVICE_UUID,
                    ignoreCase = true,
                )
            }
            val bondedNameRoute = candidate.bonded && isSonyNameHint(candidate.displayName)
            val gattEligible =
                TransportKind.BLE_GATT in candidate.availableTransports &&
                    (advertisedGatt || bondedNameRoute)
            val sppUuid = resolveServiceUuid(candidate)
            if (
                gattEligible &&
                (
                    advertisedGatt ||
                        sppUuid?.equals(SonyProfile.SONY_SPP_V2_UUID, ignoreCase = true) == true
                    )
            ) {
                return SonyTransportRoute(
                    TransportKind.BLE_GATT,
                    SonyProfile.gattSpec(),
                    "gatt-tandem-v2-hpc",
                    if (advertisedGatt) {
                        DetectionBasis.ADVERTISED_SERVICE
                    } else {
                        DetectionBasis.BONDED_SERVICE_VALIDATION
                    },
                )
            }
            if (sppUuid != null && TransportKind.CLASSIC_SPP in candidate.availableTransports) {
                return SonyTransportRoute(
                    TransportKind.CLASSIC_SPP,
                    TransportSpec.Spp(sppUuid, secure = true),
                    SonyProfile.sppTransportLabel(sppUuid),
                    DetectionBasis.ADVERTISED_SERVICE,
                )
            }
            if (gattEligible) {
                return SonyTransportRoute(
                    TransportKind.BLE_GATT,
                    SonyProfile.gattSpec(),
                    "gatt-tandem-v2-hpc",
                    if (advertisedGatt) {
                        DetectionBasis.ADVERTISED_SERVICE
                    } else {
                        DetectionBasis.BONDED_SERVICE_VALIDATION
                    },
                )
            }
            return null
        }

        fun isSonyNameHint(name: String?): Boolean {
            val value = name.orEmpty()
            return value.startsWith("WH-", ignoreCase = true) ||
                value.startsWith("WF-", ignoreCase = true) ||
                value.startsWith("WI-", ignoreCase = true) ||
                value.contains("LinkBuds", ignoreCase = true)
        }
    }
}

data class SonyTransportRoute(
    val kind: TransportKind,
    val spec: TransportSpec,
    val label: String,
    val detectionBasis: DetectionBasis,
)

enum class DetectionBasis {
    ADVERTISED_SERVICE,
    BONDED_SERVICE_VALIDATION,
}
