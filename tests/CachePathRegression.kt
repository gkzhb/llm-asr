import org.llmasr.minimal.model.*
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions

/** Actual catalog/access/proof/residency; only IO journal and native engine are host ports. */
object CachePathRegression {
    private fun need(value: Boolean, why: String) { if (!value) throw AssertionError(why) }
    private class Store : InferenceBackend.Store {
        private var value = "cpu"
        override fun read() = value
        override fun commit(value: String): Boolean { this.value = value; return true }
    }
    private class Memory : ModelCatalog.Io {
        private var bytes: ByteArray? = null
        private var recovery: ByteArray? = null
        private val journals = HashMap<String, HashMap<String, ByteArray>>()
        override fun readCatalog() = bytes?.clone()
        override fun writeCatalog(bytes: ByteArray) { this.bytes = bytes.clone() }
        override fun readRecovery() = recovery?.clone()
        override fun writeRecovery(bytes: ByteArray) { recovery = bytes.clone() }
        override fun clearRecovery() { recovery = null }
        override fun restoreCatalog(bytes: ByteArray?) { this.bytes = bytes?.clone() }
        override fun proof(key: String) = object : ModelVerification.Io {
            override fun exists(file: File) = file.exists()
            override fun identity(file: File, directory: Boolean) = file.absolutePath + ":" + file.length() + ":" + file.lastModified()
            override fun read(name: String, limit: Int) = journals[key]?.get(name)?.clone()
            override fun write(name: String, bytes: ByteArray) { journals.getOrPut(key) { HashMap() }[name] = bytes.clone() }
        }
    }
    private class Fixture(val root: File, alias: Boolean, config: ByteArray) {
        val cache = File(root, "data/data/fixture.pkg/cache")
        private val files = File(cache.parentFile, "files")
        val contextCache: File
        var loads = 0
        var lastCache = ""
        var lastBackend = InferenceBackend.CPU
        val resident = ModelResidency(object : ModelResidency.Native {
            override fun prepare(config: String, cache: String): Double = prepare(config, cache, InferenceBackend.CPU)
            override fun prepare(config: String, cache: String, backend: InferenceBackend): Double {
                loads++; lastCache = cache; lastBackend = backend; return 0.1
            }
            override fun release() {}
        }) { true }
        val catalog: ModelCatalog
        val access: ModelAccess
        val custom: List<ModelDeployment>
        init {
            need(cache.mkdirs() && files.mkdir(), "fresh owned fixture")
            val link = File(root, "data/user/0"); need(link.parentFile.mkdirs(), "alias ancestor")
            Files.createSymbolicLink(link.toPath(), File(root, "data/data").toPath())
            contextCache = if (alias) File(link, "fixture.pkg/cache") else cache
            need(contextCache.canonicalFile == cache, "trusted Context aliases share inode location")
            need(config.size == ModelPackagePolicy.BASE_CONFIG_BYTES && ModelPackagePolicy.sha(config) == ModelPackagePolicy.BASE_CONFIG_SHA,
                "approved non-sensitive config bytes")
            val entries = ModelPackagePolicy.NAMES.map { name ->
                val bytes = if (name == "config.json") config else byteArrayOf(1)
                ModelEntry(name, bytes.size.toLong(), ModelPackagePolicy.sha(bytes))
            }
            val fixed = FixedModelPackage(ModelManifest(entries), "cache-path-fixture", "mnn")
            catalog = ModelCatalog(fixed, files, contextCache, { Long.MAX_VALUE }, resident, Memory(), ModelReadiness())
            catalog.load()
            custom = (2..3).map { seed ->
                val variant = ModelManifest(entries.map { if (it.file() == "audio.mnn") ModelEntry(it.file(), 1, ModelPackagePolicy.sha(byteArrayOf(seed.toByte()))) else it })
                val text = "{\"schema\":2,\"modelId\":\"fixture-$seed\",\"engine\":\"mnn\",\"architecture\":\"${ModelPackagePolicy.ARCHITECTURE}\",\"runtimePolicy\":\"${ModelPackagePolicy.RUNTIME_POLICY}\",\"precision\":\"INT4\",\"displayName\":\"Tiny fixture $seed\",\"contentSha256\":\"${ModelPackagePolicy.content(variant)}\",\"files\":[" +
                    variant.entries().joinToString(",") { "{\"file\":\"${it.file()}\",\"bytes\":${it.bytes()},\"sha256\":\"${it.sha256()}\"}" } + "]}"
                catalog.admit(ModelPackagePolicy.parse(text.toByteArray(), fixed))
            }
            for ((index, deployment) in (listOf(catalog.legacy()) + custom).withIndex()) {
                need(deployment.repository.modelDir().mkdirs(), "synthetic model leaf")
                for (entry in deployment.policy.manifest.entries()) {
                    File(deployment.repository.modelDir(), entry.file()).writeBytes(when (entry.file()) {
                        "config.json" -> config
                        "audio.mnn" -> byteArrayOf((index + 1).toByte())
                        else -> byteArrayOf(1)
                    })
                }
                val proof = deployment.repository.verification()!!
                val token = proof.begin(deployment.repository)
                deployment.repository.verifyAll()
                need(proof.commit(deployment.repository, token, object : ModelVerification.CommitGate {
                    override fun reserve(value: ModelReadiness.VerifyToken) = deployment.readiness.accepts(value)
                    override fun succeed(value: ModelReadiness.VerifyToken) = deployment.readiness.commitVerified(value)
                }), "actual seven-file SHA/proof commit")
            }
            access = ModelAccess.forCatalog(catalog, resident)
            val settings = InferenceBackend.Settings(Store()); settings.load(); access.bindSettings(settings)
        }
        fun cpu(model: ModelDeployment) {
            access.changeBackend(InferenceBackend.CPU); catalog.select(model.key)
            val binding = access.pin()
            try {
                access.prepare("unused", "unused")
                need(lastBackend == InferenceBackend.CPU && lastCache == model.cache.absolutePath,
                    "CPU original spelling/identity unchanged")
                need(access.cachePath("unused") == lastCache, "CPU request path unchanged")
            } finally { access.unpin(binding) }
            access.changeBackend(InferenceBackend.OPENCL)
        }
        fun opencl(model: ModelDeployment, label: String): String {
            access.requestRelease(); access.release() // Fresh recipe, while retaining the existing cache directory.
            catalog.select(model.key)
            val binding = access.pin()
            try {
                val before = loads
                try { access.prepare("unused", "unused") }
                catch (failure: IOException) {
                    need(loads == before, "cache failure before fake native")
                    if (label == "legacy-alias") {
                        need(failure.message == "推理缓存目录无效", "exact old alias diagnostic")
                        throw AssertionError("LEGAL_CONTEXT_CACHE_ALIAS_MUST_PREPARE_OPENCL: 推理缓存目录无效", failure)
                    }
                    throw failure
                }
                val expected = File(if (model.policy.trustedLegacy) cache else File(File(cache, "model-variants"), model.key), "opencl-v1")
                need(loads == before + 1 && lastBackend == InferenceBackend.OPENCL, "OpenCL reaches counting native exactly once")
                need(lastCache == expected.absolutePath && File(lastCache).isDirectory, "OpenCL canonical resolved cache spelling")
                need(access.cachePath("unused") == lastCache, "prepare and request cachePath must agree")
                return lastCache
            } finally { access.unpin(binding) }
        }
        fun reject(model: ModelDeployment, label: String) {
            catalog.select(model.key)
            val binding = access.pin()
            val before = loads
            try {
                var refused = false
                try { access.prepare("unused", "unused") } catch (_: IOException) { refused = true }
                need(refused && loads == before, "UNSAFE_CACHE_ACCEPTED: $label")
                var pathRefused = false
                try { access.cachePath("unused") } catch (_: IOException) { pathRefused = true }
                need(pathRefused && loads == before, "UNSAFE_REQUEST_CACHE_ACCEPTED: $label")
            } finally { access.unpin(binding) }
        }
    }
    private fun positive(root: File, alias: Boolean, config: ByteArray) {
        val f = Fixture(root, alias, config)
        val paths = ArrayList<String>()
        for (model in listOf(f.catalog.legacy()) + f.custom) {
            f.cpu(model)
            val label = if (model.policy.trustedLegacy && alias) "legacy-alias" else "positive"
            paths.add(f.opencl(model, label)) // missing child -> create
            need(f.opencl(model, label) == paths.last(), "existing directory stable")
        }
        need(paths.toSet().size == 3, "legacy/custom content caches isolated")
        println("PASS positive alias=$alias legacy+two-custom CPU/OpenCL missing+existing/request-spelling/isolation")
    }
    private fun negative(root: File, level: String, kind: String, alias: Boolean, config: ByteArray) {
        val f = Fixture(root, alias, config)
        val model = if (level == "legacy-opencl" || level == "trusted") f.catalog.legacy() else f.custom[0]
        f.cpu(model)
        val variants = File(f.cache, "model-variants")
        val content = File(variants, model.key)
        val leaf = when (level) {
            "trusted" -> f.cache
            "variants" -> variants
            "content" -> content
            "custom-opencl" -> File(content, "opencl-v1")
            else -> File(f.cache, "opencl-v1")
        }
        if (level == "variants" && leaf.isDirectory) {
            for (child in leaf.listFiles()!!) need(child.delete(), "remove only empty fixture content cache")
        }
        if (leaf.exists()) need(leaf.delete(), "replace only empty owned cache leaf")
        val outside = File(root, "outside"); need(outside.mkdir(), "owned external sentinel")
        File(outside, "sentinel").writeText("untouched")
        val inside = File(leaf.parentFile, "inside-target").also { need(it.mkdir(), "owned inside target") }
        var locked: File? = null
        var permissions: Set<java.nio.file.attribute.PosixFilePermission>? = null
        try {
            when (kind) {
                "file" -> leaf.writeText("owned collision")
                "escape" -> Files.createSymbolicLink(leaf.toPath(), outside.toPath())
                "inside" -> Files.createSymbolicLink(leaf.toPath(), inside.toPath())
                "direct" -> Files.createSymbolicLink(leaf.toPath(), File(".").toPath())
                "dangling" -> Files.createSymbolicLink(leaf.toPath(), File(root, "absent").toPath())
                "self" -> Files.createSymbolicLink(leaf.toPath(), File(leaf.name).toPath())
                "mkdir-failure" -> {
                    locked = leaf.parentFile
                    permissions = Files.getPosixFilePermissions(locked.toPath())
                    Files.setPosixFilePermissions(locked.toPath(), PosixFilePermissions.fromString("r-x------"))
                    var denied = false
                    try { Files.createDirectory(File(locked, "permission-probe").toPath()) }
                    catch (_: java.nio.file.AccessDeniedException) { denied = true }
                    need(denied && !leaf.exists(), "OS denies mkdir independently of collision (requires unprivileged POSIX host)")
                }
                "missing" -> need(level == "trusted", "missing Context base only")
                else -> throw AssertionError("unknown negative kind")
            }
            val label = "$level/$kind/alias=$alias"
            f.reject(model, label)
            need(outside.list()!!.toSet() == setOf("sentinel") && File(outside, "sentinel").readText() == "untouched", "outside unchanged")
            need(inside.list()!!.isEmpty(), "inside link target unchanged")
            println("PASS rejected $label prepare+cachePath fakeNativeDelta=0 sentinels-preserved")
        } finally { if (locked != null) Files.setPosixFilePermissions(locked.toPath(), permissions!!) }
    }
    @JvmStatic fun main(args: Array<String>) {
        val root = File(args[0]); need(root.mkdir(), "fresh invocation root")
        val config = File(args[1]).readBytes()
        val only = args.getOrNull(2)
        if (only == null) {
            positive(File(root, "plain"), false, config)
            positive(File(root, "alias"), true, config)
        }
        for (alias in listOf(false, true)) {
            for (level in listOf("legacy-opencl", "custom-opencl", "variants", "content")) {
                for (kind in listOf("file", "escape", "inside", "direct", "dangling", "self", "mkdir-failure")) {
                    val id = "$level-$kind-$alias"
                    if (only == null || only == id) negative(File(root, id), level, kind, alias, config)
                }
            }
            for (kind in listOf("file", "missing")) {
                val id = "trusted-$kind-$alias"
                if (only == null || only == id) negative(File(root, id), "trusted", kind, alias, config)
            }
        }
        if (only != null) need(only == "legacy-opencl-inside-false" || only == "content-inside-false", "finite mutant case")
        println("PASS actual cache path contracts")
    }
}
