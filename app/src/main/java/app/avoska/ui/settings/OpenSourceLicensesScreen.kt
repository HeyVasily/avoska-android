package app.avoska.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.avoska.R
import app.avoska.ui.common.AppTopBar
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

internal data class OpenSourceLicense(
    val id: String,
    val name: String,
    val version: String,
    val license: String,
    val text: String,
    val source: String?,
)

internal fun parseOpenSourceLicenses(json: String): List<OpenSourceLicense> =
    Json.parseToJsonElement(json).jsonArray.map { element ->
        val entry = element.jsonObject
        fun required(key: String) = requireNotNull(entry.getValue(key).jsonPrimitive.contentOrNull)
            .also { require(it.isNotBlank()) { "Empty license field: $key" } }
        OpenSourceLicense(
            id = required("id"),
            name = required("name"),
            version = required("version"),
            license = required("license"),
            text = required("text"),
            source = entry["source"]?.jsonPrimitive?.contentOrNull,
        )
    }.also { entries ->
        require(entries.isNotEmpty())
        require(entries.map { it.id }.toSet().size == entries.size) { "Duplicate license component" }
    }

@Composable
private fun OpenSourceLicense.summary() = stringResource(
    R.string.license_summary,
    version,
    if (license == "MPL-2.0") stringResource(R.string.mozilla_public_license) else license,
)

@Composable
private fun bundledLicenses(): List<OpenSourceLicense> {
    val assets = LocalContext.current.assets
    return remember(assets) {
        assets.open("open-source-licenses.json").bufferedReader().use { parseOpenSourceLicenses(it.readText()) }
    }
}

@Composable
fun OpenSourceLicensesScreen(onBack: () -> Unit, onOpenLicense: (String) -> Unit) {
    val licenses = bundledLicenses()
    Scaffold(topBar = { AppTopBar(stringResource(R.string.open_source_licenses), onBack = onBack) }) { padding ->
        LazyColumn(Modifier.fillMaxSize(), contentPadding = padding) {
            items(licenses, key = { it.id }) { entry ->
                SettingsRow(
                    title = entry.name,
                    hint = entry.summary(),
                    chevron = true,
                    onClick = { onOpenLicense(entry.id) },
                )
            }
        }
    }
}

@Composable
fun LicenseDetailScreen(componentId: String, onBack: () -> Unit) {
    val entry = bundledLicenses().first { it.id == componentId }
    val uriHandler = LocalUriHandler.current
    Scaffold(topBar = { AppTopBar(entry.name, onBack = onBack) }) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                entry.summary(),
                style = MaterialTheme.typography.titleMedium,
            )
            entry.source?.let { source ->
                TextButton(onClick = { uriHandler.openUri(source) }) {
                    Text(stringResource(R.string.license_source))
                }
            }
            SelectionContainer {
                Text(entry.text, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}
