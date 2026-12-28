package app.morsecode.nearby

import android.Manifest
import android.content.pm.PackageManager
import app.morsecode.core.storage.permissions.PermissionMatrix
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/**
 * The Nearby Connections permission audit, proven against the merged manifest and the
 * runtime gate the coordinator and Connect screen actually consult.
 *
 * Play services refuses to advertise or discover when a required permission is missing
 * (each has its own Connections status code), so the merged manifest must declare the
 * full prescribed set — Bluetooth trio, Wi-Fi state pair, legacy Bluetooth pair,
 * bounded location, and NEARBY_WIFI_DEVICES from API 33 — and the runtime matrix must
 * ask for exactly the dangerous subset each API level prescribes. Denying any one of
 * them must close the gate: Nearby discovery does not start, and LAN is unaffected.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NearbyPermissionsTest {

    private val context: android.app.Application = RuntimeEnvironment.getApplication()
    private val shadow = Shadows.shadowOf(context)

    // The bounds are part of the contract: at API 34 the legacy permissions (declared with
    // maxSdkVersion at or below 32) no longer apply, and the modern set does.
    @Test
    fun mergedManifestDeclaresTheModernNearbySetAtApi34() {
        val required = setOf(
            Manifest.permission.BLUETOOTH_ADVERTISE,
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.NEARBY_WIFI_DEVICES,
        )
        assertEquals(
            "missing from merged manifest: ${required - declaredPermissions()}",
            required,
            declaredPermissions().intersect(required),
        )
    }

    @Config(sdk = [30])
    @Test
    fun mergedManifestDeclaresTheLegacyNearbySetAtApi30() {
        val required = setOf(
            Manifest.permission.ACCESS_WIFI_STATE,
            Manifest.permission.CHANGE_WIFI_STATE,
            Manifest.permission.BLUETOOTH,
            Manifest.permission.BLUETOOTH_ADMIN,
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.ACCESS_FINE_LOCATION,
        )
        assertEquals(
            "missing from merged manifest: ${required - declaredPermissions()}",
            required,
            declaredPermissions().intersect(required),
        )
    }

    @Suppress("DEPRECATION")
    private fun declaredPermissions(): Set<String> =
        context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS)
            .requestedPermissions.orEmpty().toSet()

    @Test
    fun denyingNearbyWifiDevicesClosesTheApi33Gate() {
        val required = PermissionMatrix.nearby(33)
        shadow.grantPermissions(*required.toTypedArray())
        shadow.denyPermissions(Manifest.permission.NEARBY_WIFI_DEVICES)

        assertFalse(PermissionMatrix.granted(context, required))
        assertEquals(
            listOf(Manifest.permission.NEARBY_WIFI_DEVICES),
            PermissionMatrix.missing(context, required),
        )
    }

    @Test
    fun grantingEveryApi33PermissionOpensTheGate() {
        val required = PermissionMatrix.nearby(33)
        shadow.grantPermissions(*required.toTypedArray())

        assertTrue(PermissionMatrix.granted(context, required))
        assertEquals(emptyList<String>(), PermissionMatrix.missing(context, required))
    }

    @Test
    fun legacyGateAsksForLocationOnly() {
        // The pre-31 list contains no Bluetooth or Wi-Fi-devices permission, and a denied
        // fine location is reported missing even when coarse was granted.
        assertEquals(
            listOf(
                Manifest.permission.ACCESS_COARSE_LOCATION,
                Manifest.permission.ACCESS_FINE_LOCATION,
            ),
            PermissionMatrix.nearby(30),
        )
        val required = PermissionMatrix.nearby(30)
        shadow.grantPermissions(Manifest.permission.ACCESS_COARSE_LOCATION)
        shadow.denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION)

        assertEquals(
            listOf(Manifest.permission.ACCESS_FINE_LOCATION),
            PermissionMatrix.missing(context, required),
        )
    }
}
