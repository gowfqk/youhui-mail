package com.youhui.mail.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.youhui.mail.data.remote.dto.AccountFormReq
import com.youhui.mail.data.remote.dto.AccountUpdateReq
import com.youhui.mail.data.remote.dto.PresetDto
import com.youhui.mail.data.remote.dto.SignaturesDto
import com.youhui.mail.data.repository.toUserMessage
import com.youhui.mail.di.ServiceLocator
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

data class AccountEditState(
    val editAccountId: String? = null,
    val loading: Boolean = false,
    val isOAuth: Boolean = false,
    val presets: Map<String, PresetDto> = emptyMap(),
    val presetKey: String = "custom",
    val email: String = "",
    val username: String = "",
    val password: String = "",
    val label: String = "",
    val signature: String = "",
    val imapHost: String = "",
    val imapPort: String = "993",
    val imapSecure: Boolean = true,
    val smtpHost: String = "",
    val smtpPort: String = "465",
    val smtpSecure: Boolean = true,
    val testing: Boolean = false,
    val saving: Boolean = false,
    val error: String? = null,
    val info: String? = null,
    val saved: Boolean = false
)

/** 添加或编辑邮箱账户：预设填充 IMAP/SMTP，支持测试连接、更新配置与账户签名。 */
class AccountEditViewModel(
    private val locator: ServiceLocator,
    private val editAccountId: String? = null
) : ViewModel() {

    private val _state = MutableStateFlow(AccountEditState(editAccountId = editAccountId, loading = editAccountId != null))
    val state: StateFlow<AccountEditState> = _state

    init {
        viewModelScope.launch {
            runCatching { locator.api().presets() }.onSuccess { result ->
                _state.value = _state.value.copy(presets = result.presets)
            }
            if (!editAccountId.isNullOrBlank()) {
                try {
                    val detail = locator.api().getAccount(editAccountId).account
                    val sigs = runCatching { locator.api().signatures().signatures }.getOrDefault(emptyMap())
                    _state.value = _state.value.copy(
                        loading = false,
                        isOAuth = detail.authType == "oauth",
                        presetKey = detail.provider.ifBlank { "custom" },
                        email = detail.email,
                        username = detail.username,
                        label = detail.label.orEmpty(),
                        signature = sigs[editAccountId].orEmpty(),
                        imapHost = detail.imapHost,
                        imapPort = detail.imapPort.toString(),
                        imapSecure = detail.imapSecure,
                        smtpHost = detail.smtpHost,
                        smtpPort = detail.smtpPort.toString(),
                        smtpSecure = detail.smtpSecure
                    )
                } catch (e: Exception) {
                    _state.value = _state.value.copy(loading = false, error = e.toUserMessage())
                }
            }
        }
    }

    fun selectPreset(key: String) {
        val preset = _state.value.presets[key]
        _state.value = if (preset == null) {
            _state.value.copy(presetKey = "custom")
        } else {
            _state.value.copy(
                presetKey = key,
                imapHost = preset.imapHost,
                imapPort = preset.imapPort.toString(),
                imapSecure = preset.imapSecure,
                smtpHost = preset.smtpHost,
                smtpPort = preset.smtpPort.toString(),
                smtpSecure = preset.smtpSecure
            )
        }
    }

    fun update(
        email: String? = null,
        username: String? = null,
        password: String? = null,
        label: String? = null,
        signature: String? = null,
        imapHost: String? = null,
        imapPort: String? = null,
        imapSecure: Boolean? = null,
        smtpHost: String? = null,
        smtpPort: String? = null,
        smtpSecure: Boolean? = null
    ) {
        val s = _state.value
        _state.value = s.copy(
            email = email ?: s.email,
            username = username ?: s.username,
            password = password ?: s.password,
            label = label ?: s.label,
            signature = signature ?: s.signature,
            imapHost = imapHost ?: s.imapHost,
            imapPort = imapPort ?: s.imapPort,
            imapSecure = imapSecure ?: s.imapSecure,
            smtpHost = smtpHost ?: s.smtpHost,
            smtpPort = smtpPort ?: s.smtpPort,
            smtpSecure = smtpSecure ?: s.smtpSecure
        )
    }

    private fun buildCreateRequest(requirePassword: Boolean): AccountFormReq? {
        val s = _state.value
        val imapPort = s.imapPort.trim().toIntOrNull()
        val smtpPort = s.smtpPort.trim().toIntOrNull()
        if (s.email.isBlank()) { _state.value = s.copy(error = "请填写邮箱地址。"); return null }
        if (requirePassword && s.password.isBlank()) { _state.value = s.copy(error = "请填写邮箱密码或应用专用密码。"); return null }
        if (s.imapHost.isBlank() || s.smtpHost.isBlank()) { _state.value = s.copy(error = "请填写 IMAP 与 SMTP 服务器地址。"); return null }
        if (imapPort == null || imapPort !in 1..65535 || smtpPort == null || smtpPort !in 1..65535) {
            _state.value = s.copy(error = "端口必须是 1 到 65535 之间的整数。"); return null
        }
        return AccountFormReq(
            email = s.email.trim(),
            username = s.username.trim().takeIf { it.isNotBlank() },
            password = s.password,
            label = s.label.trim().takeIf { it.isNotBlank() },
            provider = if (s.presetKey == "custom") "custom" else s.presetKey,
            imapHost = s.imapHost.trim(),
            imapPort = imapPort,
            imapSecure = s.imapSecure,
            smtpHost = s.smtpHost.trim(),
            smtpPort = smtpPort,
            smtpSecure = s.smtpSecure
        )
    }

    fun test() {
        val s = _state.value
        if (s.testing || s.saving || s.isOAuth) return
        val request = buildCreateRequest(requirePassword = true) ?: return
        _state.value = s.copy(testing = true, error = null, info = null)
        viewModelScope.launch {
            try {
                val result = locator.api().testAccount(request)
                _state.value = _state.value.copy(testing = false, info = result.message ?: "连接验证通过。")
            } catch (e: retrofit2.HttpException) {
                val msg = runCatching { com.youhui.mail.data.remote.parseApiError(e.response()?.errorBody()?.string()) }.getOrNull()
                _state.value = _state.value.copy(testing = false, error = msg ?: e.toUserMessage())
            } catch (e: Exception) {
                _state.value = _state.value.copy(testing = false, error = e.toUserMessage())
            }
        }
    }

    fun save() {
        val s = _state.value
        if (s.testing || s.saving) return
        viewModelScope.launch {
            if (!s.editAccountId.isNullOrBlank()) {
                val imapPort = s.imapPort.trim().toIntOrNull()
                val smtpPort = s.smtpPort.trim().toIntOrNull()
                if (!s.isOAuth && (imapPort == null || imapPort !in 1..65535 || smtpPort == null || smtpPort !in 1..65535)) {
                    _state.value = s.copy(error = "端口必须是 1 到 65535 之间的整数。")
                    return@launch
                }
                _state.value = s.copy(saving = true, error = null, info = null)
                try {
                    val req = if (s.isOAuth) {
                        AccountUpdateReq(label = s.label.trim().ifBlank { s.email })
                    } else {
                        AccountUpdateReq(
                            label = s.label.trim().ifBlank { s.email },
                            username = s.username.trim().ifBlank { s.email },
                            password = s.password.takeIf { it.isNotEmpty() },
                            provider = s.presetKey,
                            imapHost = s.imapHost.trim(),
                            imapPort = imapPort,
                            imapSecure = s.imapSecure,
                            smtpHost = s.smtpHost.trim(),
                            smtpPort = smtpPort,
                            smtpSecure = s.smtpSecure
                        )
                    }
                    val res = locator.api().updateAccount(s.editAccountId, req)
                    saveSignature(s.editAccountId, s.signature)
                    _state.value = _state.value.copy(saving = false, info = res.message ?: "邮箱配置已更新。", saved = true)
                } catch (e: retrofit2.HttpException) {
                    val msg = runCatching { com.youhui.mail.data.remote.parseApiError(e.response()?.errorBody()?.string()) }.getOrNull()
                    _state.value = _state.value.copy(saving = false, error = msg ?: e.toUserMessage())
                } catch (e: Exception) {
                    _state.value = _state.value.copy(saving = false, error = e.toUserMessage())
                }
            } else {
                val request = buildCreateRequest(requirePassword = true) ?: return@launch
                _state.value = s.copy(saving = true, error = null, info = null)
                try {
                    val result = locator.api().createAccount(request)
                    val matchedId = runCatching {
                        locator.api().accounts().accounts.firstOrNull { it.email.equals(request.email, ignoreCase = true) }?.id
                    }.getOrNull()
                    if (matchedId != null && s.signature.isNotBlank()) saveSignature(matchedId, s.signature)
                    _state.value = _state.value.copy(saving = false, info = result.message ?: "邮箱已连接。", saved = true)
                } catch (e: retrofit2.HttpException) {
                    val msg = runCatching { com.youhui.mail.data.remote.parseApiError(e.response()?.errorBody()?.string()) }.getOrNull()
                    _state.value = _state.value.copy(saving = false, error = msg ?: e.toUserMessage())
                } catch (e: Exception) {
                    _state.value = _state.value.copy(saving = false, error = e.toUserMessage())
                }
            }
        }
    }

    private suspend fun saveSignature(accountId: String, signatureText: String) {
        runCatching {
            val current = locator.api().signatures().signatures.toMutableMap()
            val clean = signatureText.trim()
            if (clean.isEmpty()) current.remove(accountId) else current[accountId] = clean.take(2000)
            locator.api().updateSignatures(SignaturesDto(current))
        }
    }

    fun clearMessages() {
        _state.value = _state.value.copy(error = null, info = null)
    }

    class Factory(
        private val locator: ServiceLocator,
        private val editAccountId: String? = null
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T = AccountEditViewModel(locator, editAccountId) as T
    }
}
