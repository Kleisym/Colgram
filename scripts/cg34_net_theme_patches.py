# -*- coding: utf-8 -*-
"""CG34 Network, System-Wide VPN UI, Audio Loader Contrast & Theme Cache Patches.

Modular patch script exporting `apply(repo_path, eol_patch_fn=None)`:
1. FileLoadOperation.java (RC-1A):
   - Gate CDN DC 203 offload inside `colgramIsCdnAllowed()` while local DPI bypass is active
     without an overlay VPN so channel audio & media stay on WSS-bridged origin DCs (-1..-5)
     while keeping `req.cdn_supported = colgramIsCdnAllowed();` intact.
2. ProxyListActivity.java (RC-2E):
   - Reflect live/stopping/zombie System-Wide VPN state via `isSystemDpiActiveOrStopping(ctx)`,
     surface clear "Остановка…" / zombie subtitles, and unconditionally tear down via
     `forceStopSystemDpi(app)` when toggling off.
3. Theme.java & ChatMessageCell.java (RC-3A..3B):
   - Separate circular loader fill (`key_chat_inLoader`/`outLoader`) from foreground icon &
     progress keys (`key_chat_inMediaIcon`/`outMediaIcon`, `AudioProgress`, `FileProgress`)
     using `ColgramThemePolicy.resolveMediaLoaderCircle` (>= 3.0:1 vs bubble) and
     `ColgramThemePolicy.resolveMediaLoaderIcon` (>= 4.5:1 vs circle) across Cyber, Dark, Light,
     and `linkPreview` channel audio cells.
4. DarkThemeResourceProvider.java, WrappedResourceProvider.java, ChatActivity.java (RC-4A):
   - Opt static/non-animating `Theme.ResourcesProvider` implementations into
     `colgramSupportsStaticColorCache()` so `Theme.colgramProviderColorCache` eliminates
     per-frame WCAG guard overhead in Stories, Media Viewer, Bottom Sheets, and Chat screens.

Strictly 2-pass idempotent and EOL-preserving.
"""
from __future__ import annotations

import os
from typing import Callable, Optional, Sequence, Tuple


def _read_norm(path: str) -> Tuple[str, str]:
    with open(path, "r", encoding="utf-8", errors="ignore", newline="") as fh:
        raw = fh.read()
    eol = "\r\n" if "\r\n" in raw else "\n"
    return raw.replace("\r\n", "\n"), eol


def _write_if_changed(path: str, old_norm: str, new_norm: str, eol: str) -> bool:
    if new_norm == old_norm:
        return False
    out = new_norm.replace("\n", eol)
    with open(path, "w", encoding="utf-8", newline="") as fh:
        fh.write(out)
    return True


def _patch_variants(
    path: str,
    anchors: Sequence[str],
    replacement: str,
    label: str,
    eol_patch_fn: Optional[Callable[[str, str, str, str], bool]] = None,
    marker: str = "",
) -> bool:
    """Apply an EOL-preserving, 2-pass idempotent replacement matching any known anchor variant."""
    if not os.path.isfile(path):
        return False
    norm, eol = _read_norm(path)
    new_norm = replacement.replace("\r\n", "\n")
    marker_norm = marker.replace("\r\n", "\n") if marker else ""
    if (marker_norm and marker_norm in norm) or (new_norm and new_norm in norm):
        return False
    for anchor in anchors:
        old_norm = anchor.replace("\r\n", "\n")
        if old_norm in norm:
            if eol_patch_fn is not None:
                return bool(eol_patch_fn(path, old_norm, new_norm, label))
            return _write_if_changed(path, norm, norm.replace(old_norm, new_norm, 1), eol)
    if eol_patch_fn is not None:
        return bool(eol_patch_fn(path, anchors[-1].replace("\r\n", "\n"), new_norm, label))
    raise RuntimeError(f"cg34_net_theme_patches: anchor missing for {label} in {path}")


def _patch_file_load_operation(repo_path: str, eol_patch_fn=None) -> bool:
    path = os.path.join(
        repo_path,
        "TMessagesProj",
        "src",
        "main",
        "java",
        "org",
        "telegram",
        "messenger",
        "FileLoadOperation.java",
    )
    return _patch_variants(
        path,
        [
            (
                "    private static boolean colgramIsCdnAllowed() {\n"
                "        long until = colgramCdnFailedUntilMs;"
            ),
            (
                "    private static boolean colgramIsCdnAllowed() {\n"
                "        // COLGRAM_CG34_CDN_WSS_GATE = 1\n"
                "        if (org.colgram.core.ColgramDpiBypass.isBound()\n"
                "                && !org.colgram.core.ColgramDpiBypass.isOverlayVpnActive()) {\n"
                "            return false;\n"
                "        }\n"
                "        long until = colgramCdnFailedUntilMs;"
            ),
        ],
        (
            "    private static boolean colgramIsCdnAllowed() {\n"
            "        // COLGRAM_CG34_CDN_WSS_GATE = 1\n"
            "        // COLGRAM_CG84_CDN_ALLOW_NETPULSE_V2 = 1\n"
            "        if (org.colgram.core.ColgramDpiBypass.isBound()\n"
            "                && !org.colgram.core.ColgramDpiBypass.isOverlayVpnActive()\n"
            "                && !org.colgram.core.ColgramDpiBypass.isNetPulseV2Active()) {\n"
            "            return false;\n"
            "        }\n"
            "        long until = colgramCdnFailedUntilMs;"
        ),
        "FileLoadOperation gate CDN DC203 inside colgramIsCdnAllowed while local DPI WSS bridge active (CG34 RC-1A / CG84)",
        eol_patch_fn=eol_patch_fn,
        marker="// COLGRAM_CG84_CDN_ALLOW_NETPULSE_V2 = 1",
    )


