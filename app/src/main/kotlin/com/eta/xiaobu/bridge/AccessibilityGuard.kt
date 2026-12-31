package com.eta.xiaobu.bridge

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log

/**
 * 桥接无障碍保护（对应 Eta 侧的 accessibility protection，但只守桥接自己的服务）。
 *
 * 系统（ColorOS / 安全中心 / 省电策略）常在后台把无障碍服务从
 * Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES 里悄悄摘掉，摘掉后
 * FillSendReceiver 收不到服务实例，指令就塞不进 Eta 悬浮窗。
 *
 * 这里做三层：
 *  1) 心跳巡检：进程在世时每 [INTERVAL_MS] 查一次「在列表里 + 已连接」，掉了就写回；
 *  2) 断连即补：AccessibilityService.onDestroy / FillSendReceiver 发现无实例时立刻补写；
 *  3) 开机/换进程：BootReceiver + Application.onCreate 启动巡检。
 *
 * 写回需要 WRITE_SECURE_SETTINGS（安装后由 root shell `pm grant` 授予；
 * 没有权限时只记录日志，不假装恢复成功）。
 */
object AccessibilityGuard {
    private const val TAG = "EtaXiaoBuBridge"
    private const val PREFS = "bridge_settings"
    const val KEY_GUARD = "a11y_guard"
    const val ACTION_ENSURE = "com.eta.xiaobu.bridge.A11Y_ENSURE"
    const val INTERVAL_MS = 10_000L
    private const val MIN_FIX_GAP_MS = 800L

    private val handler = Handler(Looper.getMainLooper())
    private var watching = false
    @Volatile
    private var lastFixAt = 0L

    fun isGuardEnabled(context: Context): Boolean {
        val app = context.applicationContext
        return app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_GUARD, "1")?.trim() != "0"
    }

    fun serviceComponent(context: Context): ComponentName =
        ComponentName(context.applicationContext, BridgeAccessibilityService::class.java)

    fun isConnected(): Boolean = BridgeAccessibilityService.instance != null

    fun isListed(context: Context): Boolean {
        val raw = runCatching {
            Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            )
        }.getOrNull().orEmpty()
        if (raw.isEmpty()) return false
        val comp = serviceComponent(context)
        val full = comp.flattenToString()
        val short = comp.flattenToShortString()
        return raw.split(':').any {
            it.equals(full, true) || it.equals(short, true)
        }
    }

    fun canWriteSecure(context: Context): Boolean = runCatching {
        context.checkSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS) ==
            PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    /**
     * 把桥接无障碍服务写回系统列表并打开总开关。
     * @return true 表示本次调用后已在列表里（或本来就在）。
     */
    fun restore(context: Context, reason: String): Boolean {
        val app = context.applicationContext
        if (!isGuardEnabled(context)) {
            log(reason, "guard disabled -> skip")
            return false
        }
        if (isConnected() && isListed(context)) return true
        if (!canWriteSecure(context)) {
            log(reason, "no WRITE_SECURE_SETTINGS -> cannot restore")
            return false
        }
        val now = System.currentTimeMillis()
        if (now - lastFixAt < MIN_FIX_GAP_MS) return false
        lastFixAt = now
        val ok = runCatching {
            val cr = app.contentResolver
            if (!isListed(app)) {
                val cur = Settings.Secure.getString(
                    cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                ).orEmpty()
                val others = cur.split(':')
                    .filter { it.isNotBlank() && !it.startsWith("${app.packageName}/") }
                val merged = (others + serviceComponent(app).flattenToString()).joinToString(":")
                Settings.Secure.putString(
                    cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, merged
                )
            }
            if (Settings.Secure.getInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 0) != 1) {
                Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
            }
            true
        }.getOrDefault(false)
        log(reason, "restore=$ok listed=${isListed(app)} connected=${isConnected()}")
        return ok
    }

    /** 进程内在世时的心跳巡检；重复调用只保留一份。 */
    fun startWatch(context: Context) {
        val app = context.applicationContext
        if (watching) return
        watching = true
        handler.post(object : Runnable {
            override fun run() {
                if (!isGuardEnabled(app)) {
                    watching = false
                    log("watch", "guard disabled -> stop watch")
                    return
                }
                if (!isConnected() || !isListed(app)) {
                    restore(app, "watch")
                }
                handler.postDelayed(this, INTERVAL_MS)
            }
        })
        log("watch", "started interval=${INTERVAL_MS}ms writePerm=${canWriteSecure(app)}")
    }

    /** 服务被销毁时延迟补写：给系统留一点解绑时间，避免和系统自己的收尾打架。 */
    fun scheduleRebind(context: Context, delayMs: Long = 1_200L) {
        val app = context.applicationContext
        handler.postDelayed({
            runCatching { restore(app, "service-destroyed") }
        }, delayMs)
    }

    private fun log(reason: String, msg: String) {
        Log.e(TAG, "a11y guard[$reason] $msg")
    }
}

/** 桥接进程 Application：一起进程就把巡检拉起来，并尝试补齐无障碍服务。 */
class BridgeApp : android.app.Application() {
    override fun onCreate() {
        super.onCreate()
        runCatching {
            AccessibilityGuard.startWatch(this)
            AccessibilityGuard.restore(this, "app-create")
        }
    }
}

/** 开机后系统会把无障碍列表复原，这里重新补一次并拉起巡检。 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        val ctx = context ?: return
        when (intent?.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_LOCKED_BOOT_COMPLETED,
            "android.intent.action.MY_PACKAGE_REPLACED" -> {
                AccessibilityGuard.startWatch(ctx)
                AccessibilityGuard.restore(ctx, "boot")
            }
        }
    }
}

/** 模块（小布进程）在派发指令前会 ping 一下这个广播，让桥接进程赶紧把无障碍补齐。 */
class GuardReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        val ctx = context ?: return
        if (intent?.action != AccessibilityGuard.ACTION_ENSURE) return
        AccessibilityGuard.startWatch(ctx)
        AccessibilityGuard.restore(ctx, "module-ping")
    }
}
