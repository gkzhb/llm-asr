package org.llmasr.minimal

import android.view.View
import android.view.ViewGroup
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.window.PopupProperties
import org.llmasr.minimal.ime.ImePanelGeometry

@Composable
internal fun ImePanelContent(voice: ImeVoiceUi, history: ImeHistoryUi?, floating: Boolean,
                             dragHandle: View, leftGrip: View, rightGrip: View) {
    AppScreen.AppMaterial {
        Surface(color = MaterialTheme.colorScheme.surface) {
            // Keep physical key order from the old keyboard, independent of the editor direction.
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                SubcomposeLayout(Modifier.fillMaxWidth()) { constraints ->
                    // Docked history takes the current ordinary view's height under the same specs.
                    // Measure without placing: no hidden keyboard semantics, touch targets or popup.
                    val ordinary = if (history == null || !floating) subcompose("voice") {
                        VoicePanel(voice, active = history == null, floating, dragHandle, leftGrip, rightGrip)
                    }.single().measure(constraints) else null
                    val shown = if (history == null) requireNotNull(ordinary) else subcompose("history") {
                        HistoryPanel(history)
                    }.single().measure(if (ordinary == null) constraints else
                        constraints.copy(minHeight = ordinary.height, maxHeight = ordinary.height))
                    layout(shown.width, shown.height) { shown.placeRelative(0, 0) }
                }
            }
        }
    }
}

@Composable
private fun VoicePanel(voice: ImeVoiceUi, active: Boolean, floating: Boolean,
                       dragHandle: View, leftGrip: View, rightGrip: View) {
    Column(Modifier.fillMaxWidth().then(if (floating) Modifier.fillMaxHeight() else Modifier)) {
        Row(Modifier.fillMaxWidth().height(ImePanelGeometry.HEADER_DP.dp), verticalAlignment = Alignment.CenterVertically) {
            for (tool in voice.tools) PanelIconButton(tool, Modifier.weight(1f))
        }
        Column(Modifier.weight(1f, fill = floating).fillMaxWidth().verticalScroll(rememberScrollState()).padding(8.dp)) {
            Text(voice.status, Modifier.padding(8.dp), style = MaterialTheme.typography.bodyMedium)
            voice.observation?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
            Surface(Modifier.fillMaxWidth().height(72.dp), color = MaterialTheme.colorScheme.surfaceVariant) {
                Text(voice.preview, Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(8.dp),
                    style = MaterialTheme.typography.bodyLarge)
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                for (action in voice.editing) LabelKey(action, Modifier.weight(1f))
            }
            LanguageKey(voice, active)
        }
        Row(Modifier.fillMaxWidth().height(ImePanelGeometry.PRIMARY_DP.dp), verticalAlignment = Alignment.CenterVertically) {
            for (action in voice.actions) LabelKey(action, Modifier.weight(1f))
        }
        if (floating) Row(Modifier.fillMaxWidth().height(ImePanelGeometry.FOOTER_DP.dp)) {
            Grip(leftGrip, ImeIcon.RESIZE_LEFT, Modifier.width(48.dp))
            Grip(dragHandle, ImeIcon.GRIP, Modifier.weight(1f))
            Grip(rightGrip, ImeIcon.RESIZE_RIGHT, Modifier.width(48.dp))
        }
    }
}

@Composable
private fun LanguageKey(voice: ImeVoiceUi, active: Boolean) {
    // Closing/reopening the panel or switching editor never restores a popup or a private value.
    var expanded by remember(active, voice.editorIdentity) { mutableStateOf(false) }
    val labels = listOf("中文", "英语", "自动")
    Box {
        TextButton(onClick = { expanded = true }, enabled = voice.languageEnabled,
            modifier = Modifier.heightIn(min = 48.dp).semantics { contentDescription = "转写语言" }) {
            Text(labels[voice.language])
        }
        DropdownMenu(expanded = active && expanded && voice.languageEnabled, onDismissRequest = { expanded = false },
            properties = PopupProperties(focusable = true)) {
            labels.forEachIndexed { index, label ->
                DropdownMenuItem(text = { Text(label) }, onClick = { expanded = false; voice.chooseLanguage(index) })
            }
        }
    }
}

@Composable
private fun PanelIconButton(action: ImeKey, modifier: Modifier = Modifier, filled: Boolean = false) {
    val target = modifier.height(48.dp).semantics { contentDescription = action.description }
    if (filled) FilledIconButton(onClick = action.run, enabled = action.enabled, modifier = target) { Glyph(action.icon) }
    else IconButton(onClick = action.run, enabled = action.enabled, modifier = target) { Glyph(action.icon) }
}

