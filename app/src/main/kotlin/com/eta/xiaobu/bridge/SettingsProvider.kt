package com.eta.xiaobu.bridge

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import org.json.JSONObject

object SettingsStore {
    const val PREFS = "bridge_settings"
    const val SHOW_ETA_UI = "show_eta_ui"
    const val ETA_UI_MODE = "eta_ui_mode"
    const val BRIDGE_OVERLAY = "bridge_overlay"
    const val ETA_MODEL = "eta_model_json"
    const val ETA_THINKING = "eta_thinking"
    const val A11Y_GUARD = "a11y_guard"

    val categories: List<Pair<String, String>> = listOf(
        "net" to "网络开关",
        "display" to "显示与声音",
        "power" to "电池/省电",
        "location" to "定位/位置",
        "weather" to "天气",
        "image" to "图片/绘画",
        "message" to "发消息/微信",
        "app" to "打开/关闭应用",
        "appaction" to "打开应用+操作(转账/发消息)",
        "call" to "电话/拨号",
        "sms" to "短信",
        "alarm" to "闹钟",
        "timer" to "计时器/倒计时",
        "calendar" to "日历/日程",
        "reminder" to "提醒/备忘提醒",
        "media" to "音乐播放",
        "volume" to "音量/静音",
        "navigation" to "导航/路线",
        "translate" to "翻译",
        "search" to "搜索/查询",
        "note" to "记事/备忘",
        "screenshot" to "截图/拍照",
        "contact" to "联系人",
        "other" to "其他"
    )

    fun defaultFor(category: String): String = when (category) {
        SHOW_ETA_UI -> "1"
        ETA_UI_MODE -> "background"
        BRIDGE_OVERLAY -> "0"
        ETA_MODEL -> ""
        ETA_THINKING -> "off"
        A11Y_GUARD -> "1"
        "message", "appaction", "other" -> "eta"
        else -> "xiaobu"
    }

    fun get(context: Context, category: String): String {
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return sp.getString(category, null) ?: defaultFor(category)
    }

    fun set(context: Context, category: String, value: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(category, value).commit()
    }

    fun toJson(context: Context): String {
        val json = JSONObject()
        for ((key, _) in categories) {
            json.put(key, get(context, key))
        }
        json.put(SHOW_ETA_UI, get(context, SHOW_ETA_UI))
        json.put(ETA_UI_MODE, get(context, ETA_UI_MODE))
        json.put(BRIDGE_OVERLAY, get(context, BRIDGE_OVERLAY))
        json.put(ETA_MODEL, get(context, ETA_MODEL))
        json.put(ETA_THINKING, get(context, ETA_THINKING))
        json.put(A11Y_GUARD, get(context, A11Y_GUARD))
        return json.toString()
    }
}

class SettingsProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    /** 仅允许本 App、小布进程与 Eta 进程读取/写入设置（原先是 exported 无校验，任意三方都能读 apiKey）。 */
    private fun isAllowedCaller(): Boolean {
        val ctx = context ?: return false
        val uid = android.os.Binder.getCallingUid()
        if (uid == android.os.Process.myUid()) return true
        val pkgs = runCatching { ctx.packageManager.getPackagesForUid(uid) }.getOrNull() ?: return false
        return pkgs.any { p ->
            p == "com.heytap.speechassist" || p.startsWith("com.heytap.speechassist:") ||
                p == "io.github.mangi.eta.coexist"
        }
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor {
        val cursor = MatrixCursor(arrayOf("json"))
        val ctx = context
        if (ctx == null || !isAllowedCaller()) return cursor
        val json = SettingsStore.toJson(ctx)
        cursor.addRow(arrayOf<Any>(json))
        return cursor
    }

    override fun getType(uri: Uri): String = "application/json"

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val ctx = context ?: return null
        if (!isAllowedCaller()) {
            return Bundle().apply { putBoolean("ok", false) }
        }
        return when (method) {
            "put_eta_model" -> {
                SettingsStore.set(ctx, SettingsStore.ETA_MODEL, arg ?: "")
                Bundle().apply { putBoolean("ok", true) }
            }
            "get_settings" -> Bundle().apply { putString("json", SettingsStore.toJson(ctx)) }
            else -> super.call(method, arg, extras)
        }
    }
}
