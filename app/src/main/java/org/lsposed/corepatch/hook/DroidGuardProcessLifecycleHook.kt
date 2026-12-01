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

        activityManagerService.declaredConstructors.forEach { constructor ->
            hookAfterEvenWhenDisabled(constructor) { callback ->
                BinderCallerGuard.onActivityManagerReady(callback.thisObject)
            }
        }

        val processDeathMethods = activityManagerService.declaredMethods
            .filter { method ->
                method.name in setOf("handleAppDiedLocked", "appDiedLocked") &&
                    method.parameterTypes.any { it.simpleName == "ProcessRecord" }
            }
        if (processDeathMethods.isEmpty()) {
            log("ActivityManager process-death method not found; using process-list polling only")
        }
        processDeathMethods.forEach { method ->
            hookAfterEvenWhenDisabled(method) { callback ->
                BinderCallerGuard.onActivityManagerProcessDied(
                    callback.thisObject,
                    callback.args,
                )
            }
        }

        activityManagerService.declaredMethods
            .filter { it.name == "systemReady" }
            .forEach { method ->
                hookAfterEvenWhenDisabled(method) { callback ->
                    BinderCallerGuard.onActivityManagerReady(callback.thisObject)
                }
            }
    }
}
