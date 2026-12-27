package moe.chenxy.headphones.engine

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import moe.chenxy.headphones.core.device.DetectionConfidence
import moe.chenxy.headphones.core.device.DetectionEvidence
import moe.chenxy.headphones.core.device.DeviceCandidate
import moe.chenxy.headphones.core.device.DeviceId
import moe.chenxy.headphones.core.device.DeviceIdentity
import moe.chenxy.headphones.core.device.TransportKind
import moe.chenxy.headphones.core.device.VendorId
import moe.chenxy.headphones.core.driver.DriverSessionContext
import moe.chenxy.headphones.core.driver.HeadphoneDriverProvider
import moe.chenxy.headphones.core.driver.HeadphoneSession
import moe.chenxy.headphones.core.feature.BatteryComponent
import moe.chenxy.headphones.core.feature.BatteryState
import moe.chenxy.headphones.core.feature.CompatibilityLevel
import moe.chenxy.headphones.core.feature.DeviceProfile
import moe.chenxy.headphones.core.feature.DeviceTopology
import moe.chenxy.headphones.core.feature.EvidenceLevel
import moe.chenxy.headphones.core.feature.ExtensionFeatureCapability
import moe.chenxy.headphones.core.feature.ExtensionFeatureId
import moe.chenxy.headphones.core.feature.FeatureId
import moe.chenxy.headphones.core.feature.FeatureValue
import moe.chenxy.headphones.core.feature.HeadphoneState
import moe.chenxy.headphones.core.feature.ProtocolDescriptor
import moe.chenxy.headphones.core.operation.FailureReason
import moe.chenxy.headphones.core.operation.FeatureCommand
import moe.chenxy.headphones.core.operation.OperationEvent
import moe.chenxy.headphones.core.operation.OperationPhase
import moe.chenxy.headphones.core.operation.OperationResult
import moe.chenxy.headphones.core.operation.RequestId
import moe.chenxy.headphones.core.session.DisconnectCause
import moe.chenxy.headphones.core.session.FailureCategory
import moe.chenxy.headphones.core.session.SessionState
import moe.chenxy.headphones.core.transport.ByteTransport
import moe.chenxy.headphones.core.transport.TransportFactory
import moe.chenxy.headphones.core.transport.TransportSpec
import moe.chenxy.headphones.core.transport.TransportState
import moe.chenxy.headphones.core.transport.TransportWriteResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class HeadphoneSessionManagerTest {
    @Test
    fun `verified extension writes require a control capable profile`() = runTest {
        val provider = FakeProvider()
        val manager = manager(provider)
        val candidate = candidate("11:22:33:44:55:66")
        val generation = checkNotNull(manager.connect(candidate, unusedFactory))
        val session = provider.sessions.single()
        val writes = mutableListOf<String>()
        session.extensionTransport = object : ByteTransport {
            override val kind = TransportKind.CLASSIC_SPP
            override val state = MutableStateFlow<TransportState>(TransportState.Open)
            override val incoming = emptyFlow<ByteArray>()
            override val maxWriteSize = MutableStateFlow(256)
            override suspend fun open() = Unit
            override suspend fun close(cause: DisconnectCause) = Unit
            override suspend fun write(bytes: ByteArray): TransportWriteResult {
                writes += bytes.decodeToString()
                return TransportWriteResult.Written
            }
        }
        val id = ExtensionFeatureId("oppo:tuning")
        val profile = extensionProfile(candidate, setOf(id))
        val command = FeatureCommand.SetExtension(id, 1, "high")
        val target = SessionTarget(candidate.identity.id, generation)

        for (level in listOf(CompatibilityLevel.READ_ONLY, CompatibilityLevel.DETECTED)) {
            session.emitProfile(profile.copy(compatibilityLevel = level))
            runCurrent()
            assertEquals(FailureReason.NOT_WRITABLE, manager.execute(target, command).failure)
            assertEquals(0, session.executeCount)
            assertTrue(writes.isEmpty())
        }

        session.emitProfile(profile)
        runCurrent()
        assertEquals(OperationPhase.READ_BACK_CONFIRMED, manager.execute(target, command).phase)
        assertEquals(1, session.executeCount)
        assertEquals(listOf("high"), writes)
    }

    @Test
    fun `new profile prunes stale state ids when their combined count overflows`() = runTest {
        val provider = FakeProvider()
        val manager = manager(provider)
        val candidate = candidate("11:22:33:44:55:66")
        manager.connect(candidate, unusedFactory)
        val session = provider.sessions.single()
        val shared = ExtensionFeatureId("oppo:shared")
        val old = ExtensionFeatureId("oppo:old")
        val largeProfile = extensionProfile(candidate, (1..31).map { ExtensionFeatureId("oppo:new-$it") }.toSet() + shared)
        val previous = HeadphoneState(
            batteries = mapOf(BatteryComponent.SINGLE to BatteryState(65, false)),
            extensions = mapOf(shared to FeatureValue(confirmed = "low"), old to FeatureValue(confirmed = "old")),
        )
        session.emitProfile(extensionProfile(candidate, setOf(shared, old)))
        session.emitState(previous)
        runCurrent()
        val before = checkNotNull(manager.snapshot.value)
        assertEquals(previous, before.state)
        assertThrows(IllegalArgumentException::class.java) { before.copy(profile = largeProfile) }

        session.emitProfile(largeProfile)
        runCurrent()
        val bounded = checkNotNull(manager.snapshot.value)
        assertEquals(largeProfile, bounded.profile)
        assertEquals(previous.copy(extensions = previous.extensions - old), bounded.state)

        val next = HeadphoneState(
            batteries = mapOf(BatteryComponent.SINGLE to BatteryState(75, true)),
            extensions = mapOf(shared to FeatureValue(confirmed = "high")),
        )
        session.emitState(next)
        runCurrent()
        assertEquals(next, manager.snapshot.value?.state)
    }

    @Test
    fun `new state prunes overflowing values and later valid profile and state still publish`() = runTest {
        val provider = FakeProvider()
        val manager = manager(provider)
        val candidate = candidate("11:22:33:44:55:66")
        manager.connect(candidate, unusedFactory)
        val session = provider.sessions.single()
        val large = ExtensionFeatureId("oppo:large")
        val small = ExtensionFeatureId("oppo:small")
        val largeProfile = extensionProfile(candidate, setOf(large, small)).let { profile ->
            val allowed = (1..31).map { it.toString().padEnd(256, 'a') }.toSet()
            profile.copy(extensions = profile.extensions.mapValues { (_, capability) ->
                capability.copy(allowedValues = allowed)
            })
        }
        session.emitProfile(largeProfile)
        runCurrent()

        val fullValue = "a".repeat(256)
        val oversizedPair = HeadphoneState(
            batteries = mapOf(BatteryComponent.SINGLE to BatteryState(55, false)),
            extensions = mapOf(
                large to FeatureValue(confirmed = fullValue, pending = fullValue),
                small to FeatureValue(confirmed = "ok"),
            ),
        )
        val before = checkNotNull(manager.snapshot.value)
        assertThrows(IllegalArgumentException::class.java) { before.copy(state = oversizedPair) }
        session.emitState(oversizedPair)
        runCurrent()
        val bounded = checkNotNull(manager.snapshot.value)
        assertEquals(largeProfile, bounded.profile)
        assertEquals(oversizedPair.copy(extensions = oversizedPair.extensions - large), bounded.state)

        val nextProfile = extensionProfile(candidate, setOf(large, small))
        session.emitProfile(nextProfile)
        runCurrent()
        assertEquals(nextProfile, manager.snapshot.value?.profile)
        assertEquals(oversizedPair, manager.snapshot.value?.state)
        val next = HeadphoneState(
            batteries = mapOf(BatteryComponent.SINGLE to BatteryState(60, true)),
            extensions = mapOf(large to FeatureValue(confirmed = "updated")),
        )
        session.emitState(next)
        runCurrent()
        assertEquals(next, manager.snapshot.value?.state)
    }

    private fun extensionProfile(candidate: DeviceCandidate, ids: Set<ExtensionFeatureId>) = DeviceProfile(
        identity = candidate.identity,
        vendorId = checkNotNull(candidate.identity.vendorId),
        model = candidate.displayName,
        firmware = null,
        topology = DeviceTopology.HEADBAND,
        transport = TransportKind.CLASSIC_SPP,
        protocol = ProtocolDescriptor("test"),
        features = emptyMap(),
        compatibilityLevel = CompatibilityLevel.CONTROLLED,
        extensions = ids.associateWith { ExtensionFeatureCapability(it, 1, true, true, EvidenceLevel.VERIFIED) },
    )

    @Test
    fun `automatic connect rejects name hint without mutating session state`() = runTest {
        val provider = FakeProvider(confidence = DetectionConfidence.HINT)
        val manager = manager(provider)

        assertNull(manager.autoConnect(candidate("11:22:33:44:55:66"), unusedFactory))
        assertTrue(provider.sessions.isEmpty())
        assertNull(manager.snapshot.value)
    }

    @Test
    fun `automatic connect accepts transport evidence`() = runTest {
        val provider = FakeProvider(confidence = DetectionConfidence.TRANSPORT_EVIDENCE)
        val manager = manager(provider)

        assertEquals(1L, manager.autoConnect(candidate("11:22:33:44:55:66"), unusedFactory))
        assertEquals(1, provider.sessions.size)
    }

    @Test
    fun `connect returns with the ready profile and state before collectors catch up`() = runTest {
        val openGate = CompletableDeferred<Unit>()
        val provider = FakeProvider(openGate = openGate)
        val manager = manager(provider)
        val candidate = candidate("11:22:33:44:55:66")
        val detected = extensionProfile(candidate, emptySet()).copy(compatibilityLevel = CompatibilityLevel.DETECTED)
        val verified = detected.copy(compatibilityLevel = CompatibilityLevel.READ_ONLY)
        val state = HeadphoneState(batteries = mapOf(BatteryComponent.LEFT to BatteryState(88, false)))

        val atReturn = async {
            manager.connect(candidate, unusedFactory)
            checkNotNull(manager.snapshot.value)
        }
        runCurrent()
        val session = provider.sessions.single()
        session.emitProfile(detected)
        runCurrent()
        assertEquals(detected, manager.snapshot.value?.profile)

        session.beforeReady = {
            session.emitProfile(verified)
            session.emitState(state)
        }
        openGate.complete(Unit)
        val snapshot = atReturn.await()
        assertTrue(snapshot.connection is SessionState.Ready)
        assertEquals(verified, snapshot.profile)
        assertEquals(state, snapshot.state)
    }

    @Test
    fun `explicit connect still accepts name hint`() = runTest {
        val provider = FakeProvider(confidence = DetectionConfidence.HINT)
        val manager = manager(provider)

        assertEquals(1L, manager.connect(candidate("11:22:33:44:55:66"), unusedFactory))
        assertEquals(1, provider.sessions.size)
    }

    @Test
    fun `duplicate connect reuses the active session and generation`() = runTest {
        val provider = FakeProvider()
        val manager = manager(provider)
        val candidate = candidate("11:22:33:44:55:66")

        val first = manager.connect(candidate, unusedFactory)
        val second = manager.connect(candidate, unusedFactory)
        runCurrent()

        assertEquals(first, second)
        assertEquals(1, provider.sessions.size)
        assertTrue(manager.snapshot.value?.connection is SessionState.Ready)
    }

    @Test
    fun `same device switches from Classic to GATT and back while compatible duplicates reuse each generation`() =
        runTest {
            val provider = FakeProvider()
            val manager = manager(provider)
            val classic = candidate("11:22:33:44:55:66")
            val gatt = classic.copy(availableTransports = setOf(TransportKind.BLE_GATT))

            for ((index, request) in listOf(classic, gatt, classic).withIndex()) {
                val generation = checkNotNull(manager.connect(request, unusedFactory))
                assertEquals(index + 1L, generation)
                assertEquals(request.availableTransports.single(), manager.snapshot.value?.connection?.transport)
                assertEquals(generation, manager.connect(request, unusedFactory))
                assertEquals(index + 1, provider.sessions.size)
            }
            assertEquals(listOf(DisconnectCause.SUPERSEDED, DisconnectCause.SUPERSEDED, null),
                provider.sessions.map { it.disconnectCause })
        }

    @Test
    fun `same device supersedes an incompatible pending transport reservation in either direction`() = runTest {
        val classic = candidate("11:22:33:44:55:66")
        val gatt = classic.copy(availableTransports = setOf(TransportKind.BLE_GATT))
        for ((first, second) in listOf(classic to gatt, gatt to classic)) {
            val creation = CompletableDeferred<Unit>()
            val provider = FakeProvider(creationGate = creation)
            val manager = manager(provider)
            val original = async { manager.connect(first, unusedFactory) }
            runCurrent()
            assertEquals(1L, manager.connect(first, unusedFactory))

            val replacement = async { manager.connect(second, unusedFactory) }
            runCurrent()
            assertEquals(2L, manager.snapshot.value?.generationId)
            assertEquals(2L, manager.connect(second, unusedFactory))
            assertEquals(2, provider.sessions.size)

            creation.complete(Unit)
            assertEquals(1L, original.await())
            assertEquals(2L, replacement.await())
            assertEquals(0, provider.sessions.first().connectCount)
            assertEquals(DisconnectCause.SUPERSEDED, provider.sessions.first().disconnectCause)
            assertEquals(second.availableTransports.single(), manager.snapshot.value?.connection?.transport)
            manager.close()
        }
    }

    @Test
    fun `same device switches when the driver match excludes the current transport`() = runTest {
        val provider = FakeProvider(preferredTransports = { candidate ->
            if ("gatt-service" in candidate.advertisedUuids) listOf(TransportKind.BLE_GATT)
            else listOf(TransportKind.CLASSIC_SPP)
        })
        val manager = manager(provider)
        val dual = candidate("11:22:33:44:55:66").copy(
            availableTransports = setOf(TransportKind.CLASSIC_SPP, TransportKind.BLE_GATT),
        )

        assertEquals(1L, manager.connect(dual, unusedFactory))
        val gattMatch = dual.copy(advertisedUuids = setOf("gatt-service"))
        assertEquals(2L, manager.connect(gattMatch, unusedFactory))
        assertEquals(TransportKind.BLE_GATT, manager.snapshot.value?.connection?.transport)
        assertEquals(2L, manager.connect(gattMatch, unusedFactory))
    }

    @Test
    fun `switching device closes old session before publishing the new one`() = runTest {
        val provider = FakeProvider()
        val manager = manager(provider)

        val firstGeneration = manager.connect(candidate("11:22:33:44:55:66"), unusedFactory)
        val old = provider.sessions.single()
        val secondGeneration = manager.connect(candidate("AA:BB:CC:DD:EE:FF"), unusedFactory)
        runCurrent()

        assertNotEquals(firstGeneration, secondGeneration)
        assertEquals(DisconnectCause.SUPERSEDED, old.disconnectCause)
        assertEquals(DeviceId.fromAddress("AA:BB:CC:DD:EE:FF"), manager.snapshot.value?.deviceId)
    }

    @Test
    fun `late state from an old generation cannot pollute the new snapshot`() = runTest {
        val provider = FakeProvider()
        val manager = manager(provider)
        manager.connect(candidate("11:22:33:44:55:66"), unusedFactory)
        val old = provider.sessions.single()
        manager.connect(candidate("AA:BB:CC:DD:EE:FF"), unusedFactory)
        val currentGeneration = manager.snapshot.value!!.generationId

        old.emitState(HeadphoneState(batteries = mapOf(BatteryComponent.LEFT to BatteryState(1, false))))
        runCurrent()

        assertEquals(currentGeneration, manager.snapshot.value!!.generationId)
        assertTrue(manager.snapshot.value!!.state.batteries.isEmpty())
    }

    @Test
    fun `late operation from an old generation cannot replace current operation`() = runTest {
        val provider = FakeProvider()
        val manager = manager(provider)
        manager.connect(candidate("11:22:33:44:55:66"), unusedFactory)
        val old = provider.sessions.single()
        manager.connect(candidate("AA:BB:CC:DD:EE:FF"), unusedFactory)

        old.emitOperation("old")
        runCurrent()

        assertEquals(null, manager.snapshot.value!!.lastOperation)
    }

    @Test
    fun `snapshot contains profile state connection and rebased operation`() = runTest {
        val provider = FakeProvider()
        val manager = manager(provider)
        val generation = manager.connect(candidate("11:22:33:44:55:66"), unusedFactory)
        val session = provider.sessions.single()
        session.emitState(
            HeadphoneState(batteries = mapOf(BatteryComponent.LEFT to BatteryState(88, false))),
        )
        session.emitOperation("write-1")
        runCurrent()

        val snapshot = manager.snapshot.value!!
        assertEquals(generation, snapshot.generationId)
        assertTrue(snapshot.connection is SessionState.Ready)
        assertSame(session.profile.value, snapshot.profile)
        assertEquals(88, snapshot.state.batteries[BatteryComponent.LEFT]?.level)
        assertEquals(generation, snapshot.lastOperation?.generationId)
    }

    @Test
    fun `snapshot ordering remains strict when callbacks share a clock millisecond`() = runTest {
        val provider = FakeProvider()
        val manager = manager(provider, clock = { 1_000L })
        manager.connect(candidate("11:22:33:44:55:66"), unusedFactory)
        runCurrent()
        val beforeOperation = manager.snapshot.value!!.snapshotRevision

        provider.sessions.single().emitOperation("write-same-millisecond")
        runCurrent()

        val afterOperation = manager.snapshot.value!!
        assertTrue(afterOperation.snapshotRevision > beforeOperation)
        assertEquals("write-same-millisecond", afterOperation.lastOperation?.requestId?.value)
    }

    @Test
    fun `caller request id reaches session result operation and snapshot`() = runTest {
        val provider = FakeProvider()
        val manager = manager(provider)
        manager.connect(candidate("11:22:33:44:55:66"), unusedFactory)
        val requestId = RequestId("ipc-request-42")

        val result = manager.execute(firstTarget, FeatureCommand.SetLowLatency(true), requestId)
        runCurrent()

        assertEquals(requestId, provider.sessions.single().lastExecuteRequestId)
        assertEquals(requestId, result.requestId)
        assertEquals(requestId, manager.snapshot.value?.lastOperation?.requestId)
        assertEquals(OperationPhase.READ_BACK_CONFIRMED, manager.snapshot.value?.lastOperation?.phase)
    }

    @Test
    fun `unavailable session failure preserves caller request id`() = runTest {
        val manager = manager(FakeProvider())
        val requestId = RequestId("ipc-no-session")

        val result = manager.execute(firstTarget, FeatureCommand.SetLowLatency(true), requestId)

        assertEquals(requestId, result.requestId)
        assertEquals(moe.chenxy.headphones.core.operation.FailureReason.NOT_CONNECTED, result.failure)
    }

    @Test
    fun `driver rejection timeout and cancellation preserve caller request ids`() = runTest {
        val provider = FakeProvider()
        val manager = manager(provider)
        manager.connect(candidate("11:22:33:44:55:66"), unusedFactory)
        val session = provider.sessions.single()
        val outcomes = listOf(
            OperationPhase.FAILED to moe.chenxy.headphones.core.operation.FailureReason.DEVICE_REJECTED,
            OperationPhase.TIMED_OUT to moe.chenxy.headphones.core.operation.FailureReason.TIMEOUT,
            OperationPhase.CANCELLED to moe.chenxy.headphones.core.operation.FailureReason.CANCELLED,
        )

        outcomes.forEachIndexed { index, (phase, failure) ->
            val requestId = RequestId("ipc-terminal-$index")
            session.nextExecutePhase = phase
            session.nextExecuteFailure = failure

            val result = manager.execute(firstTarget, FeatureCommand.SetLowLatency(true), requestId)
            runCurrent()

            assertEquals(requestId, result.requestId)
            assertEquals(phase, result.phase)
            assertEquals(failure, result.failure)
            assertEquals(requestId, manager.snapshot.value?.lastOperation?.requestId)
            assertEquals(phase, manager.snapshot.value?.lastOperation?.phase)
        }
    }

    @Test
    fun `superseded generation preserves id and cannot publish its late terminal event`() = runTest {
        val provider = FakeProvider()
        val manager = manager(provider)
        manager.connect(candidate("11:22:33:44:55:66"), unusedFactory)
        val old = provider.sessions.single()
        old.executeStarted = CompletableDeferred()
        old.executeGate = CompletableDeferred()
        val requestId = RequestId("ipc-old-generation")

        val pending = async {
            manager.execute(firstTarget, FeatureCommand.SetLowLatency(true), requestId)
        }
        old.executeStarted!!.await()
        manager.connect(candidate("AA:BB:CC:DD:EE:FF"), unusedFactory)
        old.executeGate!!.complete(Unit)
        val result = pending.await()
        runCurrent()

        assertEquals(requestId, result.requestId)
        assertEquals(
            moe.chenxy.headphones.core.operation.FailureReason.GENERATION_INVALIDATED,
            result.failure,
        )
        assertNull(manager.snapshot.value?.lastOperation)
    }

    @Test
    fun `disconnect retains last state as stale and prevents reconnect`() = runTest {
        val provider = FakeProvider()
        val manager = manager(provider)
        manager.connect(candidate("11:22:33:44:55:66"), unusedFactory)
        val session = provider.sessions.single()
        session.emitState(
            HeadphoneState(
                lowLatency = moe.chenxy.headphones.core.feature.FeatureValue<Boolean>()
                    .withConfirmed(
                        true,
                        moe.chenxy.headphones.core.feature.ValueSource.QUERY_RESPONSE,
                        1,
                    ),
            ),
        )
        runCurrent()

        manager.disconnect()

        assertTrue(manager.snapshot.value?.connection is SessionState.Idle)
        assertEquals(true, manager.snapshot.value?.state?.lowLatency?.stale)
        assertEquals(DisconnectCause.REQUESTED, session.disconnectCause)
    }

    @Test
    fun `retryable failure creates bounded new generations`() = runTest {
        val provider = FakeProvider(connectFailure = DisconnectCause.LINK_LOST)
        val manager = HeadphoneSessionManager(
            DriverRegistry(listOf(provider)),
            backgroundScope,
            reconnectPolicy = ReconnectPolicy(
                maxAttempts = 2,
                initialDelayMillis = 0,
                maxDelayMillis = 0,
            ),
            delayForReconnect = {},
        )

        manager.connect(candidate("11:22:33:44:55:66"), unusedFactory)
        repeat(4) { runCurrent() }

        assertEquals(3, provider.sessions.size)
        assertEquals(3L, manager.snapshot.value?.generationId)
        assertTrue(manager.snapshot.value?.connection is SessionState.Failed)
    }

    @Test
    fun `non retryable failure never loops`() = runTest {
        val provider = FakeProvider(connectFailure = DisconnectCause.PERMISSION_DENIED)
        val manager = manager(provider)

        manager.connect(candidate("11:22:33:44:55:66"), unusedFactory)
        advanceUntilIdle()

        assertEquals(1, provider.sessions.size)
    }

    @Test
    fun `switching device cancels pending reconnect before starting replacement`() = runTest {
        val delayStarted = CompletableDeferred<Unit>()
        val holdReconnect = CompletableDeferred<Unit>()
        val provider = FakeProvider(
            connectFailures = listOf(DisconnectCause.LINK_LOST, null),
        )
        val manager = HeadphoneSessionManager(
            DriverRegistry(listOf(provider)),
            backgroundScope,
            reconnectPolicy = ReconnectPolicy(
                maxAttempts = 1,
                initialDelayMillis = 1,
                maxDelayMillis = 1,
            ),
            delayForReconnect = {
                delayStarted.complete(Unit)
                holdReconnect.await()
            },
        )

        manager.connect(candidate("11:22:33:44:55:66"), unusedFactory)
        runCurrent()
        assertTrue(delayStarted.isCompleted)

        manager.connect(candidate("AA:BB:CC:DD:EE:FF"), unusedFactory)
        runCurrent()

        assertEquals(2, provider.sessions.size)
        assertEquals(DeviceId.fromAddress("AA:BB:CC:DD:EE:FF"), manager.snapshot.value?.deviceId)
        assertTrue(manager.snapshot.value?.connection is SessionState.Ready)
    }

    @Test
    fun `unsupported explicit candidate preserves active opening and retrying owners`() = runTest {
        val unsupported = candidate("00:11:22:33:44:55").copy(displayName = "Unsupported")
        val first = candidate("11:22:33:44:55:66")
        val open = CompletableDeferred<Unit>()
        val retry = CompletableDeferred<Unit>()
        val provider = FakeProvider(connectFailure = DisconnectCause.LINK_LOST, openGate = open)
        val manager = HeadphoneSessionManager(
            DriverRegistry(listOf(provider)), backgroundScope,
            reconnectPolicy = ReconnectPolicy(maxAttempts = 1),
            delayForReconnect = { retry.await() },
        )
        val pending = async { manager.connect(first, unusedFactory) }
        runCurrent()
        val opening = manager.snapshot.value
        assertNull(manager.connect(unsupported, unusedFactory))
        assertSame(opening, manager.snapshot.value)
        open.complete(Unit)
        pending.await()
        runCurrent()
        val retrying = manager.snapshot.value
        assertTrue(retrying?.connection is SessionState.Reconnecting)
        assertNull(manager.connect(unsupported, unusedFactory))
        assertSame(retrying, manager.snapshot.value)
        assertNull(manager.autoConnect(unsupported, unusedFactory))
        assertSame(retrying, manager.snapshot.value)
        manager.disconnect()
        retry.complete(Unit)
        runCurrent()
        assertEquals(1, provider.sessions.size)
        assertTrue(manager.snapshot.value?.connection is SessionState.Idle)

        val readyManager = manager(FakeProvider())
        readyManager.connect(first, unusedFactory)
        val ready = readyManager.snapshot.value
        assertNull(readyManager.connect(unsupported, unusedFactory))
        assertSame(ready, readyManager.snapshot.value)
    }

    @Test
    fun `unsupported idle candidate is diagnostic only and auto connect leaves it untouched`() = runTest {
        val manager = manager(FakeProvider())
        val unsupported = candidate("00:11:22:33:44:55").copy(displayName = "Unsupported")
        assertNull(manager.autoConnect(unsupported, unusedFactory))
        assertNull(manager.snapshot.value)
        assertNull(manager.connect(unsupported, unusedFactory))
        val diagnostic = manager.snapshot.value!!
        assertEquals(FailureCategory.UNSUPPORTED_DEVICE, (diagnostic.connection as SessionState.Failed).category)
        assertNull(manager.activeSession())
        assertNull(manager.autoConnect(unsupported, unusedFactory))
        assertSame(diagnostic, manager.snapshot.value)
        assertNull(manager.connect(unsupported, unusedFactory))
        assertEquals(diagnostic.generationId + 1, manager.snapshot.value?.generationId)
    }

    @Test
    fun `duplicate during creation reuses reservation and discarded creation closes once`() = runTest {
        val creation = CompletableDeferred<Unit>()
        val provider = FakeProvider(creationGate = creation)
        val manager = manager(provider)
        val candidate = candidate("11:22:33:44:55:66")
        val first = async { manager.connect(candidate, unusedFactory) }
        runCurrent()
        assertEquals(1L, manager.connect(candidate, unusedFactory))
        assertEquals(1, provider.sessions.size)
        manager.disconnect()
        assertTrue(manager.snapshot.value?.connection is SessionState.Idle)
        creation.complete(Unit)
        assertEquals(1L, first.await())
        val discarded = provider.sessions.single()
        assertEquals(0, discarded.connectCount)
        assertEquals(1, discarded.disconnectCount)
        assertEquals(DisconnectCause.REQUESTED, discarded.disconnectCause)
        discarded.emitReady()
        runCurrent()
        assertTrue(manager.snapshot.value?.connection is SessionState.Idle)
    }

    @Test
    fun `replacement reserves during blocked old close and disconnect invalidates the pending open`() = runTest {
        val open = CompletableDeferred<Unit>()
        val close = CompletableDeferred<Unit>()
        val provider = FakeProvider(openGate = open, closeGate = close)
        val manager = manager(provider)
        val a = async { manager.connect(candidate("11:22:33:44:55:66"), unusedFactory) }
        runCurrent()
        val old = provider.sessions.single()
        assertEquals(1, old.connectCount)
        val b = async { manager.connect(candidate("AA:BB:CC:DD:EE:FF"), unusedFactory) }
        runCurrent()
        assertEquals(1, provider.sessions.size)
        assertEquals(2L, manager.snapshot.value?.generationId)
        val disconnect = async { manager.disconnect() }
        runCurrent()
        assertTrue(manager.snapshot.value?.connection is SessionState.Idle)
        old.emitReady()
        close.complete(Unit)
        disconnect.await()
        a.await()
        b.await()
        assertEquals(1, provider.sessions.size)
        assertEquals(1, old.disconnectCount)
        assertTrue(manager.snapshot.value?.connection is SessionState.Idle)
    }

    @Test
    fun `replacement opens only after the superseded opening session closes`() = runTest {
        val open = CompletableDeferred<Unit>()
        val close = CompletableDeferred<Unit>()
        val provider = FakeProvider(openGate = open, closeGate = close)
        val manager = manager(provider)
        val a = async { manager.connect(candidate("11:22:33:44:55:66"), unusedFactory) }
        runCurrent()
        val old = provider.sessions.single()
        val b = async { manager.connect(candidate("AA:BB:CC:DD:EE:FF"), unusedFactory) }
        runCurrent()
        assertEquals(1, provider.sessions.size)
        assertEquals(1, old.disconnectCount)
        assertEquals(2L, manager.snapshot.value?.generationId)
        close.complete(Unit)
        open.complete(Unit)
        assertEquals(1L, a.await())
        assertEquals(2L, b.await())
        assertEquals(DisconnectCause.SUPERSEDED, old.disconnectCause)
        assertEquals(2, provider.sessions.size)
        assertTrue(manager.snapshot.value?.connection is SessionState.Ready)
    }

    @Test
    fun `commands and refresh admitted from A cannot reach B or a new A`() = runTest {
        for (replacement in listOf("AA:BB:CC:DD:EE:FF", "11:22:33:44:55:66")) {
            val provider = FakeProvider()
            val manager = manager(provider)
            manager.connect(candidate("11:22:33:44:55:66"), unusedFactory)
            val old = provider.sessions.single()
            old.executeGate = CompletableDeferred()
            val inFlight = async {
                manager.execute(firstTarget, FeatureCommand.SetLowLatency(true), RequestId("in-flight"))
            }
            runCurrent()
            val queued = async(start = CoroutineStart.UNDISPATCHED) {
                manager.execute(firstTarget, FeatureCommand.SetLowLatency(false), RequestId("queued"))
            }
            manager.disconnect()
            manager.connect(candidate(replacement), unusedFactory)
            val current = provider.sessions.last()
            for ((id, task) in listOf("in-flight" to inFlight, "queued" to queued)) {
                val result = task.await()
                assertEquals(RequestId(id), result.requestId)
                assertEquals(FailureReason.GENERATION_INVALIDATED, result.failure)
            }
            assertEquals(FailureReason.GENERATION_INVALIDATED,
                manager.execute(firstTarget, FeatureCommand.SetLowLatency(true)).failure)
            manager.refresh(firstTarget, emptySet())
            assertEquals(0, current.executeCount)
            assertEquals(0, current.refreshCount)
            assertEquals(1, old.executeCount)
        }
    }

    @Test
    fun `matching refresh enters only a Ready session and is canceled on replacement`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val provider = FakeProvider(openGate = gate)
        val manager = manager(provider)
        val first = candidate("11:22:33:44:55:66")
        val opening = async { manager.connect(first, unusedFactory) }
        runCurrent()
        val old = provider.sessions.single()
        old.emitOpening()
        runCurrent()
        assertTrue(manager.snapshot.value?.connection is SessionState.TransportConnecting)
        manager.refresh(firstTarget, emptySet())
        assertEquals(0, old.refreshCount)

        gate.complete(Unit)
        opening.await()
        old.refreshGate = CompletableDeferred()
        val refresh = async { manager.refresh(firstTarget, emptySet()) }
        runCurrent()
        assertEquals(1, old.refreshCount)
        manager.connect(candidate("AA:BB:CC:DD:EE:FF"), unusedFactory)
        refresh.await()
        assertTrue(old.refreshCancelled)
        assertEquals(0, provider.sessions.last().refreshCount)
    }

    @Test
    fun `refresh stays outside driver during Failed Reconnecting and Idle`() = runTest {
        for (retry in listOf(false, true)) {
            val provider = FakeProvider(connectFailure = DisconnectCause.LINK_LOST)
            val manager = HeadphoneSessionManager(
                DriverRegistry(listOf(provider)),
                backgroundScope,
                reconnectPolicy = ReconnectPolicy(maxAttempts = if (retry) 1 else 0),
                delayForReconnect = { CompletableDeferred<Unit>().await() },
            )
            manager.connect(candidate("11:22:33:44:55:66"), unusedFactory)
            val state = manager.snapshot.value?.connection
            assertTrue(if (retry) state is SessionState.Reconnecting else state is SessionState.Failed)
            manager.refresh(firstTarget, emptySet())
            assertEquals(0, provider.sessions.single().refreshCount)
            manager.disconnect()
            assertTrue(manager.snapshot.value?.connection is SessionState.Idle)
            manager.refresh(firstTarget, emptySet())
            assertEquals(0, provider.sessions.single().refreshCount)
        }
    }

    @Test
    fun `ordinary command cancellation preserves request and generation`() = runTest {
        val provider = FakeProvider()
        val manager = manager(provider)
        manager.connect(candidate("11:22:33:44:55:66"), unusedFactory)
        val session = provider.sessions.single()
        session.executeGate = CompletableDeferred()
        val id = RequestId("cancelled")
        val received = CompletableDeferred<OperationResult>()
        val caller = launch(start = CoroutineStart.UNDISPATCHED) {
            received.complete(manager.execute(firstTarget, FeatureCommand.SetLowLatency(true), id))
        }
        runCurrent()
        caller.cancel()
        val result = received.await()
        assertEquals(id, result.requestId)
        assertEquals(FailureReason.CANCELLED, result.failure)
        assertTrue(manager.snapshot.value?.connection is SessionState.Ready)
    }

    private val firstTarget = SessionTarget(DeviceId.fromAddress("11:22:33:44:55:66"), 1L)

    private fun kotlinx.coroutines.test.TestScope.manager(
        provider: FakeProvider,
        clock: () -> Long = System::currentTimeMillis,
    ) =
        HeadphoneSessionManager(
            DriverRegistry(listOf(provider)),
            backgroundScope,
            reconnectPolicy = ReconnectPolicy(maxAttempts = 0),
            clock = clock,
        )

    @Test
    fun `ambiguous explicit and automatic candidates leave the current owner intact`() = runTest {
        val first = FakeProvider()
        val other = object : HeadphoneDriverProvider by FakeProvider() {
            override val vendorId = VendorId("other")
            override fun inspect(candidate: DeviceCandidate): DetectionEvidence? =
                if (candidate.displayName == "Ambiguous") {
                    DetectionEvidence(vendorId, DetectionConfidence.TRANSPORT_EVIDENCE, listOf("test"), listOf(TransportKind.CLASSIC_SPP))
                } else {
                    null
                }
        }
        val manager = HeadphoneSessionManager(
            DriverRegistry(listOf(first, other)), backgroundScope,
            reconnectPolicy = ReconnectPolicy(maxAttempts = 0),
        )
        val owner = candidate("11:22:33:44:55:66")
        assertEquals(1L, manager.connect(owner, unusedFactory))
        val current = manager.snapshot.value
        val otherDevice = candidate("22:33:44:55:66:77")
        val ambiguous = otherDevice.copy(
            identity = otherDevice.identity.copy(vendorId = null),
            displayName = "Ambiguous",
        )
        assertNull(manager.connect(ambiguous, unusedFactory))
        assertNull(manager.autoConnect(ambiguous, unusedFactory))
        assertNull(manager.connectFromProfile(ambiguous, unusedFactory))
        assertEquals(current, manager.snapshot.value)
        assertEquals(1, first.sessions.size)
    }

    private fun candidate(address: String) = DeviceCandidate(
        identity = DeviceIdentity(
            DeviceId.fromAddress(address),
            VendorId("oppo"),
            address,
        ),
        displayName = "OPPO Enco Test",
        bonded = true,
        advertisedUuids = setOf("oppo-spp"),
        availableTransports = setOf(TransportKind.CLASSIC_SPP),
    )

    private companion object {
        val unusedFactory = object : TransportFactory {
            override suspend fun create(
                device: DeviceIdentity,
                spec: TransportSpec,
            ): ByteTransport = error("fake provider creates no transport")
        }
    }
}

