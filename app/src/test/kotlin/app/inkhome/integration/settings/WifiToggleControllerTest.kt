package app.inkhome.integration.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WifiToggleControllerTest {

    private class FakeWifiGateway(
        var state: Boolean?,
        var allowWrite: Boolean = true
    ) : WifiGateway {
        val calls = mutableListOf<Boolean>()
        override fun isWifiEnabled(): Boolean? = state
        override fun setWifiEnabled(enabled: Boolean): Boolean {
            calls += enabled
            if (!allowWrite) return false
            state = enabled
            return true
        }
    }

    @Test
    fun t1_directToggleFlipsOffToOnAndOnToOff() {
        val gw = FakeWifiGateway(state = false, allowWrite = true)
        val observed = mutableListOf<Boolean>()

        assertTrue(toggleWifiGateway(gw) { observed += it })
        assertEquals(true, gw.state)
        assertEquals(listOf(true), gw.calls)
        assertEquals(listOf(true), observed)

        assertTrue(toggleWifiGateway(gw) { observed += it })
        assertEquals(false, gw.state)
        assertEquals(listOf(true, false), gw.calls)
        assertEquals(listOf(true, false), observed)
    }

    @Test
    fun t2_blockedToggleReturnsFalseForPanelFallback() {
        val gw = FakeWifiGateway(state = false, allowWrite = false)
        val observed = mutableListOf<Boolean>()

        assertFalse(toggleWifiGateway(gw) { observed += it })
        assertEquals(false, gw.state)
        assertEquals(listOf(true), gw.calls)
        assertTrue(observed.isEmpty())
    }

    @Test
    fun t3_unknownStateDoesNotCallSetWifiEnabled() {
        val gw = FakeWifiGateway(state = null, allowWrite = true)
        val observed = mutableListOf<Boolean>()

        assertFalse(toggleWifiGateway(gw) { observed += it })
        assertTrue(gw.calls.isEmpty())
        assertTrue(observed.isEmpty())
    }
}
