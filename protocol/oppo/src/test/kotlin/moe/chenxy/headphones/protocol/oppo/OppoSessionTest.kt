package moe.chenxy.headphones.protocol.oppo

import moe.chenxy.headphones.protocol.oppo.session.OppoDriverProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import moe.chenxy.headphones.core.device.DeviceCandidate
import moe.chenxy.headphones.core.device.DeviceId
import moe.chenxy.headphones.core.device.DeviceIdentity
import moe.chenxy.headphones.core.device.TransportKind
import moe.chenxy.headphones.core.driver.DriverSessionContext
import moe.chenxy.headphones.core.feature.BatteryComponent
import moe.chenxy.headphones.core.feature.EvidenceLevel
import moe.chenxy.headphones.core.feature.EqualizerCurve
import moe.chenxy.headphones.core.feature.EqualizerPreset
import moe.chenxy.headphones.core.feature.FeatureId
import moe.chenxy.headphones.core.feature.NoiseControlMode
import moe.chenxy.headphones.core.feature.SpatialAudioMode
import moe.chenxy.headphones.core.feature.ValueSource
import moe.chenxy.headphones.core.operation.FeatureCommand
import moe.chenxy.headphones.core.operation.FailureReason
import moe.chenxy.headphones.core.operation.OperationEvent
import moe.chenxy.headphones.core.operation.OperationPhase
import moe.chenxy.headphones.core.operation.RequestId
import moe.chenxy.headphones.core.session.DisconnectCause
import moe.chenxy.headphones.core.session.SessionState
import moe.chenxy.headphones.core.transport.ByteTransport
import moe.chenxy.headphones.core.transport.TransportFactory
import moe.chenxy.headphones.core.transport.TransportSpec
import moe.chenxy.headphones.core.transport.TransportState
import moe.chenxy.headphones.core.transport.TransportWriteResult
import moe.chenxy.headphones.protocol.oppo.feature.equalizer.OppoCustomEqualizerFeature
import moe.chenxy.headphones.protocol.oppo.message.OppoCommand
import moe.chenxy.headphones.protocol.oppo.message.OppoFeature
import moe.chenxy.headphones.protocol.oppo.message.OppoMessage
import moe.chenxy.headphones.protocol.oppo.message.OppoMessageCodec
import moe.chenxy.headphones.protocol.oppo.session.OppoSession
import moe.chenxy.headphones.protocol.oppo.session.matchesOppoResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class OppoSessionTest {

    @Test
    fun `connect requires protocol replies before ready and reduces initial state`() = runBlocking {
        val transport = FakeOppoTransport()
        val session = session(transport)

        session.connect()

        assertTrue(session.connection.value is SessionState.Ready)
        assertEquals(
            session.state.value.toString(),
            76,
            session.state.value.batteries.values.firstOrNull()?.level,
        )
        assertEquals(NoiseControlMode.OFF, session.state.value.noiseControl.confirmed)
        assertEquals("1.2.3", session.state.value.firmware)
        val requestedBatchFeatures = transport.requests
            .first { it.command == OppoCommand.QUERY_BATCH_STATUS }
            .payload
            .drop(1)
            .map { it.toInt() and 0xFF }
        assertTrue(0x37 in requestedBatchFeatures)
        assertFalse(0x1C in requestedBatchFeatures)
        assertTrue(session.profile.value!!.canWrite(
            moe.chenxy.headphones.core.feature.FeatureId.NOISE_CONTROL,
        ))
        session.disconnect()
    }

    @Test
    fun `set acknowledgement alone never confirms a value`() = runBlocking {
        val transport = FakeOppoTransport(confirmAncWrites = false)
        val session = session(transport)
        session.connect()
        val events = CopyOnWriteArrayList<OperationEvent>()
        val collector: Job = CoroutineScope(Dispatchers.Default).launch(
            start = CoroutineStart.UNDISPATCHED,
        ) {
            session.operations.collect(events::add)
        }
        yield()

        val result = session.execute(
            FeatureCommand.SetNoiseControl(NoiseControlMode.NOISE_CANCELLATION),
        )

        assertEquals(result.toString(), OperationPhase.TIMED_OUT, result.phase)
        assertEquals(NoiseControlMode.OFF, session.state.value.noiseControl.confirmed)
        assertNull(session.state.value.noiseControl.pending)
        assertTrue(events.any { it.phase == OperationPhase.DEVICE_ACCEPTED })
        assertFalse(events.any { it.phase == OperationPhase.READ_BACK_CONFIRMED })
        collector.cancel()
        session.disconnect()
    }

    @Test
    fun `explicit readback confirms an accepted write`() = runBlocking {
        val transport = FakeOppoTransport(confirmAncWrites = true)
        val session = session(transport)
        session.connect()

        val result = session.execute(
            FeatureCommand.SetNoiseControl(NoiseControlMode.NOISE_CANCELLATION),
        )

        assertEquals(result.toString(), OperationPhase.READ_BACK_CONFIRMED, result.phase)
        assertEquals(
            NoiseControlMode.NOISE_CANCELLATION,
            session.state.value.noiseControl.confirmed,
        )
        assertEquals(ValueSource.READ_BACK, session.state.value.noiseControl.source)
        assertNull(session.state.value.noiseControl.pending)
        session.disconnect()
    }

    @Test
    fun `device rejection rolls pending back without changing confirmed`() = runBlocking {
        val transport = FakeOppoTransport(rejectAncWrites = true)
        val session = session(transport)
        session.connect()

        val result = session.execute(
            FeatureCommand.SetNoiseControl(NoiseControlMode.NOISE_CANCELLATION),
        )

        assertEquals(OperationPhase.FAILED, result.phase)
        assertEquals(NoiseControlMode.OFF, session.state.value.noiseControl.confirmed)
        assertNull(session.state.value.noiseControl.pending)
        session.disconnect()
    }

    @Test
    fun `unknown model cannot write an unadvertised spatial feature`() = runBlocking {
        val transport = FakeOppoTransport()
        val session = session(transport, model = "OPPO Enco Buds 3")
        session.connect()

        val result = session.execute(
            FeatureCommand.SetSpatialAudio(
                moe.chenxy.headphones.core.feature.SpatialAudioMode.FIXED,
            ),
        )

        assertEquals(OperationPhase.FAILED, result.phase)
        assertEquals(FailureReason.NOT_SUPPORTED, result.failure)
        assertFalse(result.succeeded)
        assertEquals(
            moe.chenxy.headphones.core.feature.SpatialAudioMode.OFF,
            session.state.value.spatialAudio.confirmed,
        )
        session.disconnect()
    }

    @Test
    fun `missing or invalid capability replies permit reads but authorize no writes`() = runBlocking {
        for (capabilityReply in listOf(null, byteArrayOf(0), byteArrayOf(1))) {
            val transport = FakeOppoTransport(customEqSupported = true)
            transport.intercept = { request ->
                if (request.command == OppoCommand.QUERY_CAPABILITY) {
                    capabilityReply?.let { transport.reply(request, it) }
                    true
                } else false
            }
            val session = session(transport)
            session.connect()
            try {
                assertTrue(session.connection.value is SessionState.Ready)
                assertEquals(76, session.state.value.batteries[BatteryComponent.LEFT]?.level)
                val profile = requireNotNull(session.profile.value)
                assertEquals(SpatialAudioMode.OFF, session.state.value.spatialAudio.confirmed)
                assertFalse(profile.canWrite(FeatureId.SPATIAL_AUDIO))
                assertTrue(profile.canRead(FeatureId.EQUALIZER))
                assertFalse(profile.canWrite(FeatureId.EQUALIZER))
                assertTrue(requireNotNull(profile.capability(FeatureId.EQUALIZER)?.equalizerCurveSpec)
                    .writableSlotIds.isEmpty())
                val curve = requireNotNull(session.state.value.equalizerCurve.confirmed)
                val writes = listOf(
                    FeatureCommand.SetSpatialAudio(SpatialAudioMode.FIXED),
                    FeatureCommand.SetEqualizerPreset(EqualizerPreset(curve.slotId)),
                    FeatureCommand.SetEqualizerCurve(curve),
                    FeatureCommand.RenameEqualizerPreset(EqualizerPreset(curve.slotId, "New name")),
                    FeatureCommand.DeleteEqualizerPreset(curve.slotId),
                    FeatureCommand.SetNoiseControl(NoiseControlMode.TRANSPARENCY),
                    FeatureCommand.SetLowLatency(true),
                    FeatureCommand.SetSpatialSoundSwitch(true),
                    FeatureCommand.SetDualDeviceConnection(true),
                )
                val before = transport.requests.size
                for (command in writes) {
                    assertEquals(OperationPhase.FAILED, session.execute(command).phase)
                }
                assertEquals(before, transport.requests.size)
            } finally {
                session.disconnect()
            }
        }
    }

    @Test
    fun `set response echo still requires an explicit equalizer readback`() = runBlocking {
        val transport = FakeOppoTransport(echoEqWrites = true)
        val session = session(transport)
        session.connect()
        val initialQueries = transport.requests.count { it.command == OppoCommand.QUERY_EQ }

        val result = session.execute(
            FeatureCommand.SetEqualizerPreset(EqualizerPreset("oppo:1")),
        )

        assertEquals(OperationPhase.READ_BACK_CONFIRMED, result.phase)
        assertEquals("oppo:1", session.state.value.equalizer.confirmed?.id)
        assertEquals(ValueSource.READ_BACK, session.state.value.equalizer.source)
        assertEquals(
            initialQueries + 1,
            transport.requests.count { it.command == OppoCommand.QUERY_EQ },
        )
        session.disconnect()
    }

    @Test
    fun `caller request id owns the complete operation sequence and internal ids remain unique`() = runBlocking {
        val transport = FakeOppoTransport(confirmAncWrites = true)
        val session = session(transport)
        session.connect()
        val events = CopyOnWriteArrayList<OperationEvent>()
        val collector = launch(start = CoroutineStart.UNDISPATCHED) {
            session.operations.collect(events::add)
        }
        val callerId = RequestId("ipc-oppo-42")

        val result = session.execute(
            FeatureCommand.SetNoiseControl(NoiseControlMode.NOISE_CANCELLATION),
            callerId,
        )
        yield()
        val callerEvents = events.toList()
        val internalResult = session.execute(
            FeatureCommand.SetNoiseControl(NoiseControlMode.OFF),
        )

        assertEquals(callerId, result.requestId)
        assertEquals(OperationPhase.READ_BACK_CONFIRMED, result.phase)
        assertTrue(callerEvents.isNotEmpty())
        assertTrue(callerEvents.all { it.requestId == callerId })
        assertEquals(result.phase, callerEvents.last().phase)
        assertTrue(internalResult.requestId != callerId)
        collector.cancel()
        session.disconnect()
    }

    @Test
    fun `smart ANC active strength is part of the unified state`() = runBlocking {
        val transport = FakeOppoTransport()
        val session = session(transport)
        session.connect()

        transport.emitNotification(byteArrayOf(0x03, 0x04, 0x01, 0x20))

        val state = withTimeout(1_000) {
            session.state.first {
                it.noiseControlActiveMode == NoiseControlMode.NOISE_CANCELLATION_MEDIUM
            }
        }
        assertEquals(
            NoiseControlMode.NOISE_CANCELLATION_MEDIUM,
            state.noiseControlActiveMode,
        )
        session.disconnect()
    }

    @Test
    fun `wear notification promotes wear capability evidence`() = runBlocking {
        val transport = FakeOppoTransport()
        val session = session(transport)
        session.connect()
        assertEquals(
            EvidenceLevel.ASSUMED,
            session.profile.value!!.capability(FeatureId.WEAR_DETECTION)!!.evidence,
        )

        transport.emitNotification(byteArrayOf(0x02, 0x02, 0x01, 0x07, 0x02, 0x07))

        val profile = withTimeout(1_000) {
            session.profile.first {
                it?.capability(FeatureId.WEAR_DETECTION)?.evidence == EvidenceLevel.VERIFIED
            }
        }
        assertEquals(
            EvidenceLevel.VERIFIED,
            profile!!.capability(FeatureId.WEAR_DETECTION)!!.evidence,
        )
        session.disconnect()
    }

    @Test
    fun `advertised custom EQ performs exact write readback and restore cycle`() = runBlocking {
        val transport = FakeOppoTransport(customEqSupported = true)
        val session = session(transport)
        session.connect()

        val original = requireNotNull(session.state.value.equalizerCurve.confirmed)
        assertEquals(listOf(0, 1, -1, 2, -2, 3), original.gains)
        val spec = requireNotNull(
            session.profile.value!!.capability(FeatureId.EQUALIZER)!!.equalizerCurveSpec,
        )
        assertTrue(original.slotId in spec.writableSlotIds)
        assertTrue(OppoCustomEqualizerFeature.CREATION_SLOT_ID in spec.writableSlotIds)

        val changed = EqualizerCurve(original.slotId, original.gains.toMutableList().apply {
            this[0] += 1
        })
        val changedResult = session.execute(FeatureCommand.SetEqualizerCurve(changed))

        assertEquals(OperationPhase.READ_BACK_CONFIRMED, changedResult.phase)
        assertEquals(changed, session.state.value.equalizerCurve.confirmed)
        assertEquals(ValueSource.READ_BACK, session.state.value.equalizerCurve.source)
        assertTrue(transport.requests.any { it.command == OppoCommand.SET_CUSTOM_EQ })

        val restoreResult = session.execute(FeatureCommand.SetEqualizerCurve(original))

        assertEquals(OperationPhase.READ_BACK_CONFIRMED, restoreResult.phase)
        assertEquals(original, session.state.value.equalizerCurve.confirmed)
        val writeCount = transport.requests.count { it.command == OppoCommand.SET_CUSTOM_EQ }
        val invalid = session.execute(
            FeatureCommand.SetEqualizerCurve(EqualizerCurve(original.slotId, listOf(7, 1, -1, 2, -2, 3))),
        )
        assertEquals(OperationPhase.FAILED, invalid.phase)
        assertEquals(FailureReason.NOT_SUPPORTED, invalid.failure)
        assertEquals(writeCount, transport.requests.count { it.command == OppoCommand.SET_CUSTOM_EQ })
        session.disconnect()
    }

    @Test
    fun `Air5s without a custom slot creates one and confirms its assigned id`() = runBlocking {
        val transport = FakeOppoTransport(
            customEqSupported = true,
            customEqInitiallyPresent = false,
        )
        val session = session(transport)
        session.connect()

        assertNull(session.state.value.equalizerCurve.confirmed)
        val spec = requireNotNull(
            session.profile.value!!.capability(FeatureId.EQUALIZER)!!.equalizerCurveSpec,
        )
        assertEquals(
            setOf(OppoCustomEqualizerFeature.CREATION_SLOT_ID),
            spec.writableSlotIds,
        )
        val requested = EqualizerCurve(
            OppoCustomEqualizerFeature.CREATION_SLOT_ID,
            List(spec.bands.size) { 0 },
        )

        val result = session.execute(FeatureCommand.SetEqualizerCurve(requested))

        assertEquals(OperationPhase.READ_BACK_CONFIRMED, result.phase)
        val confirmed = requireNotNull(session.state.value.equalizerCurve.confirmed)
        assertEquals("oppo:eq:custom:5", confirmed.slotId)
        assertEquals(requested.gains, confirmed.gains)
        assertNull(session.state.value.equalizerCurve.pending)
        session.disconnect()
    }

    @Test
    fun `custom EQ can be renamed and deleted with device readback confirmation`() = runBlocking {
        val transport = FakeOppoTransport(customEqSupported = true)
        val session = session(transport)
        session.connect()
        val slotId = "oppo:eq:custom:5"
        val originalCurve = requireNotNull(session.state.value.equalizerCurve.confirmed)

        val renamed = session.execute(
            FeatureCommand.RenameEqualizerPreset(EqualizerPreset(slotId, "Studio")),
        )

        assertEquals(OperationPhase.READ_BACK_CONFIRMED, renamed.phase)
        assertEquals(
            "Studio",
            session.profile.value!!.capability(FeatureId.EQUALIZER)!!.valueLabels[slotId],
        )
        assertEquals(originalCurve, session.state.value.equalizerCurve.confirmed)

        val deleted = session.execute(FeatureCommand.DeleteEqualizerPreset(slotId))

        assertEquals(OperationPhase.READ_BACK_CONFIRMED, deleted.phase)
        assertTrue(
            slotId !in session.profile.value!!.capability(FeatureId.EQUALIZER)!!.allowedValues,
        )
        assertEquals("oppo:0", session.state.value.equalizer.confirmed?.id)
        assertNull(session.state.value.equalizerCurve.confirmed)
        assertEquals(
            listOf(
                OppoCustomEqualizerFeature.ACTION_UPDATE_OR_SELECT,
                OppoCustomEqualizerFeature.ACTION_DELETE,
            ),
            transport.requests
                .filter { it.command == OppoCommand.SET_CUSTOM_EQ }
                .map { it.payload[0].toInt() and 0xFF },
        )
        session.disconnect()
    }

    @Test
    fun `refresh and raw debug wait until the SET readback releases the lane`() = runBlocking {
        val transport = FakeOppoTransport(confirmAncWrites = true)
        val session = session(transport)
        session.connect()
        transport.requests.clear()
        val readback = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        transport.intercept = { request ->
            if (request.command == OppoCommand.QUERY_ANC) {
                readback.complete(Unit)
                release.await()
            }
            false
        }

        val write = async { session.execute(FeatureCommand.SetNoiseControl(NoiseControlMode.NOISE_CANCELLATION)) }
        withTimeout(2_000) { readback.await() }
        val refresh = async(start = CoroutineStart.UNDISPATCHED) { session.refresh(setOf(FeatureId.BATTERY)) }
        val debug = async(start = CoroutineStart.UNDISPATCHED) {
            session.sendDebugFrame(OppoMessageCodec.encode(OppoCommand.QUERY_FIRMWARE))
        }
        assertEquals(listOf(OppoCommand.SET_ANC, OppoCommand.QUERY_ANC), transport.requests.map { it.command })
        release.complete(Unit)
        assertEquals(OperationPhase.READ_BACK_CONFIRMED, write.await().phase)
        refresh.await()
        debug.await()
        assertEquals(
            listOf(OppoCommand.SET_ANC, OppoCommand.QUERY_ANC, OppoCommand.QUERY_BATTERY, OppoCommand.QUERY_FIRMWARE),
            transport.requests.map { it.command },
        )
        session.disconnect()
    }

    @Test
    fun `cached equality and unrelated or mismatched frames do not confirm a write`() = runBlocking {
        for (wrongAck in listOf(false, true)) {
            val transport = FakeOppoTransport()
            val session = session(transport)
            session.connect()
            val events = mutableListOf<OperationEvent>()
            val collector = launch(start = CoroutineStart.UNDISPATCHED) { session.operations.collect(events::add) }
            transport.intercept = { request ->
                when (request.command) {
                    OppoCommand.SET_ANC -> {
                        if (wrongAck) transport.reply(request, byteArrayOf(0), sequence = (request.sequence + 1) and 0xFF)
                        wrongAck
                    }
                    OppoCommand.QUERY_ANC -> {
                        transport.reply(request, byteArrayOf(0, 2, 3, 1, 0))
                        transport.reply(request, byteArrayOf(0, 1, 1, 1), sequence = (request.sequence + 1) and 0xFF)
                        transport.emitNotification(byteArrayOf(3, 1, 1, 1))
                        true
                    }
                    else -> false
                }
            }
            val result = session.execute(FeatureCommand.SetNoiseControl(NoiseControlMode.OFF))
            assertEquals(OperationPhase.TIMED_OUT, result.phase)
            assertNull(session.state.value.noiseControl.pending)
            yield()
            assertEquals(listOf(OperationPhase.TIMED_OUT), events.map { it.phase }.filter { it.isTerminal })
            assertEquals(!wrongAck, events.any { it.phase == OperationPhase.DEVICE_ACCEPTED })
            collector.cancelAndJoin()
            session.disconnect()
        }
    }

    @Test
    fun `malformed ACKs and readbacks cannot advance a write or change confirmed state`() = runBlocking {
        for (malformedAck in listOf(true, false)) {
            val transport = FakeOppoTransport()
            val session = session(transport)
            try {
                session.connect()
                transport.requests.clear()
                val malformedNotification = OppoMessageCodec.encode(
                    OppoCommand.NOTIFICATION_EVENT,
                    payload = byteArrayOf(3, 1, 1, 2),
                ).withSurplusByte()
                transport.intercept = { request ->
                    if (request.command == if (malformedAck) OppoCommand.SET_ANC else OppoCommand.QUERY_ANC) {
                        val payload = if (malformedAck) byteArrayOf(0) else byteArrayOf(0, 1, 1, 2)
                        val response = OppoMessageCodec.encode(
                            OppoCommand.responseOf(request.command), request.sequence, payload,
                        ).withSurplusByte()
                        transport.emitFrames(response + malformedNotification)
                        // A valid report sent after both malformed frames proves the reader processed the chunk.
                        transport.emitNotification(byteArrayOf(1, 1, 1, 77))
                        true
                    } else {
                        false
                    }
                }

                val result = session.execute(FeatureCommand.SetNoiseControl(NoiseControlMode.NOISE_CANCELLATION))

                assertEquals(OperationPhase.TIMED_OUT, result.phase)
                val expectedRequests = if (malformedAck) listOf(OppoCommand.SET_ANC)
                    else listOf(OppoCommand.SET_ANC, OppoCommand.QUERY_ANC)
                assertEquals(expectedRequests, transport.requests.map { it.command })
                val state = withTimeout(2_000) {
                    session.state.first { it.batteries.values.any { battery -> battery.level == 77 } }
                }
                assertEquals(NoiseControlMode.OFF, state.noiseControl.confirmed)
                assertNull(state.noiseControl.pending)
            } finally {
                session.disconnect()
            }
        }
    }

    private fun ByteArray.withSurplusByte(): ByteArray = (this + byteArrayOf(0)).apply { this[1]++ }

    @Test
    fun `trace overflow does not block a write or disconnect and invalidates queued work`() = runBlocking {
        for (blockedCollector in listOf(false, true)) {
            val transport = FakeOppoTransport(confirmAncWrites = true)
            val session = session(transport)
            val blocked = if (blockedCollector) launch(start = CoroutineStart.UNDISPATCHED) {
                session.events.collect { awaitCancellation() }
            } else null
            try {
                withTimeout(3_000) {
                    session.connect()
                    repeat(40) { session.refresh(setOf(FeatureId.BATTERY)) }
                    val result = session.execute(FeatureCommand.SetNoiseControl(NoiseControlMode.NOISE_CANCELLATION))
                    assertEquals(OperationPhase.READ_BACK_CONFIRMED, result.phase)

                    val entered = CompletableDeferred<Unit>()
                    transport.intercept = { request ->
                        if (request.command == OppoCommand.SET_ANC) {
                            entered.complete(Unit)
                            awaitCancellation()
                        }
                        false
                    }
                    val interrupted = async { session.execute(FeatureCommand.SetNoiseControl(NoiseControlMode.OFF)) }
                    entered.await()
                    val queued = async(start = CoroutineStart.UNDISPATCHED) {
                        session.execute(FeatureCommand.Refresh(FeatureId.BATTERY))
                    }
                    val requestsAtDisconnect = transport.requests.size
                    session.disconnect()
                    assertEquals(OperationPhase.CANCELLED, interrupted.await().phase)
                    assertEquals(FailureReason.GENERATION_INVALIDATED, queued.await().failure)
                    assertEquals(requestsAtDisconnect, transport.requests.size)
                    assertNull(session.state.value.noiseControl.pending)
                }
            } finally {
                blocked?.cancelAndJoin()
            }
        }
    }

    @Test
    fun `OPPO caller cancellation emits a single cancellation and releases pending intent`() = runBlocking {
        val transport = FakeOppoTransport()
        val session = session(transport)
        session.connect()
        val waiting = CompletableDeferred<Unit>()
        transport.intercept = { request ->
            if (request.command == OppoCommand.QUERY_ANC) {
                waiting.complete(Unit)
                awaitCancellation()
            }
            false
        }
        val events = mutableListOf<OperationEvent>()
        val collector = launch(start = CoroutineStart.UNDISPATCHED) { session.operations.collect(events::add) }
        val write = launch { session.execute(FeatureCommand.SetNoiseControl(NoiseControlMode.NOISE_CANCELLATION)) }
        withTimeout(2_000) { waiting.await() }
        write.cancelAndJoin()
        yield()
        assertNull(session.state.value.noiseControl.pending)
        assertEquals(listOf(OperationPhase.CANCELLED), events.map { it.phase }.filter { it.isTerminal })
        collector.cancelAndJoin()
        session.disconnect()
    }

    @Test
    fun `queued OPPO custom EQ command validates the slots after preceding readback`() = runBlocking {
        val transport = FakeOppoTransport(customEqSupported = true)
        val session = session(transport)
        session.connect()
        val slot = requireNotNull(session.state.value.equalizerCurve.confirmed).slotId
        val readback = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        transport.intercept = { request ->
            if (request.command == OppoCommand.QUERY_CUSTOM_EQ) {
                readback.complete(Unit)
                release.await()
            }
            false
        }
        val writes = transport.requests.count { it.command == OppoCommand.SET_CUSTOM_EQ }
        val delete = async { session.execute(FeatureCommand.DeleteEqualizerPreset(slot)) }
        withTimeout(2_000) { readback.await() }
        val rename = async(start = CoroutineStart.UNDISPATCHED) {
            session.execute(FeatureCommand.RenameEqualizerPreset(EqualizerPreset(slot, "New name")))
        }
        release.complete(Unit)
        assertEquals(OperationPhase.READ_BACK_CONFIRMED, delete.await().phase)
        assertEquals(FailureReason.NOT_SUPPORTED, rename.await().failure)
        assertEquals(writes + 1, transport.requests.count { it.command == OppoCommand.SET_CUSTOM_EQ })
        session.disconnect()
    }

    @Test
    fun `wrong sequence custom EQ response cannot resurrect a deleted slot`() = runBlocking {
        val transport = FakeOppoTransport(customEqSupported = true)
        val session = session(transport)
        session.connect()
        try {
            val deleted = requireNotNull(session.state.value.equalizerCurve.confirmed).slotId
            val oldPayload = transport.customEqResponse()
            assertEquals(OperationPhase.READ_BACK_CONFIRMED, session.execute(
                FeatureCommand.DeleteEqualizerPreset(deleted),
            ).phase)
            val readback = transport.requests.last { it.command == OppoCommand.QUERY_CUSTOM_EQ }
            transport.reply(readback, oldPayload, sequence = (readback.sequence + 1) and 0xFF)
            // A legitimate notification from the same collector proves the stale reply was processed.
            transport.emitNotification(byteArrayOf(1, 1, 1, 55))
            withTimeout(2_000) {
                session.state.first { it.batteries[BatteryComponent.LEFT]?.level == 55 }
            }
            assertNull(session.state.value.equalizerCurve.confirmed)
            assertFalse(deleted in requireNotNull(session.profile.value?.capability(FeatureId.EQUALIZER)).allowedValues)
            val before = transport.requests.size
            val rename = session.execute(FeatureCommand.RenameEqualizerPreset(EqualizerPreset(deleted, "New name")))
            assertEquals(FailureReason.NOT_SUPPORTED, rename.failure)
            assertEquals(before, transport.requests.size)
        } finally {
            session.disconnect()
        }
    }

    @Test
    fun `disconnect interrupts an OPPO handshake before replies arrive`() = runBlocking {
        val transport = FakeOppoTransport()
        val session = session(transport)
        val entered = CompletableDeferred<Unit>()
        transport.intercept = {
            entered.complete(Unit)
            awaitCancellation()
        }
        withTimeout(2_000) {
            val connecting = async { session.connect() }
            entered.await()
            session.disconnect()
            connecting.await()
            assertTrue(session.connection.value is SessionState.Idle)
            assertEquals(TransportState.Closed, transport.state.value)
        }
    }

    @Test
    fun `voice focus readback confirms a guarded write without promoting write support`() = runBlocking {
        val transport = FakeOppoTransport()
        val session = session(transport)
        var voice: Byte = 1
        transport.intercept = { request ->
            when (request.command) {
                OppoCommand.QUERY_ANC -> {
                    transport.reply(request, byteArrayOf(0, 1, 1, 0, voice))
                    true
                }
                OppoCommand.SET_ANC -> {
                    voice = request.payload[3]
                    transport.reply(request, byteArrayOf(0))
                    true
                }
                else -> false
            }
        }
        session.connect()
        val feature = FeatureId.TRANSPARENCY_VOCAL_ENHANCEMENT
        assertFalse(session.profile.value?.canWrite(feature) == true)
        transport.emitNotification(byteArrayOf(3, 1, 1, 0, 1))
        withTimeout(2_000) { session.profile.first { it?.canWrite(feature) == true } }
        val result = session.execute(FeatureCommand.SetTransparencyVocalEnhancement(true))
        assertEquals(OperationPhase.READ_BACK_CONFIRMED, result.phase)
        assertEquals(true, session.state.value.transparencyVocalEnhancement.confirmed)
        assertEquals(ValueSource.READ_BACK, session.state.value.transparencyVocalEnhancement.source)
        session.disconnect()
    }

    @Test
    fun `ANC response matcher checks the echoed selector and sequence`() {
        val request = requireNotNull(OppoMessageCodec.decode(OppoMessageCodec.encode(
            OppoCommand.QUERY_ANC, 7, byteArrayOf(1, 1),
        )))
        fun response(sequence: Int, vararg payload: Byte) = requireNotNull(OppoMessageCodec.decode(
            OppoMessageCodec.encode(OppoCommand.responseOf(OppoCommand.QUERY_ANC), sequence, payload),
        ))
        assertTrue(matchesOppoResponse(request, response(7, 0, 1, 1, 4)))
        assertFalse(matchesOppoResponse(request, response(7, 0, 2, 3, 4)))
        assertFalse(matchesOppoResponse(request, response(8, 0, 1, 1, 4)))
    }

    private fun session(
        transport: FakeOppoTransport,
        model: String = "OPPO Enco Air5s",
    ): OppoSession {
        val identity = DeviceIdentity(
            DeviceId.fromAddress("11:22:33:44:55:66"),
            OppoDriverProvider.VENDOR_ID,
            "11:22:33:44:55:66",
        )
        val candidate = DeviceCandidate(
            identity,
            model,
            bonded = true,
            advertisedUuids = setOf(OppoSession.OPPO_SPP_UUID),
            availableTransports = setOf(TransportKind.CLASSIC_SPP),
        )
        val factory = object : TransportFactory {
            override suspend fun create(
                device: DeviceIdentity,
                spec: TransportSpec,
            ): ByteTransport = transport
        }
        return OppoSession(
            DriverSessionContext(candidate, factory),
            responseTimeoutMillis = 200,
            confirmationTimeoutMillis = 50,
            transportSettleDelayMillis = 0,
        )
    }
}

