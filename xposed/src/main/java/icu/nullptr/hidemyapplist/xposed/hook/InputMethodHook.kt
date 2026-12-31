package icu.nullptr.hidemyapplist.xposed.hook

import android.os.Binder
import android.view.inputmethod.InputMethodInfo
import com.github.kyuubiran.ezxhelper.utils.findMethod
import com.github.kyuubiran.ezxhelper.utils.hookAfter
import de.robv.android.xposed.XC_MethodHook
import icu.nullptr.hidemyapplist.common.Constants
import icu.nullptr.hidemyapplist.xposed.*

/**
 * Masks InputMethodManagerService.getInputMethodList(Internal). The full IME list is enumerated
 * outside AppsFilter, so a hidden app that declares an input method leaks its package name here.
 * Handles the Android 14+ InputMethodInfoSafeList wrapper via its static extractFrom/create.
 * Ported from HMA-OSS ImmHook (list-enumeration part only).
 */
class InputMethodHook(private val service: HMAService) : IFrameworkHook {

    companion object {
        private const val TAG = "InputMethodHook"
        private const val CLASS = "com.android.server.inputmethod.InputMethodManagerService"
    }

    private val hooks = mutableListOf<XC_MethodHook.Unhook>()

    private fun filterList(callingUid: Int, list: List<InputMethodInfo>): List<InputMethodInfo> {
        val callingApps = Utils.binderLocalScope {
            service.pms.getPackagesForUid(callingUid)
        } ?: return list
        return list.filterNot { imi -> callingApps.any { service.shouldHide(it, imi.packageName) } }
    }

    @Suppress("UNCHECKED_CAST")
    override fun load() {
        logI(TAG, "Load hook")
        for (mName in arrayOf("getInputMethodList", "getInputMethodListInternal")) {
            val method = runCatching { findMethod(CLASS) { name == mName } }.getOrNull() ?: continue
            val h = method.hookAfter { param ->
                runCatching {
                    val callingUid = Binder.getCallingUid()
                    if (callingUid == Constants.UID_SYSTEM) return@hookAfter
                    val current = param.result ?: return@hookAfter
                    val cls = current.javaClass
                    if (cls.simpleName == "InputMethodInfoSafeList") {
                        val extract = cls.getDeclaredMethod("extractFrom", cls).apply { isAccessible = true }
                        val inList = extract.invoke(null, current) as? List<InputMethodInfo> ?: return@hookAfter
                        val filtered = filterList(callingUid, inList)
                        if (filtered.size != inList.size) {
                            val create = cls.getDeclaredMethod("create", List::class.java).apply { isAccessible = true }
                            param.result = create.invoke(null, filtered)
                            service.filterCount += inList.size - filtered.size
                        }
                    } else if (current is List<*>) {
                        val inList = current as List<InputMethodInfo>
                        val filtered = filterList(callingUid, inList)
                        if (filtered.size != inList.size) {
                            param.result = filtered
                            service.filterCount += inList.size - filtered.size
                        }
                    }
                }.onFailure {
                    logE(TAG, "error in $mName", it)
                }
            }
            hooks.add(h)
        }
        if (hooks.isEmpty()) logW(TAG, "getInputMethodList not found on this build; skipping")
    }

    override fun unload() {
        hooks.forEach { it.unhook() }
        hooks.clear()
    }
}
