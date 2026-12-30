package icu.nullptr.hidemyapplist.xposed.hook

import android.Manifest
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Build
import android.util.ArrayMap
import com.github.kyuubiran.ezxhelper.utils.findMethodOrNull
import com.github.kyuubiran.ezxhelper.utils.hookAfter
import de.robv.android.xposed.XC_MethodHook
import icu.nullptr.hidemyapplist.common.Constants
import icu.nullptr.hidemyapplist.xposed.*

/**
 * Closes the checkUidPermission / checkPermission app-list leak.
 *
 * Dr-TSNG's HMA hides packages at the shouldFilterApplication chokepoint, which covers
 * getPackagesForUid / getInstalledPackages. But permission-by-uid queries do NOT go
 * through that filter: a detector can walk app uids, call checkUidPermission(perm, uid)
 * (or ActivityManagerService.checkPermission), and find a uid that is GRANTED a
 * permission while getPackagesForUid returns empty for it — a contradiction that reveals
 * a hidden package. This is the "UID permission visibility" discrepancy flagged by
 * detectors such as Duck Detector.
 *
 * This hook is a port of HMA-OSS's PermissionManagerHook. After the real method returns
 * GRANTED, if the target uid's package should be hidden from the caller, the result is
 * rewritten to DENIED — unless the uid is a legitimate system uid that actually holds the
 * permission (preserved via SystemConfigUtils.systemPermissions), so system behaviour is
 * not broken.
 *
 * Background (from HMA-OSS):
 *  - Android 10-14: sharedUid packages (e.g. Termux) leaked.
 *  - Android 15 - 17 QPR1: all packages leaked.
 *  - Android 17 QPR2+: Google added withFilteredSnapshot for checkUidPermission, so the
 *    real method already returns DENIED for a filtered package and this hook no-ops.
 */
class PermissionManagerHook(private val service: HMAService) : IFrameworkHook {

    companion object {
        private const val TAG = "PermissionManagerHook"

        // Hidden framework constants (not in the public SDK).
        private const val INTERACT_ACROSS_USERS = "android.permission.INTERACT_ACROSS_USERS"
        private const val INTERACT_ACROSS_USERS_FULL = "android.permission.INTERACT_ACROSS_USERS_FULL"

        private const val PERMISSION_MANAGER_SERVICE_CLASS =
            "com.android.server.pm.permission.PermissionManagerService"
        private const val ACTIVITY_MANAGER_SERVICE_CLASS =
            "com.android.server.am.ActivityManagerService"
    }

    /**
     * A permission is also effectively granted when the uid holds a stronger permission that
     * implies it. Mirrors HMA-OSS so a legit system uid keeps the correct answer.
     */
    private val fullerPermissions = ArrayMap<String, String>().apply {
        this[Manifest.permission.ACCESS_COARSE_LOCATION] = Manifest.permission.ACCESS_FINE_LOCATION
        this[INTERACT_ACROSS_USERS] = INTERACT_ACROSS_USERS_FULL
    }

    private val hooks = mutableListOf<XC_MethodHook.Unhook>()

    override fun load() {
        logI(TAG, "Load hook")

        // PermissionManagerService.checkUidPermission(permName, uid[, deviceId]) — Android 10+.
        findMethodOrNull(PERMISSION_MANAGER_SERVICE_CLASS, findSuper = true) {
            name == "checkUidPermission"
        }?.hookAfter { param ->
            runCatching {
                if ((param.result as? Int) != PackageManager.PERMISSION_GRANTED) return@hookAfter
                // Resolved by type to stay robust against arg-order changes across versions.
                val permissionName = param.args.firstOrNull { it is String } as? String ?: return@hookAfter
                val targetUid = param.args.firstOrNull { it is Int } as? Int ?: return@hookAfter
                // Android Q passed the caller uid explicitly at index 4; otherwise use the binder caller.
                val callingUid = if (Build.VERSION.SDK_INT == Build.VERSION_CODES.Q) {
                    param.args.getOrNull(4) as? Int
                } else {
                    Binder.getCallingUid()
                }
                maybeHidePermission(param, "checkUidPermission", callingUid, targetUid, permissionName)
            }.onFailure {
                logE(TAG, "Fatal error occurred, disable hooks", it)
                unload()
            }
        }?.let(hooks::add)

        // ActivityManagerService.checkPermission / checkPermissionForDevice(permission, pid, uid[, ...]).
        for (methodName in arrayOf("checkPermission", "checkPermissionForDevice")) {
            findMethodOrNull(ACTIVITY_MANAGER_SERVICE_CLASS, findSuper = true) {
                name == methodName
            }?.hookAfter { param ->
                runCatching {
                    if ((param.result as? Int) != PackageManager.PERMISSION_GRANTED) return@hookAfter
                    val permissionName = param.args.getOrNull(0) as? String ?: return@hookAfter
                    val targetUid = param.args.getOrNull(2) as? Int ?: return@hookAfter
                    maybeHidePermission(param, methodName, Binder.getCallingUid(), targetUid, permissionName)
                }.onFailure {
                    logE(TAG, "Fatal error occurred, disable hooks", it)
                    unload()
                }
            }?.let(hooks::add)
        }
    }

    private fun maybeHidePermission(
        param: XC_MethodHook.MethodHookParam,
        methodName: String,
        callingUid: Int?,
        targetUid: Int,
        permissionName: String,
    ) {
        if (callingUid == null || callingUid == Constants.UID_SYSTEM) return

        // Resolve names as system (clear calling identity) so the real package behind the uid
        // is seen regardless of visibility filtering applied to the original caller.
        val targetApp = Utils.binderLocalScope {
            service.pms.getPackagesForUid(targetUid)
        }?.firstOrNull() ?: return
        val callingApps = Utils.binderLocalScope {
            service.pms.getPackagesForUid(callingUid)
        } ?: return

        val caller = callingApps.firstOrNull { service.shouldHide(it, targetApp) } ?: return

        param.result = returnSystemUidGrantedPermission(targetUid, permissionName)
        service.filterCount++
        logD(TAG, "@$methodName caller: $callingUid $caller, target: $targetUid $targetApp ($permissionName)")
    }

    /**
     * Replica of AOSP PermissionService's system-uid permission check: a system uid keeps a
     * GRANTED result for a permission it genuinely holds (directly or via a fuller permission);
     * everything else is rewritten to DENIED.
     */
    private fun returnSystemUidGrantedPermission(uid: Int, permissionName: String): Int {
        val uidPermissions = SystemConfigUtils.systemPermissions[uid] ?: return PackageManager.PERMISSION_DENIED
        if (permissionName in uidPermissions) return PackageManager.PERMISSION_GRANTED
        val fuller = fullerPermissions[permissionName]
        if (fuller != null && fuller in uidPermissions) return PackageManager.PERMISSION_GRANTED
        return PackageManager.PERMISSION_DENIED
    }

    override fun unload() {
        hooks.forEach { it.unhook() }
        hooks.clear()
    }
}
