package com.youhui.mail.ui.detail

import android.content.Intent
import android.util.Base64
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Reply
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Translate
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.youhui.mail.data.remote.dto.AttachmentMetaDto
import com.youhui.mail.data.remote.dto.FolderDto
import com.youhui.mail.data.remote.dto.MessageDto
import com.youhui.mail.data.remote.dto.SendAttachmentReq
import com.youhui.mail.data.remote.dto.TranslationReq
import com.youhui.mail.data.remote.readableMessage
import com.youhui.mail.data.repository.toUserMessage
import com.youhui.mail.di.ServiceLocator
import com.youhui.mail.ui.compose.DraftStore
import com.youhui.mail.ui.compose.ReplyDraft
import com.youhui.mail.util.Formatters
import com.youhui.mail.util.I18n
import com.youhui.mail.util.t
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

private val translateLanguageLabels = listOf(
    "zh" to "简体中文",
    "zh-TW" to "繁體中文",
    "en" to "English",
    "ja" to "日本語",
    "ko" to "한국어"
)

/** 邮件详情：回复/回复全部/带附件转发/草稿续编/多语言翻译/归档垃圾移动删除。 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun MessageDetailScreen(
    serviceLocator: ServiceLocator,
    accountId: String,
    uid: Long,
    folder: String,
    onBack: () -> Unit,
    onOpenCompose: (ReplyDraft) -> Unit,
    onAi: (String) -> Unit,
    onOpenTranslationSettings: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val clipboard = LocalClipboardManager.current
    var message by remember { mutableStateOf<MessageDto?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(true) }
    var aiMenuOpen by remember { mutableStateOf(false) }
    var moreMenuOpen by remember { mutableStateOf(false) }
    var translateLangMenu by remember { mutableStateOf(false) }
    var targetLang by remember { mutableStateOf(serviceLocator.tokenStore.translationTargetLang) }
    var translating by remember { mutableStateOf(false) }
    var translation by remember { mutableStateOf<String?>(null) }
    var translationProvider by remember { mutableStateOf("") }
    var translationError by remember { mutableStateOf<String?>(null) }
    var translationNeedsConfig by remember { mutableStateOf(false) }
    var translationTruncated by remember { mutableStateOf(false) }
    var downloading by remember { mutableStateOf<String?>(null) }
    var loadingAttachments by remember { mutableStateOf(false) }
    var detailRetry by remember { mutableStateOf(0) }
    var cidHtml by remember { mutableStateOf<String?>(null) }
    var referencedInlineIndices by remember { mutableStateOf<Set<Int>>(emptySet()) }
    var confirmAction by remember { mutableStateOf<String?>(null) }
    var showMoveDialog by remember { mutableStateOf(false) }
    var accountFolders by remember { mutableStateOf<List<FolderDto>>(emptyList()) }

    LaunchedEffect(accountId, uid, folder, detailRetry) {
        cidHtml = null
        referencedInlineIndices = emptySet()
        translating = false; translation = null; translationProvider = ""
        translationError = null; translationNeedsConfig = false; translationTruncated = false
        try {
            val dto = serviceLocator.mailRepository().message(accountId, uid, folder)
            message = dto
            loading = false
            serviceLocator.mailCache.saveDetail(dto, accountId, uid, folder)
            val rawHtml = dto.html.orEmpty()
            if (rawHtml.contains(CID_MARKER)) {
                val result = resolveCidImages(serviceLocator, dto, accountId, uid, folder)
                cidHtml = result.html
                referencedInlineIndices = result.embeddedIndices
                if (result.failed > 0) {
                    snackbar.showSnackbar(t("部分内嵌图片未能加载（${result.failed} 张）。"))
                }
            }
        } catch (e: Exception) {
            val cached = serviceLocator.mailCache.cachedDetail(accountId, uid, folder)
            if (cached != null) {
                message = cached
                snackbar.showSnackbar(t("离线缓存：无法连接服务器，显示最近一次已读内容。"))
            } else {
                error = e.toUserMessage() + when (e) {
                    is retrofit2.HttpException -> "（HTTP ${e.code()}）"
                    else -> "（${e.javaClass.simpleName}）"
                }
            }
        } finally {
            loading = false
        }
    }

    LaunchedEffect(error) {
        error?.let { snackbar.showSnackbar(it); error = null }
    }

    fun normalizeTranslationSpacing(value: String): String = value
        .replace("\r\n", "\n")
        .replace('\u00a0', ' ')
        .split('\n').joinToString("\n") { it.trimEnd() }
        .replace(Regex("\\n{3,}"), "\n\n")
        .trim()

    fun translateCurrent(langCode: String = targetLang) {
        val detail = message ?: return
        if (translating) return
        val source = DraftStore.extractPlainBody(detail)
        if (source.isEmpty()) {
            scope.launch { snackbar.showSnackbar(t("这封邮件没有可翻译的正文。")) }
            return
        }
        scope.launch {
            translating = true
            translationError = null
            translationNeedsConfig = false
            translation = null
            try {
                val config = serviceLocator.api().translationConfig()
                if (!config.configured) {
                    translationNeedsConfig = true
                    translationError = "尚未配置翻译服务，请先在设置 → 邮件翻译中填写并保存凭据。"
                    return@launch
                }
                val limit = 12_000
                translationTruncated = source.length > limit
                val result = serviceLocator.api().translate(TranslationReq(source.take(limit), langCode))
                val text = normalizeTranslationSpacing(result.translation)
                if (text.isBlank()) {
                    translationError = "翻译服务没有返回译文。"
                } else {
                    translation = text
                    translationProvider = result.provider
                }
            } catch (e: Exception) {
                translationError = e.readableMessage()
            } finally {
                translating = false
            }
        }
    }

    fun openComposeMode(mode: ReplyDraft.Mode) {
        val detail = message ?: return
        if (mode != ReplyDraft.Mode.FORWARD && mode != ReplyDraft.Mode.EDIT_DRAFT) {
            onOpenCompose(ReplyDraft.fromMessage(detail, accountId, mode))
            return
        }
        val nonInline = detail.attachments.filterNot { it.inline }
        if (nonInline.isEmpty()) {
            onOpenCompose(ReplyDraft.fromMessage(detail, accountId, mode, replaceUid = if (mode == ReplyDraft.Mode.EDIT_DRAFT) uid else null))
            return
        }
        loadingAttachments = true
        scope.launch {
            val loaded = mutableListOf<SendAttachmentReq>()
            var totalBytes = 0L
            withContext(Dispatchers.IO) {
                for (att in nonInline.take(10)) {
                    if (att.size > 15L * 1024 * 1024 || totalBytes + att.size > 18L * 1024 * 1024) continue
                    runCatching {
                        val file = serviceLocator.mailRepository().fetchAttachmentToCache(accountId, uid, folder, att.index, context.cacheDir, att.filename)
                        val bytes = file.readBytes()
                        totalBytes += bytes.size
                        loaded += SendAttachmentReq(att.filename, att.contentType, Base64.encodeToString(bytes, Base64.NO_WRAP))
                    }
                }
            }
            loadingAttachments = false
            onOpenCompose(ReplyDraft.fromMessage(detail, accountId, mode, loaded, if (mode == ReplyDraft.Mode.EDIT_DRAFT) uid else null))
        }
    }

    fun executeAction(act: String, destinationFolder: String? = null) {
        scope.launch {
            try {
                serviceLocator.mailRepository().messageAction(accountId, uid, folder, act, destinationFolder)
                if (act in setOf("archive", "delete", "spam", "move")) {
                    serviceLocator.mailCache.removeItem(accountId, uid, folder)
                    onBack()
                } else {
                    snackbar.showSnackbar(
                        when (act) {
                            "unread" -> t("已标为未读")
                            "star" -> t("已加星标")
                            else -> t("已完成")
                        }
                    )
                }
            } catch (e: Exception) {
                snackbar.showSnackbar(e.toUserMessage())
            }
        }
    }

    fun openMovePicker() {
        showMoveDialog = true
        scope.launch {
            accountFolders = runCatching { serviceLocator.mailRepository().folders(accountId).folders }.getOrDefault(emptyList())
        }
    }

    fun shareFile(path: String) {
        try {
            val file = java.io.File(path)
            val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "application/octet-stream"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(Intent.createChooser(intent, "打开附件"))
        } catch (e: Exception) {
            scope.launch { snackbar.showSnackbar("无法打开附件：${e.localizedMessage ?: "未知错误"}") }
        }
    }

    fun download(attachment: AttachmentMetaDto) {
        if (downloading != null) return
        downloading = attachment.filename
        scope.launch {
            try {
                val file = serviceLocator.mailRepository()
                    .fetchAttachmentToCache(accountId, uid, folder, attachment.index, context.cacheDir, attachment.filename)
                shareFile(file.absolutePath)
            } catch (e: Exception) {
                snackbar.showSnackbar(e.toUserMessage())
            } finally {
                downloading = null
            }
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                title = { Text(message?.subject ?: t("邮件详情"), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = t("返回"))
                    }
                },
                actions = {
                    if (message != null) {
                        if (folder == "Drafts") {
                            IconButton(onClick = { openComposeMode(ReplyDraft.Mode.EDIT_DRAFT) }, enabled = !loadingAttachments) {
                                Icon(Icons.Filled.Edit, contentDescription = t("继续编辑草稿"))
                            }
                        }
                        IconButton(onClick = { translateCurrent() }, enabled = !translating) {
                            Icon(Icons.Filled.Translate, contentDescription = t("翻译邮件"))
                        }
                        Box {
                            IconButton(onClick = { aiMenuOpen = true }) {
                                Icon(Icons.Filled.AutoAwesome, contentDescription = t("AI 助手"))
                            }
                            DropdownMenu(expanded = aiMenuOpen, onDismissRequest = { aiMenuOpen = false }) {
                                DropdownMenuItem(text = { Text(t("AI 解释这封邮件")) }, onClick = { aiMenuOpen = false; onAi("explain") })
                                DropdownMenuItem(text = { Text(t("AI 起草回复")) }, onClick = { aiMenuOpen = false; onAi("reply") })
                            }
                        }
                        IconButton(onClick = { openComposeMode(ReplyDraft.Mode.REPLY) }, enabled = !loadingAttachments) {
                            Icon(Icons.AutoMirrored.Filled.Reply, contentDescription = t("回复"))
                        }
                        Box {
                            IconButton(onClick = { moreMenuOpen = true }, enabled = !loadingAttachments) {
                                Icon(Icons.Filled.MoreVert, contentDescription = t("更多操作"))
                            }
                            DropdownMenu(expanded = moreMenuOpen, onDismissRequest = { moreMenuOpen = false }) {
                                DropdownMenuItem(text = { Text(t("回复全部")) }, onClick = { moreMenuOpen = false; openComposeMode(ReplyDraft.Mode.REPLY_ALL) })
                                DropdownMenuItem(text = { Text(t("转发")) }, onClick = { moreMenuOpen = false; openComposeMode(ReplyDraft.Mode.FORWARD) })
                                DropdownMenuItem(text = { Text(t("标为未读")) }, onClick = { moreMenuOpen = false; executeAction("unread") })
                                DropdownMenuItem(text = { Text(t("归档")) }, onClick = { moreMenuOpen = false; confirmAction = "archive" })
                                DropdownMenuItem(text = { Text(t("标记为垃圾邮件")) }, onClick = { moreMenuOpen = false; confirmAction = "spam" })
                                DropdownMenuItem(text = { Text(t("移动到文件夹")) }, onClick = { moreMenuOpen = false; openMovePicker() })
                                DropdownMenuItem(
                                    text = { Text(if (folder == "Trash") t("彻底删除") else t("移到垃圾箱")) },
                                    onClick = { moreMenuOpen = false; confirmAction = "delete" }
                                )
                            }
                        }
                    }
                }
            )
        }
    ) { padding ->
        val current = message
        Column(
            modifier = Modifier.padding(padding).fillMaxSize().verticalScroll(rememberScrollState())
        ) {
            if (loading || loadingAttachments) {
                Column(
                    Modifier.fillMaxWidth().padding(top = 64.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    CircularProgressIndicator(Modifier.size(36.dp))
                    Spacer(Modifier.height(12.dp))
                    Text(if (loadingAttachments) t("正在加载附件…") else t("正在加载邮件…"), style = MaterialTheme.typography.bodyMedium)
                }
            } else if (current != null) {
                MessageMeta(current)
                val verificationCode = current.verificationCode?.takeIf { it.isNotBlank() }
                if (verificationCode != null) {
                    Card(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)) {
                        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(t("检测到验证码"), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Text(verificationCode, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                            }
                            TextButton(onClick = {
                                clipboard.setText(AnnotatedString(verificationCode))
                                scope.launch { snackbar.showSnackbar(t("验证码已复制")) }
                            }) { Text(t("复制验证码")) }
                        }
                    }
                }
                HorizontalDivider(Modifier.padding(vertical = 4.dp))
                MailBodyWebView(
                    html = cidHtml ?: current.html.orEmpty(),
                    text = current.text.orEmpty(),
                    serverUrl = serviceLocator.tokenStore.serverUrl.orEmpty(),
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp)
                )

                if (translating || translation != null || translationError != null) {
                    HorizontalDivider(Modifier.padding(vertical = 8.dp))
                    Card(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
                        Column(Modifier.padding(12.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    translateLanguageLabels.firstOrNull { it.first == targetLang }?.second ?: t("译文"),
                                    style = MaterialTheme.typography.titleSmall,
                                    modifier = Modifier.weight(1f)
                                )
                                Box {
                                    TextButton(onClick = { translateLangMenu = true }, enabled = !translating) {
                                        Text(t("切换语言"))
                                    }
                                    DropdownMenu(expanded = translateLangMenu, onDismissRequest = { translateLangMenu = false }) {
                                        translateLanguageLabels.forEach { (code, label) ->
                                            DropdownMenuItem(
                                                text = { Text(label) },
                                                onClick = {
                                                    translateLangMenu = false
                                                    targetLang = code
                                                    serviceLocator.tokenStore.translationTargetLang = code
                                                    translateCurrent(code)
                                                }
                                            )
                                        }
                                    }
                                }
                                if (translation != null) {
                                    TextButton(onClick = { clipboard.setText(AnnotatedString(translation.orEmpty())) }) {
                                        Text(t("复制"))
                                    }
                                }
                            }
                            when {
                                translating -> Row(verticalAlignment = Alignment.CenterVertically) {
                                    CircularProgressIndicator(Modifier.size(14.dp))
                                    Spacer(Modifier.size(8.dp))
                                    Text(t("正在翻译…"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                translationError != null -> Column {
                                    Text(translationError.orEmpty(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                                    if (translationNeedsConfig) {
                                        TextButton(onClick = onOpenTranslationSettings) { Text(t("打开翻译设置")) }
                                    }
                                }
                                else -> Column {
                                    Text(translation.orEmpty(), style = MaterialTheme.typography.bodyMedium)
                                    Spacer(Modifier.height(6.dp))
                                    Text(
                                        buildString {
                                            if (translationTruncated) append("邮件较长，本次仅发送前 12,000 个字符；")
                                            append("由${translationProviderLabel(translationProvider)}生成，请核对译文中的日期、金额和专有名词。")
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                }
                val visibleAttachments = current.attachments.filterNot { it.index in referencedInlineIndices }
                if (visibleAttachments.isNotEmpty()) {
                    HorizontalDivider(Modifier.padding(vertical = 8.dp))
                    Text("${t("附件（")}${visibleAttachments.size})", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(horizontal = 12.dp))
                    FlowRow(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        visibleAttachments.forEach { attachment ->
                            AttachmentChip(attachment, downloading, downloading == null) { download(attachment) }
                        }
                    }
                    Spacer(Modifier.height(16.dp))
                }
            } else if (error != null) {
                Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(error ?: "", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                    Spacer(Modifier.height(12.dp))
                    OutlinedButton(onClick = { error = null; loading = true; message = null; detailRetry++ }) { Text(t("重试")) }
                }
            }
        }
    }

    confirmAction?.let { act ->
        val title = when (act) {
            "archive" -> t("归档这封邮件？")
            "spam" -> t("标记为垃圾邮件？")
            else -> if (folder == "Trash") t("彻底删除这封邮件？") else t("移到垃圾箱？")
        }
        AlertDialog(
            onDismissRequest = { confirmAction = null },
            title = { Text(title) },
            text = {
                Text(
                    when (act) {
                        "archive" -> t("邮件会移动到此邮箱的归档文件夹。")
                        "spam" -> t("邮件会移动到此邮箱的“垃圾邮件”文件夹。")
                        else -> if (folder == "Trash") t("此邮件已在“已删除”文件夹中，删除后无法恢复。") else t("邮件会移到此邮箱的“已删除”文件夹。")
                    }
                )
            },
            confirmButton = {
                TextButton(onClick = { confirmAction = null; executeAction(act) }) { Text(t("确认")) }
            },
            dismissButton = { TextButton(onClick = { confirmAction = null }) { Text(t("取消")) } }
        )
    }

    if (showMoveDialog) {
        val corePaths = listOf("INBOX", "Archive", "Spam", "Trash", "Sent", "Drafts")
        val allPaths = (corePaths + accountFolders.map { it.path }).distinct()
        AlertDialog(
            onDismissRequest = { showMoveDialog = false },
            title = { Text(t("移动到文件夹")) },
            text = {
                Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                    allPaths.filter { it != folder }.forEach { path ->
                        DropdownMenuItem(
                            text = { Text(path) },
                            leadingIcon = { Icon(Icons.Filled.Folder, contentDescription = null, modifier = Modifier.size(18.dp)) },
                            onClick = { showMoveDialog = false; executeAction("move", path) }
                        )
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { showMoveDialog = false }) { Text(t("取消")) } }
        )
    }
}

private fun translationProviderLabel(provider: String): String = when (provider) {
    "niutrans" -> "小牛翻译"
    "google" -> "Google Cloud Translation"
    "azure" -> "Azure Translator"
    else -> "专用翻译 API"
}

@Composable
private fun MessageMeta(message: MessageDto) {
    var expanded by remember { mutableStateOf(false) }
    val sender = message.from.firstOrNull()
    val senderName = sender?.name?.takeIf { it.isNotBlank() } ?: sender?.address ?: "未知发件人"
    val senderAddress = sender?.address?.takeIf { it.isNotBlank() && it != senderName }
    val dateText = Formatters.friendly(message.date)

    Column(Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
        Text(message.subject.orEmpty().ifBlank { "(无主题)" }, style = MaterialTheme.typography.titleLarge, modifier = Modifier.fillMaxWidth())
        Spacer(Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier.size(40.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primaryContainer)
            ) {
                Text(senderName.trim().take(1).uppercase(), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onPrimaryContainer)
            }
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(senderName, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
                if (senderAddress != null) {
                    Text(senderAddress, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                val recipientsLine = buildString {
                    append("收件人：")
                    append(formatAddresses(message.to))
                    if (message.cc.isNotEmpty()) {
                        append("\n抄送：")
                        append(formatAddresses(message.cc))
                    }
                }
                Text(
                    recipientsLine,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = if (expanded) Int.MAX_VALUE else 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.fillMaxWidth().padding(top = 2.dp).clickable { expanded = !expanded }
                )
            }
            Spacer(Modifier.width(8.dp))
            Text(dateText, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun AttachmentChip(attachment: AttachmentMetaDto, downloading: String?, enabled: Boolean, onClick: () -> Unit) {
    AssistChip(
        onClick = onClick,
        enabled = enabled,
        leadingIcon = { Icon(Icons.Filled.AttachFile, contentDescription = null, modifier = Modifier.size(16.dp)) },
        label = {
            Column {
                Text(attachment.filename, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(if (downloading == attachment.filename) "下载中…" else formatSize(attachment.size), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    )
}

private fun formatAddresses(list: List<com.youhui.mail.data.remote.dto.AddressDto>): String =
    list.joinToString(", ") { it.name?.takeIf { n -> n.isNotBlank() } ?: it.address ?: "" }.ifBlank { "-" }

private fun formatSize(bytes: Long): String = when {
    bytes >= 1024 * 1024 -> String.format(Locale.US, "%.1f MB", bytes / 1024.0 / 1024.0)
    bytes >= 1024 -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
    else -> "$bytes B"
}

private const val CID_MARKER = "data-cid-src=\""
private const val CID_MAX_PER_IMAGE = 8L * 1024 * 1024
private const val CID_MAX_TOTAL = 20L * 1024 * 1024
private const val CID_MAX_COUNT = 20

private data class CidResult(val html: String, val failed: Int, val embeddedIndices: Set<Int> = emptySet())

private fun normalizeCid(raw: String?): String {
    var value = raw?.trim().orEmpty()
    if (value.startsWith("cid:", ignoreCase = true)) value = value.substring(4)
    value = value.removePrefix("<").removeSuffix(">").trim()
    if (value.isEmpty()) return ""
    return try {
        java.net.URLDecoder.decode(value, "UTF-8").lowercase()
    } catch (_: Exception) {
        value.lowercase()
    }
}

private suspend fun resolveCidImages(
    serviceLocator: ServiceLocator,
    dto: MessageDto,
    accountId: String,
    uid: Long,
    folder: String
): CidResult {
    val html = dto.html.orEmpty()
    val regex = Regex("data-cid-src=\"([^\"]+)\"")
    val referenced = regex.findAll(html).map { it.groupValues[1] }.distinct().take(CID_MAX_COUNT).toList()
    if (referenced.isEmpty()) return CidResult(html, 0)
    val repository = serviceLocator.mailRepository()
    val resolved = mutableMapOf<String, String>()
    val embeddedIndices = mutableSetOf<Int>()
    var totalBytes = 0L
    var failed = 0
    for (rawCid in referenced) {
        val key = normalizeCid(rawCid)
        if (key.isBlank()) continue
        val target = dto.attachments.firstOrNull { it.inline && normalizeCid(it.contentId) == key } ?: continue
        if (totalBytes >= CID_MAX_TOTAL) break
        val pair = repository.inlineImage(accountId, uid, folder, target.index)
        if (pair == null) { failed++; continue }
        val (bytes, mime) = pair
        if (bytes.size > CID_MAX_PER_IMAGE) { failed++; continue }
        totalBytes += bytes.size
        resolved[rawCid] = "data:$mime;base64," + android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
        embeddedIndices.add(target.index)
    }
    val replaced = regex.replace(html) { match ->
        resolved[match.groupValues[1]]?.let { "src=\"$it\"" } ?: match.value
    }
    return CidResult(replaced, failed, embeddedIndices)
}
