package com.example.ai

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.R
import com.example.RayApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

data class AiAgentUiState(
    val messages: List<ChatMessage> = emptyList(),
    val isProcessing: Boolean = false,
    val attachedBitmap: Bitmap? = null,
    val attachedFileName: String? = null,
    val attachedFileContent: String? = null,
    val showSetupDialog: Boolean = false,
    val showTokenStatsModal: Boolean = false,
    val testKeyStatus: String? = null,
    val isTestingKey: Boolean = false,
    /** A one-off note for a toast (attachment refused, voice input missing); cleared once shown. */
    val notice: String? = null
)

class AiAgentViewModel(
    private val preferences: AiAgentPreferences = AiAgentPreferences(),
    private val voiceManager: VoiceManager = VoiceManager(),
    private val agentManager: AiAgentManager = AiAgentManager(preferences)
) : ViewModel() {

    val config: StateFlow<AiAgentConfig> = preferences.configFlow
    val isSpeaking: StateFlow<Boolean> = voiceManager.isSpeaking
    val isListening: StateFlow<Boolean> = voiceManager.isListening

    private val _uiState = MutableStateFlow(AiAgentUiState())
    val uiState: StateFlow<AiAgentUiState> = _uiState.asStateFlow()

    private val res get() = RayApplication.instance
    private var requestJob: Job? = null

    init {
        _uiState.value = _uiState.value.copy(messages = listOf(welcome(res.getString(R.string.ai_chat_welcome))))
    }

    private fun welcome(text: String) = ChatMessage(sender = MessageSender.AGENT, text = text, localOnly = true)

    fun sendMessage(inputText: String) {
        val text = inputText.trim()
        val bitmap = _uiState.value.attachedBitmap
        val fileContent = _uiState.value.attachedFileContent
        val fileName = _uiState.value.attachedFileName

        if (text.isBlank() && bitmap == null && fileContent == null) return
        // One question at a time: a second tap while a reply is on its way would interleave the answers.
        if (_uiState.value.isProcessing) return

        val userMessage = ChatMessage(
            sender = MessageSender.USER,
            text = text,
            imageBitmap = bitmap,
            fileName = fileName
        )

        val previousMessages = _uiState.value.messages
        _uiState.value = _uiState.value.copy(
            messages = AiChatPolicy.trim(previousMessages + userMessage),
            isProcessing = true,
            attachedBitmap = null,
            attachedFileName = null,
            attachedFileContent = null
        )

        requestJob = viewModelScope.launch {
            val response = try {
                agentManager.sendMessage(
                    userText = text,
                    imageBitmap = bitmap,
                    fileContent = fileContent,
                    conversationHistory = previousMessages
                )
            } catch (e: CancellationException) {
                _uiState.value = _uiState.value.copy(
                    messages = AiChatPolicy.trim(_uiState.value.messages +
                        ChatMessage(sender = MessageSender.AGENT, text = res.getString(R.string.ai_chat_stopped), localOnly = true)),
                    isProcessing = false
                )
                throw e
            }

            _uiState.value = _uiState.value.copy(
                messages = AiChatPolicy.trim(_uiState.value.messages + response),
                isProcessing = false
            )

            // Auto-speak if enabled
            if (config.value.autoVoiceEnabled && response.text.isNotBlank() && !response.isError) {
                voiceManager.speak(
                    text = response.text,
                    pitch = config.value.voicePitch,
                    speed = config.value.voiceSpeed
                )
            }
        }
    }

    /** Stops waiting for the reply on its way (the send button turns into stop while it waits). */
    fun stopRequest() {
        requestJob?.cancel()
    }

    /**
     * A usage guide: the AI is read-only, so this asks which settings suit [mode] and how to change them by hand.
     * The prompt is in the app's language so the answer is too.
     */
    fun applyUsageMode(mode: UsageMode) {
        preferences.setUsageMode(mode)
        sendMessage(res.getString(R.string.ai_prompt_usage_mode, res.getString(mode.nameRes)))
    }

    fun runDiagnostics() {
        sendMessage(res.getString(R.string.ai_prompt_diagnose))
    }

    /** Asks how to find a clean IP for an operator; nothing is changed by the AI. */
    fun askCleanIp(operator: String) {
        sendMessage(res.getString(R.string.ai_prompt_clean_ip, operator))
    }

    fun toggleVoiceSpeaking(text: String) {
        if (voiceManager.isSpeaking.value) {
            voiceManager.stopSpeaking()
        } else {
            voiceManager.speak(
                text = text,
                pitch = config.value.voicePitch,
                speed = config.value.voiceSpeed
            )
        }
    }

    /** The phone's speech recogniser could not be opened (none installed). */
    fun voiceUnavailable() {
        _uiState.value = _uiState.value.copy(notice = res.getString(R.string.ai_voice_unavailable))
    }

    fun clearNotice() {
        _uiState.value = _uiState.value.copy(notice = null)
    }

    /**
     * Decodes the photo at most [AiChatPolicy.MAX_IMAGE_SIDE] on its long side (a 50 MP photo decoded whole would
     * need hundreds of MB and crash the app). Runs off the main thread.
     */
    fun attachImage(context: Context, uri: Uri) {
        val app = context.applicationContext
        viewModelScope.launch {
            val bitmap = withContext(Dispatchers.IO) {
                runCatching {
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    app.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
                    val opts = BitmapFactory.Options().apply { inSampleSize = AiChatPolicy.sampleSize(bounds.outWidth, bounds.outHeight) }
                    app.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
                }.getOrNull()
            }
            _uiState.value = if (bitmap != null) {
                _uiState.value.copy(attachedBitmap = bitmap, attachedFileName = displayName(app, uri) ?: "image.jpg", attachedFileContent = null)
            } else {
                _uiState.value.copy(notice = res.getString(R.string.ai_attach_image_failed))
            }
        }
    }

    /** Attaches the start of a text file (logs, configs); binary files are refused with a note. */
    fun attachFile(context: Context, uri: Uri) {
        val app = context.applicationContext
        viewModelScope.launch {
            val content = withContext(Dispatchers.IO) {
                runCatching {
                    app.contentResolver.openInputStream(uri)?.use { stream ->
                        val reader = stream.bufferedReader()
                        val buf = CharArray(AiChatPolicy.MAX_FILE_CHARS)
                        var total = 0
                        while (total < buf.size) {
                            val n = reader.read(buf, total, buf.size - total)
                            if (n < 0) break
                            total += n
                        }
                        String(buf, 0, total)
                    }
                }.getOrNull()
            }
            _uiState.value = when {
                content == null -> _uiState.value.copy(notice = res.getString(R.string.ai_attach_file_failed))
                content.isBlank() || AiChatPolicy.looksBinary(content) -> _uiState.value.copy(notice = res.getString(R.string.ai_attach_not_text))
                else -> _uiState.value.copy(
                    attachedFileName = displayName(app, uri) ?: "document.txt",
                    attachedFileContent = content,
                    attachedBitmap = null
                )
            }
        }
    }

    /** The file's own name from the picker, not the content URI's id ("document:1234"). */
    private fun displayName(context: Context, uri: Uri): String? = runCatching {
        context.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull()?.takeIf { it.isNotBlank() }?.take(80)

    fun clearAttachment() {
        _uiState.value = _uiState.value.copy(
            attachedBitmap = null,
            attachedFileName = null,
            attachedFileContent = null
        )
    }

    fun setApiKey(key: String) {
        preferences.setApiKey(key)
    }

    fun setModel(model: String) {
        preferences.setModel(model)
    }

    fun setAutoVoice(enabled: Boolean) {
        preferences.setAutoVoice(enabled)
    }

    fun setVoicePitchSpeed(pitch: Float, speed: Float) {
        preferences.setVoicePitchSpeed(pitch, speed)
    }

    fun resetTokens() {
        preferences.resetTokens()
    }

    /** Picks up provider changes made on the AI settings screen. */
    fun refreshGateway() = preferences.refreshGateway()

    fun openSetupDialog(show: Boolean) {
        _uiState.value = _uiState.value.copy(showSetupDialog = show, testKeyStatus = null)
    }

    fun openTokenStatsModal(show: Boolean) {
        _uiState.value = _uiState.value.copy(showTokenStatsModal = show)
    }

    /** Saves the Gemini key, then checks it through the gateway (a models list call). */
    fun testApiKey(apiKey: String) {
        _uiState.value = _uiState.value.copy(isTestingKey = true, testKeyStatus = null)
        viewModelScope.launch {
            try {
                preferences.setApiKey(apiKey)?.let { refused ->
                    _uiState.value = _uiState.value.copy(isTestingKey = false, testKeyStatus = "❌ $refused")
                    return@launch
                }
                if (apiKey.isBlank()) {
                    _uiState.value = _uiState.value.copy(isTestingKey = false, testKeyStatus = res.getString(R.string.ai_key_removed))
                    return@launch
                }
                val result = com.example.ai.gateway.AiGatewayHolder.get().testConnection(com.example.ai.gateway.AiProviderKind.GEMINI.id)
                preferences.refreshGateway()
                _uiState.value = _uiState.value.copy(
                    isTestingKey = false,
                    testKeyStatus = if (result.ok) "✅ " + res.getString(R.string.ai_key_valid) else "❌ ${result.message}"
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(isTestingKey = false, testKeyStatus = "❌ " + res.getString(R.string.ai_key_test_failed))
            }
        }
    }

    fun clearHistory() {
        requestJob?.cancel()
        voiceManager.stopSpeaking()
        _uiState.value = _uiState.value.copy(
            messages = listOf(welcome(res.getString(R.string.ai_chat_cleared))),
            isProcessing = false,
            attachedBitmap = null,
            attachedFileName = null,
            attachedFileContent = null
        )
    }

    override fun onCleared() {
        super.onCleared()
        voiceManager.release()
    }
}