def _patch_proxy_list_activity(repo_path: str, eol_patch_fn=None) -> bool:
    path = os.path.join(
        repo_path,
        "TMessagesProj",
        "src",
        "main",
        "java",
        "org",
        "telegram",
        "ui",
        "ProxyListActivity.java",
    )
    if not os.path.isfile(path):
        return False

    changed = False

    # 2a. updateRow live status check
    changed |= _patch_variants(
        path,
        [
            (
                "                    if (colgramSystemDpiRow == position) {\n"
                "                        boolean sysActive = colgramSystemDpiPending\n"
                "                                || org.colgram.core.ColgramCallSocksTunnel.isSystemDpiRunning(getContext())\n"
                "                                || \"starting\".equals(org.colgram.core.ColgramCallSocksTunnel.systemDpiStatus(getContext()));"
            ),
        ],
        (
            "                    if (colgramSystemDpiRow == position) {\n"
            "                        // COLGRAM_CG34_SYSVPN_ROW_SYNC = 1\n"
            "                        boolean sysActive = colgramSystemDpiPending\n"
            "                                || org.colgram.core.ColgramCallSocksTunnel.isSystemDpiActiveOrStopping(getContext());"
        ),
        "ProxyListActivity updateRow system-dpi active/zombie sync (CG34 RC-2E)",
        eol_patch_fn=eol_patch_fn,
        marker="// COLGRAM_CG34_SYSVPN_ROW_SYNC = 1",
    )

    # 2b. colgramSystemDpiStatus() & toggleSystemDpiFromProxyScreen()
    changed |= _patch_variants(
        path,
        [
            (
                "    private String colgramSystemDpiStatus() {\n"
                "        Context ctx = getContext();\n"
                "        String st = org.colgram.core.ColgramCallSocksTunnel.systemDpiStatus(ctx);\n"
                "        if (\"running\".equals(st)) {\n"
                "            return \"Активен для всего телефона (SNI-разрез + DoH + QUIC-блок)\";\n"
                "        }\n"
                "        if (\"starting\".equals(st) || colgramSystemDpiPending) {\n"
                "            return \"Запуск системного локального обхода…\";\n"
                "        }\n"
                "        if (\"failed\".equals(st)) {\n"
                "            String err = org.colgram.core.ColgramCallSocksTunnel.systemDpiLastError(ctx);\n"
                "            return (err != null && !err.isEmpty())\n"
                "                    ? (\"Ошибка запуска (\" + err + \") · нажмите для повтора\")\n"
                "                    : \"Не удалось запустить · нажмите для повтора\";\n"
                "        }\n"
                "        return \"YouTube, Discord, браузеры и звонки • без внешнего VPN\";\n"
                "    }\n"
                "\n"
                "    private void toggleSystemDpiFromProxyScreen() {\n"
                "        Context ctx = getContext();\n"
                "        if (ctx == null || getParentActivity() == null) return;\n"
                "        Context app = ctx.getApplicationContext();\n"
                "        String st = org.colgram.core.ColgramCallSocksTunnel.systemDpiStatus(app);\n"
                "        if (\"running\".equals(st) || \"starting\".equals(st) || colgramSystemDpiPending) {\n"
                "            colgramSystemDpiPending = false;\n"
                "            org.colgram.core.ColgramRouteEpoch.next();\n"
                "            warpOperations.execute(() -> {\n"
                "                org.colgram.core.ColgramCallSocksTunnel.stopSystemDpi(app);\n"
                "                refreshWarpState();\n"
                "            });\n"
                "            refreshWarpState();\n"
                "            return;\n"
                "        }"
            ),
        ],
        (
            "    // COLGRAM_CG34_SYSVPN_FORCE_STOP = 1\n"
            "    private String colgramSystemDpiStatus() {\n"
            "        Context ctx = getContext();\n"
            "        String st = org.colgram.core.ColgramCallSocksTunnel.systemDpiStatus(ctx);\n"
            "        if (\"running\".equals(st)) {\n"
            "            return \"Активен для всего телефона (SNI-разрез + DoH + QUIC-блок)\";\n"
            "        }\n"
            "        if (\"stopping\".equals(st)) {\n"
            "            return \"Остановка системного обхода… · нажмите для сброса\";\n"
            "        }\n"
            "        if (\"starting\".equals(st) || colgramSystemDpiPending) {\n"
            "            return \"Запуск системного локального обхода…\";\n"
            "        }\n"
            "        if (org.colgram.core.ColgramCallSocksTunnel.isSystemDpiActiveOrStopping(ctx)) {\n"
            "            return \"Туннель завис в фоне · нажмите для отключения\";\n"
            "        }\n"
            "        if (\"failed\".equals(st)) {\n"
            "            String err = org.colgram.core.ColgramCallSocksTunnel.systemDpiLastError(ctx);\n"
            "            return (err != null && !err.isEmpty())\n"
            "                    ? (\"Ошибка запуска (\" + err + \") · нажмите для повтора\")\n"
            "                    : \"Не удалось запустить · нажмите для повтора\";\n"
            "        }\n"
            "        return \"YouTube, Discord, браузеры и звонки • без внешнего VPN\";\n"
            "    }\n"
            "\n"
            "    private void toggleSystemDpiFromProxyScreen() {\n"
            "        Context ctx = getContext();\n"
            "        if (ctx == null || getParentActivity() == null) return;\n"
            "        Context app = ctx.getApplicationContext();\n"
            "        String st = org.colgram.core.ColgramCallSocksTunnel.systemDpiStatus(app);\n"
            "        if (\"running\".equals(st) || \"starting\".equals(st) || \"stopping\".equals(st)\n"
            "                || colgramSystemDpiPending\n"
            "                || org.colgram.core.ColgramCallSocksTunnel.isSystemDpiActiveOrStopping(app)) {\n"
            "            colgramSystemDpiPending = false;\n"
            "            org.colgram.core.ColgramRouteEpoch.next();\n"
            "            warpOperations.execute(() -> {\n"
            "                org.colgram.core.ColgramCallSocksTunnel.forceStopSystemDpi(app);\n"
            "                org.colgram.core.ColgramCallSocksTunnel.awaitStopped(app, 2500L);\n"
            "                refreshWarpState();\n"
            "            });\n"
            "            refreshWarpState();\n"
            "            return;\n"
            "        }"
        ),
        "ProxyListActivity stopping/zombie status and unconditional forceStopSystemDpi (CG34 RC-2E)",
        eol_patch_fn=eol_patch_fn,
        marker="// COLGRAM_CG34_SYSVPN_FORCE_STOP = 1",
    )

    # 2c. onBindViewHolder
    changed |= _patch_variants(
        path,
        [
            (
                "                    } else if (position == colgramSystemDpiRow) {\n"
                "                        ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_EMERALD, R.drawable.outline_shield_check);\n"
                "                        boolean sysActive = colgramSystemDpiPending || org.colgram.core.ColgramCallSocksTunnel.isSystemDpiRunning(getContext())\n"
                "                                || \"starting\".equals(org.colgram.core.ColgramCallSocksTunnel.systemDpiStatus(getContext()));"
            ),
        ],
        (
            "                    } else if (position == colgramSystemDpiRow) {\n"
            "                        ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_EMERALD, R.drawable.outline_shield_check);\n"
            "                        // COLGRAM_CG34_SYSVPN_BIND = 1\n"
            "                        boolean sysActive = colgramSystemDpiPending || org.colgram.core.ColgramCallSocksTunnel.isSystemDpiActiveOrStopping(getContext());"
        ),
        "ProxyListActivity onBindViewHolder system-dpi active check (CG34 RC-2E)",
        eol_patch_fn=eol_patch_fn,
        marker="// COLGRAM_CG34_SYSVPN_BIND = 1",
    )

    # 2d. onBindViewHolder payloads
    changed |= _patch_variants(
        path,
        [
            (
                "                } else if (position == colgramSystemDpiRow) {\n"
                "                    boolean sysActive = colgramSystemDpiPending || org.colgram.core.ColgramCallSocksTunnel.isSystemDpiRunning(getContext())\n"
                "                            || \"starting\".equals(org.colgram.core.ColgramCallSocksTunnel.systemDpiStatus(getContext()));\n"
                "                    checkCell.setChecked(sysActive);\n"
                "                } else if (position == rotationRow) {\n"
                "                    checkCell.setChecked(SharedConfig.proxyRotationEnabled);\n"
                "                }\n"
                "            } else {\n"
                "                super.onBindViewHolder(holder, position, payloads);"
            ),
        ],
        (
            "                } else if (position == colgramSystemDpiRow) {\n"
            "                    // COLGRAM_CG34_SYSVPN_PAYLOAD = 1\n"
            "                    boolean sysActive = colgramSystemDpiPending || org.colgram.core.ColgramCallSocksTunnel.isSystemDpiActiveOrStopping(getContext());\n"
            "                    checkCell.setChecked(sysActive);\n"
            "                } else if (position == rotationRow) {\n"
            "                    checkCell.setChecked(SharedConfig.proxyRotationEnabled);\n"
            "                }\n"
            "            } else {\n"
            "                super.onBindViewHolder(holder, position, payloads);"
        ),
        "ProxyListActivity payload system-dpi active check (CG34 RC-2E)",
        eol_patch_fn=eol_patch_fn,
        marker="// COLGRAM_CG34_SYSVPN_PAYLOAD = 1",
    )

    # 2e. onViewAttachedToWindow
    changed |= _patch_variants(
        path,
        [
            (
                "                } else if (position == colgramSystemDpiRow) {\n"
                "                    boolean sysActive = colgramSystemDpiPending || org.colgram.core.ColgramCallSocksTunnel.isSystemDpiRunning(getContext())\n"
                "                            || \"starting\".equals(org.colgram.core.ColgramCallSocksTunnel.systemDpiStatus(getContext()));\n"
                "                    checkCell.setChecked(sysActive);\n"
                "                } else if (position == rotationRow) {\n"
                "                    checkCell.setChecked(SharedConfig.proxyRotationEnabled);\n"
                "                }\n"
                "            }\n"
                "        }\n"
                "\n"
                "        @Override\n"
                "        public boolean isEnabled"
            ),
        ],
        (
            "                } else if (position == colgramSystemDpiRow) {\n"
            "                    // COLGRAM_CG34_SYSVPN_ATTACH = 1\n"
            "                    boolean sysActive = colgramSystemDpiPending || org.colgram.core.ColgramCallSocksTunnel.isSystemDpiActiveOrStopping(getContext());\n"
            "                    checkCell.setChecked(sysActive);\n"
            "                } else if (position == rotationRow) {\n"
            "                    checkCell.setChecked(SharedConfig.proxyRotationEnabled);\n"
            "                }\n"
            "            }\n"
            "        }\n"
            "\n"
            "        @Override\n"
            "        public boolean isEnabled"
        ),
        "ProxyListActivity onViewAttachedToWindow system-dpi active check (CG34 RC-2E)",
        eol_patch_fn=eol_patch_fn,
        marker="// COLGRAM_CG34_SYSVPN_ATTACH = 1",
    )

    return changed


