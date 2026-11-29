package com.youhui.mail.ui.ai

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.youhui.mail.data.remote.dto.AccountSummaryDto
import com.youhui.mail.data.remote.dto.AiChatReq
import com.youhui.mail.data.remote.dto.AiDigestDto
import com.youhui.mail.data.remote.dto.AiDigestReq
import com.youhui.mail.data.remote.dto.AiEmailContextDto
import com.youhui.mail.data.remote.dto.AiMessageDto
import com.youhui.mail.data.remote.dto.MessageDto
import com.youhui.mail.data.remote.dto.StoredAiMessageDto
import com.youhui.mail.data.remote.readableMessage
import com.youhui.mail.di.ServiceLocator
import com.youhui.mail.ui.compose.DraftStore
import com.youhui.mail.util.Formatters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

data class AiChatMessage(
    val role: String,                 // user / assistant
    val content: String,
    val error: Boolean = false,
    val digest: AiDigestDto? = null
)

data class AiChatUiState(
    val loading: Boolean = true,
    val configLoaded: Boolean = false,
    val configError: String? = null,
    val configured: Boolean = false,
    val providerLabel: String = "",
    val dailySummaryEnabled: Boolean = false,
    val defaultDigestScope: String = "all",
    val accounts: List<AccountSummaryDto> = emptyList(),
    val messages: List<AiChatMessage> = emptyList(),
    val busy: Boolean = false,
    val busyLabel: String = "",
    val notice: String? = null
)

