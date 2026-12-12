@file:Suppress("UNUSED_PARAMETER")
package android.content.pm

import android.content.Intent
class ApplicationInfo { var enabled = true }
class ServiceInfo { var packageName = "fixture.engine"; var enabled = true; var exported = true; var applicationInfo = ApplicationInfo() }
class ResolveInfo { var serviceInfo: ServiceInfo? = ServiceInfo() }
class PackageManager { var services: List<ResolveInfo> = listOf(ResolveInfo()); fun queryIntentServices(intent: Intent, flags: Int): List<ResolveInfo> = services }
