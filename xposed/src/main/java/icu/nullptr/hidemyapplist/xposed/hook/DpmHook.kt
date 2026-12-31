package icu.nullptr.hidemyapplist.xposed.hook

import android.content.ComponentName
import android.os.Binder
import com.github.kyuubiran.ezxhelper.utils.findMethod
import com.github.kyuubiran.ezxhelper.utils.hookAfter
import de.robv.android.xposed.XC_MethodHook
import icu.nullptr.hidemyapplist.common.Constants
import icu.nullptr.hidemyapplist.xposed.*

/**
 * Masks DevicePolicyManager admin/owner enumeration. getActiveAdmins / isAdminActive and the
 * device/profile owner getters do not route through AppsFilter, so a hidden app registered as a
 * device admin or owner leaks its package name here. Ported from HMA-OSS DpmHook.
 */
class DpmHook(private val service: HMAService) : IFrameworkHook {

    companion object {
        private const val TAG = "DpmHook"
        private const val DPM = "com.android.server.devicepolicy.DevicePolicyManagerService"
        private const val OWNERS = "com.android.server.devicepolicy.Owners"
    }

    private val hooks = mutableListOf<XC_MethodHook.Unhook>()

    private fun callingApps(): Array<String>? {
        val uid = Binder.getCallingUid()
        if (uid == Constants.UID_SYSTEM) return null
        return Utils.binderLocalScope { service.pms.getPackagesForUid(uid) }
    }

    private fun hidden(pkg: String?): Boolean {
        if (pkg == null) return false
        val apps = callingApps() ?: return false
        return apps.any { service.shouldHide(it, pkg) }
    }

    private fun add(cls: String, method: String, cb: (XC_MethodHook.MethodHookParam) -> Unit) {
        val m = runCatching { findMethod(cls) { name == method } }.getOrNull() ?: return
        m.hookAfter { param ->
            runCatching { cb(param) }.onFailure { logE(TAG, "error in $method", it) }
        }.let { hooks.add(it) }
    }

    @Suppress("UNCHECKED_CAST")
    override fun load() {
        logI(TAG, "Load hook")
        add(DPM, "getActiveAdmins") { param ->
            val result = param.result as? List<ComponentName> ?: return@add
            val apps = callingApps() ?: return@add
            val filtered = result.filterNot { cn -> apps.any { service.shouldHide(it, cn.packageName) } }
            if (filtered.size != result.size) {
                service.filterCount += result.size - filtered.size
                param.result = filtered.ifEmpty { null }
            }
        }
        add(DPM, "isAdminActive") { param ->
            val cn = param.args.firstOrNull { it is ComponentName } as? ComponentName ?: return@add
            if (hidden(cn.packageName)) param.result = false
        }
        for (m in arrayOf("getDeviceOwnerComponent", "getProfileOwnerComponent")) {
            add(OWNERS, m) { param ->
                val cn = param.result as? ComponentName ?: return@add
                if (hidden(cn.packageName)) param.result = null
            }
        }
        for (m in arrayOf("getDeviceOwnerPackageName", "getProfileOwnerPackage")) {
            add(OWNERS, m) { param ->
                val pkg = param.result as? String ?: return@add
                if (hidden(pkg)) param.result = null
            }
        }
        if (hooks.isEmpty()) logW(TAG, "no DPM methods found on this build; skipping")
    }

    override fun unload() {
        hooks.forEach { it.unhook() }
        hooks.clear()
    }
}
