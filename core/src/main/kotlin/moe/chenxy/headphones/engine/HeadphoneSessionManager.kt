package moe.chenxy.headphones.engine

import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.chenxy.headphones.core.device.DeviceCandidate
import moe.chenxy.headphones.core.device.VendorId
import moe.chenxy.headphones.core.driver.DriverSessionContext
import moe.chenxy.headphones.core.driver.HeadphoneSession
import moe.chenxy.headphones.core.feature.ExtensionPayloadLimits
import moe.chenxy.headphones.core.feature.FeatureId
import moe.chenxy.headphones.core.feature.canControl
import moe.chenxy.headphones.core.operation.FailureReason
import moe.chenxy.headphones.core.operation.FeatureCommand
import moe.chenxy.headphones.core.operation.OperationEvent
import moe.chenxy.headphones.core.operation.OperationPhase
import moe.chenxy.headphones.core.operation.OperationResult
import moe.chenxy.headphones.core.operation.RequestId
import moe.chenxy.headphones.core.session.DisconnectCause
import moe.chenxy.headphones.core.session.FailureCategory
import moe.chenxy.headphones.core.session.SessionState
import moe.chenxy.headphones.core.transport.TransportFactory

enum class ConnectionRequest { EXPLICIT, AUTOMATIC, PROFILE_CONNECTED }

