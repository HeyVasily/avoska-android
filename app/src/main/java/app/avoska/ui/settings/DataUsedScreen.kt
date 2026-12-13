package app.avoska.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.avoska.R
import app.avoska.ui.common.AppTopBar
import app.avoska.ui.common.formatSize
import java.time.format.DateTimeFormatter

/** Data used by syncing: this month first, then earlier months, over the local network and the internet. */
@Composable
fun DataUsedScreen(viewModel: DataUsedViewModel, onBack: () -> Unit) {
    val months by viewModel.months.collectAsStateWithLifecycle()
    val locale = LocalConfiguration.current.locales[0]
    val monthFormat = DateTimeFormatter.ofPattern("LLLL yyyy", locale)
    Scaffold(
        topBar = { AppTopBar(stringResource(R.string.data_used), onBack = onBack) },
        containerColor = MaterialTheme.colorScheme.background,
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(padding)
                .padding(bottom = 16.dp),
        ) {
            Text(
                stringResource(R.string.data_used_intro),
                fontSize = 13.sp,
                lineHeight = 18.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 4.dp),
            )
            months.forEach { (month, used) ->
                Text(
                    month.format(monthFormat).replaceFirstChar { it.titlecase(locale) },
                    fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 4.dp),
                )
                SettingsRow(title = stringResource(R.string.data_used_local), value = formatSize(used.local))
                SettingsRow(title = stringResource(R.string.data_used_internet), value = formatSize(used.internet))
            }
        }
    }
}
