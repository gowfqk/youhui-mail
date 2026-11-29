package com.youhui.mail.ui.compose

import android.net.Uri
import com.youhui.mail.data.remote.dto.MessageDto
import com.youhui.mail.data.remote.dto.SendAttachmentReq
import com.youhui.mail.util.Formatters

/**
 * 回复/全部回复/转发/草稿编辑/新邮件的极短生命周期传递（一次性消费）。
 */
object DraftStore {
    @Volatile
    private var pending: ReplyDraft? = null

    fun set(draft: ReplyDraft) { pending = draft }

    fun consume(): ReplyDraft? {
        val value = pending
        pending = null
        return value
    }

    fun extractPlainBody(detail: MessageDto): String {
        val plain = detail.text.orEmpty().trim()
        if (plain.isNotEmpty()) return plain
        val html = detail.html.orEmpty()
        if (html.isBlank()) return ""
        return html
            .replace(Regex("(?is)<(script|style|noscript)[^>]*>.*?</\\1>"), " ")
            .replace(Regex("(?i)<br\\s*/?>"), "\n")
            .replace(Regex("(?i)</(p|div|li|tr|h[1-6])>"), "\n")
            .replace(Regex("<[^>]+>"), " ")
            .replace("&nbsp;", " ")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace(Regex("[ \\t]{2,}"), " ")
            .replace(Regex("\\n{3,}"), "\n\n")
            .trim()
    }
}

data class ReplyDraft(
    val mode: Mode = Mode.NEW,
    val accountId: String? = null,
    val to: String = "",
    val cc: String = "",
    val bcc: String = "",
    val subject: String = "",
    val quoted: String = "",
    val inReplyTo: String? = null,
    val references: String? = null,
    val replaceUid: Long? = null,
    val preloadedAttachments: List<SendAttachmentReq> = emptyList()
) {
    enum class Mode { NEW, REPLY, REPLY_ALL, FORWARD, EDIT_DRAFT }

    companion object {
        private fun formatAddress(item: com.youhui.mail.data.remote.dto.AddressDto): String {
            val name = item.name?.trim().orEmpty()
            val addr = item.address?.trim().orEmpty()
            return if (name.isBlank() || name == addr) addr else "$name <$addr>"
        }

        fun fromMessage(
            message: MessageDto,
            defaultAccount: String?,
            mode: Mode = Mode.REPLY,
            preloadedAttachments: List<SendAttachmentReq> = emptyList(),
            replaceUid: Long? = null
        ): ReplyDraft {
            val plainBody = DraftStore.extractPlainBody(message).ifBlank { "[HTML 邮件内容]" }
            val fromStr = message.from.joinToString(", ") { formatAddress(it) }.trim()
            val originalSubject = message.subject.orEmpty()
            val refs = listOfNotNull(message.references?.takeIf { it.isNotBlank() }, message.messageId?.takeIf { it.isNotBlank() })
                .joinToString(" ").ifBlank { null }

            return when (mode) {
                Mode.EDIT_DRAFT -> ReplyDraft(
                    mode = Mode.EDIT_DRAFT,
                    accountId = message.accountId ?: defaultAccount,
                    to = message.to.joinToString(", ") { formatAddress(it) },
                    cc = message.cc.joinToString(", ") { formatAddress(it) },
                    subject = originalSubject,
                    quoted = message.text ?: DraftStore.extractPlainBody(message),
                    inReplyTo = message.inReplyTo,
                    references = message.references,
                    replaceUid = replaceUid,
                    preloadedAttachments = preloadedAttachments
                )
                Mode.FORWARD -> {
                    val fwdSubj = if (originalSubject.startsWith("Fwd:", true) || originalSubject.startsWith("Fw:", true) || originalSubject.startsWith("转发：")) {
                        originalSubject
                    } else "Fwd: $originalSubject"
                    val headerNote = "\n\n—— 转发邮件 ——\n发件人：$fromStr\n时间：${Formatters.dateLong(message.date)}\n主题：$originalSubject\n\n$plainBody\n"
                    ReplyDraft(
                        mode = Mode.FORWARD,
                        accountId = message.accountId ?: defaultAccount,
                        to = "",
                        subject = fwdSubj,
                        quoted = headerNote,
                        preloadedAttachments = preloadedAttachments
                    )
                }
                Mode.REPLY_ALL -> {
                    val replySubj = if (originalSubject.startsWith("Re:", true) || originalSubject.startsWith("回复：")) originalSubject else "Re: $originalSubject"
                    val selfEmail = message.email?.lowercase().orEmpty()
                    val primaryTo = message.from.firstOrNull()?.address?.lowercase().orEmpty()
                    val seen = mutableSetOf<String>().apply {
                        if (selfEmail.isNotBlank()) add(selfEmail)
                        if (primaryTo.isNotBlank()) add(primaryTo)
                    }
                    val ccList = (message.to + message.cc).mapNotNull { item ->
                        val addr = item.address?.trim().orEmpty()
                        if (addr.isBlank() || !seen.add(addr.lowercase())) null else formatAddress(item)
                    }.joinToString(", ")
                    ReplyDraft(
                        mode = Mode.REPLY_ALL,
                        accountId = message.accountId ?: defaultAccount,
                        to = fromStr,
                        cc = ccList,
                        subject = replySubj,
                        quoted = "\n\n—— 原邮件 ——\n$plainBody\n",
                        inReplyTo = message.messageId ?: message.inReplyTo,
                        references = refs
                    )
                }
                else -> {
                    val replySubj = if (originalSubject.startsWith("Re:", true) || originalSubject.startsWith("回复：")) originalSubject else "Re: $originalSubject"
                    ReplyDraft(
                        mode = Mode.REPLY,
                        accountId = message.accountId ?: defaultAccount,
                        to = fromStr,
                        subject = replySubj,
                        quoted = "\n\n—— 原邮件 ——\n$plainBody\n",
                        inReplyTo = message.messageId ?: message.inReplyTo,
                        references = refs
                    )
                }
            }
        }
    }
}

/** 已选待上传附件（发送时才读取内容做 base64）。 */
data class PickedAttachment(
    val uri: Uri? = null,
    val filename: String,
    val contentType: String,
    val size: Long,
    val base64Content: String? = null
)
