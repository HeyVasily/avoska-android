package app.avoska.player

import android.app.Instrumentation.ActivityMonitor
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationManager
import android.net.ConnectivityManager
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.view.View
import android.view.ViewGroup
import androidx.media3.common.Player
import androidx.media3.ui.PlayerView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.avoska.AvoskaApp
import app.avoska.engine.OpenTarget
import app.avoska.engine.waitUntil
import app.avoska.open.FileOpener
import app.avoska.open.OpenResult
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * The built-in player with a local video and no network. assets/clip.mp4 is two minutes of plain
 * colours and a quiet tone (H.264 and AAC, 2 frames per second), made with MediaCodec and MediaMuxer.
 */
@RunWith(AndroidJUnit4::class)
class PlaybackTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val container = (context.applicationContext as AvoskaApp).container()
    private val power = context.getSystemService(PowerManager::class.java)
    private val keyguard = context.getSystemService(KeyguardManager::class.java)
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val dir = File(context.filesDir, "library/playback-test")
    private val subtitles = File(dir, "Clip.en.srt")
    private val clip = OpenTarget(File(dir, "Clip.mp4"), "Clip.mp4", listOf(subtitles), contentId = "playback-test")
    private var hadNetwork = false

    @Before
    fun setUp() {
        dir.mkdirs()
        instrumentation.context.assets.open("clip.mp4").use { input -> clip.file.outputStream().use(input::copyTo) }
        subtitles.writeText("1\n00:00:00,000 --> 00:02:00,000\nHello from the file\n")
        hadNetwork = connectivity.activeNetwork != null
        shell("cmd connectivity airplane-mode enable")
        waitUntil("the network is off", 30_000) { connectivity.activeNetwork == null }
    }

    @After
    fun cleanUp() {
        shell("input keyevent KEYCODE_WAKEUP")
        shell("wm dismiss-keyguard")
        waitUntil("the screen is on and unlocked", 30_000) { power.isInteractive && !keyguard.isKeyguardLocked }
        activity?.let { instrumentation.runOnMainSync(it::finish) }
        waitUntil("playback ends with the player", 30_000) { sessionState() == null }
        container.settings.setPlayWithScreenOff(true)
        container.playbackPositions.set(clip.contentId!!, 0, null)
        dir.deleteRecursively()
        shell("cmd connectivity airplane-mode disable")
        if (hadNetwork) waitUntil("the network is back", 60_000) { connectivity.activeNetwork != null }
    }

    @Test
    fun aVideoResumesWhereItStoppedAndPlaysOnWithTheScreenOff() {
        open(clip)
        waitUntil("the subtitle file shows", 30_000) { player { it.currentCues.cues.firstOrNull()?.text?.toString() } == "Hello from the file" }
        player { it.seekTo(60_000) }
        waitUntil("the video is at one minute", 30_000) { savedPosition() >= 60_000 }
        // Not a key: Android's note about its first full-screen window would take it.
        instrumentation.runOnMainSync { activity!!.onBackPressedDispatcher.onBackPressed() }
        waitUntil("Back ends playback", 30_000) { sessionState() == null }
        val stopped = savedPosition()

        open(clip)
        val resumed = player { it.currentPosition }
        assertTrue("resumed at $resumed after stopping at $stopped", resumed in stopped..stopped + 15_000)

        turnScreenOff()
        val dark = savedPosition()
        // The service saves the player's own position, so this grows only while the video plays.
        waitUntil("the video plays on in the dark", 60_000) { savedPosition() >= maxOf(dark, stopped) + 10_000 }
        assertTrue("the screen stayed off", !power.isInteractive)
        assertEquals("PLAYING", sessionState())
        val notification = context.getSystemService(NotificationManager::class.java).activeNotifications
            .map { it.notification }.single { it.channelId == PlaybackService.CHANNEL }
        assertTrue("the service runs in the foreground", notification.flags and Notification.FLAG_FOREGROUND_SERVICE != 0)
    }

    @Test
    fun withTheSettingOffTheVideoPausesWithTheScreen() {
        container.settings.setPlayWithScreenOff(false)
        open(clip)
        turnScreenOff()
        waitUntil("the video pauses", 30_000) { sessionState() == "PAUSED" }
    }

    @Test
    fun aVideoPlaysWithoutASubtitleFileThatIsGone() {
        assertTrue(subtitles.delete())
        open(clip)
        waitUntil("the video plays on without it", 30_000) { savedPosition() > 0 }
        assertEquals("PLAYING", sessionState())
    }

    private var activity: PlayerActivity? = null

    /** Opens the video as a tap on its row does, and waits until it plays. */
    private fun open(target: OpenTarget) {
        val monitor = ActivityMonitor(PlayerActivity::class.java.name, null, false)
        instrumentation.addMonitor(monitor)
        try {
            assertEquals(OpenResult.OPENED, FileOpener.open(context, target))
            activity = requireNotNull(monitor.waitForActivityWithTimeout(30_000)) { "the player did not open" } as PlayerActivity
        } finally {
            instrumentation.removeMonitor(monitor)
        }
        waitUntil("the video plays", 30_000) { sessionState() == "PLAYING" }
    }

    /**
     * The playback state of the app's media session as the system sees it; null without a session.
     * Read by the shell: while the test holds the shell's identity itself, Android 16 refuses the app
     * audio focus.
     */
    private fun sessionState(): String? = shell("dumpsys media_session")
        .substringAfter("package=${context.packageName}\n", "").substringBefore("package=")
        .let { Regex("""state=PlaybackState \{state=(\w+)""").find(it)?.groupValues?.get(1) }

    private fun savedPosition() = container.playbackPositions.get(clip.contentId!!)

    /** Reads or controls the player as its screen does. */
    private fun <T> player(action: (Player) -> T): T {
        var result: Result<T>? = null
        instrumentation.runOnMainSync {
            result = runCatching { action(playerView(activity!!.window.decorView)!!.player!!) }
        }
        return result!!.getOrThrow()
    }

    private fun playerView(view: View): PlayerView? = when (view) {
        is PlayerView -> view
        is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { playerView(view.getChildAt(it)) }
        else -> null
    }

    private fun turnScreenOff() {
        shell("input keyevent KEYCODE_SLEEP")
        waitUntil("the screen is off", 30_000) { !power.isInteractive }
    }

    private fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
            .use { it.readBytes().decodeToString() }
}
