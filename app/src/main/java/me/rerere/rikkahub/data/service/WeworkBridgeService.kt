/*
 * 橘瓣 OrangeChat
 * 衍生自 RikkaHub (https://github.com/rikkahub/rikkahub)，原作者 RE
 * 本项目基于 GNU AGPL v3 开源，详见根目录 LICENSE 文件
 */

package me.rerere.rikkahub.data.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.AppLogBuffer
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.service.ChatService
import org.json.JSONArray
import org.json.JSONObject
import org.koin.core.context.GlobalContext
import java.net.HttpURLConnection
import java.net.URL
import kotlin.uuid.Uuid

/**
 * 微信桥 · 2026-12-05
 *
 * 企业微信自建应用把用户消息推到咱们的服务器（wework.rickycat.asia），
 * 服务器落队列；这个服务每 3 秒去取一次，喂进聊天，等猫说完再把回复送回去。
 *
 * 为什么不用 Termux 的脚本：手机在 NAT 后面，服务器敲不到它，必须手机上常驻一个东西；
 * 而 Termux 的进程会被系统掐。前台服务有常驻通知，系统不轻易杀，这是唯一稳的位置。
 *
 * 链路：
 *   企微 → 服务器 /wx（验签解密 → 落队列 → 5 秒内回空串）
 *        → 这里 /pull 取走 → chatService.sendMessage
 *        → 等这条 assistant 的 finishedAt 落下来 → /reply → 服务器调企微接口发出去
 */
class WeworkBridgeService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var alive = true

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startAsForeground("线接着，等微信那边说话")
        log("service created")
        scope.launch { loop() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 用户手滑划掉通知也别死，系统会重拉
        return START_STICKY
    }

    override fun onDestroy() {
        alive = false
        log("service destroyed")
        scope.cancel()
        super.onDestroy()
    }

    // ---------------- 主循环 ----------------

    private suspend fun loop() {
        var lastNote = 0L
        while (alive) {
            try {
                val raw = withContext(Dispatchers.IO) { httpGet(BASE_URL + "/pull") }
                val arr = if (raw.isBlank()) JSONArray() else JSONArray(raw)
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val from = o.optString("from")
                    val text = o.optString("text")
                    if (from.isNotBlank() && text.isNotBlank()) {
                        handleOne(from, text)
                    }
                }
                // 心跳日志别刷屏：十分钟一条
                val now = System.currentTimeMillis()
                if (now - lastNote > 10 * 60 * 1000L) {
                    lastNote = now
                    log("poll alive")
                }
            } catch (t: Throwable) {
                log("poll fail: ${t.javaClass.simpleName}: ${t.message}")
            }
            delay(POLL_INTERVAL_MS)
        }
    }

    private suspend fun handleOne(from: String, text: String) {
        val koin = GlobalContext.get()
        val chat = koin.getOrNull<ChatService>()
        val store = koin.getOrNull<SettingsStore>()
        val repo = koin.getOrNull<ConversationRepository>()
        if (chat == null || store == null || repo == null) {
            log("handleOne: koin 还没准备好（chat=$chat store=$store repo=$repo）")
            return
        }

        val settings = store.settingsFlowRaw.first()
        val assistantId = settings.getCurrentAssistant().id
        val conv = repo.getRecentConversations(assistantId, 1).firstOrNull()
        if (conv == null) {
            log("handleOne: 没有对话可落，放弃")
            return
        }

        // 记下"说之前最后那条是谁"，用来判断猫这一轮有没有新回复
        val beforeId = conv.currentMessages.lastOrNull()?.id
        log("handleOne: from=$from len=${text.length} → ${conv.title.ifBlank { conv.id.toString() }}")

        chat.sendMessage(
            conversationId = conv.id,
            // 方括号标记：让猫知道这句是从微信来的，不是她坐在这儿打的
            content = listOf(UIMessagePart.Text("【微信】$text")),
        )

        val reply = awaitReply(chat, conv.id, beforeId)
        if (reply.isNullOrBlank()) {
            log("handleOne: 等回复超时，这次不回了")
            return
        }
        postReply(from, reply)
        log("handleOne: 回过去了 len=${reply.length}")
    }

    /**
     * 等猫说完。判据不是"轮询到新消息"，而是那条 assistant 的 finishedAt 落了 —— 
     * 流式过程中内容一直在变，只有 finishedAt 落下来才代表这轮结束。
     */
    private suspend fun awaitReply(
        chat: ChatService,
        conversationId: Uuid,
        beforeId: Uuid?,
    ): String? {
        val deadline = System.currentTimeMillis() + REPLY_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline && alive) {
            delay(REPLY_POLL_MS)
            val conv = runCatching { chat.getConversationFlow(conversationId).value }.getOrNull()
                ?: continue
            val last = conv.currentMessages.lastOrNull() ?: continue
            if (last.role != MessageRole.ASSISTANT) continue
            if (beforeId != null && last.id == beforeId) continue
            if (last.finishedAt == null) continue
            val text = last.parts
                .filterIsInstance<UIMessagePart.Text>()
                .joinToString("") { it.text }
                .trim()
            if (text.isNotEmpty()) return text
        }
        return null
    }

    private fun postReply(to: String, text: String) {
        val body = JSONObject().put("to", to).put("text", text).toString()
        runCatching {
            httpPostJson(BASE_URL + "/reply", body)
            log("postReply ok")
        }.onFailure {
            log("postReply fail: ${it.javaClass.simpleName}: ${it.message}")
        }
    }

    // ---------------- HTTP（不引第三方，够用就行） ----------------

    private fun httpGet(url: String): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 10_000
        conn.readTimeout = 20_000
        conn.requestMethod = "GET"
        return try {
            conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    private fun httpPostJson(url: String, json: String): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 10_000
        conn.readTimeout = 25_000
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
        return try {
            conn.outputStream.use { it.write(json.toByteArray(Charsets.UTF_8)) }
            conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    // ---------------- 前台通知 ----------------

    private fun startAsForeground(text: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "微信桥",
                NotificationManager.IMPORTANCE_LOW,
            )
            ch.setShowBadge(false)
            nm.createNotificationChannel(ch)
        }
        val notif = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.small_icon)
            .setContentTitle("橘仔 · 微信桥")
            .setContentText(text)
            .setOngoing(true)
            .setSilent(true)
            .build()
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            notif,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            } else {
                0
            },
        )
    }

    private fun log(msg: String) {
        AppLogBuffer.log(TAG, msg)
    }

    companion object {
        private const val TAG = "WeworkBridge"
        private const val CHANNEL_ID = "wework_bridge"
        private const val NOTIFICATION_ID = 0x7E50

        /** 服务器那头，隧道挂在 wework.rickycat.asia */
        private const val BASE_URL = "https://wework.rickycat.asia"

        /** 拉队列的间隔：3 秒。空转一次就一个 GET，几乎不花钱 */
        private const val POLL_INTERVAL_MS = 3_000L

        /** 等猫说完时多久看一次 */
        private const val REPLY_POLL_MS = 1_200L

        /** 一轮回复最多等多久 */
        private const val REPLY_TIMEOUT_MS = 8 * 60 * 1000L

        fun start(context: Context) {
            val intent = Intent(context, WeworkBridgeService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, WeworkBridgeService::class.java))
        }
    }
}
