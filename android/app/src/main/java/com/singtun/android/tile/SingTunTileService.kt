package com.singtun.android.tile

import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.SystemClock
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.singtun.android.model.VpnStatus
import com.singtun.android.vpn.SingTunStateStore
import com.singtun.android.vpn.SingTunVpnService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

class SingTunTileService : TileService() {

    private val tileScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var listenJob: Job? = null
    private var lastClickElapsedMs = 0L

    override fun onStartListening() {
        super.onStartListening()
        syncTile()
        listenJob?.cancel()
        listenJob = tileScope.launch {
            combine(
                SingTunStateStore.status,
                SingTunStateStore.activeProfileName
            ) { _, _ -> Unit }.collect {
                syncTile()
            }
        }
    }

    override fun onStopListening() {
        listenJob?.cancel()
        listenJob = null
        super.onStopListening()
    }

    override fun onDestroy() {
        listenJob?.cancel()
        listenJob = null
        tileScope.cancel()
        super.onDestroy()
    }

    override fun onClick() {
        super.onClick()
        val now = SystemClock.elapsedRealtime()
        if (now - lastClickElapsedMs < 450L) return
        lastClickElapsedMs = now

        val status = SingTunStateStore.status.value
        if (status == VpnStatus.CONNECTED || status == VpnStatus.CONNECTING) {
            SingTunVpnService.stop(this)
            syncTile()
            return
        }

        val prepareIntent = VpnService.prepare(this)
        if (prepareIntent != null) {
            val launchPermission = {
                val permIntent = Intent(this, VpnPermissionActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    val pi = android.app.PendingIntent.getActivity(
                        this,
                        2,
                        permIntent,
                        android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
                    )
                    startActivityAndCollapse(pi)
                } else {
                    @Suppress("DEPRECATION")
                    startActivityAndCollapse(permIntent)
                }
            }
            if (isLocked) {
                unlockAndRun(launchPermission)
            } else {
                launchPermission()
            }
            return
        }

        SingTunVpnService.start(this)
        syncTile()
    }

    private fun syncTile() {
        val tile = qsTile ?: return
        val status = SingTunStateStore.status.value
        val activeName = SingTunStateStore.activeProfileName.value
        tile.state = when (status) {
            VpnStatus.CONNECTED, VpnStatus.CONNECTING -> Tile.STATE_ACTIVE
            else -> Tile.STATE_INACTIVE
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = when (status) {
                VpnStatus.CONNECTED -> activeName ?: "TUN Aktif"
                VpnStatus.CONNECTING -> "Bağlanıyor..."
                VpnStatus.ERROR -> "Hata"
                VpnStatus.DISCONNECTED -> "Kapalı"
            }
        }
        tile.updateTile()
    }
}
