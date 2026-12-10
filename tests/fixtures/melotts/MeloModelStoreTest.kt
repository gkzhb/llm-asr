import org.llmasr.minimal.tts.MeloModelStore
import java.io.ByteArrayInputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.SequenceInputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/** Only fixed public model inputs, fresh private directory supplied by harness. */
object MeloModelStoreTest {
    private val neverCancel = MeloModelStore.Check {}
    private const val SLOT = "melo-zh-en-mnn-fp16-v1"
    private fun require(condition: Boolean, text: String) { if (!condition) throw AssertionError(text) }
    private fun reject(diagnostic: String, operation: () -> Unit) {
        try { operation() } catch (failure: IOException) {
            require(failure.message?.contains(diagnostic) == true, failure.toString())
            return
        }
        throw AssertionError("unsafe model input accepted")
    }
    private fun empty(dir: Path) = Files.list(dir).use {
        require(!it.findAny().isPresent, "provisional import not cleaned")
    }
    @JvmStatic fun main(args: Array<String>) {
        val pack = Paths.get(args[0])
        val base = Paths.get(args[1])
        val store = MeloModelStore(base)
        reject("尚未安装") { store.verify(neverCancel) }
        reject("校验不匹配") { store.install({ ByteArrayInputStream(byteArrayOf('X'.code.toByte())) }, neverCancel, neverCancel) }
        empty(base)
        Files.newInputStream(pack).use { input ->
            var checks = 0
            reject("test cancel") { store.install({ input }, {
                if (++checks == 5) throw IOException("test cancel")
            }, neverCancel) }
        }
        empty(base)
        SequenceInputStream(Files.newInputStream(pack), ByteArrayInputStream(byteArrayOf(1))).use { input ->
            reject("校验不匹配") { store.install({ input }, neverCancel, neverCancel) }
        }
        empty(base)
        reject("无法读取所选 MeloTTS") {
            store.install({ object : FilterInputStream(Files.newInputStream(pack)) {
                override fun close() { super.close(); throw IOException("close failed") }
            } }, neverCancel, { throw AssertionError("closed-failed source was admitted") })
        }
        empty(base)
        reject("publication revoked") {
            store.install({ Files.newInputStream(pack) }, neverCancel, { throw IOException("publication revoked") })
        }
        empty(base)
        val staging = Files.createDirectory(base.resolve(".melo-stage-v1"))
        val external = Files.createDirectory(base.resolve("untouched"))
        val marker = Files.write(external.resolve("user.dict.utf8"), byteArrayOf(4))
        Files.createSymbolicLink(staging.resolve("dict"), external)
        Files.write(staging.resolve("model.mnn"), byteArrayOf(9))
        val installed = store.install({ Files.newInputStream(pack) }, neverCancel, neverCancel)
        require(Files.readAllBytes(marker)[0] == 4.toByte() && !Files.exists(staging), "restart cleanup must not follow a dictionary link")
        require(installed == store.verify(neverCancel), "valid package cannot be verified")
        reject("已安装") { store.install({ null }, neverCancel, neverCancel) }
        val tokens = installed.resolve("tokens.txt")
        val correct = Files.readAllBytes(tokens)
        val corrupt = correct.clone()
        corrupt[0] = (corrupt[0].toInt() xor 1).toByte()
        Files.write(tokens, corrupt)
        reject("校验不匹配") { store.verify(neverCancel) }
        Files.delete(tokens)
        val outside = Files.write(base.resolve("outside.txt"), correct)
        Files.createSymbolicLink(tokens, outside)
        reject("校验不匹配") { store.verify(neverCancel) }
        require(Files.readAllBytes(outside).contentEquals(correct), "must not modify outside file")
        Files.delete(tokens)
        Files.write(tokens, correct)
        require(installed == store.verify(neverCancel), "restored bytes rejected")
        val moved = Files.move(installed, base.resolve("moved"))
        Files.createSymbolicLink(base.resolve(SLOT), moved)
        reject("尚未安装") { store.verify(neverCancel) }
        println("MeloTTS model store fixed-pack, cancellation, hash, and symlink contracts passed")
    }
}