def _patch_theme(repo_path: str, eol_patch_fn=None) -> bool:
    path = os.path.join(
        repo_path,
        "TMessagesProj",
        "src",
        "main",
        "java",
        "org",
        "telegram",
        "ui",
        "ActionBar",
        "Theme.java",
    )
    if not os.path.isfile(path):
        return False

    changed = False

    # 3a. Dedicated media loader circle vs icon contrast guard in colgramGuard()
    changed |= _patch_variants(
        path,
        [
            (
                "        // Incoming bubbles\n"
                "        if (key == key_chat_messageTextIn\n"
                "                || key == key_chat_inReplyMessageText\n"
                "                || key == key_chat_inContactNameText || key == key_chat_inAudioTitleText\n"
                "                || key == key_chat_inFileNameText || key == key_chat_inPreviewInstantText) {\n"
                "            int inBg = colgramEffectiveInBubble(colgramCyber, provider);\n"
                "            return colgramMemoPolicy(COLGRAM_OP_READABLE_1,\n"
                "                    color, inBg, 0xffffffff, 0xff14181e, 70, 0);\n"
                "        }\n"
                "        if (key == key_chat_inReplyNameText || key == key_chat_inReplyLine\n"
                "                || key == key_chat_inForwardedNameText || key == key_chat_inViaBotNameText\n"
                "                || key == key_chat_inSiteNameText) {\n"
                "            int inBg = colgramEffectiveInBubble(colgramCyber, provider);\n"
                "            return colgramMemoPolicy(COLGRAM_OP_ACCENT_1,\n"
                "                    color, inBg, 0xff8dc8ff, 0xff15528a, 45, 0);\n"
                "        }\n"
                "        if (key == key_chat_inTimeText || key == key_chat_inTimeSelectedText\n"
                "                || key == key_chat_inViews || key == key_chat_inViewsSelected\n"
                "                || key == key_chat_inAdminText || key == key_chat_inAdminSelectedText\n"
                "                || key == key_chat_inMenu || key == key_chat_inMenuSelected\n"
                "                || key == key_chat_inReplyMediaMessageText || key == key_chat_inReplyMediaMessageSelectedText\n"
                "                || key == key_chat_inAudioPerformerText || key == key_chat_inAudioPerformerSelectedText\n"
                "                || key == key_chat_inAudioDurationText || key == key_chat_inAudioDurationSelectedText\n"
                "                || key == key_chat_inFileInfoText || key == key_chat_inFileInfoSelectedText\n"
                "                || key == key_chat_inContactPhoneText || key == key_chat_inContactPhoneSelectedText\n"
                "                || key == key_chat_inVenueInfoText || key == key_chat_inVenueInfoSelectedText\n"
                "                || key == key_chat_inSentClock || key == key_chat_inSentClockSelected\n"
                "                || key == key_chat_inMediaIcon || key == key_chat_inMediaIconSelected\n"
                "                || key == key_chat_inInstant || key == key_chat_inInstantSelected\n"
                "                || key == key_chat_inLoader || key == key_chat_inLoaderSelected) {"
            ),
        ],
        (
            "        // COLGRAM_CG34_MEDIA_LOADER_CONTRAST = 1\n"
            "        if (key == key_chat_inLoader || key == key_chat_inLoaderSelected\n"
            "                || key == key_chat_outLoader || key == key_chat_outLoaderSelected) {\n"
            "            boolean outKey = (key == key_chat_outLoader || key == key_chat_outLoaderSelected);\n"
            "            boolean selKey = (key == key_chat_inLoaderSelected || key == key_chat_outLoaderSelected);\n"
            "            int bubbleBg = outKey\n"
            "                    ? (selKey ? colgramEffectiveOutBubbleSelected(colgramCyber, provider)\n"
            "                              : colgramEffectiveOutBubble(colgramCyber, provider))\n"
            "                    : (selKey ? colgramEffectiveColor(key_chat_inBubbleSelected, colgramCyber, provider)\n"
            "                              : colgramEffectiveInBubble(colgramCyber, provider));\n"
            "            return org.colgram.core.ColgramThemePolicy.resolveMediaLoaderCircle(color, bubbleBg, colgramCyber, outKey);\n"
            "        }\n"
            "        if (key == key_chat_inMediaIcon || key == key_chat_inMediaIconSelected\n"
            "                || key == key_chat_outMediaIcon || key == key_chat_outMediaIconSelected\n"
            "                || key == key_chat_inAudioProgress || key == key_chat_inAudioSelectedProgress\n"
            "                || key == key_chat_outAudioProgress || key == key_chat_outAudioSelectedProgress\n"
            "                || key == key_chat_inFileProgress || key == key_chat_inFileProgressSelected\n"
            "                || key == key_chat_outFileProgress || key == key_chat_outFileProgressSelected) {\n"
            "            boolean outKey = (key == key_chat_outMediaIcon || key == key_chat_outMediaIconSelected\n"
            "                    || key == key_chat_outAudioProgress || key == key_chat_outAudioSelectedProgress\n"
            "                    || key == key_chat_outFileProgress || key == key_chat_outFileProgressSelected);\n"
            "            boolean selKey = (key == key_chat_inMediaIconSelected || key == key_chat_outMediaIconSelected\n"
            "                    || key == key_chat_inAudioSelectedProgress || key == key_chat_outAudioSelectedProgress\n"
            "                    || key == key_chat_inFileProgressSelected || key == key_chat_outFileProgressSelected);\n"
            "            int loaderKey = outKey\n"
            "                    ? (selKey ? key_chat_outLoaderSelected : key_chat_outLoader)\n"
            "                    : (selKey ? key_chat_inLoaderSelected : key_chat_inLoader);\n"
            "            int bubbleBg = outKey\n"
            "                    ? (selKey ? colgramEffectiveOutBubbleSelected(colgramCyber, provider)\n"
            "                              : colgramEffectiveOutBubble(colgramCyber, provider))\n"
            "                    : (selKey ? colgramEffectiveColor(key_chat_inBubbleSelected, colgramCyber, provider)\n"
            "                              : colgramEffectiveInBubble(colgramCyber, provider));\n"
            "            int rawLoader = colgramEffectiveColor(loaderKey, colgramCyber, provider);\n"
            "            int circleBg = org.colgram.core.ColgramThemePolicy.resolveMediaLoaderCircle(rawLoader, bubbleBg, colgramCyber, outKey);\n"
            "            return org.colgram.core.ColgramThemePolicy.resolveMediaLoaderIcon(color, circleBg);\n"
            "        }\n"
            "        // Incoming bubbles\n"
            "        if (key == key_chat_messageTextIn\n"
            "                || key == key_chat_inReplyMessageText\n"
            "                || key == key_chat_inContactNameText || key == key_chat_inAudioTitleText\n"
            "                || key == key_chat_inFileNameText || key == key_chat_inPreviewInstantText) {\n"
            "            int inBg = colgramEffectiveInBubble(colgramCyber, provider);\n"
            "            return colgramMemoPolicy(COLGRAM_OP_READABLE_1,\n"
            "                    color, inBg, 0xffffffff, 0xff14181e, 70, 0);\n"
            "        }\n"
            "        if (key == key_chat_inReplyNameText || key == key_chat_inReplyLine\n"
            "                || key == key_chat_inForwardedNameText || key == key_chat_inViaBotNameText\n"
            "                || key == key_chat_inSiteNameText) {\n"
            "            int inBg = colgramEffectiveInBubble(colgramCyber, provider);\n"
            "            return colgramMemoPolicy(COLGRAM_OP_ACCENT_1,\n"
            "                    color, inBg, 0xff8dc8ff, 0xff15528a, 45, 0);\n"
            "        }\n"
            "        if (key == key_chat_inTimeText || key == key_chat_inTimeSelectedText\n"
            "                || key == key_chat_inViews || key == key_chat_inViewsSelected\n"
            "                || key == key_chat_inAdminText || key == key_chat_inAdminSelectedText\n"
            "                || key == key_chat_inMenu || key == key_chat_inMenuSelected\n"
            "                || key == key_chat_inReplyMediaMessageText || key == key_chat_inReplyMediaMessageSelectedText\n"
            "                || key == key_chat_inAudioPerformerText || key == key_chat_inAudioPerformerSelectedText\n"
            "                || key == key_chat_inAudioDurationText || key == key_chat_inAudioDurationSelectedText\n"
            "                || key == key_chat_inFileInfoText || key == key_chat_inFileInfoSelectedText\n"
            "                || key == key_chat_inContactPhoneText || key == key_chat_inContactPhoneSelectedText\n"
            "                || key == key_chat_inVenueInfoText || key == key_chat_inVenueInfoSelectedText\n"
            "                || key == key_chat_inSentClock || key == key_chat_inSentClockSelected\n"
            "                || key == key_chat_inInstant || key == key_chat_inInstantSelected) {"
        ),
        "Theme colgramGuard separate loader circle and media icon contrast (CG34 RC-3A)",
        eol_patch_fn=eol_patch_fn,
        marker="// COLGRAM_CG34_MEDIA_LOADER_CONTRAST = 1",
    )

    # 3b. Remove outMediaIcon & outLoader from colgramIsOutSecondaryWhiteKey()
    changed |= _patch_variants(
        path,
        [
            (
                "    private static boolean colgramIsOutSecondaryWhiteKey(int key) {\n"
                "        return key == key_chat_outTimeText || key == key_chat_outTimeSelectedText\n"
                "                || key == key_chat_outViews || key == key_chat_outViewsSelected\n"
                "                || key == key_chat_outAudioDurationText || key == key_chat_outAudioDurationSelectedText\n"
                "                || key == key_chat_outMediaIcon || key == key_chat_outMediaIconSelected\n"
                "                || key == key_chat_outReplyMessageText\n"
                "                || key == key_chat_outReplyMediaMessageText || key == key_chat_outReplyMediaMessageSelectedText\n"
                "                || key == key_chat_outAudioPerformerText || key == key_chat_outAudioPerformerSelectedText\n"
                "                || key == key_chat_outFileInfoText || key == key_chat_outFileInfoSelectedText\n"
                "                || key == key_chat_outContactPhoneText || key == key_chat_outContactPhoneSelectedText\n"
                "                || key == key_chat_outVenueInfoText || key == key_chat_outVenueInfoSelectedText\n"
                "                || key == key_chat_outViaBotNameText || key == key_chat_outSiteNameText\n"
                "                || key == key_chat_outPreviewInstantText\n"
                "                || key == key_chat_outInstant || key == key_chat_outInstantSelected\n"
                "                || key == key_chat_outLoader || key == key_chat_outLoaderSelected\n"
                "                || key == key_chat_outAdminText || key == key_chat_outAdminSelectedText;\n"
                "    }"
            ),
        ],
        (
            "    // COLGRAM_CG34_OUT_SECONDARY_SPLIT = 1\n"
            "    private static boolean colgramIsOutSecondaryWhiteKey(int key) {\n"
            "        return key == key_chat_outTimeText || key == key_chat_outTimeSelectedText\n"
            "                || key == key_chat_outViews || key == key_chat_outViewsSelected\n"
            "                || key == key_chat_outAudioDurationText || key == key_chat_outAudioDurationSelectedText\n"
            "                || key == key_chat_outReplyMessageText\n"
            "                || key == key_chat_outReplyMediaMessageText || key == key_chat_outReplyMediaMessageSelectedText\n"
            "                || key == key_chat_outAudioPerformerText || key == key_chat_outAudioPerformerSelectedText\n"
            "                || key == key_chat_outFileInfoText || key == key_chat_outFileInfoSelectedText\n"
            "                || key == key_chat_outContactPhoneText || key == key_chat_outContactPhoneSelectedText\n"
            "                || key == key_chat_outVenueInfoText || key == key_chat_outVenueInfoSelectedText\n"
            "                || key == key_chat_outViaBotNameText || key == key_chat_outSiteNameText\n"
            "                || key == key_chat_outPreviewInstantText\n"
            "                || key == key_chat_outInstant || key == key_chat_outInstantSelected\n"
            "                || key == key_chat_outAdminText || key == key_chat_outAdminSelectedText;\n"
            "    }"
        ),
        "Theme decouple outLoader and outMediaIcon from colgramIsOutSecondaryWhiteKey (CG34 RC-3A)",
        eol_patch_fn=eol_patch_fn,
        marker="// COLGRAM_CG34_OUT_SECONDARY_SPLIT = 1",
    )

    # 3c. Explicit contrasting Cyber overrides for incoming & outgoing loaders vs icons
    changed |= _patch_variants(
        path,
        [
            (
                "        if (colgramIsOutSecondaryWhiteKey(key)) {\n"
                "            return 0xe6ffffff;\n"
                "        }\n"
                "        if (key == key_chats_message || key == key_chats_messageArchived\n"
                "                || key == key_chats_message_threeLines || key == key_chats_attachMessage\n"
                "                || key == key_chats_date || key == key_chats_date_bold || key == key_chats_pinnedIcon\n"
                "                || key == key_chats_muteIcon || key == key_chats_sentClock || key == key_chats_menuItemIcon\n"
                "                || key == key_chats_menuPhone || key == key_chats_mentionIcon\n"
                "                || key == key_chat_messagePanelIcons || key == key_chat_replyPanelIcons\n"
                "                || key == key_chat_replyPanelClose || key == key_chat_searchPanelIcons\n"
                "                || key == key_chat_topPanelMessage || key == key_chat_topPanelClose\n"
                "                || key == key_chat_inTimeText || key == key_chat_inTimeSelectedText\n"
                "                || key == key_chat_inViews || key == key_chat_inViewsSelected\n"
                "                || key == key_chat_inAdminText || key == key_chat_inAdminSelectedText\n"
                "                || key == key_chat_inMenu || key == key_chat_inMenuSelected\n"
                "                || key == key_chat_inSentClock || key == key_chat_inSentClockSelected\n"
                "                || key == key_chat_inReplyMediaMessageText || key == key_chat_inReplyMediaMessageSelectedText\n"
                "                || key == key_chat_inAudioPerformerText || key == key_chat_inAudioPerformerSelectedText\n"
                "                || key == key_chat_inAudioDurationText || key == key_chat_inAudioDurationSelectedText\n"
                "                || key == key_chat_inFileInfoText || key == key_chat_inFileInfoSelectedText\n"
                "                || key == key_chat_inContactPhoneText || key == key_chat_inContactPhoneSelectedText\n"
                "                || key == key_chat_inVenueInfoText || key == key_chat_inVenueInfoSelectedText\n"
                "                || key == key_chat_inMediaIcon || key == key_chat_inMediaIconSelected\n"
                "                || key == key_chat_inLoader || key == key_chat_inLoaderSelected"
            ),
        ],
        (
            "        if (colgramIsOutSecondaryWhiteKey(key)) {\n"
            "            return 0xe6ffffff;\n"
            "        }\n"
            "        // COLGRAM_CG34_CYBER_LOADER_CONTRAST = 1\n"
            "        if (key == key_chat_inLoader || key == key_chat_inLoaderSelected) {\n"
            "            return 0xffd92638;\n"
            "        }\n"
            "        if (key == key_chat_inMediaIcon || key == key_chat_inMediaIconSelected\n"
            "                || key == key_chat_inAudioProgress || key == key_chat_inAudioSelectedProgress\n"
            "                || key == key_chat_inFileProgress || key == key_chat_inFileProgressSelected) {\n"
            "            return 0xffffffff;\n"
            "        }\n"
            "        if (key == key_chat_outLoader || key == key_chat_outLoaderSelected) {\n"
            "            return 0xffffffff;\n"
            "        }\n"
            "        if (key == key_chat_outMediaIcon || key == key_chat_outMediaIconSelected\n"
            "                || key == key_chat_outAudioProgress || key == key_chat_outAudioSelectedProgress\n"
            "                || key == key_chat_outFileProgress || key == key_chat_outFileProgressSelected) {\n"
            "            return 0xff101418;\n"
            "        }\n"
            "        if (key == key_chats_message || key == key_chats_messageArchived\n"
            "                || key == key_chats_message_threeLines || key == key_chats_attachMessage\n"
            "                || key == key_chats_date || key == key_chats_date_bold || key == key_chats_pinnedIcon\n"
            "                || key == key_chats_muteIcon || key == key_chats_sentClock || key == key_chats_menuItemIcon\n"
            "                || key == key_chats_menuPhone || key == key_chats_mentionIcon\n"
            "                || key == key_chat_messagePanelIcons || key == key_chat_replyPanelIcons\n"
            "                || key == key_chat_replyPanelClose || key == key_chat_searchPanelIcons\n"
            "                || key == key_chat_topPanelMessage || key == key_chat_topPanelClose\n"
            "                || key == key_chat_inTimeText || key == key_chat_inTimeSelectedText\n"
            "                || key == key_chat_inViews || key == key_chat_inViewsSelected\n"
            "                || key == key_chat_inAdminText || key == key_chat_inAdminSelectedText\n"
            "                || key == key_chat_inMenu || key == key_chat_inMenuSelected\n"
            "                || key == key_chat_inSentClock || key == key_chat_inSentClockSelected\n"
            "                || key == key_chat_inReplyMediaMessageText || key == key_chat_inReplyMediaMessageSelectedText\n"
            "                || key == key_chat_inAudioPerformerText || key == key_chat_inAudioPerformerSelectedText\n"
            "                || key == key_chat_inAudioDurationText || key == key_chat_inAudioDurationSelectedText\n"
            "                || key == key_chat_inFileInfoText || key == key_chat_inFileInfoSelectedText\n"
            "                || key == key_chat_inContactPhoneText || key == key_chat_inContactPhoneSelectedText\n"
            "                || key == key_chat_inVenueInfoText || key == key_chat_inVenueInfoSelectedText"
        ),
        "Theme Cyber override distinct loader circle and media icon colors (CG34 RC-3A)",
        eol_patch_fn=eol_patch_fn,
        marker="// COLGRAM_CG34_CYBER_LOADER_CONTRAST = 1",
    )

    return changed


