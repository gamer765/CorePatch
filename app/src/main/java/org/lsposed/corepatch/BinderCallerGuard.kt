package org.lsposed.corepatch

import android.os.Binder
import android.os.Process
import android.os.SystemClock
import java.lang.reflect.Field
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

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
    private val activeInstallerUid = ThreadLocal<Int>()
    private val previousInstallerUids = ThreadLocal<MutableList<Int?>>()
    private val suppressedUids = ConcurrentHashMap.newKeySet<Int>()
    private val suppressionGenerations = ConcurrentHashMap<Int, Long>()
    private val suppressionLock = Any()
    private val watchdogWarningLogged = AtomicBoolean(false)
    private val watchdogExecutor = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "CorePatch-DroidGuard-watchdog").apply { isDaemon = true }
    }
    @Volatile
    private var activityManagerService: Any? = null
    private var watchdogFuture: ScheduledFuture<*>? = null

    @Volatile
    private var globallyDisabled = false

    fun isGloballyDisabled(): Boolean = globallyDisabled

    fun observeCallerWhileGloballyDisabled(callingUid: Int) {
        if (callingUid < 0 || callingUid % UID_PER_USER < 10_000) return
        val userId = callingUid / UID_PER_USER
        if (targetUidByUser[userId]?.uid == callingUid) activateGlobalSuppression(callingUid)
    }

    /** Latch all CorePatch callbacks off until every observed DroidGuard UID process exits. */
    fun shouldBypassCorePatch(callingUid: Int): Boolean {
        if (globallyDisabled) {
            observeCallerWhileGloballyDisabled(callingUid)
            return true
        }
        if (isDroidGuardUid(callingUid)) {
            activateGlobalSuppression(callingUid)
            return true
        }
        return globallyDisabled || isDroidGuardCaller(callingUid)
    }

    private fun activateGlobalSuppression(uid: Int) {
        synchronized(suppressionLock) {
            suppressedUids.add(uid)
            suppressionGenerations[uid] = (suppressionGenerations[uid] ?: 0L) + 1L
            globallyDisabled = true
            ensureWatchdogLocked()
        }
    }

    fun onActivityManagerReady(activityManager: Any?) {
        if (activityManager == null) return
        activityManagerService = activityManager
        synchronized(suppressionLock) {
            if (globallyDisabled) ensureWatchdogLocked()
        }
    }

    fun onActivityManagerProcessDied(activityManager: Any?, args: Array<Any?>) {
        if (activityManager != null) activityManagerService = activityManager
        val processRecord = args.firstOrNull { it?.javaClass?.simpleName == "ProcessRecord" } ?: return
        val uid = readProcessUid(processRecord) ?: return
        // This callback can run while AMS locks are held. Do not resolve package UIDs
        // or walk ProcessList here; the watchdog performs that work off-lock.
        if (!suppressedUids.contains(uid)) return
        runCatching { watchdogExecutor.execute(::runWatchdogSafely) }
    }

    private fun ensureWatchdogLocked() {
        if (watchdogFuture?.isDone == false) return
        watchdogFuture = watchdogExecutor.scheduleWithFixedDelay(
            ::runWatchdogSafely,
            1,
            5,
            TimeUnit.SECONDS,
        )
    }

    private fun runWatchdogSafely() {
        runCatching { checkSuppressedProcesses() }
            .onFailure { logWatchdogProblem("process scan failed: ${it.javaClass.simpleName}") }
    }

    private fun checkSuppressedProcesses() {
        if (!globallyDisabled) return
        val service = activityManagerService ?: return
        val processList = runCatching {
            findField(service.javaClass, "mProcessList")?.get(service)
        }.getOrNull() ?: run {
            logWatchdogProblem("ActivityManager process list is unavailable")
            return
        }
        val processLock = runCatching {
            findField(service.javaClass, "mProcLock")?.get(service)
        }.getOrNull() ?: service
        val generations = synchronized(suppressionLock) {
            suppressionGenerations.toMap()
        }

        val runningUids = runCatching {
            synchronized(processLock) {
                val getter = processList.javaClass.methods.firstOrNull {
                    it.name == "getLruProcessesLOSP" && it.parameterCount == 0
                } ?: processList.javaClass.declaredMethods.firstOrNull {
                    it.name == "getLruProcessesLOSP" && it.parameterCount == 0
                }?.apply { isAccessible = true }
                val records = runCatching { getter?.invoke(processList) }.getOrNull()
                    ?: findField(processList.javaClass, "mLruProcesses")?.get(processList)
                val iterable = records as? Iterable<*> ?: return@synchronized null
                val activeRecords = iterable.filterNotNull().filter(::isProcessRecordAlive)
                activeRecords.map { record ->
                    readProcessUid(record) ?: error("Could not read a running ProcessRecord UID")
                }.toSet()
            }
        }.getOrNull() ?: run {
            logWatchdogProblem("Unable to inspect ActivityManager process list")
            return
        }

        synchronized(suppressionLock) {
            generations.forEach { (uid, generation) ->
                if (suppressionGenerations[uid] == generation && !runningUids.contains(uid)) {
                    suppressedUids.remove(uid)
                    suppressionGenerations.remove(uid)
                }
            }
            globallyDisabled = suppressedUids.isNotEmpty()
            if (!globallyDisabled) {
                watchdogFuture?.cancel(false)
                watchdogFuture = null
            }
        }
    }

    private fun logWatchdogProblem(message: String) {
        if (watchdogWarningLogged.compareAndSet(false, true)) {
            XposedHelper.log(
                "DroidGuard process watchdog: $message; guard remains disabled",
                IllegalStateException(message),
            )
        }
    }

    fun isDroidGuardCaller(callingUid: Int): Boolean {
        if (isDroidGuardUid(callingUid)) return true
        return callingUid == Process.SYSTEM_UID &&
            activeInstallerUid.get()?.let(::isDroidGuardUid) == true
    }

    /** Enter a synchronous installation callback scope; pair with [exitInstallerScope]. */
    fun enterPackageInstallerSession(session: Any?) = enterInstallerScope(sessionUid(session))

    /** Enter VerifyingSession.start(), which may execute on PackageManager's handler thread. */
    fun enterVerifyingSession(session: Any?) = enterInstallerScope(verifyingSessionUid(session))

    fun exitInstallerScope() {
        val previous = previousInstallerUids.get() ?: return
        if (previous.isEmpty()) {
            previousInstallerUids.remove()
            return
        }
        val restore = previous.removeAt(previous.lastIndex)
        if (restore == null) activeInstallerUid.remove() else activeInstallerUid.set(restore)
        if (previous.isEmpty()) previousInstallerUids.remove()
    }

    private fun enterInstallerScope(uid: Int?) {
        var previous = previousInstallerUids.get()
        if (previous == null) {
            previous = mutableListOf()
            previousInstallerUids.set(previous)
        }
        previous.add(activeInstallerUid.get())
        if (uid != null && isDroidGuardUid(uid)) {
            activeInstallerUid.set(uid)
            activateGlobalSuppression(uid)
        }
        else activeInstallerUid.remove()
    }

    private fun readProcessUid(processRecord: Any): Int? {
        val uidGetter = processRecord.javaClass.methods.firstOrNull {
                it.name == "getUid" && it.parameterCount == 0 && it.returnType == Integer.TYPE
            }
        val uid = runCatching { (uidGetter?.invoke(processRecord) as? Number)?.toInt() }.getOrNull()
        if (uid != null) return uid
        return runCatching {
            val info = findField(processRecord.javaClass, "info")?.get(processRecord)
            if (info != null) findIntField(info.javaClass, "uid")?.getInt(info) else null
        }.getOrNull()
    }

    private fun isProcessRecordAlive(processRecord: Any): Boolean {
        val getThread = processRecord.javaClass.methods.firstOrNull {
            it.name == "getThread" && it.parameterCount == 0
        } ?: processRecord.javaClass.declaredMethods.firstOrNull {
            it.name == "getThread" && it.parameterCount == 0
        }?.apply { isAccessible = true }
        if (getThread != null) {
            runCatching { getThread.invoke(processRecord) != null }.getOrNull()?.let { return it }
        }
        val threadField = findField(processRecord.javaClass, "mThread")
            ?: findField(processRecord.javaClass, "thread")
        if (threadField != null) {
            runCatching { threadField.get(processRecord) != null }.getOrNull()?.let { return it }
        }
        val getPid = processRecord.javaClass.methods.firstOrNull {
            it.name == "getPid" && it.parameterCount == 0
        }
        if (getPid != null) {
            runCatching {
                (getPid.invoke(processRecord) as? Number)?.toInt()?.let { it > 0 }
            }.getOrNull()?.let { return it }
        }
        val pidField = findIntField(processRecord.javaClass, "mPid")
            ?: findIntField(processRecord.javaClass, "pid")
        return pidField?.let { runCatching { it.getInt(processRecord) > 0 }.getOrDefault(false) } ?: false
    }

    private fun sessionUid(session: Any?): Int? {
        if (session == null) return null
        val fields = sessionUidFields.computeIfAbsent(session.javaClass) { type ->
            SessionUidFields(
                findIntField(type, "mOriginalInstallerUid"),
                findIntField(type, "mInstallerUid"),
            )
        }
        return try {
            fields.originalInstallerUid?.getInt(session)?.takeIf(::isDroidGuardUid)
                ?: fields.installerUid?.getInt(session)?.takeIf(::isDroidGuardUid)
        } catch (_: Throwable) {
            null
        }
    }

    private fun verifyingSessionUid(session: Any?): Int? {
        if (session == null) return null
        val fields = verifyingUidFields.computeIfAbsent(session.javaClass) { type ->
            val verificationInfo = findField(type, "mVerificationInfo")
            val installSource = findField(type, "mInstallSource")
            VerifyingUidFields(
                verificationInfo,
                verificationInfo?.let { findIntField(it.type, "mInstallerUid") },
                installSource,
                installSource?.let { findIntField(it.type, "mInstallerPackageUid") },
                findIntField(type, "mInstallerUid"),
            )
        }
        // Framework releases vary: prefer the explicit verifier installer UID if present,
        // otherwise read it from VerificationInfo or InstallSource.
        return try {
            fields.installerUid?.getInt(session)?.takeIf(::isDroidGuardUid)
                ?: readNestedInt(session, fields.verificationInfo, fields.verificationInfoInstallerUid)
                    ?.takeIf(::isDroidGuardUid)
                ?: readNestedInt(session, fields.installSource, fields.installSourceInstallerUid)
                    ?.takeIf(::isDroidGuardUid)
        } catch (_: Throwable) {
            null
        }
    }

    private fun readNestedInt(target: Any, parentField: Field?, nestedField: Field?): Int? {
        parentField ?: return null
        nestedField ?: return null
        val parent = parentField.get(target) ?: return null
        return nestedField.getInt(parent)
    }

    private fun findField(type: Class<*>, name: String): Field? {
        var current: Class<*>? = type
        while (current != null) {
            try {
                return current.getDeclaredField(name).also { it.isAccessible = true }
            } catch (_: NoSuchFieldException) {
                current = current.superclass
            } catch (_: Throwable) {
                return null
            }
        }
        return null
    }

    fun isDroidGuardPackageInstallerSession(session: Any?): Boolean {
        return sessionUid(session) != null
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

    private data class VerifyingUidFields(
        val verificationInfo: Field?,
        val verificationInfoInstallerUid: Field?,
        val installSource: Field?,
        val installSourceInstallerUid: Field?,
        val installerUid: Field?,
    )

    private val verifyingUidFields = ConcurrentHashMap<Class<*>, VerifyingUidFields>()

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
