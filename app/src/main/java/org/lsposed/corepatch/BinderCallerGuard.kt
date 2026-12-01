package org.lsposed.corepatch

import android.os.Binder
import java.util.concurrent.ConcurrentHashMap

/** Skips CorePatch's behavior for calls originating from the user's DroidGuard app. */
internal object BinderCallerGuard {
    private const val TARGET_PACKAGE = "com.hunterx.droidguard"
    private const val UID_PER_USER = 100_000
    private const val UID_NOT_FOUND = -1

    private val targetUidByUser = ConcurrentHashMap<Int, Int>()

    fun isDroidGuardCaller(callingUid: Int): Boolean {
        // System and isolated framework callers cannot be the target application.
        if (callingUid < 10_000) return false

        val userId = callingUid / UID_PER_USER
        val targetUid = targetUidByUser[userId] ?: resolveTargetUid(userId).also {
            targetUidByUser[userId] = it ?: UID_NOT_FOUND
        } ?: return false

        return targetUid != UID_NOT_FOUND && callingUid == targetUid
    }

    private fun resolveTargetUid(userId: Int): Int? {
        val token = Binder.clearCallingIdentity()
        return try {
            val appGlobals = Class.forName("android.app.AppGlobals")
            val packageManager = appGlobals.getMethod("getPackageManager").invoke(null)
                ?: return null
            val getPackageUid = packageManager.javaClass.methods.firstOrNull { method ->
                method.name == "getPackageUid" && method.parameterCount == 3 &&
                    method.parameterTypes[0] == String::class.java
            } ?: return null

            val flagType = getPackageUid.parameterTypes[1]
            val flags: Any = when (flagType) {
                java.lang.Long.TYPE -> 0L
                java.lang.Integer.TYPE -> 0
                else -> return null
            }
            (getPackageUid.invoke(packageManager, TARGET_PACKAGE, flags, userId) as? Number)
                ?.toInt()
        } catch (_: Throwable) {
            null
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }
}
