package com.singtun.android.ui

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.singtun.android.config.SingBoxConfigBuilder
import com.singtun.android.model.ProxyProfile
import com.singtun.android.model.VpnStatus
import com.singtun.android.ui.theme.MonoTabularStyle
import com.singtun.android.ui.theme.SingTunColors

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen(
    state: MainUiState,
    onToggleConnection: () -> Unit,
    onImportUri: (String) -> Unit,
    onSelectProfile: (String) -> Unit,
    onDeleteProfile: (String) -> Unit,
    onToggleIpv6: (Boolean) -> Unit,
    onToggleAds: (Boolean) -> Unit,
    onToggleDualLayerDns: (Boolean) -> Unit,
    onRefreshAdblockLists: () -> Unit,
    onAddWhitelistDomain: (String) -> Unit,
    onRemoveWhitelistDomain: (String) -> Unit,
    onToggleBypassPackage: (String) -> Unit,
    onOpenAppBypassPicker: () -> Unit,
    onRefreshSubscription: () -> Unit,
    onRemoveSubscription: () -> Unit,
    onSetResetDay: (Int?) -> Unit,
    onMeasurePing: () -> Unit,
    onClearLogs: () -> Unit,
    onToggleInfoLogs: (Boolean) -> Unit,
    onShowError: (String) -> Unit,
    onDismissFeedback: () -> Unit
) {
    val context = LocalContext.current
    var showManualInput by remember { mutableStateOf(false) }
    var manualUri by remember { mutableStateOf("") }
    var showLogsSheet by remember { mutableStateOf(false) }
    var showWhitelistSheet by remember { mutableStateOf(false) }
    var showAppBypassSheet by remember { mutableStateOf(false) }

    Scaffold(
        containerColor = SingTunColors.Background,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = SingTunColors.Background,
                    titleContentColor = SingTunColors.Foreground
                ),
                title = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(34.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(SingTunColors.Primary),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Shield,
                                contentDescription = null,
                                tint = SingTunColors.Accent,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                        Text("SingTun", fontWeight = FontWeight.Bold, fontSize = 18.sp)
                        Surface(
                            color = SingTunColors.Muted,
                            shape = CircleShape,
                            border = BorderStroke(1.dp, SingTunColors.Border)
                        ) {
                            Text(
                                text = "TUN",
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                style = MaterialTheme.typography.labelMedium,
                                color = SingTunColors.MutedForeground
                            )
                        }
                    }
                },
                actions = {
                    IconButton(
                        onClick = { showLogsSheet = true },
                        modifier = Modifier.size(48.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Terminal,
                            contentDescription = "Canlı logları aç",
                            tint = SingTunColors.MutedForeground
                        )
                    }
                }
            )
        }
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (!state.feedbackMessage.isNullOrBlank()) {
                item(key = "feedback") {
                    val isErr = state.isFeedbackError
                    Surface(
                        color = if (isErr) Color(0x28DC2626) else Color(0x2422C55E),
                        border = BorderStroke(1.dp, if (isErr) SingTunColors.Destructive else SingTunColors.Accent),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = state.feedbackMessage,
                                color = if (isErr) Color(0xFFFECACA) else Color(0xFFBBF7D0),
                                fontSize = 12.sp,
                                modifier = Modifier.weight(1f)
                            )
                            IconButton(onClick = onDismissFeedback, modifier = Modifier.size(32.dp)) {
                                Icon(
                                    imageVector = Icons.Rounded.Close,
                                    contentDescription = "Bildirimi kapat",
                                    tint = SingTunColors.Foreground,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }
                    }
                }
            }

            item(key = "hero") {
                HeroConnectionCard(
                    state = state,
                    onToggleConnection = onToggleConnection,
                    onMeasurePing = onMeasurePing
                )
            }

            item(key = "leak") {
                LeakProtectionCard(
                    blockIpv6 = state.blockIpv6,
                    blockAds = state.blockAds,
                    adblock = state.adblock,
                    isVpnConnected = state.vpnStatus == VpnStatus.CONNECTED,
                    onToggleIpv6 = onToggleIpv6,
                    onToggleAds = onToggleAds,
                    onToggleDualLayerDns = onToggleDualLayerDns,
                    onRefreshAdblockLists = onRefreshAdblockLists,
                    onOpenWhitelistSheet = { showWhitelistSheet = true },
                    onOpenAppBypassSheet = {
                        onOpenAppBypassPicker()
                        showAppBypassSheet = true
                    }
                )
            }

            if (state.subscription.configured) {
                item(key = "subscription") {
                    SubscriptionUsageCard(
                        sub = state.subscription,
                        onRefresh = onRefreshSubscription,
                        onRemove = onRemoveSubscription,
                        onSetResetDay = onSetResetDay
                    )
                }
            }

            item(key = "profiles_header") {
                ProfilesHeaderBlock(
                    showManualInput = showManualInput,
                    manualUri = manualUri,
                    isEmpty = state.profiles.isEmpty(),
                    onManualUriChange = { manualUri = it },
                    onToggleManualInput = { showManualInput = !showManualInput },
                    onSubmitManualUri = {
                        onImportUri(manualUri)
                        manualUri = ""
                        showManualInput = false
                    },
                    onImportClipboard = {
                        val clipMgr = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        val clip = clipMgr.primaryClip
                        val clipText = if (clip != null && clip.itemCount > 0) {
                            clip.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
                        } else {
                            ""
                        }
                        if (clipText.isBlank()) {
                            onShowError("Pano boş veya metin içermiyor.")
                        } else {
                            onImportUri(clipText)
                        }
                    }
                )
            }

            items(state.profiles, key = { it.id }) { profile ->
                val isActive = profile.id == state.activeProfile?.id
                ProfileRowCard(
                    profile = profile,
                    isActive = isActive,
                    onSelect = { onSelectProfile(profile.id) },
                    onDelete = { onDeleteProfile(profile.id) }
                )
            }

            item(key = "bottom_spacer") {
                Spacer(modifier = Modifier.height(12.dp))
            }
        }
    }

    if (showLogsSheet) {
        ModalBottomSheet(
            onDismissRequest = { showLogsSheet = false },
            containerColor = SingTunColors.Card,
            contentColor = SingTunColors.Foreground
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = if (state.showInfoLogs) "Loglar (info+)" else "Loglar (warn+)",
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.weight(1f)
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        TextButton(onClick = { onToggleInfoLogs(!state.showInfoLogs) }) {
                            Text(
                                text = if (state.showInfoLogs) "Warn+" else "Info+",
                                color = if (state.showInfoLogs) SingTunColors.Accent else SingTunColors.MutedForeground
                            )
                        }
                        TextButton(onClick = onClearLogs) {
                            Text("Temizle", color = SingTunColors.MutedForeground)
                        }
                        TextButton(onClick = { showLogsSheet = false }) {
                            Text("Kapat", color = SingTunColors.Accent)
                        }
                    }
                }
                Surface(
                    color = SingTunColors.Muted,
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, SingTunColors.Border),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 180.dp, max = 360.dp)
                ) {
                    Text(
                        text = if (state.logs.isEmpty()) "Henüz uyarı/hata kaydı yok." else state.logs.joinToString("\n"),
                        style = MonoTabularStyle.copy(fontSize = 11.sp, color = Color(0xFFCBD5E1)),
                        modifier = Modifier
                            .padding(12.dp)
                            .verticalScroll(rememberScrollState())
                    )
                }
                Spacer(modifier = Modifier.height(12.dp))
            }
        }
    }

    if (showWhitelistSheet) {
        DomainWhitelistSheet(
            domains = state.adblock.whitelistDomains,
            onAddDomain = onAddWhitelistDomain,
            onRemoveDomain = onRemoveWhitelistDomain,
            onDismiss = { showWhitelistSheet = false }
        )
    }

    if (showAppBypassSheet) {
        AppBypassPickerSheet(
            apps = state.adblock.installedApps,
            loading = state.adblock.loadingApps,
            selectedPackages = state.adblock.bypassPackages,
            onTogglePackage = onToggleBypassPackage,
            onDismiss = { showAppBypassSheet = false }
        )
    }
}

