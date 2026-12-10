package org.llmasr.minimal

import android.app.Activity
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.widget.Toast

/** Drives actual MainActivity result/lifecycle; host shapes do not emulate Binder grants. */
object MeloPickerHost {
    private const val INVALID = "未选择有效的 MeloTTS 模型文件；请只选择一个本地模型包。"
    @JvmStatic fun main(args: Array<String>) {
        val shapes = args.firstOrNull()?.let { listOf(it) } ?: listOf(
            "data", "same", "clip", "conflict", "multiple", "text", "nested", "file", "empty", "missing", "malformed", "cancel")
        for (shape in shapes) selection(shape)
        MeloNavigationHost.picker()
        MeloNavigationHost.refresh()
        println("PASS real Activity Melo picker shape/rejection/lifecycle/refresh contracts")
    }
    private fun selection(shape: String) {
        NavigationContractTest.Fixture().use { f ->
            Toast.messages.clear()
            val a = f.main(null)
            NavigationContractTest.click(a, "转写")
            Handler.drain()
            NavigationContractTest.click(a, "安装 MeloTTS 模型")
            val ticket = a.request
            a.onPause()
            val uri = Uri.parse("content://fixture/public-model")
            val result = Intent()
            when (shape) {
                "data", "cancel" -> result.data = uri
                "same" -> { result.data = uri; result.clipData = ClipData.newRawUri("model", Uri.parse(uri.toString())) }
                "clip" -> result.clipData = ClipData.newRawUri("model", uri)
                "conflict" -> { result.data = uri; result.clipData = ClipData.newRawUri("model", Uri.parse("content://fixture/other")) }
                "multiple" -> { result.data = uri; result.clipData = ClipData.newRawUri("model", uri).apply { addItem(ClipData.Item(uri)) } }
                "text" -> { result.data = uri; result.clipData = ClipData.newPlainText("model", "content://fixture/not-a-uri") }
                "nested" -> result.clipData = ClipData(null, arrayOf("text/uri-list"), ClipData.Item(Intent().setData(uri)))
                "file" -> result.clipData = ClipData.newRawUri("model", Uri.parse("file:///synthetic/not-accessed"))
                "empty" -> result.clipData = ClipData.newRawUri("model", uri).apply { emptyForTest = true }
                "malformed" -> result.clipData = ClipData.newRawUri("model", uri).apply { failForTest = true }
                "missing" -> Unit
                else -> throw AssertionError("unknown fixture shape")
            }
            val code = if (shape == "cancel") Activity.RESULT_CANCELED else Activity.RESULT_OK
            a.onActivityResult(ticket, code, result)
            check(MeloGraphHost.melo(f.g).installs == 0 && Toast.messages.isEmpty()) { "paused selection must defer install and feedback" }
            a.onResume()
            val valid = shape in setOf("data", "same", "clip")
            check(MeloGraphHost.melo(f.g).installs == if (valid) 1 else 0) {
                "valid single content selection must start installation after resume: $shape"
            }
            check(Toast.messages == if (!valid && shape != "cancel") listOf(INVALID) else emptyList<String>()) {
                "invalid selection must visibly reject without leaking URI or provider exception: $shape"
            }
            a.onActivityResult(ticket, Activity.RESULT_OK, result)
            check(MeloGraphHost.melo(f.g).installs == if (valid) 1 else 0) { "duplicate result must not reopen provider" }
            a.onPause(); a.onDestroy()
        }
        println("PASS real Activity Melo picker $shape")
    }
    private fun check(ok: Boolean, message: () -> String) { if (!ok) throw AssertionError(message()) }
}
