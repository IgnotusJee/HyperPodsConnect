package org.hyperpods.connect.integration

import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.util.spi.ToolProvider
import moe.chenxy.headphones.core.operation.FeatureCommand
import org.hyperpods.connect.BuildConfig
import org.hyperpods.connect.PopupActivity
import org.hyperpods.connect.hook.SettingsHeadsetHook
import org.hyperpods.connect.ipc.HeadphoneSnapshotReceiver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CompiledBoundaryTest {
    @Test
    fun `vendor protocol classes stay behind the driver boundary`() {
        val vendorLinks = dependencies.filter { (_, target) -> target.startsWith(protocolPackage) }
        assertTrue("Expected to inspect real vendor links", vendorLinks.isNotEmpty())
        val leaks = vendorLinks.filter { (caller, target) ->
            !caller.startsWith(driverPackage) ||
                (target.endsWith("DriverProvider") && !caller.belongsTo("${driverPackage}DefaultDriverCatalog"))
        }
        assertTrue("Vendor protocol links outside the driver boundary: $leaks", leaks.isEmpty())
    }

    @Test
    fun `UI and Settings request cached snapshots without direct hardware refresh commands`() {
        val refreshCommands = setOf(FeatureCommand.Refresh::class.java.name, FeatureCommand.RefreshAll::class.java.name)
        val links = dependencies
        for (owner in listOf("$appPackage.ui.MainUIKt", PopupActivity::class.java.name, SettingsHeadsetHook::class.java.name)) {
            val targets = links.filter { (caller, _) -> caller.belongsTo(owner) }.map { it.second }
            assertTrue("$owner must use the snapshot receiver", HeadphoneSnapshotReceiver::class.java.name in targets)
            assertTrue("$owner directly dispatches hardware refresh", targets.none { it in refreshCommands })
        }
    }

    private fun String.belongsTo(owner: String) = this == owner || startsWith(owner + '$')

    private companion object {
        const val appPackage = "org.hyperpods.connect"
        const val driverPackage = "$appPackage.runtime.bluetoothprocess.driver."
        const val protocolPackage = "moe.chenxy.headphones.protocol."

        val dependencies by lazy {
            val source = checkNotNull(BuildConfig::class.java.protectionDomain?.codeSource)
            val classes = File(source.location.toURI())
            val output = StringWriter()
            val errors = StringWriter()
            val jdeps = ToolProvider.findFirst("jdeps").orElseThrow()
            val status = jdeps.run(PrintWriter(output), PrintWriter(errors), "-v", classes.absolutePath)
            assertEquals(errors.toString(), 0, status)
            output.toString().lineSequence()
                .map { it.trim().split(Regex("""\s+"""), limit = 4) }
                .filter { it.size == 4 && it[1] == "->" && it[0].startsWith("$appPackage.") }
                .map { it[0] to it[2] }
                .toList()
        }
    }
}
