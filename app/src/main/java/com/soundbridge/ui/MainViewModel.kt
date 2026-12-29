package com.soundbridge.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.soundbridge.data.PairedDevice
import com.soundbridge.data.Settings
import com.soundbridge.data.SettingsRepository
import com.soundbridge.media.MediaControl
import com.soundbridge.media.Transport
import com.soundbridge.net.Discovery
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch

class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val repository = SettingsRepository(app)
    private val media = MediaControl(app)

    val settings = repository.settings.stateIn(viewModelScope, SharingStarted.Eagerly, Settings())
    val receivers = Discovery(app).receivers()
        .catch { notice.value = "Device discovery failed. Use the QR code instead." }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(), emptyList())
    val notice = MutableStateFlow<String?>(null)

    init {
        viewModelScope.launch { repository.current() }
    }

    fun hasMediaAccess() = media.hasAccess()
    fun transport(command: Transport) { notice.value = media.send(command) }
    fun setName(value: String) = viewModelScope.launch { repository.setName(value) }
    fun setBitrate(value: Int) = viewModelScope.launch { repository.setBitrate(value) }
    fun setSilence(value: Boolean) = viewModelScope.launch { repository.setSilenceSender(value) }
    fun setAutoReconnect(value: Boolean) = viewModelScope.launch { repository.setAutoReconnect(value) }
    fun unpair(device: PairedDevice) = viewModelScope.launch { repository.unpair(device) }
}