private class FakeProvider(
    private val connectFailure: DisconnectCause? = null,
    private val connectFailures: List<DisconnectCause?>? = null,
    private val confidence: DetectionConfidence = DetectionConfidence.TRANSPORT_EVIDENCE,
    private val creationGate: CompletableDeferred<Unit>? = null,
    private val openGate: CompletableDeferred<Unit>? = null,
    private val closeGate: CompletableDeferred<Unit>? = null,
    private val preferredTransports: (DeviceCandidate) -> List<TransportKind> = { it.availableTransports.toList() },
) : HeadphoneDriverProvider {
    override val vendorId: VendorId = VendorId("oppo")
    val sessions = mutableListOf<FakeSession>()

    override fun inspect(candidate: DeviceCandidate) = if (candidate.displayName == "Unsupported") null else DetectionEvidence(
        vendorId,
        confidence,
        listOf("test"),
        preferredTransports(candidate),
    )

    override suspend fun createSession(context: DriverSessionContext): HeadphoneSession {
        val failure = connectFailures?.getOrNull(sessions.size) ?: connectFailure
        val candidate = context.candidate
        val transport = preferredTransports(candidate).first { it in candidate.availableTransports }
        val session = FakeSession(candidate, transport, failure, openGate, closeGate).also(sessions::add)
        creationGate?.await()
        return session
    }
}

