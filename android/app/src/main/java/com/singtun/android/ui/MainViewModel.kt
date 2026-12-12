package com.singtun.android.ui

import android.app.Application
import android.content.Intent
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.singtun.android.SingTunApp
import com.singtun.android.config.SingBoxConfigBuilder
import com.singtun.android.data.AppSettings
import com.singtun.android.data.LocalRuleSetSnapshot
import com.singtun.android.data.ProfileRepository
import com.singtun.android.data.SubscriptionFetchException
import com.singtun.android.data.SubscriptionManager
import com.singtun.android.model.ProxyProfile
import com.singtun.android.model.VpnStatus
import com.singtun.android.parser.ShareLinkException
import com.singtun.android.parser.ShareLinkParser
import com.singtun.android.util.SingTunLogFilter
import com.singtun.android.vpn.SingTunStateStore
import com.singtun.android.vpn.SingTunVpnService
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import io.nekohasekai.libbox.CommandClient
import io.nekohasekai.libbox.CommandClientHandler
import io.nekohasekai.libbox.CommandClientOptions
import io.nekohasekai.libbox.ConnectionEvents
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.LogIterator
import io.nekohasekai.libbox.OutboundGroupItemIterator
import io.nekohasekai.libbox.OutboundGroupIterator
import io.nekohasekai.libbox.StatusMessage
import io.nekohasekai.libbox.StringIterator
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicLong

data class SubscriptionUiState(
    val url: String = "",
    val configured: Boolean = false,
    val refreshing: Boolean = false,
    val usedFormatted: String = "—",
    val renewalLabel: String = "Yenileme günü seçin (1–31)",
    val updatedLabel: String = "",
    val resetDay: Int? = null,
    val effectiveDay: Int? = null
)

data class InstalledAppInfo(
    val packageName: String,
    val label: String
)

data class AdblockUiState(
    val dualLayerDns: Boolean = false,
    val loadedRuleSets: Int = 0,
    val expectedRuleSets: Int = 0,
    val lastUpdatedLabel: String = "",
    val updatingRuleSets: Boolean = false,
    val whitelistDomains: List<String> = emptyList(),
    val bypassPackages: List<String> = ProfileRepository.DEFAULT_ADBLOCK_BYPASS_PACKAGES,
    val installedApps: List<InstalledAppInfo> = emptyList(),
    val loadingApps: Boolean = false
)