/** Owns one reserved or active control session, including its retries and commands. */
class HeadphoneSessionManager(
    private val driverRegistry: DriverRegistry,
    private val scope: CoroutineScope,
    private val reconnectPolicy: ReconnectPolicy = ReconnectPolicy(),
    private val clock: () -> Long = System::currentTimeMillis,
    private val delayForReconnect: suspend (Long) -> Unit = { delay(it) },
) : SessionRuntimeHost {
    private val lock = Any()
    private var snapshotRevision = 0L
    private val _snapshot = MutableStateFlow<HeadphoneSnapshot?>(null)
    override val snapshot: StateFlow<HeadphoneSnapshot?> = _snapshot.asStateFlow()
    private val _operations = MutableSharedFlow<OperationEvent>(extraBufferCapacity = 32)
    override val operations: Flow<OperationEvent> = _operations.asSharedFlow()

    private var generationCounter = 0L
    private var selectionCounter = 0L
    private var lastSelection = 0L
    private var resolving = 0
    private var active: Owner? = null
    private var closing: Job? = null

    override suspend fun connect(candidate: DeviceCandidate, transportFactory: TransportFactory): Long? =
        connect(candidate, ConnectionRequest.EXPLICIT) { transportFactory }

    suspend fun autoConnect(candidate: DeviceCandidate, transportFactory: TransportFactory): Long? =
        connect(candidate, ConnectionRequest.AUTOMATIC) { transportFactory }

    suspend fun connectFromProfile(candidate: DeviceCandidate, transportFactory: TransportFactory): Long? =
        connect(candidate, ConnectionRequest.PROFILE_CONNECTED) { transportFactory }

    suspend fun connect(
        candidate: DeviceCandidate,
        request: ConnectionRequest,
        transportFactory: (VendorId) -> TransportFactory,
    ): Long? {
        // Inspection can block. Track its position without disturbing the current
        // owner until a supported selection is known.
        val selection = synchronized(lock) {
            resolving++
            ++selectionCounter
        }
        val match = try {
            driverRegistry.resolve(candidate)?.takeIf {
                when (request) {
                    ConnectionRequest.EXPLICIT -> DriverRegistry.hasValidationRoute(it, candidate)
                    ConnectionRequest.AUTOMATIC -> DriverRegistry.canAutoConnect(it) &&
                        DriverRegistry.hasValidationRoute(it, candidate)
                    ConnectionRequest.PROFILE_CONNECTED -> DriverRegistry.canConnectFromProfile(it, candidate)
                }
            }
        } finally {
            synchronized(lock) { resolving-- }
        }
        val owner = synchronized(lock) {
            if (selection < lastSelection) return null
            val current = active
            val deviceId = candidate.identity.id
            if (match == null) {
                if (request == ConnectionRequest.EXPLICIT && current == null &&
                    resolving == 0 && closing?.isCompleted != false
                ) {
                    val generation = ++generationCounter
                    _snapshot.value = HeadphoneSnapshot(
                        deviceId = deviceId,
                        generationId = generation,
                        connection = SessionState.Failed(
                            deviceId, generation, FailureCategory.UNSUPPORTED_DEVICE,
                            DisconnectCause.PROTOCOL_ERROR, "no driver matched candidate",
                        ),
                        emittedAtMillis = clock(),
                        snapshotRevision = ++snapshotRevision,
                    )
                }
                return null
            }
            lastSelection = selection
            val currentTransport = current?.transport
            if (current != null && current.deviceId == deviceId &&
                current.match.provider.vendorId == match.provider.vendorId &&
                currentTransport != null && currentTransport in candidate.availableTransports &&
                currentTransport in match.evidence.preferredTransports &&
                current.session?.connection?.value !is SessionState.Failed &&
                _snapshot.value?.connection !is SessionState.Failed
            ) {
                return current.generation
            }
            val vendor = match.provider.vendorId
            val boundCandidate = candidate.copy(identity = candidate.identity.copy(vendorId = vendor))
            reserve(boundCandidate, transportFactory(vendor), match, attempt = 0)
        }
        owner.opening.join()
        return owner.generation
    }

    // Called under lock. The lazy opening job cannot run until the reservation is published.
    private fun reserve(
        candidate: DeviceCandidate,
        factory: TransportFactory,
        match: DriverMatch,
        attempt: Int,
    ): Owner {
        retire(DisconnectCause.SUPERSEDED)
        val precedingClose = closing
        val owner = Owner(candidate, factory, match, ++generationCounter, attempt)
        owner.opening = scope.launch(start = CoroutineStart.LAZY) {
            try {
                open(owner, precedingClose)
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                synchronized(lock) {
                    if (active !== owner) return@launch
                    setConnection(owner, SessionState.Failed(
                        owner.deviceId, owner.generation, FailureCategory.INTERNAL,
                        DisconnectCause.PROTOCOL_ERROR, error.message,
                    ))
                }?.start()
            }
        }
        active = owner
        _snapshot.value = HeadphoneSnapshot(
            deviceId = owner.deviceId,
            generationId = owner.generation,
            connection = SessionState.Detecting(owner.deviceId, owner.generation),
            emittedAtMillis = clock(),
            snapshotRevision = ++snapshotRevision,
        )
        return owner
    }

    private suspend fun open(owner: Owner, precedingClose: Job?) {
        precedingClose?.join()
        if (!isCurrent(owner)) return
        val session = owner.match.provider.createSession(DriverSessionContext(owner.candidate, owner.factory))
        val retiredCause = synchronized(lock) {
            if (active !== owner) owner.retiredCause else {
                owner.session = session
                attachCollectors(owner, session)
                null
            }
        }
        if (retiredCause != null) {
            withContext(NonCancellable) { session.disconnect(retiredCause) }
            return
        }
        owner.collectors.forEach(Job::start)
        session.connect()
        synchronized(lock) {
            if (active !== owner) return
            setConnection(owner, session.connection.value)
        }?.start()
    }

    override suspend fun refresh(target: SessionTarget, featureIds: Set<FeatureId>) {
        val (owner, work) = admit(target) { _, session -> session.refresh(featureIds) } ?: return
        try {
            work.await()
            owner.session?.let { updateState(owner, it) }
        } catch (error: CancellationException) {
            currentCoroutineContext().ensureActive()
            if (isCurrent(owner)) throw error
        } finally {
            work.cancel()
        }
    }

    override suspend fun execute(
        target: SessionTarget,
        command: FeatureCommand,
        requestId: RequestId?,
    ): OperationResult = execute(target, command, requestId, expectedRevision = null)

    suspend fun execute(
        target: SessionTarget,
        command: FeatureCommand,
        requestId: RequestId?,
        expectedRevision: Long?,
    ): OperationResult {
        val id = requestId ?: RequestId("engine-${UUID.randomUUID()}")
        val (owner, work) = admit(target) { owner, session ->
            if (expectedRevision != null && _snapshot.value?.snapshotRevision != expectedRevision) {
                OperationResult.failed(id, FailureReason.CANCELLED)
            } else when (command) {
                FeatureCommand.RefreshAll -> {
                    session.refresh()
                    OperationResult(id, OperationPhase.REFRESH_COMPLETED)
                }
                is FeatureCommand.Refresh -> {
                    session.refresh(setOf(command.featureId))
                    OperationResult(id, OperationPhase.REFRESH_COMPLETED)
                }
                is FeatureCommand.SetExtension -> {
                    val failure = extensionWriteFailure(owner.match.provider.vendorId, session, command)
                    if (failure == null) session.execute(command, id)
                    else OperationResult.failed(id, failure)
                }
                else -> session.execute(command, id)
            }
        }
            ?: return OperationResult.failed(id, synchronized(lock) {
                val current = _snapshot.value
                if (current != null &&
                    (current.deviceId != target.deviceId || current.generationId != target.generationId ||
                        current.connection is SessionState.Idle)
                ) FailureReason.GENERATION_INVALIDATED else FailureReason.NOT_CONNECTED
            })
        return try {
            val result = work.await()
            synchronized(lock) {
                if (active !== owner) return@synchronized OperationResult.failed(id, FailureReason.GENERATION_INVALIDATED)
                owner.session?.let { updateState(owner, it) }
                result.copy(requestId = id)
            }
        } catch (_: CancellationException) {
            if (isCurrent(owner)) OperationResult(id, OperationPhase.CANCELLED, FailureReason.CANCELLED)
            else OperationResult.failed(id, FailureReason.GENERATION_INVALIDATED)
        } finally {
            work.cancel()
        }
    }

    private fun extensionWriteFailure(
        vendor: VendorId,
        session: HeadphoneSession,
        command: FeatureCommand.SetExtension,
    ): FailureReason? {
        val profile = session.profile.value
        if (command.id.namespace != vendor.value || profile?.vendorId != vendor) return FailureReason.NOT_SUPPORTED
        if (!profile.compatibilityLevel.canControl) return FailureReason.NOT_WRITABLE
        val capability = profile.extensions[command.id] ?: return FailureReason.NOT_SUPPORTED
        if (capability.id != command.id || capability.version != command.version) return FailureReason.NOT_SUPPORTED
        if (!capability.isWritable) return FailureReason.NOT_WRITABLE
        if (capability.allowedValues.isNotEmpty() && command.value !in capability.allowedValues) {
            return FailureReason.VALUE_OUT_OF_RANGE
        }
        return session.validateExtensionWrite(command)
    }

    private fun <T> admit(
        target: SessionTarget,
        operation: suspend (Owner, HeadphoneSession) -> T,
    ): Pair<Owner, Deferred<T>>? = synchronized(lock) {
        val owner = active ?: return null
        val session = owner.session ?: return null
        if (owner.deviceId != target.deviceId || owner.generation != target.generationId ||
            _snapshot.value?.connection !is SessionState.Ready ||
            session.connection.value !is SessionState.Ready
        ) return null
        val work = scope.async(start = CoroutineStart.LAZY) {
            if (!isCurrent(owner)) throw CancellationException("session retired")
            operation(owner, session)
        }
        owner.operations.add(work)
        work.invokeOnCompletion { synchronized(lock) { owner.operations.remove(work) } }
        owner to work
    }

    override suspend fun disconnect(cause: DisconnectCause) = disconnect(cause, null)

    suspend fun disconnect(cause: DisconnectCause, target: SessionTarget?) {
        val pending = synchronized(lock) {
            if (target != null && (active?.deviceId != target.deviceId || active?.generation != target.generationId)) return
            lastSelection = ++selectionCounter
            retire(cause)
            _snapshot.value?.let { previous ->
                _snapshot.value = previous.copy(
                    connection = SessionState.Idle(previous.deviceId, previous.generationId),
                    state = previous.state.markAllStale(),
                    lastOperation = null,
                    emittedAtMillis = clock(),
                    snapshotRevision = ++snapshotRevision,
                )
            }
            closing
        }
        pending?.join()
    }

    suspend fun close() = disconnect(DisconnectCause.REQUESTED)

    /** Debug-only escape hatch for a vendor trace UI. */
    suspend fun activeSession(target: SessionTarget? = null): HeadphoneSession? = synchronized(lock) {
        active?.takeIf { target == null || it.deviceId == target.deviceId && it.generation == target.generationId }?.session
    }

    private fun retire(cause: DisconnectCause) {
        val owner = active ?: return
        active = null
        owner.retiredCause = cause
        owner.retry?.cancel()
        owner.collectors.forEach(Job::cancel)
        owner.operations.toList().forEach(Job::cancel)
        val session = owner.session ?: return
        owner.opening.cancel()
        val previous = closing
        closing = scope.launch(start = CoroutineStart.LAZY) {
            previous?.join()
            withContext(NonCancellable) {
                owner.opening.join()
                session.disconnect(cause)
            }
        }
    }

    private fun attachCollectors(owner: Owner, session: HeadphoneSession) {
        owner.collectors += scope.launch(start = CoroutineStart.LAZY) {
            session.connection.collect { value ->
                synchronized(lock) {
                    if (active !== owner || session.connection.value != value ||
                        value is SessionState.Idle && _snapshot.value?.connection is SessionState.Detecting
                    ) return@collect
                    setConnection(owner, value)
                }?.start()
            }
        }
        owner.collectors += scope.launch(start = CoroutineStart.LAZY) {
            combine(session.profile, session.state, ::Pair).collect {
                updateState(owner, session)
            }
        }
        owner.collectors += scope.launch(start = CoroutineStart.LAZY) {
            session.operations.collect { value ->
                val event = value.copy(generationId = owner.generation)
                synchronized(lock) {
                    if (active !== owner) return@collect
                    _operations.tryEmit(event)
                    update(owner) { it.copy(lastOperation = event) }
                }
            }
        }
    }

    private fun setConnection(owner: Owner, value: SessionState): Job? {
        if (owner.retry != null && value is SessionState.Failed) return null
        update(owner) { current ->
            val withState = owner.session?.let { withSessionState(current, it) } ?: current
            withState.copy(connection = value.withGeneration(owner.generation))
        }
        if (value !is SessionState.Failed) return null
        val nextAttempt = owner.attempt + 1
        val wait = reconnectPolicy.delayMillis(nextAttempt, value.cause) ?: return null
        update(owner) {
            it.copy(
                connection = SessionState.Reconnecting(owner.deviceId, owner.generation, nextAttempt, value.cause),
                state = it.state.markAllStale(),
            )
        }
        owner.retry = scope.launch(start = CoroutineStart.LAZY) {
            delayForReconnect(wait)
            val replacement = synchronized(lock) {
                if (active !== owner) return@launch
                owner.retry = null
                reserve(owner.candidate, owner.factory, owner.match, nextAttempt)
            }
            replacement.opening.join()
        }
        return owner.retry
    }

    private fun updateState(owner: Owner, session: HeadphoneSession) {
        update(owner) { current -> withSessionState(current, session) }
    }

    private fun withSessionState(current: HeadphoneSnapshot, session: HeadphoneSession): HeadphoneSnapshot {
        val profile = session.profile.value
        val state = session.state.value
        val extensions = ExtensionPayloadLimits.fitSnapshotValues(profile?.extensions.orEmpty(), state.extensions)
        return current.copy(profile = profile, state = if (extensions === state.extensions) state else state.copy(extensions = extensions))
    }

    private fun update(owner: Owner, transform: (HeadphoneSnapshot) -> HeadphoneSnapshot) {
        synchronized(lock) {
            if (active !== owner) return
            val current = _snapshot.value ?: return
            val next = transform(current)
            if (next != current) {
                _snapshot.value = next.copy(emittedAtMillis = clock(), snapshotRevision = ++snapshotRevision)
            }
        }
    }

    private fun isCurrent(owner: Owner): Boolean = synchronized(lock) { active === owner }

    private class Owner(
        val candidate: DeviceCandidate,
        val factory: TransportFactory,
        val match: DriverMatch,
        val generation: Long,
        val attempt: Int,
    ) {
        val deviceId get() = candidate.identity.id
        val transport get() = session?.connection?.value?.transport
            ?: match.evidence.preferredTransports.firstOrNull { it in candidate.availableTransports }
        lateinit var opening: Job
        var session: HeadphoneSession? = null
        var retiredCause: DisconnectCause = DisconnectCause.SUPERSEDED
        var retry: Job? = null
        val collectors = mutableListOf<Job>()
        val operations = mutableSetOf<Job>()
    }
}

private fun SessionState.withGeneration(generationId: Long): SessionState = when (this) {
    is SessionState.Idle -> copy(generationId = generationId)
    is SessionState.Detecting -> copy(generationId = generationId)
    is SessionState.TransportConnecting -> copy(generationId = generationId)
    is SessionState.ProtocolHandshaking -> copy(generationId = generationId)
    is SessionState.LoadingCapabilities -> copy(generationId = generationId)
    is SessionState.SynchronizingState -> copy(generationId = generationId)
    is SessionState.Ready -> copy(generationId = generationId)
    is SessionState.Reconnecting -> copy(generationId = generationId)
    is SessionState.Disconnecting -> copy(generationId = generationId)
    is SessionState.Failed -> copy(generationId = generationId)
}
