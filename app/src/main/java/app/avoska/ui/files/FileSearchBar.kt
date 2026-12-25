package app.avoska.ui.files

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.input.ImeAction
import app.avoska.R
import app.avoska.Sort
import app.avoska.SortOrder

/** The top bar while searching: close, the search field with Clear, and the sort menu. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SearchTopBar(
    query: String,
    onType: (String) -> Unit,
    onClose: () -> Unit,
    sortMenu: SortMenuState,
) {
    // The field keeps its own text so typing never waits for the view model.
    var text by rememberSaveable { mutableStateOf(query) }
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    LaunchedEffect(Unit) { focus.requestFocus() }
    TopAppBar(
        navigationIcon = {
            IconButton(onClick = onClose) {
                Icon(painterResource(R.drawable.ic_back), contentDescription = stringResource(R.string.search_close))
            }
        },
        title = {
            val clear: @Composable (() -> Unit)? = if (text.isEmpty()) null else {
                {
                    IconButton(onClick = { text = ""; onType("") }) {
                        Icon(painterResource(R.drawable.ic_close), contentDescription = stringResource(R.string.search_clear))
                    }
                }
            }
            TextField(
                value = text,
                onValueChange = { text = it; onType(it) },
                modifier = Modifier.fillMaxWidth().focusRequester(focus),
                placeholder = { Text(stringResource(R.string.search_hint)) },
                trailingIcon = clear,
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { keyboard?.hide() }),
                colors = TextFieldDefaults.colors(
                    focusedContainerColor = Color.Transparent,
                    unfocusedContainerColor = Color.Transparent,
                    focusedIndicatorColor = Color.Transparent,
                    unfocusedIndicatorColor = Color.Transparent,
                ),
            )
        },
        actions = { SortMenu(sortMenu) },
        colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
    )
}

@Composable
internal fun SearchAction(onClick: () -> Unit) {
    IconButton(onClick = onClick) {
        Icon(
            painterResource(R.drawable.ic_search),
            contentDescription = stringResource(R.string.search),
            tint = MaterialTheme.colorScheme.onSurface,
        )
    }
}

/** The sort menu's present sort, whether it is open, and its callbacks. */
internal class SortMenuState(
    val sort: Sort,
    val open: Boolean,
    val onOpen: () -> Unit,
    val onDismiss: () -> Unit,
    val onSelect: (SortOrder) -> Unit,
)

/** A top bar button with the sort orders in a menu, the chosen one with an arrow for its direction. */
@Composable
internal fun SortMenu(state: SortMenuState) {
    Box {
        IconButton(onClick = state.onOpen) {
            Icon(
                painterResource(R.drawable.ic_sort),
                contentDescription = stringResource(R.string.sort_by),
                tint = MaterialTheme.colorScheme.onSurface,
            )
        }
        DropdownMenu(expanded = state.open, onDismissRequest = state.onDismiss) {
            Text(
                stringResource(R.string.sort_by),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            )
            SortOrder.entries.forEach { order ->
                DropdownMenuItem(
                    text = { Text(stringResource(sortLabel(order))) },
                    onClick = { state.onSelect(order) },
                    modifier = Modifier.semantics { selected = order == state.sort.order },
                    trailingIcon = {
                        if (order == state.sort.order) {
                            Icon(
                                painterResource(if (state.sort.ascending) R.drawable.ic_up else R.drawable.ic_down),
                                contentDescription = stringResource(if (state.sort.ascending) R.string.sort_ascending else R.string.sort_descending),
                                tint = MaterialTheme.colorScheme.primary,
                            )
                        }
                    },
                )
            }
        }
    }
}

private fun sortLabel(order: SortOrder): Int = when (order) {
    SortOrder.NAME -> R.string.sort_name
    SortOrder.SIZE -> R.string.sort_size
    SortOrder.DATE -> R.string.sort_date
}
