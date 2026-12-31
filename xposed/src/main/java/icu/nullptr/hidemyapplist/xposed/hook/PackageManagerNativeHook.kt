package icu.nullptr.hidemyapplist.xposed.hook

import android.os.Binder
import com.github.kyuubiran.ezxhelper.utils.findMethod
import com.github.kyuubiran.ezxhelper.utils.hookAfter
import de.robv.android.xposed.XC_MethodHook
import icu.nullptr.hidemyapplist.common.Constants
import icu.nullptr.hidemyapplist.xposed.*
import java.util.concurrent.atomic.AtomicReference

/**
 * Masks the IPackageManagerNative.getNamesForUids reverse-lookup side-channel.
 *
 * getPackagesForUid (hooked by PmsHookTargetXX) is routed through AppsFilter, but
 * getNamesForUids on PackageManagerNative (the "package_native" binder) is NOT: a caller can
 * map a hidden app's uid straight back to its package name. When that name comes back while the
 * package is absent from the installed list, behavioural detectors flag "app list hiding active".
 *
 * Ported from HMA-OSS PmsHookPMN. We blank (set to "") the name of any uid whose package should
 * be hidden from the calling app, matching the server's convention for an unresolved entry.
 */
class PackageManagerNativeHook(private val service: HMAService) : IFrameworkHook {

    companion object {
        private const val TAG = "PackageManagerNativeHook"
        private val CLASS_CANDIDATES = arrayOf(
            "com.android.server.pm.PackageManagerNative",
            "com.android.server.pm.PackageManagerService\$PackageManagerNative"
        )
    }

    private var hook: XC_MethodHook.Unhook? = null
    private val lastFilteredApp = AtomicReference<String?>(null)

    @Suppress("UNCHECKED_CAST")
    override fun load() {
        logI(TAG, "Load hook")
        val method = CLASS_CANDIDATES.firstNotNullOfOrNull { cls ->
            runCatching { findMethod(cls) { name == "getNamesForUids" } }.getOrNull()
        }
        if (method == null) {
            logW(TAG, "getNamesForUids not found on this build; skipping")
            return
        }
        hook = method.hookAfter { param ->
            runCatching {
                val callingUid = Binder.getCallingUid()
                if (callingUid == Constants.UID_SYSTEM) return@hookAfter
                val uids = param.args[0] as? IntArray ?: return@hookAfter
                val names = param.result as? Array<String?> ?: return@hookAfter
                if (uids.size != names.size) return@hookAfter
                val callingApps = Utils.binderLocalScope {
                    service.pms.getPackagesForUid(callingUid)
                } ?: return@hookAfter

                var filtered = 0
                for (i in uids.indices) {
                    val raw = names[i]?.takeIf { it.isNotEmpty() } ?: continue
                    val pkg = if (raw.startsWith("shared:")) raw.removePrefix("shared:") else raw
                    if (callingApps.any { service.shouldHide(it, pkg) }) {
                        names[i] = ""
                        filtered++
                    }
                }

                if (filtered > 0) {
                    service.filterCount += filtered
                    val caller = callingApps.firstOrNull()
                    val last = lastFilteredApp.getAndSet(caller)
                    if (last != caller) logI(TAG, "@getNamesForUids: query from $caller")
                    logD(TAG, "@getNamesForUids: $filtered entries filtered for uid $callingUid")
                }
            }.onFailure {
                logE(TAG, "Fatal error occurred, disable hook", it)
                unload()
            }
        }
    }

    override fun unload() {
        hook?.unhook()
        hook = null
    }
}
