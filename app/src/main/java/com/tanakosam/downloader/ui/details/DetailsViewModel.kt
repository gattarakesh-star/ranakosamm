package com.tanakosam.downloader.ui.details

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.tanakosam.downloader.TanaKosamApp
import com.tanakosam.downloader.domain.model.FormatOption
import com.tanakosam.downloader.domain.model.VideoMeta
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class DetailsUiState(
    val loading: Boolean = false,
    val meta: VideoMeta? = null,
    val error: String? = null,
    val selectedFormatId: String? = null
)

class DetailsViewModel : ViewModel() {
    private val engine = TanaKosamApp.instance.engine
    private val _uiState = MutableStateFlow(DetailsUiState())
    val uiState: StateFlow<DetailsUiState> = _uiState.asStateFlow()

    fun load(url: String) {
        if (url.isBlank()) {
            _uiState.value = DetailsUiState(error = "No URL provided.")
            return
        }
        if (_uiState.value.loading || _uiState.value.meta != null) return
        viewModelScope.launch {
            _uiState.value = DetailsUiState(loading = true)
            val result = engine.getVideoMeta(url)
            _uiState.value = result.fold(
                onSuccess = { meta ->
                    // No format is pre-selected: the user picks a download type from the
                    // dropdown first, and only then do the format options appear.
                    DetailsUiState(meta = meta, selectedFormatId = null)
                },
                onFailure = { e -> DetailsUiState(error = friendlyError(e)) }
            )
        }
    }

    fun selectFormat(formatId: String) {
        _uiState.value = _uiState.value.copy(selectedFormatId = formatId)
    }

    fun selectedFormat(): FormatOption? {
        val s = _uiState.value
        return s.meta?.formats?.firstOrNull { it.formatId == s.selectedFormatId }
    }

    private fun friendlyError(e: Throwable): String {
        val msg = e.message.orEmpty()
        return when {
            msg.contains("not initialized", ignoreCase = true) -> "The download engine is still starting. Please try again in a moment."
            msg.contains("Unsupported URL", ignoreCase = true) -> "This website or link is not supported."
            msg.contains("Video unavailable", ignoreCase = true) -> "This video is unavailable."
            msg.contains("Private video", ignoreCase = true) -> "This video is private."
            msg.contains("members-only", ignoreCase = true) ||
                msg.contains("members only", ignoreCase = true) ->
                "This video is members-only on YouTube and needs the member's cookies."
            msg.contains("not a bot", ignoreCase = true) ->
                "YouTube blocked this video with a sign-in check. Please try again in a moment."
            msg.contains("confirm your age", ignoreCase = true) ||
                msg.contains("age-restricted", ignoreCase = true) ->
                "This video is age-restricted on YouTube. Please try again or save your own cookies in Settings."
            msg.contains("Sign in", ignoreCase = true) ||
                msg.contains("Please sign in", ignoreCase = true) ->
                "YouTube requires sign-in for this video. Please try again or save your own cookies in Settings."
            msg.contains("HTTP Error 403", ignoreCase = true) -> "Access denied (403). The video may be restricted."
            msg.contains("Unable to download webpage", ignoreCase = true) -> "Network error. Check your connection and try again."
            msg.contains("HTTP Error 404", ignoreCase = true) -> "Video not found (404)."
            else -> msg.ifBlank { "Failed to analyze this link." }
        }
    }
}
