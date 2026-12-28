package app.avoska.ui.settings

import android.text.format.DateUtils
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.avoska.R
import app.avoska.diagnostics.DiagnosticEvent
import app.avoska.engine.EngineStatus
import app.avoska.ui.common.AppTopBar
import java.io.IOException

/** The log when the screen opened, newest first; [events] is null when it could not be read. */
private class LoadedLog(val events: List<DiagnosticEvent>?)

/** Recent diagnostic events: when each happened, what it was and the reason of an error. */
@Composable
internal fun ViewLogScreen(loadEvents: suspend () -> List<DiagnosticEvent>, status: EngineStatus, onBack: () -> Unit) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val log by produceState<LoadedLog?>(null) {
        value = LoadedLog(try { loadEvents() } catch (_: IOException) { null })
    }
    Scaffold(
        topBar = { AppTopBar(stringResource(R.string.view_log), onBack = onBack) },
        containerColor = MaterialTheme.colorScheme.background,
    ) { padding ->
        val events = (log ?: return@Scaffold).events
        if (events.isNullOrEmpty()) {
            Text(
                stringResource(if (events == null) R.string.view_log_failed else R.string.view_log_empty),
                fontSize = 16.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(padding).padding(16.dp),
            )
            return@Scaffold
        }
        SelectionContainer {
            LazyColumn(Modifier.fillMaxSize(), contentPadding = padding) {
                items(events) { event ->
                    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                        Text(
                            DateUtils.formatDateTime(
                                context, event.millis,
                                DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_ABBREV_MONTH,
                            ),
                            fontSize = 13.sp,
                            lineHeight = 18.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(logText(resources, status, event), fontSize = 16.sp, lineHeight = 22.sp, color = MaterialTheme.colorScheme.onSurface)
                    }
                }
            }
        }
    }
}
