package app.avoska.open

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.widget.TextView
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/** Reads the actual ACTION_VIEW grant in the test APK's UID, without access to Avoska's files. */
class ResilienceViewerActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(TextView(this).apply { text = "Resilience viewer" })
        val uri = intent.data
        record(JSONObject().put("event", "opened").put("uri", uri?.toString()))
        Thread {
            try {
                check(intent.action == Intent.ACTION_VIEW && uri?.scheme == "content" && uri.authority == "app.avoska.files")
                check(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
                val digest = MessageDigest.getInstance("SHA-256")
                var bytes = 0L
                checkNotNull(contentResolver.openInputStream(uri)).use { stream ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = stream.read(buffer)
                        if (read == -1) break
                        digest.update(buffer, 0, read)
                        bytes += read
                    }
                }
                val sha256 = digest.digest().joinToString("") { "%02x".format(it) }
                record(JSONObject().put("event", "read").put("bytes", bytes).put("sha256", sha256))
            } catch (e: Exception) {
                record(JSONObject().put("event", "error").put("exception", e.javaClass.simpleName))
            }
        }.start()
    }

    private fun record(event: JSONObject) = synchronized(REPORT_LOCK) {
        File(filesDir, "resilience-viewer.jsonl").appendText("$event\n")
    }

    private companion object {
        val REPORT_LOCK = Any()
    }
}
