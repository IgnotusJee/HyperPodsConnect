package moe.chenxy.headphones.protocol.sony

import moe.chenxy.headphones.protocol.sony.session.SonyDriverProvider
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import kotlinx.coroutines.withTimeout
import moe.chenxy.headphones.core.device.DeviceCandidate
import moe.chenxy.headphones.core.device.DeviceId
import moe.chenxy.headphones.core.device.DeviceIdentity
import moe.chenxy.headphones.core.device.TransportKind
import moe.chenxy.headphones.core.driver.DriverSessionContext
import moe.chenxy.headphones.core.feature.BatteryComponent
import moe.chenxy.headphones.core.feature.CompatibilityLevel
import moe.chenxy.headphones.core.feature.EqualizerPreset
import moe.chenxy.headphones.core.feature.EqualizerCurve
import moe.chenxy.headphones.core.feature.EvidenceLevel
import moe.chenxy.headphones.core.feature.FeatureId
import moe.chenxy.headphones.core.feature.NoiseControlMode
import moe.chenxy.headphones.core.feature.ValueSource
import moe.chenxy.headphones.core.feature.WearComponent
import moe.chenxy.headphones.core.feature.WearState
import moe.chenxy.headphones.core.operation.FailureReason
import moe.chenxy.headphones.core.operation.FeatureCommand
import moe.chenxy.headphones.core.operation.OperationPhase
import moe.chenxy.headphones.core.operation.OperationEvent
import moe.chenxy.headphones.core.operation.RequestId
import moe.chenxy.headphones.core.session.DisconnectCause
import moe.chenxy.headphones.core.session.SessionState
import moe.chenxy.headphones.core.transport.ByteTransport
import moe.chenxy.headphones.core.transport.TransportFactory
import moe.chenxy.headphones.core.transport.TransportFailure
import moe.chenxy.headphones.core.transport.TransportSpec
import moe.chenxy.headphones.core.transport.TransportState
import moe.chenxy.headphones.core.transport.TransportWriteResult
import moe.chenxy.headphones.engine.DriverRegistry
import moe.chenxy.headphones.engine.HeadphoneSessionManager
import moe.chenxy.headphones.protocol.sony.frame.TandemCodec
import moe.chenxy.headphones.protocol.sony.frame.TandemDecodeResult
import moe.chenxy.headphones.protocol.sony.frame.TandemFrame
import moe.chenxy.headphones.protocol.sony.frame.TandemStreamDecoder
import moe.chenxy.headphones.protocol.sony.feature.equalizer.SonyEqualizerFeature
import moe.chenxy.headphones.protocol.sony.feature.equalizer.SonyEqualizerState
import moe.chenxy.headphones.protocol.sony.feature.equalizer.SonyV1EqualizerCapability
import moe.chenxy.headphones.protocol.sony.feature.SonyProtocolGeneration
import moe.chenxy.headphones.protocol.sony.message.SonyCommand
import moe.chenxy.headphones.protocol.sony.message.SonyCommandTable
import moe.chenxy.headphones.protocol.sony.message.SonyDataType
import moe.chenxy.headphones.protocol.sony.message.SonyMdrMessage
import moe.chenxy.headphones.protocol.sony.profile.SonyProfile
import moe.chenxy.headphones.protocol.sony.session.SonySession
import moe.chenxy.headphones.protocol.sony.session.SonyControls
import moe.chenxy.headphones.protocol.sony.session.encodeTandemAck
import moe.chenxy.headphones.protocol.sony.session.encodeTandemRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SonySessionTest {
    @Test
    fun `complete read-only handshake reaches ready and records evidence`() = runBlocking {
        val transport = FakeSonyTransport()
        val session = session(transport)

        session.connect()

        assertTrue(session.connection.value is SessionState.Ready)
        assertEquals(CompatibilityLevel.READ_ONLY, session.profile.value?.compatibilityLevel)
        assertEquals("WH-1000XM4", session.profile.value?.model)
        assertEquals("2.5.1", session.state.value.firmware)
        assertEquals("0x05", session.diagnostics.value["sony.model.color"])
        assertEquals(76, session.state.value.batteries[BatteryComponent.SINGLE]?.level)
        assertTrue(session.diagnostics.value["sony.capability.fingerprint"]?.length == 64)
        assertTrue(transport.ackWrites > 0)
        session.disconnect()
    }

    @Test
    fun `control is denied without emitting a Sony command`() = runBlocking {
        val transport = FakeSonyTransport()
        val session = session(transport)
        session.connect()
        val commandWrites = transport.commandWrites.size

        val result = session.execute(
            FeatureCommand.SetNoiseControl(NoiseControlMode.NOISE_CANCELLATION),
        )

        assertEquals(FailureReason.NOT_SUPPORTED, result.failure)
        assertFalse(result.succeeded)
        assertEquals(commandWrites, transport.commandWrites.size)
        session.disconnect()
    }

    @Test
    fun `name hint without advertised uuid never opens a transport`() = runBlocking {
        var factoryCalls = 0
        val candidate = candidate(advertisedUuids = emptySet())
        val factory = object : TransportFactory {
            override suspend fun create(
                device: DeviceIdentity,
                spec: TransportSpec,
            ): ByteTransport {
                factoryCalls++
                return FakeSonyTransport()
            }
        }
        val session = SonySession(
            DriverSessionContext(candidate, factory),
            responseTimeoutMillis = 100,
            transportSettleDelayMillis = 0,
        )

        session.connect()

        assertTrue(session.connection.value is SessionState.Failed)
        assertEquals(0, factoryCalls)
    }

    @Test
    fun `bonded Sony GATT route validates the exact profile and reuses handshake`() = runBlocking {
        val transport = FakeSonyTransport(TransportKind.BLE_GATT)
        val candidate = candidate(
            advertisedUuids = emptySet(),
            availableTransports = setOf(TransportKind.CLASSIC_SPP, TransportKind.BLE_GATT),
        ).copy(displayName = "LinkBuds S")
        val factory = object : TransportFactory {
            override suspend fun create(
                device: DeviceIdentity,
                spec: TransportSpec,
            ): ByteTransport {
                val gatt = spec as TransportSpec.Gatt
                assertEquals(
                    SonyProfile.SONY_GATT_TANDEM_V2_HPC_SERVICE_UUID,
                    gatt.serviceUuid,
                )
                assertEquals(
                    SonyProfile.SONY_GATT_TANDEM_TO_ACCESSORY_UUID,
                    gatt.txCharacteristicUuid,
                )
                assertEquals(
                    SonyProfile.SONY_GATT_TANDEM_FROM_ACCESSORY_UUID,
                    gatt.rxCharacteristicUuid,
                )
                assertEquals(2, gatt.preparationSteps.size)
                return transport
            }
        }
        val session = SonySession(
            DriverSessionContext(candidate, factory),
            responseTimeoutMillis = 300,
            transportSettleDelayMillis = 0,
        )

        session.connect()

        assertTrue(session.connection.value is SessionState.Ready)
        assertEquals(TransportKind.BLE_GATT, session.profile.value?.transport)
        assertEquals(
            setOf(TransportKind.BLE_GATT),
            session.profile.value?.features?.values?.first()?.availableOnTransports,
        )
        session.disconnect()
    }

    @Test
    fun `failed GATT validation never falls back to an unadvertised SPP service`() = runBlocking {
        val specs = CopyOnWriteArrayList<TransportSpec>()
        val candidate = candidate(
            advertisedUuids = emptySet(),
            availableTransports = setOf(TransportKind.CLASSIC_SPP, TransportKind.BLE_GATT),
        ).copy(displayName = "LinkBuds S")
        val factory = object : TransportFactory {
            override suspend fun create(
                device: DeviceIdentity,
                spec: TransportSpec,
            ): ByteTransport {
                specs += spec
                return FailingSonyTransport()
            }
        }
        val session = SonySession(
            DriverSessionContext(candidate, factory),
            responseTimeoutMillis = 100,
            transportSettleDelayMillis = 0,
        )

        session.connect()

        assertTrue(session.connection.value is SessionState.Failed)
        assertEquals(1, specs.size)
        assertTrue(specs.single() is TransportSpec.Gatt)
        assertFalse(specs.any { it is TransportSpec.Spp })
    }

    @Test
    fun `V2 protocol evidence prefers GATT without a model exception`() {
        val candidate = candidate(
            advertisedUuids = setOf(SonyProfile.SONY_SPP_V2_UUID),
            availableTransports = setOf(TransportKind.CLASSIC_SPP, TransportKind.BLE_GATT),
        ).copy(displayName = "LinkBuds S")

        val route = SonySession.resolveTransport(candidate)

        assertEquals(TransportKind.BLE_GATT, route?.kind)
        assertTrue(route?.spec is TransportSpec.Gatt)
        assertEquals(
            moe.chenxy.headphones.protocol.sony.session.DetectionBasis.BONDED_SERVICE_VALIDATION,
            route?.detectionBasis,
        )
    }

    @Test
    fun `LinkBuds S Classic auto-connects and exposes read-only controls`() = runBlocking {
        val transport = writableSony(TransportKind.CLASSIC_SPP)
        val candidate = candidate().copy(displayName = "LinkBuds S")
        val factory = object : TransportFactory {
            override suspend fun create(device: DeviceIdentity, spec: TransportSpec): ByteTransport {
                assertEquals(TransportSpec.Spp(SonyProfile.SONY_SPP_V2_UUID, secure = true), spec)
                return transport
            }
        }
        val manager = HeadphoneSessionManager(DriverRegistry(listOf(SonyDriverProvider())), this)
        try {
            val generation = checkNotNull(manager.autoConnect(candidate, factory))
            val ready = manager.snapshot.value
            assertEquals(generation, ready?.generationId)
            assertTrue(ready?.connection is SessionState.Ready)
            val profile = checkNotNull(ready?.profile)
            assertEquals(TransportKind.CLASSIC_SPP, profile.transport)
            assertEquals(CompatibilityLevel.READ_ONLY, profile.compatibilityLevel)
            assertTrue(profile.features.getValue(FeatureId.NOISE_CONTROL).canRead)
            assertTrue(profile.features.getValue(FeatureId.EQUALIZER).canRead)
            assertTrue(profile.features.values.none { it.canWrite })

            val session = checkNotNull(manager.activeSession())
            val writesBeforeControl = transport.commandWrites.size
            assertFalse(session.execute(FeatureCommand.SetNoiseControl(NoiseControlMode.OFF)).succeeded)
            assertFalse(session.execute(FeatureCommand.SetEqualizerPreset(
                EqualizerPreset(SonyEqualizerFeature.SPEECH_ID),
            )).succeeded)
            assertEquals(writesBeforeControl, transport.commandWrites.size)
        } finally {
            manager.close()
        }
    }

    @Test
    fun `V2 support function enables writes notifies reads back and restores noise control`() =
        runBlocking {
            val transport = FakeSonyTransport(
                kind = TransportKind.BLE_GATT,
                model = "LinkBuds S",
                firmware = "4.2.1",
                supportFunctions = intArrayOf(0x17FF, 0x20FF),
            )
            val candidate = candidate(
                advertisedUuids = emptySet(),
                availableTransports = setOf(TransportKind.BLE_GATT),
            ).copy(displayName = "LinkBuds S")
            val factory = object : TransportFactory {
                override suspend fun create(
                    device: DeviceIdentity,
                    spec: TransportSpec,
                ): ByteTransport = transport
            }
            val session = SonySession(
                DriverSessionContext(candidate, factory),
                responseTimeoutMillis = 300,
                transportSettleDelayMillis = 0,
            )

            session.connect()

            assertEquals(CompatibilityLevel.CONTROLLED, session.profile.value?.compatibilityLevel)
            assertTrue(session.profile.value?.capability(FeatureId.NOISE_CONTROL)?.isWritable == true)
            assertTrue(
                session.profile.value
                    ?.capability(FeatureId.AMBIENT_SOUND_LEVEL)
                    ?.isWritable == true,
            )
            assertTrue(
                session.profile.value
                    ?.capability(FeatureId.TRANSPARENCY_VOCAL_ENHANCEMENT)
                    ?.isWritable == true,
            )
            assertEquals(
                (1..20).map(Int::toString).toSet(),
                session.profile.value
                    ?.capability(FeatureId.AMBIENT_SOUND_LEVEL)
                    ?.allowedValues,
            )
            assertEquals(NoiseControlMode.OFF, session.state.value.noiseControl.confirmed)
            assertEquals(10, session.state.value.ambientSoundLevel.confirmed)
            assertEquals(false, session.state.value.transparencyVocalEnhancement.confirmed)
            val capabilityIndex = transport.commandWrites.indexOfFirst {
                it.first().toInt() and 0xFF == SonyCommand.NCASM_GET_CAPABILITY
            }
            val statusIndex = transport.commandWrites.indexOfFirst {
                it.first().toInt() and 0xFF == SonyCommand.NCASM_GET_STATUS
            }
            val parameterIndex = transport.commandWrites.indexOfFirst {
                it.first().toInt() and 0xFF == SonyCommand.NCASM_GET_PARAM
            }
            assertTrue(capabilityIndex >= 0)
            assertTrue(statusIndex > capabilityIndex)
            assertTrue(parameterIndex > statusIndex)

            val enable = session.execute(
                FeatureCommand.SetNoiseControl(NoiseControlMode.NOISE_CANCELLATION),
            )
            assertTrue(enable.succeeded)
            assertEquals(NoiseControlMode.NOISE_CANCELLATION, session.state.value.noiseControl.confirmed)
            assertEquals(
                byteArrayOf(0x68, 0x17, 0x01, 0x01, 0x00, 0x00, 0x0A).toList(),
                transport.commandWrites.last {
                    it.first().toInt() and 0xFF == SonyCommand.NCASM_SET_PARAM
                }.toList(),
            )
            assertEquals(
                SonyCommand.NCASM_SET_PARAM,
                transport.commandWrites.last().first().toInt() and 0xFF,
            )

            val restore = session.execute(
                FeatureCommand.SetNoiseControl(NoiseControlMode.OFF),
            )
            assertTrue(restore.succeeded)
            assertEquals(NoiseControlMode.OFF, session.state.value.noiseControl.confirmed)
            session.disconnect()
        }

    @Test
    fun `ambient level requires transparency reads back and restores original value`() =
        runBlocking {
            val transport = FakeSonyTransport(
                kind = TransportKind.BLE_GATT,
                model = "LinkBuds S",
                firmware = "4.2.1",
                supportFunctions = intArrayOf(0x17FF, 0x20FF),
            )
            val candidate = candidate(
                advertisedUuids = emptySet(),
                availableTransports = setOf(TransportKind.BLE_GATT),
            ).copy(displayName = "LinkBuds S")
            val session = SonySession(
                DriverSessionContext(
                    candidate,
                    object : TransportFactory {
                        override suspend fun create(
                            device: DeviceIdentity,
                            spec: TransportSpec,
                        ): ByteTransport = transport
                    },
                ),
                responseTimeoutMillis = 300,
                transportSettleDelayMillis = 0,
            )
            session.connect()

            val writesBeforeRejected = transport.commandWrites.size
            val rejectedOutsideAmbient = session.execute(
                FeatureCommand.SetAmbientSoundLevel(11),
            )
            assertEquals(FailureReason.NOT_WRITABLE, rejectedOutsideAmbient.failure)
            val rejectedVoiceOutsideAmbient = session.execute(
                FeatureCommand.SetTransparencyVocalEnhancement(true),
            )
            assertEquals(FailureReason.NOT_WRITABLE, rejectedVoiceOutsideAmbient.failure)
            assertEquals(writesBeforeRejected, transport.commandWrites.size)

            assertTrue(
                session.execute(
                    FeatureCommand.SetNoiseControl(NoiseControlMode.TRANSPARENCY),
                ).succeeded,
            )
            val changed = session.execute(FeatureCommand.SetAmbientSoundLevel(11))
            assertTrue(changed.succeeded)
            assertEquals(11, session.state.value.ambientSoundLevel.confirmed)
            assertEquals(
                byteArrayOf(0x68, 0x17, 0x01, 0x01, 0x01, 0x00, 0x0B).toList(),
                transport.commandWrites.last {
                    it.first().toInt() and 0xFF == SonyCommand.NCASM_SET_PARAM
                }.toList(),
            )
            assertEquals(
                SonyCommand.NCASM_SET_PARAM,
                transport.commandWrites.last().first().toInt() and 0xFF,
            )

            val voice = session.execute(
                FeatureCommand.SetTransparencyVocalEnhancement(true),
            )
            assertTrue(voice.succeeded)
            assertEquals(true, session.state.value.transparencyVocalEnhancement.confirmed)
            assertEquals(11, session.state.value.ambientSoundLevel.confirmed)
            assertEquals(
                byteArrayOf(0x68, 0x17, 0x01, 0x01, 0x01, 0x01, 0x0B).toList(),
                transport.commandWrites.last {
                    it.first().toInt() and 0xFF == SonyCommand.NCASM_SET_PARAM
                }.toList(),
            )

            val normal = session.execute(
                FeatureCommand.SetTransparencyVocalEnhancement(false),
            )
            assertTrue(normal.succeeded)
            assertEquals(false, session.state.value.transparencyVocalEnhancement.confirmed)
            assertEquals(11, session.state.value.ambientSoundLevel.confirmed)

            val writesBeforeRangeFailure = transport.commandWrites.size
            val outOfRange = session.execute(FeatureCommand.SetAmbientSoundLevel(21))
            assertEquals(FailureReason.VALUE_OUT_OF_RANGE, outOfRange.failure)
            assertEquals(writesBeforeRangeFailure, transport.commandWrites.size)

            val restored = session.execute(FeatureCommand.SetAmbientSoundLevel(10))
            assertTrue(restored.succeeded)
            assertEquals(10, session.state.value.ambientSoundLevel.confirmed)
            session.disconnect()
        }

    @Test
    fun `Sony V2 ambient writes obey the negotiated range and modes`() = runBlocking {
        val transport = writableSony()
        transport.v2NoiseCapability = byteArrayOf(
            SonyCommand.NCASM_RET_CAPABILITY.toByte(), 0x17, 1, 0, 3, 10, 1,
        )
        val session = writableSession(transport)
        session.connect()
        try {
            assertTrue(session.execute(FeatureCommand.SetNoiseControl(NoiseControlMode.TRANSPARENCY)).succeeded)
            val profile = requireNotNull(session.profile.value)
            val ambient = requireNotNull(profile.capability(FeatureId.AMBIENT_SOUND_LEVEL))
            assertTrue(ambient.isWritable)
            assertEquals((3..10).map(Int::toString).toSet(), ambient.allowedValues)
            assertNull(profile.capability(FeatureId.TRANSPARENCY_VOCAL_ENHANCEMENT))

            val before = transport.commandWrites.size
            for (level in listOf(2, 11)) {
                val rejected = session.execute(FeatureCommand.SetAmbientSoundLevel(level))
                assertEquals(FailureReason.VALUE_OUT_OF_RANGE, rejected.failure)
            }
            assertEquals(FailureReason.NOT_SUPPORTED, session.execute(
                FeatureCommand.SetTransparencyVocalEnhancement(true),
            ).failure)
            assertEquals(before, transport.commandWrites.size)
            assertTrue(session.execute(FeatureCommand.SetAmbientSoundLevel(5)).succeeded)
            assertEquals(5, session.state.value.ambientSoundLevel.confirmed)
            assertEquals(listOf(SonyCommand.NCASM_SET_PARAM), transport.commandWrites.drop(before).map {
                it.commandId()
            })
        } finally {
            session.disconnect()
        }
    }

    @Test
    fun `all captured LinkBuds S EQ presets notify read back and restore`() = runBlocking {
        val transport = FakeSonyTransport(
            kind = TransportKind.BLE_GATT,
            model = "LinkBuds S",
            firmware = "4.2.1",
            supportFunctions = intArrayOf(0x17FF, 0x20FF),
        )
        val candidate = candidate(
            advertisedUuids = emptySet(),
            availableTransports = setOf(TransportKind.BLE_GATT),
        ).copy(displayName = "LinkBuds S")
        val session = SonySession(
            DriverSessionContext(
                candidate,
                object : TransportFactory {
                    override suspend fun create(
                        device: DeviceIdentity,
                        spec: TransportSpec,
                    ): ByteTransport = transport
                },
            ),
            responseTimeoutMillis = 300,
            transportSettleDelayMillis = 0,
        )
        session.connect()

        assertTrue(session.profile.value?.capability(FeatureId.EQUALIZER)?.isWritable == true)
        assertEquals(
            SonyEqualizerFeature.allowedPresetIds,
            session.profile.value?.capability(FeatureId.EQUALIZER)?.allowedValues,
        )
        assertEquals(
            setOf(
                SonyEqualizerFeature.MANUAL_ID,
                SonyEqualizerFeature.CUSTOM_1_ID,
                SonyEqualizerFeature.CUSTOM_2_ID,
            ),
            session.profile.value?.capability(FeatureId.EQUALIZER)
                ?.equalizerCurveSpec?.writableSlotIds,
        )
        assertEquals(
            SonyEqualizerFeature.BASS_BOOST_ID,
            session.state.value.equalizer.confirmed?.id,
        )

        val speech = session.execute(
            FeatureCommand.SetEqualizerPreset(
                EqualizerPreset(SonyEqualizerFeature.SPEECH_ID),
            ),
        )
        assertTrue(speech.succeeded)
        assertEquals(SonyEqualizerFeature.SPEECH_ID, session.state.value.equalizer.confirmed?.id)
        assertEquals(
            byteArrayOf(0x58, 0x00, 0x17, 0x00).toList(),
            transport.commandWrites.last {
                it.first().toInt() and 0xFF == SonyCommand.EQEBB_SET_PARAM
            }.toList(),
        )
        assertEquals(
            SonyCommand.EQEBB_GET_PARAM,
            transport.commandWrites.last().first().toInt() and 0xFF,
        )

        SonyEqualizerFeature.allowedPresetIds.forEach { presetId ->
            val result = session.execute(
                FeatureCommand.SetEqualizerPreset(EqualizerPreset(presetId)),
            )
            assertTrue(presetId, result.succeeded)
            assertEquals(presetId, session.state.value.equalizer.confirmed?.id)
            assertEquals(
                SonyCommand.EQEBB_GET_PARAM,
                transport.commandWrites.last().first().toInt() and 0xFF,
            )
        }

        assertTrue(
            session.execute(
                FeatureCommand.SetEqualizerPreset(
                    EqualizerPreset(SonyEqualizerFeature.CUSTOM_1_ID),
                ),
            ).succeeded,
        )
        val originalCurve = requireNotNull(session.state.value.equalizerCurve.confirmed)
        val modifiedCurve = originalCurve.copy(
            gains = originalCurve.gains.toMutableList().apply { this[1] -= 1 },
        )
        assertTrue(session.execute(FeatureCommand.SetEqualizerCurve(modifiedCurve)).succeeded)
        assertEquals(modifiedCurve, session.state.value.equalizerCurve.confirmed)
        assertEquals(
            byteArrayOf(
                0x58, 0x00, 0xA1.toByte(), 0x06,
                0x08, 0x10, 0x0A, 0x0A, 0x0B, 0x0C,
            ).toList(),
            transport.commandWrites.last {
                it.first().toInt() and 0xFF == SonyCommand.EQEBB_SET_PARAM && it.size > 4
            }.toList(),
        )
        assertTrue(session.execute(FeatureCommand.SetEqualizerCurve(originalCurve)).succeeded)
        assertEquals(originalCurve, session.state.value.equalizerCurve.confirmed)

        val restore = session.execute(
            FeatureCommand.SetEqualizerPreset(
                EqualizerPreset(SonyEqualizerFeature.BASS_BOOST_ID),
            ),
        )
        assertTrue(restore.succeeded)
        assertEquals(
            SonyEqualizerFeature.BASS_BOOST_ID,
            session.state.value.equalizer.confirmed?.id,
        )

        val writesBeforeInvalid = transport.commandWrites.size
        val invalid = session.execute(
            FeatureCommand.SetEqualizerPreset(EqualizerPreset("sony:eq:18")),
        )
        assertEquals(FailureReason.VALUE_OUT_OF_RANGE, invalid.failure)
        assertEquals(writesBeforeInvalid, transport.commandWrites.size)
        session.disconnect()
    }

    @Test
    fun `caller request id owns the complete Sony sequence and internal ids remain unique`() = runBlocking {
        val transport = FakeSonyTransport(
            kind = TransportKind.BLE_GATT,
            model = "LinkBuds S",
            firmware = "4.2.1",
            supportFunctions = intArrayOf(0x17FF, 0x20FF),
        )
        val linkBuds = candidate(
            advertisedUuids = emptySet(),
            availableTransports = setOf(TransportKind.BLE_GATT),
        ).copy(displayName = "LinkBuds S")
        val session = SonySession(
            DriverSessionContext(
                linkBuds,
                object : TransportFactory {
                    override suspend fun create(
                        device: DeviceIdentity,
                        spec: TransportSpec,
                    ): ByteTransport = transport
                },
            ),
            responseTimeoutMillis = 300,
            transportSettleDelayMillis = 0,
        )
        session.connect()
        val events = CopyOnWriteArrayList<OperationEvent>()
        val collector = launch(start = CoroutineStart.UNDISPATCHED) {
            session.operations.collect(events::add)
        }
        val callerId = RequestId("ipc-sony-42")

        val result = session.execute(
            FeatureCommand.SetEqualizerPreset(EqualizerPreset(SonyEqualizerFeature.SPEECH_ID)),
            callerId,
        )
        yield()
        val callerEvents = events.toList()
        val internalResult = session.execute(
            FeatureCommand.SetEqualizerPreset(EqualizerPreset(SonyEqualizerFeature.BASS_BOOST_ID)),
        )

        assertEquals(callerId, result.requestId)
        assertTrue(result.phase.isTerminal)
        assertTrue(callerEvents.isNotEmpty())
        assertTrue(callerEvents.all { it.requestId == callerId })
        assertEquals(result.phase, callerEvents.last().phase)
        assertTrue(internalResult.requestId != callerId)
        collector.cancel()
        session.disconnect()
    }

    @Test
    fun `table2 wearing capability populates generic icon state`() = runBlocking {
        val transport = FakeSonyTransport(
            supportFunctions = intArrayOf(0x20FF, 0xF001),
            wearingStatus = 0x02,
        )
        val session = session(transport)

        session.connect()

        val capability = session.profile.value?.capability(FeatureId.WEAR_DETECTION)
        assertEquals(EvidenceLevel.VERIFIED, capability?.evidence)
        assertTrue(capability?.canRead == true)
        assertFalse(capability?.canWrite == true)
        assertEquals(WearState.REMOVED, session.state.value.wearing[WearComponent.LEFT])
        assertEquals(WearState.WEARING, session.state.value.wearing[WearComponent.RIGHT])
        assertTrue(
            transport.commandWrites.any { payload ->
                payload.toList() == byteArrayOf(0xF2.toByte(), 0x00).toList()
            },
        )
        transport.emitWearingNotification(0x03)
        withTimeout(300) {
            while (session.state.value.wearing[WearComponent.RIGHT] != WearState.REMOVED) {
                delay(10)
            }
        }
        assertEquals(WearState.WEARING, session.state.value.wearing[WearComponent.LEFT])
        session.disconnect()
    }

    @Test
    fun `LinkBuds Auto Play service populates and updates generic wearing state`() = runBlocking {
        val tandem = FakeSonyTransport(
            kind = TransportKind.BLE_GATT,
            model = "LinkBuds S",
            firmware = "4.2.1",
            supportFunctions = intArrayOf(0x20FF, 0xA20C),
        )
        val autoPlay = FakeSonyAutoPlayTransport(initialWearingBits = 0x02)
        val requestedServices = CopyOnWriteArrayList<String>()
        val candidate = candidate(
            advertisedUuids = emptySet(),
            availableTransports = setOf(TransportKind.BLE_GATT),
        ).copy(displayName = "LinkBuds S")
        lateinit var session: SonySession
        session = SonySession(
            DriverSessionContext(
                candidate,
                object : TransportFactory {
                    override suspend fun create(
                        device: DeviceIdentity,
                        spec: TransportSpec,
                    ): ByteTransport {
                        val service = (spec as TransportSpec.Gatt).serviceUuid
                        requestedServices += service
                        return if (
                            service.equals(SonyProfile.SONY_AUTO_PLAY_SERVICE_UUID, true)
                        ) {
                            assertTrue(session.connection.value is SessionState.Ready)
                            autoPlay
                        } else {
                            tandem
                        }
                    }
                },
            ),
            responseTimeoutMillis = 300,
            transportSettleDelayMillis = 0,
        )

        session.connect()

        assertTrue(session.profile.value?.capability(FeatureId.WEAR_DETECTION)?.canRead == true)
        assertEquals(WearState.WEARING, session.state.value.wearing[WearComponent.LEFT])
        assertEquals(WearState.REMOVED, session.state.value.wearing[WearComponent.RIGHT])
        assertEquals("auto-play-ble", session.diagnostics.value["sony.wearing.transport"])
        assertEquals(
            listOf(
                SonyProfile.SONY_GATT_TANDEM_V2_HPC_SERVICE_UUID,
                SonyProfile.SONY_AUTO_PLAY_SERVICE_UUID,
            ),
            requestedServices,
        )
        assertEquals(
            listOf(
                byteArrayOf(0x14, 0x00, 0x7C).toList(),
                byteArrayOf(0x06, 0x00, 0x7C).toList(),
            ),
            autoPlay.writes.map(ByteArray::toList),
        )

        autoPlay.emitStatus(0x01)
        withTimeout(300) {
            while (session.state.value.wearing[WearComponent.RIGHT] != WearState.WEARING) {
                delay(10)
            }
        }
        assertEquals(WearState.REMOVED, session.state.value.wearing[WearComponent.LEFT])
        session.disconnect()
    }

    @Test
    fun `unlisted Sony V2 model exposes custom EQ from live capability`() = runBlocking {
        val transport = FakeSonyTransport(
            kind = TransportKind.BLE_GATT,
            model = "WF-1000XM5",
            firmware = "9.9.9",
            equalizerSupported = true,
        )
        val candidate = candidate(
            advertisedUuids = emptySet(),
            availableTransports = setOf(TransportKind.BLE_GATT),
        ).copy(displayName = "WF-1000XM5")
        val session = SonySession(
            DriverSessionContext(
                candidate,
                object : TransportFactory {
                    override suspend fun create(
                        device: DeviceIdentity,
                        spec: TransportSpec,
                    ): ByteTransport = transport
                },
            ),
            responseTimeoutMillis = 300,
            transportSettleDelayMillis = 0,
        )

        session.connect()

        val capability = requireNotNull(session.profile.value?.capability(FeatureId.EQUALIZER))
        assertTrue(capability.isWritable)
        assertEquals(
            setOf(
                SonyEqualizerFeature.MANUAL_ID,
                SonyEqualizerFeature.CUSTOM_1_ID,
                SonyEqualizerFeature.CUSTOM_2_ID,
            ),
            capability.equalizerCurveSpec?.writableSlotIds,
        )
        assertEquals(CompatibilityLevel.CONTROLLED, session.profile.value?.compatibilityLevel)
        session.disconnect()
    }

    @Test
    fun `unlisted Sony V1 model exposes capability verified custom EQ and noise control`() =
        runBlocking {
            val transport = FakeSonyTransport(
                protocolGeneration = SonyProtocolGeneration.V1,
                model = "WH-1000XM3",
                firmware = "4.5.2",
            )
            val candidate = candidate(
                advertisedUuids = setOf(SonyProfile.SONY_SPP_V1_UUID),
                availableTransports = setOf(TransportKind.CLASSIC_SPP),
            ).copy(displayName = "WH-1000XM3")
            val session = SonySession(
                DriverSessionContext(
                    candidate,
                    object : TransportFactory {
                        override suspend fun create(
                            device: DeviceIdentity,
                            spec: TransportSpec,
                        ): ByteTransport = transport
                    },
                ),
                responseTimeoutMillis = 300,
                transportSettleDelayMillis = 0,
            )

            session.connect()

            val equalizer = requireNotNull(session.profile.value?.capability(FeatureId.EQUALIZER))
            assertTrue(equalizer.isWritable)
            assertEquals(
                setOf(SonyEqualizerFeature.CUSTOM_1_ID),
                equalizer.equalizerCurveSpec?.writableSlotIds,
            )
            assertTrue(session.profile.value?.capability(FeatureId.NOISE_CONTROL)?.isWritable == true)
            session.disconnect()
        }

    @Test
    fun `exact WH v1 SPP writes notifies reads back and restores NCASM and EQ`() = runBlocking {
        val transport = FakeSonyTransport(protocolGeneration = SonyProtocolGeneration.V1)
        val factory = object : TransportFactory {
            override suspend fun create(
                device: DeviceIdentity,
                spec: TransportSpec,
            ): ByteTransport {
                assertEquals(SonyProfile.SONY_SPP_V1_UUID, (spec as TransportSpec.Spp).serviceUuid)
                return transport
            }
        }
        val session = SonySession(
            DriverSessionContext(
                candidate(advertisedUuids = setOf(SonyProfile.SONY_SPP_V1_UUID)),
                factory,
            ),
            responseTimeoutMillis = 300,
            transportSettleDelayMillis = 0,
        )

        session.connect()

        assertTrue(session.connection.value is SessionState.Ready)
        assertEquals(
            listOf(0),
            transport.commandWrites
                .filter { it.first().toInt() and 0xFF == SonyCommand.COMMON_GET_BATTERY_LEVEL }
                .map { it[1].toInt() and 0xFF },
        )
        assertEquals(setOf(BatteryComponent.SINGLE), session.state.value.batteries.keys)
        assertEquals(CompatibilityLevel.CONTROLLED, session.profile.value?.compatibilityLevel)
        assertEquals(NoiseControlMode.NOISE_CANCELLATION, session.state.value.noiseControl.confirmed)
        assertEquals(SonyEqualizerFeature.BASS_BOOST_ID, session.state.value.equalizer.confirmed?.id)
        assertTrue(session.profile.value?.capability(FeatureId.NOISE_CONTROL)?.canRead == true)
        assertTrue(session.profile.value?.capability(FeatureId.NOISE_CONTROL)?.canWrite == true)
        assertTrue(session.profile.value?.capability(FeatureId.EQUALIZER)?.canRead == true)
        assertTrue(session.profile.value?.capability(FeatureId.EQUALIZER)?.canWrite == true)
        assertEquals(
            setOf("OFF", "NOISE_CANCELLATION", "TRANSPARENCY"),
            session.profile.value?.capability(FeatureId.NOISE_CONTROL)?.allowedValues,
        )

        val ambient = session.execute(
            FeatureCommand.SetNoiseControl(NoiseControlMode.TRANSPARENCY),
        )
        assertTrue(ambient.succeeded)
        assertEquals(NoiseControlMode.TRANSPARENCY, session.state.value.noiseControl.confirmed)
        assertEquals(20, session.state.value.ambientSoundLevel.confirmed)
        assertEquals(
            byteArrayOf(0x68, 0x02, 0x03, 0x02, 0x00, 0x01, 0x00, 0x14).toList(),
            transport.commandWrites.last {
                it.first().toInt() and 0xFF == SonyCommand.NCASM_SET_PARAM
            }.toList(),
        )

        assertTrue(session.execute(FeatureCommand.SetAmbientSoundLevel(11)).succeeded)
        assertTrue(
            session.execute(
                FeatureCommand.SetTransparencyVocalEnhancement(true),
            ).succeeded,
        )
        assertEquals(11, session.state.value.ambientSoundLevel.confirmed)
        assertEquals(true, session.state.value.transparencyVocalEnhancement.confirmed)
        assertTrue(
            session.execute(
                FeatureCommand.SetTransparencyVocalEnhancement(false),
            ).succeeded,
        )
        assertTrue(
            session.execute(
                FeatureCommand.SetNoiseControl(NoiseControlMode.NOISE_CANCELLATION),
            ).succeeded,
        )
        assertEquals(NoiseControlMode.NOISE_CANCELLATION, session.state.value.noiseControl.confirmed)

        assertTrue(
            session.execute(
                FeatureCommand.SetEqualizerPreset(
                    EqualizerPreset(SonyEqualizerFeature.OFF_ID),
                ),
            ).succeeded,
        )
        assertEquals(SonyEqualizerFeature.OFF_ID, session.state.value.equalizer.confirmed?.id)
        assertEquals(
            byteArrayOf(0x58, 0x01, 0x00, 0x00).toList(),
            transport.commandWrites.last {
                it.first().toInt() and 0xFF == SonyCommand.EQEBB_SET_PARAM
            }.toList(),
        )
        assertTrue(
            session.execute(
                FeatureCommand.SetEqualizerPreset(
                    EqualizerPreset(SonyEqualizerFeature.BASS_BOOST_ID),
                ),
            ).succeeded,
        )
        assertEquals(SonyEqualizerFeature.BASS_BOOST_ID, session.state.value.equalizer.confirmed?.id)

        assertTrue(
            session.execute(
                FeatureCommand.SetEqualizerPreset(
                    EqualizerPreset(SonyEqualizerFeature.CUSTOM_1_ID),
                ),
            ).succeeded,
        )
        val originalCurve = requireNotNull(session.state.value.equalizerCurve.confirmed)
        val modifiedCurve = EqualizerCurve(
            slotId = SonyEqualizerFeature.CUSTOM_1_ID,
            gains = originalCurve.gains.toMutableList().apply { this[0] += 1 },
        )
        assertTrue(session.execute(FeatureCommand.SetEqualizerCurve(modifiedCurve)).succeeded)
        assertEquals(modifiedCurve, session.state.value.equalizerCurve.confirmed)
        assertEquals(
            byteArrayOf(
                0x58, 0x01, 0xFF.toByte(), 0x06,
                0x09, 0x11, 0x0A, 0x0A, 0x0B, 0x0C,
            ).toList(),
            transport.commandWrites.last {
                it.first().toInt() and 0xFF == SonyCommand.EQEBB_SET_PARAM && it.size > 4
            }.toList(),
        )
        assertTrue(session.execute(FeatureCommand.SetEqualizerCurve(originalCurve)).succeeded)
        assertEquals(originalCurve, session.state.value.equalizerCurve.confirmed)

        val off = session.execute(FeatureCommand.SetNoiseControl(NoiseControlMode.OFF))
        assertTrue(off.succeeded)
        assertEquals(NoiseControlMode.OFF, session.state.value.noiseControl.confirmed)
        assertEquals(
            byteArrayOf(0x68, 0x02, 0x00, 0x02, 0x02, 0x01, 0x00, 0x00).toList(),
            transport.commandWrites.last {
                it.first().toInt() and 0xFF == SonyCommand.NCASM_SET_PARAM
            }.toList(),
        )
        assertTrue(
            session.execute(
                FeatureCommand.SetNoiseControl(NoiseControlMode.NOISE_CANCELLATION),
            ).succeeded,
        )
        assertEquals(NoiseControlMode.NOISE_CANCELLATION, session.state.value.noiseControl.confirmed)
        session.disconnect()
    }

    @Test
    fun `nearby firmware enables capability verified noise control and EQ`() = runBlocking {
        val transport = FakeSonyTransport(
            kind = TransportKind.BLE_GATT,
            model = "LinkBuds S",
            firmware = "4.2.2",
            supportFunctions = intArrayOf(0x17FF, 0x20FF),
        )
        val candidate = candidate(
            advertisedUuids = emptySet(),
            availableTransports = setOf(TransportKind.BLE_GATT),
        ).copy(displayName = "LinkBuds S")
        val session = SonySession(
            DriverSessionContext(
                candidate,
                object : TransportFactory {
                    override suspend fun create(
                        device: DeviceIdentity,
                        spec: TransportSpec,
                    ): ByteTransport = transport
                },
            ),
            responseTimeoutMillis = 300,
            transportSettleDelayMillis = 0,
        )
        session.connect()
        val writesBefore = transport.commandWrites.size

        val result = session.execute(
            FeatureCommand.SetNoiseControl(NoiseControlMode.NOISE_CANCELLATION),
        )
        val eqResult = session.execute(
            FeatureCommand.SetEqualizerPreset(
                EqualizerPreset(SonyEqualizerFeature.SPEECH_ID),
            ),
        )

        assertTrue(result.succeeded)
        assertTrue(eqResult.succeeded)
        assertTrue(transport.commandWrites.size > writesBefore)
        assertTrue(
            transport.commandWrites.any {
                it.first().toInt() and 0xFF == SonyCommand.NCASM_SET_PARAM
            },
        )
        assertTrue(
            transport.commandWrites.any {
                it.first().toInt() and 0xFF == SonyCommand.EQEBB_SET_PARAM
            },
        )
        session.disconnect()
    }

    @Test
    fun `missing NCASM notification falls back to explicit matching readback`() = runBlocking {
        val transport = FakeSonyTransport(
            kind = TransportKind.BLE_GATT,
            model = "LinkBuds S",
            firmware = "4.2.1",
            supportFunctions = intArrayOf(0x17FF, 0x20FF),
            notifyOnSet = false,
        )
        val candidate = candidate(
            advertisedUuids = emptySet(),
            availableTransports = setOf(TransportKind.BLE_GATT),
        ).copy(displayName = "LinkBuds S")
        val session = SonySession(
            DriverSessionContext(
                candidate,
                object : TransportFactory {
                    override suspend fun create(
                        device: DeviceIdentity,
                        spec: TransportSpec,
                    ): ByteTransport = transport
                },
            ),
            responseTimeoutMillis = 300,
            transportSettleDelayMillis = 0,
        )
        session.connect()

        val result = session.execute(
            FeatureCommand.SetNoiseControl(NoiseControlMode.NOISE_CANCELLATION),
        )

        assertTrue(result.succeeded)
        assertEquals(OperationPhase.READ_BACK_CONFIRMED, result.phase)
        assertEquals(NoiseControlMode.NOISE_CANCELLATION, session.state.value.noiseControl.confirmed)
        assertEquals(
            SonyCommand.NCASM_GET_PARAM,
            transport.commandWrites.last().first().toInt() and 0xFF,
        )

        val eqResult = session.execute(
            FeatureCommand.SetEqualizerPreset(
                EqualizerPreset(SonyEqualizerFeature.SPEECH_ID),
            ),
        )
        assertTrue(eqResult.succeeded)
        assertEquals(
            SonyCommand.EQEBB_GET_PARAM,
            transport.commandWrites.last().first().toInt() and 0xFF,
        )
        session.disconnect()
    }

    @Test
    fun `Sony SET owns the primary SPP or GATT lane until EQ readback completes`() = runBlocking {
        for (kind in listOf(TransportKind.CLASSIC_SPP, TransportKind.BLE_GATT)) {
            val model = if (kind == TransportKind.BLE_GATT) "LinkBuds S" else "Sony V2 test headset"
            val transport = writableSony(kind, model = model)
            val session = writableSession(transport)
            session.connect()
            transport.commandWrites.clear()
            val get = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            transport.intercept = { frame ->
                if (frame.payload.commandId() == SonyCommand.EQEBB_GET_PARAM) {
                    get.complete(Unit)
                    release.await()
                }
                false
            }

            val write = async { session.execute(FeatureCommand.SetEqualizerPreset(EqualizerPreset(SonyEqualizerFeature.SPEECH_ID))) }
            withTimeout(2_000) { get.await() }
            val refresh = async(start = CoroutineStart.UNDISPATCHED) { session.refresh(setOf(FeatureId.BATTERY)) }
            assertEquals(
                listOf(SonyCommand.EQEBB_SET_PARAM, SonyCommand.EQEBB_GET_PARAM),
                transport.commandWrites.map { it.commandId() },
            )
            release.complete(Unit)
            assertEquals(OperationPhase.READ_BACK_CONFIRMED, write.await().phase)
            refresh.await()
            assertEquals(
                listOf(SonyCommand.EQEBB_SET_PARAM, SonyCommand.EQEBB_GET_PARAM, SonyCommand.POWER_GET_STATUS),
                transport.commandWrites.map { it.commandId() },
            )
            session.disconnect()
        }
    }

    @Test
    fun `Sony EQ preset and curve never terminate successfully before a matching GET`() = runBlocking {
        for (curve in listOf(false, true)) {
            val transport = writableSony()
            val session = writableSession(transport)
            session.connect()
            val command = if (curve) {
                assertTrue(session.execute(
                    FeatureCommand.SetEqualizerPreset(EqualizerPreset(SonyEqualizerFeature.CUSTOM_1_ID)),
                ).succeeded)
                val original = requireNotNull(session.state.value.equalizerCurve.confirmed)
                FeatureCommand.SetEqualizerCurve(original.copy(
                    gains = original.gains.toMutableList().apply { this[1] -= 1 },
                ))
            } else FeatureCommand.SetEqualizerPreset(EqualizerPreset(SonyEqualizerFeature.SPEECH_ID))
            val events = mutableListOf<OperationEvent>()
            val collector = launch(start = CoroutineStart.UNDISPATCHED) { session.operations.collect(events::add) }
            val get = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            transport.intercept = { frame ->
                if (frame.payload.commandId() == SonyCommand.EQEBB_GET_PARAM) {
                    get.complete(Unit)
                    release.await()
                    transport.sendAck(frame)
                    val report = transport.equalizerReport(SonyCommand.EQEBB_RET_PARAM)
                    transport.sendFrame(TandemFrame(SonyDataType.DATA_MDR_NO2.code, frame.sequence, report))
                    transport.sendFrame(TandemFrame(frame.dataType, frame.sequence, report.copyOf().apply { this[1] = 0x7F }))
                    transport.sendFrame(TandemFrame(frame.dataType, frame.sequence, transport.equalizerReport(SonyCommand.EQEBB_NTFY_PARAM)))
                    true
                } else false
            }
            val write = async { session.execute(command) }
            withTimeout(2_000) { get.await() }
            yield()
            if (command is FeatureCommand.SetEqualizerCurve) assertEquals(command.curve, session.state.value.equalizerCurve.confirmed)
            if (command is FeatureCommand.SetEqualizerPreset) assertEquals(command.preset, session.state.value.equalizer.confirmed)
            assertTrue(events.none { it.phase.isTerminal })
            release.complete(Unit)
            assertEquals(OperationPhase.TIMED_OUT, write.await().phase)
            yield()
            assertEquals(listOf(OperationPhase.TIMED_OUT), events.map { it.phase }.filter { it.isTerminal })
            assertNull(session.state.value.equalizer.pending)
            assertNull(session.state.value.equalizerCurve.pending)
            collector.cancelAndJoin()
            session.disconnect()
        }
    }

    @Test
    fun `Sony EQ preset and curve cannot use a response received before their GET`() = runBlocking {
        for (curve in listOf(false, true)) {
            val transport = writableSony(notifyOnSet = false)
            val session = writableSession(transport)
            session.connect()
            val custom = EqualizerPreset(SonyEqualizerFeature.CUSTOM_1_ID, "Local label")
            assertEquals(OperationPhase.READ_BACK_CONFIRMED, session.execute(
                FeatureCommand.SetEqualizerPreset(custom),
            ).phase)
            val command = if (curve) {
                val original = requireNotNull(session.state.value.equalizerCurve.confirmed)
                FeatureCommand.SetEqualizerCurve(original.copy(
                    gains = original.gains.toMutableList().apply { this[1] -= 1 },
                ))
            } else FeatureCommand.SetEqualizerPreset(EqualizerPreset(SonyEqualizerFeature.SPEECH_ID))
            val ackEntered = CompletableDeferred<Unit>()
            val releaseAck = CompletableDeferred<Unit>()
            val getAcknowledged = CompletableDeferred<Unit>()
            transport.interceptAck = {
                ackEntered.complete(Unit)
                releaseAck.await()
            }
            transport.intercept = { frame ->
                when (frame.payload.commandId()) {
                    SonyCommand.EQEBB_SET_PARAM -> {
                        val stale = if (curve) frame.payload.copyOf()
                        else transport.equalizerReport(SonyCommand.EQEBB_RET_PARAM)
                        stale[0] = SonyCommand.EQEBB_RET_PARAM.toByte()
                        stale[2] = frame.payload[2]
                        transport.sendAck(frame)
                        transport.sendFrame(TandemFrame(frame.dataType, frame.sequence, stale))
                        // Keep SET in progress until RX has entered the blocked ACK write.
                        ackEntered.await()
                        true
                    }
                    SonyCommand.EQEBB_GET_PARAM -> {
                        transport.sendAck(frame)
                        getAcknowledged.complete(Unit)
                        true
                    }
                    else -> false
                }
            }
            val events = mutableListOf<OperationEvent>()
            val collector = launch(start = CoroutineStart.UNDISPATCHED) { session.operations.collect(events::add) }
            try {
                withTimeout(3_000) {
                    val write = async { session.execute(command) }
                    getAcknowledged.await()
                    releaseAck.complete(Unit)
                    val result = write.await()
                    assertEquals(OperationPhase.TIMED_OUT, result.phase)
                    yield()
                    assertEquals(
                        listOf(OperationPhase.TIMED_OUT),
                        events.filter { it.requestId == result.requestId && it.phase.isTerminal }.map { it.phase },
                    )
                    assertEquals(1, events.count { it.phase == OperationPhase.TRANSPORT_ACKNOWLEDGED })
                }
            } finally {
                releaseAck.complete(Unit)
                collector.cancelAndJoin()
                session.disconnect()
            }
        }
    }

    @Test
    fun `Sony EQ preset rejects a stale response concatenated with a pre-GET notification`() =
        assertConcatenatedEqualizerResponseTimesOut(curve = false)

    @Test
    fun `Sony EQ curve rejects a stale response concatenated with a pre-GET notification`() =
        assertConcatenatedEqualizerResponseTimesOut(curve = true)

    private fun assertConcatenatedEqualizerResponseTimesOut(curve: Boolean) = runBlocking {
        val transport = writableSony()
        val session = writableSession(transport)
        val notificationAckEntered = CompletableDeferred<Unit>()
        val releaseNotificationAck = CompletableDeferred<Unit>()
        val staleResponseAckEntered = CompletableDeferred<Unit>()
        val getAckQueued = CompletableDeferred<Unit>()
        val events = mutableListOf<OperationEvent>()
        val collector = launch(start = CoroutineStart.UNDISPATCHED) { session.operations.collect(events::add) }
        try {
            withTimeout(3_000) {
                session.connect()
                val custom = EqualizerPreset(SonyEqualizerFeature.CUSTOM_1_ID)
                assertEquals(OperationPhase.READ_BACK_CONFIRMED, session.execute(
                    FeatureCommand.SetEqualizerPreset(custom),
                ).phase)
                val original = requireNotNull(session.state.value.equalizerCurve.confirmed)
                val notifiedCurve = original.copy(gains = original.gains.toMutableList().apply { this[0] -= 1 })
                val command = if (curve) {
                    FeatureCommand.SetEqualizerCurve(original.copy(
                        gains = original.gains.toMutableList().apply { this[1] -= 1 },
                    ))
                } else FeatureCommand.SetEqualizerPreset(EqualizerPreset(SonyEqualizerFeature.SPEECH_ID))

                transport.interceptAck = {
                    if (notificationAckEntered.complete(Unit)) releaseNotificationAck.await()
                    else staleResponseAckEntered.complete(Unit)
                }
                transport.intercept = { frame ->
                    when (frame.payload.commandId()) {
                        SonyCommand.EQEBB_SET_PARAM -> {
                            val notification = transport.equalizerReport(SonyCommand.EQEBB_NTFY_PARAM).apply {
                                this[4] = (this[4] - 1).toByte()
                            }
                            val stale = if (curve) frame.payload.copyOf()
                            else transport.equalizerReport(SonyCommand.EQEBB_RET_PARAM)
                            stale[0] = SonyCommand.EQEBB_RET_PARAM.toByte()
                            stale[2] = frame.payload[2]
                            transport.sendAck(frame)
                            transport.sendChunk(
                                TandemCodec.encode(TandemFrame(frame.dataType, frame.sequence, notification)) +
                                    TandemCodec.encode(TandemFrame(frame.dataType, frame.sequence, stale)),
                            )
                            notificationAckEntered.await()
                            true
                        }
                        SonyCommand.EQEBB_GET_PARAM -> {
                            transport.sendAck(frame)
                            getAckQueued.complete(Unit)
                            staleResponseAckEntered.await()
                            true
                        }
                        else -> false
                    }
                }
                val write = async { session.execute(command) }
                getAckQueued.await()
                releaseNotificationAck.complete(Unit)
                val result = write.await()
                assertEquals(OperationPhase.TIMED_OUT, result.phase)
                yield()
                assertEquals(
                    listOf(OperationPhase.TIMED_OUT),
                    events.filter { it.requestId == result.requestId && it.phase.isTerminal }.map { it.phase },
                )
                val state = session.state.value
                assertEquals(custom, state.equalizer.confirmed)
                assertEquals(notifiedCurve, state.equalizerCurve.confirmed)
                assertEquals(ValueSource.NOTIFICATION, state.equalizer.source)
                assertEquals(ValueSource.NOTIFICATION, state.equalizerCurve.source)
                assertNull(state.equalizer.pending)
                assertNull(state.equalizerCurve.pending)

                transport.interceptAck = {}
                transport.intercept = { false }
                val retry = session.execute(command)
                assertEquals(OperationPhase.READ_BACK_CONFIRMED, retry.phase)
                when (command) {
                    is FeatureCommand.SetEqualizerPreset -> assertEquals(command.preset, session.state.value.equalizer.confirmed)
                    is FeatureCommand.SetEqualizerCurve -> assertEquals(command.curve, session.state.value.equalizerCurve.confirmed)
                    else -> error("Expected an EQ write")
                }
                assertEquals(ValueSource.READ_BACK, session.state.value.equalizer.source)
                assertEquals(ValueSource.READ_BACK, session.state.value.equalizerCurve.source)
            }
        } finally {
            releaseNotificationAck.complete(Unit)
            collector.cancelAndJoin()
            session.disconnect()
        }
    }

    @Test
    fun `wrong Sony ACK cannot use a matching notification or cached value to succeed`() = runBlocking {
        val transport = writableSony()
        val session = writableSession(transport)
        session.connect()
        val preset = requireNotNull(session.state.value.equalizer.confirmed)
        transport.commandWrites.clear()
        transport.intercept = { frame ->
            if (frame.payload.commandId() == SonyCommand.EQEBB_SET_PARAM) {
                transport.sendAck(frame, sequence = frame.sequence)
                transport.sendFrame(TandemFrame(frame.dataType, frame.sequence, transport.equalizerReport(SonyCommand.EQEBB_NTFY_PARAM)))
                true
            } else false
        }
        val events = mutableListOf<OperationEvent>()
        val collector = launch(start = CoroutineStart.UNDISPATCHED) { session.operations.collect(events::add) }
        val result = session.execute(FeatureCommand.SetEqualizerPreset(preset))
        assertEquals(OperationPhase.TIMED_OUT, result.phase)
        yield()
        assertEquals(listOf(OperationPhase.TIMED_OUT), events.map { it.phase }.filter { it.isTerminal })
        assertFalse(events.any { it.phase == OperationPhase.TRANSPORT_ACKNOWLEDGED })
        assertEquals(listOf(SonyCommand.EQEBB_SET_PARAM), transport.commandWrites.map { it.commandId() })
        assertNull(session.state.value.equalizer.pending)
        collector.cancelAndJoin()
        session.disconnect()
    }

    @Test
    fun `Sony trace overflow cannot block RX ACK writes or disconnect`() = runBlocking {
        for (blockedCollector in listOf(false, true)) {
            val transport = writableSony()
            val session = writableSession(transport)
            val blocked = if (blockedCollector) launch(start = CoroutineStart.UNDISPATCHED) {
                session.events.collect { awaitCancellation() }
            } else null
            try {
                withTimeout(3_000) {
                    session.connect()
                    val ackCount = transport.ackWrites
                    repeat(40) { session.refresh(setOf(FeatureId.BATTERY)) }
                    val result = session.execute(FeatureCommand.SetEqualizerPreset(EqualizerPreset(SonyEqualizerFeature.SPEECH_ID)))
                    assertEquals(OperationPhase.READ_BACK_CONFIRMED, result.phase)
                    assertTrue(transport.ackWrites >= ackCount + 42)

                    val entered = CompletableDeferred<Unit>()
                    transport.intercept = { frame ->
                        if (frame.payload.commandId() == SonyCommand.EQEBB_SET_PARAM) {
                            entered.complete(Unit)
                            awaitCancellation()
                        }
                        false
                    }
                    val interrupted = async {
                        session.execute(FeatureCommand.SetEqualizerPreset(EqualizerPreset(SonyEqualizerFeature.BASS_BOOST_ID)))
                    }
                    entered.await()
                    val queued = async(start = CoroutineStart.UNDISPATCHED) {
                        session.execute(FeatureCommand.Refresh(FeatureId.BATTERY))
                    }
                    val requestsAtDisconnect = transport.commandWrites.size
                    session.disconnect()
                    assertEquals(OperationPhase.CANCELLED, interrupted.await().phase)
                    assertEquals(FailureReason.GENERATION_INVALIDATED, queued.await().failure)
                    assertEquals(requestsAtDisconnect, transport.commandWrites.size)
                    assertNull(session.state.value.equalizer.pending)
                }
            } finally {
                blocked?.cancelAndJoin()
            }
        }
    }

    @Test
    fun `Sony caller cancellation during mandatory EQ GET rolls back without a success event`() = runBlocking {
        val transport = writableSony(notifyOnSet = false)
        val session = writableSession(transport)
        session.connect()
        val waiting = CompletableDeferred<Unit>()
        transport.intercept = { frame ->
            if (frame.payload.commandId() == SonyCommand.EQEBB_GET_PARAM) {
                waiting.complete(Unit)
                awaitCancellation()
            }
            false
        }
        val events = mutableListOf<OperationEvent>()
        val collector = launch(start = CoroutineStart.UNDISPATCHED) { session.operations.collect(events::add) }
        val write = launch {
            session.execute(FeatureCommand.SetEqualizerPreset(EqualizerPreset(SonyEqualizerFeature.SPEECH_ID)))
        }
        withTimeout(2_000) { waiting.await() }
        assertEquals(SonyEqualizerFeature.SPEECH_ID, session.state.value.equalizer.pending?.id)
        write.cancelAndJoin()
        yield()
        assertNull(session.state.value.equalizer.pending)
        assertEquals(listOf(OperationPhase.CANCELLED), events.map { it.phase }.filter { it.isTerminal })
        collector.cancelAndJoin()
        session.disconnect()
    }

    @Test
    fun `Auto Play discovery and stalled status leave Tandem free and both reports survive`() = runBlocking {
        val tandem = writableSony(autoPlay = true)
        val auxiliary = FakeSonyAutoPlayTransport(initialWearingBits = 0x02)
        val discovering = CompletableDeferred<Unit>()
        val discovered = CompletableDeferred<Unit>()
        val session = writableSession(tandem) {
            discovering.complete(Unit)
            discovered.await()
            auxiliary
        }
        withTimeout(3_000) {
            val connecting = async { session.connect() }
            discovering.await()
            assertTrue(session.connection.value is SessionState.Ready)
            assertEquals(OperationPhase.READ_BACK_CONFIRMED, session.execute(
                FeatureCommand.SetEqualizerPreset(EqualizerPreset(SonyEqualizerFeature.SPEECH_ID)),
            ).phase)
            assertFalse(connecting.isCompleted)
            discovered.complete(Unit)
            connecting.await()

            val statusRequest = CompletableDeferred<Unit>()
            auxiliary.beforeStatus = {
                statusRequest.complete(Unit)
                false
            }
            val wear = async { session.refresh(setOf(FeatureId.WEAR_DETECTION)) }
            statusRequest.await()

            tandem.batteryLevel = 42
            session.refresh(setOf(FeatureId.BATTERY))
            assertEquals(42, session.state.value.batteries[BatteryComponent.SINGLE]?.level)
            assertFalse(wear.isCompleted)

            // Release reports on both collectors from the same barrier.
            val parallel = CompletableDeferred<Unit>()
            tandem.batteryLevel = 43
            val battery = async { parallel.await(); session.refresh(setOf(FeatureId.BATTERY)) }
            val wearing = async { parallel.await(); auxiliary.emitStatus(0x01) }
            parallel.complete(Unit)
            battery.await()
            wearing.await()
            val reduced = session.state.first {
                it.batteries[BatteryComponent.SINGLE]?.level == 43 &&
                    it.wearing[WearComponent.RIGHT] == WearState.WEARING
            }
            assertEquals(WearState.REMOVED, reduced.wearing[WearComponent.LEFT])
            wear.await()

            val waitingForWear = CompletableDeferred<Unit>()
            auxiliary.beforeStatus = { waitingForWear.complete(Unit); false }
            val abandoned = async { session.execute(FeatureCommand.Refresh(FeatureId.WEAR_DETECTION)) }
            waitingForWear.await()
            session.disconnect()
            assertEquals(OperationPhase.CANCELLED, abandoned.await().phase)
        }
    }

    @Test
    fun `primary failure retires the old Auto Play lane across reconnect`() = runBlocking {
        val firstPrimary = writableSony(autoPlay = true)
        val secondPrimary = writableSony(autoPlay = true)
        val oldAuxiliary = FakeSonyAutoPlayTransport(initialWearingBits = 0x02)
        val secondDiscovery = CompletableDeferred<Unit>()
        var primaryConnections = 0
        val session = SonySession(
            DriverSessionContext(
                candidate(emptySet(), setOf(TransportKind.BLE_GATT)).copy(displayName = "LinkBuds S"),
                object : TransportFactory {
                    override suspend fun create(device: DeviceIdentity, spec: TransportSpec): ByteTransport =
                        if (spec == SonyProfile.autoPlayGattSpec()) {
                            if (primaryConnections == 1) oldAuxiliary else {
                                secondDiscovery.complete(Unit)
                                awaitCancellation()
                            }
                        } else if (++primaryConnections == 1) firstPrimary else secondPrimary
                },
            ),
            responseTimeoutMillis = 150,
            transportSettleDelayMillis = 0,
        )
        session.connect()
        try {
            val generation = session.connection.value.generationId
            assertEquals(WearState.WEARING, session.state.value.wearing[WearComponent.LEFT])
            assertEquals(1, oldAuxiliary.subscribers.value)
            withTimeout(3_000) {
                firstPrimary.fail()
                session.connection.first { it is SessionState.Failed }
                val reconnect = async { session.connect() }
                try {
                    secondDiscovery.await()
                    val ready = session.connection.value
                    assertTrue(ready is SessionState.Ready)
                    assertTrue(ready.generationId > generation)
                    val before = session.state.value
                    oldAuxiliary.emitStatus(0x01)
                    oldAuxiliary.state.first { it == TransportState.Closed }
                    oldAuxiliary.subscribers.first { it == 0 }
                    assertEquals(before, session.state.value)
                    assertEquals(1, oldAuxiliary.closeCount.get())
                } finally {
                    session.disconnect()
                    reconnect.await()
                }
            }
            assertEquals(1, oldAuxiliary.closeCount.get())
        } finally {
            session.disconnect()
        }
    }

    @Test
    fun `disconnect interrupts Sony primary handshake and Auto Play discovery`() = runBlocking {
        for (duringDiscovery in listOf(false, true)) {
            val tandem = writableSony(autoPlay = duringDiscovery)
            val entered = CompletableDeferred<Unit>()
            val session = writableSession(tandem) {
                entered.complete(Unit)
                awaitCancellation()
            }
            if (!duringDiscovery) tandem.intercept = {
                entered.complete(Unit)
                awaitCancellation()
            }
            withTimeout(2_000) {
                val connecting = async { session.connect() }
                entered.await()
                session.disconnect()
                connecting.await()
                assertTrue(session.connection.value is SessionState.Idle)
                assertEquals(TransportState.Closed, tandem.state.value)
            }
        }
    }

    @Test
    fun `Sony v1 curve confirmation requires the readback to identify the edited slot`() {
        val preset = EqualizerPreset(SonyEqualizerFeature.CUSTOM_1_ID)
        val controls = SonyControls(
            generation = SonyProtocolGeneration.V1,
            v1EqualizerCapability = SonyV1EqualizerCapability(6, 21, setOf(preset.id)),
        )
        val command = FeatureCommand.SetEqualizerCurve(EqualizerCurve(preset.id, listOf(1, 0, 0, 0, 0, 0)))
        val write = requireNotNull(controls.prepareWrite(command, null, SonyEqualizerState(preset, List(6) { 10 })))
        fun readback(slot: Int) = requireNotNull(SonyMdrMessage.from(TandemFrame(
            SonyDataType.DATA_MDR.code, 0,
            byteArrayOf(SonyCommand.EQEBB_RET_PARAM.toByte(), 1, slot.toByte(), 6, 11, 10, 10, 10, 10, 10),
        )))
        assertFalse(write.confirms(readback(0xFF)))
        assertTrue(write.confirms(readback(0xA1)))
    }

    @Test
    fun `Sony Tandem helpers preserve the command table and invert the ACK sequence`() {
        fun decode(bytes: ByteArray) = TandemStreamDecoder().feed(bytes)
            .filterIsInstance<TandemDecodeResult.Frame>().single().value
        val command = byteArrayOf(SonyCommand.SYSTEM_GET_STATUS.toByte(), 0)
        val request = decode(encodeTandemRequest(SonyCommandTable.TABLE2, 1, command))
        assertEquals(SonyDataType.DATA_MDR_NO2.code, request.dataType)
        assertEquals(command.toList(), request.payload.toList())
        val ack = decode(encodeTandemAck(request.sequence))
        assertEquals(SonyDataType.ACK.code, ack.dataType)
        assertEquals(0, ack.sequence)
        assertTrue(ack.payload.isEmpty())
    }

    private fun writableSony(
        kind: TransportKind = TransportKind.BLE_GATT,
        notifyOnSet: Boolean = true,
        autoPlay: Boolean = false,
        model: String = "LinkBuds S",
    ) = FakeSonyTransport(
        kind = kind,
        model = model,
        firmware = "4.2.1",
        equalizerSupported = true,
        supportFunctions = if (autoPlay) intArrayOf(0x17FF, 0x20FF, 0xA20C) else intArrayOf(0x17FF, 0x20FF),
        notifyOnSet = notifyOnSet,
    )

    private fun writableSession(
        tandem: FakeSonyTransport,
        autoPlay: (suspend () -> ByteTransport)? = null,
    ): SonySession {
        val candidate = when (tandem.kind) {
            TransportKind.BLE_GATT -> candidate(emptySet(), setOf(TransportKind.BLE_GATT))
            else -> candidate()
        }.copy(displayName = "LinkBuds S")
        return SonySession(
            DriverSessionContext(candidate, object : TransportFactory {
                override suspend fun create(device: DeviceIdentity, spec: TransportSpec): ByteTransport =
                    if (spec is TransportSpec.Gatt && spec.serviceUuid == SonyProfile.SONY_AUTO_PLAY_SERVICE_UUID) {
                        requireNotNull(autoPlay).invoke()
                    } else tandem
            }),
            responseTimeoutMillis = 150,
            transportSettleDelayMillis = 0,
        )
    }

    private fun session(transport: FakeSonyTransport): SonySession {
        val factory = object : TransportFactory {
            override suspend fun create(
                device: DeviceIdentity,
                spec: TransportSpec,
            ): ByteTransport {
                assertEquals(SonyProfile.SONY_SPP_V2_UUID, (spec as TransportSpec.Spp).serviceUuid)
                assertTrue(spec.secure)
                return transport
            }
        }
        return SonySession(
            DriverSessionContext(candidate(), factory),
            responseTimeoutMillis = 300,
            transportSettleDelayMillis = 0,
        )
    }

    private fun candidate(
        advertisedUuids: Set<String> = setOf(SonyProfile.SONY_SPP_V2_UUID),
        availableTransports: Set<TransportKind> = setOf(TransportKind.CLASSIC_SPP),
    ) =
        DeviceCandidate(
            identity = DeviceIdentity(
                DeviceId.fromAddress("11:22:33:44:55:66"),
                SonyDriverProvider.VENDOR_ID,
                "11:22:33:44:55:66",
            ),
            displayName = "WH-1000XM4",
            bonded = true,
            advertisedUuids = advertisedUuids,
            availableTransports = availableTransports,
        )
}

