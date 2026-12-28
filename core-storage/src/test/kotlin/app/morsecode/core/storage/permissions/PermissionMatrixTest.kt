package app.morsecode.core.storage.permissions

import android.Manifest
import org.junit.Assert.assertEquals
import org.junit.Test

public class PermissionMatrixTest {
    @Test
    public fun lanDiscoveryDoesNotRequestRuntimePermissionOnSupportedApiLevels() {
        listOf(23, 28, 30, 31, 32, 33, 34, 36).forEach { sdk ->
            assertEquals("API $sdk", emptyList<String>(), PermissionMatrix.lanDiscovery(sdk))
        }
    }

    @Test
    public fun nearbyRetainsItsSeparatePlatformRuntimeRequirements() {
        // Legacy levels: coarse alone before API 29, coarse+fine from API 29 (the fine
        // declaration's floor), both bounded by their API 32 ceiling.
        assertEquals(listOf(Manifest.permission.ACCESS_COARSE_LOCATION), PermissionMatrix.nearby(23))
        assertEquals(listOf(Manifest.permission.ACCESS_COARSE_LOCATION), PermissionMatrix.nearby(28))
        assertEquals(
            listOf(
                Manifest.permission.ACCESS_COARSE_LOCATION,
                Manifest.permission.ACCESS_FINE_LOCATION,
            ),
            PermissionMatrix.nearby(29),
        )
        assertEquals(
            listOf(
                Manifest.permission.ACCESS_COARSE_LOCATION,
                Manifest.permission.ACCESS_FINE_LOCATION,
            ),
            PermissionMatrix.nearby(30),
        )
        // API 31-32: the Bluetooth trio joins, location still applies.
        val api31to32 = listOf(
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_ADVERTISE,
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.ACCESS_FINE_LOCATION,
        )
        assertEquals(api31to32, PermissionMatrix.nearby(31))
        assertEquals(api31to32, PermissionMatrix.nearby(32))
    }

    @Test
    public fun nearbyWifiDevicesJoinFromApi33AndLocationDropsOut() {
        // API 33+: NEARBY_WIFI_DEVICES replaces the location permissions; the install-time
        // Wi-Fi state permissions are manifest declarations and never runtime requests.
        val api33plus = listOf(
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_ADVERTISE,
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.NEARBY_WIFI_DEVICES,
        )
        assertEquals(api33plus, PermissionMatrix.nearby(33))
        assertEquals(api33plus, PermissionMatrix.nearby(36))
    }
}
