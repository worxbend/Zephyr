package com.worxbend.zephyr

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.worxbend.zephyr.viewmodel.ZephyrUiState

internal enum class SearchOverlayMode {
    GlobalSearch,
    CommandPalette,
}

@Composable
internal fun GlobalSearchDialog(
    state: ZephyrUiState.Ready,
    mode: SearchOverlayMode = SearchOverlayMode.GlobalSearch,
    onDismiss: () -> Unit,
    onSelect: (GlobalSearchTarget) -> Unit,
    onSwitchMode: ((SearchOverlayMode) -> Unit)? = null,
) {
    var query by remember { mutableStateOf("") }
    val allItems = remember(state.candidates, state.catalog) { buildGlobalSearchIndex(state.candidates, state.catalog) }
    val index =
        remember(allItems, mode) {
            if (mode == SearchOverlayMode.CommandPalette) commandPaletteItems(allItems) else allItems
        }
    val results = remember(index, query) { searchGlobalIndex(index, query) }
    var selectedIndex by remember(query, mode) { mutableIntStateOf(0) }
    val clampedSelectedIndex = selectedIndex.coerceIn(0, (results.size - 1).coerceAtLeast(0))
    val focusRequester = remember { FocusRequester() }
    var clearSearchFocused by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    val metrics = LocalZephyrMetrics.current

    LaunchedEffect(results, clampedSelectedIndex) {
        if (selectedIndex != clampedSelectedIndex) {
            selectedIndex = clampedSelectedIndex
        }
        if (results.isNotEmpty()) {
            val visible = listState.layoutInfo.visibleItemsInfo
            val selectedItem = visible.firstOrNull { it.index == clampedSelectedIndex }
            // Scroll instantly: keyboard navigation stays deterministic and respects reduced motion.
            if (selectedItem == null || selectedItem.offset < listState.layoutInfo.viewportStartOffset ||
                selectedItem.offset + selectedItem.size > listState.layoutInfo.viewportEndOffset
            ) {
                listState.scrollToItem(clampedSelectedIndex)
            }
        }
    }
    LaunchedEffect(Unit) {
        focusRequester.requestFocus()
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier =
                Modifier
                    .padding(16.dp)
                    .widthIn(max = 760.dp)
                    .fillMaxWidth()
                    .heightIn(max = 560.dp)
                    .onPreviewKeyEvent { event ->
                        if (event.type != KeyEventType.KeyDown) {
                            false
                        } else {
                            val primaryModifier = !event.isAltPressed && (event.isCtrlPressed || event.isMetaPressed)
                            when {
                                primaryModifier && event.isShiftPressed && event.key == Key.P -> {
                                    onSwitchMode?.invoke(SearchOverlayMode.CommandPalette)
                                    onSwitchMode != null
                                }

                                primaryModifier && !event.isShiftPressed && event.key == Key.K -> {
                                    onSwitchMode?.invoke(SearchOverlayMode.GlobalSearch)
                                    onSwitchMode != null
                                }

                                event.key == Key.DirectionDown -> {
                                    if (results.isNotEmpty()) {
                                        selectedIndex = (clampedSelectedIndex + 1).coerceAtMost(results.lastIndex)
                                    }
                                    true
                                }

                                event.key == Key.DirectionUp -> {
                                    selectedIndex = (clampedSelectedIndex - 1).coerceAtLeast(0)
                                    true
                                }

                                (event.key == Key.Enter || event.key == Key.NumPadEnter) && !clearSearchFocused -> {
                                    val targetIndex = selectedIndex.coerceIn(0, (results.size - 1).coerceAtLeast(0))
                                    results.getOrNull(targetIndex)?.let { onSelect(it.target) }
                                    true
                                }

                                event.key == Key.Escape -> {
                                    onDismiss()
                                    true
                                }

                                else -> {
                                    false
                                }
                            }
                        }
                    },
            shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
            shadowElevation = 12.dp,
        ) {
            Column(
                modifier = Modifier.padding(metrics.panelPadding),
                verticalArrangement = Arrangement.spacedBy(metrics.spacing),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        if (mode == SearchOverlayMode.CommandPalette) "Command palette" else "Search Zephyr",
                        modifier = Modifier.weight(1f).semantics { heading() },
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    ZephyrKeycap(ZephyrShortcutKeys.ESCAPE)
                }
                SearchField(
                    value = query,
                    onValueChange = { next ->
                        query = next
                        if (next.isEmpty() && clearSearchFocused) {
                            focusRequester.requestFocus()
                        }
                    },
                    placeholder =
                        if (mode == SearchOverlayMode.CommandPalette) {
                            "Search commands and destinations"
                        } else {
                            "Candidates, versions, settings, and actions"
                        },
                    modifier = Modifier.fillMaxWidth().focusRequester(focusRequester),
                    onClearFocusChanged = { clearSearchFocused = it },
                )
                val resultCountModifier =
                    if (query.isBlank()) {
                        Modifier
                    } else {
                        Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                    }
                Text(
                    if (query.isBlank()) {
                        if (mode == SearchOverlayMode.CommandPalette) "Available commands" else "Quick access"
                    } else {
                        if (results.size == 1) "1 result" else "${results.size} results"
                    },
                    modifier = resultCountModifier,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                ZephyrLazyScrollPane(
                    state = listState,
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .weight(1f, fill = false)
                            .clip(MaterialTheme.shapes.large)
                            .background(MaterialTheme.colorScheme.surface),
                    spacing = 2.dp,
                    contentPadding = PaddingValues(6.dp),
                ) {
                    if (results.isEmpty()) {
                        item(key = "empty-state", contentType = "search-empty") {
                            Column(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 24.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text("No matching destination", fontWeight = FontWeight.SemiBold)
                                Text(
                                    if (mode == SearchOverlayMode.CommandPalette) {
                                        "Try a workspace destination or maintenance action."
                                    } else {
                                        "Try a candidate key, version, setting, or maintenance action."
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                    itemsIndexed(
                        items = results,
                        key = { _, item -> item.id },
                        contentType = { _, _ -> "search-result" },
                    ) { indexInList, item ->
                        GlobalSearchResultRow(
                            item = item,
                            selected = indexInList == clampedSelectedIndex,
                            onFocus = { selectedIndex = indexInList },
                            onClick = {
                                selectedIndex = indexInList
                                onSelect(item.target)
                            },
                        )
                    }
                }
                Box(Modifier.fillMaxWidth().height(1.dp).background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)))
                Text(
                    if (mode == SearchOverlayMode.CommandPalette) {
                        "↑↓ Move  •  Enter Run  •  ${ZephyrShortcutKeys.GLOBAL_SEARCH} Search  •  ${ZephyrShortcutKeys.ESCAPE} Close"
                    } else {
                        "↑↓ Move  •  Enter Open  •  ${ZephyrShortcutKeys.COMMAND_PALETTE} Commands  •  ${ZephyrShortcutKeys.ESCAPE} Close"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun GlobalSearchResultRow(
    item: GlobalSearchItem,
    selected: Boolean,
    onFocus: () -> Unit,
    onClick: () -> Unit,
) {
    val background = if (selected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(MaterialTheme.shapes.medium)
                .background(background)
                .border(
                    1.dp,
                    if (selected) MaterialTheme.colorScheme.primary else Color.Transparent,
                    MaterialTheme.shapes.medium,
                ).onFocusChanged { if (it.isFocused) onFocus() }
                .semantics { this.selected = selected }
                .clickable(role = Role.Button, onClick = onClick)
                .padding(horizontal = 14.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(
                item.kind.label,
                style = MaterialTheme.typography.labelSmall,
                color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                item.title,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                fontWeight = FontWeight.SemiBold,
                color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
            )
            Text(
                item.subtitle,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodySmall,
                color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (item.shortcut != null) {
            ZephyrKeycap(item.shortcut)
        } else if (selected) {
            ZephyrKeycap("Enter")
        }
    }
}
