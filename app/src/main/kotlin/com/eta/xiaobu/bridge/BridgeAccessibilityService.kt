package com.eta.xiaobu.bridge

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo

/**
 * 桥接 App 自带无障碍服务：
 * 监听 Eta 的悬浮助手窗 EtaAssistantOverlay，自动把指令写进输入框并点击「发送」。
 * 由 FillSendReceiver 收到 com.eta.xiaobu.bridge.FILL_AND_SEND 广播后调用 fillAndSend(text)。
 */
class BridgeAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        instance = this
        Log.e(TAG, "bridge a11y connected")
        runCatching { AccessibilityGuard.startWatch(this) }
        runCatching {
            val info = serviceInfo
            info.flags = info.flags or
                AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
            serviceInfo = info
            Log.e(TAG, "bridge a11y serviceInfo flags=0x${info.flags.toString(16)}")
        }.onFailure { Log.e(TAG, "bridge a11y serviceInfo update failed: ${it.message}") }
    }

    @Volatile
    private var busyFill = false
    @Volatile
    private var lastWatchdogCheck = 0L
    private val listenMissLogCounter = java.util.concurrent.atomic.AtomicInteger(0)
    private val watchdogHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val watchdogRecheckPending = java.util.concurrent.atomic.AtomicBoolean(false)

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        runCatching {
            val pkg = event?.packageName?.toString()
            if (pkg != ETA_PKG) return
            if (busyFill) return
            val now = System.currentTimeMillis()
            if (now - lastWatchdogCheck < 300L) return
            lastWatchdogCheck = now
            // 同一聆听态最多每 3 秒点一次，避免和用户操作/自身点击打架
            if (now - lastListenClickAt < 3000L) return
            val roots = candidateRoots()
            if (roots.isEmpty()) return
            if (tryExitListeningState(roots)) {
                log("watchdog listen exit")
                scheduleWatchdogRecheck(1)
            }
        }.onFailure { log("watchdog error: ${it.message}") }
    }

    /** 点击后 0.8s 复核：若仍处聆听态（首次点击可能过早无效）则重试，最多 4 轮 */
    private fun scheduleWatchdogRecheck(round: Int) {
        if (round > 4) return
        if (!watchdogRecheckPending.compareAndSet(false, true)) return
        watchdogHandler.postDelayed({
            watchdogRecheckPending.set(false)
            runCatching {
                if (busyFill) return@postDelayed
                val now = System.currentTimeMillis()
                if (now - lastListenClickAt < 1000L) {
                    scheduleWatchdogRecheck(round + 1)
                    return@postDelayed
                }
                val roots = candidateRoots()
                if (roots.isEmpty()) return@postDelayed
                if (tryExitListeningState(roots)) {
                    log("watchdog listen exit round=$round")
                    scheduleWatchdogRecheck(round + 1)
                }
            }.onFailure { log("watchdog recheck error: ${it.message}") }
        }, 800L)
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        if (instance === this) instance = null
        runCatching { AccessibilityGuard.scheduleRebind(this) }
        super.onDestroy()
    }

    /** 被系统解绑（无障碍被关掉）时同样排队补写。 */
    override fun onUnbind(intent: android.content.Intent?): Boolean {
        runCatching { AccessibilityGuard.scheduleRebind(this) }
        return super.onUnbind(intent)
    }

    // ------------------------------------------------------------ main entry

    private val listenClickLock = Any()
    private var lastListenClickAt = 0L

    fun fillAndSend(text: String): Boolean {
        busyFill = true
        try {
            return fillAndSendInner(text)
        } finally {
            busyFill = false
        }
    }

    private fun fillAndSendInner(text: String): Boolean {
        val deadline = System.currentTimeMillis() + 20_000L
        var filledAt = 0L
        var attempt = 0
        var listenClicks = 0
        while (System.currentTimeMillis() < deadline) {
            attempt++
            val roots = candidateRoots()
            if (roots.isEmpty()) {
                if (attempt == 1 || attempt % 10 == 0) log("no EtaAssistantOverlay window yet attempt=$attempt windows=${describeWindows()}")
                sleep(300)
                continue
            }

            // ---- 1) 填文本
            if (filledAt == 0L) {
                var editable: AccessibilityNodeInfo? = null
                for (r in roots) {
                    editable = findEditable(r)
                    if (editable != null) break
                }
                if (editable != null) {
                    log("editable found attempt=$attempt cls=${editable.className} editable=${editable.isEditable}")
                    val ok = trySetText(editable, text)
                    sleep(250)
                    var cur: String? = null
                    for (r in candidateRoots()) {
                        val e = findEditable(r)
                        if (e != null) { cur = e.text?.toString(); break }
                    }
                    if (cur != null && cur.contains(text)) {
                        filledAt = System.currentTimeMillis()
                        log("verified text in field len=${cur.length}")
                    } else {
                        log("set text verify failed ok=$ok cur=${preview(cur ?: "<null>")} attempt=$attempt")
                        if (attempt % 3 == 0) tryPaste(editable, text)
                    }
                } else {
                    // 聆听态兜底：EtaAssistantOverlay SHOW 后在启用语音识别时会自动进入「聆听中...」，
                    // 此时窗口里没有 EditText，只有「切换键盘输入」/「结束录音并发送」两个圆按钮。
                    // 先点「切换键盘输入」停掉聆听并切回文本输入框，再继续轮询找 EditText。
                    if (tryExitListeningState(roots, logMiss = true)) {
                        listenClicks++
                        sleep(250)
                        continue
                    }
                    if (attempt == 1 || attempt % 10 == 0) {
                        log("editable not found attempt=$attempt roots=${roots.size} classes=${describeClasses(roots.first())}")
                    }
                }
            }

            // ---- 2) 点发送
            if (filledAt != 0L) {
                val roots2 = candidateRoots()
                var btn: AccessibilityNodeInfo? = null
                for (r in roots2) {
                    btn = findSendButton(r)
                    if (btn != null) break
                }
                if (btn != null) {
                    val clicked = btn.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    log("bridge a11y click send ok=$clicked text=${preview(btn.text?.toString() ?: "")} desc=${preview(btn.contentDescription?.toString() ?: "")}")
                    if (clicked) return true
                } else {
                    for (r in roots2) {
                        val e = findEditable(r) ?: continue
                        val ime = e.performAction(ACTION_IME_ENTER)
                        log("bridge a11y click send fallback ACTION_IME_ENTER ok=$ime")
                        if (ime) return true
                    }
                }
            }
            sleep(300)
        }
        log("fillAndSend TIMEOUT attempt=$attempt filled=${filledAt != 0L}")
        return false
    }

    // ------------------------------------------------------ listening state exit

    /**
     * 唤醒态检测：Eta 悬浮窗处于语音聆听/识别态时没有 EditText。
     * 找到「切换键盘输入」按钮（或聆听中标签 + 邻近键盘按钮）就点掉，切回文本输入框。
     * @return true 表示本次已执行/尝试点击，调用方应继续轮询。
     */
    private fun tryExitListeningState(roots: List<AccessibilityNodeInfo>, logMiss: Boolean = false): Boolean {
        var switchBtn: AccessibilityNodeInfo? = null
        var sawListenLabel = false
        for (r in roots) {
            val res = findListenSwitch(r)
            if (res.first != null && switchBtn == null) switchBtn = res.first
            if (res.second) sawListenLabel = true
        }
        if (switchBtn == null) {
            if (sawListenLabel && (logMiss || listenMissLogCounter.incrementAndGet() % 5 == 0)) {
                log("listen state detected but keyboard switch button not found")
            }
            return false
        }
        synchronized(listenClickLock) {
            val now = System.currentTimeMillis()
            if (now - lastListenClickAt < 1200L) return false
            lastListenClickAt = now
        }
        val desc = switchBtn.contentDescription?.toString() ?: switchBtn.text?.toString() ?: ""
        var clicked = runCatching { switchBtn.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)
        if (!clicked) {
            var p: AccessibilityNodeInfo? = switchBtn.parent
            while (p != null && !clicked) {
                if (p.isClickable) clicked = runCatching { p.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)
                p = p.parent
            }
        }
        if (!clicked) {
            clicked = tapNodeCenter(switchBtn)
        }
        log("listen state detected; click keyboard switch label=${preview(desc)} ok=$clicked")
        return true
    }

    /** 返回 (切换键盘输入按钮, 是否看到聆听中标签) */
    private fun findListenSwitch(root: AccessibilityNodeInfo): Pair<AccessibilityNodeInfo?, Boolean> {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var guard = 0
        var sawListen = false
        while (queue.isNotEmpty() && guard++ < 600) {
            val n = queue.removeFirst()
            val label = (n.text?.toString() ?: "") + "|" + (n.contentDescription?.toString() ?: "")
            if (LISTEN_HINTS.any { label.contains(it, ignoreCase = true) }) sawListen = true
            if (KEYBOARD_HINTS.any { label.contains(it, ignoreCase = true) }) {
                if (n.isClickable) return Pair(n, sawListen)
                var p: AccessibilityNodeInfo? = n.parent
                while (p != null) {
                    if (p.isClickable) return Pair(p, sawListen)
                    p = p.parent
                }
                return Pair(n, sawListen)
            }
            for (i in 0 until n.childCount) {
                n.getChild(i)?.let { queue.add(it) }
            }
        }
        return Pair(null, sawListen)
    }

    private fun tapNodeCenter(node: AccessibilityNodeInfo): Boolean {
        val rect = Rect()
        runCatching { node.getBoundsInScreen(rect) }
        if (rect.width() <= 0 || rect.height() <= 0) return false
        val path = Path().apply { moveTo(rect.exactCenterX(), rect.exactCenterY()) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, 60L))
            .build()
        val ok = runCatching { dispatchGesture(gesture, null, null) }.getOrDefault(false)
        log("listen tapNodeCenter bounds=$rect ok=$ok")
        return ok
    }

    // ------------------------------------------------------------- tree utils

    private fun candidateRoots(): List<AccessibilityNodeInfo> {
        val out = ArrayList<AccessibilityNodeInfo>()
        runCatching {
            val wins = windows
            if (wins != null) {
                for (w in wins) {
                    val r = w.root ?: continue
                    val title = w.title?.toString() ?: ""
                    val pkg = r.packageName?.toString() ?: ""
                    val isOverlayTitle = title.contains("EtaAssistantOverlay", ignoreCase = true)
                    // 实测：EtaAssistantOverlay 在 AccessibilityWindowInfo 里 title=null、type=3(TYPE_SYSTEM)
                    val isOverlayWindow = pkg == ETA_PKG && (w.type == 3 || w.type == WINDOW_TYPE_APPLICATION_OVERLAY)
                    if (isOverlayTitle || isOverlayWindow) out.add(r)
                }
            }
        }.onFailure { log("getWindows failed: ${it.message}") }
        return out
    }

    private fun describeWindows(): String {
        val sb = StringBuilder()
        runCatching {
            windows?.forEach { w ->
                val pkg = w.root?.packageName?.toString() ?: ""
                sb.append("[title=").append(w.title ?: "null")
                    .append(",type=").append(w.type)
                    .append(",pkg=").append(pkg)
                    .append(",hasRoot=").append(w.root != null).append("]")
            }
        }
        return sb.toString()
    }

    private fun findEditable(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var guard = 0
        while (queue.isNotEmpty() && guard++ < 600) {
            val n = queue.removeFirst()
            val cls = n.className?.toString() ?: ""
            if (n.isEditable || cls.endsWith("EditText")) return n
            for (i in 0 until n.childCount) {
                n.getChild(i)?.let { queue.add(it) }
            }
        }
        return null
    }

    private fun findSendButton(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var guard = 0
        var fallback: AccessibilityNodeInfo? = null
        while (queue.isNotEmpty() && guard++ < 600) {
            val n = queue.removeFirst()
            val label = (n.text?.toString() ?: "") + "|" + (n.contentDescription?.toString() ?: "")
            if (SEND_HINTS.any { label.contains(it, ignoreCase = true) }) {
                if (n.isClickable) return n
                var p: AccessibilityNodeInfo? = n.parent
                while (p != null) {
                    if (p.isClickable) return p
                    p = p.parent
                }
                if (fallback == null) fallback = n
            }
            for (i in 0 until n.childCount) {
                n.getChild(i)?.let { queue.add(it) }
            }
        }
        return fallback
    }

    private fun describeClasses(root: AccessibilityNodeInfo): String {
        val sb = StringBuilder()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var guard = 0
        while (queue.isNotEmpty() && guard++ < 80) {
            val n = queue.removeFirst()
            sb.append(n.className?.toString()?.substringAfterLast('.')).append(',')
            for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
        }
        return sb.toString()
    }

    private fun trySetText(node: AccessibilityNodeInfo, text: String): Boolean {
        runCatching { node.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        val ok = runCatching {
            node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        }.getOrDefault(false)
        log("ACTION_SET_TEXT ok=$ok text=${preview(node.text?.toString() ?: "")}")
        if (!ok) {
            runCatching { node.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
            val ok2 = runCatching {
                node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            }.getOrDefault(false)
            log("ACTION_SET_TEXT after click ok=$ok2")
            return ok2
        }
        return ok
    }

    private fun tryPaste(node: AccessibilityNodeInfo, text: String) {
        runCatching {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("eta", text))
            node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            val ok = node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
            log("ACTION_PASTE ok=$ok")
        }.onFailure { log("paste failed: ${it.message}") }
    }

    private fun sleep(ms: Long) {
        runCatching { Thread.sleep(ms) }
    }

    private fun preview(s: String): String =
        if (s.length <= 80) s else s.substring(0, 80) + "..."

    private fun log(msg: String) = Log.e(TAG, "bridge a11y $msg")

    companion object {
        private const val TAG = "EtaXiaoBuBridge"
        private const val ETA_PKG = "io.github.mangi.eta.coexist"
        // AccessibilityNodeInfo.ACTION_IME_ENTER (API 30) 的 action id
        private const val ACTION_IME_ENTER = 0x01020000
        // WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        private const val WINDOW_TYPE_APPLICATION_OVERLAY = 2038
        private val SEND_HINTS = listOf("发送", "Send")
        private val LISTEN_HINTS = listOf("聆听中", "Listening", "识别中", "Recognizing")
        private val KEYBOARD_HINTS = listOf("切换键盘输入", "切换键盘", "键盘输入", "使用键盘", "Keyboard")

        @Volatile
        var instance: BridgeAccessibilityService? = null
            private set
    }
}
