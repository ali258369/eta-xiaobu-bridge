package com.eta.xiaobu.bridge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Build
import android.os.IBinder
import android.util.Log
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 桥接 App 自建悬浮窗：在后台执行 Eta 指令时显示「Eta 正在后台执行：<指令>」。
 * 由小布进程里的 BridgeModule 通过显式 Intent（action=SHOW_OVERLAY）启动。
 */
class OverlayService : Service() {
    private var view: LinearLayout? = null
    private var wm: WindowManager? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startForeground(NOTIF_ID, buildNotification("Eta 后台执行中"))
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                hide()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_SHOW -> {
                val text = intent.getStringExtra("text")?.trim().orEmpty()
                show(text.ifEmpty { "（空指令）" })
            }
        }
        return START_NOT_STICKY
    }

    private fun show(text: String) {
        hide()
        if (!android.provider.Settings.canDrawOverlays(this)) {
            Log.e(TAG, "overlay permission missing")
            stopSelf()
            return
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(36, 24, 36, 24)
            setBackgroundColor(0xE6202124.toInt())
        }
        root.addView(TextView(this).apply {
            this.text = "Eta 正在后台执行：$text"
            textSize = 14f
            setTextColor(0xFFFFFFFF.toInt())
            maxLines = 2
        })
        root.addView(Button(this).apply {
            this.text = "关闭"
            textSize = 12f
            setOnClickListener { hide(); stopSelf() }
        })
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = 160
        }
        try {
            wm?.addView(root, lp)
            view = root
            Log.e(TAG, "overlay shown text=${text.take(80)}")
        } catch (t: Throwable) {
            Log.e(TAG, "overlay add failed ${t.javaClass.simpleName}: ${t.message}")
            stopSelf()
        }
    }

    private fun hide() {
        val v = view ?: return
        runCatching { wm?.removeView(v) }
        view = null
    }

    override fun onDestroy() {
        hide()
        super.onDestroy()
    }

    private fun buildNotification(text: String): Notification {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Eta 后台执行", NotificationManager.IMPORTANCE_LOW)
            )
        }
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_info_details)
            .setContentTitle("Eta 小布桥接")
            .setContentText(text)
            .build()
    }

    companion object {
        private const val TAG = "EtaXiaoBuBridge"
        private const val CHANNEL_ID = "eta_bridge_overlay"
        private const val NOTIF_ID = 4301
        const val ACTION_SHOW = "com.eta.xiaobu.bridge.SHOW_OVERLAY"
        const val ACTION_STOP = "com.eta.xiaobu.bridge.STOP_OVERLAY"
    }
}
