import android.inputmethodservice.InputMethodService
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.InputConnection
import org.llmasr.minimal.ime.ImeSession

/** Current Service protocol, Kotlin-only. Legacy floating Java geometry callers stay immutable. */
object ImeFloatingCurrentContract {
    private fun check(ok: Boolean, diagnostic: String) { if (!ok) throw AssertionError(diagnostic) }
    private fun key(f: NextAppContractTest.ImeFixture, label: String) = f.key(label)
    private fun event(a: Int, id: Int, x: Float, y: Float): MotionEvent = ImeFloatingContractTest.event(a,id,x,y)
    @JvmStatic fun contract() {
        for (api in intArrayOf(29,35)) NextAppContractTest.ImeFixture().use { f ->
            val stage = f.root
            val panel = stage.getChildAt(0)
            val handle = ImeFloatingContractTest.grip(f,0)
            val w = f.service.window.window
            val background = w.background
            val session = NextAppContractTest.field(f.service,"session") as ImeSession
            val reads = f.service.connectionReads
            val captures = f.captures
            val writes = f.writes
            check(!stage.clickable && !stage.focusable,"transparent stage must not intercept focus or outside clicks")
            ImeFloatingContractTest.configure(f,api)
            check(w.height == -1 && w.background !== background,"floating stage requests full height and transparent background")
            val insets = InputMethodService.Insets()
            f.service.onComputeInsets(insets)
            check(insets.contentTopInsets == 700 && insets.visibleTopInsets == 700,"float must report zero bottom occlusion")
            check(insets.touchableInsets == 3 && insets.touchableRegion.contains(panel.translationX.toInt()+12,panel.translationY.toInt()+18) &&
                !insets.touchableRegion.contains(1,1),"outside panel must not be touchable")
            check(if (api < 30) w.decor.rootInsets.requested == 0 else w.decor.rootInsets.requested == (1 or 2),
                "must use system bars cutout not own IME or horizontal gesture inset")
            check(handle.touch != null && key(f,"停靠输入法") != null,"handle is bound and dock action is projected")
            check(NextAppContractTest.voice(f.service).tools.size == 5,"single toolbar projection contains five targets")
            check(panel.width == 320 && panel.height == 320,"initial float uses compact320 actual content")
            val moveInfo = AccessibilityNodeInfo()
            handle.accessibilityDelegate.onInitializeAccessibilityNodeInfo(handle,moveInfo)
            check(moveInfo.actions.size == 5 && moveInfo.actions[0].label.toString().contains("移动"),"named TalkBack movement actions")
            handle.accessibilityDelegate.performAccessibilityAction(handle,0x01020001,null)
            handle.accessibilityDelegate.performAccessibilityAction(handle,0x01020005,null)
            check(handle.touch.onTouch(handle,event(0,7,100f,100f)),"dedicated handle starts drag")
            handle.touch.onTouch(handle,event(2,7,-10000f,-10000f))
            check(panel.translationX == 30f && panel.translationY == 13f,"drag must clamp to actual inset viewport")
            ImeFloatingContractTest.actualLayout(f.root)
            f.service.onComputeInsets(insets)
            val x = panel.translationX.toInt()+11
            val y = panel.translationY.toInt()+17
            check(insets.touchableRegion.contains(x,y) && !insets.touchableRegion.contains(850,650),"region follows actual dragged panel")
            val measured = panel.width
            panel.width = 100
            f.service.onComputeInsets(insets)
            check(!insets.touchableRegion.contains(x+101,y),"region never exceeds actual measured panel")
            panel.width = measured
            handle.touch.onTouch(handle,event(3,7,0f,0f))
            var old = panel.translationX
            handle.touch.onTouch(handle,event(2,7,10000f,10000f))
            check(panel.translationX == old,"cancelled gesture cannot continue")
            handle.touch.onTouch(handle,event(0,7,10f,10f))
            stage.width = 600; stage.dispatchLayout(); old = panel.translationX
            handle.touch.onTouch(handle,event(2,7,10000f,10000f))
            check(panel.translationX == old,"viewport resize cancels pointer")
            check(key(f,"输入预览文本") != null && key(f,"重新录音") != null && key(f,"返回上一输入法") != null,
                "primary preview and external actions retained")
            key(f,"停靠输入法").tap()
            check(w.height == -2 && w.background === background,"dock must restore ordinary window")
            f.service.onComputeInsets(insets)
            check(f.service.defaultInsets > 0 && insets.contentTopInsets == 123,"dock restores default framework insets")
            check(session === NextAppContractTest.field(f.service,"session") && session.valid() && session.preview() == "synthetic preview",
                "presentation must preserve live preview session")
            check(f.service.connectionReads == reads && f.captures == captures && f.writes == writes,
                "presentation cannot read connection record or commit")
            val detached = handle.touch
            stage.attached = false
            for (listener in stage.attachListeners.toList()) listener.onViewDetachedFromWindow(stage)
            check(!detached.onTouch(handle,event(0,4,100f,100f)),"detached view cannot drag")
            stage.attached = true
            for (listener in stage.attachListeners.toList()) listener.onViewAttachedToWindow(stage)
            ImeFloatingContractTest.pump()
            // Snapshot plus two current-connection safety checks are reads, not writes.
            var currentWrites = 0
            f.service.connection = InputConnection { _, _ -> currentWrites++; true }
            check(key(f,"输入预览文本").tap(),"explicit confirm enabled")
            val afterFirst = f.service.connectionReads
            check(!key(f,"输入预览文本").tap(),"consumed preview cannot confirm again")
            check(currentWrites == 1 && f.writes == writes && afterFirst == reads+3 && f.service.connectionReads == afterFirst,
                "explicit confirm current connection once")
        }
    }