def _patch_chat_message_cell(repo_path: str, eol_patch_fn=None) -> bool:
    path = os.path.join(
        repo_path,
        "TMessagesProj",
        "src",
        "main",
        "java",
        "org",
        "telegram",
        "ui",
        "Cells",
        "ChatMessageCell.java",
    )
    if not os.path.isfile(path):
        return False

    changed = False

    # 4a. linkPreview media/video radialProgress colors
    changed |= _patch_variants(
        path,
        [
            (
                "                    } else if (linkLine != null && hasLinkPreview) {\n"
                "                        radialProgress.setColors(linkLine.getColor(), linkLine.getColor(), Theme.blendOver(0xffffffff, Theme.multAlpha(linkLine.getColor(), .01f)), Theme.blendOver(0xffffffff, Theme.multAlpha(linkLine.getColor(), .05f)));\n"
                "                        radialProgress.setProgressColor(Theme.blendOver(0xffffffff, Theme.multAlpha(linkLine.getColor(), .01f)));\n"
                "                        videoRadialProgress.setColors(linkLine.getColor(), linkLine.getColor(), Theme.blendOver(0xffffffff, Theme.multAlpha(linkLine.getColor(), .01f)), Theme.blendOver(0xffffffff, Theme.multAlpha(linkLine.getColor(), .05f)));\n"
                "                        videoRadialProgress.setProgressColor(Theme.blendOver(0xffffffff, Theme.multAlpha(linkLine.getColor(), .01f)));"
            ),
        ],
        (
            "                    } else if (linkLine != null && hasLinkPreview) {\n"
            "                        // COLGRAM_CG34_LINK_RADIAL_CONTRAST_1 = 1\n"
            "                        int colgramLinkCircle = linkLine.getColor();\n"
            "                        int colgramLinkIcon = org.colgram.core.ColgramThemePolicy.resolveMediaLoaderIcon(0xffffffff, colgramLinkCircle);\n"
            "                        radialProgress.setColors(colgramLinkCircle, colgramLinkCircle, colgramLinkIcon, colgramLinkIcon);\n"
            "                        radialProgress.setProgressColor(colgramLinkIcon);\n"
            "                        videoRadialProgress.setColors(colgramLinkCircle, colgramLinkCircle, colgramLinkIcon, colgramLinkIcon);\n"
            "                        videoRadialProgress.setProgressColor(colgramLinkIcon);"
        ),
        "ChatMessageCell linkPreview radialProgress icon contrast (CG34 RC-3B)",
        eol_patch_fn=eol_patch_fn,
        marker="// COLGRAM_CG34_LINK_RADIAL_CONTRAST_1 = 1",
    )

    # 4b. Audio/Music getIconForCurrentState linkLine branch
    changed |= _patch_variants(
        path,
        [
            (
                "        } else if (documentAttachType == DOCUMENT_ATTACH_TYPE_AUDIO || documentAttachType == DOCUMENT_ATTACH_TYPE_MUSIC) {\n"
                "            if (currentMessageObject.isOutOwner()) {\n"
                "                radialProgress.setColorKeys(Theme.key_chat_outLoader, Theme.key_chat_outLoaderSelected, Theme.key_chat_outMediaIcon, Theme.key_chat_outMediaIconSelected);\n"
                "            } else if (linkLine != null && hasLinkPreview) {\n"
                "                radialProgress.setColors(linkLine.getColor(), linkLine.getColor(), Theme.blendOver(0xffffffff, Theme.multAlpha(linkLine.getColor(), .01f)), Theme.blendOver(0xffffffff, Theme.multAlpha(linkLine.getColor(), .05f)));"
            ),
        ],
        (
            "        } else if (documentAttachType == DOCUMENT_ATTACH_TYPE_AUDIO || documentAttachType == DOCUMENT_ATTACH_TYPE_MUSIC) {\n"
            "            if (currentMessageObject.isOutOwner()) {\n"
            "                radialProgress.setColorKeys(Theme.key_chat_outLoader, Theme.key_chat_outLoaderSelected, Theme.key_chat_outMediaIcon, Theme.key_chat_outMediaIconSelected);\n"
            "            } else if (linkLine != null && hasLinkPreview) {\n"
            "                // COLGRAM_CG34_LINK_RADIAL_CONTRAST_2 = 1\n"
            "                int colgramLinkCircle = linkLine.getColor();\n"
            "                int colgramLinkIcon = org.colgram.core.ColgramThemePolicy.resolveMediaLoaderIcon(0xffffffff, colgramLinkCircle);\n"
            "                radialProgress.setColors(colgramLinkCircle, colgramLinkCircle, colgramLinkIcon, colgramLinkIcon);"
        ),
        "ChatMessageCell audio/music linkLine radialProgress icon contrast (CG34 RC-3B)",
        eol_patch_fn=eol_patch_fn,
        marker="// COLGRAM_CG34_LINK_RADIAL_CONTRAST_2 = 1",
    )

    # 4c. Document getIconForCurrentState linkLine branch
    changed |= _patch_variants(
        path,
        [
            (
                "            if (documentAttachType == DOCUMENT_ATTACH_TYPE_DOCUMENT && !drawPhotoImage) {\n"
                "                if (currentMessageObject.isOutOwner()) {\n"
                "                    radialProgress.setColorKeys(Theme.key_chat_outLoader, Theme.key_chat_outLoaderSelected, Theme.key_chat_outMediaIcon, Theme.key_chat_outMediaIconSelected);\n"
                "                } else if (linkLine != null && hasLinkPreview) {\n"
                "                    radialProgress.setColors(linkLine.getColor(), linkLine.getColor(), Theme.blendOver(0xffffffff, Theme.multAlpha(linkLine.getColor(), .01f)), Theme.blendOver(0xffffffff, Theme.multAlpha(linkLine.getColor(), .05f)));"
            ),
        ],
        (
            "            if (documentAttachType == DOCUMENT_ATTACH_TYPE_DOCUMENT && !drawPhotoImage) {\n"
            "                if (currentMessageObject.isOutOwner()) {\n"
            "                    radialProgress.setColorKeys(Theme.key_chat_outLoader, Theme.key_chat_outLoaderSelected, Theme.key_chat_outMediaIcon, Theme.key_chat_outMediaIconSelected);\n"
            "                } else if (linkLine != null && hasLinkPreview) {\n"
            "                    // COLGRAM_CG34_LINK_RADIAL_CONTRAST_3 = 1\n"
            "                    int colgramLinkCircle = linkLine.getColor();\n"
            "                    int colgramLinkIcon = org.colgram.core.ColgramThemePolicy.resolveMediaLoaderIcon(0xffffffff, colgramLinkCircle);\n"
            "                    radialProgress.setColors(colgramLinkCircle, colgramLinkCircle, colgramLinkIcon, colgramLinkIcon);"
        ),
        "ChatMessageCell document linkLine radialProgress icon contrast (CG34 RC-3B)",
        eol_patch_fn=eol_patch_fn,
        marker="// COLGRAM_CG34_LINK_RADIAL_CONTRAST_3 = 1",
    )

    return changed


