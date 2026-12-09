package com.singtun.android.vpn

import com.singtun.android.model.VpnStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SingTunStateStoreTest {

    @Test
    fun startStopReloadGenerationsAndProxyPortLifecycle() {
        val g1 = SingTunStateStore.markStartRequested()
        assertTrue(SingTunStateStore.isStartDesired())
        assertEquals(VpnStatus.CONNECTING, SingTunStateStore.status.value)
        assertNull(SingTunStateStore.localProxyPort.value)

        val g2 = SingTunStateStore.markReloadRequested()
        assertTrue(g2 > g1)
        assertTrue(SingTunStateStore.isStartDesired())

        SingTunStateStore.updateState(
            VpnStatus.CONNECTED,
            null,
            "TestProf",
            localProxyPort = 19001,
            localProxyUsername = "st-u1",
            localProxyPassword = "st-p1"
        )
        assertEquals(VpnStatus.CONNECTED, SingTunStateStore.status.value)
        assertEquals(19001, SingTunStateStore.localProxyPort.value)
        assertEquals(LocalProxyConfig(19001, "st-u1", "st-p1"), SingTunStateStore.localProxyConfig.value)
        assertEquals("TestProf", SingTunStateStore.activeProfileName.value)

        SingTunStateStore.updateState(VpnStatus.ERROR, "Handshake failed", "TestProf")
        assertFalse(SingTunStateStore.isStartDesired())
        assertEquals(VpnStatus.ERROR, SingTunStateStore.status.value)
        assertEquals("Handshake failed", SingTunStateStore.lastError.value)
        assertNull(SingTunStateStore.localProxyPort.value)
        assertNull(SingTunStateStore.localProxyConfig.value)

        val g3 = SingTunStateStore.markStopRequested()
        assertTrue(g3 > g2)
        assertFalse(SingTunStateStore.isStartDesired())
        SingTunStateStore.updateState(VpnStatus.DISCONNECTED, null)
        assertEquals(VpnStatus.DISCONNECTED, SingTunStateStore.status.value)

        // Reload rollback event emits monotonic IDs even when status remains CONNECTED
        SingTunStateStore.notifyReloadRolledBack("Rollback test error")
        val ev1 = SingTunStateStore.reloadFailureEvent.value
        assertEquals("Rollback test error", ev1?.message)
        SingTunStateStore.notifyReloadRolledBack("Rollback test error")
        val ev2 = SingTunStateStore.reloadFailureEvent.value
        assertTrue((ev2?.id ?: 0L) > (ev1?.id ?: 0L))
        SingTunStateStore.consumeReloadFailure(ev2!!.id)
        assertNull(SingTunStateStore.reloadFailureEvent.value)
    }
}
