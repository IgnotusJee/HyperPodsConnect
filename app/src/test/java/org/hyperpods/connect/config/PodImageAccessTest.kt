package org.hyperpods.connect.config

import android.app.Application
import android.content.Context
import android.content.pm.ProviderInfo
import android.net.Uri
import android.os.Process
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.hyperpods.connect.utils.PodImageLoader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBinder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
class PodImageAccessTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val prefs get() = context.getSharedPreferences(ConfigManager.PREFS_NAME, Context.MODE_PRIVATE)
    private val uri = Uri.parse("content://${PodImagePrefs.AUTHORITY}/box.img")
    private lateinit var provider: PodImageProvider

    @Before
    fun setup() {
        provider = PodImageProvider().also {
            it.attachInfo(context, ProviderInfo().apply { authority = PodImagePrefs.AUTHORITY })
        }
        val file = File(PodImagePrefs.imageDir(context), "box.img").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        prefs.edit().putString("earphone_prefs_json", """
            [{"address":"device-A","name":"A","boxImagePath":${kotlinx.serialization.json.JsonPrimitive(file.path)}}]
        """.trimIndent()).commit()
    }

    @Test
    fun `both provider entry points authorize the Binder UID before accessing images`() {
        val caller = Process.myUid() + 123
        val pm = shadowOf(context.packageManager)
        ShadowBinder.setCallingUid(caller)
        for (packages in listOf(null, arrayOf("com.android.systemui"), arrayOf("com.android.settings", "third.party"))) {
            if (packages != null) pm.setPackagesForUid(caller, *packages)
            assertThrows(SecurityException::class.java) { provider.openFile(uri, "r") }
            assertThrows(SecurityException::class.java) { provider.getType(uri) }
        }
        pm.setPackagesForUid(caller, "com.milink.service", "com.android.settings")
        provider.openFile(uri, "r").use { assertNotNull(it) }
        assertEquals("image/*", provider.getType(uri))
    }

    @Test
    fun `attributed Settings can read under shared system UID`() {
        assertTrue(isPodImageCallerAllowed(1, 1, null, null))
        assertTrue(isPodImageCallerAllowed(2, 1, setOf("com.android.settings"), "com.android.settings"))
        assertFalse(isPodImageCallerAllowed(2, 1, setOf("com.android.settings"), "com.milink.service"))
        assertFalse(isPodImageCallerAllowed(2, 1, emptySet(), "com.android.settings"))
        val systemPackages = setOf("com.android.settings", "com.android.systemui", "android")
        assertTrue(isPodImageCallerAllowed(1000, 1, systemPackages, "com.android.settings"))
        assertFalse(isPodImageCallerAllowed(1000, 1, systemPackages, "com.android.systemui"))
        assertFalse(isPodImageCallerAllowed(1000, 1, systemPackages, null))
        assertFalse(isPodImageCallerAllowed(12345, 1, setOf("third.party"), "com.android.settings"))
    }

    @Test
    fun `provider rejects write mode and noncanonical paths`() {
        ShadowBinder.setCallingUid(Process.myUid())
        assertThrows(SecurityException::class.java) { provider.openFile(uri, "rw") }
        val root = "content://${PodImagePrefs.AUTHORITY}"
        listOf("$root/box.img/extra", "$root/..%2Fbox.img", "$root/unknown.img").forEach {
            assertNull(provider.openFile(Uri.parse(it), "r"))
        }
    }

    @Test
    fun `blank and unknown devices never inherit the most recent customized artwork`() {
        assertNotNull(PodImagePrefs.find(prefs, "device-A")?.boxImagePath)
        for (address in listOf("", "device-B")) {
            assertNull(PodImagePrefs.find(prefs, address))
            assertNull(PodImageLoader.loadSettingsHeroBitmap(context, prefs, address))
        }
    }

    @Test
    fun `concurrent connection metadata updates preserve both records`() {
        val executor = Executors.newFixedThreadPool(2)
        val start = CountDownLatch(1)
        try {
            val results = listOf("device-B", "device-C").map { address ->
                executor.submit {
                    check(start.await(5, TimeUnit.SECONDS))
                    PodImagePrefs.upsertConnected(prefs, null, address, address)
                }
            }
            start.countDown()
            results.forEach { it.get(5, TimeUnit.SECONDS) }
            assertEquals(setOf("device-A", "device-B", "device-C"), PodImagePrefs.load(prefs).map { it.address }.toSet())
        } finally {
            executor.shutdownNow()
        }
    }
}