/** AI 助手：SSE 流式对话、本地历史持久化、摘要与「解释 / 起草回复」。 */
class AiChatViewModel(
    private val locator: ServiceLocator,
    private val seedAccountId: String? = null,
    private val seedUid: Long = 0,
    private val seedFolder: String = "INBOX",
    private val seedIntent: String = "chat"
) : ViewModel() {

    private val json = Json { ignoreUnknownKeys = true }
    private val _state = MutableStateFlow(AiChatUiState(messages = loadPersisted()))
    val state: StateFlow<AiChatUiState> = _state

    private var seedStarted = false
    private var latestDigestLoaded = false

    init {
        refreshConfig()
    }

    private fun loadPersisted(): List<AiChatMessage> {
        val raw = locator.tokenStore.aiChatHistoryJson ?: return emptyList()
        val list = runCatching {
            json.decodeFromString(ListSerializer(StoredAiMessageDto.serializer()), raw)
        }.getOrNull() ?: return emptyList()
        return list.filter { !it.error && (it.role == "user" || it.role == "assistant") }
            .takeLast(40)
            .map { AiChatMessage(role = it.role, content = it.content) }
    }

    private fun persistMessages() {
        val clean = _state.value.messages
            .filter { !it.error && (it.role == "user" || it.role == "assistant") && it.content.isNotBlank() }
            .takeLast(40)
            .map { StoredAiMessageDto(it.role, it.content, false) }
        locator.tokenStore.aiChatHistoryJson = if (clean.isEmpty()) null else json.encodeToString(ListSerializer(StoredAiMessageDto.serializer()), clean)
    }

    /** 每次回到 AI 页都刷新配置（从「模型设置」返回后立即生效）。 */
    fun refreshConfig() {
        val shouldLoadDigest = !latestDigestLoaded
        if (shouldLoadDigest) latestDigestLoaded = true
        val seedId = seedAccountId
        val shouldSeed = !seedStarted && !seedId.isNullOrBlank()
        if (shouldSeed) seedStarted = true
        _state.value = _state.value.copy(loading = !_state.value.configLoaded)
        viewModelScope.launch {
            val api = locator.api()
            val configResult = runCatching { api.aiConfig() }
            val config = configResult.getOrNull()
            val accounts = runCatching { api.accounts() }.getOrNull()
            val configured = config?.configured == true
            _state.value = _state.value.copy(
                loading = false,
                configLoaded = true,
                configError = if (config == null) {
                    configResult.exceptionOrNull()?.readableMessage() ?: "无法读取 AI 配置。"
                } else null,
                configured = configured,
                providerLabel = if (configured) {
                    listOfNotNull(config?.providerName?.takeIf { it.isNotBlank() }, config?.model?.takeIf { it.isNotBlank() })
                        .joinToString(" · ")
                } else "",
                dailySummaryEnabled = config?.dailySummaryEnabled == true,
                defaultDigestScope = config?.dailySummaryAccountId ?: "all",
                accounts = accounts?.accounts?.map {
                    AccountSummaryDto(it.id, it.label, it.email, it.provider)
                }.orEmpty()
            )
            if (configured && config?.dailySummaryEnabled == true && shouldLoadDigest) {
                loadLatestDigest(config.dailySummaryAccountId ?: "all")
            }
            if (shouldSeed && seedId != null) {
                openSeedMail(seedId, seedUid, seedFolder, seedIntent)
            }
        }
    }

    /** 从邮件详情进入：载入邮件作为上下文并自动发起解释 / 起草请求。 */
    private fun openSeedMail(accountId: String, uid: Long, folder: String, intent: String) {
        viewModelScope.launch {
            if (!_state.value.configured) {
                _state.value = _state.value.copy(notice = "请先配置模型 API。")
                return@launch
            }
            val detail = runCatching { locator.mailRepository().message(accountId, uid, folder) }.getOrNull()
            if (detail == null) {
                push(AiChatMessage("assistant", "无法读取这封邮件，可能已被移动或删除。", error = true))
                return@launch
            }
            val prompt = if (intent == "reply") {
                "请根据邮件内容起草一封合适、简洁的中文回复。只生成草稿，不要发送。"
            } else {
                "请用中文解释这封邮件的主旨、对我的明确要求、时间要求和建议的后续动作。"
            }
            send(
                prompt = prompt,
                intent = if (intent == "reply") "reply" else "explain",
                context = mailContext(detail)
            )
        }
    }

    private fun mailContext(detail: MessageDto): AiEmailContextDto {
        val accountEmail = detail.email
            ?: _state.value.accounts.firstOrNull { it.id == detail.accountId }?.email
            ?: ""
        val from = detail.from.joinToString(", ") { address ->
            val name = address.name?.takeIf { it.isNotBlank() }
            val mail = address.address.orEmpty()
            if (name != null) "$name <$mail>" else mail
        }
        val bodyPlain = DraftStore.extractPlainBody(detail)
        return AiEmailContextDto(
            accountEmail = accountEmail,
            subject = detail.subject ?: "(无主题)",
            from = from,
            date = Formatters.dateLong(detail.date),
            text = bodyPlain.take(12_000)
        )
    }

    fun send(prompt: String, intent: String = "chat", context: AiEmailContextDto? = null) {
        val text = prompt.trim()
        if (text.isEmpty() || _state.value.busy) return
        if (!_state.value.configured) {
            _state.value = _state.value.copy(notice = "请先配置模型 API。")
            return
        }
        val history = _state.value.messages
            .filter { !it.error && (it.role == "user" || it.role == "assistant") }
            .takeLast(14)
            .map { AiMessageDto(it.role, it.content) }

        push(AiChatMessage("user", text))
        val assistantIdx = _state.value.messages.size
        push(AiChatMessage("assistant", ""))
        _state.value = _state.value.copy(busy = true, busyLabel = "正在流式接收回复…")

        viewModelScope.launch {
            try {
                val baseUrl = locator.tokenStore.serverUrl?.trimEnd('/') ?: throw IllegalStateException("尚未配置服务器地址")
                val reqDto = AiChatReq(message = text, history = history, intent = intent, emailContext = context)
                val bodyStr = json.encodeToString(AiChatReq.serializer(), reqDto)
                val request = Request.Builder()
                    .url("$baseUrl/api/ai/chat/stream")
                    .post(bodyStr.toRequestBody("application/json; charset=utf-8".toMediaType()))
                    .build()

                var accumulated = ""
                var streamWorked = false
                withContext(Dispatchers.IO) {
                    locator.httpClient().newCall(request).execute().use { response ->
                        val ctype = response.header("Content-Type").orEmpty()
                        if (response.isSuccessful && ctype.contains("text/event-stream") && response.body != null) {
                            streamWorked = true
                            val reader = response.body!!.charStream().buffered()
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (!line.startsWith("data:")) continue
                                val raw = line.removePrefix("data:").trim()
                                if (raw.isBlank()) continue
                                val obj = runCatching { JSONObject(raw) }.getOrNull() ?: continue
                                if (obj.has("error")) throw IllegalStateException(obj.optString("error", "模型请求失败。"))
                                val delta = obj.optString("delta", "")
                                if (delta.isNotEmpty()) {
                                    accumulated += delta
                                    replaceAt(assistantIdx, AiChatMessage("assistant", accumulated))
                                }
                                if (obj.optBoolean("done", false)) {
                                    val finalReply = obj.optString("reply", "")
                                    if (finalReply.isNotBlank()) accumulated = finalReply
                                }
                            }
                        } else if (!response.isSuccessful) {
                            val errText = response.body?.string()
                            val parsedErr = runCatching { JSONObject(errText.orEmpty()).optString("error") }.getOrNull()
                            throw IllegalStateException(parsedErr?.takeIf { it.isNotBlank() } ?: "模型请求失败（HTTP ${response.code}）。")
                        }
                    }
                }
                if (!streamWorked) {
                    val reply = locator.api().aiChat(reqDto)
                    accumulated = reply.reply
                }
                replaceAt(assistantIdx, AiChatMessage("assistant", accumulated.ifBlank { "模型没有返回内容。" }))
                persistMessages()
            } catch (e: Exception) {
                replaceAt(assistantIdx, AiChatMessage("assistant", e.readableMessage(), error = true))
            } finally {
                _state.value = _state.value.copy(busy = false, busyLabel = "")
            }
        }
    }

    /** 生成最近 24 小时收件摘要（服务端按天缓存，同日重复请求直接返回）。 */
    fun generateDigest(scope: String) {
        if (_state.value.busy) return
        if (!_state.value.configured) {
            _state.value = _state.value.copy(notice = "请先配置模型 API。")
            return
        }
        push(AiChatMessage("user", "生成最近 24 小时的收件摘要（${scopeLabel(scope)}）。"))
        _state.value = _state.value.copy(busy = true, busyLabel = "正在读取收件箱并生成摘要（可能需要 30 秒以上）…")
        viewModelScope.launch {
            try {
                val envelope = locator.api().createAiDigest(AiDigestReq(accountId = scope))
                val digest = envelope.digest
                if (digest == null) {
                    push(AiChatMessage("assistant", "摘要生成完成，但未返回内容。", error = true))
                } else {
                    push(
                        AiChatMessage(
                            role = "assistant",
                            content = "收件摘要（${digest.day} · ${scopeLabel(scope)} · ${digest.messageCount} 封）\n\n${digest.summary}",
                            digest = digest
                        )
                    )
                    persistMessages()
                }
            } catch (e: Exception) {
                push(AiChatMessage("assistant", e.readableMessage(), error = true))
            } finally {
                _state.value = _state.value.copy(busy = false, busyLabel = "")
            }
        }
    }

    private fun loadLatestDigest(scope: String) {
        viewModelScope.launch {
            val digest = runCatching { locator.api().latestAiDigest(scope).digest }.getOrNull() ?: return@launch
            val header = "每日摘要（${digest.day} · ${scopeLabel(scope)}）"
            if (_state.value.messages.any { it.content.startsWith(header) }) return@launch
            push(AiChatMessage("assistant", "$header\n\n${digest.summary}", digest = digest))
            persistMessages()
        }
    }

    fun clearConversation() {
        _state.value = _state.value.copy(messages = emptyList())
        locator.tokenStore.aiChatHistoryJson = null
    }

    fun consumeNotice() {
        _state.value = _state.value.copy(notice = null)
    }

    fun scopeLabel(scope: String): String {
        if (scope == "all") return "所有邮箱"
        val account = _state.value.accounts.firstOrNull { it.id == scope }
        return account?.label?.takeIf { it.isNotBlank() } ?: account?.email ?: "所选邮箱"
    }

    private fun push(message: AiChatMessage) {
        _state.value = _state.value.copy(messages = (_state.value.messages + message).takeLast(60))
    }

    private fun replaceAt(index: Int, message: AiChatMessage) {
        val current = _state.value.messages.toMutableList()
        if (index in current.indices) {
            current[index] = message
            _state.value = _state.value.copy(messages = current)
        } else {
            push(message)
        }
    }

    class Factory(
        private val locator: ServiceLocator,
        private val seedAccountId: String?,
        private val seedUid: Long,
        private val seedFolder: String,
        private val seedIntent: String
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T =
            AiChatViewModel(locator, seedAccountId, seedUid, seedFolder, seedIntent) as T
    }
}
