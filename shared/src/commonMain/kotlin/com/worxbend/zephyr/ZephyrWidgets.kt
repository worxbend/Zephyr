package com.worxbend.zephyr

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.dp

internal enum class StatusTone {
    Neutral,
    Accent,
    Success,
    Warning,
    Error,
}

internal fun statusSymbol(tone: StatusTone): String =
    when (tone) {
        StatusTone.Neutral -> "•"
        StatusTone.Accent -> "↻"
        StatusTone.Success -> "✓"
        StatusTone.Warning -> "!"
        StatusTone.Error -> "×"
    }

internal fun statusLabel(tone: StatusTone): String =
    when (tone) {
        StatusTone.Neutral -> "Unknown"
        StatusTone.Accent -> "In progress"
        StatusTone.Success -> "Healthy"
        StatusTone.Warning -> "Attention"
        StatusTone.Error -> "Error"
    }

@Composable
internal fun ZephyrPanel(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val metrics = LocalZephyrMetrics.current
    Surface(
        modifier = modifier,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)),
        shape = RoundedCornerShape(metrics.cornerRadius),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
        content = content,
    )
}

@Composable
internal fun ZephyrClickablePanel(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val metrics = LocalZephyrMetrics.current
    val interactions = remember { MutableInteractionSource() }
    val hovered by interactions.collectIsHoveredAsState()
    val focused by interactions.collectIsFocusedAsState()
    val pressed by interactions.collectIsPressedAsState()
    val fill =
        zephyrAnimatedColorState(
            when {
                pressed -> MaterialTheme.colorScheme.primaryContainer
                hovered || focused -> MaterialTheme.colorScheme.surfaceContainerHigh
                else -> MaterialTheme.colorScheme.surfaceContainerLow
            },
        )
    val contentColor =
        if (pressed) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface
    Surface(
        modifier = modifier.hoverable(interactions),
        onClick = onClick,
        interactionSource = interactions,
        border =
            BorderStroke(
                if (focused) 2.dp else 1.dp,
                if (focused || hovered) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
            ),
        shape = RoundedCornerShape(metrics.cornerRadius),
        color = Color.Transparent,
        contentColor = contentColor,
        tonalElevation = 0.dp,
    ) {
        Box(
            modifier = Modifier.drawBehind { drawRect(fill.value) },
            propagateMinConstraints = true,
        ) {
            content()
        }
    }
}

@Composable
internal fun ZephyrSectionLabel(
    text: String,
    modifier: Modifier = Modifier,
) {
    Text(
        text = text,
        modifier = modifier.padding(horizontal = 10.dp, vertical = 6.dp),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.labelSmall,
        fontWeight = FontWeight.SemiBold,
    )
}

