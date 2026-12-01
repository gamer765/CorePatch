package org.lsposed.corepatch

import android.os.Binder
import android.os.Process
import java.lang.reflect.Field
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.WeakHashMap

/** Skips CorePatch's behavior for calls originating from the user's DroidGuard app. */
internal object BinderCallerGuard {
    private const val TARGET_PACKAGE = "com.hunterx.droidguard"
    private const val UID_PER_USER = 100_000
    private const val UID_NOT_FOUND = -1

    private val targetUidByUser = ConcurrentHashMap<Int, Int>()
    private val clearedIdentityCallers = ThreadLocal.withInitial { mutableListOf<IdentityFrame>() }
    private val pendingIdentityClears = ThreadLocal.withInitial { mutableListOf<Int?>() }
    private val resolvingTargetUid = ThreadLocal.withInitial { false }
    private val sessionCallers = Collections.synchronizedMap(WeakHashMap<Any, Int>())

    private data class IdentityFrame(val token: Long, val uid: Int)

    fun isDroidGuardCaller(callingUid: Int): Boolean {
        if (isDroidGuardUid(callingUid)) return true

        // clearCallingIdentity() changes the Binder UID to system_server's UID. Retain
        // the original caller only until the matching restoreCallingIdentity() call.
        return callingUid == Process.SYSTEM_UID && clearedIdentityCallers.get().isNotEmpty()
    }

    fun beforeClearCallingIdentity() {
        if (resolvingTargetUid.get()) {
            pendingIdentityClears.get().add(null)
            return
        }
        val callingUid = Binder.getCallingUid()
        pendingIdentityClears.get().add(callingUid.takeIf(::isDroidGuardUid))
    }

    fun afterClearCallingIdentity(token: Long?) {
        val pending = pendingIdentityClears.get()
        if (pending.isEmpty()) return
        val callingUid = pending.removeAt(pending.lastIndex)
        if (pending.isEmpty()) pendingIdentityClears.remove()
        if (callingUid == null) return
        if (token != null) clearedIdentityCallers.get().add(IdentityFrame(token, callingUid))
    }

    fun afterRestoreCallingIdentity(token: Long?) {
        if (token == null) return
        val frames = clearedIdentityCallers.get()
        val index = frames.indexOfLast { it.token == token }
        if (index >= 0) frames.removeAt(index)
        if (frames.isEmpty()) clearedIdentityCallers.remove()
    }

    fun recordPackageInstallerSessionCaller(session: Any?, callingUid: Int) {
        if (session != null && isDroidGuardUid(callingUid)) {
            sessionCallers[session] = callingUid
        }
    }

    fun isDroidGuardPackageInstallerSession(session: Any?): Boolean {
        if (session == null) return false
        val recordedUid = sessionCallers[session]
        if (recordedUid != null && isDroidGuardUid(recordedUid)) return true

        // PackageInstallerSession performs some verification work on its Handler. On
        // that thread there is no Binder caller, so use the immutable session creator.
        val installerUid = readIntField(session, "mOriginalInstallerUid")
            ?: readIntField(session, "mInstallerUid")
            ?: return false
        return isDroidGuardUid(installerUid)
    }

    private fun readIntField(instance: Any, name: String): Int? {
        var type: Class<*>? = instance.javaClass
        while (type != null) {
            try {
                val field: Field = type.getDeclaredField(name)
                field.isAccessible = true
                return field.getInt(instance)
            } catch (_: NoSuchFieldException) {
                type = type.superclass
            } catch (_: Throwable) {
                return null
            }
        }
        return null
    }

    fun installIdentityHooks(classLoader: ClassLoader) {
        try {
            val binderClass = classLoader.loadClass("android.os.Binder")
            val clearMethod = binderClass.declaredMethods.firstOrNull {
                it.name == "clearCallingIdentity" && it.parameterCount == 0
            } ?: return
            val restoreMethod = binderClass.declaredMethods.firstOrNull {
                it.name == "restoreCallingIdentity" && it.parameterCount == 1 &&
                    it.parameterTypes[0] == java.lang.Long.TYPE
            } ?: return

            // Register restore first. If hooking clear fails, no thread-local state can
            // be left behind without a corresponding cleanup hook.
            XposedHelper.hookAround(
                restoreMethod,
                afterCallback = { callback ->
                    afterRestoreCallingIdentity(callback.args[0] as? Long)
                },
                skipCallbacksForDroidGuard = false,
            )
            XposedHelper.hookAround(
                clearMethod,
                beforeCallback = { beforeClearCallingIdentity() },
                afterCallback = { callback ->
                    afterClearCallingIdentity(callback.result as? Long)
                },
                skipCallbacksForDroidGuard = false,
            )
        } catch (t: Throwable) {
            XposedHelper.log("Failed to install Binder identity tracking hooks", t)
        }
    }

    private fun isDroidGuardUid(callingUid: Int): Boolean {
        // System and isolated framework callers cannot be the target application.
        if (callingUid < 10_000 || resolvingTargetUid.get()) return false

        val userId = callingUid / UID_PER_USER
        val targetUid = targetUidByUser[userId] ?: resolveTargetUid(userId).also {
            targetUidByUser[userId] = it ?: UID_NOT_FOUND
        } ?: return false

        return targetUid != UID_NOT_FOUND && callingUid == targetUid
    }

    private fun resolveTargetUid(userId: Int): Int? {
        val wasResolving = resolvingTargetUid.get()
        resolvingTargetUid.set(true)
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
            resolvingTargetUid.set(wasResolving)
        }
    }
}
