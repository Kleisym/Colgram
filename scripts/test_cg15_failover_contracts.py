"""CG15 cell-tower TCP SYN blackhole failover, relay protocol probe, watchdog, and recovery UI contracts."""
from __future__ import annotations

import importlib.util
import shutil
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
CORE = ROOT / "colgram-core/src/main/java/org/colgram/core"
TG_CORE = ROOT / "Telegram-Src/colgram-core/src/main/java/org/colgram/core"
SCRIPTS = ROOT / "scripts"
TEMPLATES = SCRIPTS / "templates"
TG_SRC = ROOT / "Telegram-Src"


def _read(path: Path) -> str:
    return path.read_text(encoding="utf-8", errors="ignore")


def _extract_method(source: str, signature_prefix: str) -> str:
    idx = source.find(signature_prefix)
    if idx < 0:
        raise AssertionError(f"Method not found: {signature_prefix}")
    brace_open = source.find("{", idx)
    if brace_open < 0:
        raise AssertionError(f"Opening brace not found for: {signature_prefix}")
    depth = 0
    for pos in range(brace_open, len(source)):
        ch = source[pos]
        if ch == "{":
            depth += 1
        elif ch == "}":
            depth -= 1
            if depth == 0:
                return source[idx : pos + 1]
    raise AssertionError(f"Unbalanced braces for: {signature_prefix}")


