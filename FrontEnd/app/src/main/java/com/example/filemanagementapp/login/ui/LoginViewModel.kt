package com.example.filemanagementapp.login.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.filemanagementapp.data.auth.local.LoginPreferencesRepository
import com.example.filemanagementapp.data.auth.model.LoginOutcome
import com.example.filemanagementapp.data.auth.model.LoginUser
import com.example.filemanagementapp.data.auth.repository.AuthRepository
import com.example.filemanagementapp.login.google.GoogleSignInResult
import com.example.filemanagementapp.util.UiText
import com.example.filemanagementapp.R
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

class LoginViewModel(
    private val authRepository: AuthRepository,
    private val loginPreferencesRepository: LoginPreferencesRepository
) : ViewModel() {

    private val _uiState = MutableStateFlow(LoginUiState())
    val uiState: StateFlow<LoginUiState> = _uiState.asStateFlow()

    private val _events = MutableSharedFlow<LoginEvent>()
    val events: SharedFlow<LoginEvent> = _events.asSharedFlow()

    private var pendingOtpEmail: String? = null
    private var pendingOtpMessage: String = ""
    private var pendingGoogleAvatarUrl: String? = null

    init {
        observeSavedPreferences()
    }

    fun onUsernameChanged(value: String) {
        _uiState.update {
            it.copy(
                username = value,
                usernameError = null
            )
        }
    }

    fun onPasswordChanged(value: String) {
        _uiState.update {
            it.copy(
                password = value,
                passwordError = null
            )
        }
    }

    fun togglePasswordVisibility() {
        _uiState.update { state ->
            state.copy(isPasswordVisible = !state.isPasswordVisible)
        }
    }

    fun onRememberMeChanged(isChecked: Boolean) {
        _uiState.update { state ->
            state.copy(isRememberMeChecked = isChecked)
        }
    }

    fun login() {
        val currentState = _uiState.value
        val username = currentState.username.trim()
        val password = currentState.password

        val usernameError = if (username.isBlank()) {
            UiText.StringResource(R.string.error_empty_email_or_user)
        } else {
            null
        }
        val passwordError = if (password.isBlank()) {
            UiText.StringResource(R.string.error_empty_password)
        } else {
            null
        }

        if (usernameError != null || passwordError != null) {
            _uiState.update {
                it.copy(
                    usernameError = usernameError,
                    passwordError = passwordError
                )
            }
            return
        }

        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isLoginLoading = true,
                    usernameError = null,
                    passwordError = null
                )
            }

            authRepository.login(username = username, password = password)
                .onSuccess { outcome ->
                    when (outcome) {
                        is LoginOutcome.Authenticated -> {
                            persistRememberMe(username)
                            _uiState.update { it.copy(isLoginLoading = false) }
                            _events.emit(LoginEvent.NavigateToMain(outcome.user))
                        }
                        is LoginOutcome.OtpRequired -> {
                            pendingOtpEmail = outcome.email
                            pendingOtpMessage = outcome.message
                            pendingGoogleAvatarUrl = null
                            _uiState.update { it.copy(isLoginLoading = false) }
                            _events.emit(
                                LoginEvent.ShowDeviceOtpDialog(
                                    tempToken = outcome.tempToken,
                                    message = outcome.message,
                                    email = outcome.email
                                )
                            )
                        }
                    }
                }
                .onFailure { throwable ->
                    _uiState.update {
                        it.copy(
                            isLoginLoading = false,
                            passwordError = throwable.message?.let { UiText.DynamicString(it) }
                                ?: UiText.StringResource(R.string.error_auth_login_failed)
                        )
                    }
                    _events.emit(
                        LoginEvent.ShowMessage(
                            throwable.message?.let { UiText.DynamicString(it) }
                                ?: UiText.StringResource(R.string.error_auth_login_failed)
                        )
                    )
                }
        }
    }

    fun verifyDeviceOtp(tempToken: String, otpCode: String, trustDevice: Boolean) {
        val trimmedCode = otpCode.trim()
        if (trimmedCode.length != 6) {
            viewModelScope.launch {
                _events.emit(
                    LoginEvent.ShowMessage(UiText.StringResource(R.string.login_otp_invalid_length))
                )
                _events.emit(
                    LoginEvent.ShowDeviceOtpDialog(
                        tempToken = tempToken,
                        message = pendingOtpMessage,
                        email = pendingOtpEmail
                    )
                )
            }
            return
        }

        viewModelScope.launch {
            _uiState.update { it.copy(isLoginLoading = true) }
            authRepository.verifyDeviceOtp(
                tempToken = tempToken,
                otpCode = trimmedCode,
                trustDevice = trustDevice
            ).onSuccess { user ->
                persistRememberMe(
                    username = pendingOtpEmail ?: _uiState.value.username.trim(),
                    avatarUrl = pendingGoogleAvatarUrl
                )
                _uiState.update { it.copy(isLoginLoading = false) }
                _events.emit(LoginEvent.NavigateToMain(user))
            }.onFailure { throwable ->
                _uiState.update { it.copy(isLoginLoading = false) }
                val errorMsg = throwable.message ?: ""
                _events.emit(
                    LoginEvent.ShowMessage(
                        if (errorMsg.isNotBlank()) UiText.DynamicString(errorMsg)
                        else UiText.StringResource(R.string.login_otp_verify_failed)
                    )
                )
                if (!errorMsg.contains("het han", ignoreCase = true)) {
                    _events.emit(
                        LoginEvent.ShowDeviceOtpDialog(
                            tempToken = tempToken,
                            message = pendingOtpMessage,
                            email = pendingOtpEmail
                        )
                    )
                }
            }
        }
    }

    fun onGoogleLoginStarted() {
        _uiState.update {
            it.copy(
                isGoogleLoading = true,
                usernameError = null,
                passwordError = null
            )
        }
    }

    fun onGoogleLoginFinished(result: Result<GoogleSignInResult>) {
        viewModelScope.launch {
            _uiState.update { it.copy(isGoogleLoading = false) }
            result.onSuccess { signInResult ->
                val user = signInResult.user
                authRepository.syncGoogleUser(user, signInResult.idToken)
                    .onSuccess { outcome ->
                        when (outcome) {
                            is LoginOutcome.Authenticated -> {
                                persistRememberMe(
                                    username = outcome.user.email ?: outcome.user.username,
                                    avatarUrl = user.avatarUrl
                                )
                                _events.emit(LoginEvent.NavigateToMain(outcome.user))
                            }
                            is LoginOutcome.OtpRequired -> {
                                pendingOtpEmail = outcome.email ?: user.email
                                pendingOtpMessage = outcome.message
                                pendingGoogleAvatarUrl = user.avatarUrl
                                _events.emit(
                                    LoginEvent.ShowDeviceOtpDialog(
                                        tempToken = outcome.tempToken,
                                        message = outcome.message,
                                        email = outcome.email ?: user.email
                                    )
                                )
                            }
                        }
                    }
                    .onFailure { throwable ->
                        _events.emit(
                            LoginEvent.ShowMessage(
                                throwable.message?.let { UiText.DynamicString(it) }
                                    ?: UiText.StringResource(R.string.error_auth_google_sync_failed)
                            )
                        )
                    }
            }.onFailure { throwable ->
                _events.emit(
                    LoginEvent.ShowMessage(
                        throwable.message?.let { UiText.DynamicString(it) }
                            ?: UiText.StringResource(R.string.error_auth_login_failed)
                    )
                )
            }.also {
                _uiState.update { it.copy(isGoogleLoading = false) }
            }
        }
    }

    private fun observeSavedPreferences() {
        viewModelScope.launch {
            loginPreferencesRepository.preferencesFlow.collect { savedPreferences ->
                _uiState.update { state ->
                    state.copy(
                        username = if (
                            savedPreferences.isRememberMeChecked &&
                            state.username.isBlank()
                        ) {
                            savedPreferences.rememberedUsername
                        } else {
                            state.username
                        },
                        isRememberMeChecked = savedPreferences.isRememberMeChecked
                    )
                }
            }
        }
    }

    private suspend fun persistRememberMe(username: String, avatarUrl: String? = null) {
        val rememberMe = _uiState.value.isRememberMeChecked
        loginPreferencesRepository.saveRememberedLogin(
            username = username,
            rememberMe = rememberMe,
            avatarUrl = avatarUrl
        )
    }

    class Factory(
        private val authRepository: AuthRepository,
        private val loginPreferencesRepository: LoginPreferencesRepository
    ) : ViewModelProvider.Factory {
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            if (modelClass.isAssignableFrom(LoginViewModel::class.java)) {
                @Suppress("UNCHECKED_CAST")
                return LoginViewModel(
                    authRepository = authRepository,
                    loginPreferencesRepository = loginPreferencesRepository
                ) as T
            }
            throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
        }
    }
}
