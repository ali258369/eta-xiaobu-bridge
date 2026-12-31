package com.eta.xiaobu.bridge

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * 直接驱动 Eta 的 Agent Runtime（进程内绑定 AgentRuntimeService，Messenger 线协议）。
 *
 * 两种入口：
 *  A) runHeadless()   —— handoff=eta_voice，使用 Eta 默认语音浮窗模型配置（不绑定角色）。
 *  B) runPersona()    —— handoff=agent_ui + 角色会话 conversationId，让 Eta 运行时
 *                        从数据库解析 RoleplayBinding（角色卡 + 角色剧情记忆 + 工具），
 *                        这样回答你的就是 Eta 本体的角色会话，而不是桥接层自己的提示词。
 *
 * 协议来自 Eta 源码 io.github.mangi.eta.agent.runtime.ipc.AgentRuntimeWire：
 *   - bind Intent: action=io.github.mangi.eta.agent.runtime.BIND
 *     component=io.github.mangi.eta.coexist/io.github.mangi.eta.agent.runtime.AgentRuntimeService
 *   - client -> service: MSG_START_RUN(1)  data=request Bundle, replyTo=client Messenger
 *   - service -> client: MSG_EVENT(2) / MSG_RESULT(3) data=result Bundle
 *   - client -> service: MSG_ACK_RESULT(5) data={run_id}
 */
object EtaAgentClient {
    private const val TAG = "EtaXiaoBuBridge"
    const val ETA_PKG = "io.github.mangi.eta.coexist"
    private const val SERVICE_CLASS = "io.github.mangi.eta.agent.runtime.AgentRuntimeService"
    private const val ACTION_BIND = "io.github.mangi.eta.agent.runtime.BIND"

    const val ACTION_RUN = "com.eta.xiaobu.bridge.AGENT_RUN"
    const val ACTION_RESULT = "com.eta.xiaobu.bridge.AGENT_RESULT"

    private const val MSG_START_RUN = 1
    private const val MSG_EVENT = 2
    private const val MSG_RESULT = 3
    private const val MSG_ACK_RESULT = 5

    private const val BIND_TIMEOUT_MS = 8_000L

    data class Outcome(val ok: Boolean, val content: String, val error: String?)

    /** 无角色、走 Eta 默认语音模型配置。 */
    fun runHeadless(context: Context, prompt: String, runId: String, timeoutMs: Long = 240_000L): Outcome =
        run(context, prompt, runId, buildVoiceBundle(prompt, runId), timeoutMs)

    /**
     * 本体入口：把问题投进 Eta 的角色会话，由角色卡 + 角色剧情记忆 + 工具作答。
     * @param historyJson 小布侧近期对话的 ConversationMessage JSON 数组（可为空）
     */
    fun runPersona(
        context: Context,
        prompt: String,
        runId: String,
        historyJson: String = "",
        timeoutMs: Long = 300_000L,
    ): Outcome {
        val bundle = buildPersonaBundle(context.applicationContext ?: context, prompt, runId, historyJson)
        if (bundle == null) {
            log("persona bundle build failed -> fallback voice bundle")
            return run(context, prompt, runId, buildVoiceBundle(prompt, runId), timeoutMs)
        }
        return run(context, prompt, runId, bundle, timeoutMs)
    }

    // ------------------------------------------------------------------ core

    private fun run(context: Context, prompt: String, runId: String, requestBundle: Bundle, timeoutMs: Long): Outcome {
        val app = context.applicationContext ?: context
        val messengerRef = AtomicReference<Messenger?>()
        val connected = CountDownLatch(1)
        val conn = object : android.content.ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: android.os.IBinder?) {
                if (service != null) messengerRef.set(Messenger(service))
                connected.countDown()
            }

