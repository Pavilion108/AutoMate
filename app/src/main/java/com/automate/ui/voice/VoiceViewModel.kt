package com.automate.ui.voice

import androidx.lifecycle.ViewModel
import com.automate.voice.AgentController
import com.automate.voice.ModelDownloader
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.StateFlow
import javax.inject.Inject

@HiltViewModel
class VoiceViewModel @Inject constructor(
    private val agent: AgentController,
    val downloader: ModelDownloader
) : ViewModel() {

    val voice: StateFlow<com.automate.voice.VoiceUiState> = agent.state
    val models = downloader.statuses

    init {
        downloader.refresh()
        agent.refreshModelState()
    }

    fun hasMicPermission(): Boolean = agent.hasMicPermission()

    fun toggleMic() {
        if (voice.value.stage == com.automate.voice.VoiceStage.LISTENING) {
            agent.stopListening()
        } else {
            agent.startListening()
        }
    }

    fun download(id: String) = downloader.startDownload(id)

    fun refreshModels() = downloader.refresh()
}
