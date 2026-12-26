package moe.chenxy.headphones.transport.android

import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.util.spi.ToolProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidGattApiContractTest {
    @Test
    fun `Android bridge links the value overloads and API 37 connection settings`() {
        val type = AndroidGattClient::class.java
        val source = checkNotNull(type.protectionDomain?.codeSource)
        val classes = File(source.location.toURI())
        val output = StringWriter()
        val errors = StringWriter()
        val status = ToolProvider.findFirst("javap").orElseThrow()
            .run(PrintWriter(output), PrintWriter(errors), "-c", "-p", "-classpath", classes.absolutePath, type.name)
        assertEquals(errors.toString(), 0, status)

        val calls = output.toString().lineSequence()
            .mapNotNull { it.substringAfter("// Method ", "").takeIf(String::isNotEmpty) }
            .toSet()
        val bluetooth = "android/bluetooth"
        val gattWrites = calls.filter {
            it.startsWith("$bluetooth/BluetoothGatt.writeCharacteristic:") ||
                it.startsWith("$bluetooth/BluetoothGatt.writeDescriptor:")
        }.toSet()
        assertEquals(setOf(
            "$bluetooth/BluetoothGatt.writeCharacteristic:(L$bluetooth/BluetoothGattCharacteristic;[BI)I",
            "$bluetooth/BluetoothGatt.writeDescriptor:(L$bluetooth/BluetoothGattDescriptor;[B)I",
        ), gattWrites)
        assertTrue(calls.none {
            it.startsWith("$bluetooth/BluetoothGattCharacteristic.setValue:") ||
                it.startsWith("$bluetooth/BluetoothGattDescriptor.setValue:")
        })
        assertTrue(
            "$bluetooth/BluetoothDevice.connectGatt:(L$bluetooth/BluetoothGattConnectionSettings;" +
                "Ljava/util/concurrent/Executor;L$bluetooth/BluetoothGattCallback;)L$bluetooth/BluetoothGatt;" in calls,
        )
    }
}
