package com.youhui.mail.ui.devices

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.youhui.mail.data.remote.parseApiError
import com.youhui.mail.data.remote.dto.UnifiedSessionDto
import com.youhui.mail.data.repository.AuthRepository
import com.youhui.mail.data.repository.toUserMessage
import com.youhui.mail.di.ServiceLocator
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

data class DevicesUiState(
    val loading: Boolean = false,
    val sessions: List<UnifiedSessionDto> = emptyList(),
    val currentDeviceId: String = "",
    val fcmTokenPresent: Boolean = false,
    val busy: Boolean = false,
    val error: String? = null,
    val info: String? = null,
    val revokedSelf: Boolean = false
)

/** 安全与设备管理：全部 Web/移动端会话查看、吊销与工作台密码修改。 */
class DevicesViewModel(
    private val repository: AuthRepository,
    private val locator: ServiceLocator
) : ViewModel() {

    private val _state = MutableStateFlow(DevicesUiState())
    val state: StateFlow<DevicesUiState> = _state

    init { refresh() }

    fun refresh() {
        _state.value = _state.value.copy(loading = true, error = null)
        viewModelScope.launch {
            try {
                val unified = runCatching { repository.listAllSessions().sessions }.getOrElse {
                    repository.listSessions().sessions.map {
                        UnifiedSessionDto(
                            current = it.deviceId == locator.tokenStore.deviceId,
                            kind = "mobile",
                            deviceId = it.deviceId,
                            deviceLabel = it.deviceLabel,
                            createdAt = it.createdAt,
                            lastSeenAt = it.lastSeenAt,
                            expiresAt = it.expiresAt
                        )
                    }
                }
                _state.value = _state.value.copy(
                    loading = false,
                    sessions = unified,
                    currentDeviceId = locator.tokenStore.deviceId,
                    fcmTokenPresent = !locator.tokenStore.fcmToken.isNullOrBlank()
                )
            } catch (e: Exception) {
                _state.value = _state.value.copy(loading = false, error = e.toUserMessage())
            }
        }
    }

    fun revokeMobile(deviceId: String) {
        viewModelScope.launch {
            try {
                repository.revokeSession(deviceId)
                if (deviceId == locator.tokenStore.deviceId) {
                    locator.tokenStore.clearSession()
                    _state.value = _state.value.copy(revokedSelf = true)
                    return@launch
                }
                _state.value = _state.value.copy(info = "已注销所选设备会话。")
                refresh()
            } catch (e: Exception) {
                _state.value = _state.value.copy(error = e.toUserMessage())
            }
        }
    }

    fun revokeOtherSessions() {
        _state.value = _state.value.copy(busy = true, error = null)
        viewModelScope.launch {
            try {
                val res = repository.revokeOtherSessions()
                _state.value = _state.value.copy(busy = false, info = "已注销 ${res.removed} 个其他会话。")
                refresh()
            } catch (e: Exception) {
                _state.value = _state.value.copy(busy = false, error = e.toUserMessage())
            }
        }
    }

    fun changePassword(currentPw: String, newPw: String, confirmPw: String, revokeOthers: Boolean, onSuccess: () -> Unit) {
        if (newPw.length < 12) {
            _state.value = _state.value.copy(error = "新密码至少需要 12 个字符。")
            return
        }
        if (newPw != confirmPw) {
            _state.value = _state.value.copy(error = "两次输入的新密码不一致。")
            return
        }
        _state.value = _state.value.copy(busy = true, error = null)
        viewModelScope.launch {
            try {
                val res = repository.changePassword(currentPw, newPw, revokeOthers)
                _state.value = _state.value.copy(busy = false, info = res.message ?: "工作台密码已更新。")
                onSuccess()
                refresh()
            } catch (e: retrofit2.HttpException) {
                val msg = runCatching { parseApiError(e.response()?.errorBody()?.string()) }.getOrNull()
                _state.value = _state.value.copy(busy = false, error = msg ?: e.toUserMessage())
            } catch (e: Exception) {
                _state.value = _state.value.copy(busy = false, error = e.toUserMessage())
            }
        }
    }

    fun clearMessages() {
        _state.value = _state.value.copy(error = null, info = null)
    }

    class Factory(private val repository: AuthRepository, private val locator: ServiceLocator) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T = DevicesViewModel(repository, locator) as T
    }
}