private class FailingSonyTransport : ByteTransport {
    override val kind: TransportKind = TransportKind.BLE_GATT
    private val _state = MutableStateFlow<TransportState>(TransportState.Closed)
    override val state: StateFlow<TransportState> = _state.asStateFlow()
    override val incoming: Flow<ByteArray> = MutableSharedFlow()
    override val maxWriteSize: StateFlow<Int> = MutableStateFlow(20).asStateFlow()

    override suspend fun open() {
        _state.value = TransportState.Failed(
            moe.chenxy.headphones.core.transport.TransportFailure(
                DisconnectCause.TRANSPORT_ERROR,
                "Sony GATT service missing",
            ),
        )
    }

    override suspend fun write(bytes: ByteArray): TransportWriteResult =
        error("write must not run")

    override suspend fun close(cause: DisconnectCause) {
        _state.value = TransportState.Closed
    }

}

private class FakeSonyAutoPlayTransport(
    private val initialWearingBits: Int,
) : ByteTransport {
    override val kind: TransportKind = TransportKind.BLE_GATT
    private val _state = MutableStateFlow<TransportState>(TransportState.Closed)
    override val state: StateFlow<TransportState> = _state.asStateFlow()
    private val _incoming = MutableSharedFlow<ByteArray>(extraBufferCapacity = 8)
    override val incoming: Flow<ByteArray> = _incoming.asSharedFlow()
    override val maxWriteSize: StateFlow<Int> = MutableStateFlow(20).asStateFlow()
    val writes = CopyOnWriteArrayList<ByteArray>()
    val closeCount = AtomicInteger()
    val subscribers = _incoming.subscriptionCount
    var beforeStatus: () -> Boolean = { true }

    override suspend fun open() {
        _state.value = TransportState.Open
    }

    override suspend fun write(bytes: ByteArray): TransportWriteResult {
        writes += bytes.copyOf()
        when (bytes.firstOrNull()?.toInt()?.and(0xFF)) {
            0x14 -> _incoming.emit(bytes.copyOf())
            0x06 -> if (beforeStatus()) emitStatus(initialWearingBits)
        }
        return TransportWriteResult.Written
    }

    override suspend fun close(cause: DisconnectCause) {
        closeCount.incrementAndGet()
        _state.value = TransportState.Closed
    }

    suspend fun emitStatus(wearingBits: Int) {
        _incoming.emit(byteArrayOf(0x06, 0x00, 0x7C, 0x00, wearingBits.toByte()))
    }
}