@Composable
private fun LabelKey(action: ImeKey, modifier: Modifier) {
    TextButton(onClick = action.run, enabled = action.enabled,
        modifier = modifier.heightIn(min = 48.dp).semantics { contentDescription = action.description }) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Glyph(action.icon)
            Text(action.label, maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center,
                style = MaterialTheme.typography.labelSmall)
        }
    }
}

@Composable
private fun Grip(handle: View, icon: ImeIcon, modifier: Modifier) {
    // The graphic is Compose. The transparent View routes native window gestures and accessibility
    // to ImePanelWindow in screen coordinates, even while the window itself moves under a pointer.
    Box(modifier.fillMaxHeight(), contentAlignment = Alignment.Center) {
        Glyph(icon)
        AndroidView(factory = { handle }, modifier = Modifier.matchParentSize(), onRelease = { bridge ->
            // AndroidViewHolder does not remove its child on release. This bridge belongs to
            // the window adapter and is reused after leaving history or redocking.
            (bridge.parent as? ViewGroup)?.removeView(bridge)
        })
    }
}

@Composable
private fun HistoryPanel(history: ImeHistoryUi) {
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().height(ImePanelGeometry.HEADER_DP.dp).padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            PanelIconButton(history.back, Modifier.width(48.dp))
            Text("历史记录", Modifier.weight(1f).padding(horizontal = 8.dp).semantics { heading() },
                style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            PanelIconButton(history.clear, Modifier.width(48.dp), filled = true)
        }
        val scroll = rememberScrollState()
        Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(scroll).padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)) {
            for (pair in history.cards.chunked(2)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    for (card in pair) key(card.entry.id, history.bodyVersion) { HistoryCard(card, history.menu) }
                    if (pair.size == 1) Spacer(Modifier.weight(1f))
                }
            }
            history.message?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun RowScope.HistoryCard(card: ImeHistoryCardUi, menu: ImeHistoryMenuUi?) {
    var travel by remember { mutableFloatStateOf(0f) }
    var dragging by remember { mutableStateOf(false) }
    val latestRemove by rememberUpdatedState(card.remove)
    val translation by animateFloatAsState(travel, if (dragging) snap() else tween(160), label = "history swipe")
    Box(Modifier.weight(1f).clipToBounds().swipeHistory(card.enabled && menu == null, { latestRemove() }) { x, active ->
        travel = x; dragging = active
    }) {
        Surface(Modifier.fillMaxWidth().heightIn(min = 48.dp).graphicsLayer { translationX = translation }
            .combinedClickable(enabled = card.enabled && menu == null, role = Role.Button,
                onLongClickLabel = "复制、编辑或删除此条文字历史", onLongClick = card.more, onClick = card.insert)
            .semantics {
                contentDescription = "输入第${card.number}条文字历史：${card.entry.originalText}；长按可复制、编辑或删除"
                if (card.enabled && menu == null) customActions = listOf(CustomAccessibilityAction("复制、编辑或删除此条文字历史") { card.more(); true })
            }, shape = MaterialTheme.shapes.small, color = MaterialTheme.colorScheme.surfaceVariant) {
            Text(card.entry.originalText, Modifier.padding(8.dp), style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.Center)
        }
        if (menu != null && menu.entryId == card.entry.id) key(menu.epoch) {
            DropdownMenu(expanded = true, onDismissRequest = menu.dismiss, modifier = Modifier.widthIn(max = 208.dp),
                properties = PopupProperties(focusable = false, clippingEnabled = true)) {
                for ((label, action) in menu.options) DropdownMenuItem(text = { Text(label) }, onClick = action)
            }
        }
    }
}

