package com.youhui.mail.ui.compose

import android.content.Context
import android.net.Uri
import android.util.Base64
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.youhui.mail.data.local.TokenStore
import com.youhui.mail.data.remote.dto.AccountDto
import com.youhui.mail.data.remote.dto.DraftReq
import com.youhui.mail.data.remote.dto.LocalDraftDto
import com.youhui.mail.data.remote.dto.ScheduleReq
import com.youhui.mail.data.remote.dto.ScheduledItemDto
import com.youhui.mail.data.remote.dto.SendAttachmentReq
import com.youhui.mail.data.remote.dto.SendReq
import com.youhui.mail.data.repository.MailRepository
import com.youhui.mail.data.repository.toUserMessage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

data class ComposeUiState(
    val reply: ReplyDraft? = null,
    val accounts: List<AccountDto> = emptyList(),
    val selectedAccountId: String? = null,
    val to: String = "",
    val cc: String = "",
    val bcc: String = "",
    val subject: String = "",
    val text: String = "",
    val attachments: List<PickedAttachment> = emptyList(),
    val signatures: Map<String, String> = emptyMap(),
    val sending: Boolean = false,
    val savingDraft: Boolean = false,
    val scheduledItems: List<ScheduledItemDto> = emptyList(),
    val scheduledLoading: Boolean = false,
    val scheduledActionIds: Set<Long> = emptySet(),
    val replaceDraftUid: Long? = null,
    val replaceDraftAccountId: String? = null,
    val error: String? = null,
    val notice: String? = null,
    val accountsLoaded: Boolean = false
)

