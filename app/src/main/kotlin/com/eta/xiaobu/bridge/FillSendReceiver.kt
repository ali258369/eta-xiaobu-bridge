package com.eta.xiaobu.bridge

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * 收到 com.eta.xiaobu.bridge.FILL_AND_SEND（extra text）后，
 * 交给 BridgeAccessibilityService 在后台线程里填文本并点发送。
 *
 * 若此时无障碍服务没连上（被系统悄悄摘掉），先让 AccessibilityGuard 补写系统设置
 * 并等一会儿重新绑定，再继续填文本 —— 不再直接判定失败。
 */
class FillSendReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context?, intent: Intent?) {
        val text = intent?.getStringExtra("text")?.trim().orEmpty()
        Log.e(TAG, "bridge a11y FILL_AND_SEND received len=${text.length}")
        if (text.isEmpty()) return
        val app = context?.applicationContext ?: return
        val pending = goAsync()
        Thread({
            try {
                var svc = BridgeAccessibilityService.instance
                if (svc == null) {
                    Log.e(TAG, "bridge a11y FILL_AND_SEND service not connected -> restore")
                    AccessibilityGuard.restore(app, "fill-send")
                    var waited = 0
                    while (svc == null && waited < 4_000) {
                        Thread.sleep(200)
                        waited += 200
                        svc = BridgeAccessibilityService.instance
                    }
                    Log.e(TAG, "bridge a11y FILL_AND_SEND after restore waited=${waited}ms connected=${svc != null}")
                }
                if (svc == null) {
                    Log.e(TAG, "bridge a11y FILL_AND_SEND failed: service not connected")
                } else {
                    val ok = svc.fillAndSend(text)
                    Log.e(TAG, "bridge a11y FILL_AND_SEND result=$ok")
                }
            } catch (t: Throwable) {
                Log.e(TAG, "bridge a11y FILL_AND_SEND error: ${t.javaClass.simpleName}: ${t.message}")
            } finally {
                pending.finish()
            }
        }, "EtaBridge-A11y").start()
    }

    companion object {
        private const val TAG = "EtaXiaoBuBridge"
    }
}
