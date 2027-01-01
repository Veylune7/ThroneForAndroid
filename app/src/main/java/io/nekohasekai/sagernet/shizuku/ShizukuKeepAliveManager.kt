package io.nekohasekai.sagernet.shizuku

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import io.nekohasekai.sagernet.BuildConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import rikka.shizuku.Shizuku
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

object ShizukuKeepAliveManager {
    private const val TAG = "ShizukuKeepAlive"
    private const val PERMISSION_REQUEST_CODE = 2041
    private const val SHIZUKU_PERMISSION = "moe.shizuku.manager.permission.API_V23"
    private const val BIND_TIMEOUT_MS = 8_000L
    private const val PERMISSION_TIMEOUT_MS = 30_000L

    private val KNOWN_SHIZUKU_PACKAGES = listOf(
        "moe.shizuku.privileged.api",
        "moe.shizuku.manager",
        "com.shizuku.next",
        "moe.shizuku.next",
    )

    private val listenersRegistered = AtomicBoolean(false)
    private val statusListeners = CopyOnWriteArraySet<() -> Unit>()
    private val operationMutex = Mutex()
    private val permissionLock = Any()

    @Volatile
    private var pendingPermission: CompletableDeferred<Boolean>? = null

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        notifyStatusListeners()
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        synchronized(permissionLock) {
            pendingPermission?.complete(false)
            pendingPermission = null
        }
        notifyStatusListeners()
    }

    private val permissionResultListener =
        Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            if (requestCode == PERMISSION_REQUEST_CODE) {
                val granted = grantResult == PackageManager.PERMISSION_GRANTED
                synchronized(permissionLock) {
                    pendingPermission?.complete(granted)
                    pendingPermission = null
                }
                notifyStatusListeners()
            }
        }

    fun registerListeners() {
        if (!listenersRegistered.compareAndSet(false, true)) return
        runCatching {
            Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
            Shizuku.addBinderDeadListener(binderDeadListener)
            Shizuku.addRequestPermissionResultListener(permissionResultListener)
        }.onFailure { e ->
            Log.w(TAG, "Register Shizuku listeners failed: ${e.message}")
            listenersRegistered.set(false)
        }
    }

    fun addStatusListener(listener: () -> Unit) {
        registerListeners()
        statusListeners.add(listener)
    }

    fun removeStatusListener(listener: () -> Unit) {
        statusListeners.remove(listener)
    }

    private fun notifyStatusListeners() {
        statusListeners.forEach { listener ->
            runCatching { listener() }
        }
    }

    fun getEnvironment(context: Context): Map<String, Any> {
        registerListeners()
        val binderAlive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        val installed = binderAlive || isShizukuInstalled(context)
        val preV11 = if (binderAlive) runCatching { Shizuku.isPreV11() }.getOrDefault(false) else false
        val version = if (binderAlive) runCatching { Shizuku.getVersion() }.getOrDefault(-1) else -1
        val uid = if (binderAlive) runCatching { Shizuku.getUid() }.getOrDefault(-1) else -1
        val granted = if (binderAlive && !preV11) {
            runCatching { Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED }
                .getOrDefault(false)
        } else {
            false
        }

        val state = when {
            !installed -> "notInstalled"
            !binderAlive -> "notRunning"
            preV11 -> "notRunning"
            !granted -> "unauthorized"
            else -> "ready"
        }

        return mapOf(
            "state" to state,
            "installed" to installed,
            "binderAlive" to binderAlive,
            "permissionGranted" to granted,
            "shizukuUid" to uid,
            "shizukuVersion" to version,
            "packageName" to context.packageName,
            "isIgnoringBatteryOptimizations" to isIgnoringBatteryOptimizations(context),
            "manufacturer" to (Build.MANUFACTURER ?: ""),
            "brand" to (Build.BRAND ?: ""),
            "model" to (Build.MODEL ?: ""),
            "sdkInt" to Build.VERSION.SDK_INT,
        )
    }

    suspend fun requestPermission(context: Context): Map<String, Any> {
        registerListeners()
        val binderAlive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (!binderAlive) {
            return mapOf(
                "granted" to false,
                "error" to "Shizuku 服务未运行，请先启动 Shizuku / Shizuku-Next",
                "environment" to getEnvironment(context),
            )
        }
        val preV11 = runCatching { Shizuku.isPreV11() }.getOrDefault(false)
        if (preV11) {
            return mapOf(
                "granted" to false,
                "error" to "当前 Shizuku 版本过低，请升级至 11+ 或使用 Shizuku-Next",
                "environment" to getEnvironment(context),
            )
        }
        val alreadyGranted = runCatching {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        if (alreadyGranted) {
            return mapOf(
                "granted" to true,
                "error" to "",
                "environment" to getEnvironment(context),
            )
        }
        val permanentlyDenied = runCatching {
            Shizuku.shouldShowRequestPermissionRationale()
        }.getOrDefault(false)
        if (permanentlyDenied) {
            return mapOf(
                "granted" to false,
                "error" to "此前已在 Shizuku 中拒绝并勾选不再询问，请打开 Shizuku / Shizuku-Next 应用列表手动开启 Throne Fork 授权后点击「重新检测」",
                "environment" to getEnvironment(context),
            )
        }

        var isInitiator = false
        val deferred = synchronized(permissionLock) {
            val existing = pendingPermission
            if (existing != null && !existing.isCompleted) {
                existing
            } else {
                isInitiator = true
                CompletableDeferred<Boolean>().also { pendingPermission = it }
            }
        }

        if (isInitiator) {
            val requestError = runCatching {
                Shizuku.requestPermission(PERMISSION_REQUEST_CODE)
                null
            }.getOrElse { e ->
                synchronized(permissionLock) {
                    if (pendingPermission === deferred) {
                        pendingPermission = null
                    }
                }
                deferred.complete(false)
                e.message ?: "发起 Shizuku 授权请求失败"
            }

            if (requestError != null) {
                return mapOf(
                    "granted" to false,
                    "error" to requestError,
                    "environment" to getEnvironment(context),
                )
            }
        }

        val granted = withTimeoutOrNull(PERMISSION_TIMEOUT_MS) { deferred.await() }
        synchronized(permissionLock) {
            if (pendingPermission === deferred) {
                pendingPermission = null
            }
        }

        val finalEnv = getEnvironment(context)
        val effectiveGranted = (granted == true) || (finalEnv["permissionGranted"] == true)
        val errMsg = when {
            effectiveGranted -> ""
            granted == null -> "等待 Shizuku 授权超时，可在 Shizuku 应用中手动授权后重新检测"
            else -> "未获得 Shizuku 授权（已拒绝或被撤销）"
        }
        return mapOf(
            "granted" to effectiveGranted,
            "error" to errMsg,
            "environment" to finalEnv,
        )
    }

    suspend fun queryKeepAliveStatus(context: Context): Map<String, Any> =
        executeUserService(context, apply = false)

    suspend fun applyKeepAlive(context: Context): Map<String, Any> =
        executeUserService(context, apply = true)

    private suspend fun executeUserService(
        context: Context,
        apply: Boolean,
    ): Map<String, Any> = operationMutex.withLock {
        val env = getEnvironment(context)
        val state = env["state"] as? String ?: "notRunning"
        if (state != "ready") {
            val reason = when (state) {
                "notInstalled" -> "未检测到 Shizuku / Shizuku-Next"
                "notRunning" -> "Shizuku 服务未运行，请先启动后重试"
                "unauthorized" -> "Shizuku 未授权或授权已被撤销，请重新授权"
                else -> "Shizuku 当前不可用"
            }
            return@withLock failureMap(reason, env)
        }

        val args = Shizuku.UserServiceArgs(
            ComponentName(context.packageName, KeepAliveUserService::class.java.name),
        )
            .daemon(false)
            .processNameSuffix("shizuku_keep_alive")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)

        val connected = CompletableDeferred<IKeepAliveService?>()
        val bindFailureReason = AtomicReference<String?>(null)
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                val iface = if (binder != null && binder.pingBinder()) {
                    IKeepAliveService.Stub.asInterface(binder)
                } else {
                    bindFailureReason.compareAndSet(null, "Shizuku 保活服务 Binder 不可用")
                    null
                }
                connected.complete(iface)
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                bindFailureReason.compareAndSet(null, "Shizuku 保活服务连接已断开")
                if (!connected.isCompleted) {
                    connected.complete(null)
                }
            }

            override fun onBindingDied(name: ComponentName?) {
                bindFailureReason.compareAndSet(null, "Shizuku 保活服务绑定意外中断（可能 Shizuku 服务已停止）")
                if (!connected.isCompleted) {
                    connected.complete(null)
                }
            }

            override fun onNullBinding(name: ComponentName?) {
                bindFailureReason.compareAndSet(null, "Shizuku 保活服务返回空 Binder（可能授权失效或系统限制）")
                if (!connected.isCompleted) {
                    connected.complete(null)
                }
            }
        }

        var boundRequested = false
        try {
            val bindError = runCatching {
                Shizuku.bindUserService(args, connection)
                boundRequested = true
                null
            }.getOrElse { e ->
                e.message ?: "绑定 Shizuku UserService 失败"
            }
            if (bindError != null) {
                return@withLock failureMap(bindError, getEnvironment(context))
            }

            val boundService = withTimeoutOrNull(BIND_TIMEOUT_MS) { connected.await() }
            if (boundService == null) {
                return@withLock failureMap(
                    bindFailureReason.get()
                        ?: "连接 Shizuku 保活服务超时（可能 Shizuku 已停止或授权被撤销）",
                    getEnvironment(context),
                )
            }

            val rawJson = withContext(Dispatchers.IO) {
                runCatching {
                    if (apply) boundService.applyKeepAlive() else boundService.queryKeepAliveStatus()
                }.getOrElse { e ->
                    JSONObject().apply {
                        put("ok", false)
                        put("error", "执行保活调用失败：${e.message ?: e.javaClass.simpleName}")
                        put("items", JSONArray())
                    }.toString()
                }
            }

            parseServiceResponse(rawJson, getEnvironment(context))
        } catch (t: Throwable) {
            failureMap(
                "Shizuku 保活执行异常：${t.message ?: t.javaClass.simpleName}",
                getEnvironment(context),
            )
        } finally {
            // kirz-fork review fix: unbind(remove = true) alone destroys the non-daemon service;
            // calling destroy() too raced the unbind.
            if (boundRequested) {
                runCatching { Shizuku.unbindUserService(args, connection, true) }
            }
        }
    }

    private fun parseServiceResponse(
        rawJson: String,
        environment: Map<String, Any>,
    ): Map<String, Any> = runCatching {
        val obj = JSONObject(rawJson)
        val ok = obj.optBoolean("ok", false)
        val error = obj.optString("error", "")
        val uid = obj.optInt("uid", -1)
        val pkg = obj.optString("packageName", environment["packageName"] as? String ?: "")
        val itemsJson = obj.optJSONArray("items") ?: JSONArray()
        val items = mutableListOf<Map<String, Any>>()
        for (i in 0 until itemsJson.length()) {
            val item = itemsJson.optJSONObject(i) ?: continue
            items.add(
                mapOf(
                    "id" to item.optString("id", ""),
                    "applied" to item.optBoolean("applied", false),
                    "verified" to item.optBoolean("verified", false),
                    "rawValue" to item.optString("rawValue", ""),
                    "error" to item.optString("error", ""),
                ),
            )
        }
        mapOf(
            "ok" to ok,
            "error" to error,
            "uid" to uid,
            "packageName" to pkg,
            "items" to items,
            "environment" to environment,
        )
    }.getOrElse { e ->
        failureMap("解析保活结果失败：${e.message}", environment)
    }

    private fun failureMap(
        error: String,
        environment: Map<String, Any>,
    ): Map<String, Any> = mapOf(
        "ok" to false,
        "error" to error,
        "uid" to -1,
        "packageName" to (environment["packageName"] as? String ?: ""),
        "items" to emptyList<Map<String, Any>>(),
        "environment" to environment,
    )

    private fun isShizukuInstalled(context: Context): Boolean {
        val pm = context.packageManager ?: return false
        for (pkg in KNOWN_SHIZUKU_PACKAGES) {
            val exists = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(0))
                } else {
                    @Suppress("DEPRECATION")
                    pm.getPackageInfo(pkg, 0)
                }
                true
            }.getOrDefault(false)
            if (exists) return true
        }
        return runCatching {
            pm.getPermissionInfo(SHIZUKU_PERMISSION, 0) != null
        }.getOrDefault(false)
    }

    private fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        return powerManager?.isIgnoringBatteryOptimizations(context.packageName) ?: false
    }

    fun openVpnSettings(context: Context): Map<String, Any> {
        val primary = Intent(Settings.ACTION_VPN_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (tryStartActivity(context, primary)) {
            return mapOf(
                "opened" to true,
                "fallback" to false,
                "message" to "已打开系统 VPN 设置，请找到 Throne Fork 并开启「始终开启的 VPN」",
            )
        }
        val wireless = Intent(Settings.ACTION_WIRELESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (tryStartActivity(context, wireless)) {
            return mapOf(
                "opened" to true,
                "fallback" to true,
                "message" to "已打开网络设置，请进入「VPN → Throne Fork」开启「始终开启的 VPN」",
            )
        }
        val detailsOpened = openAppDetailsInternal(context)
        return mapOf(
            "opened" to detailsOpened,
            "fallback" to true,
            "message" to if (detailsOpened) {
                "系统限制直接跳转 VPN 设置，请手动进入系统设置 → 更多连接 / VPN 开启「始终开启的 VPN」"
            } else {
                "无法自动打开系统设置，请手动前往系统设置 → VPN 开启「始终开启的 VPN」"
            },
        )
    }

    fun openOriginOsPowerSettings(context: Context): Map<String, Any> {
        val candidates = listOf(
            Intent().setComponent(
                ComponentName(
                    "com.iqoo.powersaving",
                    "com.iqoo.powersaving.PowerSavingManagerActivity",
                ),
            ),
            Intent().setComponent(
                ComponentName(
                    "com.vivo.abe",
                    "com.vivo.applicationbehaviorengine.ui.ExcessivePowerManagerActivity",
                ),
            ),
            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
        )
        for (intent in candidates) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (tryStartActivity(context, intent)) {
                return mapOf(
                    "opened" to true,
                    "fallback" to false,
                    "message" to "已打开系统耗电管理，请将 Throne Fork 设为「允许后台高耗电 / 不限制」",
                )
            }
        }
        val detailsOpened = openAppDetailsInternal(context)
        return mapOf(
            "opened" to detailsOpened,
            "fallback" to true,
            "message" to if (detailsOpened) {
                "当前 OriginOS 版本限制直达耗电页，已回退打开应用详情，请点击「耗电管理 → 允许后台高耗电」"
            } else {
                "无法自动跳转，请手动进入系统设置 → 电池 → 后台耗电管理，允许 Throne Fork 后台高耗电"
            },
        )
    }

    fun openOriginOsAutoStartSettings(context: Context): Map<String, Any> {
        val candidates = listOf(
            Intent().setComponent(
                ComponentName(
                    "com.vivo.permissionmanager",
                    "com.vivo.permissionmanager.activity.BgStartUpManagerActivity",
                ),
            ),
            Intent().setComponent(
                ComponentName(
                    "com.iqoo.secure",
                    "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager",
                ),
            ),
            Intent().setComponent(
                ComponentName(
                    "com.iqoo.secure",
                    "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity",
                ),
            ),
        )
        for (intent in candidates) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (tryStartActivity(context, intent)) {
                return mapOf(
                    "opened" to true,
                    "fallback" to false,
                    "message" to "已打开自启动管理，请允许 Throne Fork 自启动与关联启动",
                )
            }
        }
        val detailsOpened = openAppDetailsInternal(context)
        return mapOf(
            "opened" to detailsOpened,
            "fallback" to true,
            "message" to if (detailsOpened) {
                "当前 OriginOS 版本限制直达自启动页，已回退打开应用详情，请进入「权限 → 自启动」开启"
            } else {
                "无法自动跳转，请手动在 i 管家 / 系统设置 → 应用与权限 → 权限管理中开启自启动"
            },
        )
    }

    fun openBatteryOptimizationDialog(context: Context): Map<String, Any> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            return mapOf("opened" to true, "fallback" to false, "message" to "当前系统无需电池优化白名单")
        }
        val direct = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:${context.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (tryStartActivity(context, direct)) {
            return mapOf(
                "opened" to true,
                "fallback" to false,
                "message" to "已弹出忽略电池优化确认窗口",
            )
        }
        val listIntent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (tryStartActivity(context, listIntent)) {
            return mapOf(
                "opened" to true,
                "fallback" to true,
                "message" to "系统未允许直接弹窗，已打开电池优化列表，请手动将 Throne Fork 设为不优化",
            )
        }
        val detailsOpened = openAppDetailsInternal(context)
        return mapOf(
            "opened" to detailsOpened,
            "fallback" to true,
            "message" to if (detailsOpened) {
                "已回退打开应用详情，请在「耗电管理」中设为允许后台高耗电"
            } else {
                "无法打开系统电池优化设置，请手动在系统设置中配置"
            },
        )
    }

    fun openAppDetails(context: Context): Map<String, Any> {
        val opened = openAppDetailsInternal(context)
        return mapOf(
            "opened" to opened,
            "fallback" to false,
            "message" to if (opened) "已打开应用详情页" else "无法打开应用详情页",
        )
    }

    private fun openAppDetailsInternal(context: Context): Boolean {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:${context.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return tryStartActivity(context, intent)
    }

    private fun tryStartActivity(context: Context, intent: Intent): Boolean = runCatching {
        context.startActivity(intent)
        true
    }.getOrDefault(false)
}
