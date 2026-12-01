package org.lsposed.corepatch.hook

import android.annotation.SuppressLint
import org.lsposed.corepatch.BinderCallerGuard
import org.lsposed.corepatch.Config
import org.lsposed.corepatch.XposedHelper.deoptimize
import org.lsposed.corepatch.XposedHelper.findClassIfExists
import org.lsposed.corepatch.XposedHelper.hookAround
import org.lsposed.corepatch.XposedHelper.hookBefore
import org.lsposed.corepatch.XposedHelper.hostClassLoader
import org.lsposed.corepatch.XposedHelper.log

object PackageInstallerSessionHook : BaseHook() {
    override val name = "PackageInstallerSessionHook"

    @SuppressLint("PrivateApi")
    override fun hook() {
        val packageInstallerSessionClazz =
            hostClassLoader.loadClass("com.android.server.pm.PackageInstallerSession")

        packageInstallerSessionClazz.declaredMethods
            .filter { it.name == "handleInstall" }
            .forEach { method ->
                hookAround(
                    method,
                    before = { callback ->
                        BinderCallerGuard.enterPackageInstallerSession(callback.thisObject)
                    },
                    after = { BinderCallerGuard.exitInstallerScope() },
                )
            }

        findClassIfExists("com.android.server.pm.VerifyingSession")
            ?.declaredMethods
            ?.filter { it.name == "start" && it.parameterCount == 0 }
            ?.forEach { method ->
                hookAround(
                    method,
                    before = { callback ->
                        BinderCallerGuard.enterVerifyingSession(callback.thisObject)
                    },
                    after = { BinderCallerGuard.exitInstallerScope() },
                )
            }

        // https://android.googlesource.com/platform/frameworks/base/+/android16-qpr2-release/services/core/java/com/android/server/pm/PackageInstallerSession.java#3051
        val shouldUseVerificationServiceMethod =
            packageInstallerSessionClazz.declaredMethods.firstOrNull { method ->
                method.name == "shouldUseVerificationService" &&
                    method.parameterCount == 0 && method.returnType == Boolean::class.java
            } ?: return

        // Deoptimize caller so inlined checks still reach hook
        val startDeveloperVerificationSessionMethod =
            packageInstallerSessionClazz.declaredMethods.firstOrNull { method ->
                method.name == "startDeveloperVerificationSession"
            }
        if (startDeveloperVerificationSessionMethod == null) {
            log("startDeveloperVerificationSession not found; hooking non-inlined callers only")
        } else if (!deoptimize(startDeveloperVerificationSessionMethod)) {
            log("failed to deoptimize startDeveloperVerificationSession")
        }

        // Let the system complete the skipped verification and continue installation
        hookBefore(shouldUseVerificationServiceMethod) { callback ->
            if (Config.isDisableDeveloperVerificationEnabled() &&
                !BinderCallerGuard.isDroidGuardPackageInstallerSession(callback.thisObject)
            ) {
                callback.returnAndSkip(false)
            }
        }
    }
}
