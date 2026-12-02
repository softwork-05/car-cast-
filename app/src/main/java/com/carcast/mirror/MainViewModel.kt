package com.carcast.mirror

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.carcast.mirror.engine.NetworkInfoState
import com.carcast.mirror.model.ConnectedClient
import com.carcast.mirror.model.ConnectionStatus
import com.carcast.mirror.model.DisplayConfig
import com.carcast.mirror.service.AndroidReceiverDiagnostics
import com.carcast.mirror.service.CarCastService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class MainViewModel : ViewModel() {

    private val _connectionStatus = MutableStateFlow(ConnectionStatus.IDLE)
    val connectionStatus: StateFlow<ConnectionStatus> = _connectionStatus.asStateFlow()

    private val _connectedClient = MutableStateFlow<ConnectedClient?>(null)
    val connectedClient: StateFlow<ConnectedClient?> = _connectedClient.asStateFlow()

    private val _networkInfo = MutableStateFlow(NetworkInfoState())
    val networkInfo: StateFlow<NetworkInfoState> = _networkInfo.asStateFlow()

    private val _displayConfig = MutableStateFlow(DisplayConfig())
    val displayConfig: StateFlow<DisplayConfig> = _displayConfig.asStateFlow()

    private val _streamAspectRatio = MutableStateFlow(16f / 9f)
    val streamAspectRatio: StateFlow<Float> = _streamAspectRatio.asStateFlow()

    private val _androidDiagnostics = MutableStateFlow(AndroidReceiverDiagnostics())
    val androidDiagnostics: StateFlow<AndroidReceiverDiagnostics> = _androidDiagnostics.asStateFlow()

    var isSettingsDialogOpen = MutableStateFlow(false)

    fun initBroadcastName(name: String) {
        if (name.isNotBlank()) {
            _displayConfig.value = _displayConfig.value.copy(broadcastName = name)
        }
    }

    fun initFromPrefs(context: Context) {
        val prefs = context.getSharedPreferences(DisplayConfig.PREFS_NAME, Context.MODE_PRIVATE)
        val savedName = prefs.getString("broadcast_name", null)
        // Default OFF on first installation so background music on Car LCD plays uninterrupted
        val audioEnabled = prefs.getBoolean(DisplayConfig.KEY_MIRRORING_AUDIO_ENABLED, false)
        val savedVolume = prefs.getFloat(DisplayConfig.KEY_RECEIVER_AUDIO_VOLUME, 1.0f).coerceIn(0f, 1f)
        val showSidePanels = prefs.getBoolean(DisplayConfig.KEY_SHOW_PAYMENT_SIDE_PANELS, false)
        val autoHideQr = prefs.getBoolean(DisplayConfig.KEY_AUTO_HIDE_QR_ON_INTERACTION, true)
        val showPerfMonitor = prefs.getBoolean(DisplayConfig.KEY_SHOW_PERFORMANCE_MONITOR, false)

        _displayConfig.value = _displayConfig.value.copy(
            broadcastName = if (!savedName.isNullOrBlank()) savedName else _displayConfig.value.broadcastName,
            isAudioMuted = !audioEnabled,
            audioVolume = savedVolume,
            showPaymentSidePanels = showSidePanels,
            autoHideQrOnInteraction = autoHideQr,
            showPerformanceMonitor = showPerfMonitor
        )
    }

    fun bindService(service: CarCastService) {
        viewModelScope.launch {
            service.connectionStatus.collect { status ->
                _connectionStatus.value = status
            }
        }
        viewModelScope.launch {
            service.connectedClient.collect { client ->
                _connectedClient.value = client
            }
        }
        viewModelScope.launch {
            service.getNetworkState().collect { netInfo ->
                _networkInfo.value = netInfo
            }
        }
        viewModelScope.launch {
            service.displayConfig.collect { config ->
                _displayConfig.value = config
            }
        }
        viewModelScope.launch {
            service.streamAspectRatio.collect { aspect ->
                _streamAspectRatio.value = aspect
            }
        }
        viewModelScope.launch {
            service.androidDiagnostics.collect { diag ->
                _androidDiagnostics.value = diag
            }
        }
    }

    fun updateConfig(config: DisplayConfig, service: CarCastService?, context: Context? = null) {
        _displayConfig.value = config
        context?.let { ctx ->
            ctx.getSharedPreferences(DisplayConfig.PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(DisplayConfig.KEY_MIRRORING_AUDIO_ENABLED, !config.isAudioMuted)
                .putFloat(DisplayConfig.KEY_RECEIVER_AUDIO_VOLUME, config.audioVolume)
                .putBoolean(DisplayConfig.KEY_SHOW_PAYMENT_SIDE_PANELS, config.showPaymentSidePanels)
                .putBoolean(DisplayConfig.KEY_AUTO_HIDE_QR_ON_INTERACTION, config.autoHideQrOnInteraction)
                .putBoolean(DisplayConfig.KEY_SHOW_PERFORMANCE_MONITOR, config.showPerformanceMonitor)
                .apply()
        }
        service?.updateDisplayConfig(config)
    }

    fun toggleMirroringAudio(service: CarCastService?, context: Context? = null) {
        val current = _displayConfig.value
        val updated = current.copy(isAudioMuted = !current.isAudioMuted)
        updateConfig(updated, service, context)
    }

    fun updateDeviceName(name: String, service: CarCastService?) {
        _displayConfig.value = _displayConfig.value.copy(broadcastName = name)
        service?.updateBroadcastName(name)
    }

    fun disconnectStream(service: CarCastService?) {
        service?.disconnectActiveStream()
    }
}
