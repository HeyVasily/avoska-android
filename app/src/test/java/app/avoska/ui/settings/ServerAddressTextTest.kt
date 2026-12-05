package app.avoska.ui.settings

import androidx.compose.ui.text.LinkAnnotation
import app.avoska.engine.PublicServers
import org.junit.Assert.assertEquals
import org.junit.Test

class ServerAddressTextTest {
    private fun links(address: String) = serverAddressText(address).let { text ->
        text.getLinkAnnotations(0, text.length).map { (it.item as LinkAnnotation.Url).url to text.substring(it.start, it.end) }
    }

    @Test
    fun webAddressesOpenInTheBrowserAndTheRestIsPlainText() {
        // Every public discovery server and the relay pool are links over the whole address.
        PublicServers.discovery.forEach { assertEquals(listOf(it to it), links(it)) }
        assertEquals(
            listOf("https://relays.syncthing.net/endpoint" to "dynamic+https://relays.syncthing.net/endpoint"),
            links(PublicServers.relays.single()),
        )
        // STUN and relay addresses stay text (still selectable, not links).
        PublicServers.stun.forEach { assertEquals(emptyList<Pair<String, String>>(), links(it)) }
        assertEquals(emptyList<Pair<String, String>>(), links("relay://relay.example.org:22067"))
        assertEquals("stun.example.org:3478", serverAddressText("stun.example.org:3478").text)
    }
}
