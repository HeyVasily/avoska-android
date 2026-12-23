package app.avoska.e2e.screens

import androidx.test.uiautomator.uiAutomator
import org.junit.Rule
import org.junit.Test

/** The screens of the first pairing, from the form for a device ID to the computer's files. */
class PairingSteps {
    @get:Rule
    val step = Step()

    @Test
    fun addDevice() = uiAutomator {
        with(step) {
            see("Add device")
            fill(argument("deviceId"))
            pressEnter()
        }
    }

    /** Files opens by itself after the pairing, with a prompt about the computer's other devices. */
    @Test
    fun dismissIntroducer() = uiAutomator {
        with(step) {
            see(argument("file"))
            see("Dismiss").click()
            seeGone("Bring them in")
        }
    }

    @Test
    fun filesListed() = uiAutomator {
        with(step) { argument("names").lines().forEach { see(it) } }
    }

    @Test
    fun openFolderAndReturn() = uiAutomator {
        with(step) {
            see(argument("folder")).click()
            argument("names").lines().forEach { see(it) }
            pressBack()
            see(argument("folder"))
        }
    }
}
