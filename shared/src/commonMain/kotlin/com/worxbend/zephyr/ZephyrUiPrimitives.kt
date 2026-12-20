package com.worxbend.zephyr

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.LinkInteractionListener
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import com.worxbend.zephyr.data.isValidHttpsUrl
import com.worxbend.zephyr.domain.ActivityAction
import com.worxbend.zephyr.domain.ActivitySeverity
import com.worxbend.zephyr.domain.BatchItemStatus
import com.worxbend.zephyr.domain.CandidateKind
import com.worxbend.zephyr.domain.OperationStatus
import com.worxbend.zephyr.logging.ZephyrLogger
import com.worxbend.zephyr.viewmodel.ZephyrUiState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.painterResource
import zephyr.shared.generated.resources.Res
import zephyr.shared.generated.resources.ic_jdk
import zephyr.shared.generated.resources.ic_sdk

@Composable
internal fun PageTitle(
    title: String,
    subtitle: String,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(bottom = 8.dp)) {
        Text(
            title,
            modifier = Modifier.semantics { heading() },
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onBackground,
        )
        Text(
            subtitle,
            modifier = Modifier.widthIn(max = 760.dp),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

@Composable
internal fun ZephyrSectionHeading(
    title: String,
    detail: String? = null,
    modifier: Modifier = Modifier,
) {
    Column(modifier.padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(title, modifier = Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        detail?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    }
}

@Composable
internal fun ZephyrKeycap(
    label: String,
    modifier: Modifier = Modifier,
) {
    Text(
        label,
        modifier =
            modifier
                .background(MaterialTheme.colorScheme.surfaceContainerHigh, MaterialTheme.shapes.extraSmall)
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, MaterialTheme.shapes.extraSmall)
                .padding(horizontal = 7.dp, vertical = 3.dp),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
internal fun SearchField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    onClearFocusChanged: (Boolean) -> Unit = {},
) {
    val metrics = LocalZephyrMetrics.current
    val shape = RoundedCornerShape(metrics.cornerRadius)
    val inputFocusRequester = remember { FocusRequester() }
    var focused by remember { mutableStateOf(false) }
    val latestOnClearFocusChanged by rememberUpdatedState(onClearFocusChanged)
    val borderColor =
        zephyrAnimatedColorState(if (focused) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline)
    val borderWidth = if (focused) 2.dp else 1.dp
    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        singleLine = true,
        textStyle = MaterialTheme.typography.bodyMedium.copy(color = MaterialTheme.colorScheme.onSurface),
        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
        modifier =
            modifier
                .focusRequester(inputFocusRequester)
                .heightIn(min = metrics.controlHeight)
                .clip(shape)
                .background(MaterialTheme.colorScheme.surfaceContainerLow)
                .drawWithCache {
                    val strokeWidthPx = borderWidth.toPx()
                    val halfStroke = strokeWidthPx / 2f
                    val insetCorner = (metrics.cornerRadius.toPx() - halfStroke).coerceAtLeast(0f)
                    val borderStroke = Stroke(width = strokeWidthPx)
                    onDrawWithContent {
                        drawContent()
                        drawRoundRect(
                            color = borderColor.value,
                            topLeft = Offset(halfStroke, halfStroke),
                            size = Size(size.width - strokeWidthPx, size.height - strokeWidthPx),
                            cornerRadius = CornerRadius(insetCorner, insetCorner),
                            style = borderStroke,
                        )
                    }
                }.onFocusChanged { focused = it.isFocused }
                .semantics {
                    if (value.isNotEmpty()) {
                        contentDescription = placeholder
                    }
                },
        decorationBox = { innerTextField ->
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = metrics.controlHeight)
                        .padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ZephyrSymbol(ZephyrIcon.Search, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Box(Modifier.weight(1f).padding(vertical = 6.dp)) {
                    if (value.isEmpty()) {
                        Text(
                            placeholder,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    innerTextField()
                }
                if (value.isNotEmpty()) {
                    var clearFocused by remember { mutableStateOf(false) }
                    val clearShape = MaterialTheme.shapes.extraSmall
                    DisposableEffect(Unit) {
                        onDispose {
                            latestOnClearFocusChanged(false)
                        }
                    }
                    Box(
                        modifier =
                            Modifier
                                .heightIn(min = metrics.controlHeight)
                                .clip(clearShape)
                                .border(
                                    2.dp,
                                    if (clearFocused) MaterialTheme.colorScheme.primary else Color.Transparent,
                                    clearShape,
                                ).onFocusChanged {
                                    clearFocused = it.isFocused
                                    latestOnClearFocusChanged(it.isFocused)
                                }.semantics { contentDescription = "Clear search" }
                                .clickable(role = Role.Button) {
                                    if (clearFocused) {
                                        inputFocusRequester.requestFocus()
                                    }
                                    onValueChange("")
                                }.padding(horizontal = 8.dp, vertical = 4.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "×",
                            modifier = Modifier.clearAndSetSemantics {},
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.titleMedium,
                        )
                    }
                }
            }
        },
    )
}

@Composable
internal fun CopyTextButton(
    text: String,
    label: String = "Copy",
    modifier: Modifier = Modifier,
    contentDescription: String? = null,
) {
    val clipboard = LocalAppServices.current.clipboardService
    var result by remember(text) { mutableStateOf<Boolean?>(null) }
    val resultDescription =
        when (result) {
            true -> "Copied"
            false -> "Copy failed"
            null -> null
        }
    val buttonModifier =
        if (contentDescription != null || resultDescription != null) {
            modifier.semantics {
                contentDescription?.let { this.contentDescription = it }
                resultDescription?.let { stateDescription = it }
            }
        } else {
            modifier
        }
    TextButton(
        onClick = {
            result = clipboard.copy(text)
        },
        modifier = buttonModifier,
    ) {
        Text(resultDescription ?: label)
    }
}

@Composable
internal fun LinkText(
    text: String,
    modifier: Modifier = Modifier,
    maxLines: Int = Int.MAX_VALUE,
) {
    val linkColor = MaterialTheme.colorScheme.primary
    val browserLauncher = LocalAppServices.current.browserLauncher
    val coroutineScope = rememberCoroutineScope()
    val inFlightUrls = remember(browserLauncher, coroutineScope) { MutableStateFlow(emptySet<String>()) }
    val onOpenUrl: (String) -> Unit =
        remember(browserLauncher, coroutineScope, inFlightUrls) {
            { url ->
                if (isValidHttpsUrl(url) && inFlightUrls.tryAdmitUrl(url)) {
                    val launchJob =
                        try {
                            coroutineScope.launch {
                                try {
                                    val opened =
                                        withContext(Dispatchers.Default) {
                                            browserLauncher.openHttpsAsync(url)
                                        }
                                    if (!opened) {
                                        ZephyrLogger.warn(redactedLinkLaunchFailureMessage(url))
                                    }
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (failure: Exception) {
                                    ZephyrLogger.warn(redactedLinkLaunchFailureMessage(url), failure)
                                }
                            }
                        } catch (failure: Throwable) {
                            inFlightUrls.update { it - url }
                            throw failure
                        }
                    launchJob.invokeOnCompletion {
                        inFlightUrls.update { it - url }
                    }
                }
            }
        }
    val annotated = remember(text, linkColor, onOpenUrl) { text.withLinks(linkColor, onOpenUrl) }
    Text(
        text = annotated,
        modifier = modifier,
        style = MaterialTheme.typography.bodyMedium.copy(color = MaterialTheme.colorScheme.onSurface),
        maxLines = maxLines,
        overflow = TextOverflow.Ellipsis,
    )
}

private fun MutableStateFlow<Set<String>>.tryAdmitUrl(url: String): Boolean {
    while (true) {
        val current = value
        if (url in current) return false
        if (compareAndSet(current, current + url)) return true
    }
}

internal fun redactedLinkLaunchFailureMessage(url: String): String {
    val host =
        url
            .removePrefix("https://")
            .substringBefore('/')
            .substringBefore('?')
            .substringBefore('#')
            .takeIf { it.isNotBlank() && '@' !in it }
    return if (host != null) {
        "Unable to open validated link URL for host $host."
    } else {
        "Unable to open validated link URL."
    }
}

internal data class ContextAction(
    val label: String,
    val enabled: Boolean = true,
    val onClick: () -> Unit,
)

@Composable
@OptIn(ExperimentalComposeUiApi::class)
internal fun ContextActionArea(
    actions: List<ContextAction>,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    var offset by remember { mutableStateOf(DpOffset.Zero) }
    var anchorHeightPx by remember { mutableIntStateOf(0) }
    val latestDensity by rememberUpdatedState(LocalDensity.current)
    val latestActions by rememberUpdatedState(actions)
    LaunchedEffect(actions.isEmpty()) {
        if (actions.isEmpty()) {
            expanded = false
        }
    }
    Box(
        modifier =
            modifier
                .onSizeChanged { anchorHeightPx = it.height }
                .onPointerEvent(
                    eventType = PointerEventType.Press,
                    pass = PointerEventPass.Initial,
                ) { event ->
                    if (event.buttons.isSecondaryPressed && latestActions.isNotEmpty()) {
                        event.changes.firstOrNull()?.position?.let { position ->
                            offset =
                                with(latestDensity) {
                                    DpOffset(position.x.toDp(), (position.y - anchorHeightPx).toDp())
                                }
                        }
                        expanded = true
                        event.changes.forEach { it.consume() }
                    }
                },
    ) {
        content()
        if (actions.isNotEmpty()) {
            DropdownMenu(
                expanded = expanded,
                onDismissRequest = { expanded = false },
                offset = offset,
            ) {
                actions.forEach { action ->
                    DropdownMenuItem(
                        text = { Text(action.label) },
                        onClick = {
                            expanded = false
                            action.onClick()
                        },
                        enabled = action.enabled,
                    )
                }
            }
        }
    }
}

private val URL_LINK_PATTERN = Regex("""https?://[^\s)]+""")

private fun String.withLinks(
    linkColor: Color,
    onOpenUrl: (String) -> Unit,
): AnnotatedString =
    buildAnnotatedString {
        append(this@withLinks)
        URL_LINK_PATTERN.findAll(this@withLinks).forEach { match ->
            val trimmedUrl = match.value.trimEnd('.', ',')
            if (!isValidHttpsUrl(trimmedUrl)) return@forEach
            addLink(
                LinkAnnotation.Url(
                    url = trimmedUrl,
                    styles = TextLinkStyles(style = SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline)),
                    linkInteractionListener = LinkInteractionListener { onOpenUrl(trimmedUrl) },
                ),
                start = match.range.first,
                end = match.range.first + trimmedUrl.length,
            )
        }
    }

@Composable
internal fun AccordionHeader(
    title: String,
    count: Int,
    collapsed: Boolean,
    onClick: () -> Unit,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
    actionLeadingGlyph: String? = null,
    actionContentDescription: String? = null,
) {
    val metrics = LocalZephyrMetrics.current
    val rowShape = RoundedCornerShape(metrics.cornerRadius)
    var rowFocused by remember { mutableStateOf(false) }
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = metrics.controlHeight)
            .clip(rowShape)
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.8f))
            .border(
                width = if (rowFocused) 2.dp else 1.dp,
                color = if (rowFocused) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
                shape = rowShape,
            ).onFocusChanged { rowFocused = it.isFocused }
            .semantics { stateDescription = if (collapsed) "Collapsed" else "Expanded" }
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 11.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            if (collapsed) "›" else "⌄",
            modifier = Modifier.clearAndSetSemantics {},
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
        )
        Text(title, modifier = Modifier.weight(1f), fontWeight = FontWeight.SemiBold)
        Badge("$count")
        if (actionLabel != null && onAction != null) {
            var actionFocused by remember { mutableStateOf(false) }
            val actionShape = RoundedCornerShape(5.dp)
            Row(
                modifier =
                    Modifier
                        .heightIn(min = metrics.controlHeight)
                        .clip(actionShape)
                        .border(
                            width = 2.dp,
                            color = if (actionFocused) MaterialTheme.colorScheme.primary else Color.Transparent,
                            shape = actionShape,
                        ).onFocusChanged { actionFocused = it.isFocused }
                        .semantics { actionContentDescription?.let { contentDescription = it } }
                        .clickable(role = Role.Button, onClick = onAction)
                        .padding(horizontal = 7.dp, vertical = 3.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                actionLeadingGlyph?.let { glyph ->
                    Text(
                        glyph,
                        modifier = Modifier.clearAndSetSemantics {},
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                Text(
                    actionLabel,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
    }
}

@Composable
internal fun EmptyState(
    title: String,
    text: String,
    action: String? = null,
    onAction: (() -> Unit)? = null,
) {
    EmptyStateContent(title, text, action, onAction, actionBusy = false, actionEnabled = true)
}

/** An [EmptyState] whose call to action is disabled while busy or not [actionEnabled], showing progress while busy. */
@Composable
internal fun EmptyState(
    title: String,
    text: String,
    action: String,
    onAction: () -> Unit,
    actionBusy: Boolean,
    actionEnabled: Boolean = true,
) {
    EmptyStateContent(title, text, action, onAction, actionBusy, actionEnabled)
}

@Composable
private fun EmptyStateContent(
    title: String,
    text: String,
    action: String?,
    onAction: (() -> Unit)?,
    actionBusy: Boolean,
    actionEnabled: Boolean,
) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(
            modifier = Modifier.widthIn(max = 560.dp).padding(32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                "○",
                modifier = Modifier.clearAndSetSemantics {},
                style = MaterialTheme.typography.headlineMedium,
                color = MaterialTheme.colorScheme.primary,
            )
            Text(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
            Text(
                text,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            if (action != null && onAction != null) {
                Button(onClick = onAction, enabled = actionEnabled && !actionBusy, shape = MaterialTheme.shapes.small) {
                    if (actionBusy) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            ZephyrProgressIndicator(compact = true)
                            Text(action)
                        }
                    } else {
                        Text(action)
                    }
                }
            }
        }
    }
}

internal enum class InlineFeedbackTone {
    Neutral,
    Accent,
    Error,
}

@Composable
internal fun InlineFeedbackText(
    message: String,
    tone: InlineFeedbackTone = InlineFeedbackTone.Neutral,
    modifier: Modifier = Modifier,
) {
    Text(
        text = message,
        modifier = modifier.semantics { liveRegion = LiveRegionMode.Polite },
        style = MaterialTheme.typography.bodySmall,
        color =
            when (tone) {
                InlineFeedbackTone.Neutral -> MaterialTheme.colorScheme.onSurfaceVariant
                InlineFeedbackTone.Accent -> MaterialTheme.colorScheme.primary
                InlineFeedbackTone.Error -> MaterialTheme.colorScheme.error
            },
    )
}

@Composable
internal fun InlineFeedbackText(
    message: String,
    isError: Boolean,
    modifier: Modifier = Modifier,
) {
    InlineFeedbackText(
        message = message,
        tone = if (isError) InlineFeedbackTone.Error else InlineFeedbackTone.Neutral,
        modifier = modifier,
    )
}

internal fun Set<String>.updated(
    value: String,
    included: Boolean,
): Set<String> = if (included) this + value else this - value

@Composable
internal fun CandidateIcon(kind: CandidateKind) {
    val size = LocalZephyrMetrics.current.candidateIconSize
    Box(
        Modifier.size(size).clip(MaterialTheme.shapes.medium).background(MaterialTheme.colorScheme.primaryContainer),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painter = painterResource(if (kind == CandidateKind.Jdk) Res.drawable.ic_jdk else Res.drawable.ic_sdk),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onPrimaryContainer,
            modifier = Modifier.size(24.dp),
        )
    }
}

internal enum class BadgeTone {
    Neutral,
    Primary,
    Success,
    Warning,
    Error,
}

internal fun badgeSymbol(tone: BadgeTone): String? =
    when (tone) {
        BadgeTone.Neutral -> null
        BadgeTone.Primary -> "◆"
        BadgeTone.Success -> "✓"
        BadgeTone.Warning -> "!"
        BadgeTone.Error -> "×"
    }

internal fun badgeToneLabel(tone: BadgeTone): String? =
    when (tone) {
        BadgeTone.Neutral -> null
        BadgeTone.Primary -> "Highlighted"
        BadgeTone.Success -> "Success"
        BadgeTone.Warning -> "Attention"
        BadgeTone.Error -> "Error"
    }

@Composable
internal fun Badge(
    text: String,
    tone: BadgeTone = BadgeTone.Neutral,
) {
    val background =
        when (tone) {
            BadgeTone.Neutral -> MaterialTheme.colorScheme.secondaryContainer
            BadgeTone.Primary -> MaterialTheme.colorScheme.primaryContainer
            BadgeTone.Success -> LocalZephyrColors.current.successContainer
            BadgeTone.Warning -> LocalZephyrColors.current.warningContainer
            BadgeTone.Error -> MaterialTheme.colorScheme.errorContainer
        }
    val foreground =
        when (tone) {
            BadgeTone.Neutral -> MaterialTheme.colorScheme.onSecondaryContainer
            BadgeTone.Primary -> MaterialTheme.colorScheme.onPrimaryContainer
            BadgeTone.Success -> LocalZephyrColors.current.onSuccess
            BadgeTone.Warning -> LocalZephyrColors.current.onWarning
            BadgeTone.Error -> MaterialTheme.colorScheme.onErrorContainer
        }
    val toneLabel = badgeToneLabel(tone)
    Row(
        modifier =
            Modifier
                .clip(RoundedCornerShape(8.dp))
                .background(background)
                .padding(horizontal = 8.dp, vertical = 4.dp)
                .semantics(mergeDescendants = true) {
                    contentDescription = toneLabel?.let { "$it: $text" } ?: text
                },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        badgeSymbol(tone)?.let { symbol ->
            Text(
                symbol,
                modifier = Modifier.clearAndSetSemantics {},
                color = foreground,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Bold,
            )
        }
        Text(text, color = foreground, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Medium)
    }
}

@Composable
internal fun CodeBlock(text: String) {
    SelectionContainer {
        Text(
            text,
            modifier =
                Modifier
                    .fillMaxWidth()
                    .clip(MaterialTheme.shapes.small)
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant, MaterialTheme.shapes.small)
                    .padding(16.dp),
            color = MaterialTheme.colorScheme.onSurface,
            style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
        )
    }
}

