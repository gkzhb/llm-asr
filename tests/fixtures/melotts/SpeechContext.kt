package android.content

import android.app.KeyguardManager
import android.media.AudioManager
import android.os.PowerManager
import android.content.pm.PackageManager
import java.util.concurrent.Executor

open class ContentResolver
class ComponentName(val packageName: String)
interface ServiceConnection
open class Intent(val action: String) {
    var component: ComponentName? = null
    var `package`: String? = null
    fun setPackage(value: String): Intent { `package` = value; return this }
}
open class Context {
    val resolver = ContentResolver()
    open val contentResolver: ContentResolver get() = resolver
    val manager = PackageManager()
    open val packageManager: PackageManager get() = manager
    val keyguard = KeyguardManager()
    val power = PowerManager()
    val audio = AudioManager()
    val binds = mutableListOf<String?>()
    var bindingAvailable = true
    open fun getApplicationContext(): Context = this
    open fun <T> getSystemService(type: Class<T>): T? = type.cast(when (type) {
        KeyguardManager::class.java -> keyguard
        PowerManager::class.java -> power
        AudioManager::class.java -> audio
        else -> null
    })
    open fun bindService(intent: Intent, connection: ServiceConnection, flags: Int): Boolean {
        binds.add(intent.component?.packageName ?: intent.`package`); return bindingAvailable
    }
    open fun bindService(intent: Intent, flags: Int, executor: Executor, connection: ServiceConnection): Boolean = bindService(intent, connection, flags)
}
open class ContextWrapper(private val base: Context) : Context() {
    override val contentResolver: ContentResolver get() = base.contentResolver
    override val packageManager: PackageManager get() = base.packageManager
    override fun getApplicationContext(): Context = base.getApplicationContext()
    override fun <T> getSystemService(type: Class<T>): T? = base.getSystemService(type)
    override fun bindService(intent: Intent, connection: ServiceConnection, flags: Int) = base.bindService(intent, connection, flags)
    override fun bindService(intent: Intent, flags: Int, executor: Executor, connection: ServiceConnection) = base.bindService(intent, flags, executor, connection)
}
