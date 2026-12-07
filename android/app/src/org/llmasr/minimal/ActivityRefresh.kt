package org.llmasr.minimal

import android.app.Activity
import android.os.Handler
import android.os.Looper
import org.llmasr.minimal.model.ModelReadiness
import org.llmasr.minimal.modelmanagement.ModelManagementState
import org.llmasr.minimal.task.TaskCoordinator
import org.llmasr.minimal.transcription.AppState
import org.llmasr.minimal.transcription.TextExportController
import java.lang.ref.WeakReference
import java.util.function.Consumer
import java.util.function.Predicate

/** Distinct notification and TXT polling identities: polling must not erase terminal notifications. */
class ActivityRefresh<T : Activity>(
    target: T,
    private val foreground: Predicate<T>,
    private val refresh: Consumer<T>,
) : AppState.Listener, ModelReadiness.Listener, TaskCoordinator.Listener,
    TextExportController.Listener, ModelManagementState.Listener, Runnable {
    private val target = WeakReference(target)
    private val main = Handler(Looper.getMainLooper())
    private val exportPoll = Runnable { run() }

    @Synchronized override fun onChange() {
        main.removeCallbacks(this)
        main.post(this)
    }
    @Synchronized fun whileExportBusy(busy: Boolean) {
        main.removeCallbacks(exportPoll)
        if (busy) main.postDelayed(exportPoll, 250L)
    }
    @Synchronized fun detach() {
        main.removeCallbacks(this)
        main.removeCallbacks(exportPoll)
    }
    override fun run() {
        val activity = target.get() ?: return
        if (foreground.test(activity) && !activity.isDestroyed && !activity.isFinishing) refresh.accept(activity)
    }
}