    /** Real getter callbacks revoke Connection/field/session during the actual commit path. */
    @JvmStatic fun connectionGuards() {
        for (mode in arrayOf("connection-before", "connection-write", "field", "session")) NextAppContractTest.ImeFixture().use { f ->
            val reads = f.service.connectionReads
            var firstWrites = 0
            var replacementWrites = 0
            f.service.connection = InputConnection { _, _ -> firstWrites++; true }
            f.service.connectionEvent = Runnable {
                val count = f.service.connectionReads-reads
                if (count == if (mode == "connection-write") 3 else 2) {
                    when (mode) {
                        "field" -> f.service.info = android.view.inputmethod.EditorInfo()
                        "session" -> f.service.onStartInputView(f.service.info,true)
                        else -> f.service.connection = InputConnection { _, _ -> replacementWrites++; true }
                    }
                }
            }
            key(f,"输入预览文本").tap()
            check(firstWrites == 0 && replacementWrites == 0 && f.writes == 0,
                "current editor revalidation rejects changed $mode")
        }
    }

    @JvmStatic fun main(args: Array<String>) {
        val mode = args.firstOrNull() ?: "all"
        when (mode) {
            "confirm" -> { contract(); connectionGuards() }
            "confirm-guards" -> connectionGuards()
            "all" -> {
                contract(); connectionGuards()
                ImeFloatingContractTest.stale(); ImeFloatingContractTest.resizeAndPersistence()
                ImeFloatingContractTest.sameBoundsLayout(); ImeFloatingContractTest.smallWindow()
                ImeFloatingContractTest.hiddenAndSensitive(); ImeFloatingContractTest.busyLayout()
                ImeFloatingContractTest.rtlOrigin(); ImeFloatingContractTest.collapsedStage(true); ImeFloatingContractTest.collapsedStage(false)
                ImeFloatingContractTest.twoAxis(); ImeFloatingContractTest.measurement(); ImeSessionTest.main(emptyArray())
                ImeFloatingContractTest.invalidTraversal(); ImeFloatingContractTest.pendingResize(false); ImeFloatingContractTest.pendingResize(true)
                ImeFloatingContractTest.horizontalEdges("edge-margin"); ImeFloatingContractTest.horizontalEdges("edge-gestures")
            }
            else -> ImeFloatingContractTest.main(args)
        }
        android.os.Handler.drain()
        check(android.os.Handler.pending.isEmpty(),"all owned UI callbacks removed")
        println("PASS floating production contracts")
    }
}