private class FakeSonyTransport(
    override val kind: TransportKind = TransportKind.CLASSIC_SPP,
    private val protocolGeneration: SonyProtocolGeneration = SonyProtocolGeneration.V2,
    private val model: String = "WH-1000XM4",
    private val firmware: String = "2.5.1",
    private val supportFunctions: IntArray = if (protocolGeneration == SonyProtocolGeneration.V1) {
        intArrayOf(0x11)
    } else {
        intArrayOf(0x20FF)
    },
    private val notifyOnSet: Boolean = true,
    private val wearingStatus: Int? = null,
    private val equalizerSupported: Boolean =
        model == "LinkBuds S" || protocolGeneration == SonyProtocolGeneration.V1,
) : ByteTransport {
    private val _state = MutableStateFlow<TransportState>(TransportState.Closed)
    override val state: StateFlow<TransportState> = _state.asStateFlow()
    private val _incoming = MutableSharedFlow<ByteArray>(extraBufferCapacity = 32)
    override val incoming: Flow<ByteArray> = _incoming.asSharedFlow()
    override val maxWriteSize: StateFlow<Int> = MutableStateFlow(512).asStateFlow()
    val commandWrites = CopyOnWriteArrayList<ByteArray>()
    var ackWrites = 0
    var intercept: suspend (TandemFrame) -> Boolean = { false }
    var interceptAck: suspend () -> Unit = {}
    var batteryLevel: Byte = 76
    var v2NoiseCapability = byteArrayOf(
        SonyCommand.NCASM_RET_CAPABILITY.toByte(),
        0x17, 0x02,
        0x00, 0x01, 0x14, 0x01,
        0x01, 0x01, 0x14, 0x01,
    )
    private var noiseControl = byteArrayOf(0x17, 0x01, 0x00, 0x00, 0x00, 0x0A)
    private var v1NoiseControl = byteArrayOf(0x02, 0x01, 0x02, 0x02, 0x01, 0x00, 0x00)
    private var equalizer: ByteArray? = if (equalizerSupported) {
        if (protocolGeneration == SonyProtocolGeneration.V1) {
            byteArrayOf(0x01, 0x16, 0x06, 0x11, 0x0A, 0x0A, 0x0A, 0x0A, 0x0A)
        } else {
            byteArrayOf(0x00, 0x16, 0x06, 0x11, 0x0A, 0x0A, 0x0A, 0x0A, 0x0A)
        }
    } else null

    override suspend fun open() {
        _state.value = TransportState.Open
    }

    override suspend fun write(bytes: ByteArray): TransportWriteResult {
        val frame = TandemStreamDecoder().feed(bytes)
            .filterIsInstance<TandemDecodeResult.Frame>()
            .singleOrNull()
            ?.value
            ?: return TransportWriteResult.Written
        if (frame.dataType == SonyDataType.ACK.code) {
            ackWrites++
            interceptAck()
            return TransportWriteResult.Written
        }
        commandWrites += frame.payload.copyOf()
        if (intercept(frame)) return TransportWriteResult.Written
        sendAck(frame)
        response(frame.payload)?.let { payload ->
            sendFrame(TandemFrame(frame.dataType, frame.sequence, payload))
        }
        return TransportWriteResult.Written
    }

    suspend fun sendAck(frame: TandemFrame, sequence: Int = 1 - (frame.sequence and 1)) {
        sendFrame(TandemFrame(SonyDataType.ACK.code, sequence, byteArrayOf()))
    }

    suspend fun sendFrame(frame: TandemFrame) {
        sendChunk(TandemCodec.encode(frame))
    }

    suspend fun sendChunk(bytes: ByteArray) = _incoming.emit(bytes)

    fun equalizerReport(command: Int): ByteArray = byteArrayOf(command.toByte()) + requireNotNull(equalizer)

    fun fail() {
        _state.value = TransportState.Failed(TransportFailure(DisconnectCause.TRANSPORT_ERROR, "test failure"))
    }

    override suspend fun close(cause: DisconnectCause) {
        _state.value = TransportState.Closed
    }

    suspend fun emitWearingNotification(status: Int) {
        _incoming.emit(
            TandemCodec.encode(
                TandemFrame(
                    SonyDataType.DATA_MDR_NO2.code,
                    sequence = 0,
                    payload = byteArrayOf(
                        SonyCommand.SYSTEM_NTFY_STATUS.toByte(),
                        0x00,
                        status.toByte(),
                    ),
                ),
            ),
        )
    }

    private fun response(request: ByteArray): ByteArray? = when (request.firstOrNull()?.toInt()?.and(0xFF)) {
        SonyCommand.CONNECT_GET_PROTOCOL_INFO ->
            if (protocolGeneration == SonyProtocolGeneration.V1) {
                byteArrayOf(0x01, 0, 0x70, 0)
            } else {
                byteArrayOf(0x01, 0, 0, 0, 0, 2, 1, 1)
            }
        SonyCommand.CONNECT_GET_CAPABILITY_INFO ->
            byteArrayOf(0x03, 0, 0x12, 0x34)
        SonyCommand.CONNECT_GET_DEVICE_INFO -> {
            val type = request.getOrNull(1) ?: return null
            when (type.toInt() and 0xFF) {
                0x01 -> byteArrayOf(0x05, type, model.length.toByte()) + model.toByteArray()
                0x02 -> byteArrayOf(0x05, type, firmware.length.toByte()) + firmware.toByteArray()
                0x03 -> byteArrayOf(0x05, type, 0x02, 0x05)
                else -> null
            }
        }
        SonyCommand.CONNECT_GET_SUPPORT_FUNCTION ->
            if (protocolGeneration == SonyProtocolGeneration.V1) {
                byteArrayOf(0x07, 0, supportFunctions.size.toByte()) +
                    supportFunctions.map(Int::toByte).toByteArray()
            } else {
                byteArrayOf(0x07, 0, supportFunctions.size.toByte()) +
                    supportFunctions.flatMap { value ->
                        listOf((value ushr 8).toByte(), value.toByte())
                    }.toByteArray()
            }
        SonyCommand.POWER_GET_STATUS ->
            byteArrayOf(0x23, request[1], batteryLevel, 0)
        SonyCommand.COMMON_GET_BATTERY_LEVEL ->
            byteArrayOf(SonyCommand.COMMON_RET_BATTERY_LEVEL.toByte(), request[1], batteryLevel, 0)
        SonyCommand.SYSTEM_GET_STATUS -> wearingStatus?.let { status ->
            byteArrayOf(SonyCommand.SYSTEM_RET_STATUS.toByte(), request[1], status.toByte())
        }
        SonyCommand.NCASM_GET_CAPABILITY ->
            if (protocolGeneration == SonyProtocolGeneration.V1) {
                byteArrayOf(
                    SonyCommand.NCASM_RET_CAPABILITY.toByte(),
                    0x02, 0x02, 0x03, 0x01, 0x02,
                    0x00, 0x14, 0x01, 0x14,
                )
            } else {
                v2NoiseCapability
            }
        SonyCommand.NCASM_GET_STATUS ->
            byteArrayOf(SonyCommand.NCASM_RET_STATUS.toByte(), request[1], 0x00)
        SonyCommand.NCASM_GET_PARAM ->
            if (protocolGeneration == SonyProtocolGeneration.V1) {
                byteArrayOf(SonyCommand.NCASM_RET_PARAM.toByte()) + v1NoiseControl
            } else {
                byteArrayOf(SonyCommand.NCASM_RET_PARAM.toByte()) + noiseControl
            }
        SonyCommand.NCASM_SET_PARAM -> {
            if (protocolGeneration == SonyProtocolGeneration.V1) {
                if (request.size != 8 || request[1] != 0x02.toByte()) return null
                v1NoiseControl = request.copyOfRange(1, request.size)
            } else {
                noiseControl = request.copyOfRange(1, request.size)
            }
            if (notifyOnSet) {
                byteArrayOf(SonyCommand.NCASM_NTFY_PARAM.toByte()) +
                    if (protocolGeneration == SonyProtocolGeneration.V1) {
                        v1NoiseControl
                    } else {
                        noiseControl
                    }
            } else {
                null
            }
        }
        SonyCommand.EQEBB_GET_CAPABILITY ->
            if (protocolGeneration == SonyProtocolGeneration.V1) {
                byteArrayOf(
                    SonyCommand.EQEBB_RET_CAPABILITY.toByte(),
                    0x01, 0x06, 0x15, 0x03,
                    0x00, 0x00,
                    0x16, 0x00,
                    0xA1.toByte(), 0x00,
                )
            } else {
                byteArrayOf(
                    SonyCommand.EQEBB_RET_CAPABILITY.toByte(),
                    0x00, 0x06, 0x15, 0x0C,
                    0x00, 0x00,
                    0x10, 0x00,
                    0x11, 0x00,
                    0x12, 0x00,
                    0x13, 0x00,
                    0x14, 0x00,
                    0x15, 0x00,
                    0x16, 0x00,
                    0x17, 0x00,
                    0xA0.toByte(), 0x00,
                    0xA1.toByte(), 0x00,
                    0xA2.toByte(), 0x00,
                )
            }
        SonyCommand.EQEBB_GET_PARAM ->
            equalizer?.let { byteArrayOf(SonyCommand.EQEBB_RET_PARAM.toByte()) + it }
        SonyCommand.EQEBB_SET_PARAM -> {
            val selector = if (protocolGeneration == SonyProtocolGeneration.V1) 0x01 else 0x00
            if (
                request.size == 10 &&
                request[1] == selector.toByte() &&
                request[3] == 0x06.toByte() &&
                (
                    protocolGeneration == SonyProtocolGeneration.V1 && request[2] == 0xFF.toByte() ||
                        protocolGeneration == SonyProtocolGeneration.V2 &&
                        request[2] == equalizer?.getOrNull(1)
                    )
            ) {
                val activePreset = if (protocolGeneration == SonyProtocolGeneration.V1) {
                    equalizer?.getOrNull(1) ?: return null
                } else {
                    request[2]
                }
                equalizer = byteArrayOf(selector.toByte(), activePreset, 0x06) +
                    request.copyOfRange(4, request.size)
                return if (notifyOnSet) {
                    byteArrayOf(SonyCommand.EQEBB_NTFY_PARAM.toByte()) + requireNotNull(equalizer)
                } else {
                    null
                }
            }
            if (
                request.size != 4 || request[1] != selector.toByte() ||
                request[3] != 0x00.toByte()
            ) return null
            equalizer = when (request[2].toInt() and 0xFF) {
                0x00 -> byteArrayOf(selector.toByte(), 0x00, 0x06, 0x0A, 0x0A, 0x0A, 0x0A, 0x0A, 0x0A)
                0x10 -> byteArrayOf(selector.toByte(), 0x10, 0x06, 0x09, 0x0A, 0x0F, 0x11, 0x11, 0x13)
                0x11 -> byteArrayOf(selector.toByte(), 0x11, 0x06, 0x12, 0x09, 0x0B, 0x0A, 0x0D, 0x0F)
                0x12 -> byteArrayOf(selector.toByte(), 0x12, 0x06, 0x07, 0x09, 0x08, 0x07, 0x06, 0x04)
                0x13 -> byteArrayOf(selector.toByte(), 0x13, 0x06, 0x01, 0x07, 0x09, 0x07, 0x05, 0x02)
                0x14 -> byteArrayOf(selector.toByte(), 0x14, 0x06, 0x0A, 0x10, 0x0E, 0x0C, 0x0D, 0x09)
                0x15 -> byteArrayOf(selector.toByte(), 0x15, 0x06, 0x0A, 0x0A, 0x0A, 0x0C, 0x10, 0x14)
                0x16 -> byteArrayOf(selector.toByte(), 0x16, 0x06, 0x11, 0x0A, 0x0A, 0x0A, 0x0A, 0x0A)
                0x17 -> byteArrayOf(selector.toByte(), 0x17, 0x06, 0x00, 0x0E, 0x0D, 0x0B, 0x0C, 0x00)
                0xA0 -> byteArrayOf(selector.toByte(), 0xA0.toByte(), 0x06, 0x00, 0x0A, 0x0A, 0x0A, 0x06, 0x02)
                0xA1 -> byteArrayOf(selector.toByte(), 0xA1.toByte(), 0x06, 0x08, 0x11, 0x0A, 0x0A, 0x0B, 0x0C)
                0xA2 -> byteArrayOf(selector.toByte(), 0xA2.toByte(), 0x06, 0x01, 0x01, 0x14, 0x0A, 0x0B, 0x0C)
                else -> return null
            }
            if (notifyOnSet) {
                byteArrayOf(SonyCommand.EQEBB_NTFY_PARAM.toByte()) + requireNotNull(equalizer)
            } else {
                null
            }
        }
        else -> null
    }
}

private fun ByteArray.commandId(): Int = first().toInt() and 0xFF