class Cg15FailoverContractsTest(unittest.TestCase):
    def test_colgram_core_five_cg15_mirrors_are_byte_identical(self):
        if not TG_CORE.is_dir():
            self.skipTest("Telegram-Src/colgram-core not present")
        for fname in (
            "ColgramSessionHygiene.java",
            "ColgramDpiBypass.java",
            "ColgramTelegramWsBridge.java",
            "ColgramDohResolver.java",
            "ColgramProxyManager.java",
        ):
            src = (CORE / fname).read_bytes()
            dst = (TG_CORE / fname).read_bytes()
            self.assertEqual(src, dst, f"{fname} differs from Telegram-Src mirror")

    def test_wsa_transport_failover_hygiene_wss_and_doh_contracts(self):
        sh = _read(CORE / "ColgramSessionHygiene.java")
        fallback_5 = _extract_method(
            sh,
            "    public static boolean shouldAllowL3RelayFallback(\n"
            "            boolean isTelegramDc,\n"
            "            boolean allLayer1DcsFailed,\n"
            "            boolean autoProxyOptIn,\n"
            "            boolean internalEncryptedL3Allowed,\n"
            "            EgressMode currentMode)",
        )
        self.assertIn("return autoProxyOptIn || internalEncryptedL3Allowed;", fallback_5)
        self.assertIn(
            "return currentMode == EgressMode.PINNED_L3_RELAY && allL3RelaysFailed;",
            _extract_method(sh, "public static boolean shouldProbeDirectRecoveryAfterL3Failure("),
        )
        bot_host = _extract_method(sh, "public static boolean isBotApiHost(String host)")
        self.assertIn('"api.telegram.org".equals(h)', bot_host)

        dpi = _read(CORE / "ColgramDpiBypass.java")
        self.assertIn("static final long L3_SEARCH_EXHAUSTED_MS = 10_000L;", dpi)
        self.assertIn("isInternalL3RelayRescueAllowed()", dpi)
        self.assertIn("isL3SearchExhausted()", dpi)
        self.assertIn("probeDirectWssEdgeSync()", dpi)
        self.assertIn("if (ColgramSessionHygiene.isBotApiHost(trimmed)) return false;",
                      _extract_method(dpi, "static boolean isEligibleForL3RelayCascade(String targetHost, int targetPort)"))
        wss_rec = _extract_method(dpi, "private static void recordWssL3RelaySuccess(")
        self.assertIn("EgressMode.PINNED_L3_RELAY", wss_rec)
        self.assertIn('"wss-relay:" + label', wss_rec)
        zero_prog = _extract_method(dpi, "private static void handleStrictL3ZeroRelaysProgress()")
        self.assertIn("ColgramProxyManager.triggerImmediateL3RelayRefresh();", zero_prog)
        self.assertIn("ColgramProxyManager.triggerEmergencyWarpProbeIfAvailable();", zero_prog)
        status_fn = _extract_method(dpi, "static String upstreamStatusForBound(boolean listenerBound)")
        self.assertIn("if (!isInternalL3RelayRescueAllowed())", status_fn)
        self.assertIn("if (isL3SearchExhausted())", status_fn)
        self.assertIn('"TCP SYN блокируется вышкой · ищу L3-мост…"', status_fn)

        ws = _read(CORE / "ColgramTelegramWsBridge.java")
        fb = _extract_method(ws, "static int[] fallbackFragModes(int primary, boolean canNative)")
        self.assertLess(fb.index("FRAG_SPOOF_SNI_TLSREC"), fb.index("FRAG_NATIVE_MULTI_SPLIT_TLSREC"))
        self.assertLess(fb.index("FRAG_NO_SNI_TLSREC"), fb.index("FRAG_NATIVE_MULTI_SPLIT_TLSREC"))
        dial_conn = _extract_method(ws, "static int selectConnectedSocketFragMode(")
        self.assertIn("return FRAG_SPOOF_SNI_TLSREC;", dial_conn)

        doh = _read(CORE / "ColgramDohResolver.java")
        ru_wave = _extract_method(doh, "static List<Endpoint> extractStrictL3RuWave(List<Endpoint> remaining)")
        self.assertIn('"141.133.184.24:443"', ru_wave)
        self.assertIn("EMERGENCY_RU_DOT.key()", ru_wave)
        self.assertIn("EMERGENCY_RU_DOT_SECONDARY.key()", ru_wave)

    def test_proxy_manager_l3_rescue_never_flips_auto_proxy_and_keeps_optin_switching_gated(self):
        pm = _read(CORE / "ColgramProxyManager.java")
        # ColgramProxyManager must never silently enable autoProxyEnabled behind the user's back.
        self.assertNotIn("ColgramConfig.setAutoProxyEnabled(true)", pm)

        rescue_needed = _extract_method(pm, "private static boolean isL3RelayRescueWorkNeeded()")
        self.assertIn("ColgramDpiBypass.isStrictL3WhitelistDetected()", rescue_needed)
        self.assertIn("ColgramDpiBypass.isInternalL3RelayRescueAllowed()", rescue_needed)
        self.assertIn("getReachableRelays().size() < 2", rescue_needed)

        cat_needed = _extract_method(pm, "static boolean catalogDiscoveryNeeded()")
        self.assertIn("ColgramConfig.isBuiltinProxyEnabled()", cat_needed)
        self.assertIn("!isInAutoCatalogCooldown()", cat_needed)
        self.assertIn("!hasMetCatalogStopTarget(getSelectableProxies(), AUTO_CATALOG_STOP_TARGET)", cat_needed)
        self.assertNotIn("isAutoProxyEnabled()", cat_needed)
        self.assertNotIn("isTelegramConnected()", cat_needed)
        self.assertNotIn("bytesFromTarget()", cat_needed)

        bg_needed = _extract_method(pm, "private static boolean backgroundRelayOrProxyWorkNeeded(boolean manual)")
        self.assertIn("boolean l3RescueNeeded = isL3RelayRescueWorkNeeded();", bg_needed)
        self.assertIn("boolean catalogNeeded = catalogDiscoveryNeeded();", bg_needed)
        self.assertIn("if (!catalogNeeded && !ColgramConfig.isAutoProxyEnabled() && !l3RescueNeeded) return false;", bg_needed)
        self.assertIn("if (catalogNeeded) return true;", bg_needed)

        cat_allowed = _extract_method(pm, "private static boolean catalogChecksAllowed()")
        self.assertIn("boolean l3RescueNeeded = isL3RelayRescueWorkNeeded();", cat_allowed)
        self.assertIn("boolean catalogNeeded = catalogDiscoveryNeeded();", cat_allowed)
        self.assertIn("if (!manualCatalogScanRequested && !catalogNeeded", cat_allowed)
        self.assertIn("&& !ColgramConfig.isAutoProxyEnabled() && !l3RescueNeeded)", cat_allowed)
        self.assertIn("if (!catalogNeeded && ColgramDpiBypass.isBound()", cat_allowed)

        fetch_all = _extract_method(pm, "private static void fetchAndVerifyAllSources(boolean foreground)")
        self.assertIn("if (!foreground && !catalogDiscoveryNeeded() && !backgroundRelayOrProxyWorkNeeded(false)) return;", fetch_all)
        self.assertIn("if (!foreground && canRunBgL3Harvest", fetch_all)
        self.assertIn("&& (ColgramConfig.isAutoProxyEnabled() || isL3RelayRescueWorkNeeded())", fetch_all)

        boot_job = _read(CORE / "ColgramBootJobService.java")
        self.assertIn("ColgramProxyManager.catalogDiscoveryNeeded()", boot_job)

        trigger = _extract_method(pm, "public static void triggerImmediateL3RelayRefresh()")
        self.assertIn("if (!ColgramConfig.isAutoProxyEnabled() && !ColgramDpiBypass.isInternalL3RelayRescueAllowed()) return;", trigger)
        self.assertIn("fastProbeCachedRelaysForL3();", trigger)
        self.assertIn("harvestRelays();", trigger)

        # Explicit auto-proxy switching stays strictly opt-in.
        auto_conn = _extract_method(pm, "private static void autoConnectIfBlocked()")
        self.assertIn("if (!ColgramConfig.isAutoProxyEnabled()) return;", auto_conn)
        em_apply = _extract_method(pm, "private static void applyEmergencyVerifiedProxyIfL3Blocked()")
        self.assertIn("if (!ColgramConfig.isAutoProxyEnabled()) return;", em_apply)
        guest_probe = _extract_method(pm, "private static boolean startBackgroundGuestProbe(")
        self.assertIn("&& ColgramConfig.isAutoProxyEnabled()) {\n                                applyEmergencyVerifiedProxyIfL3Blocked();", guest_probe.replace("\r\n", "\n"))

    def test_relay_sources_mirrors_and_protocol_validation(self):
        pm = _read(CORE / "ColgramProxyManager.java")
        relay_http = pm.split("private static final String[] RELAY_SOURCES_HTTP = {", 1)[1].split("};", 1)[0]
        urls = [ln.strip().strip('",') for ln in relay_http.splitlines() if "https://" in ln]
        self.assertGreaterEqual(len(urls), 6)
        top4 = "\n".join(urls[:4])
        self.assertIn("https://fastly.jsdelivr.net/", top4)
        self.assertIn("https://gcore.jsdelivr.net/", top4)
        self.assertLess(urls.index(next(u for u in urls if "fastly.jsdelivr.net" in u)),
                        urls.index(next(u for u in urls if "cdn.jsdelivr.net" in u)))
        self.assertLess(urls.index(next(u for u in urls if "gcore.jsdelivr.net" in u)),
                        urls.index(next(u for u in urls if "cdn.jsdelivr.net" in u)))

        proto_probe = _extract_method(pm, "static int probeRelayProtocol(ColgramProxyChain.Relay relay, int timeoutMs)")
        self.assertIn("ColgramDpiBypass.activeSystemDpiVpn()", proto_probe)
        self.assertIn("!sysVpn.protect(socket)", proto_probe)
        self.assertIn("out.write(new byte[]{5, 1, 0});", proto_probe)
        self.assertIn("if (ver != 5 || method != 0) return -1;", proto_probe)
        self.assertIn("ColgramSocks5Codec.writeHttpConnectSegmented(", proto_probe)
        self.assertIn('"kws2.web.telegram.org", 443', proto_probe)
        self.assertIn("readHttpConnect2xxResponse(in)", proto_probe)

        http_resp = _extract_method(pm, "private static boolean readHttpConnect2xxResponse(java.io.InputStream in)")
        self.assertIn('status.regionMatches(true, 0, "HTTP/", 0, 5)', http_resp)
        self.assertIn("c0 != '2'", http_resp)

        harvest = _extract_method(pm, "private static void harvestRelays()")
        self.assertIn("probeRelayProtocol(relay,", harvest)
        self.assertNotIn("testProxy(relay.host", harvest)
        self.assertLess(harvest.index("existing.dead || isRelayDead"), harvest.index("if (relayPool.size() >= MAX_RELAYS)"))

        fast_probe = _extract_method(pm, "private static void fastProbeCachedRelaysForL3()")
        self.assertIn("probeRelayProtocol(relay,", fast_probe)
        self.assertNotIn("testProxy(relay.host", fast_probe)

    def test_watchdog_non_destructive_and_recheck_l3_refresh(self):
        pm = _read(CORE / "ColgramProxyManager.java")
        stall = _extract_method(pm, "private static void refreshBypassAfterLocalStall()")
        self.assertIn("if (ColgramDpiBypass.isStrictL3WhitelistDetected())", stall)
        l3_branch = stall.split("if (ColgramDpiBypass.isStrictL3WhitelistDetected())", 1)[1].split("} else {", 1)[0]
        else_branch = stall.split("} else {", 1)[1]
        self.assertIn("ColgramDpiBypass.probeDirectWssEdgeSync()", l3_branch)
        self.assertIn("ColgramDpiBypass.isInternalL3RelayRescueAllowed()", l3_branch)
        self.assertIn("triggerImmediateL3RelayRefresh();", l3_branch)
        self.assertNotIn("resetL3WhitelistCache()", l3_branch)
        self.assertIn("ColgramDpiBypass.resetL3WhitelistCache();", else_branch)

        wd = _extract_method(pm, "private static void connectionWatchdogTick()")
        self.assertNotIn("resetL3WhitelistCache()", wd)
        # 3 call sites: CG30 >=75s continuous TG_STATE_UPDATING watchdog + zero main-DC RX >=16s + stalled local base
        self.assertEqual(wd.count("refreshBypassAfterLocalStall();"), 3)

        recheck = _extract_method(pm, "public static void recheckBypassListener()")
        self.assertIn("ColgramDpiBypass.probeStrictL3WhitelistStatus()", recheck)
        self.assertIn("ColgramDpiBypass.isInternalL3RelayRescueAllowed()", recheck)
        self.assertIn("getReachableRelays().isEmpty()", recheck)
        self.assertIn("lastL3RelayRefreshAt = 0L;", recheck)
        self.assertIn("triggerImmediateL3RelayRefresh();", recheck)

    def test_settings_activity_recovery_sheet_and_auto_proxy_kick(self):
        csa = _read(TEMPLATES / "ColgramSettingsActivity.java")
        click = csa.split("listView.setOnItemClickListener((view, position) -> {", 1)[1].split("return fragmentView;", 1)[0]
        auto_block = click.split("} else if (position == autoProxyRow) {", 1)[1].split("} else if (position == dcRemapRow)", 1)[0]
        self.assertIn("if (val) {", auto_block)
        self.assertIn("ColgramProxyManager.triggerImmediateL3RelayRefresh();", auto_block)
        self.assertIn("ColgramProxyManager.checkPoolNow(false);", auto_block)

        dpi_block = click.split("} else if (position == dpiBypassRow) {", 1)[1].split("} else if (position == sandboxFilesRow)", 1)[0]
        self.assertIn("ColgramProxyManager.recheckBypassListener();", dpi_block)
        self.assertIn("ColgramDpiBypass.isStrictL3WhitelistDetected()", dpi_block)
        self.assertIn("!ColgramDpiBypass.isL3RelayCascadeActive()", dpi_block)
        self.assertIn("ColgramDpiBypass.isL3SearchExhausted()", dpi_block)
        self.assertIn("showStrictL3RecoverySheet();", dpi_block)
        self.assertIn("if (position == dpiBypassRow) return 4;", csa)

        sheet = _extract_method(csa, "private void showStrictL3RecoverySheet()")
        self.assertIn("ColgramUiKit.showInfoSheet(", sheet)
        self.assertIn('"Включить Cloudflare WARP"', sheet)
        self.assertIn("this::openCloudflareWarp", sheet)
        self.assertIn('"Выбрать рабочий прокси"', sheet)
        self.assertIn("this::showPublicProxyNodes", sheet)

        dpi_status = _extract_method(csa, "private String dpiStatusLine()")
        self.assertIn("ColgramDpiBypass.isL3RelayCascadeActive() || ColgramDpiBypass.isStrictL3WhitelistDetected()", dpi_status)

    def test_proxylist_patch_converges_two_pass_from_both_ci204_and_clean_010(self):
        if not (TG_SRC / "TMessagesProj").is_dir():
            self.skipTest("Telegram-Src not cloned")
        if str(SCRIPTS) not in sys.path:
            sys.path.insert(0, str(SCRIPTS))
        import bypass_bg_patches

        ap_spec = importlib.util.spec_from_file_location("apply_patches_cg15", SCRIPTS / "apply-patches.py")
        ap = importlib.util.module_from_spec(ap_spec)
        ap_spec.loader.exec_module(ap)

        sys.path.insert(0, str(SCRIPTS))
        import cg34_net_theme_patches
        from test_bypass_bg_contracts import TRACK_A_TELEGRAM_RELS

        def _assert_converged(proxy_src: str) -> None:
            self.assertEqual(proxy_src.count("private void colgramShowStrictL3RecoverySheet()"), 1)
            self.assertLess(
                proxy_src.index("private void colgramShowStrictL3RecoverySheet()"),
                proxy_src.index("private void colgramShowSourceDiagnostics()"),
            )
            sheet = _extract_method(proxy_src, "private void colgramShowStrictL3RecoverySheet()")
            self.assertIn("ColgramUiKit.showInfoSheet(", sheet)
            self.assertIn("this::startWarpFromProxyScreen", sheet)
            self.assertIn("ColgramProxyManager.selectPublicProxy(getContext())", sheet)
            self.assertIn("ColgramMenuChrome.COLOR_CRIMSON", proxy_src)
            self.assertIn('"L3 · WARP/VPN"', proxy_src)
            self.assertIn('"L3 · ПОИСК"', proxy_src)
            self.assertIn("org.colgram.core.ColgramDpiBypass.isL3SearchExhausted()", proxy_src)

            bind_fn = _extract_method(proxy_src, "public void onBindViewHolder(")
            self.assertIn("org.colgram.core.ColgramProxyManager.recheckBypassListener();", bind_fn)
            self.assertIn("colgramShowStrictL3RecoverySheet();", bind_fn)
            enabled_fn = _extract_method(proxy_src, "public boolean isEnabled(")
            self.assertNotIn("colgramDpiRow", enabled_fn)

        # Pass 1 & 2 from current ci204 Telegram-Src baseline
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            for rel in TRACK_A_TELEGRAM_RELS:
                dst = tmp_path / rel
                dst.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(TG_SRC / rel, dst)
            ap.PATCH_MISSES.clear()
            ap.inject_bypass_boot_and_manifest_hotfixes(str(tmp_path))
            bypass_bg_patches.apply(str(tmp_path), ap.patch_file, ap._patch_file_eol)
            cg34_net_theme_patches._patch_proxy_list_activity(str(tmp_path), ap._patch_file_eol)
            import cg36_warp_ui_patches  # noqa: E402
            import cg78_pin_and_proxy_patches  # noqa: E402
            import cg86_network_warp_ui_patches  # noqa: E402
            cg36_warp_ui_patches.apply(str(tmp_path), ap._patch_file_eol)
            cg78_pin_and_proxy_patches._patch_proxy_list_activity(str(tmp_path), ap._patch_file_eol)
            cg86_network_warp_ui_patches._patch_proxy_list_activity(str(tmp_path / "TMessagesProj/src/main/java/org/telegram/ui"), ap._patch_file_eol)
            self.assertEqual(ap.PATCH_MISSES, [], f"ci204 Pass 1 misses: {ap.PATCH_MISSES}")
            proxy_rel = "TMessagesProj/src/main/java/org/telegram/ui/ProxyListActivity.java"
            snap1 = _read(tmp_path / proxy_rel)
            bypass_bg_patches.apply(str(tmp_path), ap.patch_file, ap._patch_file_eol)
            cg34_net_theme_patches._patch_proxy_list_activity(str(tmp_path), ap._patch_file_eol)
            cg36_warp_ui_patches.apply(str(tmp_path), ap._patch_file_eol)
            cg78_pin_and_proxy_patches._patch_proxy_list_activity(str(tmp_path), ap._patch_file_eol)
            cg86_network_warp_ui_patches._patch_proxy_list_activity(str(tmp_path / "TMessagesProj/src/main/java/org/telegram/ui"), ap._patch_file_eol)
            self.assertEqual(ap.PATCH_MISSES, [], f"ci204 Pass 2 misses: {ap.PATCH_MISSES}")
            snap2 = _read(tmp_path / proxy_rel)
            self.assertEqual(snap1, snap2, "ci204 Pass 2 drifted on ProxyListActivity.java")
            _assert_converged(snap1)

        # Pass 1 & 2 from clean 010-consolidated ProxyListActivity baseline
        with tempfile.TemporaryDirectory() as tmp2:
            tmp2_path = Path(tmp2)
            for rel in TRACK_A_TELEGRAM_RELS:
                dst = tmp2_path / rel
                dst.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(TG_SRC / rel, dst)

            proxy_path = tmp2_path / "TMessagesProj/src/main/java/org/telegram/ui/ProxyListActivity.java"
            proxy_txt = _read(proxy_path).replace("\r\n", "\n")
            # Revert ProxyListActivity back to pre-bypass_bg_patches (clean 010 + koliti) state
            cg34_status_toggle_block = """    // COLGRAM_CG34_SYSVPN_FORCE_STOP = 1
    private String colgramSystemDpiStatus() {
        Context ctx = getContext();
        String st = org.colgram.core.ColgramCallSocksTunnel.systemDpiStatus(ctx);
        if ("running".equals(st)) {
            return "Активен для всего телефона (SNI-разрез + DoH + QUIC-блок)";
        }
        if ("stopping".equals(st)) {
            return "Остановка системного обхода… · нажмите для сброса";
        }
        if ("starting".equals(st) || colgramSystemDpiPending) {
            return "Запуск системного локального обхода…";
        }
        if (org.colgram.core.ColgramCallSocksTunnel.isSystemDpiActiveOrStopping(ctx)) {
            return "Туннель завис в фоне · нажмите для отключения";
        }
        if ("failed".equals(st)) {
            String err = org.colgram.core.ColgramCallSocksTunnel.systemDpiLastError(ctx);
            return (err != null && !err.isEmpty())
                    ? ("Ошибка запуска (" + err + ") · нажмите для повтора")
                    : "Не удалось запустить · нажмите для повтора";
        }
        return "YouTube, Discord, браузеры и звонки • без внешнего VPN";
    }

    private void toggleSystemDpiFromProxyScreen() {
        Context ctx = getContext();
        if (ctx == null || getParentActivity() == null) return;
        Context app = ctx.getApplicationContext();
        String st = org.colgram.core.ColgramCallSocksTunnel.systemDpiStatus(app);
        if ("running".equals(st) || "starting".equals(st) || "stopping".equals(st)
                || colgramSystemDpiPending
                || org.colgram.core.ColgramCallSocksTunnel.isSystemDpiActiveOrStopping(app)) {
            colgramSystemDpiPending = false;
            org.colgram.core.ColgramRouteEpoch.next();
            warpOperations.execute(() -> {
                org.colgram.core.ColgramCallSocksTunnel.forceStopSystemDpi(app);
                org.colgram.core.ColgramCallSocksTunnel.awaitStopped(app, 2500L);
                refreshWarpState();
            });
            refreshWarpState();
            return;
        }"""
            clean_010_status_toggle_block = """    private String colgramSystemDpiStatus() {
        Context ctx = getContext();
        String st = org.colgram.core.ColgramCallSocksTunnel.systemDpiStatus(ctx);
        if ("running".equals(st)) {
            return "Активен для всего телефона (SNI-разрез + DoH + QUIC-блок)";
        }
        if ("starting".equals(st) || colgramSystemDpiPending) {
            return "Запуск системного локального обхода…";
        }
        return "YouTube, Discord, браузеры и звонки • без внешнего VPN";
    }

    private void toggleSystemDpiFromProxyScreen() {
        Context ctx = getContext();
        if (ctx == null || getParentActivity() == null) return;
        Context app = ctx.getApplicationContext();
        String st = org.colgram.core.ColgramCallSocksTunnel.systemDpiStatus(app);
        if ("running".equals(st) || "starting".equals(st) || colgramSystemDpiPending) {
            colgramSystemDpiPending = false;
            org.colgram.core.ColgramRouteEpoch.next();
            warpOperations.execute(() -> {
                org.colgram.core.ColgramCallSocksTunnel.stopSystemDpi(app);
                refreshWarpState();
            });
            refreshWarpState();
            return;
        }"""
            failed_status_block = """        if ("failed".equals(st)) {
            String err = org.colgram.core.ColgramCallSocksTunnel.systemDpiLastError(ctx);
            return (err != null && !err.isEmpty())
                    ? ("Ошибка запуска (" + err + ") · нажмите для повтора")
                    : "Не удалось запустить · нажмите для повтора";
        }
"""
            if cg34_status_toggle_block in proxy_txt:
                proxy_txt = proxy_txt.replace(cg34_status_toggle_block, clean_010_status_toggle_block, 1)
            elif "    // COLGRAM_CG34_SYSVPN_FORCE_STOP = 1\n" in proxy_txt:
                s_st = proxy_txt.index("    // COLGRAM_CG34_SYSVPN_FORCE_STOP = 1\n")
                e_st = proxy_txt.index("        if (org.colgram.core.ColgramConfig.isWarpEnabled()", s_st)
                proxy_txt = proxy_txt[:s_st] + clean_010_status_toggle_block + "\n" + proxy_txt[e_st:]
            else:
                proxy_txt = proxy_txt.replace(failed_status_block, "", 1)

            patched_start_sys = """    private void startSystemDpiNow(Context app) {
        colgramSystemDpiPending = true;
        org.colgram.core.ColgramRouteEpoch.next();
        refreshWarpState();
        warpOperations.execute(() -> {
            String err = null;
            try {
                if (!org.colgram.core.ColgramCallSocksTunnel.awaitStopped(app, 3000L)) {
                    err = "VPN_TEARDOWN_TIMEOUT";
                } else {
                    org.colgram.core.ColgramCallSocksTunnel.startSystemDpi(app);
                    for (int i = 0; i < 40; i++) {
                        String curSt = org.colgram.core.ColgramCallSocksTunnel.systemDpiStatus(app);
                        if (!"starting".equals(curSt)) {
                            if ("failed".equals(curSt) || !"running".equals(curSt)) {
                                String last = org.colgram.core.ColgramCallSocksTunnel.systemDpiLastError(app);
                                err = (last != null && !last.isEmpty()) ? last : ("VPN_" + curSt);
                            }
                            break;
                        }
                        try { Thread.sleep(75L); } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    }
                    if (err == null && "starting".equals(org.colgram.core.ColgramCallSocksTunnel.systemDpiStatus(app))) {
                        String last = org.colgram.core.ColgramCallSocksTunnel.systemDpiLastError(app);
                        if (last != null && !last.isEmpty()) {
                            err = last;
                        }
                    }
                }
            } catch (Throwable t) {
                String last = org.colgram.core.ColgramCallSocksTunnel.systemDpiLastError(app);
                err = (last != null && !last.isEmpty()) ? last : t.getClass().getSimpleName();
            }
            final String finalErr = err;
            AndroidUtilities.runOnUIThread(() -> {
                colgramSystemDpiPending = false;
                if (finalErr != null && getContext() != null) {
                    ColgramUiKit.showNotice(ProxyListActivity.this, org.telegram.messenger.R.drawable.msg_info, "Локальный обход: " + finalErr, true);
                }
                refreshWarpState();
            });
        });
    }"""
            clean_010_start_sys = """    private void startSystemDpiNow(Context app) {
        colgramSystemDpiPending = true;
        org.colgram.core.ColgramRouteEpoch.next();
        refreshWarpState();
        warpOperations.execute(() -> {
            String err = null;
            try {
                org.colgram.core.ColgramCallSocksTunnel.startSystemDpi(app);
            } catch (Throwable t) {
                err = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
            }
            final String finalErr = err;
            AndroidUtilities.runOnUIThread(() -> {
                colgramSystemDpiPending = false;
                if (finalErr != null && getContext() != null) {
                    android.widget.Toast.makeText(getContext(), "Локальный обход: " + finalErr, android.widget.Toast.LENGTH_LONG).show();
                }
                refreshWarpState();
            });
        });
    }"""
            if "// colgram-cg54-sysdpi-nonblocking-poll" in proxy_txt:
                s_idx = proxy_txt.index("    private void startSystemDpiNow(Context app) {")
                end_marker = "    @Override\n    public void onActivityResultFragment("
                e_idx = proxy_txt.index(end_marker, s_idx + 10)
                proxy_txt = proxy_txt[:s_idx] + clean_010_start_sys + "\n\n" + proxy_txt[e_idx:]
            else:
                self.assertIn(patched_start_sys, proxy_txt)
                proxy_txt = proxy_txt.replace(patched_start_sys, clean_010_start_sys, 1)

            ci204_dpi_row = """                    if (position == colgramDpiRow) {
                        cell.setText(ColgramSubscriptionControls.label("Локальный слой всегда включён", "Local base is always on")
                                + "\\n" + colgramDpiStatus());
                        cell.setOnClickListener(v -> {
                            org.colgram.core.ColgramProxyManager.recheckBypassListener();
                            ColgramUiKit.showNotice(ProxyListActivity.this, org.telegram.messenger.R.drawable.msg_info,
                                    ColgramSubscriptionControls.label("Перепроверка локального транспорта…", "Re-checking local bypass listener…"),
                                    false);
                        });
                        cell.setClickable(true);
                        cell.getTextView().setMovementMethod(null);
                        cell.getTextView().setClickable(false);
                    } else if (position == colgramBackgroundProxyRow) {"""
            clean_010_dpi_row = """                    if (position == colgramDpiRow) {
                        cell.setText(ColgramSubscriptionControls.label("Локальный слой всегда включён", "Local base is always on")
                                + "\\n" + colgramDpiStatus());
                    } else if (position == colgramBackgroundProxyRow) {"""
            if ci204_dpi_row in proxy_txt:
                proxy_txt = proxy_txt.replace(ci204_dpi_row, clean_010_dpi_row, 1)
            proxy_path.write_text(proxy_txt, encoding="utf-8", newline="\n")

            import cg36_warp_ui_patches  # noqa: E402
            import cg78_pin_and_proxy_patches  # noqa: E402
            import cg86_network_warp_ui_patches  # noqa: E402
            ap.PATCH_MISSES.clear()
            bypass_bg_patches.apply(str(tmp2_path), ap.patch_file, ap._patch_file_eol)
            cg34_net_theme_patches._patch_proxy_list_activity(str(tmp2_path), ap._patch_file_eol)
            cg36_warp_ui_patches.apply(str(tmp2_path), ap._patch_file_eol)
            cg78_pin_and_proxy_patches._patch_proxy_list_activity(str(tmp2_path), ap._patch_file_eol)
            cg86_network_warp_ui_patches._patch_proxy_list_activity(str(tmp2_path / "TMessagesProj/src/main/java/org/telegram/ui"), ap._patch_file_eol)
            self.assertEqual(ap.PATCH_MISSES, [], f"010-baseline Pass 1 misses: {ap.PATCH_MISSES}")
            snap_a = _read(proxy_path)
            bypass_bg_patches.apply(str(tmp2_path), ap.patch_file, ap._patch_file_eol)
            cg34_net_theme_patches._patch_proxy_list_activity(str(tmp2_path), ap._patch_file_eol)
            cg36_warp_ui_patches.apply(str(tmp2_path), ap._patch_file_eol)
            cg78_pin_and_proxy_patches._patch_proxy_list_activity(str(tmp2_path), ap._patch_file_eol)
            cg86_network_warp_ui_patches._patch_proxy_list_activity(str(tmp2_path / "TMessagesProj/src/main/java/org/telegram/ui"), ap._patch_file_eol)
            self.assertEqual(ap.PATCH_MISSES, [], f"010-baseline Pass 2 misses: {ap.PATCH_MISSES}")
            snap_b = _read(proxy_path)
            self.assertEqual(snap_a, snap_b, "010-baseline Pass 2 drifted on ProxyListActivity.java")
            _assert_converged(snap_a)
            self.assertEqual(snap1.replace("\r\n", "\n"), snap_a.replace("\r\n", "\n"),
                             "ci204 and clean-010 ProxyListActivity outputs must converge identically")


if __name__ == "__main__":
    unittest.main()
