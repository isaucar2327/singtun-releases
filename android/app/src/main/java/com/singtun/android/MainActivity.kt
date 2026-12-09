package com.singtun.android

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.singtun.android.model.VpnStatus
import com.singtun.android.ui.MainScreen
import com.singtun.android.ui.MainViewModel
import com.singtun.android.ui.theme.SingTunTheme
import com.singtun.android.vpn.SingTunVpnService

class MainActivity : ComponentActivity() {
    private val viewModel: MainViewModel by viewModels()
    private var lastToggleElapsedMs = 0L
    private var pendingVpnPermission = false

    private val vpnPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        pendingVpnPermission = false
        if (result.resultCode == Activity.RESULT_OK) {
            SingTunVpnService.start(this)
        } else {
            viewModel.showFeedback("VPN bağlantı izni reddedildi.", isError = true)
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ -> }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.parseColor("#0F172A")),
            navigationBarStyle = SystemBarStyle.dark(Color.parseColor("#0F172A"))
        )

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val perm = Manifest.permission.POST_NOTIFICATIONS
            if (ContextCompat.checkSelfPermission(this, perm) != PackageManager.PERMISSION_GRANTED) {
                notificationPermissionLauncher.launch(perm)
            }
        }

        setContent {
            SingTunTheme {
                val state by viewModel.uiState.collectAsStateWithLifecycle()

                // Strictly start CommandClient status/log telemetry only while UI is STARTED
                LifecycleStartEffect(Unit) {
                    viewModel.onForegroundStart()
                    onStopOrDispose {
                        viewModel.onForegroundStop()
                    }
                }

                MainScreen(
                    state = state,
                    onToggleConnection = {
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastToggleElapsedMs < 450L) {
                            return@MainScreen
                        }
                        lastToggleElapsedMs = now
                        val currentStatus = com.singtun.android.vpn.SingTunStateStore.status.value
                        if (currentStatus == VpnStatus.CONNECTED || currentStatus == VpnStatus.CONNECTING) {
                            SingTunVpnService.stop(this)
                        } else if (!pendingVpnPermission) {
                            val prepareIntent = VpnService.prepare(this)
                            if (prepareIntent != null) {
                                pendingVpnPermission = true
                                vpnPermissionLauncher.launch(prepareIntent)
                            } else {
                                SingTunVpnService.start(this)
                            }
                        }
                    },
                    onImportUri = viewModel::importUri,
                    onSelectProfile = viewModel::selectProfile,
                    onDeleteProfile = viewModel::deleteProfile,
                    onToggleIpv6 = viewModel::setBlockIpv6,
                    onToggleAds = viewModel::setBlockAds,
                    onToggleDualLayerDns = viewModel::setAdblockDualLayerDns,
                    onRefreshAdblockLists = { viewModel.refreshAdblockRuleSets(auto = false) },
                    onAddWhitelistDomain = viewModel::addWhitelistDomain,
                    onRemoveWhitelistDomain = viewModel::removeWhitelistDomain,
                    onToggleBypassPackage = viewModel::toggleBypassPackage,
                    onOpenAppBypassPicker = viewModel::loadInstalledApps,
                    onRefreshSubscription = { viewModel.refreshSubscription(auto = false) },
                    onRemoveSubscription = viewModel::removeSubscription,
                    onSetResetDay = viewModel::setSubscriptionResetDay,
                    onMeasurePing = viewModel::measurePing,
                    onClearLogs = viewModel::clearLogs,
                    onToggleInfoLogs = viewModel::setShowInfoLogs,
                    onShowError = { msg -> viewModel.showFeedback(msg, isError = true) },
                    onDismissFeedback = viewModel::clearFeedback
                )
            }
        }
    }
}
