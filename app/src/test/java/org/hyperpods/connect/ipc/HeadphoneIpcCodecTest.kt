package org.hyperpods.connect.ipc

import moe.chenxy.headphones.protocol.sony.session.SonyDriverProvider
import moe.chenxy.headphones.protocol.oppo.session.OppoDriverProvider
import moe.chenxy.headphones.core.device.DeviceId
import moe.chenxy.headphones.core.device.DeviceIdentity
import moe.chenxy.headphones.core.device.TransportKind
import moe.chenxy.headphones.core.feature.BatteryComponent
import moe.chenxy.headphones.core.feature.BatteryState
import moe.chenxy.headphones.core.feature.CompatibilityLevel
import moe.chenxy.headphones.core.feature.DeviceProfile
import moe.chenxy.headphones.core.feature.DeviceTopology
import moe.chenxy.headphones.core.feature.EqualizerPreset
import moe.chenxy.headphones.core.feature.EqualizerBandSpec
import moe.chenxy.headphones.core.feature.EqualizerCurve
import moe.chenxy.headphones.core.feature.EqualizerCurveSpec
import moe.chenxy.headphones.core.feature.EvidenceLevel
import moe.chenxy.headphones.core.feature.FeatureCapability
import moe.chenxy.headphones.core.feature.FeatureId
import moe.chenxy.headphones.core.feature.HeadphoneState
import moe.chenxy.headphones.core.feature.NoiseControlMode
import moe.chenxy.headphones.core.feature.ProtocolDescriptor
import moe.chenxy.headphones.core.feature.SpatialAudioMode
import moe.chenxy.headphones.core.feature.ValueSource
import moe.chenxy.headphones.core.operation.FeatureCommand
import moe.chenxy.headphones.core.operation.OperationEvent
import moe.chenxy.headphones.core.operation.OperationPhase
import moe.chenxy.headphones.core.operation.RequestId
import moe.chenxy.headphones.core.session.SessionState
import moe.chenxy.headphones.core.session.DisconnectCause
import moe.chenxy.headphones.core.session.FailureCategory
import moe.chenxy.headphones.engine.HeadphoneSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HeadphoneIpcCodecTest {
    @Test
    fun `all session states use stable IPC values`() {
        val deviceId = DeviceId("device:test")
        val states = listOf(
            SessionState.Idle(deviceId, 1) to IpcConnectionState.IDLE,
            SessionState.Detecting(deviceId, 1) to IpcConnectionState.DETECTING,
            SessionState.TransportConnecting(deviceId, 1, TransportKind.CLASSIC_SPP) to
                IpcConnectionState.TRANSPORT_CONNECTING,
            SessionState.ProtocolHandshaking(deviceId, 1, TransportKind.CLASSIC_SPP) to
                IpcConnectionState.PROTOCOL_HANDSHAKING,
            SessionState.LoadingCapabilities(deviceId, 1, TransportKind.CLASSIC_SPP) to
                IpcConnectionState.LOADING_CAPABILITIES,
            SessionState.SynchronizingState(deviceId, 1, TransportKind.CLASSIC_SPP) to
                IpcConnectionState.SYNCHRONIZING_STATE,
            SessionState.Ready(deviceId, 1, TransportKind.CLASSIC_SPP) to IpcConnectionState.READY,
            SessionState.Reconnecting(deviceId, 1, 1, DisconnectCause.LINK_LOST) to
                IpcConnectionState.RECONNECTING,
            SessionState.Disconnecting(deviceId, 1, DisconnectCause.REQUESTED) to
                IpcConnectionState.DISCONNECTING,
            SessionState.Failed(
                deviceId,
                1,
                FailureCategory.TRANSPORT,
                DisconnectCause.TRANSPORT_ERROR,
            ) to IpcConnectionState.FAILED,
        )

        states.forEach { (state, expected) ->
            val snapshot = HeadphoneSnapshot(
                deviceId = deviceId,
                generationId = 1,
                connection = state,
                emittedAtMillis = 1,
            )
            assertEquals(expected, HeadphoneSnapshotPayload.from(snapshot, "host-1").connection)
        }
    }

    @Test
    fun `all feature commands survive versioned payload round trip`() {
        val commands = listOf(
            FeatureCommand.RefreshAll,
            FeatureCommand.Refresh(FeatureId.BATTERY),
            FeatureCommand.SetNoiseControl(NoiseControlMode.ADAPTIVE),
            FeatureCommand.SetAmbientSoundLevel(17),
            FeatureCommand.SetTransparencyVocalEnhancement(true),
            FeatureCommand.SetEqualizerPreset(EqualizerPreset("oppo:2")),
            FeatureCommand.SetEqualizerCurve(
                EqualizerCurve("sony:eq:a2", listOf(0, 1, -1)),
            ),
            FeatureCommand.RenameEqualizerPreset(
                EqualizerPreset("oppo:eq:custom:5", "Studio"),
            ),
            FeatureCommand.DeleteEqualizerPreset("oppo:eq:custom:5"),
            FeatureCommand.SetLowLatency(true),
            FeatureCommand.SetSpatialAudio(SpatialAudioMode.HEAD_TRACKING),
            FeatureCommand.SetSpatialSoundSwitch(false),
            FeatureCommand.SetDualDeviceConnection(true),
        )

        commands.forEach { command ->
            val encoded = HeadphoneIpcCodec.encodeCommand(IpcCommandPayload.from(command))
            val decoded = HeadphoneIpcCodec.decodeCommand(encoded)?.toFeatureCommand()
            assertEquals(command, decoded)
        }
    }

    @Test
    fun `malformed or unknown command payload is rejected`() {
        assertNull(HeadphoneIpcCodec.decodeCommand("{not-json"))
        assertNull(IpcCommandPayload("future_command", "1").toFeatureCommand())
        assertNull(
            IpcCommandPayload(
                HeadphoneIpcContract.TYPE_SET_NOISE_CONTROL,
                "vendor-wire-value",
            ).toFeatureCommand(),
        )
        assertNull(
            IpcCommandPayload(
                HeadphoneIpcContract.TYPE_RENAME_EQUALIZER_PRESET,
                "oppo:eq:custom:5",
            ).toFeatureCommand(),
        )
    }

    @Test
    fun `snapshot round trip carries profile state connection and operation`() {
        val identity = DeviceIdentity(
            DeviceId("device:test"),
            OppoDriverProvider.VENDOR_ID,
            "11:22:33:44:55:66",
        )
        val capability = FeatureCapability(
            FeatureId.LOW_LATENCY,
            canRead = true,
            canWrite = true,
            evidence = EvidenceLevel.VERIFIED,
            availableOnTransports = setOf(TransportKind.CLASSIC_SPP),
            allowedValues = setOf("false", "true"),
            valueLabels = mapOf("false" to "Standard", "true" to "Low latency"),
        )
        val profile = DeviceProfile(
            identity,
            OppoDriverProvider.VENDOR_ID,
            "OPPO Enco Test",
            "1.2.3",
            DeviceTopology.EARBUDS_WITH_CASE,
            TransportKind.CLASSIC_SPP,
            ProtocolDescriptor("OPPO"),
            mapOf(FeatureId.LOW_LATENCY to capability),
            CompatibilityLevel.CONTROLLED,
        )
        val state = HeadphoneState(
            batteries = mapOf(BatteryComponent.LEFT to BatteryState(88, false)),
            noiseControlActiveMode = NoiseControlMode.NOISE_CANCELLATION_MEDIUM,
            lowLatency = moe.chenxy.headphones.core.feature.FeatureValue<Boolean>()
                .withConfirmed(true, ValueSource.READ_BACK, 10),
            firmware = "1.2.3",
        )
        val operation = OperationEvent(
            RequestId("request-1"),
            FeatureCommand.SetLowLatency(true),
            OperationPhase.READ_BACK_CONFIRMED,
            11,
            7,
        )
        val snapshot = HeadphoneSnapshot(
            identity.id,
            7,
            SessionState.Ready(identity.id, 7, TransportKind.CLASSIC_SPP),
            profile,
            state,
            operation,
            12,
        )

        val payload = HeadphoneSnapshotPayload.from(snapshot, "host-1")
        val decoded = HeadphoneIpcCodec.decodeSnapshot(
            HeadphoneIpcCodec.encodeSnapshot(payload),
        )!!
        val encoded = HeadphoneIpcCodec.encodeSnapshot(payload)

        assertEquals(HeadphoneIpcContract.VERSION, decoded.contractVersion)
        assertEquals(7, decoded.generationId)
        assertEquals("11:22:33:44:55:66", decoded.primaryAddress)
        assertEquals("host-1", decoded.hostInstanceId)
        assertEquals(IpcConnectionState.READY, decoded.connection)
        assertTrue(encoded.contains("\"connection\":\"READY\""))
        assertTrue(decoded.protocolReady)
        assertEquals("EARBUDS_WITH_CASE", decoded.topology)
        assertEquals(88, decoded.batteries.single().level)
        assertEquals("NOISE_CANCELLATION_MEDIUM", decoded.noiseControlActiveMode)
        assertEquals("true", decoded.features[FeatureId.LOW_LATENCY.name]?.confirmed)
        assertEquals("READ_BACK_CONFIRMED", decoded.operation?.phase)
        assertEquals("VERIFIED", decoded.capabilities.single().evidence)
        assertEquals(listOf("false", "true"), decoded.capabilities.single().allowedValues)
        assertEquals(
            mapOf("false" to "Standard", "true" to "Low latency"),
            decoded.capabilities.single().valueLabels,
        )
    }

    @Test
    fun `IPC normalizes every boolean capability without changing enum values`() {
        val identity = DeviceIdentity(
            DeviceId("device:boolean-contract"),
            OppoDriverProvider.VENDOR_ID,
            "11:22:33:44:55:66",
        )
        fun capability(
            featureId: FeatureId,
            allowedValues: Set<String> = emptySet(),
        ) = FeatureCapability(
            featureId = featureId,
            canRead = true,
            canWrite = true,
            evidence = EvidenceLevel.VERIFIED,
            availableOnTransports = setOf(TransportKind.CLASSIC_SPP),
            allowedValues = allowedValues,
        )
        val booleanIds = listOf(
            FeatureId.TRANSPARENCY_VOCAL_ENHANCEMENT,
            FeatureId.LOW_LATENCY,
            FeatureId.SPATIAL_SOUND_SWITCH,
            FeatureId.DUAL_DEVICE_CONNECTION,
        )
        val features = booleanIds.associateWith(::capability) +
            (FeatureId.NOISE_CONTROL to capability(
                FeatureId.NOISE_CONTROL,
                linkedSetOf("OFF", "TRANSPARENCY"),
            ))
        val profile = DeviceProfile(
            identity = identity,
            vendorId = OppoDriverProvider.VENDOR_ID,
            model = "test",
            firmware = null,
            topology = DeviceTopology.EARBUDS_WITH_CASE,
            transport = TransportKind.CLASSIC_SPP,
            protocol = ProtocolDescriptor("test"),
            features = features,
            compatibilityLevel = CompatibilityLevel.CONTROLLED,
        )

        val payload = HeadphoneSnapshotPayload.from(
            HeadphoneSnapshot(
                deviceId = identity.id,
                generationId = 1,
                connection = SessionState.Ready(identity.id, 1, TransportKind.CLASSIC_SPP),
                profile = profile,
                emittedAtMillis = 1,
            ),
            "host-boolean",
        )
        val valuesByFeature = payload.capabilities.associate {
            it.featureId to it.allowedValues
        }

        booleanIds.forEach { featureId ->
            assertEquals(listOf("false", "true"), valuesByFeature[featureId.name])
        }
        assertEquals(
            listOf("OFF", "TRANSPARENCY"),
            valuesByFeature[FeatureId.NOISE_CONTROL.name],
        )
    }

    @Test
    fun `snapshot carries structured EQ curve while legacy payload remains readable`() {
        val identity = DeviceIdentity(
            DeviceId("device:sony-eq"),
            SonyDriverProvider.VENDOR_ID,
            "11:22:33:44:55:66",
        )
        val curve = EqualizerCurve("sony:eq:a2", listOf(0, 1, -1))
        val curveSpec = EqualizerCurveSpec(
            bands = listOf(
                EqualizerBandSpec("band:0", "Low", -10, 10),
                EqualizerBandSpec("band:1", "Mid", -10, 10),
                EqualizerBandSpec("band:2", "High", -10, 10),
            ),
            writableSlotIds = setOf("sony:eq:a2"),
        )
        val capability = FeatureCapability(
            featureId = FeatureId.EQUALIZER,
            canRead = true,
            canWrite = true,
            evidence = EvidenceLevel.VERIFIED,
            availableOnTransports = setOf(TransportKind.CLASSIC_SPP),
            allowedValues = setOf("sony:eq:a2"),
            equalizerCurveSpec = curveSpec,
        )
        val profile = DeviceProfile(
            identity = identity,
            vendorId = SonyDriverProvider.VENDOR_ID,
            model = "WH-1000XM4",
            firmware = "2.5.1",
            topology = DeviceTopology.HEADBAND,
            transport = TransportKind.CLASSIC_SPP,
            protocol = ProtocolDescriptor("Sony Tandem"),
            features = mapOf(FeatureId.EQUALIZER to capability),
            compatibilityLevel = CompatibilityLevel.STABLE,
        )
        val state = HeadphoneState(
            equalizer = moe.chenxy.headphones.core.feature.FeatureValue<EqualizerPreset>()
                .withConfirmed(EqualizerPreset("sony:eq:a2"), ValueSource.READ_BACK, 1),
            equalizerCurve = moe.chenxy.headphones.core.feature.FeatureValue<EqualizerCurve>()
                .withConfirmed(curve, ValueSource.READ_BACK, 1),
        )
        val payload = HeadphoneSnapshotPayload.from(
            HeadphoneSnapshot(
                identity.id,
                1,
                SessionState.Ready(identity.id, 1, TransportKind.CLASSIC_SPP),
                profile,
                state,
                emittedAtMillis = 2,
            ),
            "host-eq",
        )
        val decoded = requireNotNull(
            HeadphoneIpcCodec.decodeSnapshot(HeadphoneIpcCodec.encodeSnapshot(payload)),
        )

        assertEquals(curve, decoded.equalizerCurve?.confirmed?.toDomain())
        assertEquals(curveSpec, decoded.capabilities.single().equalizerCurveSpec?.toDomain())

        val legacyJson = HeadphoneIpcCodec.encodeSnapshot(payload)
            .replace(Regex(",\"equalizerCurve\":\\{.*?\\}(?=,\"operation\")"), "")
        assertTrue(HeadphoneIpcCodec.decodeSnapshot(legacyJson) != null)
    }

    @Test
    fun `detected profile does not expose state before read-only evidence`() {
        val identity = DeviceIdentity(
            DeviceId("device:sony"),
            SonyDriverProvider.VENDOR_ID,
            "11:22:33:44:55:66",
        )
        val profile = DeviceProfile(
            identity,
            SonyDriverProvider.VENDOR_ID,
            "WH-1000XM4",
            "unverified",
            DeviceTopology.HEADBAND,
            TransportKind.CLASSIC_SPP,
            ProtocolDescriptor("Sony Tandem"),
            mapOf(
                FeatureId.BATTERY to FeatureCapability(
                    FeatureId.BATTERY,
                    canRead = true,
                    canWrite = false,
                    evidence = EvidenceLevel.ASSUMED,
                    availableOnTransports = setOf(TransportKind.CLASSIC_SPP),
                ),
            ),
            CompatibilityLevel.DETECTED,
        )
        val snapshot = HeadphoneSnapshot(
            identity.id,
            1,
            SessionState.ProtocolHandshaking(identity.id, 1, TransportKind.CLASSIC_SPP),
            profile,
            HeadphoneState(
                batteries = mapOf(BatteryComponent.SINGLE to BatteryState(99, false)),
                firmware = "unverified",
            ),
            emittedAtMillis = 2,
        )

        val payload = HeadphoneSnapshotPayload.from(snapshot, "host-1")

        assertNull(payload.deviceName)
        assertNull(payload.topology)
        assertNull(payload.firmware)
        assertTrue(payload.batteries.isEmpty())
        assertTrue(payload.features.isEmpty())
        assertTrue(payload.capabilities.isEmpty())
    }
}
