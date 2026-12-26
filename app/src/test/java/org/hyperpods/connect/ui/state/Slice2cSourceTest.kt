package org.hyperpods.connect.ui.state

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Slice2cSourceTest {
    private val source = listOf(File("src"), File("app/src")).first { it.isDirectory }
    private val production = source.resolve("main/java/org/hyperpods/connect")

    @Test
    fun `retired contract has no references in production unit or instrumentation sources`() {
        val retiredName = "Headphone" + "ActionContract"
        source.walkTopDown().filter { it.isFile && it.extension in setOf("kt", "java") }.forEach {
            assertFalse(it.path, it.nameWithoutExtension == retiredName || it.readText().contains(retiredName))
        }
    }

    @Test
    fun `lifecycle uses cached snapshots and keeps target-bound local drafts`() {
        for (path in listOf("ui/MainUI.kt", "PopupActivity.kt", "hook/SettingsHeadsetHook.kt")) {
            val source = production.resolve(path).readText()
            assertTrue(path, source.contains("HeadphoneSnapshotReceiver"))
            for (polling in listOf("FeatureCommand.Refresh", "while (true)", "startPeriodicRefresh", "postDelayed(this")) {
                assertFalse("$path contains $polling", source.contains(polling))
            }
        }
        assertTrue(production.resolve("ui/MainTabs.kt").readText().contains("remember(commandTarget)"))
        assertTrue(production.resolve("ui/MainUI.kt").readText().contains("key(commandTarget)"))
    }
}