data class MainUiState(
    val profiles: List<ProxyProfile> = emptyList(),
    val activeProfileId: String? = null,
    val blockIpv6: Boolean = true,
    val blockAds: Boolean = false,
    val adblock: AdblockUiState = AdblockUiState(),
    val subscription: SubscriptionUiState = SubscriptionUiState(),
    val vpnStatus: VpnStatus = VpnStatus.DISCONNECTED,
    val downBps: Long = 0L,
    val upBps: Long = 0L,
    val pingMs: Int? = null,
    val isPinging: Boolean = false,
    val logs: List<String> = emptyList(),
    val showInfoLogs: Boolean = false,
    val feedbackMessage: String? = null,
    val isFeedbackError: Boolean = false
) {
    val activeProfile: ProxyProfile?
        get() = profiles.firstOrNull { it.id == activeProfileId } ?: profiles.firstOrNull()
}

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private sealed interface PingOutcome {
        data class Success(val delayMs: Int) : PingOutcome
        data object Failed : PingOutcome
        data object Cancelled : PingOutcome
    }

    companion object {
        private const val STATUS_INTERVAL_NS = 1_000_000_000L // 1 second in Go time.Duration
        private const val PROXY_OUTBOUND_TAG = "proxy"
        private const val PING_TIMEOUT_MS = 16_000L
        private const val INITIAL_CONNECT_BACKOFF_MS = 300L
        private const val MAX_CONNECT_BACKOFF_MS = 3_000L
        private const val INITIAL_RECONNECT_BACKOFF_MS = 400L
        private val UPDATED_TIME_FORMAT = DateTimeFormatter.ofPattern("dd.MM HH:mm", Locale.US)
    }

    private val app = application as SingTunApp
    private val repo = app.profileRepository
    private val ruleSetManager = app.adblockRuleSetManager
    private val persistenceMutex = Mutex()

    private val _uiState = MutableStateFlow(MainUiState(vpnStatus = SingTunStateStore.status.value))
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()

    @Volatile
    private var isForeground = false
    private var autoRefreshedThisSession = false
    private var autoUpdatedRuleSetsThisSession = false
    private var telemetryJob: Job? = null
    private var reconnectJob: Job? = null
    private var reconnectBackoffMs = INITIAL_RECONNECT_BACKOFF_MS
    private val subscriptionGeneration = AtomicLong(0L)

    @Volatile
    private var commandClient: CommandClient? = null

    @Volatile
    private var maxLogLevel: Int = SingTunLogFilter.LEVEL_WARN

    @Volatile
    private var connectedSignal = CompletableDeferred<Unit>()

    @Volatile
    private var initialOutboundsReceived = CompletableDeferred<Unit>()

    @Volatile
    private var pendingPingResult: CompletableDeferred<PingOutcome>? = null

    @Volatile
    private var lastKnownProxyTestTime: Long = 0L

    @Volatile
    private var pingBaselineTestTime: Long = 0L

    @Volatile
    private var pingStartedAtSec: Long = 0L

    init {
        viewModelScope.launch(Dispatchers.IO) {
            val loaded = persistenceMutex.withLock { loadInitialStateIo() }
            _uiState.update { cur ->
                loaded.copy(
                    vpnStatus = cur.vpnStatus,
                    downBps = cur.downBps,
                    upBps = cur.upBps,
                    pingMs = cur.pingMs,
                    isPinging = cur.isPinging,
                    logs = cur.logs,
                    showInfoLogs = cur.showInfoLogs,
                    feedbackMessage = cur.feedbackMessage,
                    isFeedbackError = cur.isFeedbackError
                )
            }
            if (isForeground && SingTunStateStore.status.value == VpnStatus.CONNECTED) {
                withContext(Dispatchers.Main) {
                    maybeAutoRefreshSubscription()
                    maybeAutoUpdateAdblockRuleSets()
                }
            }
        }
        viewModelScope.launch {
            SingTunStateStore.status.collect { status ->
                val errorMsg = SingTunStateStore.lastError.value
                if (status != VpnStatus.CONNECTED) {
                    pendingPingResult?.complete(PingOutcome.Cancelled)
                    pendingPingResult = null
                    if (status == VpnStatus.DISCONNECTED || status == VpnStatus.ERROR) {
                        autoRefreshedThisSession = false
                        autoUpdatedRuleSetsThisSession = false
                    }
                }
                _uiState.update { state ->
                    val surfaceMsg = when {
                        status == VpnStatus.ERROR && !errorMsg.isNullOrBlank() -> errorMsg
                        status == VpnStatus.CONNECTED && !errorMsg.isNullOrBlank() -> errorMsg
                        else -> state.feedbackMessage
                    }
                    val surfaceIsErr = when {
                        (status == VpnStatus.ERROR || status == VpnStatus.CONNECTED) && !errorMsg.isNullOrBlank() -> true
                        else -> state.isFeedbackError
                    }
                    state.copy(
                        vpnStatus = status,
                        downBps = if (status == VpnStatus.CONNECTED) state.downBps else 0L,
                        upBps = if (status == VpnStatus.CONNECTED) state.upBps else 0L,
                        pingMs = if (status == VpnStatus.CONNECTED) state.pingMs else null,
                        isPinging = if (status == VpnStatus.CONNECTED) state.isPinging else false,
                        feedbackMessage = surfaceMsg,
                        isFeedbackError = surfaceIsErr
                    )
                }
                if (isForeground) {
                    if (status == VpnStatus.CONNECTED || status == VpnStatus.CONNECTING) {
                        ensureTelemetryConnected()
                        if (status == VpnStatus.CONNECTED) {
                            if (_uiState.value.pingMs == null) {
                                measurePing(silent = true)
                            }
                            maybeAutoRefreshSubscription()
                            maybeAutoUpdateAdblockRuleSets()
                        }
                    } else {
                        stopTelemetry()
                    }
                }
            }
        }
        viewModelScope.launch {
            SingTunStateStore.reloadFailureEvent.collect { event ->
                if (event == null) return@collect
                val (revertedSettings, snap) = withContext(Dispatchers.IO) {
                    persistenceMutex.withLock {
                        val s = repo.loadSettings()
                        val rs = ruleSetManager.resolveAvailable(dualLayerPro = s.adblockDualLayerDns)
                        s to rs
                    }
                }
                _uiState.update { cur ->
                    cur.copy(
                        activeProfileId = revertedSettings.activeProfileId ?: cur.profiles.firstOrNull()?.id,
                        blockIpv6 = revertedSettings.blockIpv6,
                        blockAds = revertedSettings.blockAds,
                        adblock = buildAdblockUiState(revertedSettings, snap),
                        feedbackMessage = event.message,
                        isFeedbackError = true
                    )
                }
                SingTunStateStore.consumeReloadFailure(event.id)
            }
        }
    }

    private fun buildSubscriptionUiState(
        settings: AppSettings,
        refreshing: Boolean = _uiState.value.subscription.refreshing
    ): SubscriptionUiState {
        val url = settings.subscriptionUrl.trim()
        if (url.isEmpty()) return SubscriptionUiState(refreshing = refreshing)
        val renewal = SubscriptionManager.computeRenewalStatus(
            expireSec = settings.subscriptionExpireSec,
            manualResetDay = settings.subscriptionResetDay,
            serverResetDay = settings.subscriptionServerResetDay
        )
        val updatedText = settings.subscriptionUpdatedAtSec?.let { ts ->
            runCatching {
                Instant.ofEpochSecond(ts)
                    .atZone(ZoneId.systemDefault())
                    .toLocalDateTime()
                    .format(UPDATED_TIME_FORMAT)
            }.getOrNull()
        }.orEmpty()
        return SubscriptionUiState(
            url = url,
            configured = true,
            refreshing = refreshing,
            usedFormatted = SubscriptionManager.formatBytes(settings.subscriptionUsedBytes),
            renewalLabel = renewal.label,
            updatedLabel = updatedText,
            resetDay = settings.subscriptionResetDay,
            effectiveDay = renewal.effectiveDay
        )
    }

    private fun formatUpdatedTimestamp(epochSec: Long?): String = epochSec?.let { ts ->
        runCatching {
            Instant.ofEpochSecond(ts)
                .atZone(ZoneId.systemDefault())
                .toLocalDateTime()
                .format(UPDATED_TIME_FORMAT)
        }.getOrNull()
    }.orEmpty()

    private fun buildAdblockUiState(
        settings: AppSettings,
        snap: LocalRuleSetSnapshot,
        updating: Boolean = _uiState.value.adblock.updatingRuleSets,
        installedApps: List<InstalledAppInfo> = _uiState.value.adblock.installedApps,
        loadingApps: Boolean = _uiState.value.adblock.loadingApps
    ): AdblockUiState = AdblockUiState(
        dualLayerDns = settings.adblockDualLayerDns,
        loadedRuleSets = snap.loadedCount,
        expectedRuleSets = snap.totalExpectedCount,
        lastUpdatedLabel = formatUpdatedTimestamp(snap.lastUpdatedAtSec),
        updatingRuleSets = updating,
        whitelistDomains = settings.adblockWhitelistDomains,
        bypassPackages = settings.adblockBypassPackages,
        installedApps = installedApps,
        loadingApps = loadingApps
    )

    private fun saveCurrentSettingsIo(mutate: (AppSettings) -> AppSettings): AppSettings =
        repo.updateSettings(mutate)

    private fun loadInitialStateIo(): MainUiState {
        val profiles = repo.loadProfiles()
        var settings = repo.loadSettings()
        val activeId = settings.activeProfileId ?: profiles.firstOrNull()?.id
        if (activeId != settings.activeProfileId) {
            settings = settings.copy(activeProfileId = activeId)
            repo.saveSettings(settings)
        }
        val ruleSnap = ruleSetManager.resolveAvailable(dualLayerPro = settings.adblockDualLayerDns)
        return MainUiState(
            profiles = profiles,
            activeProfileId = activeId,
            blockIpv6 = settings.blockIpv6,
            blockAds = settings.blockAds,
            adblock = buildAdblockUiState(
                settings = settings,
                snap = ruleSnap,
                updating = false,
                installedApps = emptyList(),
                loadingApps = false
            ),
            subscription = buildSubscriptionUiState(settings, refreshing = false),
            vpnStatus = SingTunStateStore.status.value
        )
    }

    fun onForegroundStart() {
        isForeground = true
        val status = _uiState.value.vpnStatus
        if (status == VpnStatus.CONNECTED || status == VpnStatus.CONNECTING) {
            ensureTelemetryConnected()
            if (status == VpnStatus.CONNECTED) {
                maybeAutoRefreshSubscription()
                maybeAutoUpdateAdblockRuleSets()
            }
        }
    }

    fun onForegroundStop() {
        isForeground = false
        stopTelemetry()
        _uiState.update { it.copy(downBps = 0L, upBps = 0L) }
    }

    private fun ensureTelemetryConnected() {
        if (telemetryJob?.isActive == true || commandClient != null) return
        reconnectJob?.cancel()
        reconnectJob = null
        connectedSignal = CompletableDeferred()
        initialOutboundsReceived = CompletableDeferred()
        maxLogLevel = SingTunLogFilter.LEVEL_WARN

        telemetryJob = viewModelScope.launch(Dispatchers.IO) {
            lateinit var client: CommandClient
            val options = CommandClientOptions().apply {
                addCommand(Libbox.CommandStatus)
                addCommand(Libbox.CommandLog)
                addCommand(Libbox.CommandOutbounds)
                statusInterval = STATUS_INTERVAL_NS
            }
            val handler = object : CommandClientHandler {
                override fun connected() {
                    reconnectBackoffMs = INITIAL_RECONNECT_BACKOFF_MS
                    connectedSignal.complete(Unit)
                }

                override fun disconnected(message: String) {
                    pendingPingResult?.complete(PingOutcome.Cancelled)
                    pendingPingResult = null
                    if (commandClient === client) {
                        commandClient = null
                        scheduleTelemetryReconnectIfNeeded()
                    }
                }

                override fun setDefaultLogLevel(level: Int) {
                    maxLogLevel = level.coerceIn(SingTunLogFilter.LEVEL_PANIC, SingTunLogFilter.LEVEL_TRACE)
                }

                override fun clearLogs() {
                    _uiState.update { it.copy(logs = emptyList()) }
                }

                override fun writeLogs(messageList: LogIterator) {
                    val allowedLevel = if (_uiState.value.showInfoLogs) {
                        maxOf(maxLogLevel, SingTunLogFilter.LEVEL_INFO)
                    } else {
                        maxLogLevel
                    }
                    val incoming = mutableListOf<String>()
                    while (messageList.hasNext()) {
                        val entry = messageList.next()
                        if (!SingTunLogFilter.shouldInclude(entry.level, allowedLevel)) continue
                        val clean = SingTunLogFilter.sanitize(entry.message)
                        if (clean.isNotEmpty()) incoming.add(clean)
                    }
                    if (incoming.isNotEmpty()) {
                        _uiState.update { state ->
                            val combined = (state.logs + incoming).takeLast(200)
                            state.copy(logs = combined)
                        }
                    }
                }

                override fun writeStatus(message: StatusMessage) {
                    _uiState.update { state ->
                        state.copy(
                            upBps = message.uplink.coerceAtLeast(0L),
                            downBps = message.downlink.coerceAtLeast(0L)
                        )
                    }
                }

                override fun writeGroups(message: OutboundGroupIterator) {}

                override fun writeOutbounds(message: OutboundGroupItemIterator) {
                    var foundProxy = false
                    var proxyDelay = 0
                    var proxyTime = 0L
                    while (message.hasNext()) {
                        val item = message.next()
                        if (item.tag == PROXY_OUTBOUND_TAG) {
                            foundProxy = true
                            proxyDelay = item.urlTestDelay
                            proxyTime = item.urlTestTime
                        }
                    }
                    if (!foundProxy) return
                    val prevKnownTime = lastKnownProxyTestTime
                    lastKnownProxyTestTime = proxyTime
                    if (!initialOutboundsReceived.isCompleted) {
                        initialOutboundsReceived.complete(Unit)
                        return
                    }
                    val activePing = pendingPingResult ?: return
                    if (SingTunStateStore.status.value != VpnStatus.CONNECTED) {
                        activePing.complete(PingOutcome.Cancelled)
                        return
                    }
                    // Ignore stale cached urlTest snapshots produced before this ping was initiated
                    if (proxyTime > 0L && proxyTime == pingBaselineTestTime && proxyTime < pingStartedAtSec) {
                        return
                    }
                    if (proxyTime == 0L && prevKnownTime == 0L && proxyDelay <= 0) {
                        activePing.complete(PingOutcome.Failed)
                        return
                    }
                    if (proxyDelay > 0 && proxyTime > 0L) {
                        activePing.complete(PingOutcome.Success(proxyDelay))
                    } else {
                        activePing.complete(PingOutcome.Failed)
                    }
                }

                override fun initializeClashMode(modeList: StringIterator, currentMode: String) {}
                override fun updateClashMode(newMode: String) {}
                override fun writeConnectionEvents(events: ConnectionEvents) {}
            }

            client = Libbox.newCommandClient(handler, options)
            commandClient = client
            // Exponential backoff (300ms -> 3000ms) while CommandServer unix socket binds
            var backoffMs = INITIAL_CONNECT_BACKOFF_MS
            while (isActive && isForeground && commandClient === client) {
                try {
                    client.connect()
                    break
                } catch (_: Exception) {
                    delay(backoffMs)
                    backoffMs = (backoffMs * 2).coerceAtMost(MAX_CONNECT_BACKOFF_MS)
                }
            }
        }
    }

    private fun scheduleTelemetryReconnectIfNeeded() {
        val status = SingTunStateStore.status.value
        if (!isForeground || (status != VpnStatus.CONNECTED && status != VpnStatus.CONNECTING)) return
        if (reconnectJob?.isActive == true) return
        val delayMs = reconnectBackoffMs
        reconnectBackoffMs = (reconnectBackoffMs * 2).coerceAtMost(MAX_CONNECT_BACKOFF_MS)
        reconnectJob = viewModelScope.launch {
            delay(delayMs)
            val cur = SingTunStateStore.status.value
            if (isForeground && (cur == VpnStatus.CONNECTED || cur == VpnStatus.CONNECTING)) {
                telemetryJob?.cancel()
                telemetryJob = null
                ensureTelemetryConnected()
            }
        }
    }

    private fun disconnectClientAsync(client: CommandClient) {
        // Independent daemon thread so onCleared() cancelling viewModelScope never drops disconnect()
        Thread({
            runCatching { client.disconnect() }
        }, "SingTunCmdClose").apply {
            isDaemon = true
            start()
        }
    }

    private fun stopTelemetry() {
        reconnectJob?.cancel()
        reconnectJob = null
        reconnectBackoffMs = INITIAL_RECONNECT_BACKOFF_MS
        telemetryJob?.cancel()
        telemetryJob = null
        pendingPingResult?.complete(PingOutcome.Cancelled)
        pendingPingResult = null
        connectedSignal = CompletableDeferred()
        initialOutboundsReceived = CompletableDeferred()
        maxLogLevel = SingTunLogFilter.LEVEL_WARN
        val client = commandClient
        commandClient = null
        if (client != null) {
            disconnectClientAsync(client)
        }
    }

    fun importUri(raw: String) {
        val text = raw.trim()
        if (text.isEmpty()) {
            showFeedback("Pano veya giriş alanı boş.", isError = true)
            return
        }
        if (SubscriptionManager.isSubscriptionUrl(text)) {
            fetchAndSaveSubscription(text, auto = false)
            return
        }
        val firstHttpLine = text.lineSequence().map { it.trim() }.firstOrNull {
            SubscriptionManager.isSubscriptionUrl(it)
        }
        if (firstHttpLine != null && !text.lowercase(Locale.US).startsWith("vless://") && !text.lowercase(Locale.US).startsWith("vmess://")) {
            fetchAndSaveSubscription(firstHttpLine, auto = false)
            return
        }
        try {
            val parsed = ShareLinkParser.parse(text)
            val updated = _uiState.value.profiles + parsed
            _uiState.update {
                it.copy(
                    profiles = updated,
                    activeProfileId = parsed.id,
                    pingMs = null,
                    feedbackMessage = "Eklendi: ${parsed.name} (SNI: ${parsed.sniDisplay})",
                    isFeedbackError = false
                )
            }
            viewModelScope.launch(Dispatchers.IO) {
                persistenceMutex.withLock {
                    repo.saveProfiles(updated)
                    saveCurrentSettingsIo { it.copy(activeProfileId = parsed.id) }
                }
                SingTunVpnService.reloadIfRunning(app)
            }
        } catch (ex: ShareLinkException) {
            showFeedback(ex.message ?: "Link ayrıştırılamadı.", isError = true)
        }
    }

    private fun maybeAutoRefreshSubscription() {
        val subUrl = _uiState.value.subscription.url
        if (subUrl.isBlank() || autoRefreshedThisSession) return
        if (SingTunStateStore.status.value != VpnStatus.CONNECTED) return
        if (SingTunStateStore.localProxyPort.value == null) return
        autoRefreshedThisSession = true
        fetchAndSaveSubscription(subUrl, auto = true)
    }

    fun refreshSubscription(auto: Boolean = false) {
        val subUrl = _uiState.value.subscription.url
        if (subUrl.isBlank()) {
            if (!auto) showFeedback("Kayıtlı abonelik bağlantısı yok.", isError = true)
            return
        }
        if (auto && SingTunStateStore.status.value != VpnStatus.CONNECTED) return
        fetchAndSaveSubscription(subUrl, auto = auto)
    }

    private fun fetchAndSaveSubscription(url: String, auto: Boolean) {
        if (_uiState.value.subscription.refreshing) return
        val statusAtStart = SingTunStateStore.status.value
        val proxyCfg = when (statusAtStart) {
            VpnStatus.CONNECTED -> SingTunStateStore.localProxyConfig.value
            VpnStatus.CONNECTING -> {
                if (!auto) {
                    showFeedback("VPN bağlanıyor; bağlantı tamamlanınca tekrar deneyin.", isError = true)
                }
                return
            }
            VpnStatus.DISCONNECTED, VpnStatus.ERROR -> {
                if (auto) return
                null
            }
        }
        if (statusAtStart == VpnStatus.CONNECTED && (proxyCfg == null || proxyCfg.port <= 0)) {
            if (!auto) {
                showFeedback("Yerel tünel proxy portu hazır değil; tekrar deneyin.", isError = true)
            }
            return
        }

        val myGen = subscriptionGeneration.incrementAndGet()
        _uiState.update { it.copy(subscription = it.subscription.copy(refreshing = true)) }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val result = SubscriptionManager.fetch(
                    urlStr = url,
                    localProxyPort = proxyCfg?.port,
                    proxyUsername = proxyCfg?.username,
                    proxyPassword = proxyCfg?.password
                )
                val (combined, nextActiveId, activeTunnelChanged, mergedCount, savedSettings) = persistenceMutex.withLock {
                    if (subscriptionGeneration.get() != myGen) {
                        return@withLock null
                    }
                    val currentProfiles = _uiState.value.profiles
                    val prevActive = _uiState.value.activeProfile
                    val prevMatchStrict = prevActive?.let { listOf(it.protocol, it.server, it.port, it.uuid, it.network, it.name) }
                    val prevMatchLoose = prevActive?.let { listOf(it.protocol, it.server, it.port, it.uuid) }
                    val prevSig = prevActive?.let(::tunnelSignature)

                    val manualProfiles = currentProfiles.filter { it.subscriptionUrl.isBlank() }
                    var matchedNewId: String? = null
                    var matchedSig: List<Any?>? = null
                    val strictHitIndex = if (prevActive != null && prevActive.subscriptionUrl.isNotBlank()) {
                        result.profiles.indexOfFirst { prof ->
                            listOf(prof.protocol, prof.server, prof.port, prof.uuid, prof.network, prof.name) == prevMatchStrict
                        }
                    } else {
                        -1
                    }
                    val looseHitIndex = if (strictHitIndex < 0 && prevActive != null && prevActive.subscriptionUrl.isNotBlank()) {
                        result.profiles.indexOfFirst { prof ->
                            listOf(prof.protocol, prof.server, prof.port, prof.uuid) == prevMatchLoose
                        }
                    } else {
                        -1
                    }
                    val matchIndex = if (strictHitIndex >= 0) strictHitIndex else looseHitIndex

                    val mergedSub = result.profiles.mapIndexed { idx, prof ->
                        if (prevActive != null && idx == matchIndex) {
                            matchedNewId = prevActive.id
                            matchedSig = tunnelSignature(prof)
                            prof.copy(id = prevActive.id)
                        } else {
                            prof
                        }
                    }
                    val nextCombined = manualProfiles + mergedSub
                    val resolvedActiveId = when {
                        prevActive != null && prevActive.subscriptionUrl.isBlank() -> prevActive.id
                        matchedNewId != null -> matchedNewId
                        mergedSub.isNotEmpty() -> mergedSub.first().id
                        else -> manualProfiles.firstOrNull()?.id
                    }
                    val tunnelChanged = when {
                        prevActive == null -> false
                        prevActive.subscriptionUrl.isBlank() -> false
                        matchedNewId != null -> prevSig != matchedSig
                        else -> true
                    }

                    repo.saveProfiles(nextCombined)
                    val persistedSettings = saveCurrentSettingsIo { cur ->
                        cur.copy(
                            activeProfileId = resolvedActiveId,
                            subscriptionUrl = result.url,
                            subscriptionUsedBytes = result.userInfo.usedBytes ?: cur.subscriptionUsedBytes,
                            subscriptionTotalBytes = result.userInfo.totalBytes ?: cur.subscriptionTotalBytes,
                            subscriptionExpireSec = result.userInfo.expireSec,
                            subscriptionServerResetDay = result.userInfo.serverResetDay,
                            subscriptionUpdatedAtSec = result.updatedAtSec
                        )
                    }
                    SubSaveResult(nextCombined, resolvedActiveId, tunnelChanged, mergedSub.size, persistedSettings)
                } ?: run {
                    _uiState.update { it.copy(subscription = it.subscription.copy(refreshing = false)) }
                    return@launch
                }

                _uiState.update {
                    it.copy(
                        profiles = combined,
                        activeProfileId = nextActiveId,
                        subscription = buildSubscriptionUiState(savedSettings, refreshing = false),
                        feedbackMessage = if (!auto) "Abonelik güncellendi ($mergedCount profil)." else it.feedbackMessage,
                        isFeedbackError = if (!auto) false else it.isFeedbackError
                    )
                }
                if (!auto && activeTunnelChanged && SingTunStateStore.status.value == VpnStatus.CONNECTED) {
                    SingTunVpnService.reloadIfRunning(app)
                }
            } catch (ex: SubscriptionFetchException) {
                _uiState.update { it.copy(subscription = it.subscription.copy(refreshing = false)) }
                if (!auto && subscriptionGeneration.get() == myGen) {
                    showFeedback(ex.message ?: "Abonelik güncellenemedi.", isError = true)
                }
            } catch (ex: Exception) {
                _uiState.update { it.copy(subscription = it.subscription.copy(refreshing = false)) }
                if (!auto && subscriptionGeneration.get() == myGen) {
                    showFeedback(ex.message ?: "Abonelik hatası.", isError = true)
                }
            }
        }
    }

    private data class SubSaveResult(
        val combined: List<ProxyProfile>,
        val nextActiveId: String?,
        val activeTunnelChanged: Boolean,
        val mergedCount: Int,
        val savedSettings: AppSettings
    )

    private fun tunnelSignature(p: ProxyProfile): List<Any?> = listOf(
        p.protocol,
        p.server,
        p.port,
        p.uuid,
        p.network,
        p.security,
        p.sni,
        p.host,
        p.wsPath,
        p.serviceName,
        p.fingerprint,
        p.alpn,
        p.allowInsecure,
        p.publicKey,
        // 3x-ui Reality shortIds pool rotates per fetch while existing session remains valid
        p.flow,
        p.alterId,
        p.cipher,
        p.maxEarlyData,
        p.earlyDataHeaderName
    )

    fun removeSubscription() {
        subscriptionGeneration.incrementAndGet()
        val wasActiveSub = _uiState.value.activeProfile?.subscriptionUrl?.isNotBlank() == true
        val wasConnected = SingTunStateStore.status.value == VpnStatus.CONNECTED ||
            SingTunStateStore.status.value == VpnStatus.CONNECTING
        if (wasActiveSub && wasConnected) {
            SingTunVpnService.stop(app)
        }
        val manualOnly = _uiState.value.profiles.filter { it.subscriptionUrl.isBlank() }
        val nextActive = if (wasActiveSub) manualOnly.firstOrNull()?.id else _uiState.value.activeProfileId
        _uiState.update {
            it.copy(
                profiles = manualOnly,
                activeProfileId = nextActive,
                subscription = SubscriptionUiState(refreshing = false),
                feedbackMessage = "Abonelik ve abonelik profilleri kaldırıldı.",
                isFeedbackError = false
            )
        }
        viewModelScope.launch(Dispatchers.IO) {
            persistenceMutex.withLock {
                repo.saveProfiles(manualOnly)
                saveCurrentSettingsIo { cur ->
                    cur.copy(
                        activeProfileId = nextActive,
                        subscriptionUrl = "",
                        subscriptionUsedBytes = null,
                        subscriptionTotalBytes = null,
                        subscriptionExpireSec = null,
                        subscriptionServerResetDay = null,
                        subscriptionUpdatedAtSec = null
                    )
                }
            }
        }
    }

    fun setSubscriptionResetDay(day: Int?) {
        val sanitized = day?.takeIf { it in 1..31 }
        viewModelScope.launch(Dispatchers.IO) {
            val savedSettings = persistenceMutex.withLock {
                saveCurrentSettingsIo { it.copy(subscriptionResetDay = sanitized) }
            }
            _uiState.update {
                it.copy(subscription = buildSubscriptionUiState(savedSettings))
            }
        }
    }

    fun selectProfile(profileId: String) {
        val exists = _uiState.value.profiles.any { it.id == profileId }
        if (!exists) return
        _uiState.update { it.copy(activeProfileId = profileId, pingMs = null) }
        viewModelScope.launch(Dispatchers.IO) {
            persistenceMutex.withLock {
                saveCurrentSettingsIo { it.copy(activeProfileId = profileId) }
            }
            SingTunVpnService.reloadIfRunning(app)
        }
    }

    fun deleteProfile(profileId: String) {
        val wasActive = _uiState.value.activeProfileId == profileId
        val wasConnected = SingTunStateStore.status.value == VpnStatus.CONNECTED ||
            SingTunStateStore.status.value == VpnStatus.CONNECTING
        if (wasActive && wasConnected) {
            SingTunVpnService.stop(app)
        }
        val remaining = _uiState.value.profiles.filterNot { it.id == profileId }
        val nextActive = if (wasActive) remaining.firstOrNull()?.id else _uiState.value.activeProfileId
        _uiState.update { it.copy(profiles = remaining, activeProfileId = nextActive) }
        viewModelScope.launch(Dispatchers.IO) {
            persistenceMutex.withLock {
                repo.saveProfiles(remaining)
                saveCurrentSettingsIo { it.copy(activeProfileId = nextActive) }
            }
        }
    }

    fun setBlockIpv6(enabled: Boolean) {
        _uiState.update { it.copy(blockIpv6 = enabled, pingMs = null) }
        viewModelScope.launch(Dispatchers.IO) {
            persistenceMutex.withLock {
                saveCurrentSettingsIo { it.copy(blockIpv6 = enabled) }
            }
            SingTunVpnService.reloadIfRunning(app)
        }
    }

    fun setBlockAds(enabled: Boolean) {
        _uiState.update { it.copy(blockAds = enabled, pingMs = null) }
        viewModelScope.launch(Dispatchers.IO) {
            persistenceMutex.withLock {
                saveCurrentSettingsIo { it.copy(blockAds = enabled) }
            }
            SingTunVpnService.reloadIfRunning(app)
            if (enabled) {
                withContext(Dispatchers.Main) {
                    maybeAutoUpdateAdblockRuleSets()
                }
            }
        }
    }

    fun setAdblockDualLayerDns(enabled: Boolean) {
        autoUpdatedRuleSetsThisSession = false
        _uiState.update { state ->
            state.copy(
                adblock = state.adblock.copy(dualLayerDns = enabled),
                pingMs = null
            )
        }
        viewModelScope.launch(Dispatchers.IO) {
            val saved = persistenceMutex.withLock {
                saveCurrentSettingsIo { it.copy(adblockDualLayerDns = enabled) }
            }
            val snap = ruleSetManager.resolveAvailable(dualLayerPro = enabled)
            _uiState.update { state ->
                state.copy(adblock = buildAdblockUiState(saved, snap))
            }
            if (_uiState.value.blockAds) {
                SingTunVpnService.reloadIfRunning(app)
                withContext(Dispatchers.Main) {
                    maybeAutoUpdateAdblockRuleSets()
                }
            }
        }
    }

    fun addWhitelistDomain(raw: String) {
        val normalized = SingBoxConfigBuilder.normalizeAllowlistDomain(raw)
        if (normalized == null) {
            showFeedback("Geçerli bir alan adı girin (ör. garanti.com.tr).", isError = true)
            return
        }
        if (normalized in SingBoxConfigBuilder.BUILTIN_SAFE_ALLOWLIST_DOMAINS) {
            showFeedback("$normalized zaten yerleşik güvenli listede.", isError = false)
            return
        }
        val current = _uiState.value.adblock.whitelistDomains
        if (normalized in current) {
            showFeedback("$normalized zaten istisna listesinde.", isError = false)
            return
        }
        val updated = (current + normalized).sorted()
        _uiState.update { state ->
            state.copy(
                adblock = state.adblock.copy(whitelistDomains = updated),
                feedbackMessage = "İstisna eklendi: $normalized",
                isFeedbackError = false
            )
        }
        viewModelScope.launch(Dispatchers.IO) {
            persistenceMutex.withLock {
                saveCurrentSettingsIo { it.copy(adblockWhitelistDomains = updated) }
            }
            if (_uiState.value.blockAds) {
                SingTunVpnService.reloadIfRunning(app)
            }
        }
    }

    fun removeWhitelistDomain(domain: String) {
        val updated = _uiState.value.adblock.whitelistDomains.filterNot { it == domain }
        _uiState.update { state ->
            state.copy(adblock = state.adblock.copy(whitelistDomains = updated))
        }
        viewModelScope.launch(Dispatchers.IO) {
            persistenceMutex.withLock {
                saveCurrentSettingsIo { it.copy(adblockWhitelistDomains = updated) }
            }
            if (_uiState.value.blockAds) {
                SingTunVpnService.reloadIfRunning(app)
            }
        }
    }

    fun toggleBypassPackage(packageName: String) {
        val clean = packageName.trim()
        if (clean.isEmpty()) return
        val current = _uiState.value.adblock.bypassPackages
        val updated = if (clean in current) {
            current.filterNot { it == clean }
        } else {
            (current + clean).distinct()
        }
        _uiState.update { state ->
            state.copy(adblock = state.adblock.copy(bypassPackages = updated))
        }
        viewModelScope.launch(Dispatchers.IO) {
            persistenceMutex.withLock {
                saveCurrentSettingsIo { it.copy(adblockBypassPackages = updated) }
            }
            if (_uiState.value.blockAds) {
                SingTunVpnService.reloadIfRunning(app)
            }
        }
    }

    fun loadInstalledApps() {
        val cur = _uiState.value.adblock
        if (cur.loadingApps || cur.installedApps.isNotEmpty()) return
        _uiState.update { it.copy(adblock = it.adblock.copy(loadingApps = true)) }
        viewModelScope.launch(Dispatchers.IO) {
            val apps = runCatching {
                val pm = app.packageManager
                val launcherIntent = Intent(Intent.ACTION_MAIN).apply {
                    addCategory(Intent.CATEGORY_LAUNCHER)
                }
                val resolved = pm.queryIntentActivities(launcherIntent, 0)
                val byPkg = linkedMapOf<String, String>()
                for (ri in resolved) {
                    val pkg = ri.activityInfo?.packageName?.trim().orEmpty()
                    if (pkg.isEmpty() || pkg == app.packageName) continue
                    if (pkg !in byPkg) {
                        val label = runCatching { ri.loadLabel(pm).toString().trim() }
                            .getOrDefault("")
                            .ifBlank { pkg }
                        byPkg[pkg] = label
                    }
                }
                byPkg.entries
                    .map { InstalledAppInfo(packageName = it.key, label = it.value) }
                    .sortedBy { it.label.lowercase(Locale.getDefault()) }
            }.getOrDefault(emptyList())
            _uiState.update { state ->
                state.copy(
                    adblock = state.adblock.copy(
                        installedApps = apps,
                        loadingApps = false
                    )
                )
            }
        }
    }

    private fun maybeAutoUpdateAdblockRuleSets() {
        val state = _uiState.value
        if (!state.blockAds || autoUpdatedRuleSetsThisSession || state.adblock.updatingRuleSets) return
        if (SingTunStateStore.status.value != VpnStatus.CONNECTED) return
        val proxyCfg = SingTunStateStore.localProxyConfig.value ?: return
        if (proxyCfg.port <= 0) return

        val dualLayerPro = state.adblock.dualLayerDns
        viewModelScope.launch(Dispatchers.IO) {
            if (!ruleSetManager.needsAutoUpdate(dualLayerPro = dualLayerPro)) return@launch
            withContext(Dispatchers.Main) {
                if (!autoUpdatedRuleSetsThisSession) {
                    autoUpdatedRuleSetsThisSession = true
                    refreshAdblockRuleSets(auto = true)
                }
            }
        }
    }

    fun refreshAdblockRuleSets(auto: Boolean = false) {
        if (_uiState.value.adblock.updatingRuleSets) return
        if (SingTunStateStore.status.value != VpnStatus.CONNECTED) {
            if (!auto) {
                showFeedback("Listeleri mobil kotadan yemeden güncellemek için önce VPN'e bağlanın.", isError = true)
            }
            return
        }
        val proxyCfg = SingTunStateStore.localProxyConfig.value
        if (proxyCfg == null || proxyCfg.port <= 0) {
            if (!auto) {
                showFeedback("Yerel tünel proxy portu hazır değil; birkaç saniye sonra tekrar deneyin.", isError = true)
            }
            return
        }

        val dualLayerPro = _uiState.value.adblock.dualLayerDns
        _uiState.update { it.copy(adblock = it.adblock.copy(updatingRuleSets = true)) }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val res = ruleSetManager.updateAll(
                    dualLayerPro = dualLayerPro,
                    localProxyPort = proxyCfg.port,
                    proxyUsername = proxyCfg.username,
                    proxyPassword = proxyCfg.password
                )
                val snap = ruleSetManager.resolveAvailable(dualLayerPro = dualLayerPro)
                _uiState.update { state ->
                    state.copy(
                        adblock = state.adblock.copy(
                            loadedRuleSets = snap.loadedCount,
                            expectedRuleSets = snap.totalExpectedCount,
                            lastUpdatedLabel = formatUpdatedTimestamp(snap.lastUpdatedAtSec),
                            updatingRuleSets = false
                        )
                    )
                }
                if (res.anyChanged && _uiState.value.blockAds && SingTunStateStore.status.value == VpnStatus.CONNECTED) {
                    SingTunVpnService.reloadIfRunning(app)
                }
                if (!auto) {
                    val msg = when {
                        res.downloadedCount > 0 && res.failedCount == 0 ->
                            "Reklam kural listeleri güncellendi (${snap.loadedCount}/${snap.totalExpectedCount})."
                        res.downloadedCount > 0 ->
                            "Kısmi güncelleme tamamlandı (${snap.loadedCount}/${snap.totalExpectedCount}, ${res.failedCount} başarısız)."
                        res.unchangedCount > 0 && res.failedCount == 0 ->
                            "Kural listeleri zaten güncel (${snap.loadedCount}/${snap.totalExpectedCount})."
                        else ->
                            "Kural listeleri indirilemedi; AdGuard DNS yedeği aktif kalır."
                    }
                    showFeedback(msg, isError = res.downloadedCount == 0 && res.unchangedCount == 0)
                }
            } catch (ex: Exception) {
                _uiState.update { it.copy(adblock = it.adblock.copy(updatingRuleSets = false)) }
                if (!auto) {
                    showFeedback(ex.message ?: "Kural listeleri güncellenemedi.", isError = true)
                }
            }
        }
    }

    fun measurePing(silent: Boolean = false) {
        if (!isForeground) return
        if (SingTunStateStore.status.value != VpnStatus.CONNECTED) {
            if (!silent) showFeedback("Gecikme ölçmek için önce bağlanın.", isError = true)
            return
        }
        if (_uiState.value.isPinging) return
        ensureTelemetryConnected()
        _uiState.update { it.copy(isPinging = true) }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val ready = withTimeoutOrNull(4_000L) {
                    connectedSignal.await()
                    initialOutboundsReceived.await()
                    true
                } ?: false
                val client = commandClient
                if (!ready || client == null) {
                    _uiState.update { it.copy(pingMs = null, isPinging = false) }
                    if (!silent && isForeground && SingTunStateStore.status.value == VpnStatus.CONNECTED) {
                        showFeedback("Gecikme testi bağlantısı kurulamadı.", isError = true)
                    }
                    return@launch
                }
                val pingDeferred = CompletableDeferred<PingOutcome>()
                pingBaselineTestTime = lastKnownProxyTestTime
                pingStartedAtSec = Instant.now().epochSecond
                pendingPingResult = pingDeferred
                try {
                    try {
                        client.urlTest(PROXY_OUTBOUND_TAG)
                    } catch (_: Exception) {
                        delay(300)
                        client.urlTest(PROXY_OUTBOUND_TAG)
                    }
                } catch (ex: Exception) {
                    if (pendingPingResult === pingDeferred) {
                        pendingPingResult = null
                    }
                    _uiState.update { it.copy(pingMs = null, isPinging = false) }
                    if (!silent && isForeground && SingTunStateStore.status.value == VpnStatus.CONNECTED) {
                        showFeedback(ex.message ?: "Gecikme testi başlatılamadı.", isError = true)
                    }
                    return@launch
                }
                val outcome = withTimeoutOrNull(PING_TIMEOUT_MS) { pingDeferred.await() } ?: PingOutcome.Failed
                if (pendingPingResult === pingDeferred) {
                    pendingPingResult = null
                }
                when (outcome) {
                    is PingOutcome.Success -> {
                        _uiState.update { it.copy(pingMs = outcome.delayMs, isPinging = false) }
                    }
                    PingOutcome.Cancelled -> {
                        // Cancelled by foreground stop / disconnect: clear spinner without scary red banner
                        _uiState.update { it.copy(isPinging = false) }
                    }
                    PingOutcome.Failed -> {
                        _uiState.update { it.copy(pingMs = null, isPinging = false) }
                        if (!silent && isForeground && SingTunStateStore.status.value == VpnStatus.CONNECTED) {
                            showFeedback("Gecikme testi zaman aşımına uğradı veya sunucu yanıt vermedi.", isError = true)
                        }
                    }
                }
            } catch (_: Exception) {
                pendingPingResult = null
                _uiState.update { it.copy(pingMs = null, isPinging = false) }
                if (!silent && isForeground && SingTunStateStore.status.value == VpnStatus.CONNECTED) {
                    showFeedback("Gecikme testi zaman aşımına uğradı.", isError = true)
                }
            }
        }
    }

    fun clearLogs() {
        _uiState.update { it.copy(logs = emptyList()) }
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { commandClient?.clearLogs() }
        }
    }

    fun setShowInfoLogs(enabled: Boolean) {
        _uiState.update { it.copy(showInfoLogs = enabled) }
    }

    fun showFeedback(message: String, isError: Boolean) {
        _uiState.update { it.copy(feedbackMessage = message, isFeedbackError = isError) }
    }

    fun clearFeedback() {
        _uiState.update { it.copy(feedbackMessage = null) }
    }

    override fun onCleared() {
        stopTelemetry()
        super.onCleared()
    }
}