@Immutable
internal data class MessageOverlayModel(
    val eventId: Long,
    val severity: ActivitySeverity,
    val message: String,
    val action: ActivityAction? = null,
)

internal fun ZephyrUiState.Ready.toMessageOverlayModel(): MessageOverlayModel? {
    val event = activityEvents.firstOrNull { !it.acknowledged }
    val legacyMessage = errorMessage ?: lastOutcome
    val message = event?.message ?: legacyMessage ?: return null
    val eventId = event?.id ?: LEGACY_MESSAGE_EVENT_ID
    val severity = event?.severity ?: if (errorMessage != null) ActivitySeverity.Error else ActivitySeverity.Info
    return MessageOverlayModel(
        eventId = eventId,
        severity = severity,
        message = message,
        action = event?.action,
    )
}

@Composable
internal fun MessageOverlay(
    state: ZephyrUiState.Ready,
    onDismiss: (Long) -> Unit,
    onAction: (ActivityAction) -> Unit,
    modifier: Modifier = Modifier,
) {
    MessageOverlay(
        model = state.toMessageOverlayModel(),
        onDismiss = onDismiss,
        onAction = onAction,
        modifier = modifier,
    )
}

/**
 * Shows the newest unacknowledged message as a toast.
 *
 * [onDismissedWhileFocused] runs after [onDismiss] when the toast held keyboard focus, so the caller can move focus
 * somewhere that survives the toast leaving composition.
 */
