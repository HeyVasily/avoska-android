package app.avoska.transfer

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.avoska.MainActivity
import app.avoska.R
import app.avoska.engine.DemoData
import app.avoska.engine.DeviceIds
import app.avoska.engine.FolderOffer
import app.avoska.engine.OpenRequests
import app.avoska.engine.PendingDevice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RequestNotificationsTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val saved = context.getSharedPreferences("request-notifications", Context.MODE_PRIVATE)

    @get:Rule(order = 0)
    val notices = object : ExternalResource() {
        override fun before() {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
            after()
            RequestNotifications(context).createChannel()
        }

        override fun after() {
            RequestNotifications(context).clear()
            saved.edit().clear().commit()
        }
    }

    @get:Rule(order = 1)
    val compose = createEmptyComposeRule()

    private val stranger = PendingDevice(DemoData.SCANNED_DEVICE_ID, "Office PC")
    private val photos = FolderOffer("photos", "Photos\nfrom work", DemoData.HOME_PC_ID)
    private val names = mapOf(DemoData.HOME_PC_ID to "Home PC")

    /** Each run ends in a new object: nothing but the saved state and the notification carries over. */
    private fun endRun(vararg devices: PendingDevice, offers: List<FolderOffer> = emptyList(), onScreen: Boolean = false) =
        RequestNotifications(context).update(OpenRequests(devices.toList(), offers, names), onScreen)

    @Test
    fun oneRequestNotifiesOnceAlsoAfterItIsDismissed() {
        endRun(stranger)
        val shown = awaitShown { it.title() == "“Office PC” wants to connect" }
        assertEquals("Its device ID starts with ${DeviceIds.short(stranger.id)}", shown.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertNull("nothing is answered from the notification", shown.actions)
        val posted = postTime()
        endRun(stranger)
        SystemClock.sleep(500)
        assertEquals("posted again", posted, postTime())
        RequestNotifications(context).clear()
        awaitGone()
        endRun(stranger)
        stayGone()
    }

    @Test
    fun severalRequestsShareOneNotificationWhichLosesTheAnsweredOnes() {
        endRun(stranger)
        awaitShown { it.lines() == null }
        endRun(stranger, offers = listOf(photos))
        val both = awaitShown { it.lines()?.size == 2 }
        assertEquals("2 requests from computers", both.title())
        assertEquals(
            listOf("“Office PC” (${DeviceIds.short(stranger.id)}) wants to connect", "Home PC shares “Photos from work”"), both.lines(),
        )
        assertEquals(1, manager.activeNotifications.count { it.notification.channelId == "requests" })
        endRun(offers = listOf(photos))
        awaitShown { it.title() == "Home PC shares “Photos from work”" }
        endRun()
        awaitGone()
    }

    @Test
    fun aRequestThatArrivedOnScreenOrWhileNotificationsWereOffIsToldLater() {
        endRun(stranger, onScreen = true)
        stayGone()
        RequestNotifications(context, allowed = { false }).update(OpenRequests(listOf(stranger)), onScreen = false)
        stayGone()
        endRun(stranger)
        awaitShown { it.title() == "“Office PC” wants to connect" }
    }

    @Test
    fun aTapOpensYourComputersAndOpeningAvoskaClearsTheNotification() {
        endRun(stranger)
        awaitShown { true }
        ActivityScenario.launch<MainActivity>(RequestNotifications.openIntent(context)).use { scenario ->
            awaitGone()
            compose.waitForIdle()
            // Without a computer Your computers is titled Add a device, on this first screen too.
            compose.onNodeWithText(context.getString(R.string.add_a_device)).assertIsDisplayed()
            scenario.onActivity { assertFalse("a tap counts once", RequestNotifications.takeOpen(it.intent)) }
        }
    }

    @Test
    fun aTapCountsOnceAndNotFromTheListOfRecentApps() {
        val tap = RequestNotifications.openIntent(context)
        assertEquals(listOf(true, false), List(2) { RequestNotifications.takeOpen(tap) })
        val recent = RequestNotifications.openIntent(context).addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)
        assertEquals(false, RequestNotifications.takeOpen(recent))
        assertEquals(false, RequestNotifications.takeOpen(Intent(Intent.ACTION_MAIN)))
    }

    private fun Notification.title() = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()
    private fun Notification.lines() = extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)?.map { it.toString() }
    private fun shown() = manager.activeNotifications.firstOrNull { it.notification.channelId == "requests" }
    private fun postTime() = shown()?.postTime

    private fun awaitShown(matches: (Notification) -> Boolean): Notification {
        await { shown()?.notification?.let(matches) == true }
        return checkNotNull(shown()).notification
    }

    private fun awaitGone() = await { shown() == null }

    /** A post reaches the list within moments; the assertion is that none comes. */
    private fun stayGone() {
        SystemClock.sleep(500)
        assertNull(shown())
    }

    private fun await(condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 10_000
        while (!condition()) {
            check(SystemClock.elapsedRealtime() < deadline) { "Timed out; shown: ${shown()?.notification?.extras}" }
            SystemClock.sleep(50)
        }
    }
}
