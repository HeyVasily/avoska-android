package app.avoska

import app.avoska.transfer.HeldLock

/**
 * Follows what the app shows: tells [playerOnly] whether that is the player alone ([PlayerOnly]), and holds
 * [discoveryLock], which lets Syncthing hear the computers' local announcements, while another screen of
 * the app is on the display. Main thread.
 */
internal class AppOnScreen(private val discoveryLock: () -> HeldLock?, private val playerOnly: (Boolean) -> Unit) {
    private var held: HeldLock? = null
    private var visible = false
    private var player = false

    val screens = PlayerOnly {
        player = it
        listen()
        playerOnly(it)
    }

    fun visible(visible: Boolean) {
        this.visible = visible
        listen()
    }

    private fun listen() {
        held?.release()
        held = if (visible && !player) discoveryLock() else null
    }
}