/** 写信 / 回复 / 全部回复 / 转发 / 草稿箱 / 定时发送：含签名与本地防丢失暂存。 */
class ComposeViewModel(
    private val repository: MailRepository,
    private val tokenStore: TokenStore? = null
) : ViewModel() {

    private val _state = MutableStateFlow(ComposeUiState())
    val state: StateFlow<ComposeUiState> = _state

    private val json = Json { ignoreUnknownKeys = true }
    private var lastAppliedSigAccount: String? = null

    init {
        viewModelScope.launch {
            try {
                val accounts = repository.accounts().accounts
                val sigs = runCatching { repository.signatures() }.getOrDefault(emptyMap())
                val selectedId = _state.value.selectedAccountId ?: accounts.firstOrNull()?.id
                _state.value = _state.value.copy(
                    accounts = accounts,
                    signatures = sigs,
                    accountsLoaded = true,
                    selectedAccountId = selectedId
                )
                applyInitialSignatureIfNeeded(selectedId, sigs)
            } catch (error: Exception) {
                _state.value = _state.value.copy(accountsLoaded = true, error = error.toUserMessage())
            }
        }
    }

    private fun signatureBlock(accountId: String?, sigs: Map<String, String>): String {
        val raw = accountId?.let { sigs[it] }?.trim().orEmpty()
        return if (raw.isBlank()) "" else "\n\n--\n$raw"
    }

    private fun applyInitialSignatureIfNeeded(accountId: String?, sigs: Map<String, String>) {
        val current = _state.value
        if (current.reply?.mode == ReplyDraft.Mode.EDIT_DRAFT) return
        val block = signatureBlock(accountId, sigs)
        if (block.isBlank()) return
        if (lastAppliedSigAccount == null && (current.reply?.mode == ReplyDraft.Mode.NEW || current.reply != null)) {
            if (!current.text.contains("\n--\n")) {
                lastAppliedSigAccount = accountId
                val updatedText = if (current.text.startsWith("\n\n——")) "$block${current.text}" else if (current.text.isBlank()) block else "${current.text}$block"
                _state.value = current.copy(text = updatedText)
            }
        }
    }

    fun bindDraft(context: Context) {
        if (_state.value.reply != null) return
        val draft = DraftStore.consume()
        if (draft != null) {
            val selected = draft.accountId ?: _state.value.selectedAccountId
            val preloaded = draft.preloadedAttachments.map {
                PickedAttachment(
                    uri = null,
                    filename = it.filename,
                    contentType = it.contentType,
                    size = (it.content.length * 3L / 4L),
                    base64Content = it.content
                )
            }
            val block = if (draft.mode == ReplyDraft.Mode.EDIT_DRAFT) "" else signatureBlock(selected, _state.value.signatures)
            val initialText = if (block.isNotBlank()) {
                lastAppliedSigAccount = selected
                "$block${draft.quoted}"
            } else draft.quoted
            _state.value = _state.value.copy(
                reply = draft,
                to = draft.to,
                cc = draft.cc,
                bcc = draft.bcc,
                subject = draft.subject,
                text = initialText,
                selectedAccountId = selected,
                replaceDraftUid = draft.replaceUid,
                replaceDraftAccountId = draft.accountId,
                attachments = preloaded
            )
            return
        }

        // 新建邮件时检查是否有本机自动保存的未发草稿
        val restored = readLocalDraft()
        if (restored != null) {
            _state.value = _state.value.copy(
                reply = ReplyDraft(mode = ReplyDraft.Mode.NEW),
                selectedAccountId = restored.accountId ?: _state.value.selectedAccountId,
                to = restored.to,
                cc = restored.cc,
                bcc = restored.bcc,
                subject = restored.subject,
                text = restored.text,
                notice = "已恢复未发送的本地草稿。"
            )
        } else {
            _state.value = _state.value.copy(reply = ReplyDraft(mode = ReplyDraft.Mode.NEW))
            applyInitialSignatureIfNeeded(_state.value.selectedAccountId, _state.value.signatures)
        }
    }

    private fun readLocalDraft(): LocalDraftDto? {
        val raw = tokenStore?.composeDraftJson ?: return null
        val dto = runCatching { json.decodeFromString(LocalDraftDto.serializer(), raw) }.getOrNull() ?: return null
        return if (dto.to.isBlank() && dto.cc.isBlank() && dto.bcc.isBlank() && dto.subject.isBlank() && dto.text.isBlank()) null else dto
    }

    private fun persistLocalDraft() {
        val s = _state.value
        if (s.reply?.mode != ReplyDraft.Mode.NEW && s.replaceDraftUid == null && s.reply != null) return
        if (s.to.isBlank() && s.cc.isBlank() && s.bcc.isBlank() && s.subject.isBlank() && s.text.isBlank()) {
            tokenStore?.composeDraftJson = null
            return
        }
        val dto = LocalDraftDto(
            accountId = s.selectedAccountId,
            to = s.to,
            cc = s.cc,
            bcc = s.bcc,
            subject = s.subject,
            text = s.text,
            updatedAt = System.currentTimeMillis()
        )
        tokenStore?.composeDraftJson = json.encodeToString(LocalDraftDto.serializer(), dto)
    }

    fun clearLocalDraft() {
        tokenStore?.composeDraftJson = null
    }

    fun update(to: String? = null, cc: String? = null, bcc: String? = null, subject: String? = null, text: String? = null) {
        _state.value = _state.value.copy(
            to = to ?: _state.value.to,
            cc = cc ?: _state.value.cc,
            bcc = bcc ?: _state.value.bcc,
            subject = subject ?: _state.value.subject,
            text = text ?: _state.value.text
        )
        persistLocalDraft()
    }

    fun selectAccount(accountId: String) {
        val current = _state.value
        var updatedText = current.text
        if (current.reply?.mode != ReplyDraft.Mode.EDIT_DRAFT) {
            val prevBlock = signatureBlock(lastAppliedSigAccount, current.signatures)
            val nextBlock = signatureBlock(accountId, current.signatures)
            if (prevBlock.isNotBlank() && updatedText.contains(prevBlock)) {
                updatedText = updatedText.replaceFirst(prevBlock, nextBlock)
                lastAppliedSigAccount = accountId
            } else if (prevBlock.isBlank() && nextBlock.isNotBlank() && !updatedText.contains("\n--\n")) {
                updatedText = if (updatedText.startsWith("\n\n——")) "$nextBlock$updatedText" else if (updatedText.isBlank()) nextBlock else "$updatedText$nextBlock"
                lastAppliedSigAccount = accountId
            }
        }
        _state.value = current.copy(selectedAccountId = accountId, text = updatedText)
        persistLocalDraft()
    }

    fun addAttachment(context: Context, uri: Uri) {
        val current = _state.value.attachments
        if (current.size >= 10) {
            _state.value = _state.value.copy(error = "单封邮件最多添加 10 个附件。")
            return
        }
        try {
            val info = context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val index = cursor.getColumnIndex("_display_name")
                val nameIndex = if (index >= 0) index else 0
                cursor.moveToFirst()
                cursor.getString(nameIndex)?.takeIf { it.isNotBlank() } ?: uri.lastPathSegment ?: "attachment"
            } ?: (uri.lastPathSegment ?: "attachment")
            val size = context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: 0L
            if (size > 15 * 1024 * 1024) {
                _state.value = _state.value.copy(error = "单个附件不能超过 15 MB。")
                return
            }
            if (current.sumOf { it.size } + size > 18 * 1024 * 1024) {
                _state.value = _state.value.copy(error = "附件总大小不能超过 18 MB。")
                return
            }
            val contentType = context.contentResolver.getType(uri) ?: "application/octet-stream"
            val safeName = info.replace(Regex("[\\\\/:*?\"<>|\\x00-\\x1f]"), "_").take(180).ifBlank { "attachment" }
            _state.value = _state.value.copy(attachments = current + PickedAttachment(uri, safeName, contentType, size), error = null)
        } catch (error: Exception) {
            _state.value = _state.value.copy(error = "无法读取所选文件：${error.localizedMessage ?: "未知错误"}")
        }
    }

    fun removeAttachment(index: Int) {
        val current = _state.value.attachments.toMutableList()
        if (index in current.indices) {
            current.removeAt(index)
            _state.value = _state.value.copy(attachments = current)
        }
    }

    fun clearError() { _state.value = _state.value.copy(error = null) }
    fun clearNotice() { _state.value = _state.value.copy(notice = null) }

    private suspend fun encodeAttachments(context: Context, attachments: List<PickedAttachment>): List<SendAttachmentReq> = withContext(Dispatchers.IO) {
        attachments.map { item ->
            val encoded = item.base64Content ?: run {
                val uri = item.uri ?: throw java.io.IOException("附件无效")
                val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: throw java.io.IOException("附件读取失败")
                Base64.encodeToString(bytes, Base64.NO_WRAP)
            }
            SendAttachmentReq(
                filename = item.filename,
                contentType = item.contentType,
                content = encoded
            )
        }
    }

    /** 发送；成功后返回 true（由界面负责返回）。 */
    suspend fun sendFrom(context: Context): Boolean {
        val current = _state.value
        if (current.sending || current.savingDraft) return false
        val accountId = current.selectedAccountId ?: run {
            _state.value = current.copy(error = "请选择发件邮箱。")
            return false
        }
        if (current.to.isBlank()) {
            _state.value = current.copy(error = "请填写收件人。")
            return false
        }
        if (current.subject.isBlank() && current.text.isBlank()) {
            _state.value = current.copy(error = "邮件主题和正文不能同时为空。")
            return false
        }
        _state.value = current.copy(sending = true, error = null)
        return try {
            val attachments = encodeAttachments(context, current.attachments)
            repository.send(
                SendReq(
                    accountId = accountId,
                    to = current.to.trim(),
                    cc = current.cc.trim(),
                    bcc = current.bcc.trim(),
                    subject = current.subject.trim(),
                    text = current.text,
                    inReplyTo = current.reply?.inReplyTo,
                    references = current.reply?.references,
                    attachments = attachments,
                    replaceUid = current.replaceDraftUid.takeIf { current.replaceDraftAccountId == accountId }
                )
            )
            clearLocalDraft()
            _state.value = _state.value.copy(sending = false)
            true
        } catch (error: Exception) {
            _state.value = _state.value.copy(sending = false, error = error.toUserMessage())
            false
        }
    }

    /** 保存到邮箱 IMAP 草稿箱。 */
    fun saveDraftToServer(context: Context) {
        val current = _state.value
        val accountId = current.selectedAccountId ?: run {
            _state.value = current.copy(error = "请选择发件邮箱。")
            return
        }
        if (current.savingDraft || current.sending) return
        _state.value = current.copy(savingDraft = true, error = null)
        viewModelScope.launch {
            try {
                val attachments = encodeAttachments(context, current.attachments)
                val res = repository.saveDraft(
                    DraftReq(
                        accountId = accountId,
                        to = current.to.trim(),
                        cc = current.cc.trim(),
                        bcc = current.bcc.trim(),
                        subject = current.subject.trim(),
                        text = current.text,
                        inReplyTo = current.reply?.inReplyTo,
                        references = current.reply?.references,
                        attachments = attachments,
                        replaceUid = current.replaceDraftUid.takeIf { current.replaceDraftAccountId == accountId }
                    )
                )
                clearLocalDraft()
                _state.value = _state.value.copy(
                    savingDraft = false,
                    replaceDraftUid = res.uid,
                    replaceDraftAccountId = accountId,
                    notice = listOf(res.message.ifBlank { "草稿已保存到邮箱草稿箱。" }, res.warning)
                        .filter { it.isNotBlank() }.joinToString("\n")
                )
            } catch (e: Exception) {
                _state.value = _state.value.copy(savingDraft = false, error = e.toUserMessage())
            }
        }
    }

    /** 安排定时发送。 */
    suspend fun scheduleAt(context: Context, scheduledAtMillis: Long): Boolean {
        val current = _state.value
        if (current.sending || current.savingDraft) return false
        val accountId = current.selectedAccountId ?: run {
            _state.value = current.copy(error = "请选择发件邮箱。")
            return false
        }
        if (current.to.isBlank()) {
            _state.value = current.copy(error = "请填写收件人。")
            return false
        }
        if (scheduledAtMillis <= System.currentTimeMillis()) {
            _state.value = current.copy(error = "定时发送时间必须在当前时间之后。")
            return false
        }
        _state.value = current.copy(sending = true, error = null)
        return try {
            val attachments = encodeAttachments(context, current.attachments)
            repository.scheduleEmail(
                ScheduleReq(
                    accountId = accountId,
                    to = current.to.trim(),
                    cc = current.cc.trim(),
                    bcc = current.bcc.trim(),
                    subject = current.subject.trim(),
                    text = current.text,
                    inReplyTo = current.reply?.inReplyTo,
                    references = current.reply?.references,
                    attachments = attachments,
                    scheduledAt = scheduledAtMillis
                )
            )
            clearLocalDraft()
            _state.value = _state.value.copy(sending = false)
            true
        } catch (e: Exception) {
            _state.value = _state.value.copy(sending = false, error = e.toUserMessage())
            false
        }
    }

    fun loadScheduled() {
        _state.value = _state.value.copy(scheduledLoading = true)
        viewModelScope.launch {
            try {
                val res = repository.scheduledEmails()
                _state.value = _state.value.copy(scheduledLoading = false, scheduledItems = res.scheduled)
            } catch (e: Exception) {
                _state.value = _state.value.copy(scheduledLoading = false, error = e.toUserMessage())
            }
        }
    }

    fun cancelScheduled(id: Long) {
        val current = _state.value
        val item = current.scheduledItems.firstOrNull { it.id == id } ?: return
        if (item.effectiveStatus !in setOf("pending", "failed") || id in current.scheduledActionIds) return
        _state.value = current.copy(scheduledActionIds = current.scheduledActionIds + id)
        viewModelScope.launch {
            try {
                repository.cancelScheduled(id)
                _state.value = _state.value.copy(notice = "定时发送已取消。")
                loadScheduled()
            } catch (e: Exception) {
                _state.value = _state.value.copy(error = e.toUserMessage())
            } finally {
                _state.value = _state.value.copy(scheduledActionIds = _state.value.scheduledActionIds - id)
            }
        }
    }

    /** 仅在界面确认 SMTP 回执不确定可能导致重复发送后调用。 */
    fun retryScheduled(id: Long) {
        val current = _state.value
        val item = current.scheduledItems.firstOrNull { it.id == id } ?: return
        if (item.effectiveStatus != "failed" || id in current.scheduledActionIds) return
        _state.value = current.copy(scheduledActionIds = current.scheduledActionIds + id)
        viewModelScope.launch {
            try {
                repository.retryScheduled(id)
                _state.value = _state.value.copy(notice = "定时邮件已安排重试。")
                loadScheduled()
            } catch (e: Exception) {
                _state.value = _state.value.copy(error = e.toUserMessage())
            } finally {
                _state.value = _state.value.copy(scheduledActionIds = _state.value.scheduledActionIds - id)
            }
        }
    }

    class Factory(
        private val repository: MailRepository,
        private val tokenStore: TokenStore? = null
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T = ComposeViewModel(repository, tokenStore) as T
    }
}