/** Observe in the stationary slot, not in the translated card. Vertical scroll stays with its parent. */
private fun Modifier.swipeHistory(enabled: Boolean, onRemove: () -> Unit, move: (Float, Boolean) -> Unit) =
    if (!enabled) this else pointerInput(Unit) {
        val boundary = maxOf(48.dp.toPx(), viewConfiguration.touchSlop * 3)
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            val policy = ImeCardGesture(viewConfiguration.touchSlop, boundary)
            if (policy.cancelPointerSet(currentEvent.changes.size, currentEvent.changes.singleOrNull()?.id == down.id)) {
                currentEvent.changes.forEach { it.consume() }
                return@awaitEachGesture
            }
            var remove = false
            try {
                do {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val tracked = event.changes.singleOrNull()?.takeIf { it.id == down.id }
                    if (policy.cancelPointerSet(event.changes.size, tracked != null)) {
                        // Cancel the downstream combinedClickable's tap AND long-press before its
                        // Main pass. awaitEachGesture drains until all contacts are released.
                        event.changes.forEach { it.consume() }
                        break
                    }
                    if (tracked == null || tracked.isConsumed) break
                    val delta = tracked.position - down.position
                    val result = policy.update(delta.x, delta.y, released = !tracked.pressed)
                    if (result == ImeCardGesture.Result.DRAG || result == ImeCardGesture.Result.REMOVE ||
                        result == ImeCardGesture.Result.CANCEL_UP) tracked.consume()
                    if (result == ImeCardGesture.Result.DRAG) {
                        val limit = size.width * 0.8f
                        move(delta.x.coerceIn(-limit, limit), true)
                    }
                    remove = result == ImeCardGesture.Result.REMOVE
                } while (tracked.pressed)
            } finally { move(0f, false) }
            if (remove) onRemove()
        }
    }

@Composable
private fun Glyph(icon: ImeIcon) {
    val color = androidx.compose.material3.LocalContentColor.current
    Canvas(Modifier.size(24.dp)) {
        scale(size.width / 24f, size.height / 24f, pivot = Offset.Zero) {
            fun line(x: Int, y: Int, ex: Int, ey: Int) = drawLine(color, Offset(x.toFloat(), y.toFloat()),
                Offset(ex.toFloat(), ey.toFloat()), strokeWidth = 2f, cap = StrokeCap.Round)
            fun path(vararg xy: Int) { for (i in 0 until xy.size - 2 step 2) line(xy[i], xy[i + 1], xy[i + 2], xy[i + 3]) }
            fun rect(x: Int, y: Int, w: Int, h: Int) = drawRect(color, Offset(x.toFloat(), y.toFloat()), Size(w.toFloat(), h.toFloat()), style = Stroke(2f))
            when (icon) {
                ImeIcon.MIC -> { drawRoundRect(color, Offset(9f, 2f), Size(6f, 13f), androidx.compose.ui.geometry.CornerRadius(3f)); path(5, 10, 5, 14, 8, 18, 12, 19, 16, 18, 19, 14, 19, 10); line(12, 19, 12, 22); line(8, 22, 16, 22) }
                ImeIcon.STOP -> drawRect(color, Offset(5f, 5f), Size(14f, 14f))
                ImeIcon.CROSS -> { line(5, 5, 19, 19); line(5, 19, 19, 5) }
                ImeIcon.CHECK -> path(3, 12, 9, 18, 21, 5)
                ImeIcon.SETTINGS -> { drawCircle(color, 7f, Offset(12f, 12f), style = Stroke(2f)); drawCircle(color, 2.5f, Offset(12f, 12f), style = Stroke(2f)); line(12, 2, 12, 5); line(12, 19, 12, 22); line(2, 12, 5, 12); line(19, 12, 22, 12) }
                ImeIcon.BACK, ImeIcon.PREVIOUS -> path(11, 5, 4, 12, 11, 19, 4, 12, 20, 12)
                ImeIcon.KEYBOARD -> { rect(2, 5, 20, 14); for (x in 6..18 step 4) { line(x, 9, x, 9); line(x, 12, x, 12) }; line(7, 15, 17, 15) }
                ImeIcon.HISTORY -> { drawCircle(color, 9f, Offset(12f, 12f), style = Stroke(2f)); path(12, 6, 12, 12, 17, 15) }
                ImeIcon.FLOAT -> { rect(3, 4, 18, 16); rect(7, 10, 10, 6) }
                ImeIcon.DOCK -> { rect(3, 4, 18, 16); line(4, 15, 20, 15) }
                ImeIcon.ENTER -> path(20, 5, 20, 14, 4, 14, 9, 9, 4, 14, 9, 19)
                ImeIcon.DELETE_ALL -> { line(4, 6, 20, 6); line(9, 3, 15, 3); path(6, 6, 7, 21, 17, 21, 18, 6); line(10, 10, 10, 17); line(14, 10, 14, 17) }
                ImeIcon.GRIP -> { line(4, 10, 20, 10); line(4, 14, 20, 14) }
                ImeIcon.RESIZE_LEFT -> { line(4, 4, 20, 20); line(4, 10, 14, 20) }
                ImeIcon.RESIZE_RIGHT -> { line(4, 20, 20, 4); line(10, 20, 20, 10) }
            }
        }
    }
}
