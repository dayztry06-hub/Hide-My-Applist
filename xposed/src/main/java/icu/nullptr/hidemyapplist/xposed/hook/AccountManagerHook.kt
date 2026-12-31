package icu.nullptr.hidemyapplist.xposed.hook

import android.accounts.AuthenticatorDescription
import android.os.Binder
import com.github.kyuubiran.ezxhelper.utils.findMethod
import com.github.kyuubiran.ezxhelper.utils.hookAfter
import de.robv.android.xposed.XC_MethodHook
import icu.nullptr.hidemyapplist.common.Constants
import icu.nullptr.hidemyapplist.xposed.*

/**
 * Masks AccountManagerService.getAuthenticatorTypes. Account-authenticator enumeration does not
 * route through AppsFilter, so a hidden app that registers an account authenticator leaks its
 * package name here even when hidden from the installed list. Ported from HMA-OSS AccountManagerHook.
 */
class AccountManagerHook(private val service: HMAService) : IFrameworkHook {

    companion object {
        private const val TAG = "AccountManagerHook"
        private const val CLASS = "com.android.server.accounts.AccountManagerService"
    }

    private var hook: XC_MethodHook.Unhook? = null

    @Suppress("UNCHECKED_CAST")
    override fun load() {
        logI(TAG, "Load hook")
        val method = runCatching { findMethod(CLASS) { name == "getAuthenticatorTypes" } }.getOrNull()
        if (method == null) {
            logW(TAG, "getAuthenticatorTypes not found on this build; skipping")
            return
        }
        hook = method.hookAfter { param ->
            runCatching {
                val callingUid = Binder.getCallingUid()
                if (callingUid == Constants.UID_SYSTEM) return@hookAfter
                val result = param.result as? Array<AuthenticatorDescription> ?: return@hookAfter
                val callingApps = Utils.binderLocalScope {
                    service.pms.getPackagesForUid(callingUid)
                } ?: return@hookAfter
                val filtered = result.filterNot { desc ->
                    callingApps.any { service.shouldHide(it, desc.packageName) }
                }
                if (filtered.size != result.size) {
                    param.result = filtered.toTypedArray()
                    service.filterCount += result.size - filtered.size
                    logD(TAG, "@getAuthenticatorTypes: ${result.size - filtered.size} hidden for uid $callingUid")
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
