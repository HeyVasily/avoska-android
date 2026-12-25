package app.avoska.ui.files

import app.avoska.R
import app.avoska.engine.Device
import app.avoska.engine.PasswordCheck
import app.avoska.engine.PhoneChange
import app.avoska.engine.SharedFolder
import app.avoska.engine.SyncFailure
import org.junit.Assert.assertEquals
import org.junit.Test

/** The one button of the status sheet for each reason, as in docs/design/flows.md. */
class StatusButtonTest {
    private val pc = Device("PC", "Home PC", connected = true)
    private val movies = SharedFolder("movies", "Movies", 1, listOf(pc.id))
    private val done = mutableListOf<String>()
    private val actions = StatusActions(
        onTurnOffOffline = { done += "turn off offline" },
        onRetryStart = { done += "start" },
        onNetworkServers = { done += "servers" },
        onChangesNetwork = { done += "changes network" },
        onComputers = { done += "computers" },
        onLookAgain = { done += "look" },
        onFolderPassword = { folder, device -> done += "password $folder $device" },
        onResume = { done += "resume" },
        onSync = { done += "sync" },
        onFreeSpace = { done += "free space" },
        onChanges = { done += "changes" },
        onViewLog = { done += "log" },
        onSettings = { done += "settings" },
    )

    @Test
    fun everyReasonHasItsButton() {
        val change = R.string.once_change_setting
        val buttons: Map<SyncReason?, Pair<Int, String>?> = mapOf(
            null to null,
            SyncReason.OfflineMode to (R.string.turn_off to "turn off offline"),
            SyncReason.EngineFailed(serversUnreadable = false) to (R.string.try_again to "start"),
            SyncReason.EngineFailed(serversUnreadable = true) to (R.string.choose_again to "servers"),
            SyncReason.NoNetwork to (R.string.open_settings to "internet settings"),
            SyncReason.WaitingForWifi to (change to "changes network"),
            SyncReason.MeteredWifi to (change to "changes network"),
            SyncReason.Roaming to (change to "changes network"),
            SyncReason.LocalOnly to (change to "changes network"),
            SyncReason.NoComputers to (R.string.add_a_computer to "computers"),
            SyncReason.FolderWithoutComputers to null,
            SyncReason.Connecting to null,
            SyncReason.NotAccepted(pc) to (R.string.show_how to "computers"),
            SyncReason.NotFound(localOnly = false) to (R.string.look_again to "look"),
            SyncReason.NotFound(localOnly = true) to (change to "servers"),
            SyncReason.NotShared(movies, pc) to (R.string.look_again to "look"),
            SyncReason.FolderPaused(movies, pc) to (R.string.look_again to "look"),
            SyncReason.HeldByUser(stopped = false, 1, 1) to (R.string.resume to "resume"),
            SyncReason.HeldByUser(stopped = true, 1, 1) to (R.string.action_download_now to "sync"),
            SyncReason.HeldByUser(stopped = true, 0, 1) to (R.string.send_now to "sync"),
            SyncReason.NoSpace(1, 2, 1) to (R.string.free_up_space to "free space"),
            SyncReason.ChangesFailed(1, PhoneChange("1", movies.id, PhoneChange.Kind.DELETE, from = "a")) to
                (R.string.pending_changes_open to "changes"),
        ) + PasswordCheck.entries.associate { SyncReason.Password(movies, pc, it) to (R.string.password_banner_action to "password movies PC") } +
            SyncFailure.entries.associate {
                SyncReason.Failed(it) to if (it == SyncFailure.OTHER) R.string.view_log to "log" else R.string.try_again to "sync"
            }
        for ((reason, expected) in buttons) {
            done.clear()
            val button = sheetButton(reason, actions) { done += "internet settings" }
            button?.second?.invoke()
            assertEquals("$reason", expected?.let { it.first to listOf(it.second) }, button?.let { it.first to done.toList() })
        }
        val kinds = SyncReason::class.java.permittedSubclasses.toSet()
        assertEquals("a reason without a row here", emptySet<Class<*>>(), kinds - buttons.keys.mapNotNull { it?.javaClass }.toSet())
    }
}
