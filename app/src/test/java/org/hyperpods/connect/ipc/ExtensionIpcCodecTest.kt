package org.hyperpods.connect.ipc

import kotlinx.serialization.json.Json
import moe.chenxy.headphones.core.device.DeviceId
import moe.chenxy.headphones.core.operation.FeatureCommand
import moe.chenxy.headphones.core.operation.OperationEvent
import moe.chenxy.headphones.core.operation.OperationPhase
import moe.chenxy.headphones.core.operation.RequestId
import moe.chenxy.headphones.core.session.SessionState
import moe.chenxy.headphones.engine.HeadphoneSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class ExtensionIpcCodecTest {
    private val rawJson = Json { encodeDefaults = true }
    private val value = "\u00e9".repeat(128)
    private val id = "acme:custom_eq"
    private val command = IpcCommandPayload(
        HeadphoneIpcContract.TYPE_SET_EXTENSION,
        value = value,
        extensionId = id,
        extensionVersion = 1,
    )
    private val capability = ExtensionCapabilityPayload(1, true, true, "VERIFIED")
    private val state = FeatureValuePayload(value, null, false, "READ_BACK", 7)

    @Test
    fun `valid extension command accepts a full value and invalid command fields fail both ways`() {
        assertEquals(command, HeadphoneIpcCodec.decodeCommand(HeadphoneIpcCodec.encodeCommand(command)))
        for (invalid in listOf(
            command.copy(extensionId = "acme:bad:name"),
            command.copy(extensionId = null),
            command.copy(extensionId = "acme:" + "a".repeat(60)),
            command.copy(extensionVersion = 0),
            command.copy(extensionVersion = null),
            command.copy(value = value + "x"),
            command.copy(value = null),
            command.copy(name = "extraneous"),
            command.copy(type = HeadphoneIpcContract.TYPE_REFRESH_ALL),
        )) {
            assertNull(HeadphoneIpcCodec.decodeCommand(rawJson.encodeToString(IpcCommandPayload.serializer(), invalid)))
            assertThrows(IllegalArgumentException::class.java) { HeadphoneIpcCodec.encodeCommand(invalid) }
        }
    }

    @Test
    fun `snapshot validation rejects malformed or oversized entries on ingress and egress`() {
        val ids = (1..33).map { "acme:feature-$it" }
        val snapshot = snapshot().copy(
            extensions = mapOf(id to state),
            extensionCapabilities = mapOf(id to capability),
        )
        assertEquals(snapshot, HeadphoneIpcCodec.decodeSnapshot(HeadphoneIpcCodec.encodeSnapshot(snapshot)))
        val allowed = (1..32).map { it.toString().padEnd(256, 'a') }
        for (invalid in listOf(
            snapshot.copy(extensions = mapOf("ACME:eq" to state)),
            snapshot.copy(extensionCapabilities = mapOf("acme:" to capability)),
            snapshot.copy(extensionCapabilities = mapOf(id to capability.copy(version = 0))),
            snapshot.copy(extensionCapabilities = mapOf(id to capability.copy(allowedValues = listOf(value + "x")))),
            snapshot.copy(extensionCapabilities = mapOf(id to capability.copy(allowedValues = allowed + "extra"))),
            snapshot.copy(extensions = mapOf(id to state.copy(pending = value + "x"))),
            snapshot.copy(extensions = ids.associateWith { state.copy(confirmed = null) }),
            snapshot.copy(extensionCapabilities = ids.associateWith { capability }),
            snapshot.copy(
                extensionCapabilities = ids.take(2).associateWith {
                    capability.copy(allowedValues = allowed.take(31))
                },
                extensions = ids.take(2).associateWith { state.copy(pending = value) },
            ),
        )) {
            assertNull(HeadphoneIpcCodec.decodeSnapshot(rawJson.encodeToString(HeadphoneSnapshotPayload.serializer(), invalid)))
            assertThrows(IllegalArgumentException::class.java) { HeadphoneIpcCodec.encodeSnapshot(invalid) }
        }
    }

    @Test
    fun `unknown extension source and evidence skip their entries while preserving the snapshot`() {
        val known = snapshot().copy(
            batteries = listOf(BatteryPayload("SINGLE", 65, true)),
            extensions = mapOf(id to state, "acme:unknown_evidence" to state),
            extensionCapabilities = mapOf(id to capability, "acme:unknown_source" to capability),
        )
        val future = known.copy(
            extensions = known.extensions + ("acme:unknown_source" to state.copy(source = "FUTURE_SOURCE")),
            extensionCapabilities = known.extensionCapabilities +
                ("acme:unknown_evidence" to capability.copy(evidence = "FUTURE_EVIDENCE")),
        )
        val encoded = rawJson.encodeToString(HeadphoneSnapshotPayload.serializer(), future)

        assertEquals(known, HeadphoneIpcCodec.decodeSnapshot(encoded))
    }

    @Test
    fun `refresh-all round trip has a distinct kind and no feature or write confirmation`() {
        val snapshot = HeadphoneSnapshotPayload.from(
            snapshot(
                OperationEvent(RequestId("refresh"), FeatureCommand.RefreshAll, OperationPhase.REFRESH_COMPLETED, 1, 1),
            ),
            "host",
        )
        val decoded = HeadphoneIpcCodec.decodeSnapshot(HeadphoneIpcCodec.encodeSnapshot(snapshot))
        val operation = requireNotNull(decoded?.operation)
        assertNull(operation.featureId)
        assertNull(operation.extensionId)
        assertEquals(HeadphoneIpcContract.TYPE_REFRESH_ALL, operation.operationKind)
        assertEquals("REFRESH_COMPLETED", operation.phase)
    }

    private fun snapshot(): HeadphoneSnapshotPayload = HeadphoneSnapshotPayload.from(snapshot(null), "host")

    private fun snapshot(operation: OperationEvent?): HeadphoneSnapshot {
        val id = DeviceId("test")
        return HeadphoneSnapshot(
            deviceId = id, generationId = 1, connection = SessionState.Idle(id, 1),
            lastOperation = operation, emittedAtMillis = 1,
        )
    }
}