private class FakeSession(
    private val candidate: DeviceCandidate,
    private val transport: TransportKind,
    private val connectFailure: DisconnectCause?,
    private val openGate: CompletableDeferred<Unit>?,
    private val closeGate: CompletableDeferred<Unit>?,
) : HeadphoneSession {
    private val _connection = MutableStateFlow<SessionState>(
        SessionState.Idle(candidate.identity.id, 1),
    )
    override val connection: StateFlow<SessionState> = _connection.asStateFlow()
    private val _profile = MutableStateFlow<DeviceProfile?>(null)
    override val profile: StateFlow<DeviceProfile?> = _profile.asStateFlow()
    private val _state = MutableStateFlow(HeadphoneState())
    override val state: StateFlow<HeadphoneState> = _state.asStateFlow()
    private val _operations = MutableSharedFlow<OperationEvent>(extraBufferCapacity = 8)
    override val operations: Flow<OperationEvent> = _operations.asSharedFlow()
    var connectCount = 0
    var beforeReady: (() -> Unit)? = null
    var disconnectCount = 0
    var executeCount = 0
    var refreshCount = 0
    var refreshGate: CompletableDeferred<Unit>? = null
    var refreshCancelled = false
    var disconnectCause: DisconnectCause? = null
    var lastExecuteRequestId: RequestId? = null
    var executeStarted: CompletableDeferred<Unit>? = null
    var executeGate: CompletableDeferred<Unit>? = null
    var extensionTransport: ByteTransport? = null
    var nextExecutePhase = OperationPhase.READ_BACK_CONFIRMED
    var nextExecuteFailure: moe.chenxy.headphones.core.operation.FailureReason? = null

    override suspend fun connect() {
        connectCount++
        openGate?.await()
        _connection.value = if (connectFailure == null) {
            beforeReady?.invoke()
            SessionState.Ready(candidate.identity.id, 1, transport)
        } else {
            SessionState.Failed(
                candidate.identity.id,
                1,
                FailureCategory.TRANSPORT,
                connectFailure,
            )
        }
    }

    override suspend fun refresh(featureIds: Set<FeatureId>) {
        refreshCount++
        try {
            refreshGate?.await()
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            refreshCancelled = true
            throw cancelled
        }
    }

    override fun validateExtensionWrite(command: FeatureCommand.SetExtension): FailureReason? =
        if (extensionTransport == null) FailureReason.NOT_SUPPORTED else null

    override suspend fun execute(command: FeatureCommand, requestId: RequestId?): OperationResult {
        executeCount++
        if (command is FeatureCommand.SetExtension) extensionTransport?.write(command.value.encodeToByteArray())
        val id = requestId ?: RequestId("fake")
        lastExecuteRequestId = id
        executeStarted?.complete(Unit)
        executeGate?.await()
        _operations.emit(
            OperationEvent(
                id,
                command,
                nextExecutePhase,
                1,
                1,
                nextExecuteFailure,
            ),
        )
        return OperationResult(id, nextExecutePhase, nextExecuteFailure)
    }

    override suspend fun disconnect(cause: DisconnectCause) {
        disconnectCount++
        closeGate?.await()
        disconnectCause = cause
        _connection.value = SessionState.Idle(candidate.identity.id, 1)
    }

    fun emitReady() {
        _connection.value = SessionState.Ready(candidate.identity.id, 1, transport)
    }

    fun emitOpening() {
        _connection.value = SessionState.TransportConnecting(candidate.identity.id, 1, transport)
    }

    fun emitState(value: HeadphoneState) {
        _state.value = value
    }

    fun emitProfile(value: DeviceProfile) {
        _profile.value = value
    }

    fun emitOperation(requestId: String) {
        _operations.tryEmit(
            OperationEvent(
                RequestId(requestId),
                FeatureCommand.RefreshAll,
                OperationPhase.SENT,
                1,
                1,
            ),
        )
    }
}