private class FakeOppoTransport(
    private val confirmAncWrites: Boolean = false,
    private val rejectAncWrites: Boolean = false,
    private val customEqSupported: Boolean = false,
    private val echoEqWrites: Boolean = false,
    customEqInitiallyPresent: Boolean = true,
) : ByteTransport {
    override val kind: TransportKind = TransportKind.CLASSIC_SPP
    private val _state = MutableStateFlow<TransportState>(TransportState.Closed)
    override val state: StateFlow<TransportState> = _state.asStateFlow()
    private val _incoming = MutableSharedFlow<ByteArray>(extraBufferCapacity = 32)
    override val incoming: Flow<ByteArray> = _incoming.asSharedFlow()
    override val maxWriteSize: StateFlow<Int> = MutableStateFlow(512).asStateFlow()

    private var ancValue = 0x01
    private var eqValue = 0
    private var customEqFrequencies = mutableListOf(62, 250, 1_000, 4_000, 8_000, 16_000)
    private var customEqGains = mutableListOf(0, 1, -1, 2, -2, 3)
    private var customEqName = "Custom 1"
    private var customEqPresent = customEqInitiallyPresent
    val requests = CopyOnWriteArrayList<OppoMessage>()
    var intercept: suspend (OppoMessage) -> Boolean = { false }

    override suspend fun open() {
        _state.value = TransportState.Open
    }

    override suspend fun write(bytes: ByteArray): TransportWriteResult {
        val request = OppoMessageCodec.decode(bytes) ?: return TransportWriteResult.Written
        requests += request
        if (intercept(request)) return TransportWriteResult.Written
        val responsePayload = when (request.command) {
            OppoCommand.QUERY_CAPABILITY -> ByteArray(9).apply {
                this[0] = 0
                // Official zero-based capability bitmap: firmware, battery,
                // switch-set, ANC, EQ and batch notification commands.
                this[1] = 0x83.toByte()
                this[2] = 0x05
                this[3] = 0x40
                if (customEqSupported) this[5] = 0x04
            }
            OppoCommand.QUERY_NOTIFICATION_SUPPORT -> byteArrayOf(0, 3, 1, 2, 3)
            OppoCommand.QUERY_BATTERY -> byteArrayOf(0, 1, 1, 76)
            OppoCommand.QUERY_ANC -> byteArrayOf(0, 1, 1, ancValue.toByte())
            OppoCommand.QUERY_EQ -> byteArrayOf(0, eqValue.toByte())
            OppoCommand.QUERY_CUSTOM_EQ -> if (customEqSupported) customEqResponse() else null
            OppoCommand.QUERY_BATCH_STATUS -> byteArrayOf(
                0,
                4,
                OppoFeature.GAME_MODE.toByte(),
                0,
                OppoFeature.LOW_LATENCY.toByte(),
                0,
                OppoFeature.DUAL_DEVICE.toByte(),
                0,
                OppoFeature.SPATIAL_SOUND_SWITCH.toByte(),
                0,
            )
            OppoCommand.QUERY_FIRMWARE ->
                byteArrayOf(0, 0) + "1,2,1,2,2,2,3,2,3".toByteArray(Charsets.US_ASCII)
            OppoCommand.SET_ANC -> {
                if (!rejectAncWrites && confirmAncWrites && request.payload.size >= 3) {
                    ancValue = request.payload[2].toInt() and 0xFF
                }
                byteArrayOf(if (rejectAncWrites) 1 else 0)
            }
            OppoCommand.SET_CUSTOM_EQ -> {
                if (!customEqSupported || !applyCustomEqUpdate(request.payload)) {
                    byteArrayOf(1)
                } else {
                    byteArrayOf(0)
                }
            }
            OppoCommand.SET_EQ -> {
                if (echoEqWrites && request.payload.isNotEmpty()) {
                    eqValue = request.payload[0].toInt() and 0xFF
                    byteArrayOf(0, eqValue.toByte())
                } else {
                    byteArrayOf(0)
                }
            }
            OppoCommand.SET_SWITCH_FEATURE,
            OppoCommand.SET_SPATIAL_AUDIO,
            -> byteArrayOf(0)
            else -> null
        }
        if (responsePayload != null) reply(request, responsePayload)
        return TransportWriteResult.Written
    }

    suspend fun reply(request: OppoMessage, payload: ByteArray, sequence: Int = request.sequence) {
        _incoming.emit(OppoMessageCodec.encode(OppoCommand.responseOf(request.command), sequence, payload))
    }

    override suspend fun close(cause: DisconnectCause) {
        _state.value = TransportState.Closed
    }

    suspend fun emitNotification(payload: ByteArray) {
        emitFrames(
            OppoMessageCodec.encode(
                OppoCommand.NOTIFICATION_EVENT,
                sequence = 0,
                payload = payload,
            ),
        )
    }

    suspend fun emitFrames(bytes: ByteArray) = _incoming.emit(bytes)

    fun customEqResponse(): ByteArray {
        if (!customEqPresent) return byteArrayOf(0, 0)
        val name = customEqName.toByteArray(Charsets.UTF_8)
        return ByteArray(2 + 5 + name.size + 1 + customEqFrequencies.size * 3).also { payload ->
            payload[0] = 0
            payload[1] = 1
            payload[2] = 1
            payload[3] = (-6).toByte()
            payload[4] = 6
            payload[5] = 5
            payload[6] = name.size.toByte()
            name.copyInto(payload, 7)
            var offset = 7 + name.size
            payload[offset++] = customEqFrequencies.size.toByte()
            customEqFrequencies.indices.forEach { index ->
                val frequency = customEqFrequencies[index]
                payload[offset++] = (frequency and 0xFF).toByte()
                payload[offset++] = ((frequency shr 8) and 0xFF).toByte()
                payload[offset++] = customEqGains[index].toByte()
            }
        }
    }

    private fun applyCustomEqUpdate(payload: ByteArray): Boolean {
        if (payload.size < 6) return false
        val action = payload[0].toInt() and 0xFF
        val eqId = payload[3].toInt() and 0xFF
        if (action == OppoCustomEqualizerFeature.ACTION_DELETE) {
            if (!customEqPresent || eqId != 5) return false
            customEqPresent = false
            return true
        }
        if (action !in setOf(
                OppoCustomEqualizerFeature.ACTION_ADD,
                OppoCustomEqualizerFeature.ACTION_UPDATE_OR_SELECT,
            )
        ) return false
        if (action == OppoCustomEqualizerFeature.ACTION_UPDATE_OR_SELECT && !customEqPresent) return false
        if (action == OppoCustomEqualizerFeature.ACTION_ADD && (payload[3].toInt() and 0xFF) != 0) return false
        val nameLength = payload[4].toInt() and 0xFF
        if (5 + nameLength >= payload.size) return false
        customEqName = payload.copyOfRange(5, 5 + nameLength).toString(Charsets.UTF_8)
        var offset = 5 + nameLength
        if (offset >= payload.size) return false
        val bandCount = payload[offset++].toInt() and 0xFF
        if (bandCount == 0 || offset + bandCount * 3 != payload.size) return false
        customEqFrequencies = MutableList(bandCount) { index ->
            val frequencyOffset = offset + index * 3
            (payload[frequencyOffset].toInt() and 0xFF) or
                ((payload[frequencyOffset + 1].toInt() and 0xFF) shl 8)
        }
        customEqGains = MutableList(bandCount) { index ->
            payload[offset + index * 3 + 2].toInt()
        }
        customEqPresent = true
        return true
    }
}
