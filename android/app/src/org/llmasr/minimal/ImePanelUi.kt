package org.llmasr.minimal

import android.content.Context
import android.view.View
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.AndroidUiDispatcher
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.llmasr.minimal.ime.ImeHistory

/** A non-persisted projection of the current service state, not an owner of editor or history data. */
internal typealias ImeIcon = ImePanelUi.ImeIcon
internal typealias ImeKey = ImePanelUi.ImeKey
internal typealias ImeVoiceUi = ImePanelUi.ImeVoiceUi
internal typealias ImeHistoryCardUi = ImePanelUi.ImeHistoryCardUi
internal typealias ImeHistoryMenuUi = ImePanelUi.ImeHistoryMenuUi
internal typealias ImeHistoryUi = ImePanelUi.ImeHistoryUi

/** View-tree owners for the IME window only. No saved-state Bundle ever leaves this view. */
internal class ImePanelUi(context: Context) {
    enum class ImeIcon { MIC, STOP, CROSS, CHECK, SETTINGS, PREVIOUS, KEYBOARD, HISTORY, FLOAT, DOCK, ENTER, BACK, DELETE_ALL, GRIP, RESIZE_LEFT, RESIZE_RIGHT }
    data class ImeKey(val description: String, val icon: ImeIcon, val label: String = "",
                               val enabled: Boolean = true, val run: () -> Unit = {})
    data class ImeVoiceUi(val tools: List<ImeKey>, val status: String, val observation: String?, val preview: String,
                                  val editing: List<ImeKey>, val language: Int, val chooseLanguage: (Int) -> Unit,
                                  val languageEnabled: Boolean, val actions: List<ImeKey>, val editorIdentity: Long)
    data class ImeHistoryCardUi(val entry: ImeHistory, val number: Int, val enabled: Boolean,
                                        val insert: () -> Unit, val more: () -> Unit, val remove: () -> Unit)
    data class ImeHistoryMenuUi(val epoch: Long, val entryId: String, val dismiss: () -> Unit,
                                        val options: List<Pair<String, () -> Unit>>)
    data class ImeHistoryUi(val bodyVersion: Long, val message: String?, val cards: List<ImeHistoryCardUi>,
                                    val back: ImeKey, val clear: ImeKey, val menu: ImeHistoryMenuUi?)

    private val owner = PanelOwner()
    // Compose's default window recomposer searches from an ancestor outside this keyboard.
    // Give this view its own main-thread recomposer instead of tagging the system dialog/decor.
    private val uiContext = AndroidUiDispatcher.CurrentThread
    private val recomposer = Recomposer(uiContext)
    private val recomposition = CoroutineScope(uiContext).launch { recomposer.runRecomposeAndApplyChanges() }
    private var state by mutableStateOf<PanelState?>(null)
    private var released = false
    val dragHandle = grip(context, "拖动悬浮输入法，可使用无障碍移动操作")
    val leftGrip = grip(context, "从左下角调整悬浮输入法大小")
    val rightGrip = grip(context, "从右下角调整悬浮输入法大小")
    val view: View = ComposeView(context).apply {
        setViewTreeLifecycleOwner(owner)
        setViewTreeSavedStateRegistryOwner(owner)
        setParentCompositionContext(recomposer)
        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
        setContent {
            state?.let { ImePanelContent(it.voice, it.history, it.floating, dragHandle, leftGrip, rightGrip) }
        }
    }
    fun publish(voice: ImeVoiceUi, history: ImeHistoryUi?, floating: Boolean) {
        if (!released) state = PanelState(voice, history, floating)
    }
    fun clear() { state = null }
    fun release() {
        released = true
        clear()
        (view as ComposeView).disposeComposition()
        recomposer.cancel()
        recomposition.cancel()
        owner.finish()
    }
    private class PanelOwner : SavedStateRegistryOwner {
        private val registry = LifecycleRegistry(this)
        private val savedState = SavedStateRegistryController.create(this)
        override val lifecycle: Lifecycle get() = registry
        override val savedStateRegistry get() = savedState.savedStateRegistry
        init {
            savedState.performAttach()
            savedState.performRestore(null)
            registry.currentState = Lifecycle.State.RESUMED
        }
        fun finish() { registry.currentState = Lifecycle.State.DESTROYED }
    }
    private data class PanelState(val voice: ImeVoiceUi, val history: ImeHistoryUi?, val floating: Boolean)
    private fun grip(context: Context, description: String) = View(context).apply {
        isSaveEnabled = false
        contentDescription = description
        tooltipText = description
        isFocusable = true
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
    }
}
