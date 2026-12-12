package org.llmasr.minimal.tts

import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.NoSuchFileException
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.security.MessageDigest

/** Fixed model, imported privately. No input-controlled names, sizes or metadata. */
class MeloModelStore internal constructor(private val base: Path, private val usableSpace: (Path) -> Long) {
    constructor(base: Path) : this(base, { it.toFile().usableSpace })

    internal enum class FailureKind(val status: String) {
        SPACE("存储空间不足，无法安装 MeloTTS 模型。"),
        STORAGE("无法访问 MeloTTS 私有存储；请检查存储状态后重试。"),
        PACKAGE("MeloTTS 模型包不完整或校验不匹配。"),
        PRESENT("MeloTTS 模型已安装；不覆盖现有模型。"),
        PROVIDER("无法读取所选 MeloTTS 模型文件；请重新选择或改用本地文件提供方。"),
    }
    internal class Failure(val kind: FailureKind) : IOException(kind.status)
    fun interface Check {
        @Throws(IOException::class)
        fun run()
    }
    fun interface Open {
        @Throws(IOException::class)
        fun open(): InputStream?
    }

    /** Provider retires before publication admission, and owner lasts through Stage.close. */
    @Throws(IOException::class)
    fun install(source: Open, check: Check, admitPublish: Check): Path {
        val root = privateRoot()
        val staging = root.resolveSibling(STAGING)
        reclaim(staging)
        if (exists(root)) throw Failure(FailureKind.PRESENT)
        val needed = ASSETS.fold(SPACE_PAD) { size, asset -> size + asset.size }
        // Android libcore getFileStore throws SecurityException; query only our private directory.
        if (usableSpace(root.parent) < needed) throw Failure(FailureKind.SPACE)
        check.run()
        Stage(Files.createDirectory(staging)).use { stage ->
            providerStream(source).use { input -> stage.receive(input, check) }
            check.run()
            if (exists(root)) throw Failure(FailureKind.STORAGE)
            // Cancellation competes with admission, not atomic rename. Once admitted report reality.
            admitPublish.run()
            Files.move(stage.root, root, ATOMIC_MOVE)
            stage.committed = true
            return root
        }
    }

    /** Presence only, not verification; worker-owned and not used for file trust. */
    @Throws(IOException::class)
    internal fun present(): Boolean = Files.isDirectory(privateRoot(), NOFOLLOW_LINKS)