@Composable
internal fun ZephyrNavigationItem(
    glyph: String,
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    badge: String? = null,
) {
    val metrics = LocalZephyrMetrics.current
    val interactions = remember { MutableInteractionSource() }
    val hovered by interactions.collectIsHoveredAsState()
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(metrics.cornerRadius)
    val background =
        zephyrAnimatedColorState(
            when {
                selected -> MaterialTheme.colorScheme.primaryContainer
                hovered -> MaterialTheme.colorScheme.surfaceContainerHigh
                else -> Color.Transparent
            },
        )
    val contentColor = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .heightIn(min = metrics.controlHeight)
                .drawAnimatedBackground(background, shape)
                .border(
                    2.dp,
                    if (focused) MaterialTheme.colorScheme.primary else Color.Transparent,
                    shape,
                ).onFocusChanged { focused = it.isFocused }
                .semantics { this.selected = selected }
                .clip(shape)
                .hoverable(interactions)
                .clickable(
                    interactionSource = interactions,
                    indication = LocalIndication.current,
                    role = Role.Button,
                    onClick = onClick,
                ).padding(horizontal = 9.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        ZephyrSymbol(navigationSymbol(glyph), tint = contentColor)
        Text(
            text = label,
            modifier = Modifier.weight(1f),
            color = contentColor,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        badge?.let {
            Text(
                text = it,
                color = contentColor,
                style = MaterialTheme.typography.labelSmall,
            )
        }
        if (glyph.startsWith("›") || glyph.startsWith("⌄")) {
            ZephyrSymbol(
                if (glyph.startsWith("⌄")) ZephyrIcon.ChevronDown else ZephyrIcon.ChevronRight,
                modifier = Modifier.size(14.dp),
                tint = contentColor,
            )
        }
    }
}

@Composable
internal fun ZephyrToolbarButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    detail: String? = null,
    enabled: Boolean = true,
    suggested: Boolean = false,
    leadingGlyph: String? = null,
    detailTone: StatusTone = StatusTone.Accent,
) {
    val metrics = LocalZephyrMetrics.current
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()
    val pressed by interactionSource.collectIsPressedAsState()
    var focused by remember { mutableStateOf(false) }
    val fill =
        zephyrAnimatedColorState(
            when {
                enabled && pressed -> MaterialTheme.colorScheme.primaryContainer
                suggested -> MaterialTheme.colorScheme.primary
                enabled && hovered -> MaterialTheme.colorScheme.surfaceContainerHighest
                else -> MaterialTheme.colorScheme.surfaceContainerHigh
            },
        )
    val foregroundColor =
        when {
            enabled && pressed -> MaterialTheme.colorScheme.onPrimaryContainer
            suggested -> MaterialTheme.colorScheme.onPrimary
            else -> MaterialTheme.colorScheme.onSurface
        }
    Surface(
        modifier =
            modifier
                .heightIn(min = metrics.controlHeight)
                .alpha(if (enabled) 1f else 0.5f)
                .clip(MaterialTheme.shapes.small)
                .drawBehind { drawRect(fill.value) }
                .hoverable(interactionSource, enabled)
                .onFocusChanged { focused = it.isFocused }
                .clickable(
                    interactionSource = interactionSource,
                    indication = null,
                    enabled = enabled,
                    role = Role.Button,
                    onClick = onClick,
                ),
        color = Color.Transparent,
        contentColor = foregroundColor,
        shape = MaterialTheme.shapes.small,
        border =
            BorderStroke(
                2.dp,
                if (focused) MaterialTheme.colorScheme.onSurface else Color.Transparent,
            ),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            leadingGlyph?.let { glyph ->
                Text(
                    text = glyph,
                    modifier = Modifier.clearAndSetSemantics {},
                    style = MaterialTheme.typography.labelMedium,
                    maxLines = 1,
                    color = foregroundColor,
                )
            }
            Text(
                label,
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
                color = foregroundColor,
            )
            detail?.let {
                // Decorative: the detail text already names the state, so the dot must not add to the button name.
                StatusDot(tone = detailTone, modifier = Modifier.clearAndSetSemantics {})
                Text(
                    it,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (suggested || (enabled && pressed)) foregroundColor else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
internal fun ZephyrMetricTile(
    label: String,
    value: String,
    detail: String,
    tone: StatusTone,
    modifier: Modifier = Modifier,
) {
    val metrics = LocalZephyrMetrics.current
    ZephyrPanel(modifier) {
        Column(
            modifier = Modifier.padding(metrics.panelPadding),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                StatusDot(tone, Modifier.clearAndSetSemantics {})
                Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Text(
                value,
                style = MaterialTheme.typography.displaySmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
internal fun ZephyrMetricRow(
    spacing: Dp,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val contentScale = zephyrContentScale()
    Layout(
        modifier = modifier,
        content = content,
    ) { measurables, constraints ->
        if (measurables.isEmpty()) {
            return@Layout layout(constraints.constrainWidth(0), constraints.constrainHeight(0)) {}
        }
        val maxWidth = constraints.maxWidth
        val breakpointPx = (840.dp * contentScale).roundToPx()
        val gapPx = spacing.roundToPx()
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        if (!constraints.hasBoundedWidth || maxWidth < breakpointPx) {
            val itemConstraints =
                if (constraints.hasBoundedWidth) loose.copy(minWidth = maxWidth, maxWidth = maxWidth) else loose
            val placeables = measurables.map { it.measure(itemConstraints) }
            val width =
                if (constraints.hasBoundedWidth) {
                    maxWidth
                } else {
                    constraints.constrainWidth(placeables.maxOf { it.width })
                }
            val height = constraints.constrainHeight(placeables.sumOf { it.height } + gapPx * (placeables.size - 1))
            layout(width, height) {
                var y = 0
                placeables.forEach { placeable ->
                    placeable.placeRelative(0, y)
                    y += placeable.height + gapPx
                }
            }
        } else {
            val totalGap = gapPx * (measurables.size - 1)
            val availableWidth = (maxWidth - totalGap).coerceAtLeast(0)
            val baseWidth = availableWidth / measurables.size
            val remainder = availableWidth % measurables.size
            // Divide the exact pixel budget across equal tiles so rounding never overflows the row.
            val placeables =
                measurables.mapIndexed { index, measurable ->
                    val itemWidth = baseWidth + if (index < remainder) 1 else 0
                    measurable.measure(loose.copy(minWidth = itemWidth, maxWidth = itemWidth))
                }
            val height = constraints.constrainHeight(placeables.maxOf { it.height })
            layout(maxWidth, height) {
                var x = 0
                placeables.forEach { placeable ->
                    placeable.placeRelative(x, 0)
                    x += placeable.width + gapPx
                }
            }
        }
    }
}

@Composable
internal fun ZephyrSettingsRow(
    title: String,
    description: String,
    modifier: Modifier = Modifier,
    control: @Composable RowScope.() -> Unit,
) {
    val metrics = LocalZephyrMetrics.current
    val contentScale = zephyrContentScale()
    Layout(
        modifier = modifier.fillMaxWidth().padding(vertical = metrics.spacing),
        content = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                Text(description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Row(verticalAlignment = Alignment.CenterVertically, content = control)
        },
    ) { measurables, constraints ->
        val maxWidth = constraints.maxWidth
        val breakpointPx = (580.dp * contentScale).roundToPx()
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        if (!constraints.hasBoundedWidth || maxWidth < breakpointPx) {
            val labelPlaceable = measurables[0].measure(loose)
            val controlPlaceable =
                measurables[1].measure(
                    if (constraints.hasBoundedWidth) loose.copy(minWidth = maxWidth, maxWidth = maxWidth) else loose,
                )
            val gapPx = 12.dp.roundToPx()
            val width =
                if (constraints.hasBoundedWidth) {
                    maxWidth
                } else {
                    constraints.constrainWidth(maxOf(labelPlaceable.width, controlPlaceable.width))
                }
            val height = constraints.constrainHeight(labelPlaceable.height + gapPx + controlPlaceable.height)
            layout(width, height) {
                labelPlaceable.placeRelative(0, 0)
                controlPlaceable.placeRelative(0, labelPlaceable.height + gapPx)
            }
        } else {
            val gapPx = 24.dp.roundToPx()
            val controlPlaceable = measurables[1].measure(loose.copy(maxWidth = (maxWidth - gapPx).coerceAtLeast(0)))
            val labelWidth = (maxWidth - controlPlaceable.width - gapPx).coerceAtLeast(0)
            val labelPlaceable = measurables[0].measure(loose.copy(minWidth = labelWidth, maxWidth = labelWidth))
            val height = constraints.constrainHeight(maxOf(labelPlaceable.height, controlPlaceable.height))
            layout(maxWidth, height) {
                labelPlaceable.placeRelative(0, (height - labelPlaceable.height) / 2)
                controlPlaceable.placeRelative(
                    (maxWidth - controlPlaceable.width).coerceAtLeast(0),
                    (height - controlPlaceable.height) / 2,
                )
            }
        }
    }
}

@Composable
internal fun <T> ZephyrSegmentedControl(
    options: List<T>,
    selected: T,
    label: (T) -> String,
    onSelected: (T) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val metrics = LocalZephyrMetrics.current
    val containerShape = RoundedCornerShape(metrics.cornerRadius)
    val optionShape = RoundedCornerShape((metrics.cornerRadius - 4.dp).coerceAtLeast(4.dp))
    FlowRow(
        modifier =
            modifier
                .alpha(if (enabled) 1f else 0.5f)
                .selectableGroup()
                .background(MaterialTheme.colorScheme.surfaceVariant, containerShape)
                .padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        options.forEach { option ->
            key(option) {
                val active = option == selected
                var focused by remember { mutableStateOf(false) }
                val fill =
                    zephyrAnimatedColorState(
                        if (active) MaterialTheme.colorScheme.surface else Color.Transparent,
                    )
                Box(
                    modifier =
                        Modifier
                            .heightIn(min = metrics.controlHeight - 4.dp)
                            .clip(optionShape)
                            .drawBehind { drawRect(fill.value) }
                            .border(
                                2.dp,
                                if (focused && enabled) MaterialTheme.colorScheme.primary else Color.Transparent,
                                optionShape,
                            ).onFocusChanged { focused = it.isFocused }
                            .selectable(selected = active, enabled = enabled, role = Role.RadioButton) { onSelected(option) }
                            .padding(horizontal = 14.dp, vertical = 7.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = label(option),
                        color = if (active) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                    )
                }
            }
        }
    }
}

@Composable
internal fun ZephyrToggle(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    label: String? = null,
    enabled: Boolean = true,
) {
    Switch(
        checked = checked,
        onCheckedChange = onCheckedChange,
        enabled = enabled,
        modifier = if (label == null) Modifier else Modifier.semantics { contentDescription = label },
    )
}

@Composable
internal fun ZephyrCheckboxRow(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    contentPadding: PaddingValues = PaddingValues(horizontal = 6.dp, vertical = 4.dp),
    content: @Composable RowScope.() -> Unit,
) {
    val metrics = LocalZephyrMetrics.current
    val shape = RoundedCornerShape(metrics.cornerRadius)
    var focused by remember { mutableStateOf(false) }
    Row(
        modifier =
            modifier
                .heightIn(min = metrics.controlHeight)
                .clip(shape)
                .border(
                    width = 2.dp,
                    color = if (focused && enabled) MaterialTheme.colorScheme.primary else Color.Transparent,
                    shape = shape,
                ).onFocusChanged { focused = it.isFocused }
                .toggleable(
                    value = checked,
                    enabled = enabled,
                    role = Role.Checkbox,
                    onValueChange = onCheckedChange,
                ).padding(contentPadding),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = checked, enabled = enabled, onCheckedChange = null)
        content()
    }
}

@Composable
internal fun ZephyrDestructiveButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    Button(
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
        colors =
            ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.error,
                contentColor = MaterialTheme.colorScheme.onError,
            ),
    ) {
        Text(label)
    }
}

@Composable
internal fun StatusDot(
    tone: StatusTone,
    modifier: Modifier = Modifier,
) {
    val color = statusColor(tone)
    Box(
        modifier =
            modifier
                .size(14.dp * (LocalZephyrMetrics.current.controlHeight.value / 36f))
                .background(color.copy(alpha = 0.16f), RoundedCornerShape(99.dp))
                .semantics { contentDescription = "${statusLabel(tone)} status" },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = statusSymbol(tone),
            modifier = Modifier.clearAndSetSemantics {},
            color = color,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Bold,
        )
    }
}

@Composable
internal fun ZephyrProgressIndicator(
    modifier: Modifier = Modifier,
    compact: Boolean = false,
) {
    val size = if (compact) 18.dp else 40.dp
    if (LocalReducedMotion.current) {
        Box(
            modifier =
                modifier
                    .size(size)
                    .semantics { contentDescription = "In progress; reduced motion" },
            contentAlignment = Alignment.Center,
        ) {
            StatusDot(StatusTone.Accent, Modifier.clearAndSetSemantics {})
        }
    } else if (compact) {
        CircularProgressIndicator(modifier = modifier.size(size), strokeWidth = 2.dp)
    } else {
        LinearProgressIndicator(
            modifier = modifier.width(120.dp).height(5.dp).clip(MaterialTheme.shapes.small),
            color = MaterialTheme.colorScheme.primary,
            trackColor = MaterialTheme.colorScheme.surfaceVariant,
        )
    }
}

@Composable
internal fun statusColor(tone: StatusTone): Color =
    when (tone) {
        StatusTone.Neutral -> MaterialTheme.colorScheme.onSurfaceVariant
        StatusTone.Accent -> MaterialTheme.colorScheme.primary
        StatusTone.Success -> LocalZephyrColors.current.success
        StatusTone.Warning -> LocalZephyrColors.current.warning
        StatusTone.Error -> MaterialTheme.colorScheme.error
    }

/** Only user-driven color transitions animate; reduced motion switches immediately. */
@Composable
internal fun zephyrAnimatedColorState(target: Color): State<Color> =
    if (LocalReducedMotion.current) {
        rememberUpdatedState(target)
    } else {
        animateColorAsState(
            targetValue = target,
            animationSpec = tween(140),
            label = "Control feedback",
        )
    }

internal fun Modifier.drawAnimatedBackground(
    colorState: State<Color>,
    shape: Shape,
): Modifier =
    drawWithCache {
        val outline = shape.createOutline(size, layoutDirection, this)
        onDrawBehind {
            drawOutline(outline = outline, color = colorState.value)
        }
    }
