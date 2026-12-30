package icu.nullptr.hidemyapplist.xposed.hook

import android.content.pm.PackageInstaller
import android.os.Process
import com.github.kyuubiran.ezxhelper.utils.findMethodOrNull
import com.github.kyuubiran.ezxhelper.utils.hookBefore
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedHelpers
import icu.nullptr.hidemyapplist.common.Constants
import icu.nullptr.hidemyapplist.xposed.*
import java.lang.reflect.Constructor

/**
 * Masks the PackageInstaller MODE_INHERIT_EXISTING package-existence side-channel.
 *
 * A caller can open a PackageInstaller session with MODE_INHERIT_EXISTING and
 * appPackageName = <target>. During validation the system throws
 * PackageManagerException(-2, "Missing existing base package") when that base package does
 * not exist, and proceeds otherwise — so the caller learns whether <target> is installed
 * without ever listing packages. This is the probe Duck Detector runs as
 * "PackageInstaller existence".
 *
 * Ported from HMA-OSS PR #219. When the session is MODE_INHERIT_EXISTING, owned by a regular
 * app, and the target package is hidden from the session's installer uid, we make validation
 * throw the exact "Missing existing base package" exception — identical to the absent-package
 * case — so existence stays invisible.
 */
class PackageInstallerSessionHook(private val service: HMAService) : IFrameworkHook {

    companion object {
        private const val TAG = "PackageInstallerSessionHook"
        private const val INSTALL_FAILED_INVALID_APK = -2
        private const val MISSING_EXISTING_BASE_PACKAGE = "Missing existing base package"
        private const val PER_USER_RANGE = 100000
        private const val PACKAGE_INSTALLER_SESSION_CLASS =
            "com.android.server.pm.PackageInstallerSession"
        private const val PACKAGE_MANAGER_EXCEPTION_CLASS =
            "com.android.server.pm.PackageManagerException"
    }

    @Volatile
    private var pmExceptionCtor: Constructor<*>? = null

    private val hooks = mutableListOf<XC_MethodHook.Unhook>()

    override fun load() {
        logI(TAG, "Load hook")

        // validateApkInstallLocked is the modern name; validateInstallLocked the older fallback.
        val method = findMethodOrNull(PACKAGE_INSTALLER_SESSION_CLASS, findSuper = true) {
            name == "validateApkInstallLocked"
        } ?: findMethodOrNull(PACKAGE_INSTALLER_SESSION_CLASS, findSuper = true) {
            name == "validateInstallLocked"
        }
        if (method == null) {
            logI(TAG, "No validate*InstallLocked method found, skipping")
            return
        }

        hooks += method.hookBefore { param ->
            runCatching {
                val session = param.thisObject
                val params = XposedHelpers.getObjectField(session, "params") ?: return@hookBefore
                val mode = XposedHelpers.getIntField(params, "mode")
                if (mode != PackageInstaller.SessionParams.MODE_INHERIT_EXISTING) return@hookBefore

                val targetPackage = XposedHelpers.getObjectField(params, "appPackageName") as? String
                if (targetPackage.isNullOrEmpty()) return@hookBefore

                val callingUid = XposedHelpers.getIntField(session, "mInstallerUid")
                // Only regular app installers; leave system and non-app uids untouched.
                if (callingUid < 0 ||
                    callingUid == Constants.UID_SYSTEM ||
                    callingUid % PER_USER_RANGE < Process.FIRST_APPLICATION_UID
                ) return@hookBefore

                val callingApps = Utils.binderLocalScope {
                    service.pms.getPackagesForUid(callingUid)
                } ?: return@hookBefore
                val caller = callingApps.firstOrNull { service.shouldHide(it, targetPackage) }
                    ?: return@hookBefore

                val exception = createMissingBasePackageException(session.javaClass.classLoader)
                    ?: return@hookBefore
                param.throwable = exception
                service.filterCount++
                logD(TAG, "@validate: hiding $targetPackage from $caller ($callingUid)")
            }.onFailure {
                logE(TAG, "Fatal error occurred, disable hooks", it)
                unload()
            }
        }
    }

    /** Builds PackageManagerException(-2, "Missing existing base package") via the server classloader. */
    private fun createMissingBasePackageException(classLoader: ClassLoader?): Throwable? {
        val ctor = pmExceptionCtor ?: runCatching {
            Class.forName(PACKAGE_MANAGER_EXCEPTION_CLASS, false, classLoader)
                .getDeclaredConstructor(Int::class.java, String::class.java)
                .apply { isAccessible = true }
        }.onFailure {
            logE(TAG, "Failed to resolve PackageManagerException(int, String)", it)
        }.getOrNull()?.also { pmExceptionCtor = it } ?: return null

        return runCatching {
            ctor.newInstance(INSTALL_FAILED_INVALID_APK, MISSING_EXISTING_BASE_PACKAGE) as Throwable
        }.onFailure {
            logE(TAG, "Failed to instantiate PackageManagerException", it)
        }.getOrNull()
    }

    override fun unload() {
        hooks.forEach { it.unhook() }
        hooks.clear()
    }
}
