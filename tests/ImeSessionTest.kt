import org.llmasr.minimal.ime.ImeController
import org.llmasr.minimal.ime.ImeFieldPolicy
import org.llmasr.minimal.ime.ImeSession
import org.llmasr.minimal.audio.RecordingControl
import org.llmasr.minimal.task.RequestContext
import org.llmasr.minimal.task.TaskCoordinator
import org.llmasr.minimal.task.TaskKind
import java.io.*
import java.util.concurrent.*
import java.util.concurrent.atomic.*

/** Calls production IME controller/runner/gate; no Android fake implementation. */
class ImeSessionTest {
    private class Queue : Executor {
        var next: Runnable? = null
        override fun execute(command: Runnable?) { if (next != null) throw AssertionError("overlap"); next = command }
        fun run() { val r = next; next = null; r!!.run() }
    }
    private class Backend : ImeController.Backend {
        var captures = 0; var inference = 0; var cleanup = 0; var fail = false; var failCleanup = false
        var control: RecordingControl? = null; var request: RequestContext? = null
        var duringCapture = Runnable {}; var duringInference = Runnable {}; var duringCleanup = Runnable {}
        var audio = byteArrayOf(1, 2, 3)
        var modelReady = true; var admissions = 0
        override fun requireModelReady() { admissions++; if (!modelReady) throw IOException("model not prepared") }
        override fun capture(control: RecordingControl?, progress: ImeController.Progress?): ByteArray =
            captureWithStart(control!!, progress!!, RecordingControl.StartGate { control.start(it) })
        override fun captureWithStart(control: RecordingControl, progress: ImeController.Progress, gate: RecordingControl.StartGate): ByteArray {
            captures++; this.control = control
            try {
                if (!gate.start {}) throw CancellationException()
                duringCapture.run(); progress!!.update(1.0)
                if (fail) throw IOException("fake capture failure")
                return audio
            } finally { control!!.captureReleased() }
        }
        override fun transcribe(request: RequestContext?, wav: ByteArray?, language: String?): String {
            inference++; this.request = request
            check(request!!.kind == TaskKind.INFERENCE, "IME inference metadata, not maintenance bypass")
            check(wav === audio && language!!.equals("Chinese"), "fake capture byte reference/language forwarded")
            val receiver = request; val input = File.createTempFile("ime-test-", ".wav"); receiver.inputWav = input
            duringInference.run(); return "测试文本"
        }
        override fun cleanup(request: RequestContext?) {
            cleanup++; if (this.request != null) check(this.request === request, "same request cleaned")
            duringCleanup.run(); if (failCleanup) throw IOException("fake cleanup failure before deletion")
            if (request!!.inputWav != null) check(request.inputWav!!.delete(), "fake temporary removed")
        }
    }
    private class Fixture {
        val queue = Queue(); val backend = Backend(); val notifications = AtomicInteger(); val owner = TaskCoordinator(queue)
        init { owner.addListener { notifications.incrementAndGet() } }
        val c = ImeController(owner, backend, { notifications.incrementAndGet() })
        var s: ImeSession? = c.begin(1, 0, "editor")
        fun complete() { check(c.start(s, "Chinese"), "admitted"); queue.run() }
    }
    companion object {
        private var checks = 0
        private fun check(value: Boolean, label: String) { checks++; if (!value) throw AssertionError(label) }
        private fun externalExitRetainsOwner() {
            for (stage in arrayOf("capture", "native", "cleanup", "late-failure")) {
                val entered = CountDownLatch(1); val release = CountDownLatch(1)
                val failure = AtomicReference<Throwable>(); val worker = AtomicReference<Thread>()
                val activeControl = AtomicReference<RecordingControl>(); val events = ArrayList<String>()
                val owner = TaskCoordinator(Executor { task ->
                    val thread = Thread { try { task.run() } catch (t: Throwable) { failure.set(t) } }
                    worker.set(thread); thread.start()
                })
                fun block() {
                    entered.countDown()
                    if (!release.await(5, TimeUnit.SECONDS)) throw AssertionError("external exit worker deadline")
                }
                val backend = object : ImeController.Backend {
                    override fun requireModelReady() { /* Explicit synthetic prepared fixture. */ }
                    override fun capture(control: RecordingControl?, progress: ImeController.Progress?): ByteArray =
                        captureWithStart(control!!, progress!!, RecordingControl.StartGate { control.start(it) })
                    override fun captureWithStart(control: RecordingControl, progress: ImeController.Progress, gate: RecordingControl.StartGate): ByteArray {
                        activeControl.set(control)
                        gate.start {}; try { if (stage == "capture") block() }
                        finally { control.captureReleased() }; return byteArrayOf(1)
                    }
                    override fun transcribe(request: RequestContext?, wav: ByteArray?, language: String?): String {
                        if (stage == "native" || stage == "late-failure") block()
                        if (stage == "late-failure") throw IOException("synthetic late failure")
                        return "late preview"
                    }
                    override fun cleanup(request: RequestContext?) { if (stage == "cleanup") block() }
                }
                val c = ImeController(owner, backend, {}); val old = c.begin(1, 0, "old")
                try {
                    check(c.start(old, "Chinese"), "external exit admitted " + stage)
                    check(entered.await(5, TimeUnit.SECONDS), "external exit entered " + stage)
                    var invalidAtHide = false; var cancelledAtHide = false
                    c.leaveForExternalUi({
                        invalidAtHide = !old!!.valid() && old.preview().isEmpty()
                        cancelledAtHide = activeControl.get().cancelled(); events.add("hide")
                        throw IllegalStateException("hide sentinel")
                    }, { events.add("launch"); throw SecurityException("launch sentinel") })
                    check(invalidAtHide, "external exit invalidates before hide " + stage)
                    check(cancelledAtHide == (stage == "capture"), "cancel gate preserves committed native " + stage)
                    check(events == listOf("hide", "launch"), "hide failure must not suppress external attempt")
                    val fresh = c.begin(1, 0, "fresh"); val initialStatus = fresh!!.status()
                    check(owner.isBusy() && c.ownsTask() && !c.start(fresh, "Chinese") && !owner.submit {},
                        "external exit retains real owner through " + stage)
                    release.countDown(); worker.get().join(5000)
                    check(!worker.get().isAlive && failure.get() == null, "actual external worker terminal " + stage)
                    check(!owner.isBusy() && !c.ownsTask(), "actual completion alone frees owner " + stage)
                    check(!old!!.valid() && old.preview().isEmpty() && fresh.preview().isEmpty() && fresh.status() == initialStatus,
                        "late success/failure/cleanup cannot revive preview " + stage)
                } finally {
                    release.countDown(); worker.get()?.join(5000)
                    check(worker.get()?.isAlive != true, "external exit finally joins actual worker " + stage)
                }
            }
            val queued = Fixture(); val order = ArrayList<String>()
            check(queued.c.start(queued.s, "Chinese"), "external queued admitted")
            queued.c.leaveForExternalUi({ order.add("hide"); throw IllegalStateException() }, { order.add("launch") })
            check(queued.owner.isBusy() && queued.c.ownsTask(), "queued external exit retains owner until actual worker")
            queued.queue.run()
            check(queued.backend.captures == 0 && queued.backend.inference == 0 && queued.backend.cleanup == 1 && !queued.owner.isBusy(),
                "queued external cancellation prevents capture/native and cleans")
            check(order == listOf("hide", "launch"), "queued hide failure still launches")
        }
        private fun floatingGeometry() {
            val g = org.llmasr.minimal.ime.ImePanelGeometry()
            fun box(l: Int, t: Int, r: Int, b: Int) = org.llmasr.minimal.ime.ImePanelGeometry.Box(l, t, r, b)
            check(!g.floating, "new service geometry defaults docked")
            g.viewport(box(20, 30, 820, 630), 1f)
            check(g.toggle() && g.placement == box(260, 302, 580, 622), "float measured nonzero viewport and margins")
            check(g.down(7, 100f, 100f) && !g.down(8, 100f, 100f), "one active drag pointer")
            check(!g.move(7, 104f, 100f) && !g.move(8, 900f, 900f), "slop and extra pointer ignored")
            check(g.move(7, -10000f, -10000f) && g.placement == box(20, 38, 340, 358), "drag clamps top left")
            check(g.move(7, 110f, 110f) && g.placement == box(270, 302, 590, 622), "drag uses original anchor not accumulated deltas")
            g.move(7, 10000f, 10000f)
            check(g.placement == box(500, 302, 820, 622), "drag clamps bottom right")
            g.viewport(box(-50, 10, 550, 810), 1f)
            check(g.activePointer == -1 && g.placement == box(230, 482, 550, 802), "resize cancels pointer and reprojects normalized position")
            check(!g.move(7, 10f, 10f), "cancelled pointer cannot resume")
            g.nudge(Int.MIN_VALUE, Int.MIN_VALUE)
            check(g.placement == box(-50, 18, 270, 338), "accessible nudge clamps safely")
            g.reset(); check(g.placement == box(90, 482, 410, 802), "reset is bounded bottom center")
            check(!g.toggle() && g.toggle(), "dock float retains layout memory")
            check(g.viewport(box(0, 0, 280, 240), 1f) && !g.floating, "zero-travel viewport explicitly docks")
            check(!g.down(2, 0f, 0f), "docked pointer rejected")
            g.viewport(box(0, 0, 312, 288), 1f)
            check(g.floating && g.placement == box(16, 40, 296, 280), "minimum two-axis travel retains reachable panel")
            check(g.down(2, 0f, 0f), "minimum pointer admitted"); g.up(2)
            check(g.activePointer == -1, "pointer up cancels")
            check(g.viewport(box(0, 0, 295, 288), 1f) && !g.floating, "small viewport safely docks")
            g.viewport(box(0, 0, 800, 600), 2f)
            check(g.floating && g.placement == box(80, 80, 720, 584), "density scales minimum and target")
            g.viewport(box(0, 0, 0, 0), Float.NaN)
            check(!g.floating && g.preferredFloating && g.placement.width == 0, "zero viewport invalid density safe dock")
            g.viewport(box(0, 0, 800, 600), 1f); g.preferFloating(true); g.down(4, 0f, 0f)
            check(!g.move(4, Float.NaN, 0f) && g.activePointer == -1, "invalid gesture cancels")
        }
        private fun persistentGeometry() {
            fun box(w: Int, h: Int) = org.llmasr.minimal.ime.ImePanelGeometry.Box(0, 0, w, h)
            val g = org.llmasr.minimal.ime.ImePanelGeometry()
            for (bad in listOf(null, "", "1|1|NaN|1|320|320", "1|1|2|1|320|320", "1|1|0.5|1|0|320", "9|1|0.5|1|320|320", "1|x|0.5|1|320|320", "1|1|0|0|Infinity|320", "x".repeat(257))) {
                g.restore(bad); g.viewport(box(800, 600), 1f)
                check(!g.preferredFloating && !g.floating, "invalid preference defaults dock")
            }
            g.preferFloating(true)
            for (edge in listOf(org.llmasr.minimal.ime.ImePanelGeometry.Gesture.RESIZE_LEFT, org.llmasr.minimal.ime.ImePanelGeometry.Gesture.RESIZE_RIGHT)) {
                g.reset(); g.nudge(0, -100)
                val start = g.placement
                check(g.down(21, 0f, 0f, edge), "resize pointer admitted")
                g.move(21, if (edge == org.llmasr.minimal.ime.ImePanelGeometry.Gesture.RESIZE_LEFT) -10000f else 10000f, 10000f)
                check(g.placement.top == start.top && (if (edge == org.llmasr.minimal.ime.ImePanelGeometry.Gesture.RESIZE_LEFT) g.placement.right == start.right else g.placement.left == start.left), "resize maximum anchored")
                check(g.placement.width <= 600 && g.placement.height <= 560 && g.placement.left >= 0 && g.placement.right <= 800 && g.placement.bottom <= 592, "resize maximum remains safe")
                g.move(21, if (edge == org.llmasr.minimal.ime.ImePanelGeometry.Gesture.RESIZE_LEFT) 10000f else -10000f, -10000f)
                check(g.placement.width == 264 && g.placement.height == 240, "resize minimum keeps all fixed targets")
                g.cancelDrag(); val cancelled = g.placement
                check(!g.move(21, 0f, 0f) && g.placement == cancelled, "cancelled resize cannot continue")
            }
            g.reset(); g.nudge(80, -80)
            g.resizeStep(org.llmasr.minimal.ime.ImePanelGeometry.Gesture.RESIZE_LEFT, 32)
            val encoded = g.snapshot(); val restored = org.llmasr.minimal.ime.ImePanelGeometry()
            restored.restore(encoded); restored.viewport(box(800, 600), 1f)
            check(restored.floating && restored.placement == g.placement, "metadata restores exact projected geometry")
            restored.viewport(box(200, 150), 1f)
            check(!restored.floating && restored.preferredFloating && restored.snapshot() == encoded, "temporary dock preserves metadata")
            restored.viewport(box(600, 800), 1f)
            check(restored.floating && restored.placement.right <= 600 && restored.placement.bottom <= 792, "rotation projects remembered finite size position")
            restored.preferFloating(false)
            val off = org.llmasr.minimal.ime.ImePanelGeometry(); off.restore(restored.snapshot()); off.viewport(box(800, 600), 1f)
            check(!off.floating && !off.preferredFloating, "explicit dock persists off")
            for (scale in listOf(0.9f, 1.1f, 1.25f, 2.625f)) {
                val fractional = org.llmasr.minimal.ime.ImePanelGeometry()
                fractional.viewport(box(1800, 1600), scale); fractional.preferFloating(true)
                fractional.resizeStep(org.llmasr.minimal.ime.ImePanelGeometry.Gesture.RESIZE_RIGHT, Int.MAX_VALUE)
                val copy = org.llmasr.minimal.ime.ImePanelGeometry(); copy.restore(fractional.snapshot())
                copy.viewport(box(1800, 1600), scale)
                check(copy.floating && copy.placement == fractional.placement, "fractional density bounded metadata roundtrip")
            }
        }
        private fun horizontalSafeEdges() {
            for (density in listOf(1f, 2f)) {
                val g = org.llmasr.minimal.ime.ImePanelGeometry()
                fun px(n: Int) = (n * density).toInt()
                val bounds = org.llmasr.minimal.ime.ImePanelGeometry.Box(px(31), px(47), px(831), px(747))
                g.viewport(bounds, density); check(g.toggle(), "safe edge viewport floats")
                g.nudge(Int.MIN_VALUE, 0); check(g.placement.left == bounds.left, "geometry reaches true safe left")
                g.nudge(Int.MAX_VALUE, 0); check(g.placement.right == bounds.right, "geometry reaches true safe right")
                val encoded = g.snapshot(); val copy = org.llmasr.minimal.ime.ImePanelGeometry()
                copy.restore(encoded); copy.viewport(bounds, density)
                check(copy.placement == g.placement, "edge memory roundtrip")
                g.viewport(org.llmasr.minimal.ime.ImePanelGeometry.Box(0, 0, px(296), px(288)), density)
                check(g.floating && g.placement.width == px(264), "no horizontal margin still reserves32 travel and usable controls")
                g.nudge(Int.MIN_VALUE, 0); val left = g.placement.left
                g.nudge(px(12), 0); check(g.placement.left == left + px(12), "minimum safe parent retains real horizontal movement")
            }
        }
        private fun twoAxisGeometry() {
            // 324dp horizontal space equals the old340dp minus its removed side margins;
            // keep the zero-travel mutant adversarial instead of silently weakening it.
            for (density in listOf(1f, 2f)) for ((width, height) in listOf(324 to 700, 800 to 340)) {
                val g = org.llmasr.minimal.ime.ImePanelGeometry()
                fun px(n: Int) = (n * density).toInt()
                g.viewport(org.llmasr.minimal.ime.ImePanelGeometry.Box(px(13), px(17), px(13 + width), px(17 + height)), density)
                check(g.toggle(), "common viewport floats")
                g.nudge(-px(16), -px(16)); val middle = g.placement
                check(g.down(3, 100f, 100f), "two-axis down")
                g.move(3, 100f + px(12), 100f)
                check(g.placement.left == middle.left + px(12) && g.placement.top == middle.top, "FLOAT_PHONE_HORIZONTAL_TRAVEL_REQUIRED")
                g.move(3, 100f, 100f + px(12))
                check(g.placement.left == middle.left && g.placement.top == middle.top + px(12), "FLOAT_TABLET_VERTICAL_TRAVEL_REQUIRED")
                g.move(3, 100f + px(12), 100f + px(12))
                check(g.placement.left == middle.left + px(12) && g.placement.top == middle.top + px(12), "continuous diagonal uses both axes")
                g.viewport(org.llmasr.minimal.ime.ImePanelGeometry.Box(0, 0, px(height), px(width)), density)
                check(g.activePointer == -1 && g.placement.left >= 0 && g.placement.top >= 0, "rotation reclamps and cancels active pointer")
            }
            check(org.llmasr.minimal.ime.ImePanelGeometry.MIN_HEIGHT_DP == 240 &&
                org.llmasr.minimal.ime.ImePanelGeometry.MIN_BODY_DP == 64, "fixed footer retains minimum body budget")
        }
        @Suppress("UNUSED_PARAMETER")
        @JvmStatic @Throws(Exception::class)
        fun main(args: Array<out String?>?) {
            if (args?.firstOrNull() == "two-axis") { twoAxisGeometry(); return }
            persistentGeometry()
            horizontalSafeEdges()
            for (t in intArrayOf(0, 0x1000, 0x81, 0x91, 0xe1, 0x12, 0x10081)) check(ImeFieldPolicy.isSensitive(t, 0), "sensitive " + t)
            for (t in intArrayOf(1, 2, 3, 4, 0x21, 0x20001)) check(!ImeFieldPolicy.isSensitive(t, 0), "ordinary " + t)
            check(ImeFieldPolicy.isSensitive(1, 0x01000000), "private flag")
            val f = Fixture(); f.complete(); check(f.backend.inference == 1 && f.backend.cleanup == 1, "full capture inference cleanup")
            check(f.s!!.preview().equals("测试文本"), "real pipeline preview")
            val commits = AtomicInteger()
            check(f.c.commit(f.s, "editor", 1, 0) { text -> check(text!!.equals("测试文本"), "exact commit text"); commits.incrementAndGet(); true }, "explicit commit")
            check(f.s!!.preview().isEmpty(), "consume clears preview")
            check(!f.c.commit(f.s, "editor", 1, 0) { commits.incrementAndGet(); true } && commits.get() == 1, "once only")
            f.complete(); check(!f.s!!.preview().isEmpty(), "second utterance same editor")
            check(!f.c.commit(f.s, "other", 1, 0) { true }, "wrong field denied")
            check(!f.c.commit(f.s, "editor", 0x91, 0) { true }, "sensitive at commit denied")
            check(!f.c.commit(f.s, "editor", 1, 0, null), "null connection")
            check(!f.c.commit(f.s, "editor", 1, 0) { true }, "null failure consumed"); f.complete()
            check(!f.c.commit(f.s, "editor", 1, 0) { throw IllegalStateException() }, "throwing connection caught")
            check(f.s!!.preview().isEmpty(), "exception not retried"); f.complete()
            check(!f.c.commit(f.s, "editor", 1, 0) { false }, "rejected connection")
            check(!f.c.commit(f.s, "editor", 1, 0) { true }, "rejected not retried")
            f.complete(); val old = f.s; f.s = f.c.begin(1, 0, "editor")
            check(!old!!.valid() && old.preview().isEmpty(), "same-field restart invalidation")
            check(!f.c.commit(old, "editor", 1, 0) { true }, "old commit rejected")
            check(f.c.begin(0x81, 0, "secret") == null && !f.s!!.valid(), "sensitive begin clears previous")
            val queued = Fixture(); check(queued.c.start(queued.s, "Chinese"), "queue accepted"); queued.c.invalidate(); queued.queue.run()
            check(queued.backend.captures == 0 && queued.backend.inference == 0 && queued.backend.cleanup == 1, "cancel before worker no capture/infer")
            check(!queued.owner.isBusy(), "queued owner released")
            val handoff = Fixture(); handoff.backend.duringCapture = Runnable { handoff.c.invalidate() }; handoff.complete()
            check(handoff.backend.inference == 0 && handoff.backend.control!!.cancelled(), "handoff cancel prevents native")
            val late = Fixture()
            late.backend.duringInference = Runnable {
                check(late.owner.isBusy(), "owner held throughout native"); late.c.invalidate(); val next = late.c.begin(1, 0, "next")
                check(!late.c.start(next, "Chinese"), "cannot start while invalid native still running"); check(next!!.preview().isEmpty(), "new session starts empty")
            }
            late.complete(); check(late.s!!.preview().isEmpty() && !late.s!!.valid(), "late result discarded"); check(!late.owner.isBusy(), "native completion frees owner")
            val busy = Fixture(); busy.owner.submit {}; check(!busy.c.start(busy.s, "Chinese") && busy.backend.captures == 0, "App owner excludes IME"); busy.queue.run()
            check(busy.c.start(busy.s, "Chinese"), "IME gets owner"); check(!busy.owner.submit { throw AssertionError() }, "IME excludes App"); busy.queue.run()
            val unprepared = Fixture(); unprepared.backend.modelReady = false; unprepared.complete()
            check(unprepared.backend.admissions == 1 && unprepared.backend.captures == 0 && unprepared.backend.inference == 0 && unprepared.backend.cleanup == 1, "unprepared IME denied before capture with real cleanup")
            val failed = Fixture(); failed.backend.fail = true; failed.complete()
            check(failed.backend.cleanup == 1 && failed.backend.inference == 0 && failed.s!!.preview().isEmpty(), "capture failure cleanup no result")
            check(failed.s!!.status().contains("失败") && !failed.owner.isBusy(), "failure status owner release")
            val cleanup = Fixture(); cleanup.backend.failCleanup = true; cleanup.complete()
            check(cleanup.s!!.status().contains("清理失败") && !cleanup.owner.isBusy(), "cleanup failure surfaced")
            check(cleanup.backend.request!!.inputWav!!.exists(), "failed fake cleanup retains file")
            check(cleanup.backend.request!!.inputWav!!.delete(), "test teardown removes retained fake WAV")
            val staleError = Fixture(); val fresh = arrayOfNulls<ImeSession>(1)
            staleError.backend.duringCapture = Runnable { fresh[0] = staleError.c.begin(1, 0, "fresh") }; staleError.backend.fail = true; staleError.complete()
            check(fresh[0]!!.preview().isEmpty() && !fresh[0]!!.status().contains("失败"), "stale failure cannot overwrite new session")
            val stopped = Fixture(); stopped.backend.duringCapture = Runnable { stopped.c.stop() }; stopped.complete()
            check(stopped.backend.control!!.stopped() && stopped.backend.inference == 1, "stop hands off to inference")
            for (mode in 0 until 4) {
                val picker = Fixture(); if (mode == 1) picker.complete()
                val leave = Runnable {
                    val order = StringBuilder()
                    picker.c.leaveForExternalUi({ check(!picker.s!!.valid() && picker.s!!.preview().isEmpty(), "invalidate before hide"); order.append("hide") }, {
                        check(order.toString().equals("hide"), "hide before external launch"); order.append("/picker")
                    })
                    check(order.toString().equals("hide/picker"), "external command sequence")
                }
                if (mode == 2) { picker.backend.duringCapture = leave; picker.complete() }
                else if (mode == 3) { picker.backend.duringInference = leave; picker.complete() } else leave.run()
                check(picker.s!!.preview().isEmpty(), "external UI clears old preview/late result")
                val captures = picker.backend.captures; val returned = picker.c.begin(1, 0, "editor")
                check(returned!!.valid() && returned.preview().isEmpty(), "return creates fresh eligible session")
                check(picker.backend.captures == captures, "return never auto records")
                check(picker.c.start(returned, "Chinese"), "manual record after fresh return"); picker.queue.run()
            }
            val failedLaunch = Fixture(); failedLaunch.complete(); failedLaunch.c.leaveForExternalUi({}, { throw IllegalStateException() })
            check(!failedLaunch.s!!.valid() && failedLaunch.s!!.preview().isEmpty(), "failed external launch keeps old session invalid")
            val notices = AtomicInteger(); val reject = TaskCoordinator(Executor { throw RejectedExecutionException() })
            reject.addListener { notices.incrementAndGet() }; val rejected = ImeController(reject, Backend(), { notices.incrementAndGet() }); val rs = rejected.begin(1, 0, "r")
            check(!rejected.start(rs, "Chinese") && !reject.isBusy() && !rejected.capturing(), "executor rejection rollback")
            val entered = CountDownLatch(1); val resume = CountDownLatch(1); val threadedBackend = Backend()
            val threadedOwner = TaskCoordinator(Executor { Thread(it).start() }); val threaded = ImeController(threadedOwner, threadedBackend, {})
            val ts = threaded.begin(1, 0, "t")
            threadedBackend.duringInference = Runnable {
                entered.countDown(); try { if (!resume.await(5, TimeUnit.SECONDS)) throw AssertionError("timeout") }
                catch (e: InterruptedException) { throw AssertionError(e) }
            }
            check(threaded.start(ts, "Chinese"), "threaded admitted"); check(entered.await(5, TimeUnit.SECONDS), "native reached")
            threaded.invalidate(); check(threadedOwner.isBusy(), "invalidate does not release owner"); resume.countDown(); threadedOwner.awaitFree()
            check(ts!!.preview().isEmpty() && !ts.valid(), "threaded late native dropped")
            val cleaning = CountDownLatch(1); val releaseCleanup = CountDownLatch(1); val cb = Backend(); val co = TaskCoordinator(Executor { Thread(it).start() })
            val cc = ImeController(co, cb, {}); val cs = cc.begin(1, 0, "cleanup")
            cb.duringCleanup = Runnable {
                cleaning.countDown(); try { if (!releaseCleanup.await(5, TimeUnit.SECONDS)) throw AssertionError("cleanup timeout") }
                catch (e: InterruptedException) { throw AssertionError(e) }
            }
            check(cc.start(cs, "Chinese"), "cleanup task admitted"); check(cleaning.await(5, TimeUnit.SECONDS), "cleanup reached")
            check(co.isBusy() && !co.submit {}, "blocked cleanup retains exclusive owner")
            releaseCleanup.countDown(); co.awaitFree(); check(!co.isBusy(), "cleanup completion releases owner")
            externalExitRetainsOwner()
            floatingGeometry()
            twoAxisGeometry()
            println("PASS " + checks + " IME production controller checks (not Android hardware/InputConnection tests)")
        }
    }
}
