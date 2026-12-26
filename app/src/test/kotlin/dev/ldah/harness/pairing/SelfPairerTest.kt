package dev.ldah.harness.pairing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ConnectException

/** D64 b: pairing connect-host fallback (loopback first, then the device wlan0 address). */
class SelfPairerTest {

    @Test
    fun connectHostOrderTriesLoopbackFirstThenWlan0() {
        assertEquals(listOf("127.0.0.1"), SelfPairer.connectHostOrder(null))
        assertEquals(listOf("127.0.0.1"), SelfPairer.connectHostOrder(""))
        assertEquals(listOf("127.0.0.1"), SelfPairer.connectHostOrder("127.0.0.1"))
        assertEquals(listOf("127.0.0.1", "10.0.2.16"), SelfPairer.connectHostOrder("10.0.2.16"))
    }

    @Test
    fun refusedLoopbackFallsBackToWlan0AndSucceeds() {
        val tried = ArrayList<String>()
        val check = SelfPairer.connectHosts(38807, listOf("127.0.0.1", "10.0.2.16")) { host, port ->
            tried.add("$host:$port")
            if (host == "127.0.0.1") throw ConnectException("Connection refused")
            ShellCheck("uid=2000(shell) gid=2000(shell)", true)
        }
        assertTrue(check.verified)
        assertEquals(listOf("127.0.0.1:38807", "10.0.2.16:38807"), tried)
    }

    @Test
    fun firstHostSuccessDoesNotTryWlan0() {
        val tried = ArrayList<String>()
        val check = SelfPairer.connectHosts(38807, listOf("127.0.0.1", "10.0.2.16")) { host, port ->
            tried.add("$host:$port")
            ShellCheck("uid=2000(shell)", true)
        }
        assertTrue(check.verified)
        assertEquals(listOf("127.0.0.1:38807"), tried)
    }

    @Test
    fun nonRefusedErrorIsNotRetried() {
        val tried = ArrayList<String>()
        var thrown: Throwable? = null
        try {
            SelfPairer.connectHosts(38807, listOf("127.0.0.1", "10.0.2.16")) { host, port ->
                tried.add("$host:$port")
                throw IllegalStateException("authentication failed")
            }
        } catch (t: Throwable) {
            thrown = t
        }
        assertEquals("authentication failed", thrown?.message)
        assertEquals(listOf("127.0.0.1:38807"), tried)
    }

    @Test
    fun connectionRefusedIsDetectedThroughCauses() {
        assertTrue(SelfPairer.isConnectionRefused(ConnectException("Connection refused")))
        assertTrue(SelfPairer.isConnectionRefused(RuntimeException("wrapped", ConnectException("refused"))))
        assertTrue(SelfPairer.isConnectionRefused(RuntimeException("Connection refused by peer")))
        assertEquals(false, SelfPairer.isConnectionRefused(IllegalStateException("bad code")))
    }
}
