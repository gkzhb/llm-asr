package org.llmasr.minimal

import android.app.Activity
import android.view.View
import android.widget.EditText
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.launch

/** Java-facing page renderer. Activities retain intent/lifecycle authority and publish snapshots. */
class AppScreen @JvmOverloads constructor(activity: Activity, private val dialog: Boolean = false) {
    companion object {
        private val Light = lightColorScheme(primary = Color(0xFF365761), onPrimary = Color.White)
        private val Dark = darkColorScheme(primary = Color(0xFFA5CEDA), onPrimary = Color(0xFF08343E))

        @Composable
        internal fun AppMaterial(content: @Composable () -> Unit) {
            MaterialTheme(colorScheme = if (isSystemInDarkTheme()) Dark else Light, content = content)
        }
    }

    internal sealed interface PageItem {
        data class TextLine(val value: String, val heading: Boolean, val copyable: Boolean) : PageItem
        data class Action(val label: String, val enabled: Boolean, val emphasis: Boolean, val run: Runnable) : PageItem
        data class Disclosure(val label: String, val text: String) : PageItem
        data class Choice(val label: String, val checked: Boolean, val enabled: Boolean, val run: Runnable)
        data class ChooseOne(val values: List<Choice>) : PageItem
        data class BoolSetting(val choice: AppGraph.RecordingChoice, val state: AppGraph.RecordingChoiceState,
            val enabled: Boolean, val change: java.util.function.Consumer<Boolean>, val retry: Runnable) : PageItem
        data class LocalToggle(val label: String, val checked: Boolean, val enabled: Boolean,
            val change: java.util.function.Consumer<Boolean>) : PageItem
        data class PlatformEditor(val view: EditText, val ready: Runnable) : PageItem
        data class ScrollEnd(val label: String) : PageItem
    }

    class Page(private val identity: String) {
        internal val id get() = identity
        private val content = ArrayList<PageItem>()
        internal fun snapshot(): List<PageItem> = content.toList()
        fun title(value: String) { content += PageItem.TextLine(value, heading = true, copyable = false) }
        fun text(value: String) { if (value.isNotEmpty()) content += PageItem.TextLine(value, heading = false, copyable = false) }
        fun selection(value: String) { if (value.isNotEmpty()) content += PageItem.TextLine(value, heading = false, copyable = true) }
        fun action(label: String, enabled: Boolean, run: Runnable) { content += PageItem.Action(label, enabled, true, run) }
        fun secondary(label: String, enabled: Boolean, run: Runnable) { content += PageItem.Action(label, enabled, false, run) }
        fun disclosure(label: String, text: String) { content += PageItem.Disclosure(label, text) }
        fun choices(labels: Array<String>, selected: Int, enabled: Boolean, select: java.util.function.IntConsumer) {
            content += PageItem.ChooseOne(labels.mapIndexed { index, label ->
                PageItem.Choice(label, selected == index, enabled, Runnable { select.accept(index) })
            })
        }
        fun setting(choice: AppGraph.RecordingChoice, state: AppGraph.RecordingChoiceState, enabled: Boolean,
            change: java.util.function.Consumer<Boolean>, retry: Runnable) {
            content += PageItem.BoolSetting(choice, state, enabled, change, retry)
        }
        fun localToggle(label: String, checked: Boolean, enabled: Boolean, change: java.util.function.Consumer<Boolean>) {
            content += PageItem.LocalToggle(label, checked, enabled, change)
        }
        // Only editor contents that rely on the platform InputConnection use View interop.
        fun editor(view: EditText, ready: Runnable) { content += PageItem.PlatformEditor(view, ready) }
        fun scrollEnd(label: String) { content += PageItem.ScrollEnd(label) }
    }

    private data class Snapshot(val id: String, val items: List<PageItem>)
    private var current by mutableStateOf(Snapshot("initial", emptyList()))
    val view: View = ComposeView(activity).apply {
        isSaveEnabled = false
        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
        setContent { AppMaterial { PageContent(current) } }
    }

    fun show(page: Page) { current = Snapshot(page.id, page.snapshot()) }

