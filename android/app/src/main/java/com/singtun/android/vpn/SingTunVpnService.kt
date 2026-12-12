package com.singtun.android.vpn

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.singtun.android.MainActivity
import com.singtun.android.R
import com.singtun.android.SingTunApp
import com.singtun.android.config.AdblockConfig
import com.singtun.android.config.SingBoxConfigBuilder
import com.singtun.android.data.AppSettings
import com.singtun.android.model.ProxyProfile
import com.singtun.android.model.VpnStatus
import io.nekohasekai.libbox.CommandServer
import io.nekohasekai.libbox.CommandServerHandler
import io.nekohasekai.libbox.OverrideOptions
import io.nekohasekai.libbox.SystemProxyStatus
import java.net.InetAddress
import java.net.ServerSocket
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class SingTunVpnService : VpnService(), CommandServerHandler {

    private data class ActiveTunnelSnapshot(
        val configJson: String,
        val profileName: String,
        val sniDisplay: String,
        val proxyPort: Int,
        val proxyUsername: String,
        val proxyPassword: String,
        val appliedSettings: AppSettings
    )

    companion object {
        const val ACTION_START = "com.singtun.android.action.START"
        const val ACTION_STOP = "com.singtun.android.action.STOP"
        const val ACTION_RELOAD = "com.singtun.android.action.RELOAD"
        private const val EXTRA_GENERATION = "com.singtun.android.extra.GENERATION"
        private const val CHANNEL_ID = "singtun_vpn_channel"
        private const val ALERT_CHANNEL_ID = "singtun_vpn_alert_channel"
        private const val NOTIFICATION_ID = 1001
        private const val ALERT_NOTIFICATION_ID = 1002

        fun start(context: Context) {
            val gen = SingTunStateStore.markStartRequested()
            val intent = Intent(context, SingTunVpnService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_GENERATION, gen)
            }
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            }.onFailure { ex ->
                if (SingTunStateStore.currentGeneration() == gen) {
                    SingTunStateStore.updateState(
                        VpnStatus.ERROR,
                        ex.message ?: "VPN servisi başlatılamadı."
                    )
                }
            }
        }

        fun stop(context: Context) {
            SingTunStateStore.markStopRequested()
            val service = SingTunStateStore.currentService()
            if (service == null) {
                SingTunStateStore.updateState(VpnStatus.DISCONNECTED, null)
                return
            }
            service.requestStopDirect()
        }

        fun reloadIfRunning(context: Context) {
            val status = SingTunStateStore.status.value
            val service = SingTunStateStore.currentService()
            if (service != null && (status == VpnStatus.CONNECTED || status == VpnStatus.CONNECTING)) {
                val expectedGen = SingTunStateStore.markReloadRequested()
                service.requestReloadDirect(expectedGen)
            }
        }
    }

    private val workerExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "SingTunVpnWorker").apply { isDaemon = true }
    }
    private val interruptExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "SingTunVpnInterrupt").apply { isDaemon = true }
    }
    private val isDestroyed = AtomicBoolean(false)
    private val isForegroundPromoted = AtomicBoolean(false)
    private val isPowerReceiverRegistered = AtomicBoolean(false)
    private val isDevicePaused = AtomicBoolean(false)
    private val teardownLock = Any()

    private val powerStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED -> {
                    val pm = getSystemService(PowerManager::class.java)
                    if (pm?.isDeviceIdleMode == true) {
                        requestPauseIfRunning()
                    } else {
                        requestWakeIfPaused()
                    }
                }
                Intent.ACTION_SCREEN_ON -> {
                    requestWakeIfPaused()
                }
            }
        }
    }

    @Volatile
    private var latestStartId: Int = -1

    @Volatile
    private var stoppedDueToError = false

    @Volatile
    private var platformBridge: LibboxPlatformBridge? = null

    @Volatile
    private var commandServer: CommandServer? = null

    @Volatile
    private var lastWorkingSnapshot: ActiveTunnelSnapshot? = null

    override fun onBind(intent: Intent?): IBinder? {
        if (intent?.action == SERVICE_INTERFACE) {
            return super.onBind(intent)
        }
        return null
    }

    override fun onCreate() {
        super.onCreate()
        isDestroyed.set(false)
        SingTunStateStore.attachService(this)
        ensureNotificationChannel()
        registerPowerStateReceiver()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        val action = intent?.action
        when (action) {
            ACTION_STOP -> {
                // Prevent Android 12+ ForegroundServiceDidNotStartInTimeException if ACTION_STOP arrives
                // while a pending startForegroundService() launch has not yet called startForeground().
                if (!isForegroundPromoted.get()) {
                    promoteForeground("Bağlantı kesiliyor...")
                }
                SingTunStateStore.markStopRequested()
                interruptInFlightStart()
                enqueueWorker { stopTunnelInternal(startId) }
                return START_NOT_STICKY
            }
            ACTION_RELOAD -> {
                promoteForeground("Yeniden yapılandırılıyor...")
                if (!SingTunStateStore.isStartDesired()) {
                    enqueueWorker { stopTunnelInternal(startId) }
                    return START_NOT_STICKY
                }
                val expectedGen = SingTunStateStore.currentGeneration()
                enqueueWorker { startOrReloadInternal(expectedGen, isReload = true, startId = startId) }
                return START_STICKY
            }
            else -> {
                val isDirectStartWithoutGen = action == ACTION_START && !intent.hasExtra(EXTRA_GENERATION)
                if (intent == null || action == SERVICE_INTERFACE || isDirectStartWithoutGen) {
                    // System restarted sticky VPN service, Android Always-on VPN, or direct ACTION_START
                    SingTunStateStore.markStartRequested()
                }
                promoteForeground("TUN bağlantısı başlatılıyor...")
                if (!SingTunStateStore.isStartDesired()) {
                    enqueueWorker { stopTunnelInternal(startId) }
                    return START_NOT_STICKY
                }
                val expectedGen = SingTunStateStore.currentGeneration()
                enqueueWorker { startOrReloadInternal(expectedGen, isReload = false, startId = startId) }
                return START_STICKY
            }
        }
    }

    override fun onRevoke() {
        SingTunStateStore.markStopRequested()
        interruptInFlightStart()
        enqueueWorker { stopTunnelInternal(startId = null) }
        super.onRevoke()
    }

    override fun onDestroy() {
        isDestroyed.set(true)
        unregisterPowerStateReceiver()
        SingTunStateStore.markStopRequested()
        interruptInFlightStart()
        SingTunStateStore.detachService(this)
        if (!stoppedDueToError && SingTunStateStore.status.value != VpnStatus.ERROR) {
            SingTunStateStore.updateState(VpnStatus.DISCONNECTED, null)
        }
        val finishedFast = runCatching {
            workerExecutor.execute { teardownNativeResources() }
            workerExecutor.shutdown()
            workerExecutor.awaitTermination(200, TimeUnit.MILLISECONDS)
        }.getOrDefault(false)
        if (finishedFast) {
            runCatching { interruptExecutor.shutdownNow() }
        } else {
            // Never block Main Thread with synchronous JNI teardown; finish cleanup off-thread.
            Thread({
                runCatching { workerExecutor.awaitTermination(1500, TimeUnit.MILLISECONDS) }
                teardownNativeResources()
                runCatching { workerExecutor.shutdownNow() }
                runCatching { interruptExecutor.shutdownNow() }
            }, "SingTunTeardown").apply {
                isDaemon = true
                start()
            }
        }
        super.onDestroy()
    }

    private fun requestStopDirect() {
        interruptInFlightStart()
        enqueueWorker { stopTunnelInternal(startId = null) }
    }

    private fun requestReloadDirect(expectedGen: Long) {
        enqueueWorker { startOrReloadInternal(expectedGen, isReload = true, startId = null) }
    }

    private fun enqueueWorker(block: () -> Unit) {
        if (isDestroyed.get() || workerExecutor.isShutdown) return
        runCatching { workerExecutor.execute(block) }
    }

    private fun registerPowerStateReceiver() {
        if (isDestroyed.get()) return
        if (isPowerReceiverRegistered.compareAndSet(false, true)) {
            val filter = IntentFilter().apply {
                addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
                addAction(Intent.ACTION_SCREEN_ON)
            }
            runCatching {
                ContextCompat.registerReceiver(
                    this,
                    powerStateReceiver,
                    filter,
                    ContextCompat.RECEIVER_NOT_EXPORTED
                )
            }.onFailure {
                isPowerReceiverRegistered.set(false)
            }
        }
    }

    private fun unregisterPowerStateReceiver() {
        if (isPowerReceiverRegistered.compareAndSet(true, false)) {
            runCatching { unregisterReceiver(powerStateReceiver) }
        }
    }

    private fun requestPauseIfRunning() {
        if (isDestroyed.get() || !SingTunStateStore.isStartDesired()) return
        if (commandServer == null) return
        if (isDevicePaused.compareAndSet(false, true)) {
            enqueueWorker {
                if (!isDestroyed.get() && SingTunStateStore.isStartDesired() && isDevicePaused.get()) {
                    runCatching { commandServer?.pause() }
                }
            }
        }
    }

    private fun requestWakeIfPaused() {
        if (isDevicePaused.compareAndSet(true, false)) {
            enqueueWorker {
                if (!isDestroyed.get() && SingTunStateStore.isStartDesired() && !isDevicePaused.get()) {
                    runCatching { commandServer?.wake() }
                }
            }
        }
    }

    private fun interruptInFlightStart() {
        val srv = commandServer ?: return
        if (interruptExecutor.isShutdown) return
        runCatching {
            interruptExecutor.execute {
                runCatching { srv.closeService() }
            }
        }
    }

    private fun allocateLoopbackPort(): Int = runCatching {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
    }.getOrDefault(0)

    private fun isBindPortConflict(ex: Exception): Boolean {
        val msg = ex.message.orEmpty().lowercase()
        return "address already in use" in msg || "bind" in msg && "local-sub-in" in msg
    }

    private fun ensureCommandServer(): CommandServer {
        commandServer?.let { return it }
        val bridge = LibboxPlatformBridge(this)
        val server = CommandServer(this, bridge)
        try {
            server.start()
        } catch (ex: Exception) {
            runCatching { server.close() }
            runCatching { bridge.close() }
            throw ex
        }
        platformBridge = bridge
        commandServer = server
        return server
    }

    private fun startOrReloadInternal(expectedGen: Long, isReload: Boolean, startId: Int?) {
        if (isDestroyed.get() || !SingTunStateStore.isStartDesired()) {
            stopTunnelInternal(startId)
            return
        }
        if (expectedGen != SingTunStateStore.currentGeneration()) {
            return
        }

        val app = application as SingTunApp
        val repo = app.profileRepository
        val settings = repo.loadSettings()
        val profiles = repo.loadProfiles()
        val profile: ProxyProfile? = profiles.firstOrNull { it.id == settings.activeProfileId }
            ?: profiles.firstOrNull()

        if (profile == null) {
            stoppedDueToError = true
            teardownNativeResources()
            val msg = "Önce bir vless:// veya vmess:// profili ekleyin."
            SingTunStateStore.updateState(VpnStatus.ERROR, msg)
            showDisconnectAlertNotification(msg)
            stopForegroundAndSelf(startId)
            return
        }

        if (prepare(this) != null) {
            stoppedDueToError = true
            teardownNativeResources()
            val msg = "VPN izni verilmedi."
            SingTunStateStore.updateState(VpnStatus.ERROR, msg)
            showDisconnectAlertNotification(msg)
            stopForegroundAndSelf(startId)
            return
        }

        stoppedDueToError = false
        val previousSnapshot = lastWorkingSnapshot
        if (!isReload || previousSnapshot == null) {
            SingTunStateStore.updateState(VpnStatus.CONNECTING, null, profile.name, localProxyPort = null)
        }
        try {
            registerPowerStateReceiver()
            val server = ensureCommandServer()
            val ruleSetSnapshot = if (settings.blockAds) {
                app.adblockRuleSetManager.resolveAvailable(dualLayerPro = settings.adblockDualLayerDns)
            } else {
                null
            }
            val adblockConfig = AdblockConfig(
                dualLayerDns = settings.adblockDualLayerDns,
                userWhitelistDomains = settings.adblockWhitelistDomains,
                bypassPackages = settings.adblockBypassPackages,
                localRuleSets = ruleSetSnapshot?.entries.orEmpty()
            )
            val hasPackageRules = settings.blockAds && adblockConfig.bypassPackages.any { it.isNotBlank() }
            platformBridge?.updatePackageRulesState(hasPackageRules)
            isDevicePaused.set(false)
            var proxyPort = allocateLoopbackPort()
            val proxyUsername = "st-" + UUID.randomUUID().toString().replace("-", "").take(12)
            val proxyPassword = UUID.randomUUID().toString().replace("-", "")
            val override = OverrideOptions().apply { autoRedirect = false }
            var activeConfigJson = SingBoxConfigBuilder.build(
                profile = profile,
                blockIpv6 = settings.blockIpv6,
                blockAds = settings.blockAds,
                localHttpPort = proxyPort,
                localHttpUsername = proxyUsername,
                localHttpPassword = proxyPassword,
                adblock = adblockConfig
            )
            // Keep existing TUN alive until establish() atomically swaps in the new descriptor
            try {
                server.startOrReloadService(activeConfigJson, override)
            } catch (ex: Exception) {
                if (proxyPort > 0 && isBindPortConflict(ex) && SingTunStateStore.isStartDesired() && !isDestroyed.get()) {
                    proxyPort = allocateLoopbackPort()
                    activeConfigJson = SingBoxConfigBuilder.build(
                        profile = profile,
                        blockIpv6 = settings.blockIpv6,
                        blockAds = settings.blockAds,
                        localHttpPort = proxyPort,
                        localHttpUsername = proxyUsername,
                        localHttpPassword = proxyPassword,
                        adblock = adblockConfig
                    )
                    server.startOrReloadService(activeConfigJson, override)
                } else {
                    throw ex
                }
            }

            if (isDestroyed.get() || !SingTunStateStore.isStartDesired()) {
                stopTunnelInternal(startId)
                return
            }
            if (expectedGen != SingTunStateStore.currentGeneration()) {
                // Newer reload is already queued right behind in workerExecutor
                return
            }

            lastWorkingSnapshot = ActiveTunnelSnapshot(
                configJson = activeConfigJson,
                profileName = profile.name,
                sniDisplay = profile.sniDisplay,
                proxyPort = proxyPort,
                proxyUsername = proxyUsername,
                proxyPassword = proxyPassword,
                appliedSettings = settings
            )
            cancelDisconnectAlertNotification()
            promoteForeground("TUN Aktif · ${profile.name} (SNI: ${profile.sniDisplay})")
            SingTunStateStore.updateState(
                VpnStatus.CONNECTED,
                null,
                profile.name,
                localProxyPort = proxyPort.takeIf { it > 0 },
                localProxyUsername = proxyUsername,
                localProxyPassword = proxyPassword
            )
        } catch (ex: Exception) {
            if (isDestroyed.get() || !SingTunStateStore.isStartDesired()) {
                stopTunnelInternal(startId)
                return
            }
            if (expectedGen != SingTunStateStore.currentGeneration()) {
                // Newer reload is already queued right behind in workerExecutor
                return
            }
            val msg = ex.message ?: "TUN başlatılamadı."
            val rollbackServer = commandServer
            if (isReload && previousSnapshot != null && rollbackServer != null) {
                val prev = previousSnapshot.appliedSettings
                val prevHasPackageRules = prev.blockAds && prev.adblockBypassPackages.any { it.isNotBlank() }
                platformBridge?.updatePackageRulesState(prevHasPackageRules)
                isDevicePaused.set(false)
                val rolledBack = runCatching {
                    val override = OverrideOptions().apply { autoRedirect = false }
                    rollbackServer.startOrReloadService(previousSnapshot.configJson, override)
                }.isSuccess
                if (rolledBack && !isDestroyed.get() && SingTunStateStore.isStartDesired()) {
                    lastWorkingSnapshot = previousSnapshot
                    runCatching {
                        repo.updateSettings { cur ->
                            cur.copy(
                                activeProfileId = prev.activeProfileId,
                                blockIpv6 = prev.blockIpv6,
                                blockAds = prev.blockAds,
                                adblockDualLayerDns = prev.adblockDualLayerDns,
                                adblockWhitelistDomains = prev.adblockWhitelistDomains,
                                adblockBypassPackages = prev.adblockBypassPackages
                            )
                        }
                    }
                    val rollbackMsg = "Ayar uygulanamadı; önceki güvenli tünel korundu: $msg"
                    promoteForeground("TUN Aktif · ${previousSnapshot.profileName} (SNI: ${previousSnapshot.sniDisplay})")
                    SingTunStateStore.updateState(
                        VpnStatus.CONNECTED,
                        rollbackMsg,
                        previousSnapshot.profileName,
                        localProxyPort = previousSnapshot.proxyPort.takeIf { it > 0 },
                        localProxyUsername = previousSnapshot.proxyUsername,
                        localProxyPassword = previousSnapshot.proxyPassword
                    )
                    SingTunStateStore.notifyReloadRolledBack(rollbackMsg)
                    return
                }
            }
            stoppedDueToError = true
            teardownNativeResources()
            SingTunStateStore.updateState(VpnStatus.ERROR, msg, profile.name, localProxyPort = null)
            showDisconnectAlertNotification(msg)
            stopForegroundAndSelf(startId)
        }
    }

    private fun teardownNativeResources() {
        synchronized(teardownLock) {
            isDevicePaused.set(false)
            val server = commandServer
            val bridge = platformBridge
            commandServer = null
            platformBridge = null
            lastWorkingSnapshot = null
            if (!interruptExecutor.isShutdown) {
                runCatching { interruptExecutor.submit {}.get(300, TimeUnit.MILLISECONDS) }
            }
            runCatching { server?.closeService() }
            runCatching { server?.close() }
            runCatching { bridge?.close() }
        }
    }

    private fun stopTunnelInternal(startId: Int?) {
        if (!isDestroyed.get() && SingTunStateStore.isStartDesired()) {
            return
        }
        stoppedDueToError = false
        unregisterPowerStateReceiver()
        teardownNativeResources()
        SingTunStateStore.updateState(VpnStatus.DISCONNECTED, null)
        stopForegroundAndSelf(startId)
    }

    private fun stopForegroundAndSelf(startId: Int?) {
        if (!isDestroyed.get() && !stoppedDueToError && SingTunStateStore.isStartDesired()) {
            return
        }
        isForegroundPromoted.set(false)
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        val targetStartId = startId?.takeIf { it > 0 } ?: latestStartId.takeIf { it > 0 }
        if (targetStartId != null) {
            stopSelf(targetStartId)
        } else {
            stopSelf()
        }
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val mgr = getSystemService(NotificationManager::class.java)
            val channel = NotificationChannel(
                CHANNEL_ID,
                "SingTun VPN",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Aktif TUN bağlantı durumu"
                setShowBadge(false)
            }
            val alertChannel = NotificationChannel(
                ALERT_CHANNEL_ID,
                "SingTun Güvenlik Uyarıları",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Beklenmeyen VPN kesintisi ve mobil kota uyarıları"
            }
            mgr.createNotificationChannel(channel)
            mgr.createNotificationChannel(alertChannel)
        }
    }

    private fun showDisconnectAlertNotification(reason: String) {
        val openAppIntent = PendingIntent.getActivity(
            this,
            3,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(this, ALERT_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_shield_tile)
            .setContentTitle("VPN Kesildi — Mobil Kota Korumasız")
            .setContentText(reason)
            .setStyle(NotificationCompat.BigTextStyle().bigText(reason))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ERROR)
            .setAutoCancel(true)
            .setContentIntent(openAppIntent)
            .build()
        runCatching {
            val mgr = getSystemService(NotificationManager::class.java)
            mgr.notify(ALERT_NOTIFICATION_ID, notification)
        }
    }

    private fun cancelDisconnectAlertNotification() {
        runCatching {
            val mgr = getSystemService(NotificationManager::class.java)
            mgr.cancel(ALERT_NOTIFICATION_ID)
        }
    }

    private fun promoteForeground(subtitle: String) {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, SingTunVpnService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_shield_tile)
            .setContentTitle("SingTun TUN Koruması")
            .setContentText(subtitle)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(openAppIntent)
            .addAction(0, "Bağlantıyı Kes", stopIntent)
            .build()

        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            isForegroundPromoted.set(true)
        }
    }

    // CommandServerHandler
    override fun serviceStop() {
        SingTunStateStore.markStopRequested()
        enqueueWorker { stopTunnelInternal(startId = null) }
    }

    override fun serviceReload() {
        if (!SingTunStateStore.isStartDesired()) return
        val expectedGen = SingTunStateStore.markReloadRequested()
        enqueueWorker { startOrReloadInternal(expectedGen, isReload = true, startId = null) }
    }

    override fun getSystemProxyStatus(): SystemProxyStatus =
        SystemProxyStatus().apply {
            available = false
            enabled = false
        }

    override fun setSystemProxyEnabled(enabled: Boolean) {}
    override fun triggerNativeCrash() {}
    override fun writeDebugMessage(message: String) {}
    override fun connectSSHAgent(): Int = -1
}