@Composable
internal fun MessageOverlay(
    model: MessageOverlayModel?,
    onDismiss: (Long) -> Unit,
    onAction: (ActivityAction) -> Unit,
    modifier: Modifier = Modifier,
    onDismissedWhileFocused: () -> Unit = {},
) {
    if (model == null) return
    var hasFocus by remember { mutableStateOf(false) }
    val latestOnDismiss by rememberUpdatedState(onDismiss)
    val latestOnDismissedWhileFocused by rememberUpdatedState(onDismissedWhileFocused)
    val dismiss: (Long, Boolean) -> Unit = { eventId, wasFocused ->
        latestOnDismiss(eventId)
        if (wasFocused) latestOnDismissedWhileFocused()
    }
    LaunchedEffect(model.eventId, model.severity, model.message, hasFocus) {
        // A focused toast stays until the user acts on it; the timer restarts once focus leaves.
        if (model.severity != ActivitySeverity.Error && !hasFocus) {
            delay(10_000)
            dismiss(model.eventId, hasFocus)
        }
    }
    val tone =
        when (model.severity) {
            ActivitySeverity.Error -> MaterialTheme.colorScheme.error
            ActivitySeverity.Warning -> LocalZephyrColors.current.warning
            ActivitySeverity.Info -> LocalZephyrColors.current.info
            ActivitySeverity.Success -> LocalZephyrColors.current.success
        }
    val metrics = LocalZephyrMetrics.current
    Box(
        modifier
            .fillMaxSize()
            .padding(start = 16.dp, top = 16.dp, end = 16.dp, bottom = metrics.statusBarHeight + 8.dp)
            .onFocusChanged { hasFocus = it.hasFocus }
            .onPreviewKeyEvent { event ->
                if (event.type == KeyEventType.KeyDown && event.key == Key.Escape && hasFocus) {
                    dismiss(model.eventId, hasFocus)
                    true
                } else {
                    false
                }
            },
        contentAlignment = Alignment.BottomEnd,
    ) {
        Column(
            Modifier
                .widthIn(max = 520.dp)
                .clip(MaterialTheme.shapes.large)
                .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                .border(1.dp, tone, MaterialTheme.shapes.large)
                .semantics { liveRegion = LiveRegionMode.Polite }
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(model.severity.label, color = tone, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
            Text(model.message, color = MaterialTheme.colorScheme.onSurface, maxLines = 5, overflow = TextOverflow.Ellipsis)
            FlowRow(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                model.action?.let { action ->
                    TextButton(
                        onClick = {
                            val wasFocused = hasFocus
                            onAction(action)
                            dismiss(model.eventId, wasFocused)
                        },
                    ) { Text(action.label) }
                }
                TextButton(onClick = { dismiss(model.eventId, hasFocus) }) { Text("Dismiss") }
            }
        }
    }
}

internal const val LEGACY_MESSAGE_EVENT_ID = Long.MIN_VALUE

private fun <T> batchStepProgress(
    items: List<T>,
    statusOf: (T) -> BatchItemStatus,
    verb: String,
): String? {
    if (items.none { statusOf(it) == BatchItemStatus.Running }) return null
    val completed = items.count { statusOf(it).isFinished }
    return "$verb ${completed + 1} of ${items.size}"
}

internal fun ZephyrUiState.Ready.busyLabel(): String? =
    batchStepProgress(batchUninstallProgress, { it.status }, "Uninstalling version")
        ?: batchStepProgress(batchInstallProgress, { it.status }, "Installing toolchain item")
        ?: batchStepProgress(snapshotRestoreProgress, { it.status }, "Restoring snapshot step")
        ?: batchStepProgress(updateActivationProgress, { it.status }, "Activating update step")
        ?: when {
            localOnlyScanInProgress -> {
                localOnlyScanProgress?.let {
                    "Scanning local-only versions: ${it.completed} of ${it.total} completed" +
                        if (it.activeCandidates.isEmpty()) "" else "; active ${it.activeCandidates.joinToString()}"
                } ?: "Scanning local-only versions"
            }

            storageScanInProgress -> {
                "Measuring installed payloads"
            }

            isCatalogLoading -> {
                "Loading SDKMAN catalog"
            }

            detailLoadingCandidate != null -> {
                "Loading package details"
            }

            journalExportInProgress -> {
                "Exporting operation journal"
            }

            diagnosticsExportInProgress -> {
                "Exporting support bundle"
            }

            transactionPreviewLoading -> {
                "Calculating disk impact"
            }

            isRefreshing -> {
                "Refreshing SDKMAN state"
            }

            else -> {
                null
            }
        }

@Immutable
internal data class BusyOverlayModel(
    val label: String?,
)

internal fun ZephyrUiState.Ready.toBusyOverlayModel(): BusyOverlayModel = BusyOverlayModel(busyLabel())

@Composable
internal fun BusyOverlay(state: ZephyrUiState.Ready) {
    BusyOverlay(state.toBusyOverlayModel())
}

@Composable
internal fun BusyOverlay(model: BusyOverlayModel) {
    val label = model.label ?: return
    Box(
        Modifier.fillMaxSize().padding(top = LocalZephyrMetrics.current.toolbarHeight + 12.dp),
        contentAlignment = Alignment.TopCenter,
    ) {
        Row(
            Modifier
                .widthIn(max = 560.dp)
                .clip(MaterialTheme.shapes.large)
                .background(MaterialTheme.colorScheme.surface)
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, MaterialTheme.shapes.large)
                .semantics { liveRegion = LiveRegionMode.Polite }
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            ZephyrProgressIndicator(compact = true)
            Text(label, style = MaterialTheme.typography.labelMedium)
        }
    }
}
