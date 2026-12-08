package com.ehoeve.canlens.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which network an upload may use. The GitHub and file fakes live in [UploadTest]. */
class UploadRouteTest {
    private fun net(
        id: Long,
        wifi: Boolean = false,
        cellular: Boolean = false,
        vpn: Boolean = false,
        internet: Boolean = true,
        validated: Boolean = true,
        unmetered: Boolean = false,
        roaming: Boolean = false,
    ) = UploadRoute.Network(id, wifi, cellular, vpn, internet, validated, unmetered, roaming)

    @Test
    fun cellularOnlyProceedsWhenCellularIsAllowed() {
        val cell = net(1, cellular = true)
        val route = UploadRoute.choose(allowCellular = true, networks = listOf(cell), jobNetworkId = 1)
        assertEquals(UploadRoute.Bind.JOB, route.bind)
        assertTrue(route.uploads)
        assertEquals(UploadRoute.ANY_VALIDATED, UploadRoute.jobRequest(true))
        assertFalse(UploadRoute.jobRequest(true).wifiOnly)
        assertFalse(UploadRoute.jobRequest(true).notMetered)
    }

    @Test
    fun wifiIsChosenWhenBothAreAvailable() {
        val cell = net(1, cellular = true)
        val wifi = net(2, wifi = true, unmetered = true)
        val route = UploadRoute.choose(true, listOf(cell, wifi), jobNetworkId = 1)
        assertEquals(UploadRoute.Bind.NETWORK, route.bind)
        assertEquals(2L, route.networkId)
        assertTrue(route.uploads)
    }

    @Test
    fun cellularOnlyDoesNotUploadWhenDisallowed() {
        val cell = net(1, cellular = true)
        val route = UploadRoute.choose(allowCellular = false, networks = listOf(cell), jobNetworkId = 1)
        assertEquals(UploadRoute.Bind.NONE, route.bind)
        assertFalse(route.uploads)
    }

    @Test
    fun cellularUploadsAreOffByDefault() {
        assertFalse(UploadRoute.ALLOW_CELLULAR_DEFAULT)
        assertEquals(UploadRoute.WIFI_ONLY, UploadRoute.jobRequest(UploadRoute.ALLOW_CELLULAR_DEFAULT))
        assertTrue(UploadRoute.WIFI_ONLY.wifiOnly)
        assertTrue(UploadRoute.WIFI_ONLY.notMetered)
        assertFalse(UploadRoute.WIFI_ONLY.validated)
        assertFalse(UploadRoute.WIFI_ONLY.notRoaming)
        assertTrue(UploadRoute.WIFI_ONLY.notVpn)
        assertFalse(UploadRoute.ANY_VALIDATED.notVpn)
        val cell = net(1, cellular = true)
        assertFalse(UploadRoute.choose(UploadRoute.ALLOW_CELLULAR_DEFAULT, listOf(cell), 1).uploads)
        val wifi = net(2, wifi = true, unmetered = true, validated = false)
        assertEquals(UploadRoute.Bind.JOB, UploadRoute.choose(UploadRoute.ALLOW_CELLULAR_DEFAULT, listOf(wifi), 2).bind)
    }

    @Test
    fun roamingCellularIsNotUsed() {
        val cell = net(1, cellular = true, roaming = true)
        assertFalse(UploadRoute.choose(true, listOf(cell), 1).uploads)
    }

    @Test
    fun aMissingJobNetworkDoesNotUpload() {
        val cell = net(1, cellular = true)
        val route = UploadRoute.choose(true, listOf(cell), jobNetworkId = null)
        assertEquals(UploadRoute.Bind.NONE, route.bind)
        assertNull(route.networkId)
    }

    @Test
    fun aVpnIsKeptWhenWifiIsAlsoUp() {
        val vpn = net(7, vpn = true)
        val wifi = net(2, wifi = true, unmetered = true)
        val route = UploadRoute.choose(true, listOf(vpn, wifi), jobNetworkId = 7)
        assertEquals(UploadRoute.Bind.JOB, route.bind)
        assertNull(route.networkId)
    }

    @Test
    fun aVpnIsChosenOverWifiWhenTheJobIsOnCellular() {
        val cell = net(1, cellular = true)
        val vpn = net(7, vpn = true)
        val wifi = net(2, wifi = true, unmetered = true)
        val route = UploadRoute.choose(true, listOf(cell, wifi, vpn), jobNetworkId = 1)
        assertEquals(UploadRoute.Bind.NETWORK, route.bind)
        assertEquals(7L, route.networkId)
    }

    @Test
    fun meteredWifiIsNotPreferredOverCellular() {
        val cell = net(1, cellular = true)
        val hotspot = net(2, wifi = true, unmetered = false)
        val route = UploadRoute.choose(true, listOf(hotspot, cell), jobNetworkId = 1)
        assertEquals(UploadRoute.Bind.JOB, route.bind)
    }

    @Test
    fun unvalidatedWifiIsNotPreferredOverCellular() {
        val cell = net(1, cellular = true)
        val wifi = net(2, wifi = true, unmetered = true, validated = false)
        val route = UploadRoute.choose(true, listOf(wifi, cell), jobNetworkId = 1)
        assertEquals(UploadRoute.Bind.JOB, route.bind)
    }
}
