package icu.nullptr.hidemyapplist.xposed.hook

import android.app.usage.UsageStats
import android.content.pm.ParceledListSlice
import com.github.kyuubiran.ezxhelper.utils.findMethod
import com.github.kyuubiran.ezxhelper.utils.hookAfter
import de.robv.android.xposed.XC_MethodHook
import icu.nullptr.hidemyapplist.xposed.*

/**
 * Masks UsageStatsService.queryUsageStats. A caller holding PACKAGE_USAGE_STATS can enumerate
 * package names from usage records, bypassing AppsFilter. The calling package is passed as an
 * argument, so we filter its hidden targets out of the returned list. Ported from HMA-OSS UsageStatsHook.
 */
class UsageStatsHook(private val service: HMAService) : IFrameworkHook {

    companion object {
        private const val TAG = "UsageStatsHook"
        private const val CLASS = "com.android.server.usage.UsageStatsService\$BinderService"
    }

    private var hook: XC_MethodHook.Unhook? = null

    @Suppress("UNCHECKED_CAST")
    override fun load() {
        logI(TAG, "Load hook")
        val method = runCatching { findMethod(CLASS) { name == "queryUsageStats" } }.getOrNull()
        if (method == null) {
            logW(TAG, "queryUsageStats not found on this build; skipping")
            return
        }
        hook = method.hookAfter { param ->
            runCatching {
                val result = param.result as? ParceledListSlice<UsageStats> ?: return@hookAfter
                val caller = param.args.filterIsInstance<String>().lastOrNull() ?: return@hookAfter
                val list = result.list
                val filtered = list.filterNot { service.shouldHide(caller, it.packageName) }
                if (filtered.size != list.size) {
                    service.filterCount += list.size - filtered.size
                    param.result = ParceledListSlice(filtered)
                    logD(TAG, "@queryUsageStats: ${list.size - filtered.size} hidden from $caller")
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