@Composable
private fun HeroConnectionCard(
    state: MainUiState,
    onToggleConnection: () -> Unit,
    onMeasurePing: () -> Unit
) {
    val active = state.activeProfile
    val isConnected = state.vpnStatus == VpnStatus.CONNECTED
    val isConnecting = state.vpnStatus == VpnStatus.CONNECTING

    Surface(
        color = SingTunColors.Card,
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, SingTunColors.Border),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    val dotColor = when (state.vpnStatus) {
                        VpnStatus.CONNECTED -> SingTunColors.Accent
                        VpnStatus.CONNECTING -> SingTunColors.Warning
                        VpnStatus.ERROR -> SingTunColors.Destructive
                        VpnStatus.DISCONNECTED -> Color(0xFF64748B)
                    }
                    Box(
                        modifier = Modifier
                            .size(10.dp)
                            .clip(CircleShape)
                            .background(dotColor)
                    )
                    val label = when (state.vpnStatus) {
                        VpnStatus.CONNECTED -> "TUN Koruması Aktif"
                        VpnStatus.CONNECTING -> "Bağlanıyor..."
                        VpnStatus.ERROR -> "Bağlantı Hatası"
                        VpnStatus.DISCONNECTED -> "Bağlı Değil"
                    }
                    Text(text = label, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                }

                Surface(
                    color = SingTunColors.Muted,
                    shape = CircleShape,
                    border = BorderStroke(1.dp, SingTunColors.Border)
                ) {
                    Text(
                        text = "SNI: ${active?.sniDisplay ?: "Yok"}",
                        style = MonoTabularStyle.copy(fontSize = 11.sp, color = Color(0xFF4ADE80)),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp)
                    )
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = active?.name ?: "Profil seçilmedi",
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = if (active != null) {
                        "${active.protocol.uppercase()} · ${active.server}:${active.port} · ${active.network}"
                    } else {
                        "Panodan vless:// veya vmess:// ekleyin"
                    },
                    style = MonoTabularStyle.copy(fontSize = 11.sp, color = SingTunColors.MutedForeground),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Button(
                onClick = onToggleConnection,
                enabled = active != null,
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = when {
                        isConnected -> Color(0x33DC2626)
                        isConnecting -> Color(0x28F59E0B)
                        else -> SingTunColors.Primary
                    },
                    contentColor = when {
                        isConnected -> Color(0xFFFECACA)
                        isConnecting -> Color(0xFFFDE68A)
                        else -> SingTunColors.Foreground
                    }
                ),
                border = when {
                    isConnected -> BorderStroke(1.dp, Color(0x80DC2626))
                    isConnecting -> BorderStroke(1.dp, Color(0x80F59E0B))
                    else -> BorderStroke(1.dp, Color(0x24FFFFFF))
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(50.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.PowerSettingsNew,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = when {
                        isConnected -> "Bağlantıyı Kes"
                        isConnecting -> "Bağlanıyor... (İptal Et)"
                        else -> "Bağlan"
                    },
                    fontWeight = FontWeight.Bold,
                    fontSize = 15.sp
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                KpiBox(
                    label = "İNDİRME",
                    value = formatSpeed(state.downBps),
                    modifier = Modifier.weight(1f)
                )
                KpiBox(
                    label = "YÜKLEME",
                    value = formatSpeed(state.upBps),
                    modifier = Modifier.weight(1f)
                )
                Surface(
                    color = SingTunColors.Muted,
                    shape = RoundedCornerShape(8.dp),
                    border = BorderStroke(1.dp, SingTunColors.Border),
                    modifier = Modifier.weight(1f)
                ) {
                    Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "GECİKME",
                                fontSize = 10.sp,
                                color = SingTunColors.MutedForeground
                            )
                            IconButton(
                                onClick = onMeasurePing,
                                enabled = isConnected && !state.isPinging,
                                modifier = Modifier.size(24.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Refresh,
                                    contentDescription = "Gecikmeyi ölç",
                                    tint = SingTunColors.MutedForeground,
                                    modifier = Modifier.size(14.dp)
                                )
                            }
                        }
                        Text(
                            text = when {
                                state.isPinging -> "..."
                                state.pingMs != null -> "${state.pingMs} ms"
                                else -> "— ms"
                            },
                            style = MonoTabularStyle.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun KpiBox(label: String, value: String, modifier: Modifier = Modifier) {
    Surface(
        color = SingTunColors.Muted,
        shape = RoundedCornerShape(8.dp),
        border = BorderStroke(1.dp, SingTunColors.Border),
        modifier = modifier
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(text = label, fontSize = 10.sp, color = SingTunColors.MutedForeground)
            Text(
                text = value,
                style = MonoTabularStyle.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold),
                maxLines = 1
            )
        }
    }
}

@Composable
private fun LeakProtectionCard(
    blockIpv6: Boolean,
    blockAds: Boolean,
    adblock: AdblockUiState,
    isVpnConnected: Boolean,
    onToggleIpv6: (Boolean) -> Unit,
    onToggleAds: (Boolean) -> Unit,
    onToggleDualLayerDns: (Boolean) -> Unit,
    onRefreshAdblockLists: () -> Unit,
    onOpenWhitelistSheet: () -> Unit,
    onOpenAppBypassSheet: () -> Unit
) {
    val adsSubtitle = when {
        !blockAds -> "Yerel .srs listeleri + DNS/Route çift katman koruma"
        adblock.loadedRuleSets > 0 && adblock.dualLayerDns ->
            "Çift Katman: HaGeZi Pro + mobil SDK (${adblock.loadedRuleSets}/${adblock.expectedRuleSets}) + AdGuard DoH"
        adblock.loadedRuleSets > 0 ->
            "Normal Mod: Yerel .srs (${adblock.loadedRuleSets}/${adblock.expectedRuleSets}) · Cloudflare DoH"
        else -> "AdGuard DoH yedeği aktif · Bağlanınca yerel listeler iner"
    }

    Surface(
        color = SingTunColors.Card,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, SingTunColors.Border),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("IPv6 Engelle (Kota Koruması)", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                    Text(
                        text = "Mobil IPv6 trafiğini TUN içine alıp reddeder, dışarı sızmaz",
                        fontSize = 11.sp,
                        color = SingTunColors.MutedForeground
                    )
                }
                Spacer(modifier = Modifier.width(10.dp))
                Switch(
                    checked = blockIpv6,
                    onCheckedChange = onToggleIpv6,
                    modifier = Modifier.semantics { contentDescription = "IPv6 engelleme anahtarı" },
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = Color.White,
                        checkedTrackColor = SingTunColors.Accent,
                        uncheckedThumbColor = Color.White,
                        uncheckedTrackColor = SingTunColors.Secondary
                    )
                )
            }
            HorizontalDivider(color = SingTunColors.Border)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Reklam & İzleyici Engelleyici", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                    Text(
                        text = adsSubtitle,
                        fontSize = 11.sp,
                        color = SingTunColors.MutedForeground
                    )
                }
                Spacer(modifier = Modifier.width(10.dp))
                Switch(
                    checked = blockAds,
                    onCheckedChange = onToggleAds,
                    modifier = Modifier.semantics { contentDescription = "Reklam engelleyici anahtarı" },
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = Color.White,
                        checkedTrackColor = SingTunColors.Accent,
                        uncheckedThumbColor = Color.White,
                        uncheckedTrackColor = SingTunColors.Secondary
                    )
                )
            }

            AnimatedVisibility(visible = blockAds) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(SingTunColors.Muted)
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Çift Katman (Pro + AdGuard)", fontWeight = FontWeight.Medium, fontSize = 12.sp)
                            Text(
                                text = "HaGeZi Pro + mobil SDK/pop-up listeleri + AdGuard DoH",
                                fontSize = 10.sp,
                                color = SingTunColors.MutedForeground
                            )
                        }
                        Switch(
                            checked = adblock.dualLayerDns,
                            onCheckedChange = onToggleDualLayerDns,
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = Color.White,
                                checkedTrackColor = SingTunColors.Accent,
                                uncheckedThumbColor = Color.White,
                                uncheckedTrackColor = SingTunColors.Secondary
                            )
                        )
                    }

                    HorizontalDivider(color = SingTunColors.Border)

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            val listSummary = buildString {
                                append("Yerel listeler: ${adblock.loadedRuleSets}/${adblock.expectedRuleSets}")
                                if (adblock.lastUpdatedLabel.isNotBlank()) {
                                    append(" · ${adblock.lastUpdatedLabel}")
                                }
                            }
                            Text(
                                text = listSummary,
                                style = MonoTabularStyle.copy(fontSize = 11.sp, color = SingTunColors.Foreground)
                            )
                            Text(
                                text = "Yalnızca VPN tüneli üzerinden indirilir",
                                fontSize = 10.sp,
                                color = SingTunColors.MutedForeground
                            )
                        }
                        FilledTonalButton(
                            onClick = onRefreshAdblockLists,
                            enabled = !adblock.updatingRuleSets && isVpnConnected,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            colors = ButtonDefaults.filledTonalButtonColors(
                                containerColor = SingTunColors.Primary,
                                contentColor = SingTunColors.Foreground
                            )
                        ) {
                            Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(14.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(if (adblock.updatingRuleSets) "..." else "Listeleri Güncelle", fontSize = 11.sp)
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = onOpenWhitelistSheet,
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                            border = BorderStroke(1.dp, SingTunColors.Border)
                        ) {
                            Text(
                                text = "Alan Adı İstisnası (${adblock.whitelistDomains.size})",
                                fontSize = 11.sp,
                                color = SingTunColors.Foreground,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        OutlinedButton(
                            onClick = onOpenAppBypassSheet,
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                            border = BorderStroke(1.dp, SingTunColors.Border)
                        ) {
                            Text(
                                text = "Uygulama İstisnası (${adblock.bypassPackages.size})",
                                fontSize = 11.sp,
                                color = SingTunColors.Foreground,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DomainWhitelistSheet(
    domains: List<String>,
    onAddDomain: (String) -> Unit,
    onRemoveDomain: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var input by remember { mutableStateOf("") }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = SingTunColors.Card,
        contentColor = SingTunColors.Foreground
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Alan Adı İstisnası (Whitelist)", style = MaterialTheme.typography.titleMedium)
                TextButton(onClick = onDismiss) {
                    Text("Kapat", color = SingTunColors.Accent)
                }
            }
            Text(
                text = "Yerleşik korumalı: ${SingBoxConfigBuilder.BUILTIN_SAFE_ALLOWLIST_DOMAINS.joinToString(", ")}",
                fontSize = 11.sp,
                color = SingTunColors.MutedForeground
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it },
                    singleLine = true,
                    placeholder = { Text("ör. banka.com.tr", fontSize = 12.sp) },
                    textStyle = MonoTabularStyle.copy(fontSize = 12.sp, color = SingTunColors.Foreground),
                    modifier = Modifier.weight(1f)
                )
                Button(
                    onClick = {
                        onAddDomain(input)
                        input = ""
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = SingTunColors.Primary),
                    modifier = Modifier.height(48.dp)
                ) {
                    Text("Ekle", fontSize = 12.sp)
                }
            }

            if (domains.isEmpty()) {
                Text(
                    text = "Henüz kullanıcı istisnası eklenmedi.",
                    fontSize = 12.sp,
                    color = SingTunColors.MutedForeground,
                    modifier = Modifier.padding(vertical = 8.dp)
                )
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 260.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    items(domains, key = { it }) { domain ->
                        Surface(
                            color = SingTunColors.Muted,
                            shape = RoundedCornerShape(8.dp),
                            border = BorderStroke(1.dp, SingTunColors.Border),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = domain,
                                    style = MonoTabularStyle.copy(fontSize = 12.sp, color = SingTunColors.Foreground),
                                    modifier = Modifier.weight(1f)
                                )
                                IconButton(onClick = { onRemoveDomain(domain) }) {
                                    Icon(
                                        imageVector = Icons.Rounded.DeleteOutline,
                                        contentDescription = "$domain istisnasını sil",
                                        tint = SingTunColors.MutedForeground,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }
            Spacer(modifier = Modifier.height(12.dp))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AppBypassPickerSheet(
    apps: List<InstalledAppInfo>,
    loading: Boolean,
    selectedPackages: List<String>,
    onTogglePackage: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var query by remember { mutableStateOf("") }
    val selectedSet = remember(selectedPackages) { selectedPackages.toSet() }
    val filteredApps = remember(apps, selectedSet, query) {
        val q = query.trim().lowercase()
        val matching = if (q.isEmpty()) {
            apps
        } else {
            apps.filter { it.label.lowercase().contains(q) || it.packageName.lowercase().contains(q) }
        }
        val knownPkgs = apps.map { it.packageName }.toSet()
        val extraSelected = selectedPackages
            .filter { it !in knownPkgs && (q.isEmpty() || it.lowercase().contains(q)) }
            .map { InstalledAppInfo(packageName = it, label = it) }
        (matching + extraSelected).sortedWith(
            compareByDescending<InstalledAppInfo> { it.packageName in selectedSet }
                .thenBy { it.label.lowercase() }
        )
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = SingTunColors.Card,
        contentColor = SingTunColors.Foreground
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Reklam İstisnası Uygulamaları", style = MaterialTheme.typography.titleMedium)
                TextButton(onClick = onDismiss) {
                    Text("Kapat", color = SingTunColors.Accent)
                }
            }
            Text(
                text = "Seçili uygulamalar VPN tünelinden geçmeye devam eder (kota korunur); yalnızca reklam filtresini atlar.",
                fontSize = 11.sp,
                color = SingTunColors.MutedForeground
            )
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                singleLine = true,
                placeholder = { Text("Uygulama veya paket ara (ör. banka, e-Devlet)...", fontSize = 12.sp) },
                textStyle = MaterialTheme.typography.bodyMedium.copy(fontSize = 12.sp, color = SingTunColors.Foreground),
                modifier = Modifier.fillMaxWidth()
            )
            if (loading) {
                Text(
                    text = "Yüklü uygulamalar okunuyor...",
                    fontSize = 12.sp,
                    color = SingTunColors.MutedForeground,
                    modifier = Modifier.padding(vertical = 12.dp)
                )
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 160.dp, max = 360.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    items(filteredApps, key = { it.packageName }) { appInfo ->
                        val checked = appInfo.packageName in selectedSet
                        Surface(
                            color = if (checked) Color(0x1622C55E) else SingTunColors.Muted,
                            shape = RoundedCornerShape(8.dp),
                            border = BorderStroke(
                                1.dp,
                                if (checked) SingTunColors.Accent else SingTunColors.Border
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .clickable { onTogglePackage(appInfo.packageName) }
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 10.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Checkbox(
                                    checked = checked,
                                    onCheckedChange = { onTogglePackage(appInfo.packageName) },
                                    colors = CheckboxDefaults.colors(
                                        checkedColor = SingTunColors.Accent,
                                        uncheckedColor = SingTunColors.MutedForeground
                                    )
                                )
                                Spacer(Modifier.width(6.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = appInfo.label,
                                        fontWeight = FontWeight.Medium,
                                        fontSize = 13.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = appInfo.packageName,
                                        style = MonoTabularStyle.copy(fontSize = 10.sp, color = SingTunColors.MutedForeground),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    }
                }
            }
            Spacer(modifier = Modifier.height(12.dp))
        }
    }
}

@Composable
private fun SubscriptionUsageCard(
    sub: SubscriptionUiState,
    onRefresh: () -> Unit,
    onRemove: () -> Unit,
    onSetResetDay: (Int?) -> Unit
) {
    var showDayMenu by remember { mutableStateOf(false) }

    Surface(
        color = SingTunColors.Card,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, SingTunColors.Border),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text(
                        text = "ABONELİK KULLANIMI",
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        color = SingTunColors.MutedForeground
                    )
                    Text(
                        text = "${sub.usedFormatted} kullanıldı",
                        style = MonoTabularStyle.copy(
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold,
                            color = SingTunColors.Accent
                        )
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilledTonalButton(
                        onClick = onRefresh,
                        enabled = !sub.refreshing,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = SingTunColors.Primary,
                            contentColor = SingTunColors.Foreground
                        )
                    ) {
                        Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(if (sub.refreshing) "..." else "Yenile", fontSize = 12.sp)
                    }
                    OutlinedButton(
                        onClick = onRemove,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                        border = BorderStroke(1.dp, SingTunColors.Border)
                    ) {
                        Text("Sil", fontSize = 12.sp, color = SingTunColors.MutedForeground)
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = sub.renewalLabel,
                    fontSize = 11.sp,
                    color = SingTunColors.MutedForeground,
                    modifier = Modifier.weight(1f)
                )
                if (sub.updatedLabel.isNotBlank()) {
                    Text(
                        text = "Son: ${sub.updatedLabel}",
                        style = MonoTabularStyle.copy(fontSize = 11.sp, color = SingTunColors.MutedForeground)
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Yenileme günü (1–31):",
                    fontSize = 11.sp,
                    color = SingTunColors.MutedForeground
                )
                Box {
                    OutlinedButton(
                        onClick = { showDayMenu = true },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        border = BorderStroke(1.dp, SingTunColors.Border)
                    ) {
                        Text(
                            text = sub.resetDay?.let { "Her ayın $it'i" } ?: "Otomatik (Sunucu)",
                            style = MonoTabularStyle.copy(fontSize = 11.sp, color = SingTunColors.Foreground)
                        )
                    }
                    DropdownMenu(
                        expanded = showDayMenu,
                        onDismissRequest = { showDayMenu = false },
                        containerColor = SingTunColors.Card
                    ) {
                        DropdownMenuItem(
                            text = { Text("Otomatik (Sunucu)", fontSize = 12.sp, color = SingTunColors.Foreground) },
                            onClick = {
                                showDayMenu = false
                                onSetResetDay(null)
                            }
                        )
                        (1..31).forEach { day ->
                            DropdownMenuItem(
                                text = { Text("Her ayın $day'i", fontSize = 12.sp, color = SingTunColors.Foreground) },
                                onClick = {
                                    showDayMenu = false
                                    onSetResetDay(day)
                                }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ProfilesHeaderBlock(
    showManualInput: Boolean,
    manualUri: String,
    isEmpty: Boolean,
    onManualUriChange: (String) -> Unit,
    onToggleManualInput: () -> Unit,
    onSubmitManualUri: () -> Unit,
    onImportClipboard: () -> Unit
) {
    Surface(
        color = SingTunColors.Card,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, SingTunColors.Border),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "PROFİLLER",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = SingTunColors.MutedForeground
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedButton(
                        onClick = onToggleManualInput,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                        border = BorderStroke(1.dp, SingTunColors.Border)
                    ) {
                        Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Elle", fontSize = 12.sp, color = SingTunColors.Foreground)
                    }
                    FilledTonalButton(
                        onClick = onImportClipboard,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = SingTunColors.Primary,
                            contentColor = SingTunColors.Foreground
                        )
                    ) {
                        Icon(Icons.Rounded.ContentPaste, contentDescription = null, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Panodan", fontSize = 12.sp)
                    }
                }
            }

            AnimatedVisibility(visible = showManualInput) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedTextField(
                        value = manualUri,
                        onValueChange = onManualUriChange,
                        singleLine = true,
                        placeholder = { Text("vless://, vmess:// veya http(s):// abonelik...", fontSize = 11.sp) },
                        textStyle = MonoTabularStyle.copy(fontSize = 12.sp, color = SingTunColors.Foreground),
                        modifier = Modifier.weight(1f)
                    )
                    Button(
                        onClick = onSubmitManualUri,
                        colors = ButtonDefaults.buttonColors(containerColor = SingTunColors.Primary),
                        modifier = Modifier.height(48.dp)
                    ) {
                        Text("Ekle", fontSize = 12.sp)
                    }
                }
            }

            if (isEmpty) {
                Text(
                    text = "Henüz profil yok. 3x-ui vless://, vmess:// veya abonelik linkini panodan ekleyin.",
                    color = SingTunColors.MutedForeground,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(vertical = 8.dp)
                )
            }
        }
    }
}

@Composable
private fun ProfileRowCard(
    profile: ProxyProfile,
    isActive: Boolean,
    onSelect: () -> Unit,
    onDelete: () -> Unit
) {
    Surface(
        color = if (isActive) Color(0x1622C55E) else SingTunColors.Card,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(
            1.dp,
            if (isActive) SingTunColors.Accent else SingTunColors.Border
        ),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onSelect)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Surface(
                        color = SingTunColors.Primary,
                        shape = RoundedCornerShape(4.dp)
                    ) {
                        Text(
                            text = profile.protocol.uppercase(),
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFFBFDBFE),
                            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                        )
                    }
                    Text(
                        text = profile.name,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 13.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Text(
                    text = "${profile.server}:${profile.port} · ${profile.network} · SNI: ${profile.sniDisplay}",
                    style = MonoTabularStyle.copy(fontSize = 11.sp, color = SingTunColors.MutedForeground),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            IconButton(
                onClick = onDelete,
                modifier = Modifier.size(48.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.DeleteOutline,
                    contentDescription = "${profile.name} profilini sil",
                    tint = SingTunColors.MutedForeground,
                    modifier = Modifier.size(18.dp)
                )
            }
        }
    }
}

private fun formatSpeed(bps: Long): String {
    if (bps < 1024L) return "$bps B/s"
    if (bps < 1024L * 1024L) return String.format("%.1f KB/s", bps / 1024.0)
    return String.format("%.2f MB/s", bps / (1024.0 * 1024.0))
}
