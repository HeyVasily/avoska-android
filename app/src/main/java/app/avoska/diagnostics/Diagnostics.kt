package app.avoska.diagnostics

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.os.Build
import android.os.Process
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import app.avoska.BuildConfig
import app.avoska.Preferences
import app.avoska.R
import app.avoska.engine.EngineStatus
import app.avoska.engine.GoCrashLog
import app.avoska.engine.SyncEngine
import app.avoska.ui.pairing.peerState
import java.io.File
import java.io.IOException
import java.time.Duration
import java.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A separate provider keeps the diagnostics grant independent of the media library. */
class DiagnosticsProvider : FileProvider()

internal class DiagnosticsReport(val text: String)

internal object Diagnostics {
    const val EMAIL = "avoska@heyvasily.com"
    private const val MIME = "text/plain"
    private val logWindow = Duration.ofHours(6)

    suspend fun collect(
        context: Context,
        engine: SyncEngine,
        status: EngineStatus,
        prefs: Preferences,
        stack: String,
        metered: Boolean?,
    ): DiagnosticsReport = withContext(Dispatchers.IO) {
        val now = Instant.now()
        val snapshot = DiagnosticText.bounded(sequence {
            yield("Avoska diagnostics")
            yield("Captured: $now")
            yield("Avoska: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
            yield("Android: ${DiagnosticText.field(Build.VERSION.RELEASE)} (API ${Build.VERSION.SDK_INT})")
            yield("Device: ${DiagnosticText.field(Build.MANUFACTURER)} ${DiagnosticText.field(Build.MODEL)}")
            yield("Device build: ${DiagnosticText.field(Build.DEVICE)} / ${DiagnosticText.field(Build.ID)}")
            yield("Local device ID: ${DiagnosticText.shortId(status.thisDeviceId)}")
            yield("Current screen: Settings > About")
            yield("Navigation stack: ${DiagnosticText.field(stack)}")
            yield("Connection: ${status.connection.javaClass.simpleName}, configuration: ${status.listSource}")
            yield("Network: offline=${prefs.offlineMode}, metered=${metered ?: "unknown"}, sync=${prefs.syncNetwork}, block=${status.networkBlock ?: "none"}")
            val servers = prefs.networkServers
            yield("Discovery and relays: ${if (prefs.networkUnreadable) "unreadable" else servers.mode}, pending restart=${status.networkPending}")
            yield("Custom server counts: discovery=${servers.discovery.size}, relays=${servers.relays.size}, STUN=${servers.stun.size}")
            yield("Transfer: ${status.sync?.let { "${it.kind}, ${it.doneBytes}/${it.totalBytes} bytes, pause=${it.pauseReason}, waiting for device=${it.waitingForDevice}" } ?: "idle"}")
            yield("Last sync failure: ${status.failure ?: "none"}; local removal failed=${status.removalFailed}")
            yield("")
            yield("Computers (${status.devices.size}):")
            for (device in status.devices) {
                val name = device.name?.let(DiagnosticText::field) ?: "unnamed"
                yield("- $name (${DiagnosticText.shortId(device.id)}): ${peerState(device, status.connection)}, untrusted=${device.untrusted}, password status=${device.password ?: "none"}")
            }
            yield("")
            yield("Folders (${status.folders.size} configured, ${status.pendingOffers.size} offered):")
            val devices = status.devices.associateBy { it.id }
            for (folder in status.folders) {
                val connected = folder.deviceIds.count { devices[it]?.connected == true }
                yield("- ${DiagnosticText.field(folder.label)}: ${engine.folderListing(folder.id) ?: "index unavailable"}, $connected/${folder.deviceCount} computers connected")
            }
            for (offer in status.pendingOffers) {
                yield("- ${DiagnosticText.field(offer.label)}: offered by ${DiagnosticText.shortId(offer.deviceId)}, remote encrypted=${offer.remoteEncrypted}, receive encrypted=${offer.receiveEncrypted}")
            }
        }, REPORT_LIMIT - LOG_LIMIT - CRASH_LIMIT - 1024)
        val logs = readLogcat(now.minus(logWindow))
        val crash = GoCrashLog.lastTrace(context.filesDir)
        DiagnosticsReport(buildString {
            append(snapshot)
            appendLine()
            appendLine("App log (last 6 hours):")
            appendLine(logs.ifBlank { "No diagnostic events available." })
            appendLine("Last Go crash:")
            append(crash.ifBlank { "No trace available.\n" })
        })
    }

    /** logd already limits an ordinary app to its own UID. The explicit filter also holds on debug devices. */
    private suspend fun readLogcat(since: Instant): String = coroutineScope {
        try {
            val process = ProcessBuilder(
                "/system/bin/logcat", "-d", "--uid=${Process.myUid()}", "-b", "main",
                "-T", "${since.epochSecond}.000", "-v", "threadtime", "-v", "epoch",
                "-s", "AvoskaUi:I", "${DiagnosticLog.TAG}:I",
            ).redirectErrorStream(true).start()
            val timeout = launch(Dispatchers.IO) {
                delay(4_000)
                process.destroyForcibly()
            }
            try {
                process.inputStream.bufferedReader().use { DiagnosticText.logs(it, since) }
            } finally {
                timeout.cancel()
                process.destroyForcibly()
            }
        } catch (_: IOException) {
            "App log unavailable.\n"
        } catch (_: SecurityException) {
            "App log unavailable.\n"
        }
    }

    /** The chooser offers packages Android resolved for both email and this attachment. */
    suspend fun share(
        context: Context,
        report: DiagnosticsReport,
        queryActivities: (Intent) -> List<ResolveInfo> = { intent ->
            context.packageManager.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
        },
        startActivity: (Intent) -> Unit = context::startActivity,
    ): Boolean = withContext(Dispatchers.IO) {
        val directory = File(context.filesDir, "diagnostics")
        directory.mkdirs()
        val file = File.createTempFile("avoska-diagnostics-", ".txt", directory)
        var launched = false
        try {
            file.writeText(report.text)
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.diagnostics", file)
            val send = Intent(Intent.ACTION_SEND).apply {
                type = MIME
                putExtra(Intent.EXTRA_EMAIL, arrayOf(EMAIL))
                putExtra(Intent.EXTRA_SUBJECT, "Avoska diagnostics ${BuildConfig.VERSION_NAME}")
                putExtra(Intent.EXTRA_STREAM, uri)
                clipData = ClipData.newRawUri("Avoska diagnostics", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val mailPackages = eligiblePackages(context, queryActivities(Intent(Intent.ACTION_SENDTO, "mailto:$EMAIL".toUri())))
            val targets = eligiblePackages(context, queryActivities(send)).filter { it in mailPackages }
                .map { Intent(send).setPackage(it) }
            if (targets.isEmpty()) return@withContext false
            val chooser = Intent.createChooser(targets.first(), context.getString(R.string.send_diagnostics))
            if (targets.size > 1) chooser.putExtra(Intent.EXTRA_ALTERNATE_INTENTS, targets.drop(1).toTypedArray())
            withContext(Dispatchers.Main.immediate) {
                startActivity(chooser)
                launched = true
            }
            launched
        } catch (_: ActivityNotFoundException) {
            false
        } finally {
            // A mail client can defer reading until it sends. Android owns the grant lifetime,
            // so keep each launched attachment immutable until the app's data is cleared.
            if (!launched) file.delete()
        }
    }

    private fun eligiblePackages(context: Context, activities: List<ResolveInfo>): Set<String> =
        activities.mapNotNullTo(linkedSetOf()) { result ->
            val activity = result.activityInfo ?: return@mapNotNullTo null
            val permission = activity.permission
            activity.packageName.takeIf {
                activity.exported && !result.isCrossProfileIntentForwarderActivity &&
                    (permission == null || context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED)
            }
        }
}
