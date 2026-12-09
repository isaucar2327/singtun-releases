package com.singtun.android.vpn

import android.content.ComponentName
import android.content.Context
import android.service.quicksettings.TileService
import com.singtun.android.model.VpnStatus
import com.singtun.android.tile.SingTunTileService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

data class LocalProxyConfig(
    val port: Int,
    val username: String = "",
    val password: String = ""
)

data class ReloadFailureEvent(
    val id: Long,
    val message: String
)

object SingTunStateStore {
    @Volatile
    private var appContext: Context? = null
    private val stateLock = Any()
    private val desiredRunning = AtomicBoolean(false)
    private val commandGeneration = AtomicLong(0L)
    private val reloadFailureSeq = AtomicLong(0L)

    private val _status = MutableStateFlow(VpnStatus.DISCONNECTED)
    val status: StateFlow<VpnStatus> = _status.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    private val _reloadFailureEvent = MutableStateFlow<ReloadFailureEvent?>(null)
    val reloadFailureEvent: StateFlow<ReloadFailureEvent?> = _reloadFailureEvent.asStateFlow()

    private val _activeProfileName = MutableStateFlow<String?>(null)
    val activeProfileName: StateFlow<String?> = _activeProfileName.asStateFlow()

    private val _localProxyPort = MutableStateFlow<Int?>(null)
    val localProxyPort: StateFlow<Int?> = _localProxyPort.asStateFlow()

    private val _localProxyConfig = MutableStateFlow<LocalProxyConfig?>(null)
    val localProxyConfig: StateFlow<LocalProxyConfig?> = _localProxyConfig.asStateFlow()

    @Volatile
    private var serviceRef: WeakReference<SingTunVpnService>? = null

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    fun attachService(service: SingTunVpnService) {
        serviceRef = WeakReference(service)
    }

    fun detachService(service: SingTunVpnService) {
        synchronized(stateLock) {
            if (serviceRef?.get() === service) {
                serviceRef = null
            }
        }
    }

    fun currentService(): SingTunVpnService? = serviceRef?.get()

    fun markStartRequested(): Long {
        desiredRunning.set(true)
        val gen = commandGeneration.incrementAndGet()
        updateState(VpnStatus.CONNECTING, null, _activeProfileName.value, localProxyPort = null)
        return gen
    }

    fun markReloadRequested(): Long = commandGeneration.incrementAndGet()

    fun markStopRequested(): Long {
        desiredRunning.set(false)
        return commandGeneration.incrementAndGet()
    }

    fun isStartDesired(): Boolean = desiredRunning.get()

    fun currentGeneration(): Long = commandGeneration.get()

    fun notifyReloadRolledBack(message: String) {
        val nextId = reloadFailureSeq.incrementAndGet()
        _reloadFailureEvent.value = ReloadFailureEvent(id = nextId, message = message)
    }

    fun consumeReloadFailure(eventId: Long) {
        synchronized(stateLock) {
            if (_reloadFailureEvent.value?.id == eventId) {
                _reloadFailureEvent.value = null
            }
        }
    }

    fun updateState(
        status: VpnStatus,
        error: String? = null,
        profileName: String? = _activeProfileName.value,
        localProxyPort: Int? = if (status == VpnStatus.CONNECTED) _localProxyPort.value else null,
        localProxyUsername: String? = if (status == VpnStatus.CONNECTED) _localProxyConfig.value?.username else null,
        localProxyPassword: String? = if (status == VpnStatus.CONNECTED) _localProxyConfig.value?.password else null
    ) {
        synchronized(stateLock) {
            if (status == VpnStatus.ERROR) {
                desiredRunning.set(false)
            }
            val effectivePort = if (status == VpnStatus.CONNECTED) localProxyPort else null
            _localProxyPort.value = effectivePort
            _localProxyConfig.value = if (status == VpnStatus.CONNECTED && effectivePort != null && effectivePort > 0) {
                LocalProxyConfig(
                    port = effectivePort,
                    username = localProxyUsername.orEmpty(),
                    password = localProxyPassword.orEmpty()
                )
            } else {
                null
            }
            _lastError.value = error
            _activeProfileName.value = profileName
            _status.value = status
        }
        appContext?.let { ctx ->
            runCatching {
                TileService.requestListeningState(
                    ctx,
                    ComponentName(ctx, SingTunTileService::class.java)
                )
            }
        }
    }
}
