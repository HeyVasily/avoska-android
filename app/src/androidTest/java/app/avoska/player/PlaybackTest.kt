package app.avoska.player

import android.app.Activity
import android.app.ActivityManager
import android.app.Instrumentation.ActivityMonitor
import android.app.Instrumentation.ActivityResult
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.net.ConnectivityManager
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import android.system.Os
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.ComponentActivity
import androidx.core.graphics.Insets
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.media3.ui.PlayerView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.avoska.AvoskaApp
import app.avoska.MainActivity
import app.avoska.R
import app.avoska.engine.FileRef
import app.avoska.engine.OpenTarget
import app.avoska.engine.RestSyncEngine
import app.avoska.engine.waitUntil
import app.avoska.open.FileOpener
import app.avoska.open.OpenResult
import app.avoska.open.ResilienceViewerActivity
import app.avoska.transfer.TransferIntents
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * The built-in player with a local video and no network. The debug app's assets/clip.mp4 is two minutes of
 * plain colours and a quiet tone (H.264 and AAC, 2 frames per second), made with MediaCodec and MediaMuxer.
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
    private val language = context.resources.configuration.locales[0]
    private val foreign = File(dir, if (language.language == "de") "Clip.fr.srt" else "Clip.de.srt")
    /** Named with the three-letter code of the phone's language, as "eng". */
    private val subtitles = File(dir, "Clip.${language.isO3Language}.srt")
    private val clip = OpenTarget(File(dir, "Clip.mp4"), "Clip.mp4", listOf(foreign, subtitles))
    /** The file that [open] opened last, and all of them. */
    private var key = ""
    private val keys = mutableSetOf<String>()
    private var hadNetwork = false
    private var turnedAirplaneModeOn = false

    @Before
    fun setUp() {
        // A screen left off or locked would keep the player from starting.
        turnScreenOn()
        // A run of its own in dev/instrumented-tests.sh.
        if (InstrumentationRegistry.getArguments().getString("notifications") == "denied") {
            assertFalse("notifications are denied", context.getSystemService(NotificationManager::class.java).areNotificationsEnabled())
        }
        dir.mkdirs()
        context.assets.open("clip.mp4").use { input -> clip.file.outputStream().use(input::copyTo) }
        foreign.writeText("1\n00:00:00,000 --> 00:02:00,000\nNot the phone's language\n")
        subtitles.writeText("1\n00:00:00,000 --> 00:02:00,000\nHello from the file\n")
        hadNetwork = connectivity.activeNetwork != null
        if (shell("cmd connectivity airplane-mode").trim() == "disabled") {
            turnedAirplaneModeOn = true
            shell("cmd connectivity airplane-mode enable")
        }
        waitUntil("the network is off", 30_000) { connectivity.activeNetwork == null }
    }

    @After
    fun cleanUp() {
        try {
            turnScreenOn()
            // A closed player leaves the sound playing.
            instrumentation.runOnMainSync {
                activity?.finish()
                container.stopPlayback()
            }
            waitForPlaybackEnd("playback and its notification end with the player")
        } finally {
            container.settings.setPlayWithScreenOff(true)
            keys.forEach { container.playbackPositions.set(it, 0, null) }
            dir.deleteRecursively()
            if (turnedAirplaneModeOn) shell("cmd connectivity airplane-mode disable")
        }
        if (hadNetwork) waitUntil("the network is back", 60_000) { connectivity.activeNetwork != null }
    }

    @Test
    fun aVideoResumesWhereItStoppedAndPlaysOnWithTheScreenOff() {
        open(clip)
        waitUntil("the subtitle file shows", 30_000) { player { it.currentCues.cues.firstOrNull()?.text?.toString() } == "Hello from the file" }
        player { it.seekTo(60_000) }
        waitUntil("the video is at one minute", 30_000) { savedPosition() >= 60_000 }
        close()
        // Where the service's player stopped; the screen's controller only estimates the position.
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
        val notification = playbackNotification()
        assertTrue("the service runs in the foreground", notification.flags and Notification.FLAG_FOREGROUND_SERVICE != 0)

        turnScreenOn()
        waitUntil("the picture is back", 30_000) { showsPicture() }
    }

    @Test
    fun returningToTheVideoSwitchesToAnUpdateFromTheBeginningAndEndsOneThatWasWithdrawn() {
        open(clip)
        player { it.seekTo(60_000) }
        // The seek saves its position at once; the player buffers there before it plays on.
        waitUntil("the video plays at one minute", 30_000) { savedPosition() >= 60_000 && sessionState() == "PLAYING" }
        val update = clip.file.copyTo(File(dir, "update"))
        leaveAndReturn {}
        // The same file plays on: a pause or a switch would not come back to playing by itself.
        waitUntil("the video plays on", 30_000) { sessionState() == "PLAYING" }
        assertTrue("the video kept its position", savedPosition() >= 60_000)

        leaveAndReturn { rename(update, clip.file) }
        // Until the update is loaded, the player drops a seek.
        waitUntil("the update waits at its beginning", 30_000) {
            sessionState() == "PAUSED" && player { it.currentPosition == 0L && it.isCommandAvailable(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM) }
        }
        assertTrue("the old file keeps its position", savedPosition() >= 60_000)

        key = PinnedVideo.open(clip.file)!!.use { it.key }.also(keys::add)
        player { it.seekTo(30_000); it.play() }
        waitUntil("the update plays", 30_000) { sessionState() == "PLAYING" && savedPosition() >= 30_000 }
        // Its file is still there, but the app's engine does not have it any more.
        val withdrawn = Intent().putTarget(clip.copy(ref = FileRef("withdrawn", clip.name)))
        leaveAndReturn({ context.startActivity(PlayerActivity.returnIntent(context, withdrawn.extras!!)) }) {}
        waitUntil("the session is empty", 30_000) { sessionState() == "NONE" }
        assertTrue("the withdrawn video keeps its position", savedPosition() >= 30_000)
        shell("cmd media_session dispatch play")
        // Play has arrived, and there is nothing to play.
        waitUntil("Play ends at once", 30_000) { sessionState() == "STOPPED" }
    }

    @Test
    fun aReplacedFileChangesNeitherTheOpenVideoNorItsPositionAndARenamedOneResumes() {
        // Both exist while the clip does, as a download does, so neither can get its inode.
        val damaged = File(dir, "damaged").apply { writeBytes(ByteArray(clip.file.length().toInt())) }
        val twin = clip.file.copyTo(File(dir, "twin"))
        listOf(clip.file, twin).forEach { assertTrue(it.setLastModified(MODIFIED)) }
        open(clip)
        player { it.seekTo(60_000) }
        waitUntil("the video is at one minute", 30_000) { savedPosition() >= 60_000 }
        rename(damaged, clip.file)
        // The player keeps nothing behind its position, so this reads the file again.
        player { it.seekTo(10_000) }
        waitUntil("the open video plays on", 30_000) { savedPosition() in 15_000L..50_000L }
        assertEquals("PLAYING", sessionState())
        close()

        rename(twin, clip.file)
        open(clip)
        val started = player { it.currentPosition }
        assertTrue("another file of the same size and time started at $started", started < 10_000)
        player { it.seekTo(60_000) }
        waitUntil("the video is at one minute", 30_000) { savedPosition() >= 60_000 }
        close()

        val renamed = File(dir, "Renamed.mp4").also { rename(clip.file, it) }
        open(OpenTarget(renamed, renamed.name))
        val resumed = player { it.currentPosition }
        assertTrue("the renamed video resumed at $resumed", resumed in 60_000L..80_000L)
    }

    @Test
    fun withTheSettingOffTheVideoPausesWithTheScreen() {
        container.settings.setPlayWithScreenOff(false)
        open(clip)
        turnScreenOff()
        waitUntil("the video pauses", 30_000) { sessionState() == "PAUSED" }
    }

    @Test
    fun syncthingStopsForAVideoOpenedOverTheAppAndRunsAgainAfterIt() = inTheApp {
        val engine = container.engine as RestSyncEngine
        waitUntil("Syncthing runs for the app's screen", 60_000) { !engine.noSession.value }
        open(clip)
        waitUntil("Syncthing stops while only the video shows", 60_000) { engine.noSession.value }
        back()
        waitUntil("Syncthing runs again", 60_000) { !engine.noSession.value }
        assertEquals("the sound goes on", "PLAYING", sessionState())
    }

    @Test
    fun aVideoPlaysWithoutASubtitleFileThatIsGone() {
        assertTrue(subtitles.delete())
        open(clip)
        waitUntil("the video plays on without it", 30_000) { savedPosition() > 0 }
        assertEquals("PLAYING", sessionState())
    }

    @Test
    fun tapsAtTheEdgesSeekAndKeepTheVideoPaused() {
        open(clip)
        player { it.pause(); it.seekTo(60_000) }
        waitUntil("the video waits at one minute", 30_000) {
            player { it.playbackState == Player.STATE_READY && !it.playWhenReady && it.currentPosition == 60_000L }
        }
        tapThreeTimes(forward = true)
        waitUntil("a double tap and one more tap seek 15 seconds forward", 30_000) { player { it.currentPosition == 75_000L } }
        tapThreeTimes(forward = false)
        waitUntil("and on the left as far back", 30_000) { player { it.currentPosition == 60_000L } }
        assertTrue("the video stays paused", player { !it.playWhenReady })
    }

    @Test
    fun theSystemBarsShowWithTheControlsAndNoControlIsUnderThem() {
        open(clip)
        player { it.pause() }
        noControlIsUnderTheSystemBars(landscape = false)
        noControlIsUnderTheSystemBars(landscape = true)

        player { it.play() }
        waitUntil("the controls and the system bars hide", 30_000) { controls() == false }
    }

    private fun noControlIsUnderTheSystemBars(landscape: Boolean) {
        // The player handles the rotation itself and stays the same activity.
        instrumentation.runOnMainSync {
            activity!!.requestedOrientation =
                if (landscape) ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE else ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
        waitUntil("the player is turned, landscape: $landscape", 30_000) {
            var turned = false
            instrumentation.runOnMainSync { turned = playerView(activity!!.window.decorView)?.let { it.width > it.height == landscape } == true }
            turned
        }
        // A paused video keeps its controls.
        waitUntil("the controls and the system bars show", 30_000) { controls() == true }
        val outside = mutableListOf<String>()
        instrumentation.runOnMainSync {
            val view = playerView(activity!!.window.decorView)!!
            val root = view.rootView
            val clear = WindowInsetsCompat.toWindowInsetsCompat(root.rootWindowInsets, root)
                .getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val safe = Rect(clear.left, clear.top, root.width - clear.right, root.height - clear.bottom)
            controlViews(view.findViewById(androidx.media3.ui.R.id.exo_controller)).forEach {
                val at = IntArray(2).also(it::getLocationInWindow)
                val bounds = Rect(at[0], at[1], at[0] + it.width, at[1] + it.height)
                if (!safe.contains(bounds)) outside += "${it.resources.getResourceEntryName(it.id)} at $bounds outside $safe"
            }
        }
        assertTrue(outside.joinToString("\n"), outside.isEmpty())
        saveWindow(if (landscape) "player-landscape" else "player-portrait")
    }

    /**
     * The player's window without the video's own surface, for dev/instrumented-tests.sh to collect. Drawn
     * here and not copied from the screen: the API 34 test image does not draw its windows.
     */
    private fun saveWindow(name: String) {
        var picture: Bitmap? = null
        instrumentation.runOnMainSync {
            val view = activity!!.window.decorView
            picture = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also { view.draw(Canvas(it)) }
        }
        File(context.filesDir, "$name.png").outputStream().use { picture!!.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    /** What TalkBack does on the time bar: a swipe up, and its actions menu. */
    @Test
    fun theTimeBarSeeksForAccessibilityServices() {
        open(clip)
        player { it.pause(); it.seekTo(60_000) }
        waitUntil("the video waits at one minute", 30_000) {
            player { it.playbackState == Player.STATE_READY && !it.playWhenReady && it.currentPosition == 60_000L }
        }
        onTimeBar { it.id == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD }
        // A twentieth of the two minutes.
        waitUntil("a swipe seeks forward", 30_000) { player { it.currentPosition in 65_000L..67_000L } }
        val swiped = player { it.currentPosition }
        onTimeBar { it.label?.toString() == text(R.string.player_forward_10) }
        waitUntil("the action seeks 10 seconds forward", 30_000) { player { it.currentPosition == swiped + 10_000 } }
        onTimeBar { it.label?.toString() == text(R.string.player_back_10) }
        waitUntil("and back", 30_000) { player { it.currentPosition == swiped } }
    }

    /** Performs the offered action that [matches]. */
    private fun onTimeBar(matches: (AccessibilityNodeInfo.AccessibilityAction) -> Boolean) {
        var done: Boolean? = null
        instrumentation.runOnMainSync {
            val timeBar = playerView(activity!!.window.decorView)?.findViewById<View>(androidx.media3.ui.R.id.exo_progress)
            val action = timeBar?.createAccessibilityNodeInfo()?.actionList?.firstOrNull(matches)
            done = action?.let { timeBar.performAccessibilityAction(it.id, null) }
        }
        assertEquals("the time bar offers the action and takes it", true, done)
    }

    /**
     * True while the controls and the system bars show, false while all are hidden, null in between. Only
     * the bars the device has count: the API 34 test image runs without System UI and has none.
     */
    private fun controls(): Boolean? {
        var shown: Boolean? = null
        instrumentation.runOnMainSync {
            val view = playerView(activity!!.window.decorView)!!
            val insets = WindowInsetsCompat.toWindowInsetsCompat(view.rootWindowInsets, view)
            val bars = listOf(WindowInsetsCompat.Type.statusBars(), WindowInsetsCompat.Type.navigationBars())
                .filter { insets.getInsetsIgnoringVisibility(it) != Insets.NONE }
            shown = (listOf(view.isControllerFullyVisible) + bars.map(insets::isVisible)).distinct().singleOrNull()
        }
        return shown
    }

    /** The buttons and the time bar that show. */
    private fun controlViews(view: View): List<View> = when {
        !view.isShown -> emptyList()
        view is ViewGroup -> (0 until view.childCount).flatMap { controlViews(view.getChildAt(it)) }
        view.isClickable || view.isFocusable -> listOf(view)
        else -> emptyList()
    }

    private var activity: PlayerActivity? = null

    @Test
    fun aPausedVideoIsBackAtOnceAndPlayingInTheBackgroundDecodesOnlyTheSound() {
        open(clip)
        // Android 14's decoder can drop a frame it reserved before the surface switch at start; the next one draws.
        waitUntil("the video shows its picture", 30_000) { showsPicture() }
        player { it.pause() }
        waitUntil("the paused video shows its picture", 30_000) { sessionState() == "PAUSED" && showsPicture() }
        leaveAndReturn {}
        var kept = false
        instrumentation.runOnMainSync {
            val view = playerView(activity!!.window.decorView)
            kept = view?.player != null && view.findViewById<View>(androidx.media3.ui.R.id.exo_shutter).visibility != View.VISIBLE
        }
        assertTrue("the view kept its player and the picture is not covered", kept)

        leaveAndReturn {
            shell("cmd media_session dispatch play")
            waitUntil("only the sound plays", 30_000) {
                sessionState() == "PLAYING" && player { !it.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO) }
            }
        }
        waitUntil("the picture is back", 30_000) { showsPicture() }
    }

    /**
     * A video opened while the closed player's service is still ending plays in the foreground. A
     * controller of the test keeps that service bound, as a player opened at once can find it.
     */
    @Test
    fun aVideoOpenedBeforeTheClosedPlayersServiceEndsPlaysWithItsNotification() {
        open(clip)
        val token = SessionToken(context, ComponentName(context, PlaybackService::class.java))
        val controller = MediaController.Builder(context, token).buildAsync().get(30, TimeUnit.SECONDS)
        try {
            player { it.pause() }
            back()
            open(clip)
            waitUntil("the reopened video plays in the foreground", 30_000) {
                notifications().any {
                    it.notification.channelId == PlaybackService.CHANNEL && it.notification.flags and Notification.FLAG_FOREGROUND_SERVICE != 0
                }
            }
        } finally {
            instrumentation.runOnMainSync(controller::release)
        }
    }

    @Test
    fun swipingTheAppAwayEndsPlaybackAndItsNotification() {
        val tasks = context.getSystemService(ActivityManager::class.java)
        listOf(true, false).forEach { playing ->
            open(clip)
            if (!playing) player { it.pause() }
            // Away, as the app is when the user swipes it from the recent apps.
            val player = activity!!
            instrumentation.runOnMainSync { player.startActivity(Intent(player, ComponentActivity::class.java)) }
            waitUntil("the player is covered", 30_000) { player.lifecycle.currentState == Lifecycle.State.CREATED }
            tasks.appTasks.forEach { it.finishAndRemoveTask() }
            waitForPlaybackEnd("playback and its notification end, playing: $playing")
        }
    }

    @Test
    fun aVideoPlaysOnAfterBackAndTheAppsBarControlsIt() = inTheApp {
        open(clip)
        player { it.seekTo(60_000) }
        waitUntil("the video plays at one minute", 30_000) { savedPosition() >= 60_000 && sessionState() == "PLAYING" }
        back()
        val left = savedPosition()
        waitUntil("only the sound plays on", 30_000) {
            sessionState() == "PLAYING" && savedPosition() > left && session { !it.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO) }
        }
        tap(text(R.string.playback_bar_pause))
        waitUntil("the bar pauses the video", 30_000) { sessionState() == "PAUSED" }
        tap(text(R.string.playback_bar_play))
        waitUntil("the bar plays the video", 30_000) { sessionState() == "PLAYING" }
        // As the notification and a headset do.
        shell("cmd media_session dispatch pause")
        waitUntil("the bar stays with the paused video", 30_000) { sessionState() == "PAUSED" && node(text(R.string.playback_bar_play)) != null }

        val paused = savedPosition()
        opened { tap(clip.name) }
        waitUntil("the player shows the video paused where it was", 30_000) {
            player { it.playbackState == Player.STATE_READY && !it.playWhenReady && abs(it.currentPosition - paused) < 1_000 }
        }
        // The screen has its player a moment before the service knows of the screen.
        waitUntil("no bar while the player is open", 30_000) { container.backgroundVideo.value == null }
        player { it.play() }
        waitUntil("the picture is back", 30_000) { sessionState() == "PLAYING" && showsPicture() }

        back()
        tap(text(R.string.playback_bar_stop))
        waitForPlaybackEnd("the bar's cross ends playback and its notification")
        waitUntil("the bar is gone", 30_000) {
            instrumentation.uiAutomation.rootInActiveWindow?.packageName == context.packageName && node(clip.name) == null
        }
        assertTrue("the position is kept", savedPosition() >= paused)
    }

    @Test
    fun theNotificationReturnsToAVideoThatPlaysOnAfterBack() = inTheApp {
        open(clip)
        player { it.seekTo(60_000) }
        waitUntil("the video is at one minute", 30_000) { savedPosition() >= 60_000 && sessionState() == "PLAYING" }
        back()
        waitUntil("the notification stays", 30_000) { notifications().any { it.notification.channelId == PlaybackService.CHANNEL } }
        opened { playbackNotification().contentIntent.send() }
        waitUntil("the player shows the video", 30_000) { sessionState() == "PLAYING" && showsPicture() }
        assertTrue("it plays on where it was", player { it.currentPosition } >= 60_000)
        waitUntil("no bar while the player is open", 30_000) { container.backgroundVideo.value == null }
    }

    @Test
    fun backWhileTheVideoIsFirstReadLeavesItsSoundPlaying() = inTheApp {
        leaveWhileReading(clip)
        waitUntil("the sound plays", 30_000) { sessionState() == "PLAYING" && savedPosition() > 60_000 }
        tap(text(R.string.playback_bar_stop))
        waitForPlaybackEnd("the bar's cross ends playback and its notification")
    }

    @Test
    fun aVideoThatTurnsOutSilentAfterBackEndsWhereItWas() = inTheApp {
        makeClipSilent()
        leaveWhileReading(clip)
        waitForPlaybackEnd("playback and its notification end once the file is read")
        assertNull(container.backgroundVideo.value)
        // Not at the video's end, which would drop the position.
        assertTrue("the position is kept, not ${savedPosition()}", savedPosition() in 60_000L..70_000L)
    }

    /**
     * Opens the video at one minute and closes the player in one task of the main thread, as Back does
     * during the first buffering: Media3 tells the service what the file holds in a later task.
     */
    private fun leaveWhileReading(target: OpenTarget) {
        key = PinnedVideo.open(target.file)!!.use { it.key }.also(keys::add)
        container.playbackPositions.set(key, 60_000, null)
        // Starts the service, as the player screen does.
        val controller = MediaController.Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java)))
            .buildAsync().get(30, TimeUnit.SECONDS)
        val left = CompletableFuture<BackgroundVideo?>()
        CoroutineScope(Dispatchers.Main).launch {
            try {
                assertTrue("the video opens", container.openVideo(target, language))
                container.playOrPause()
                container.leavePlayer()
                left.complete(container.backgroundVideo.value)
            } catch (e: Throwable) {
                left.completeExceptionally(e)
            } finally {
                controller.release()
            }
        }
        assertEquals("the video goes on until its sound is known", true, left.get(30, TimeUnit.SECONDS)?.playing)
    }

    /** The player offers Open with for a video whose sound the phone cannot decode. */
    @Test
    fun openWithEndsPlaybackAsTheOtherAppTakesOver() {
        makeClipSilent()
        open(clip)
        player { it.seekTo(60_000) }
        waitUntil("the video plays at one minute", 30_000) { savedPosition() >= 60_000 && sessionState() == "PLAYING" }
        val stub = File(context.filesDir, "debug-resilience-viewer")
        assertTrue(stub.createNewFile())
        // The system's chooser does not open: its buttons differ between devices.
        val chooser = CompletableFuture<Intent>()
        val monitor = object : ActivityMonitor() {
            override fun onStartActivity(intent: Intent): ActivityResult? {
                if (intent.action != Intent.ACTION_CHOOSER) return null
                chooser.complete(intent)
                return ActivityResult(Activity.RESULT_OK, null)
            }
        }
        instrumentation.addMonitor(monitor)
        try {
            tap(text(R.string.action_open_with))
            val chosen = chooser.get(30, TimeUnit.SECONDS).getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
            assertEquals(ComponentName(instrumentation.context, ResilienceViewerActivity::class.java), chosen?.component)
        } finally {
            instrumentation.removeMonitor(monitor)
            assertTrue(stub.delete())
        }
        waitForPlaybackEnd("playback and its notification end with the player")
        assertNull(container.backgroundVideo.value)
        waitUntil("the player is closed", 30_000) { activity!!.lifecycle.currentState == Lifecycle.State.DESTROYED }
        assertTrue("the position is kept", savedPosition() >= 60_000)
    }

    /** Marks the clip's sound as DTS, which Android has no decoder for; the picture stays. */
    private fun makeClipSilent() {
        val bytes = clip.file.readBytes()
        val esds = String(bytes, Charsets.ISO_8859_1).indexOf("esds")
        // MPEG-4's object type of the sound: AAC becomes DTS.
        assertEquals(0x40.toByte(), bytes[esds + 15])
        bytes[esds + 15] = 0xA9.toByte()
        clip.file.writeBytes(bytes)
    }

    @Test
    fun aVideoThatEndsWithoutItsPlayerEndsPlayback() {
        open(clip)
        back()
        assertTrue("the video plays on", container.backgroundVideo.value?.playing == true)
        session { it.seekTo(it.duration - 3_000) }
        waitForPlaybackEnd("playback and its notification end with the video")
        assertNull(container.backgroundVideo.value)
        assertEquals("the video starts from the beginning next time", 0, savedPosition())
    }

    @Test
    fun anotherVideoReplacesTheOneThatPlaysAndARemovedOnePlaysOnUntilItIsOpened() = inTheApp {
        open(clip)
        player { it.seekTo(60_000) }
        waitUntil("the video is at one minute", 30_000) { savedPosition() >= 60_000 }
        back()
        val first = key
        val other = File(dir, "Other.mp4").also { clip.file.copyTo(it) }
        open(OpenTarget(other, other.name))
        waitUntil("the other video plays", 30_000) { sessionState() == "PLAYING" && player { it.currentMediaItem?.mediaId == key } }
        assertTrue("the first video keeps its position", container.playbackPositions.get(first) >= 60_000)

        back()
        assertTrue("an open video can be deleted", other.delete())
        // The player keeps nothing behind its position, so this reads the file again.
        session { it.seekTo(50_000) }
        waitUntil("the deleted video is read", 30_000) { savedPosition() >= 50_000 }
        session { it.seekTo(10_000) }
        waitUntil("the deleted video plays on", 30_000) { savedPosition() in 15_000L..45_000L && sessionState() == "PLAYING" }
        opened { tap(other.name) }
        waitUntil("the session is empty", 30_000) { sessionState() == "NONE" }
        assertNull(container.backgroundVideo.value)
        back()
        waitForPlaybackEnd("Back from the missing video ends playback and its notification")
    }

    @Test
    fun aPlayerClosedFromTheBackgroundLeavesTheSoundPlaying() = inTheApp {
        open(clip)
        val player = activity!!
        instrumentation.runOnMainSync { player.startActivity(Intent(player, ComponentActivity::class.java)) }
        waitUntil("the player is covered", 30_000) { player.lifecycle.currentState == Lifecycle.State.CREATED }
        // As a sync notification opens Files.
        context.startActivity(TransferIntents.activityIntent(context, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        // The lifecycle says destroyed before the player's own onDestroy has run.
        waitUntil("the closed player leaves the video to the bar", 30_000) {
            player.lifecycle.currentState == Lifecycle.State.DESTROYED && container.backgroundVideo.value?.playing == true
        }
        assertEquals("PLAYING", sessionState())
        tap(text(R.string.playback_bar_stop))
        waitForPlaybackEnd("the bar's cross ends playback and its notification")
    }

    @Test
    fun withThePlayerClosedTheScreenSettingAndSwipingTheAppAwayWorkAsBefore() = inTheApp {
        container.settings.setPlayWithScreenOff(false)
        open(clip)
        back()
        turnScreenOff()
        waitUntil("the video pauses", 30_000) { sessionState() == "PAUSED" && container.backgroundVideo.value?.playing == false }
        turnScreenOn()
        tap(text(R.string.playback_bar_play))
        waitUntil("the bar plays the video", 30_000) { sessionState() == "PLAYING" }
        context.getSystemService(ActivityManager::class.java).appTasks.forEach { it.finishAndRemoveTask() }
        waitForPlaybackEnd("playback and its notification end with the app")
        assertNull(container.backgroundVideo.value)
    }

    /**
     * With the app's own screens under the player. Started with a notification's intent: ActivityScenario
     * loses an activity that later gets one unlike its first.
     */
    private fun inTheApp(test: () -> Unit) =
        ActivityScenario.launch<MainActivity>(TransferIntents.activityIntent(context, null)).use { test() }

    private fun text(id: Int) = context.getString(id)

    /** What an accessibility service finds under [label] in the window in front. */
    private fun node(label: String): AccessibilityNodeInfo? {
        fun find(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? = when {
            node == null -> null
            node.text?.toString() == label || node.contentDescription?.toString() == label -> node
            else -> (0 until node.childCount).firstNotNullOfOrNull { find(node.getChild(it)) }
        }
        instrumentation.uiAutomation.clearCache()
        return find(instrumentation.uiAutomation.rootInActiveWindow)
    }

    private fun tap(label: String) = waitUntil("$label takes a tap", 30_000) {
        generateSequence(node(label)) { it.parent }.firstOrNull { it.isClickable }?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
    }

    /** Reads or controls the video through a controller of the test, as the player screen is closed. */
    private fun <T> session(action: (Player) -> T): T {
        val controller = MediaController.Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java)))
            .buildAsync().get(30, TimeUnit.SECONDS)
        var result: Result<T>? = null
        instrumentation.runOnMainSync {
            result = runCatching { action(controller) }
            controller.release()
        }
        return result!!.getOrThrow()
    }

    /**
     * Waits until the session and its notification have stayed gone for [PLAYBACK_END_SETTLE_MILLIS], so
     * a leak fails the test that caused it: a late post can land just after the service removed its
     * notification.
     */
    private fun waitForPlaybackEnd(what: String) {
        var cleanSince: Long? = null
        try {
            waitUntil("$what, for $PLAYBACK_END_SETTLE_MILLIS ms", 30_000) {
                val clean = sessionState() == null && notifications().none { it.notification.channelId == PlaybackService.CHANNEL }
                val now = SystemClock.uptimeMillis()
                cleanSince = if (clean) cleanSince ?: now else null
                cleanSince?.let { now - it >= PLAYBACK_END_SETTLE_MILLIS } ?: false
            }
        } catch (e: AssertionError) {
            val left = notifications().filter { it.notification.channelId == PlaybackService.CHANNEL }.joinToString {
                "ID ${it.id} posted at ${it.postTime} flags 0x${Integer.toHexString(it.notification.flags)}"
            }
            throw AssertionError(
                "${e.message}\nsession: ${sessionState()}\nnotifications: ${left.ifEmpty { "none" }}, now ${System.currentTimeMillis()}",
                e,
            )
        }
    }

    /** Opens the video as a tap on its row does, and waits until it plays. */
    private fun open(target: OpenTarget) {
        key = PinnedVideo.open(target.file)!!.use { it.key }.also(keys::add)
        opened { assertEquals(OpenResult.OPENED, FileOpener.open(context, target)) }
        try {
            waitUntil("the video plays", 30_000) { sessionState() == "PLAYING" }
        } catch (e: AssertionError) {
            val session = shell("dumpsys media_session").substringAfter("package=${context.packageName}\n", "").substringBefore("package=")
            val focus = shell("dumpsys audio").substringAfter("Audio Focus stack entries", "").take(2_000)
            throw AssertionError(
                "${e.message}\nplayer: ${activity?.lifecycle?.currentState}\nsession: ${session.take(3_000)}\naudio focus: $focus",
                e,
            )
        }
    }

    /** The player screen that [action] opens. */
    private fun opened(action: () -> Unit) {
        val monitor = ActivityMonitor(PlayerActivity::class.java.name, null, false)
        instrumentation.addMonitor(monitor)
        try {
            action()
            activity = requireNotNull(monitor.waitForActivityWithTimeout(30_000)) { "the player did not open" } as PlayerActivity
        } finally {
            instrumentation.removeMonitor(monitor)
        }
    }

    /** Closes the player on its paused video, which ends playback. */
    private fun close() {
        player { it.pause() }
        back()
        waitForPlaybackEnd("Back ends playback and its notification")
        assertNull(container.backgroundVideo.value)
    }

    private fun back() {
        val player = activity!!
        // Not a key: Android's note about its first full-screen window would take it.
        instrumentation.runOnMainSync { player.onBackPressedDispatcher.onBackPressed() }
        waitUntil("the closed player is gone", 30_000) { player.lifecycle.currentState == Lifecycle.State.DESTROYED }
    }

    /** Covers the player, like the browser that Get VLC opens in its task, and comes back, as a rule through the notification. */
    private fun leaveAndReturn(back: () -> Unit = { playbackNotification().contentIntent.send() }, meanwhile: () -> Unit) {
        val player = activity!!
        instrumentation.runOnMainSync { player.startActivity(Intent(player, ComponentActivity::class.java)) }
        waitUntil("the player is covered", 30_000) { player.lifecycle.currentState == Lifecycle.State.CREATED }
        meanwhile()
        back()
        waitUntil("the player is back", 30_000) { player.lifecycle.currentState == Lifecycle.State.RESUMED }
    }

    /** As a download publishes a file: what was at [to] is replaced at once. */
    private fun rename(from: File, to: File) = Os.rename(from.path, to.path)

    /**
     * The playback state of the app's media session as the system sees it; null without a session.
     * Read by the shell: while the test holds the shell's identity itself, Android 16 refuses the app
     * audio focus.
     */
    private fun sessionState(): String? = shell("dumpsys media_session")
        .substringAfter("package=${context.packageName}\n", "").substringBefore("package=")
        .let { Regex("""state=PlaybackState \{state=(\w+)""").find(it)?.groupValues?.get(1) }

    private fun savedPosition() = container.playbackPositions.get(key)

    /** Reads or controls the player as its screen does. */
    private fun <T> player(action: (Player) -> T): T {
        var result: Result<T>? = null
        // On start the screen connects to the playback service again; until then its view has no player.
        waitUntil("the screen has its player", 30_000) {
            instrumentation.runOnMainSync {
                result = playerView(activity!!.window.decorView)?.player?.let { runCatching { action(it) } }
            }
            result != null
        }
        return result!!.getOrThrow()
    }

    /**
     * A double tap and one more tap on the right or left third of the video, sent to the player's
     * view in one task of the main thread. A second tap counts only while the first one's toggle of
     * the controls still waits on the main thread, so touches injected through the screen would race
     * it and decide by how fast they arrive. Here nothing runs between the taps, whose times are
     * 150 ms apart.
     */
    private fun tapThreeTimes(forward: Boolean) = instrumentation.runOnMainSync {
        val view = playerView(activity!!.window.decorView)!!
        // Clear of the controls, which show while the video is paused.
        val x = view.width * (if (forward) 5 else 1) / 6f
        val y = view.height / 3f
        val start = SystemClock.uptimeMillis()
        repeat(3) { tap ->
            val down = start + tap * 150L
            listOf(MotionEvent.ACTION_DOWN to down, MotionEvent.ACTION_UP to down + 50).forEach { (action, time) ->
                val event = MotionEvent.obtain(down, time, action, x, y, 0)
                try {
                    view.dispatchTouchEvent(event)
                } finally {
                    event.recycle()
                }
            }
        }
    }

    private fun playerView(view: View): PlayerView? = when (view) {
        is PlayerView -> view
        is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { playerView(view.getChildAt(it)) }
        else -> null
    }

    /** The open video's: Android removes the notification of a closed player only some time later. */
    private fun playbackNotification(): Notification = notifications()
        .filter { it.notification.channelId == PlaybackService.CHANNEL }.maxBy { it.postTime }.notification

    private fun notifications() = context.getSystemService(NotificationManager::class.java).activeNotifications

    /** The video's own surface has a frame: every colour of the clip is brighter than an empty surface. */
    private fun showsPicture(): Boolean {
        val pixel = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        val copied = CompletableFuture<Int>()
        // The main thread attaches and removes the surface, so only there it cannot go before the request.
        instrumentation.runOnMainSync {
            val surface = playerView(activity!!.window.decorView)?.videoSurfaceView as? SurfaceView
            if (surface?.holder?.surface?.isValid == true) {
                PixelCopy.request(surface, pixel, copied::complete, Handler(Looper.getMainLooper()))
            } else {
                copied.complete(PixelCopy.ERROR_SOURCE_NO_DATA)
            }
        }
        if (copied.get(10, TimeUnit.SECONDS) != PixelCopy.SUCCESS) return false
        return pixel.getPixel(0, 0).let { maxOf(Color.red(it), Color.green(it), Color.blue(it)) } > 40
    }

    private fun turnScreenOn() {
        shell("input keyevent KEYCODE_WAKEUP")
        shell("wm dismiss-keyguard")
        waitUntil("the screen is on and unlocked", 30_000) { power.isInteractive && !keyguard.isKeyguardLocked }
    }

    private fun turnScreenOff() {
        shell("input keyevent KEYCODE_SLEEP")
        waitUntil("the screen is off", 30_000) { !power.isInteractive }
    }

    private fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
            .use { it.readBytes().decodeToString() }

    private companion object {
        const val MODIFIED = 1_790_000_000_123L
        const val PLAYBACK_END_SETTLE_MILLIS = 2_000L
    }
}
