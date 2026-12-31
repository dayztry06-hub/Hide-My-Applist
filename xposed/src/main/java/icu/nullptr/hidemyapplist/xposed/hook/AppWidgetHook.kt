package icu.nullptr.hidemyapplist.xposed.hook

import android.appwidget.AppWidgetProviderInfo
import android.content.pm.ParceledListSlice
import android.os.Binder
import com.github.kyuubiran.ezxhelper.utils.findMethod
import com.github.kyuubiran.ezxhelper.utils.hookAfter
import de.robv.android.xposed.XC_MethodHook
import icu.nullptr.hidemyapplist.common.Constants
import icu.nullptr.hidemyapplist.xposed.*

/**
 * Masks AppWidgetServiceImpl.getInstalledProvidersForProfile. The app-widget provider list is
 * enumerated outside AppsFilter, so a hidden app that ships a widget (e.g. Termux) leaks its
 * package name via AppWidgetManager.getInstalledProviders(). Ported from HMA-OSS AWSImplHook
 * (added post-oss-177 in PR #211/#217).
 */
class AppWidgetHook(private val service: HMAService) : IFrameworkHook {

    companion object {
        private const val TAG = "AppWidgetHook"
        private const val CLASS = "com.android.server.appwidget.AppWidgetServiceImpl"
    }

    private var hook: XC_MethodHook.Unhook? = null

    @Suppress("UNCHECKED_CAST")
    override fun load() {
        logI(TAG, "Load hook")
        val method = runCatching { findMethod(CLASS) { name == "getInstalledProvidersForProfile" } }.getOrNull()
        if (method == null) {
            logW(TAG, "getInstalledProvidersForProfile not found on this build; skipping")
            return
        }
        hook = method.hookAfter { param ->
            runCatching {
                val callingUid = Binder.getCallingUid()
                if (callingUid == Constants.UID_SYSTEM) return@hookAfter
                val result = param.result as? ParceledListSlice<AppWidgetProviderInfo> ?: return@hookAfter
                val list = result.list
                if (list.isEmpty()) return@hookAfter
                val callingApps = Utils.binderLocalScope {
                    service.pms.getPackagesForUid(callingUid)
                } ?: return@hookAfter
                val filtered = list.filterNot { info ->
                    callingApps.any { service.shouldHide(it, info.provider.packageName) }
                }
                if (filtered.size != list.size) {
                    param.result = ParceledListSlice(filtered)
                    service.filterCount += list.size - filtered.size
                    logD(TAG, "@getInstalledProvidersForProfile: ${list.size - filtered.size} hidden for uid $callingUid")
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
