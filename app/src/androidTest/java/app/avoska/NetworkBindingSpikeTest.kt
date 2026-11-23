package app.avoska

import android.net.ConnectivityManager
import android.net.Network
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.avoska.syncthing.bridge.Bridge
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Spike (docs/research/syncthing-block-download-spike.md, items 8 and 9): Bridge.bindNetwork binds
 * the sockets Go opens, and so Syncthing's, to one Android Network; and how long the engine takes
 * to start. Results are logged with the tag "spike". Runs only with the instrumentation argument
 * spike=1, since it starts Syncthing itself and cannot share a process with AppStartTest.
 */
@RunWith(AndroidJUnit4::class)
class NetworkBindingSpikeTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val cm = context.getSystemService(ConnectivityManager::class.java)

    @Before
    fun spikeOnly() {
        assumeTrue("spike test; run with -e spike 1", InstrumentationRegistry.getArguments().getString("spike") == "1")
    }

    @After
    fun unbind() {
        Bridge.bindNetwork(0)
        cm.bindProcessToNetwork(null)
    }

    /** netId of a Network, as netd puts it into the low 16 bits of a socket's mark. */
    private fun netId(n: Network): Long = n.networkHandle ushr 32

    private fun mark(res: String): Long = res.substringAfter("mark=0x").toLong(16)

    @Test
    fun goSocketsFollowTheBoundNetwork() {
        val net = requireNotNull(cm.activeNetwork) { "no active network" }
        val lp = cm.getLinkProperties(net)!!
        // A non-loopback target on that network that accepts TCP: its DNS server (on the emulator
        // 10.0.2.3, which serves DNS over TCP too).
        val target = "${lp.dnsServers.first().hostAddress}:53"
        val explicit = 0x10000L

        Bridge.bindNetwork(0)
        val unbound = Bridge.spikeDial("tcp", target, 5000)
        Log.i("spike", "unbound tcp: $unbound")
        assertEquals("unbound socket explicitly bound: $unbound", 0L, mark(unbound) and explicit)

        Bridge.bindNetwork(net.networkHandle)
        for (kind in listOf("tcp", "udp", "udp-listen")) {
            val res = Bridge.spikeDial(kind, target, 5000)
            Log.i("spike", "bound to netId ${netId(net)} ($kind): $res")
            assertEquals("$kind not on netId ${netId(net)}: $res", netId(net), mark(res) and 0xffff)
            assertTrue("$kind not explicitly bound: $res", mark(res) and explicit != 0L)
        }

        // A network that does not exist: every new Go socket fails, unbound ones work again.
        // Same handle format (netId in the high 32 bits, a magic value in the low 32), netId 4242.
        val missing = (4242L shl 32) or (net.networkHandle and 0xffffffffL)
        val dnsErr = runCatching { Bridge.bindNetwork(missing) }.exceptionOrNull()
        Log.i("spike", "bindNetwork(missing): ${dnsErr?.message}")
        for (kind in listOf("tcp", "udp-listen")) {
            val res = runCatching { Bridge.spikeDial(kind, target, 5000) }
            Log.i("spike", "bound to a missing network ($kind): $res")
            if (res.isSuccess) fail("$kind succeeded on a missing network: ${res.getOrNull()}")
        }
        Bridge.bindNetwork(0)
        Log.i("spike", "unbound again: ${Bridge.spikeDial("tcp", target, 5000)}")

        // bindProcessToNetwork alone (no Go hook): Go sockets are not marked.
        assertTrue(cm.bindProcessToNetwork(net))
        val processOnly = Bridge.spikeDial("tcp", target, 5000)
        Log.i("spike", "bindProcessToNetwork only: $processOnly")
        assertEquals("Go socket followed bindProcessToNetwork: $processOnly", 0L, mark(processOnly) and explicit)
        cm.bindProcessToNetwork(null)

        // Syncthing started while bound: its REST API on 127.0.0.1 still answers the app.
        Bridge.bindNetwork(net.networkHandle)
        val home = File(context.cacheDir, "spike-bound").apply { deleteRecursively(); mkdirs() }
        Bridge.start(home.absolutePath, false)
        try {
            val conn = URL("http://${Bridge.apiAddress()}/rest/noauth/health").openConnection() as HttpURLConnection
            val code = conn.responseCode
            Log.i("spike", "REST health while bound: $code")
            assertEquals(200, code)
        } finally {
            Bridge.stop()
            home.deleteRecursively()
        }
    }

    @Test
    fun engineStartTime() {
        val home = File(context.cacheDir, "spike-start").apply { deleteRecursively(); mkdirs() }
        // The first call loads libgojni.so (and runs Go's init) unless an earlier test did.
        val l0 = System.nanoTime()
        Bridge.running()
        Log.i("spike", "first bridge call (library load if not loaded yet): ${(System.nanoTime() - l0) / 1_000_000} ms")
        val times = (1..3).map { i ->
            val t0 = System.nanoTime()
            Bridge.start(home.absolutePath, false)
            val ms = (System.nanoTime() - t0) / 1_000_000
            assertTrue(Bridge.running())
            val s0 = System.nanoTime()
            Bridge.stop()
            val stopMs = (System.nanoTime() - s0) / 1_000_000
            Log.i("spike", "start $i (${if (i == 1) "fresh home: keys and config created" else "existing home"}): $ms ms to REST, stop $stopMs ms")
            ms
        }
        Log.i("spike", "engine start times ms: $times")
        home.deleteRecursively()
    }
}