    @Composable
    private fun PageContent(page: Snapshot) {
        val container = if (dialog) Modifier.fillMaxWidth() else Modifier.fillMaxSize()
        val scheme = MaterialTheme.colorScheme
        Surface(container, color = if (dialog) Color.Transparent else scheme.surface, contentColor = scheme.onSurface) {
            key(page.id) {
                val scroll = rememberScrollState()
                val scope = rememberCoroutineScope()
                Column(container.verticalScroll(scroll).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    for (item in page.items) key(identity(item)) {
                        if (item is PageItem.ScrollEnd) PageAction(item.label, true, false) {
                            scope.launch { scroll.scrollTo(scroll.maxValue) }
                        } else Render(item)
                    }
                }
            }
        }
    }

    private fun identity(item: PageItem): Any = when (item) {
        is PageItem.Disclosure -> item.label
        is PageItem.Action -> item.label
        is PageItem.BoolSetting -> item.choice
        is PageItem.LocalToggle -> item.label
        is PageItem.PlatformEditor -> item.view
        else -> item.javaClass
    }

    @Composable
    private fun Render(item: PageItem) {
        when (item) {
            is PageItem.TextLine -> ReadableEditorContent { TextLine(item) }
            is PageItem.Action -> ReadableEditorContent(padding = false) {
                PageAction(item.label, item.enabled, item.emphasis, item.run::run)
            }
            is PageItem.Disclosure -> {
                var open by remember { mutableStateOf(false) }
                TextButton(onClick = { open = !open }, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(if (open) "收起：${item.label}" else item.label)
                }
                if (open) Text(item.text)
            }
            is PageItem.ChooseOne -> Column(Modifier.selectableGroup()) {
                for (choice in item.values) {
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .selectable(choice.checked, choice.enabled, Role.RadioButton, choice.run::run),
                        verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(choice.checked, onClick = null, enabled = choice.enabled)
                        Text(choice.label, Modifier.padding(start = 12.dp))
                    }
                }
            }
            is PageItem.BoolSetting -> RecordingSetting(item)
            is PageItem.LocalToggle -> ToggleRow(item.label, item.checked, item.enabled, item.change::accept)
            is PageItem.PlatformEditor -> {
                val foreground = MaterialTheme.colorScheme.onSurface.toArgb()
                Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium) {
                    AndroidView(factory = { item.view.also { view -> view.post(item.ready) } }, modifier = Modifier.fillMaxWidth().padding(8.dp),
                        update = { field -> ImeTextEditActivity.colorEditor(field, foreground) })
                }
            }
            is PageItem.ScrollEnd -> Unit // The owning viewport renders this action.
        }
    }

    @Composable
    private fun ReadableEditorContent(padding: Boolean = true, content: @Composable () -> Unit) {
        if (dialog) Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium) {
            Box(if (padding) Modifier.padding(8.dp) else Modifier) { content() }
        } else content()
    }

    @Composable
    private fun TextLine(item: PageItem.TextLine) {
        when {
            item.heading -> Text(item.value, Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineSmall)
            item.copyable -> SelectionContainer { Text(item.value) }
            else -> Text(item.value)
        }
    }

    @Composable
    private fun PageAction(label: String, enabled: Boolean, emphasis: Boolean, onclick: () -> Unit) {
        val modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
        if (emphasis) Button(onClick = onclick, enabled = enabled, modifier = modifier) { Text(label) }
        else OutlinedButton(onClick = onclick, enabled = enabled, modifier = modifier) { Text(label) }
    }

    @Composable
    private fun ToggleRow(label: String, checked: Boolean, enabled: Boolean, change: (Boolean) -> Unit) {
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .toggleable(checked, enabled, Role.Switch, onValueChange = change),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(label, Modifier.weight(1f))
            Switch(checked, onCheckedChange = null, enabled = enabled)
        }
    }

    @Composable
    private fun RecordingSetting(item: PageItem.BoolSetting) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            ToggleRow(item.choice.label, item.state.effective, item.enabled, item.change::accept)
            Text(item.state.message, style = MaterialTheme.typography.bodySmall)
            item.state.retry?.let { target ->
                PageAction("重试${item.choice.action(target)}", item.enabled, false, item.retry::run)
            }
        }
    }
}
