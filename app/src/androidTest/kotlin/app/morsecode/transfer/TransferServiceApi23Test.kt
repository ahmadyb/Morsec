package app.morsecode.transfer

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * The app-side foreground-service and lifecycle contract on the oldest supported API.
 *
 * The engine's wire behaviour is covered end to end in `:transport-lan`'s API 23 suite; what
 * only the app can prove is that its service exists as declared, that asking for it brings a
 * real foreground service up, that it stops itself when no session is connected instead of
 * stranding a stale notification, and that offering files with no paired session enqueues
 * nothing rather than pretending.
 *
 * Test method names are camelCase like every other instrumentation suite in this repo: the
 * backticked sentence names used elsewhere in unit tests broke D8 dexing of this APK.
 */
@HiltAndroidTest
@RunWith(AndroidJUnit4::class)
public class TransferServiceApi23Test {

    @get:Rule public val hiltRule: HiltAndroidRule = HiltAndroidRule(this)

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    internal interface GatewayEntryPoint {
        fun gateway(): LanTransferGateway
    }

    private lateinit var context: Context
    private lateinit var gateway: LanTransferGateway

    @Before
    public fun setUp() {
        hiltRule.inject()
        context = ApplicationProvider.getApplicationContext()
        gateway = EntryPointAccessors.fromApplication(context, GatewayEntryPoint::class.java).gateway()
        // A known floor: no session is connected when the test starts.
        gateway.disconnect()
    }

    @Test
    public fun theTransferServiceIsDeclaredForThePlatform() {
        val info = context.packageManager.getServiceInfo(
            ComponentName(context, TransferService::class.java),
            0,
        )
        assertEquals(TransferService::class.java.name, info.name)
        assertFalse("the service accepts no callers", info.exported)
    }

    @Test
    public fun askingForTheServiceBringsItUpAndItStopsItselfWithNoSession() {
        gateway.ensureServiceRunning()
        awaitServiceRunning(running = true)
        // No session is connected, so the service's own connection watch stops it: a
        // notification must never outlive the session it describes.
        awaitServiceRunning(running = false)
    }

    @Test
    public fun offeringPickedFilesWithNoPairedSessionEnqueuesNothing() {
        val picked = File(context.cacheDir, "picked.bin").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val enqueued = runBlocking { gateway.enqueuePickedUris(listOf(Uri.fromFile(picked))) }
        assertEquals(0, enqueued)
    }

    @Test
    public fun disconnectingWithNoSessionLeavesNothingConnected() {
        gateway.disconnect()
        assertFalse(gateway.engineOpen())
        assertTrue(gateway.connection.value !is LanTransferCoordinator.ConnectionState.Connected)
    }

    private fun awaitServiceRunning(running: Boolean) {
        val component = ComponentName(context, TransferService::class.java)
        val deadline = System.currentTimeMillis() + SERVICE_WAIT_MILLIS
        while (System.currentTimeMillis() < deadline) {
            @Suppress("DEPRECATION")
            val services = (context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager)
                .getRunningServices(50)
            val present = services.any { it.service == component }
            if (present == running) return
            Thread.sleep(POLL_MILLIS)
        }
        if (running) {
            fail("TransferService never appeared among running services")
        } else {
            fail("TransferService never stopped after its session ended")
        }
    }

    private companion object {
        const val SERVICE_WAIT_MILLIS: Long = 20_000L
        const val POLL_MILLIS: Long = 200L
    }
}
