package org.lsposed.corepatch.hook

import android.annotation.SuppressLint
import org.lsposed.corepatch.BinderCallerGuard
import org.lsposed.corepatch.XposedHelper.hookAfterEvenWhenDisabled
import org.lsposed.corepatch.XposedHelper.hostClassLoader
import org.lsposed.corepatch.XposedHelper.log

/** Re-enables CorePatch after all observed DroidGuard processes have exited. */
object DroidGuardProcessLifecycleHook : BaseHook() {
    override val name = "DroidGuardProcessLifecycleHook"

    @SuppressLint("PrivateApi")
    override fun hook() {
        val activityManagerService =
            hostClassLoader.loadClass("com.android.server.am.ActivityManagerService")
        val processDeathMethods = activityManagerService.declaredMethods
            .filter { method ->
                method.name in setOf("handleAppDiedLocked", "appDiedLocked") &&
                    method.parameterTypes.any { it.simpleName == "ProcessRecord" }
            }
        if (processDeathMethods.isEmpty()) {
            log("ActivityManager process-death method not found; global guard will remain latched")
            return
        }
        processDeathMethods.forEach { method ->
            hookAfterEvenWhenDisabled(method) { callback ->
                BinderCallerGuard.onActivityManagerProcessDied(
                    callback.thisObject,
                    callback.args,
                )
            }
        }
    }
}
