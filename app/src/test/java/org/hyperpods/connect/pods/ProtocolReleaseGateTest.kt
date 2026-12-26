package org.hyperpods.connect.pods

import kotlinx.coroutines.runBlocking
import org.hyperpods.connect.BuildConfig
import org.hyperpods.connect.ipc.HeadphoneCommandTarget
import org.hyperpods.connect.runtime.bluetoothprocess.BluetoothProcessRuntimeHost
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class ProtocolReleaseGateTest {
    @Test
    fun `compiled protocol flags allow the console only in debug and never dangerous operations`() {
        assertEquals(BuildConfig.BUILD_TYPE == "debug", BuildConfig.ALLOW_RAW_PROTOCOL_CONSOLE)
        assertFalse(BuildConfig.ALLOW_DANGEROUS_PROTOCOL_OPERATIONS)
    }

    @Test
    fun `release host rejects a raw frame before looking up the session`() {
        if (BuildConfig.BUILD_TYPE != "release") return

        // A blank ID would throw if the host reached SessionTarget construction.
        val invalidTarget = HeadphoneCommandTarget("host", "", 1, null)
        val accepted = runBlocking {
            BluetoothProcessRuntimeHost.sendDebugFrame(invalidTarget, byteArrayOf(1)) {
                error("A disabled console must not consult the unlock state")
            }
        }
        assertFalse(accepted)
    }
}
