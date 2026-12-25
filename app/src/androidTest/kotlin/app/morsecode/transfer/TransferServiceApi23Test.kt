package app.morsecode.transfer

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import androidx.test.ext.junit.runners.AndroidJUnit4

/**
 * The app-side foreground-service contract on the oldest supported API.
 *
 * The engine's wire behaviour is covered end to end in `:transport-lan`'s API 23 suite; what
 * only the app can prove is that its transfer service exists exactly as declared, that asking
 * for it brings a real service up, and that it stops when nothing is connected instead of
 * stranding a stale notification.
 */
@RunWith(AndroidJUnit4::class)
public class TransferServiceApi23Test {

    private lateinit var context: Context

    @Before
    public fun setUp() {
        context = InstrumentationRegistry.getInstrumentation().targetContext
    }

    @Test
    public fun `the transfer service is declared for the platform`() {
        val info = context.packageManager.getServiceInfo(
            ComponentName(context, TransferService::class.java),
            0,
        )
        assertEquals(TransferService::class.java.name, info.name)
        assertFalse("the service accepts no callers", info.exported)
    }

    @Test
    public fun `the transfer service answers no implicit intent`() {
        val resolved = context.packageManager.queryIntentServices(
            Intent(context, TransferService::class.java),
            0,
        )
        assertTrue(
            "an explicit component resolves; anything wider would mean an intent filter crept in",
            resolved.isEmpty(),
        )
    }

    @Test
    public fun `starting the service brings it up and it stops itself with no session`() {
        context.startService(Intent(context, TransferService::class.java))
        awaitServiceRunning(running = true)
        // No session is connected, so the service's own connection watch stops it: a
        // notification must never outlive the session it describes.
        awaitServiceRunning(running = false)
    }

    @Test
    public fun `stopping the service directly takes it down`() {
        context.startService(Intent(context, TransferService::class.java))
        awaitServiceRunning(running = true)
        assertTrue(context.stopService(Intent(context, TransferService::class.java)))
        awaitServiceRunning(running = false)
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
            fail("TransferService never stopped")
        }
    }

    private companion object {
        const val SERVICE_WAIT_MILLIS: Long = 20_000L
        const val POLL_MILLIS: Long = 200L
    }
}
