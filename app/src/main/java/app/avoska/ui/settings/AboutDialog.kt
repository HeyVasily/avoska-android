package app.avoska.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.avoska.BuildConfig
import app.avoska.R
import app.avoska.diagnostics.DiagnosticsReport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun AboutDialog(
    onDismiss: () -> Unit,
    onViewLog: () -> Unit,
    collectDiagnostics: suspend () -> DiagnosticsReport,
    shareDiagnostics: suspend (DiagnosticsReport) -> Boolean,
) {
    val scope = rememberCoroutineScope()
    var report by remember { mutableStateOf<DiagnosticsReport?>(null) }
    var preview by remember { mutableStateOf(false) }
    var working by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<Int?>(null) }

    fun prepare(send: Boolean) {
        if (working) return
        working = true
        error = null
        scope.launch {
            try {
                val prepared = report ?: collectDiagnostics().also { report = it }
                if (!send) {
                    preview = true
                } else if (!shareDiagnostics(prepared)) {
                    error = R.string.diagnostics_no_email
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                error = R.string.diagnostics_failed
            } finally {
                working = false
            }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(if (preview) R.string.view_diagnostics else R.string.about)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (preview) {
                    val lines = remember(report) { report?.text.orEmpty().lines() }
                    SelectionContainer {
                        LazyColumn(Modifier.heightIn(max = 320.dp)) {
                            items(lines) { line -> Text(line, style = MaterialTheme.typography.bodySmall) }
                        }
                    }
                } else {
                    Text(stringResource(R.string.about_text, BuildConfig.VERSION_NAME))
                    Text(stringResource(R.string.diagnostics_details))
                    TextButton(onClick = { prepare(send = false) }, enabled = !working) {
                        Text(stringResource(R.string.view_diagnostics))
                    }
                    TextButton(onClick = onViewLog) { Text(stringResource(R.string.view_log)) }
                }
                if (working) Text(stringResource(R.string.diagnostics_preparing))
                error?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            TextButton(onClick = { prepare(send = true) }, enabled = !working) {
                Text(stringResource(R.string.send_diagnostics))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.close)) } },
    )
}
