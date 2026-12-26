package org.hyperpods.connect.ipc

import org.hyperpods.connect.ui.state.acceptFixture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
import moe.chenxy.headphones.core.feature.DeviceReport
import moe.chenxy.headphones.core.feature.DeviceTopology
import moe.chenxy.headphones.core.feature.EvidenceLevel
import moe.chenxy.headphones.core.feature.ExtensionFeatureCapability
import moe.chenxy.headphones.core.feature.ExtensionFeatureId
import moe.chenxy.headphones.core.feature.FeatureCapability
import moe.chenxy.headphones.core.feature.FeatureId
import moe.chenxy.headphones.core.feature.HeadphoneState
import moe.chenxy.headphones.core.feature.HeadphoneStateReducer
import moe.chenxy.headphones.core.feature.NoiseControlMode
import moe.chenxy.headphones.core.feature.ProtocolDescriptor
import moe.chenxy.headphones.core.feature.StateUpdate
import moe.chenxy.headphones.core.feature.ValueSource
import moe.chenxy.headphones.core.operation.FailureReason
import moe.chenxy.headphones.core.operation.FeatureCommand
import moe.chenxy.headphones.core.operation.OperationEvent
import moe.chenxy.headphones.core.operation.OperationPhase
import moe.chenxy.headphones.core.operation.OperationResult
import moe.chenxy.headphones.core.operation.RequestId
import moe.chenxy.headphones.core.session.DisconnectCause
import moe.chenxy.headphones.core.session.SessionState
import moe.chenxy.headphones.core.transport.ByteTransport
import moe.chenxy.headphones.core.transport.TransportFactory
import moe.chenxy.headphones.core.transport.TransportSpec
import moe.chenxy.headphones.core.transport.TransportState
import moe.chenxy.headphones.core.transport.TransportWriteResult
import moe.chenxy.headphones.engine.DriverRegistry
import moe.chenxy.headphones.engine.HeadphoneSessionManager
import moe.chenxy.headphones.engine.HeadphoneSnapshot
import moe.chenxy.headphones.engine.SessionTarget
import org.hyperpods.connect.integration.toPresentationState
import org.hyperpods.connect.ui.state.HeadphoneUiStateStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ThirdVendorIntegrationTest {
    private val vendor = VendorId("acme")
    private val boost = ExtensionFeatureId("acme:custom_eq_boost")
    private val advertised = ExtensionFeatureId("acme:advertised")
    private val spp = TransportKind.CLASSIC_SPP
    private val transport = CountingTransport()
    private val factory = object : TransportFactory {
        override suspend fun create(device: DeviceIdentity, spec: TransportSpec): ByteTransport {
            assertEquals(vendor, device.vendorId)
            return transport
        }
    }
    private val candidate = DeviceCandidate(
        DeviceIdentity(DeviceId("test"), vendorId = null, primaryAddress = "11:22:33:44:55:66"),
        "Acme headset",
        bonded = true,
        availableTransports = setOf(spp),
    )

    @Test
    fun `third vendor traverses engine IPC and UI through only a registry entry`() = runBlocking {
        val provider = AcmeProvider()
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val manager = HeadphoneSessionManager(DriverRegistry(listOf(provider)), scope)
        val store = HeadphoneUiStateStore()
        fun receive(snapshot: HeadphoneSnapshot): HeadphoneSnapshotPayload {
            val payload = HeadphoneSnapshotPayload.from(snapshot, "host-test")
            val decoded = checkNotNull(HeadphoneIpcCodec.decodeSnapshot(HeadphoneIpcCodec.encodeSnapshot(payload)))
            assertTrue(store.acceptFixture(decoded))
            return decoded
        }
        var sequence = 0
        suspend fun dispatch(command: FeatureCommand): OperationResult {
            val target = checkNotNull(store.state.value.commandTarget())
            val encoded = HeadphoneIpcCodec.encodeCommand(IpcCommandPayload.from(command))
            val payload = checkNotNull(HeadphoneIpcCodec.decodeCommand(encoded))
            val envelope = IpcCommandEnvelope("request-${++sequence}", target, 1, payload)
            val snapshot = checkNotNull(manager.snapshot.value)
            assertTrue(IpcCommandValidator.targetsCurrentSession(
                envelope,
                HeadphoneCommandTarget("host-test", snapshot.deviceId.value, snapshot.generationId, vendor.value),
            ))
            return manager.execute(
                SessionTarget(DeviceId(target.deviceId), target.generationId),
                checkNotNull(payload.toFeatureCommand()),
                RequestId(envelope.requestId),
            )
        }
        try {
            assertEquals(1L, manager.autoConnect(candidate, factory))
            val ready = withTimeout(2_000) {
                manager.snapshot.filterNotNull().first { it.connection is SessionState.Ready && it.state.batteries.isNotEmpty() }
            }
            receive(ready)
            val read = store.state.value
            assertTrue(read.connected)
            assertEquals(73, read.batteries.getValue("SINGLE").level)
            assertEquals("OFF", read.feature("NOISE_CONTROL")?.confirmed)
            assertNull(read.feature(boost.value))
            assertEquals("OFF", read.toPresentationState().feature(FeatureId.NOISE_CONTROL).value)
            assertEquals(73, read.toPresentationState().batteries.values.single().level)
            assertEquals("low", read.extensions.getValue(boost.value).confirmed)
            assertEquals("QUERY_RESPONSE", read.extensions.getValue(boost.value).source)
            assertEquals(1L, read.extensions.getValue(boost.value).updatedAtMillis)
            assertEquals(1, read.extensionCapabilities.getValue(boost.value).version)

            val invalid = listOf(
                FeatureCommand.SetExtension(ExtensionFeatureId("acme:unknown"), 1, "high") to FailureReason.NOT_SUPPORTED,
                FeatureCommand.SetExtension(ExtensionFeatureId("foreign:custom_eq_boost"), 1, "high") to FailureReason.NOT_SUPPORTED,
                FeatureCommand.SetExtension(boost, 2, "high") to FailureReason.NOT_SUPPORTED,
                FeatureCommand.SetExtension(advertised, 1, "high") to FailureReason.NOT_WRITABLE,
                FeatureCommand.SetExtension(boost, 1, "invalid") to FailureReason.VALUE_OUT_OF_RANGE,
                FeatureCommand.SetExtension(boost, 1, "driver-denied") to FailureReason.VALUE_OUT_OF_RANGE,
            )
            for ((command, reason) in invalid) {
                assertEquals(reason, dispatch(command).failure)
                assertEquals(0, transport.writes)
                assertEquals(0, provider.session.executions)
            }

            val nc = dispatch(FeatureCommand.SetNoiseControl(NoiseControlMode.NOISE_CANCELLATION))
            assertEquals(OperationPhase.READ_BACK_CONFIRMED, nc.phase)
            receive(withTimeout(2_000) {
                manager.snapshot.filterNotNull().first {
                    it.lastOperation?.requestId == nc.requestId && it.state.noiseControl.confirmed == NoiseControlMode.NOISE_CANCELLATION
                }
            })
            assertEquals("NOISE_CANCELLATION", store.state.value.feature("NOISE_CONTROL")?.confirmed)
            assertEquals(1, transport.writes)

            val ext = dispatch(FeatureCommand.SetExtension(boost, 1, "high"))
            receive(withTimeout(2_000) {
                manager.snapshot.filterNotNull().first {
                    it.lastOperation?.requestId == ext.requestId && it.state.extensions[boost]?.confirmed == "high"
                }
            }).operation!!.let {
                assertEquals(HeadphoneIpcContract.TYPE_SET_EXTENSION, it.operationKind)
                assertEquals(boost.value, it.extensionId)
                assertNull(it.featureId)
            }
            assertEquals("high", store.state.value.extensions.getValue(boost.value).confirmed)
            assertEquals(2, transport.writes)

            val refresh = dispatch(FeatureCommand.RefreshAll)
            assertEquals(OperationPhase.REFRESH_COMPLETED, refresh.phase)
            assertEquals(listOf(emptySet<FeatureId>()), provider.session.refreshes)
            assertEquals(ext.requestId, manager.snapshot.value?.lastOperation?.requestId)
            assertEquals(2, transport.writes)
        } finally {
            manager.close()
            scope.cancel()
        }
    }

    private inner class AcmeProvider : HeadphoneDriverProvider {
        override val vendorId = vendor
        lateinit var session: AcmeSession
        override fun inspect(candidate: DeviceCandidate): DetectionEvidence? =
            if (candidate.displayName != "Acme headset") null
            else DetectionEvidence(vendorId, DetectionConfidence.TRANSPORT_EVIDENCE, listOf("test service"), listOf(spp))

        override suspend fun createSession(context: DriverSessionContext): HeadphoneSession {
            assertEquals(vendorId, context.candidate.identity.vendorId)
            return AcmeSession(context).also { session = it }
        }
    }

    private inner class AcmeSession(private val context: DriverSessionContext) : HeadphoneSession {
        private val device = context.candidate.identity
        override val connection = MutableStateFlow<SessionState>(SessionState.Idle(device.id, 1))
        override val profile = MutableStateFlow<DeviceProfile?>(null)
        override val state = MutableStateFlow(HeadphoneState())
        override val operations = MutableSharedFlow<OperationEvent>(extraBufferCapacity = 4)
        val refreshes = mutableListOf<Set<FeatureId>>()
        var executions = 0
        private lateinit var pipe: ByteTransport

        override suspend fun connect() {
            pipe = context.transportFactory.create(device, TransportSpec.Spp("acme-test-service"))
            pipe.open()
            profile.value = DeviceProfile(
                device, vendor, "Acme", null, DeviceTopology.HEADBAND, spp,
                ProtocolDescriptor("test"),
                features = mapOf(
                    FeatureId.BATTERY to FeatureCapability(FeatureId.BATTERY, true, false, EvidenceLevel.VERIFIED, setOf(spp)),
                    FeatureId.NOISE_CONTROL to FeatureCapability(
                        FeatureId.NOISE_CONTROL, true, true, EvidenceLevel.VERIFIED, setOf(spp),
                        allowedValues = setOf("OFF", "NOISE_CANCELLATION"),
                    ),
                ),
                compatibilityLevel = CompatibilityLevel.CONTROLLED,
                extensions = mapOf(
                    boost to ExtensionFeatureCapability(boost, 1, true, true, EvidenceLevel.VERIFIED, setOf("low", "high", "driver-denied")),
                    advertised to ExtensionFeatureCapability(advertised, 1, true, true, EvidenceLevel.ADVERTISED),
                ),
            )
            report(DeviceReport.Batteries(mapOf(BatteryComponent.SINGLE to BatteryState(73, false))))
            report(DeviceReport.NoiseControl(NoiseControlMode.OFF))
            report(DeviceReport.Extension(boost, "low"))
            connection.value = SessionState.Ready(device.id, 1, spp)
        }

        override suspend fun refresh(featureIds: Set<FeatureId>) {
            refreshes += featureIds
        }

        override fun validateExtensionWrite(command: FeatureCommand.SetExtension): FailureReason? =
            if (command.value == "driver-denied") FailureReason.VALUE_OUT_OF_RANGE else null

        override suspend fun execute(command: FeatureCommand, requestId: RequestId?): OperationResult {
            executions++
            val id = requireNotNull(requestId)
            val report = when (command) {
                is FeatureCommand.SetNoiseControl -> DeviceReport.NoiseControl(command.mode)
                is FeatureCommand.SetExtension -> DeviceReport.Extension(command.id, command.value)
                else -> return OperationResult.failed(id, FailureReason.NOT_SUPPORTED)
            }
            apply(StateUpdate.LocalPending(command, 2))
            assertEquals(TransportWriteResult.Written, pipe.write(byteArrayOf(1)))
            report(report, ValueSource.READ_BACK)
            operations.emit(OperationEvent(id, command, OperationPhase.READ_BACK_CONFIRMED, 3, 1))
            return OperationResult(id, OperationPhase.READ_BACK_CONFIRMED)
        }

        override suspend fun disconnect(cause: DisconnectCause) {
            pipe.close(cause)
            apply(StateUpdate.Disconnected(4))
            connection.value = SessionState.Idle(device.id, 1)
        }

        private fun apply(update: StateUpdate) {
            state.value = HeadphoneStateReducer.reduce(state.value, update)
        }

        private fun report(report: DeviceReport, source: ValueSource = ValueSource.QUERY_RESPONSE) {
            apply(StateUpdate.DeviceReported(report, source, if (source == ValueSource.READ_BACK) 3 else 1))
        }
    }

    private class CountingTransport : ByteTransport {
        override val kind = TransportKind.CLASSIC_SPP
        override val state = MutableStateFlow<TransportState>(TransportState.Closed)
        override val incoming = MutableSharedFlow<ByteArray>()
        override val maxWriteSize = MutableStateFlow(256)
        var writes = 0

        override suspend fun open() {
            state.value = TransportState.Open
        }

        override suspend fun write(bytes: ByteArray): TransportWriteResult {
            assertEquals(TransportState.Open, state.value)
            writes++
            return TransportWriteResult.Written
        }

        override suspend fun close(cause: DisconnectCause) {
            state.value = TransportState.Closed
        }
    }
}