def _patch_static_color_cache_providers(repo_path: str, eol_patch_fn=None) -> bool:
    changed = False

    # 5a. DarkThemeResourceProvider -> static SparseIntArray populated in ctor
    dark_path = os.path.join(
        repo_path,
        "TMessagesProj",
        "src",
        "main",
        "java",
        "org",
        "telegram",
        "ui",
        "Stories",
        "DarkThemeResourceProvider.java",
    )
    changed |= _patch_variants(
        dark_path,
        [
            "    @Override\n    public int getColor(int key) {",
        ],
        (
            "    // COLGRAM_CG34_STATIC_COLOR_CACHE = 1\n"
            "    @Override\n"
            "    public boolean colgramSupportsStaticColorCache() {\n"
            "        return true;\n"
            "    }\n"
            "\n"
            "    @Override\n"
            "    public int getColor(int key) {"
        ),
        "DarkThemeResourceProvider opt into static Theme color cache (CG34 RC-4A)",
        eol_patch_fn=eol_patch_fn,
        marker="// COLGRAM_CG34_STATIC_COLOR_CACHE = 1",
    )

    # 5b. WrappedResourceProvider -> delegate static cache capability safely
    wrap_path = os.path.join(
        repo_path,
        "TMessagesProj",
        "src",
        "main",
        "java",
        "org",
        "telegram",
        "ui",
        "WrappedResourceProvider.java",
    )
    changed |= _patch_variants(
        wrap_path,
        [
            "    @Override\n    public int getColor(int key) {",
        ],
        (
            "    // COLGRAM_CG34_STATIC_COLOR_CACHE = 1\n"
            "    @Override\n"
            "    public boolean colgramSupportsStaticColorCache() {\n"
            "        return resourcesProvider == null\n"
            "                || resourcesProvider.colgramSupportsStaticColorCache()\n"
            "                || resourcesProvider.colgramDelegatesToGlobalTheme();\n"
            "    }\n"
            "\n"
            "    @Override\n"
            "    public int getColor(int key) {"
        ),
        "WrappedResourceProvider propagate static Theme color cache (CG34 RC-4A)",
        eol_patch_fn=eol_patch_fn,
        marker="// COLGRAM_CG34_STATIC_COLOR_CACHE = 1",
    )

    # 5c. ChatActivity.ThemeDelegate -> expose static cache when not animating colors
    chat_path = os.path.join(
        repo_path,
        "TMessagesProj",
        "src",
        "main",
        "java",
        "org",
        "telegram",
        "ui",
        "ChatActivity.java",
    )
    _chat_td_norm, _ = _read_norm(chat_path)
    if (
        "        @Override\n"
        "        public boolean colgramReturnsGuardedColor() {\n"
        "            return true;\n"
        "        }"
    ) in _chat_td_norm:
        changed |= _patch_variants(
            chat_path,
            [
                (
                    "        @Override\n"
                    "        public boolean colgramReturnsGuardedColor() {\n"
                    "            return true;\n"
                    "        }"
                ),
            ],
            (
                "        @Override\n"
                "        public boolean colgramReturnsGuardedColor() {\n"
                "            return true;\n"
                "        }\n"
                "\n"
                "        // COLGRAM_CG34_STATIC_COLOR_CACHE = 1\n"
                "        @Override\n"
                "        public boolean colgramSupportsStaticColorCache() {\n"
                "            return animatingColors == null;\n"
                "        }"
            ),
            "ChatActivity.ThemeDelegate opt into static Theme color cache when idle (CG34 RC-4A)",
            eol_patch_fn=eol_patch_fn,
            marker="// COLGRAM_CG34_STATIC_COLOR_CACHE = 1",
        )
    else:
        changed |= _patch_variants(
            chat_path,
            [
                (
                    "        @Override\n"
                    "        public int getColor(int key) {\n"
                    "            if (animatingColors != null) {"
                ),
            ],
            (
                "        // COLGRAM_CG34_STATIC_COLOR_CACHE = 1\n"
                "        @Override\n"
                "        public boolean colgramSupportsStaticColorCache() {\n"
                "            return animatingColors == null;\n"
                "        }\n"
                "\n"
                "        @Override\n"
                "        public int getColor(int key) {\n"
                "            if (animatingColors != null) {"
            ),
            "ChatActivity.ThemeDelegate opt into static Theme color cache when idle (CG34 RC-4A)",
            eol_patch_fn=eol_patch_fn,
            marker="// COLGRAM_CG34_STATIC_COLOR_CACHE = 1",
        )

    return changed


def apply(repo_path: str, eol_patch_fn=None, patch_file_eol=None) -> bool:
    """Apply all CG34 network, System-DPI UI, audio contrast, and Theme cache patches."""
    fn = eol_patch_fn if eol_patch_fn is not None else patch_file_eol
    changed = False
    changed |= _patch_file_load_operation(repo_path, fn)
    changed |= _patch_proxy_list_activity(repo_path, fn)
    changed |= _patch_theme(repo_path, fn)
    changed |= _patch_chat_message_cell(repo_path, fn)
    changed |= _patch_static_color_cache_providers(repo_path, fn)
    return changed


apply_cg34_net_theme_patches = apply
