package org.lsposed.corepatch

import android.os.Binder
import android.os.SystemClock
import java.lang.reflect.Field
import java.util.concurrent.ConcurrentHashMap

/** Skips CorePatch's behavior for calls originating from the user's DroidGuard app. */
internal object BinderCallerGuard {
    private const val TARGET_PACKAGE = "com.hunterx.droidguard"
    private const val UID_PER_USER = 100_000
    private const val POSITIVE_CACHE_TTL_MS = 5 * 60 * 1000L
    private const val NEGATIVE_CACHE_TTL_MS = 5 * 1000L

    private data class CachedUid(val uid: Int?, val expiresAt: Long)
    private data class SessionUidFields(
        val originalInstallerUid: Field?,
        val installerUid: Field?,
    )

    private val targetUidByUser = ConcurrentHashMap<Int, CachedUid>()
    private val resolvingTargetUid = ThreadLocal<Boolean>()
    private val sessionUidFields = ConcurrentHashMap<Class<*>, SessionUidFields>()

    fun isDroidGuardCaller(callingUid: Int): Boolean = isDroidGuardUid(callingUid)

    fun isDroidGuardPackageInstallerSession(session: Any?): Boolean {
        if (session == null) return false
        val fields = sessionUidFields.computeIfAbsent(session.javaClass) { type ->
            SessionUidFields(
                findIntField(type, "mOriginalInstallerUid"),
                findIntField(type, "mInstallerUid"),
            )
        }

        return try {
            val originalUid = fields.originalInstallerUid?.getInt(session)
            if (originalUid != null && isDroidGuardUid(originalUid)) return true

            val installerUid = fields.installerUid?.getInt(session)
            installerUid != null && isDroidGuardUid(installerUid)
        } catch (_: Throwable) {
            false
        }
    }

    private fun findIntField(type: Class<*>, name: String): Field? {
        var current: Class<*>? = type
        while (current != null) {
            try {
                return current.getDeclaredField(name).takeIf { field ->
                    if (field.type != Integer.TYPE) return@takeIf false
                    field.isAccessible = true
                    true
                }
            } catch (_: NoSuchFieldException) {
                current = current.superclass
            } catch (_: Throwable) {
                return null
            }
        }
        return null
    }

    private fun isDroidGuardUid(callingUid: Int): Boolean {
        if (callingUid < 0 || callingUid % UID_PER_USER < 10_000 ||
            resolvingTargetUid.get() == true
        ) return false

        val userId = callingUid / UID_PER_USER
        val targetUid = getTargetUidForUser(userId) ?: return false
        return callingUid == targetUid
    }

    private fun getTargetUidForUser(userId: Int): Int? {
        val now = SystemClock.elapsedRealtime()
        targetUidByUser[userId]?.let { cached ->
            if (now < cached.expiresAt) return cached.uid
        }

        val uid = resolveTargetUid(userId)
        val ttl = if (uid == null) NEGATIVE_CACHE_TTL_MS else POSITIVE_CACHE_TTL_MS
        targetUidByUser[userId] = CachedUid(uid, SystemClock.elapsedRealtime() + ttl)
        return uid
    }

    private fun resolveTargetUid(userId: Int): Int? {
        if (resolvingTargetUid.get() == true) return null
        resolvingTargetUid.set(true)
        try {
            val identityToken = Binder.clearCallingIdentity()
            try {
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
                return (getPackageUid.invoke(packageManager, TARGET_PACKAGE, flags, userId)
                    as? Number)?.toInt()?.takeIf { it >= 10_000 }
            } finally {
                Binder.restoreCallingIdentity(identityToken)
            }
        } catch (_: Throwable) {
            return null
        } finally {
            resolvingTargetUid.remove()
        }
    }
}
