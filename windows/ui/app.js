(() => {
  const el = {
    uacPill: document.getElementById("uac-pill"),
    uacBanner: document.getElementById("uac-banner"),
    btnRelaunchAdmin: document.getElementById("btn-relaunch-admin"),
    binaryBanner: document.getElementById("binary-banner"),
    binaryMissingText: document.getElementById("binary-missing-text"),
    btnDownloadBins: document.getElementById("btn-download-bins"),
    feedbackBar: document.getElementById("feedback-bar"),
    feedbackText: document.getElementById("feedback-text"),
    btnCloseFeedback: document.getElementById("btn-close-feedback"),
    statusDot: document.getElementById("status-dot"),
    statusLabel: document.getElementById("status-label"),
    activeSni: document.getElementById("active-sni"),
    activeProfileName: document.getElementById("active-profile-name"),
    activeProfileMeta: document.getElementById("active-profile-meta"),
    btnConnect: document.getElementById("btn-connect"),
    connectBtnText: document.getElementById("connect-btn-text"),
    speedDown: document.getElementById("speed-down"),
    speedUp: document.getElementById("speed-up"),
    pingValue: document.getElementById("ping-value"),
    btnPing: document.getElementById("btn-ping"),
    toggleIpv6: document.getElementById("toggle-ipv6"),
    toggleTtl: document.getElementById("toggle-ttl"),
    toggleAutostart: document.getElementById("toggle-autostart"),
    subCard: document.getElementById("subscription-card"),
    subUsedValue: document.getElementById("sub-used-value"),
    subRenewalText: document.getElementById("sub-renewal-text"),
    subUpdatedText: document.getElementById("sub-updated-text"),
    subResetDay: document.getElementById("sub-reset-day"),
    btnRefreshSub: document.getElementById("btn-refresh-sub"),
    btnRemoveSub: document.getElementById("btn-remove-sub"),
    btnImportClipboard: document.getElementById("btn-import-clipboard"),
    btnPasteToggle: document.getElementById("btn-paste-toggle"),
    manualImportBox: document.getElementById("manual-import-box"),
    manualUriInput: document.getElementById("manual-uri-input"),
    profilesList: document.getElementById("profiles-list"),
    btnToggleLogs: document.getElementById("btn-toggle-logs"),
    logDrawer: document.getElementById("log-drawer"),
    logOutput: document.getElementById("log-output"),
    btnClearLogs: document.getElementById("btn-clear-logs"),
    btnCloseLogs: document.getElementById("btn-close-logs"),
  };

  let feedbackTimer = null;
  let lastStateError = "";
  let lastProfilesKey = "";
  let lastLogVersion = null;
  let cachedLogs = [];
  let busyConnect = false;
  let busyAction = false;
  let refreshing = false;
  let pendingRefresh = false;

  function api() {
    return window.pywebview && window.pywebview.api;
  }

  function isTunnelBusy() {
    return busyConnect || busyAction;
  }

  function setTunnelControlsDisabled(disabled) {
    el.toggleIpv6.disabled = disabled;
    el.toggleTtl.disabled = disabled;
    el.toggleAutostart.disabled = disabled;
  }

  function showFeedback(message, isInfo = false) {
    if (!message) return;
    el.feedbackText.textContent = message;
    el.feedbackBar.classList.toggle("is-info", Boolean(isInfo));
    el.feedbackBar.classList.remove("hidden");
    el.feedbackBar.scrollIntoView({ block: "nearest" });
    if (feedbackTimer) clearTimeout(feedbackTimer);
    if (isInfo) {
      feedbackTimer = setTimeout(() => {
        el.feedbackBar.classList.add("hidden");
      }, 3500);
    }
  }

  function hideFeedback() {
    el.feedbackBar.classList.add("hidden");
  }

  function formatSpeed(bps) {
    const num = Number(bps) || 0;
    if (num < 1024) return `${num} B/s`;
    if (num < 1024 * 1024) return `${(num / 1024).toFixed(1)} KB/s`;
    return `${(num / (1024 * 1024)).toFixed(2)} MB/s`;
  }

  function renderProfiles(profiles, activeId) {
    const nextKey = JSON.stringify({ activeId, profiles });
    if (nextKey === lastProfilesKey) return;
    lastProfilesKey = nextKey;

    el.profilesList.innerHTML = "";
    if (!profiles || profiles.length === 0) {
      const empty = document.createElement("div");
      empty.className = "empty-state";
      empty.textContent = "Henüz kayıtlı profil yok. 3x-ui vless:// veya vmess:// linkini panodan ekleyin.";
      el.profilesList.appendChild(empty);
      return;
    }

    for (const p of profiles) {
      const row = document.createElement("div");
      row.className = `profile-item${p.id === activeId ? " is-active" : ""}`;
      row.setAttribute("role", "option");
      row.setAttribute("aria-selected", p.id === activeId ? "true" : "false");
      row.tabIndex = 0;

      const main = document.createElement("div");
      main.className = "profile-main";

      const titleRow = document.createElement("div");
      titleRow.className = "profile-title-row";

      const tag = document.createElement("span");
      tag.className = "proto-tag";
      tag.textContent = `${p.protocol.toUpperCase()}${p.security && p.security !== "none" ? " · " + p.security.toUpperCase() : ""}`;

      const nameSpan = document.createElement("span");
      nameSpan.className = "profile-name";
      nameSpan.textContent = p.name;

      titleRow.appendChild(tag);
      titleRow.appendChild(nameSpan);

      const sub = document.createElement("div");
      sub.className = "profile-sub mono";
      sub.textContent = `${p.server}:${p.port} · ${p.network} · SNI: ${p.sni_display}`;

      main.appendChild(titleRow);
      main.appendChild(sub);

      const delBtn = document.createElement("button");
      delBtn.className = "profile-delete";
      delBtn.type = "button";
      delBtn.setAttribute("aria-label", `${p.name} profilini sil`);
      delBtn.innerHTML = `<svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><polyline points="3 6 5 6 21 6"></polyline><path d="M19 6l-1 14H6L5 6"></path><path d="M10 11v6"></path><path d="M14 11v6"></path></svg>`;
      delBtn.addEventListener("click", async (ev) => {
        ev.stopPropagation();
        if (!api() || isTunnelBusy()) return;
        busyAction = true;
        setTunnelControlsDisabled(true);
        try {
          await api().delete_profile(p.id);
        } finally {
          busyAction = false;
          setTunnelControlsDisabled(false);
          await refresh();
        }
      });

      const activate = async () => {
        if (!api() || isTunnelBusy()) return;
        busyAction = true;
        setTunnelControlsDisabled(true);
        el.btnConnect.disabled = true;
        try {
          const res = await api().select_profile(p.id);
          if (res && !res.ok && res.error) showFeedback(res.error);
        } finally {
          busyAction = false;
          setTunnelControlsDisabled(false);
          await refresh();
        }
      };

      row.addEventListener("click", activate);
      row.addEventListener("keydown", (ev) => {
        if (ev.key === "Enter" || ev.key === " ") {
          ev.preventDefault();
          activate();
        }
      });

      row.appendChild(main);
      row.appendChild(delBtn);
      el.profilesList.appendChild(row);
    }
  }

  function renderState(s) {
    if (!s) return;

    // UAC
    if (s.is_admin) {
      el.uacPill.textContent = "Yönetici";
      el.uacPill.className = "badge badge-ok";
      el.uacBanner.classList.add("hidden");
    } else {
      el.uacPill.textContent = "Yetkisiz";
      el.uacPill.className = "badge badge-warn";
      el.uacBanner.classList.remove("hidden");
    }

    // Binaries
    const bins = s.binaries || {};
    if (bins.ready) {
      el.binaryBanner.classList.add("hidden");
    } else {
      el.binaryBanner.classList.remove("hidden");
      const missing = [];
      if (!bins.has_singbox) missing.push("sing-box.exe");
      if (!bins.has_wintun) missing.push("wintun.dll");
      el.binaryMissingText.textContent = s.downloading
        ? (s.download_status || "İndiriliyor...")
        : `Eksik dosya: ${missing.join(", ")} (bin/ klasörü)`;
      el.btnDownloadBins.disabled = Boolean(s.downloading);
      el.btnDownloadBins.textContent = s.downloading ? "İndiriliyor..." : "Resmi Çekirdeği İndir";
    }

    // Connection state
    const statusMap = {
      disconnected: "Bağlı Değil",
      connecting: "Bağlanıyor...",
      connected: "TUN Koruması Aktif",
      error: "Bağlantı Hatası",
    };
    el.statusDot.className = `status-dot status-${s.state}`;
    el.statusLabel.textContent = statusMap[s.state] || "Bağlı Değil";

    const active = s.active_profile;
    if (active) {
      el.activeProfileName.textContent = active.name;
      el.activeProfileMeta.textContent = `${active.protocol.toUpperCase()} · ${active.server}:${active.port} · ${active.network}`;
      el.activeSni.textContent = active.sni_display || "Yok";
    } else {
      el.activeProfileName.textContent = "Profil seçilmedi";
      el.activeProfileMeta.textContent = "Panodan vless:// veya vmess:// ekleyin";
      el.activeSni.textContent = "Seçili Yok";
    }

    if (!busyConnect && !busyAction) {
      el.btnConnect.classList.toggle("is-connected", s.state === "connected");
      el.btnConnect.classList.toggle("is-connecting", s.state === "connecting");
      if (s.state === "connected") {
        el.connectBtnText.textContent = "Bağlantıyı Kes";
      } else if (s.state === "connecting") {
        el.connectBtnText.textContent = "Bağlanıyor...";
      } else {
        el.connectBtnText.textContent = "Bağlan";
      }
    }
    el.btnConnect.disabled = isTunnelBusy() || !s.is_admin || !bins.ready || !active;

    // Telemetry
    el.speedDown.textContent = formatSpeed(s.down_bps);
    el.speedUp.textContent = formatSpeed(s.up_bps);
    el.pingValue.textContent = s.ping_ms ? `${s.ping_ms} ms` : "— ms";
    el.btnPing.disabled = s.state !== "connected";

    // IPv6, Hotspot TTL & Autostart toggles
    el.toggleIpv6.setAttribute("aria-checked", s.block_ipv6 ? "true" : "false");
    el.toggleTtl.setAttribute("aria-checked", s.hotspot_ttl ? "true" : "false");
    el.toggleAutostart.setAttribute("aria-checked", s.auto_connect ? "true" : "false");

    // 3x-ui Subscription Card
    const sub = s.subscription || {};
    if (sub.configured) {
      el.subCard.classList.remove("hidden");
      el.subUsedValue.textContent = `${sub.used_formatted || "—"} kullanıldı`;
      el.subRenewalText.textContent = sub.renewal_label || "Yenileme günü seçin";
      el.subUpdatedText.textContent = sub.updated_label ? `Son: ${sub.updated_label}` : "";
      el.btnRefreshSub.disabled = Boolean(sub.refreshing);
      el.btnRefreshSub.textContent = sub.refreshing ? "Yenileniyor..." : "Yenile";
      const desiredVal = sub.reset_day ? String(sub.reset_day) : "auto";
      if (document.activeElement !== el.subResetDay && el.subResetDay.value !== desiredVal) {
        el.subResetDay.value = desiredVal;
      }
    } else {
      el.subCard.classList.add("hidden");
    }

    // Errors
    if (s.last_error && s.last_error !== lastStateError) {
      lastStateError = s.last_error;
      showFeedback(s.last_error, false);
    } else if (!s.last_error) {
      lastStateError = "";
    }

    // Profiles
    renderProfiles(s.profiles, s.active_profile_id);

    // Logs (only refresh payload/DOM when log version changed or drawer just opened)
    if (typeof s.log_version === "number") {
      lastLogVersion = s.log_version;
    }
    const logsUpdated = !s.logs_unchanged && Array.isArray(s.logs);
    if (logsUpdated) {
      cachedLogs = s.logs;
    }
    if (!el.logDrawer.classList.contains("hidden") && (logsUpdated || !el.logOutput.textContent)) {
      const stickBottom =
        el.logOutput.scrollHeight - el.logOutput.scrollTop - el.logOutput.clientHeight < 28;
      el.logOutput.textContent = cachedLogs.join("\n") || "Henüz sing-box çıktısı yok.";
      if (stickBottom) {
        el.logOutput.scrollTop = el.logOutput.scrollHeight;
      }
    }
  }

  async function refresh() {
    if (!api()) return;
    if (refreshing) {
      pendingRefresh = true;
      return;
    }
    refreshing = true;
    try {
      do {
        pendingRefresh = false;
        const s =
          lastLogVersion === null
            ? await api().get_state()
            : await api().get_state(lastLogVersion);
        renderState(s);
      } while (pendingRefresh);
    } catch (_err) {
      // Ignore transient poll errors while closing
    } finally {
      refreshing = false;
    }
  }

  el.btnCloseFeedback.addEventListener("click", hideFeedback);

  el.btnRelaunchAdmin.addEventListener("click", async () => {
    if (!api()) return;
    const res = await api().request_admin_relaunch();
    if (res && !res.ok) showFeedback(res.error);
  });

  el.btnDownloadBins.addEventListener("click", async () => {
    if (!api()) return;
    hideFeedback();
    el.btnDownloadBins.disabled = true;
    const res = await api().download_binaries();
    if (res && !res.ok) {
      showFeedback(res.error || "İndirme başarısız.");
    } else {
      showFeedback("sing-box ve Wintun başarıyla indirildi.", true);
    }
    await refresh();
  });

  el.btnConnect.addEventListener("click", async () => {
    if (!api() || isTunnelBusy()) return;
    busyConnect = true;
    const isDisconnecting =
      el.btnConnect.classList.contains("is-connected") ||
      el.btnConnect.classList.contains("is-connecting");
    el.btnConnect.disabled = true;
    el.connectBtnText.textContent = isDisconnecting ? "Kesiliyor..." : "Bağlanıyor...";
    if (!isDisconnecting) {
      el.statusDot.className = "status-dot status-connecting";
      el.statusLabel.textContent = "Bağlanıyor...";
    }
    hideFeedback();
    try {
      const res = await api().toggle_connection();
      if (res && !res.ok && !res.cancelled) {
        showFeedback(res.error || "Bağlantı başlatılamadı.");
      }
    } finally {
      busyConnect = false;
      await refresh();
    }
  });

  el.btnPing.addEventListener("click", async () => {
    if (!api()) return;
    el.pingValue.textContent = "...";
    const res = await api().measure_ping();
    if (res && res.ok) {
      el.pingValue.textContent = `${res.delay} ms`;
    } else if (res && res.error) {
      el.pingValue.textContent = "— ms";
      showFeedback(res.error);
    }
  });

  // Populate 1..31 renewal day options once
  for (let d = 1; d <= 31; d += 1) {
    const opt = document.createElement("option");
    opt.value = String(d);
    opt.textContent = `Her ayın ${d}'i`;
    el.subResetDay.appendChild(opt);
  }

  async function runToggleAction(btn, fn) {
    if (!api() || isTunnelBusy()) return;
    busyAction = true;
    setTunnelControlsDisabled(true);
    const wasConnected =
      el.btnConnect.classList.contains("is-connected") ||
      el.btnConnect.classList.contains("is-connecting");
    const restartsTunnel = wasConnected && btn === el.toggleIpv6;
    if (restartsTunnel) {
      el.btnConnect.disabled = true;
      el.statusDot.className = "status-dot status-connecting";
      el.statusLabel.textContent = "Yeniden bağlanıyor...";
      el.connectBtnText.textContent = "Yeniden bağlanıyor...";
    }
    hideFeedback();
    try {
      const current = btn.getAttribute("aria-checked") === "true";
      const res = await fn(!current);
      if (res && !res.ok && res.error) showFeedback(res.error);
    } finally {
      busyAction = false;
      setTunnelControlsDisabled(false);
      await refresh();
    }
  }

  el.toggleIpv6.addEventListener("click", () =>
    runToggleAction(el.toggleIpv6, (next) => api().set_block_ipv6(next))
  );

  el.toggleTtl.addEventListener("click", () =>
    runToggleAction(el.toggleTtl, (next) => api().set_hotspot_ttl(next))
  );

  el.toggleAutostart.addEventListener("click", () =>
    runToggleAction(el.toggleAutostart, (next) => api().set_auto_connect(next))
  );

  el.subResetDay.addEventListener("change", async () => {
    if (!api()) return;
    const val = el.subResetDay.value === "auto" ? null : Number(el.subResetDay.value);
    const res = await api().set_subscription_reset_day(val);
    if (res && !res.ok && res.error) showFeedback(res.error);
    await refresh();
  });

  el.btnRefreshSub.addEventListener("click", async () => {
    if (!api() || el.btnRefreshSub.disabled) return;
    hideFeedback();
    el.btnRefreshSub.disabled = true;
    el.btnRefreshSub.textContent = "Yenileniyor...";
    try {
      const res = await api().refresh_subscription(false);
      if (res && res.ok) {
        showFeedback(`Abonelik güncellendi (${res.count} profil).`, true);
      } else if (res && res.error) {
        showFeedback(res.error);
      }
    } finally {
      await refresh();
    }
  });

  el.btnRemoveSub.addEventListener("click", async () => {
    if (!api() || isTunnelBusy()) return;
    busyAction = true;
    el.btnRemoveSub.disabled = true;
    try {
      await api().remove_subscription();
      showFeedback("Abonelik ve abonelik profilleri kaldırıldı.", true);
    } finally {
      busyAction = false;
      el.btnRemoveSub.disabled = false;
      await refresh();
    }
  });

  el.btnImportClipboard.addEventListener("click", async () => {
    if (!api()) return;
    hideFeedback();
    el.btnImportClipboard.disabled = true;
    try {
      const res = await api().import_from_clipboard();
      if (res && res.ok) {
        const msg = res.is_subscription
          ? `Abonelik eklendi (${res.count} profil).`
          : `Eklendi: ${res.profile.name} (SNI: ${res.profile.sni_display})`;
        showFeedback(msg, true);
      } else {
        showFeedback((res && res.error) || "Panodan eklenemedi.");
      }
      await refresh();
    } catch (err) {
      showFeedback(`Panodan okuma hatası: ${err && err.message ? err.message : err}`);
    } finally {
      el.btnImportClipboard.disabled = false;
    }
  });

  el.btnPasteToggle.addEventListener("click", () => {
    const isHidden = el.manualImportBox.classList.toggle("hidden");
    el.btnPasteToggle.setAttribute("aria-expanded", String(!isHidden));
    if (!isHidden) el.manualUriInput.focus();
  });

  el.manualImportBox.addEventListener("submit", async (ev) => {
    ev.preventDefault();
    if (!api()) return;
    const uri = el.manualUriInput.value.trim();
    if (!uri) return;
    hideFeedback();
    const res = await api().import_uri(uri);
    if (res && res.ok) {
      el.manualUriInput.value = "";
      el.manualImportBox.classList.add("hidden");
      el.btnPasteToggle.setAttribute("aria-expanded", "false");
      const msg = res.is_subscription
        ? `Abonelik eklendi (${res.count} profil).`
        : `Eklendi: ${res.profile.name}`;
      showFeedback(msg, true);
    } else {
      showFeedback((res && res.error) || "Bağlantı ayrıştırılamadı.");
    }
    await refresh();
  });

  function setLogsOpen(open) {
    el.logDrawer.classList.toggle("hidden", !open);
    el.btnToggleLogs.setAttribute("aria-expanded", String(open));
    if (open) {
      el.logOutput.textContent = cachedLogs.join("\n") || "Henüz sing-box çıktısı yok.";
      el.logOutput.scrollTop = el.logOutput.scrollHeight;
      refresh();
    }
  }

  el.btnToggleLogs.addEventListener("click", () => {
    setLogsOpen(el.logDrawer.classList.contains("hidden"));
  });
  el.btnCloseLogs.addEventListener("click", () => setLogsOpen(false));
  el.btnClearLogs.addEventListener("click", async () => {
    if (!api()) return;
    await api().clear_logs();
    cachedLogs = [];
    lastLogVersion = null;
    el.logOutput.textContent = "";
  });

  let pollTimer = null;

  function pollTick() {
    if (document.hidden) return;
    refresh();
  }

  function startPolling() {
    if (pollTimer !== null) return;
    refresh();
    pollTimer = setInterval(pollTick, 1000);
    document.addEventListener("visibilitychange", () => {
      if (!document.hidden) refresh();
    });
    window.addEventListener("focus", () => {
      if (!document.hidden) refresh();
    });
  }

  if (api()) {
    startPolling();
  } else {
    window.addEventListener("pywebviewready", startPolling);
  }
})();
