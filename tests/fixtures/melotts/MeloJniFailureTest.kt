import org.llmasr.minimal.tts.JniMeloSynthesis
import org.llmasr.minimal.tts.MeloReadAloud
import org.llmasr.minimal.task.TaskCoordinator
import java.io.IOException
import java.nio.file.Paths
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicInteger

/** Real Kotlin JNI boundary; callback witnesses cannot be produced by load/symbol failure. */
object MeloJniFailureTest {
    @JvmStatic fun main(args: Array<String>) {
        for ((trigger, message) in arrayOf("jvm-allocation" to "朗读所需内存不足。", "native-allocation" to "JNI-NATIVE-ALLOCATION")) {
            val entries = AtomicInteger()
            val observed = try {
                JniMeloSynthesis.generate(Paths.get("/test-model"), trigger.toByteArray()) { entries.incrementAndGet(); false }
                null
            } catch (failure: IOException) { failure }
            catch (failure: LinkageError) { throw AssertionError("real JNI entry was not resolved: $trigger", failure) }
            if (entries.get() != 1 || observed?.message != message)
                throw AssertionError("real JNI exception witness differs: $trigger entries=${entries.get()} message=${observed?.message}")
            val queue = ArrayDeque<Runnable>()
            val tasks = TaskCoordinator(queue::add)
            val plays = AtomicInteger()
            val nativeCalls = AtomicInteger()
            val aloud = MeloReadAloud(tasks, { text, _ ->
                JniMeloSynthesis.generate(Paths.get("/test-model"), text) { nativeCalls.incrementAndGet(); false }
            }, { _, _ -> plays.incrementAndGet(); Unit }, {})
            if (!aloud.start(trigger) { true }) throw AssertionError("fixture not admitted")
            queue.remove().run()
            if (nativeCalls.get() != 1 || tasks.isBusy() || aloud.state() != MeloReadAloud.State.FAILED || plays.get() != 0)
                throw AssertionError("recoverable real JNI failure did not settle: $trigger")
            println("PASS JNI witness $trigger IOException=$message entries=1 request=FAILED pcm=0 worker=released")
        }
    }
}