    /** Never cache size/mtime. Only native directories returned here are trusted. */
    @Throws(IOException::class)
    fun verify(check: Check): Path {
        val root = privateRoot()
        if (!Files.isDirectory(root, NOFOLLOW_LINKS) || !Files.isDirectory(root.resolve(DICT), NOFOLLOW_LINKS))
            throw IOException("尚未安装有效的 MeloTTS 模型。")
        val buffer = ByteArray(65536)
        for (asset in ASSETS) {
            check.run()
            val file = root.resolve(asset.name)
            val attrs = Files.readAttributes(file, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            if (!attrs.isRegularFile || attrs.size() != asset.size.toLong()) throw bad()
            Files.newInputStream(file, NOFOLLOW_LINKS).use { input ->
                verifyBytes(asset, input, null, buffer, check)
                if (input.read() != -1) throw bad()
            }
        }
        check.run()
        return root
    }

    private fun privateRoot(): Path {
        // Platform supplies this private app-owned base; a system alias is legitimate.
        val dir = base.toRealPath()
        if (!Files.isDirectory(dir)) throw Failure(FailureKind.STORAGE)
        return dir.resolve(SLOT)
    }

    private class Stage(val root: Path) : AutoCloseable {
        var committed = false
        fun receive(input: InputStream?, check: Check) {
            if (input == null) throw bad()
            for (expected in MAGIC) {
                check.run()
                if (input.read() != (expected.toInt() and 255)) throw bad()
            }
            Files.createDirectory(root.resolve(DICT))
            val buffer = ByteArray(65536)
            for (asset in ASSETS) {
                check.run()
                Files.newOutputStream(root.resolve(asset.name), CREATE_NEW, WRITE).use { output ->
                    verifyBytes(asset, input, output, buffer, check)
                }
            }
            check.run()
            if (input.read() != -1) throw bad()
        }

        override fun close() {
            if (committed) return
            var failure: IOException? = null
            val dict = root.resolve(DICT)
            for (asset in ASSETS) {
                if (asset.name.startsWith("$DICT/") && !Files.isDirectory(dict, NOFOLLOW_LINKS)) continue
                failure = delete(root.resolve(asset.name), failure)
            }
            failure = delete(dict, failure)
            failure = delete(root, failure)
            if (failure != null) throw failure
        }

        private fun delete(file: Path, failure: IOException?): IOException? {
            try { Files.deleteIfExists(file) } catch (error: IOException) {
                if (failure == null) return error
                failure.addSuppressed(error)
            }
            return failure
        }
    }

    companion object {
        private val MAGIC = "LLMASR-MELO-V1\n".toByteArray(StandardCharsets.US_ASCII)
        private const val SLOT = "melo-zh-en-mnn-fp16-v1"
        private const val DICT = "dict"
        private const val SPACE_PAD = 8L * 1024 * 1024
        private const val STAGING = ".melo-stage-v1"
        private class Asset(val name: String, val size: Int, val sha256: String)
        // Wire order; the pack tool parses this exact checked-in Kotlin inventory.
        private val ASSETS = arrayOf(
            Asset("model.mnn", 85829760, "b51a8c3337230e8590db57ce8dc7ddcd4e76bdb4b14701e9da36c7963912a392"),
            Asset("lexicon.txt", 6837671, "7236884b02435ac5d10cf69b4be40a61b45aa676b5300f0e412f185748fee528"),
            Asset("tokens.txt", 655, "d18664a7e12bd7ea1022ddaf951e534e136815016c5a809d6b64156bffb4369d"),
            Asset("date.fst", 59154, "eb8aa079ae3cb81d8f4404992f39d61a0cb990947512b5b8d1e54d1f6980e718"),
            Asset("number.fst", 64482, "743f402181fcfebf76cc2f0546b71fa26476e626fbe4e460fb7b4c3a7a8bd5bd"),
            Asset("dict/jieba.dict.utf8", 5071204, "3043b77068e09c9904f27cad82f12b6ebe9dbdb5aeff3b25e45ab7f9c1122b55"),
            Asset("dict/hmm_model.utf8", 519739, "f17790586ac86dd048c8adffed052c4bd2b28ed0682972c1275e59040c0589a7"),
            Asset("dict/user.dict.utf8", 49, "495bbf49270408a1234690e1e6a97328f30a482a7a72aa769e8a12e8714b0c62"),
            Asset("dict/idf.utf8", 5998717, "dbd1e03d72b2263cc8d84a4304ed77677eed9e7deaf43a1a5133bbba9733b535"),
            Asset("dict/stop_words.utf8", 8974, "b788b8a939d2e2fe079abd579ea98f12f9fb84370bfd0dddd81bb9381f7ab42c"),
            Asset("LICENSE", 1053, "88a50e5a02bbc2a5c2f084dc19da751aa97b1690f5fda76cd8005c8634d1ca70"),
        )

        fun expectedFiles(): String = ASSETS.joinToString("\n") { "${it.name} · ${it.size} bytes · SHA-256 ${it.sha256}" }

        private fun <T> provider(call: () -> T): T = try { call() }
        catch (_: IOException) { throw Failure(FailureKind.PROVIDER) }
        catch (_: RuntimeException) { throw Failure(FailureKind.PROVIDER) }
        catch (_: LinkageError) { throw Failure(FailureKind.PROVIDER) }

        private fun providerStream(source: Open): InputStream {
            val input = provider { source.open() } ?: throw Failure(FailureKind.PROVIDER)
            return object : FilterInputStream(input) {
                override fun read(): Int = provider { `in`.read() }
                override fun read(b: ByteArray, off: Int, len: Int): Int = provider { `in`.read(b, off, len) }
                override fun close() { provider { `in`.close() } }
            }
        }

        private fun reclaim(staging: Path) {
            if (!exists(staging)) return
            if (!Files.isDirectory(staging, NOFOLLOW_LINKS)) throw Failure(FailureKind.STORAGE)
            Stage(staging).close()
        }
        private fun exists(path: Path): Boolean = try {
            Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            true
        } catch (_: NoSuchFileException) { false }

        private fun verifyBytes(asset: Asset, input: InputStream, output: OutputStream?, buffer: ByteArray, check: Check) {
            val hash = MessageDigest.getInstance("SHA-256")
            var remaining = asset.size
            while (remaining != 0) {
                check.run()
                val n = input.read(buffer, 0, minOf(buffer.size, remaining))
                if (n <= 0) throw bad()
                hash.update(buffer, 0, n)
                output?.write(buffer, 0, n)
                remaining -= n
            }
            val expected = asset.sha256.toByteArray(StandardCharsets.US_ASCII)
            val actual = ByteArray(64)
            val digest = hash.digest()
            val hex = "0123456789abcdef"
            for (i in digest.indices) {
                actual[2 * i] = hex[(digest[i].toInt() and 255) ushr 4].code.toByte()
                actual[2 * i + 1] = hex[digest[i].toInt() and 15].code.toByte()
            }
            if (!MessageDigest.isEqual(actual, expected)) throw bad()
        }
        private fun bad() = Failure(FailureKind.PACKAGE)
    }
}