            override fun onServiceDisconnected(name: ComponentName?) {}
        }
        val intent = Intent(ACTION_BIND).setComponent(ComponentName(ETA_PKG, SERVICE_CLASS))
        val bound = runCatching { app.bindService(intent, conn, Context.BIND_AUTO_CREATE) }.getOrDefault(false)
        if (!bound) {
            log("headless bind refused")
            return Outcome(false, "", "Agent Runtime 绑定失败")
        }
        try {
            if (!connected.await(BIND_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                log("headless bind timeout")
                return Outcome(false, "", "Agent Runtime 连接超时")
            }
            val svc = messengerRef.get() ?: return Outcome(false, "", "Agent Runtime 未返回 Messenger")

            val resultRef = AtomicReference<Outcome?>()
            val done = CountDownLatch(1)
            val reply = Messenger(object : Handler(Looper.getMainLooper()) {
                override fun handleMessage(msg: Message) {
                    when (msg.what) {
                        MSG_RESULT -> {
                            resultRef.set(parseResult(msg.data))
                            done.countDown()
                        }
                        MSG_EVENT -> { /* 中间事件，忽略 */ }
                    }
                }
            })

            val start = Message.obtain(null, MSG_START_RUN)
            start.replyTo = reply
            start.data = requestBundle
            svc.send(start)
            log("headless start sent id=$runId len=${prompt.length} source=${requestBundle.getBundle("handoff")?.getString("handoff_source")}")

            val got = done.await(timeoutMs, TimeUnit.MILLISECONDS)
            val outcome = if (got) resultRef.get() ?: Outcome(false, "", "Agent Runtime 无结果")
            else Outcome(false, "", "Agent Runtime 超时")
            if (got) {
                runCatching {
                    val ack = Message.obtain(null, MSG_ACK_RESULT)
                    ack.data = Bundle().apply { putString("run_id", runId) }
                    svc.send(ack)
                }
            }
            log("headless done id=$runId got=$got ok=${outcome.ok} len=${outcome.content.length} err=${outcome.error ?: ""}")
            return outcome
        } catch (t: Throwable) {
            log("headless error ${t.javaClass.simpleName}: ${t.message}")
            return Outcome(false, "", "Agent Runtime 调用异常：${t.javaClass.simpleName}")
        } finally {
            runCatching { app.unbindService(conn) }
        }
    }

    private fun parseResult(data: Bundle?): Outcome {
        if (data == null) return Outcome(false, "", "Agent Runtime 返回空结果")
        val json = data.getString("complete_result_json")
        if (!json.isNullOrBlank()) {
            runCatching {
                val j = JSONObject(json)
                val err = j.optString("error")
                return Outcome(
                    ok = j.optBoolean("ok", false),
                    content = j.optString("content", ""),
                    error = err.takeIf { it.isNotBlank() && it != "null" },
                )
            }.onFailure { log("parseResult json failed ${it.message}") }
        }
        val err = data.getString("error")
        return Outcome(
            ok = data.getBoolean("ok", false),
            content = data.getString("content").orEmpty(),
            error = err?.takeIf { it.isNotBlank() },
        )
    }

    // ------------------------------------------------------- request builders

    /** A) 无角色语音路径 */
    private fun buildVoiceBundle(prompt: String, runId: String): Bundle {
        val sessionId = "xiaobu-${runId.take(8)}"
        val payload = JSONObject()
            .put("type", "external_archive")
            .put("version", 1)
            .put("userText", prompt)
            .put("conversationKey", sessionId)
            .put("title", prompt.take(40))
            .toString()
        val handoff = Bundle().apply {
            putString("handoff_id", "$sessionId:$runId")
            putString("handoff_source", "eta_voice")
            putString("handoff_payload", payload)
            putBoolean("handoff_dismiss_entry_surface_on_foreground_operation", false)
        }
        return baseBundle(prompt, runId, sessionId, handoff)
    }

    /**
     * B) 本体角色路径：handoff=agent_ui + payload=角色会话 conversationId，
     *    并从 Eta 数据库读取该会话绑定的模型与提供者（完整 model 配置），
     *    运行时据此解析 RoleplayRunContext（角色卡/记忆/工具）。
     */
    private fun buildPersonaBundle(context: Context, prompt: String, runId: String, historyJson: String): Bundle? {
        val dbFile = runCatching { context.getDatabasePath("eta.db") }.getOrNull() ?: return null
        if (!dbFile.exists()) {
            log("persona: eta.db not found ${dbFile.absolutePath}")
            return null
        }
        val db = runCatching {
            SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READWRITE)
        }.getOrNull() ?: return null

        try {
            // 1) 小布专属角色会话（避免和界面里正在跑的角色会话抢「同一会话只能一个运行」）
            val dedicatedId = ensureDedicatedConversation(db, prompt)
            if (dedicatedId == null) {
                log("persona: cannot ensure dedicated conversation")
                return null
            }
            var modelId: String? = null
            db.rawQuery(
                "select model_id from conversations where id = ?",
                arrayOf(dedicatedId)
            ).use { c ->
                if (c.moveToFirst()) modelId = if (c.isNull(0)) null else c.getString(0)
            }
            val conversationId = dedicatedId
            log("persona: conversation=$conversationId modelId=$modelId")

            // 2) 模型与提供者配置
            var providerId = ""
            var providerName = ""
            var baseUrl = ""
            var apiKey = ""
            var model = ""
            var displayName = ""
            var authMode = "api_key"
            var endpointMode = "chat_completions"
            var providerType = "openai_compatible"
            if (!modelId.isNullOrBlank()) {
                db.rawQuery(
                    "select pm.provider_id, pm.model_id, pm.display_name, p.name, p.base_url, p.api_key, p.auth_mode, p.endpoint_mode, p.type " +
                        "from provider_models pm join model_providers p on p.id = pm.provider_id where pm.id = ? limit 1",
                    arrayOf(modelId)
                ).use { c ->
                    if (c.moveToFirst()) {
                        providerId = c.getString(0) ?: ""
                        model = c.getString(1) ?: ""
                        displayName = c.getString(2) ?: ""
                        providerName = c.getString(3) ?: ""
                        baseUrl = c.getString(4) ?: ""
                        apiKey = c.getString(5) ?: ""
                        authMode = c.getString(6) ?: "api_key"
                        endpointMode = c.getString(7) ?: "chat_completions"
                        val ptype = c.getString(8) ?: ""
                        providerType = if (ptype == "anthropic") "anthropic" else "openai_compatible"
                    }
                }
            }
            if (baseUrl.isBlank() || model.isBlank()) {
                log("persona: no model config for conversation")
                return null
            }

            // 3) 历史：优先用小布侧传来的（同一段对话），否则取角色会话最近消息
            val history = if (historyJson.isNotBlank()) historyJson else readDbHistory(db, conversationId)
            log("persona: historyLen=${history.length} model=$model base=$baseUrl")

            // 4) 组装 handoff（source=agent_ui）
            val handoff = Bundle().apply {
                putString("handoff_id", runId)
                putString("handoff_source", "agent_ui")
                putString("handoff_payload", conversationId)
                putBoolean("handoff_dismiss_entry_surface_on_foreground_operation", false)
            }
            val bundle = baseBundle(prompt, runId, conversationId, handoff)
            bundle.putString("history_json", history)
            bundle.putString("provider_id", providerId)
            bundle.putString("provider_name", providerName)
            bundle.putString("provider_type", providerType)
            bundle.putString("provider_source_type", "custom")
            bundle.putString("base_url", baseUrl)
            bundle.putString("api_key", apiKey)
            bundle.putString("auth_mode", authMode)
            bundle.putString("model", model)
            bundle.putString("model_display_name", displayName)
            bundle.putString("openai_endpoint_mode", endpointMode)
            bundle.putString("system_prompt", "")
            bundle.putString("reasoning_effort", "off")
            bundle.putBoolean("thinking_enabled", false)
            bundle.putBoolean("auto_compaction_enabled", false)
            return bundle
        } catch (t: Throwable) {
            log("buildPersonaBundle error ${t.javaClass.simpleName}: ${t.message}")
            return null
        } finally {
            runCatching { db.close() }
        }
    }

    private const val DEDICATED_TITLE = "小布桥接·馋虫"
    private const val DEDICATED_PREFIX = "xiaobu-persona-"

    /**
     * 给小布开一个专属角色会话：从最新角色会话复制 roleplay_json 与 model_id。
     * 已存在就直接复用。
     */
    /** 每条小布任务新建一个专属角色会话（复制最新角色会话的角色卡/模型）；project_id 由 DB 触发器归入项目。
     *  标题取指令第一行前 20 字，方便在「小布桥接对话」项目里一眼分辨。 */
    private fun ensureDedicatedConversation(db: SQLiteDatabase, prompt: String = ""): String? {
        var srcRoleplay: String? = null
        var srcModel: String? = null
        var srcTitle = ""
        db.rawQuery(
            "select roleplay_json, model_id, title from conversations where roleplay_json is not null and roleplay_json != '' and id not like 'xiaobu-persona-%' order by updated_at desc limit 1",
            null
        ).use { c ->
            if (c.moveToFirst()) {
                srcRoleplay = c.getString(0)
                srcModel = if (c.isNull(1)) null else c.getString(1)
                srcTitle = c.getString(2) ?: ""
            }
        }
        if (srcRoleplay.isNullOrBlank()) {
            log("persona: no roleplay conversation to copy")
            return null
        }
        val now = System.currentTimeMillis()
        val newId = DEDICATED_PREFIX + UUID.randomUUID().toString()
        val title = taskTitle(prompt)
        val thinking = 0
        val inserted = runCatching {
            db.execSQL(
                "insert into conversations (id, title, thinking_enabled, reasoning_effort, history_json, applied_runtime_run_ids_json, roleplay_json, revisions_json, created_at, updated_at, model_id, is_pinned, project_id) " +
                    "values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                arrayOf<Any?>(
                    newId, title, thinking, "off", "[]", "[]", srcRoleplay, "{}",
                    now, now, srcModel, 0, null
                )
            )
        }
        if (inserted.isFailure) {
            log("persona: insert task conversation failed ${inserted.exceptionOrNull()?.javaClass?.simpleName}: ${inserted.exceptionOrNull()?.message}")
            return null
        }
        log("persona: created task conversation=$newId title=$title src=$srcTitle")
        return newId
    }

    private fun taskTitle(prompt: String): String {
        val line = prompt.trim().lineSequence().firstOrNull()?.trim().orEmpty()
        return when {
            line.isEmpty() -> "小布任务"
            line.length > 20 -> line.substring(0, 20)
            else -> line
        }
    }

    private fun latestRoleplayModelId(db: SQLiteDatabase): String? {
        var m: String? = null
        db.rawQuery(
            "select model_id from conversations where roleplay_json is not null and roleplay_json != '' order by updated_at desc limit 1",
            null
        ).use { c -> if (c.moveToFirst() && !c.isNull(0)) m = c.getString(0) }
        return m
    }

    private fun readDbHistory(db: SQLiteDatabase, conversationId: String): String {
        val arr = JSONArray()
        val items = ArrayList<Pair<String, String>>()
        runCatching {
            db.rawQuery(
                "select type, content from conversation_messages where conversation_id = ? and type in ('user','assistant') order by sort_index desc limit 16",
                arrayOf(conversationId)
            ).use { c ->
                while (c.moveToNext()) {
                    val type = c.getString(0)
                    val content = c.getString(1) ?: ""
                    if (content.isNotBlank()) items.add(type to content.take(2000))
                }
            }
        }
        items.reverse()
        for ((type, content) in items) {
            val role = if (type == "user") "user" else "assistant"
            arr.put(JSONObject().apply { put("role", role); put("content", content) })
        }
        return arr.toString()
    }

    private fun baseBundle(prompt: String, runId: String, sessionId: String, handoff: Bundle): Bundle =
        Bundle().apply {
            putString("run_id", runId)
            putString("prompt", prompt)
            putString("assistant_screen_context", "")
            putString("model_session_id", sessionId)
            putString("provider_id", "")
            putString("provider_name", "")
            putString("provider_type", "")
            putString("provider_source_type", "")
            putString("base_url", "")
            putString("auth_mode", "api_key")
            putString("api_key", "")
            putString("model", "")
            putString("model_display_name", "")
            putString("operation", "chat")
            putBoolean("supports_image_input", true)
            putBoolean("auto_compaction_enabled", false)
            putString("system_prompt", "")
            putString("anthropic_version", "")
            putString("openai_endpoint_mode", "")
            putString("gemini_endpoint_mode", "")
            putString("vertex_project", "")
            putString("vertex_location", "")
            putBoolean("hosted_web_search_enabled", false)
            putBoolean("terminal_tools", true)
            putBoolean("browser_tools", true)
            putBoolean("device_direct_tools", true)
            putBoolean("device_sensitive_read_tools", true)
            putBoolean("device_sensitive_action_tools", true)
            putBoolean("subagent_tools", true)
            putBoolean("thinking_enabled", false)
            putString("extra_body_json", "")
            putString("custom_headers_json", "[]")
            putString("custom_body_json", "[]")
            putBundle("handoff", handoff)
        }

    private fun log(msg: String) {
        runCatching { Log.e(TAG, "headless $msg") }
    }
}
