package org.lsposed.corepatch.hook

import android.annotation.SuppressLint
import android.os.Build
import android.os.Binder
import org.lsposed.corepatch.BinderCallerGuard
import org.lsposed.corepatch.Config
import org.lsposed.corepatch.XposedHelper.hookAround
import org.lsposed.corepatch.XposedHelper.hookBefore
import org.lsposed.corepatch.XposedHelper.hostClassLoader

object VerifyingSessionHook : BaseHook() {
    override val name = "VerifyingSessionHook"

    private const val INSTALL_DISABLE_VERIFICATION = 0x00080000

    @SuppressLint("PrivateApi")
    override fun hook() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            return
        }

        val verifyingSessionClazz =
            hostClassLoader.loadClass("com.android.server.pm.VerifyingSession")

        val installFlagsField =
            verifyingSessionClazz.getDeclaredField("mInstallFlags").apply { isAccessible = true }
        val handleStartVerifyMethod =
            verifyingSessionClazz.declaredMethods.first { m -> m.name == "handleStartVerify" }
        hookAround(
            handleStartVerifyMethod,
            before = { callback ->
                val session = callback.thisObject
                BinderCallerGuard.enterVerifyingSession(session)
                if (Config.isDisableVerificationAgentEnabled() &&
                    !BinderCallerGuard.isDroidGuardCaller(Binder.getCallingUid()) &&
                    session != null
                ) {
                    installFlagsField.setInt(
                        session,
                        installFlagsField.getInt(session) or INSTALL_DISABLE_VERIFICATION
                    )
                }
            },
            after = { BinderCallerGuard.exitInstallerScope() },
        )

        // These methods may run as separate PackageManager handler callbacks after
        // verification or rollback finishes, so they need their own session attribution.
        verifyingSessionClazz.declaredMethods
            .filter { it.name in setOf("handleVerificationFinished", "handleRollbackEnabled", "handleReturnCode") }
            .forEach { method ->
                hookAround(
                    method,
                    before = { callback ->
                        BinderCallerGuard.enterVerifyingSession(callback.thisObject)
                    },
                    after = { BinderCallerGuard.exitInstallerScope() },
                )
            }

        val isAdbVerificationEnabledMethod =
            verifyingSessionClazz.declaredMethods.first { m ->
                m.name == "isAdbVerificationEnabled" &&
                    m.returnType == Boolean::class.java
            }

        hookBefore(isAdbVerificationEnabledMethod) { callback ->
            if (Config.isDisableVerificationAgentEnabled()) {
                callback.returnAndSkip(false)
            }
        }
    }
}
