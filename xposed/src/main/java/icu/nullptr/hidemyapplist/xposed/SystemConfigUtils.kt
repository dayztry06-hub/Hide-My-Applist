package icu.nullptr.hidemyapplist.xposed

import android.util.ArraySet
import android.util.SparseArray
import com.github.kyuubiran.ezxhelper.utils.findMethod

/**
 * Reads SystemConfig's static system-permission map (uid -> granted permissions).
 *
 * Ported from HMA-OSS's SystemConfigUtils. Used by PermissionManagerHook so that a
 * rewritten checkUidPermission / checkPermission result still returns GRANTED for a
 * legitimate system uid that actually holds the permission, instead of breaking it.
 *
 * Resolved against EzXHelper's classloader, which HMAService initialises to the
 * system_server classloader, so com.android.server.SystemConfig is reachable here.
 */
@Suppress("UNCHECKED_CAST")
object SystemConfigUtils {

    private val systemConfig: Any? by lazy {
        runCatching {
            findMethod("com.android.server.SystemConfig") { name == "getInstance" }.invoke(null)
        }.getOrNull()
    }

    val systemPermissions: SparseArray<ArraySet<String>> by lazy {
        runCatching {
            findMethod("com.android.server.SystemConfig") { name == "getSystemPermissions" }
                .invoke(systemConfig) as SparseArray<ArraySet<String>>
        }.getOrElse { SparseArray() }
    }
}
