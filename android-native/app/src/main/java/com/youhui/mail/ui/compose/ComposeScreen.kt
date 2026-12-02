package com.youhui.mail.ui.compose

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.youhui.mail.di.ServiceLocator
import com.youhui.mail.util.t
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 写信 / 回复 / 全部回复 / 转发 / 草稿 / 定时发送。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ComposeScreen(
    serviceLocator: ServiceLocator,
    onFinished: () -> Unit
) {
    val context = LocalContext.current
    val viewModel: ComposeViewModel = viewModel(
        factory = ComposeViewModel.Factory(serviceLocator.mailRepository(), serviceLocator.tokenStore)
    )
    val state by viewModel.state.collectAsState()
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    var accountMenu by remember { mutableStateOf(false) }
    var showSchedulePicker by remember { mutableStateOf(false) }
    var showScheduledQueue by remember { mutableStateOf(false) }
    var retryScheduledId by remember { mutableStateOf<Long?>(null) }

    LaunchedEffect(Unit) { viewModel.bindDraft(context) }
    LaunchedEffect(state.error) {
        state.error?.let { snackbar.showSnackbar(it); viewModel.clearError() }
    }
    LaunchedEffect(state.notice) {
        state.notice?.let { snackbar.showSnackbar(t(it)); viewModel.clearNotice() }
    }

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris ->
        uris.forEach { uri -> viewModel.addAttachment(context, uri) }
    }

    val titleText = when (state.reply?.mode) {
        ReplyDraft.Mode.REPLY -> t("回复")
        ReplyDraft.Mode.REPLY_ALL -> t("回复全部")
        ReplyDraft.Mode.FORWARD -> t("转发")
        ReplyDraft.Mode.EDIT_DRAFT -> t("编辑草稿")
        else -> t("写信")
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                title = { Text(titleText) },
                navigationIcon = {
                    IconButton(onClick = onFinished) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = t("返回")) }
                },
                actions = {
                    IconButton(
                        onClick = { viewModel.saveDraftToServer(context) },
                        enabled = !state.sending && !state.savingDraft
                    ) {
                        Icon(Icons.Filled.Save, contentDescription = t("存草稿"))
                    }
                    IconButton(
                        onClick = { showSchedulePicker = true },
                        enabled = !state.sending && !state.savingDraft && state.to.isNotBlank() && (state.subject.isNotBlank() || state.text.isNotBlank())
                    ) {
                        Icon(Icons.Filled.Schedule, contentDescription = t("定时发送"))
                    }
                    FilledIconButton(
                        onClick = {
                            if (!state.sending && !state.savingDraft) {
                                scope.launch {
                                    if (viewModel.sendFrom(context)) {
                                        snackbar.showSnackbar(t("邮件已发送。"))
                                        onFinished()
                                    }
                                }
                            }
                        },
                        enabled = !state.sending && !state.savingDraft && state.to.isNotBlank() && (state.subject.isNotBlank() || state.text.isNotBlank())
                    ) {
                        if (state.sending) CircularProgressIndicator(Modifier.width(22.dp).height(22.dp))
                        else Icon(Icons.AutoMirrored.Filled.Send, contentDescription = t("发送"))
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
        ) {
            if (state.sending || state.savingDraft) LinearProgressIndicator(Modifier.fillMaxWidth())
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(t("发件邮箱"), style = MaterialTheme.typography.labelLarge)
                Spacer(Modifier.width(12.dp))
                OutlinedButton(onClick = { accountMenu = true }, enabled = !state.sending && !state.savingDraft, modifier = Modifier.weight(1f)) {
                    Text(
                        state.accounts.firstOrNull { it.id == state.selectedAccountId }?.let { it.label ?: it.email }
                            ?: state.selectedAccountId ?: t("加载中…"),
                        maxLines = 1, overflow = TextOverflow.Ellipsis
                    )
                }
                Spacer(Modifier.width(8.dp))
                TextButton(onClick = { showScheduledQueue = true; viewModel.loadScheduled() }) {
                    Text(t("待发队列"))
                }
                DropdownMenu(expanded = accountMenu, onDismissRequest = { accountMenu = false }) {
                    state.accounts.forEach { account ->
                        DropdownMenuItem(
                            text = { Text(account.label ?: account.email ?: account.id) },
                            onClick = { accountMenu = false; viewModel.selectAccount(account.id) }
                        )
                    }
                }
            }
            OutlinedTextField(
                value = state.to,
                onValueChange = { viewModel.update(to = it) },
                label = { Text(t("收件人")) },
                placeholder = { Text("a@example.com, b@example.com") },
                singleLine = true,
                enabled = !state.sending && !state.savingDraft,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp)
            )
            OutlinedTextField(
                value = state.cc,
                onValueChange = { viewModel.update(cc = it) },
                label = { Text(t("抄送（可选）")) },
                singleLine = true,
                enabled = !state.sending && !state.savingDraft,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp)
            )
            OutlinedTextField(
                value = state.bcc,
                onValueChange = { viewModel.update(bcc = it) },
                label = { Text(t("密送（可选）")) },
                singleLine = true,
                enabled = !state.sending && !state.savingDraft,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp)
            )
            OutlinedTextField(
                value = state.subject,
                onValueChange = { viewModel.update(subject = it) },
                label = { Text(t("主题")) },
                singleLine = true,
                enabled = !state.sending && !state.savingDraft,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp)
            )
            OutlinedTextField(
                value = state.text,
                onValueChange = { viewModel.update(text = it) },
                label = { Text(t("正文")) },
                minLines = 8,
                enabled = !state.sending && !state.savingDraft,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp).height(240.dp)
            )
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("${t("附件")}（${state.attachments.size}/10）", style = MaterialTheme.typography.titleSmall)
                AssistChip(
                    onClick = { filePicker.launch("*/*") },
                    enabled = !state.sending && !state.savingDraft,
                    label = { Text(t("添加附件")) },
                    leadingIcon = { Icon(Icons.Filled.AttachFile, contentDescription = null, Modifier.width(18.dp)) }
                )
            }
            state.attachments.forEachIndexed { index, item ->
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("${item.filename} · ${formatSize(item.size)}", style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    IconButton(onClick = { viewModel.removeAttachment(index) }, enabled = !state.sending && !state.savingDraft) {
                        Text(t("移除"), style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }

    if (showSchedulePicker) {
        val defaultDelay = remember { SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(System.currentTimeMillis() + 60 * 60_000L)) }
        var customDateTime by remember { mutableStateOf(defaultDelay) }
        AlertDialog(
            onDismissRequest = { showSchedulePicker = false },
            title = { Text(t("定时发送")) },
            text = {
                Column {
                    Text(t("选择快捷延时或填写发送时间（yyyy-MM-dd HH:mm）："), style = MaterialTheme.typography.bodySmall)
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf("1小时后" to 3_600_000L, "明早8点" to -1L).forEach { (lbl, offset) ->
                            AssistChip(
                                onClick = {
                                    val target = if (offset > 0) System.currentTimeMillis() + offset else {
                                        java.util.Calendar.getInstance().apply {
                                            add(java.util.Calendar.DAY_OF_YEAR, 1)
                                            set(java.util.Calendar.HOUR_OF_DAY, 8)
                                            set(java.util.Calendar.MINUTE, 0)
                                            set(java.util.Calendar.SECOND, 0)
                                        }.timeInMillis
                                    }
                                    showSchedulePicker = false
                                    scope.launch {
                                        if (viewModel.scheduleAt(context, target)) {
                                            snackbar.showSnackbar(t("定时发送已安排。"))
                                            onFinished()
                                        }
                                    }
                                },
                                label = { Text(lbl) }
                            )
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = customDateTime,
                        onValueChange = { customDateTime = it },
                        label = { Text("yyyy-MM-dd HH:mm") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val parsed = runCatching { SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).parse(customDateTime.trim())?.time }.getOrNull()
                    if (parsed == null) {
                        scope.launch { snackbar.showSnackbar(t("日期格式应为 yyyy-MM-dd HH:mm")) }
                        return@TextButton
                    }
                    showSchedulePicker = false
                    scope.launch {
                        if (viewModel.scheduleAt(context, parsed)) {
                            snackbar.showSnackbar(t("定时发送已安排。"))
                            onFinished()
                        }
                    }
                }) { Text(t("确认排程")) }
            },
            dismissButton = { TextButton(onClick = { showSchedulePicker = false }) { Text(t("取消")) } }
        )
    }

    if (showScheduledQueue) {
        val df = remember { SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()) }
        AlertDialog(
            onDismissRequest = { showScheduledQueue = false },
            title = { Text(t("定时发送队列")) },
            text = {
                Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                    if (state.scheduledLoading) CircularProgressIndicator()
                    else if (state.scheduledItems.isEmpty()) Text(t("当前没有待发送的定时邮件。"), style = MaterialTheme.typography.bodySmall)
                    else {
                        state.scheduledItems.forEach { item ->
                            val status = item.effectiveStatus
                            val actionEnabled = !state.scheduledLoading && item.id !in state.scheduledActionIds
                            Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(item.subject.ifBlank { t("(无主题)") }, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text("${t("收件人：")}${item.to} · ${df.format(Date(item.sentAt ?: item.scheduledAt))}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    Text(t(when (status) {
                                        "sent" -> "已发送"
                                        "sending" -> "发送中…"
                                        "failed" -> "发送失败"
                                        "pending" -> "等待发送"
                                        else -> status
                                    }), style = MaterialTheme.typography.bodySmall)
                                    if (status == "failed" && item.lastError.isNotBlank()) {
                                        Text(item.lastError, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                                    }
                                }
                                if (status == "failed") {
                                    TextButton(onClick = { retryScheduledId = item.id }, enabled = actionEnabled) {
                                        Text(t("重试"))
                                    }
                                }
                                IconButton(
                                    onClick = { viewModel.cancelScheduled(item.id) },
                                    enabled = actionEnabled && status in setOf("pending", "failed")
                                ) {
                                    Icon(Icons.Filled.Delete, contentDescription = t("取消定时"))
                                }
                            }
                            HorizontalDivider()
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showScheduledQueue = false }) { Text(t("关闭")) } }
        )
    }

    retryScheduledId?.let { id ->
        AlertDialog(
            onDismissRequest = { retryScheduledId = null },
            title = { Text(t("确认重试定时邮件")) },
            text = { Text(t("上次发送的 SMTP 回执可能不确定，邮件可能已经送达。重试可能导致收件人收到重复邮件，是否继续？")) },
            confirmButton = {
                TextButton(onClick = {
                    retryScheduledId = null
                    viewModel.retryScheduled(id)
                }) { Text(t("确认重试")) }
            },
            dismissButton = { TextButton(onClick = { retryScheduledId = null }) { Text(t("取消")) } }
        )
    }
}

private fun formatSize(bytes: Long): String = when {
    bytes >= 1024 * 1024 -> String.format(Locale.US, "%.1f MB", bytes / 1024.0 / 1024.0)
    bytes >= 1024 -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
    else -> "$bytes B"
}
