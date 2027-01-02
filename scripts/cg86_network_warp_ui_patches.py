# -*- coding: utf-8 -*-
"""CG86: Hotspot wakeup, ProxyListActivity UI polish, and System-DPI copy updates.

Strictly 2-pass idempotent, EOL-preserving, pure-LF patch module applied after CG85.
Does NOT modify Telegram-Src directly when imported; exposes:
    apply(repo_path: str, eol_patch_fn=None) -> int
"""
from __future__ import annotations

import os
from typing import Callable, Optional, Sequence, Tuple


def _read_norm(path: str) -> Tuple[str, str]:
    with open(path, "r", encoding="utf-8", errors="ignore", newline="") as fh:
        raw = fh.read()
    eol = "\r\n" if "\r\n" in raw else "\n"
    return raw.replace("\r\n", "\n"), eol


def _write_norm(path: str, norm: str, eol: str) -> bool:
    with open(path, "w", encoding="utf-8", newline="") as fh:
        fh.write(norm.replace("\n", eol))
    return True


def _patch_once(
    path: str,
    targets: Sequence[str],
    replacement: str,
    label: str,
    marker: str = "",
    eol_patch_fn: Optional[Callable[[str, str, str, str], bool]] = None,
) -> bool:
    if not os.path.isfile(path):
        if eol_patch_fn is not None:
            return bool(eol_patch_fn(path, targets[0], replacement, label))
        raise FileNotFoundError(f"CG86 missing file for {label}: {path}")
    norm, eol = _read_norm(path)
    repl_n = replacement.replace("\r\n", "\n")
    marker_n = marker.replace("\r\n", "\n") if marker else ""
    if (marker_n and marker_n in norm) or (repl_n and repl_n in norm):
        return False
    try:
        import tlgen_migrate as _tlm
    except ImportError:
        from scripts import tlgen_migrate as _tlm
    if _tlm.is_replacement_present(norm, repl_n):
        return False
    for tgt in targets:
        tgt_n = tgt.replace("\r\n", "\n")
        matched = _tlm.find_matching_anchor(norm, tgt_n, repl_n)
        if matched is not None:
            m_old, m_new = matched
            if eol_patch_fn is not None:
                return bool(eol_patch_fn(path, m_old, m_new, label))
            return _write_norm(path, norm.replace(m_old, m_new, 1), eol)
    if eol_patch_fn is not None:
        return bool(eol_patch_fn(path, targets[0].replace("\r\n", "\n"), repl_n, label))
    raise RuntimeError(f"CG86 missing anchor for {label} in {path}")


def _patch_proxy_list_activity(ui_dir: str, eol_patch_fn) -> int:
    path = os.path.join(ui_dir, "ProxyListActivity.java")
    changed = 0

    # 1a. Prevent list text bleeding behind ActionBar ("Настройки подключения"):
    # clip RecyclerListView to padding and give simpleActionBar a solid opaque backdrop.
    changed += int(_patch_once(
        path,
        [
            "        simpleActionBar.setTitle(ColgramSubscriptionControls.label(\"Настройки подключения\", \"Connection Settings\"));",
        ],
        "        simpleActionBar.setTitle(ColgramSubscriptionControls.label(\"Настройки подключения\", \"Connection Settings\"));\n"
        "        // COLGRAM_CG86_ACTIONBAR_OPAQUE = 1\n"
        "        simpleActionBar.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundGray));",
        "ProxyListActivity.java opaque ActionBar backdrop (CG86)",
        marker="COLGRAM_CG86_ACTIONBAR_OPAQUE",
        eol_patch_fn=eol_patch_fn,
    ))

    changed += int(_patch_once(
        path,
        [
            "        listView.setVerticalScrollBarEnabled(false);\n"
            "        listView.setLayoutManager(layoutManager = new LinearLayoutManager(context, LinearLayoutManager.VERTICAL, false));",
        ],
        "        listView.setVerticalScrollBarEnabled(false);\n"
        "        // COLGRAM_CG86_LIST_CLIP = 1\n"
        "        listView.setClipToPadding(true);\n"
        "        listView.setLayoutManager(layoutManager = new LinearLayoutManager(context, LinearLayoutManager.VERTICAL, false));",
        "ProxyListActivity.java clip listView to padding (CG86)",
        marker="COLGRAM_CG86_LIST_CLIP",
        eol_patch_fn=eol_patch_fn,
    ))

    # 1b. Concise 1-line summary for colgramBackgroundProxyRow; detailed counters remain in Details sheet.
    changed += int(_patch_once(
        path,
        [
            "    private void colgramRefreshBoundRow(int position) {",
        ],
        "    private String colgramBackgroundProxySummary() {\n"
        "        // COLGRAM_CG86_BG_SUMMARY = 1\n"
        "        int found = org.colgram.core.ColgramProxyManager.getSelectableProxies().size();\n"
        "        return ColgramSubscriptionControls.label(\n"
        "                \"Фоновый подбор: найдено \" + found + \" · Подробнее\",\n"
        "                \"Background scan: found \" + found + \" · Details\");\n"
        "    }\n\n"
        "    private void colgramRefreshBoundRow(int position) {",
        "ProxyListActivity.java add colgramBackgroundProxySummary helper (CG86)",
        marker="COLGRAM_CG86_BG_SUMMARY",
        eol_patch_fn=eol_patch_fn,
    ))

    changed += int(_patch_once(
        path,
        [
            "                listAdapter.onBindViewHolder(holder, position);\n"
            "                holder.itemView.requestLayout();\n"
            "                return;",
        ],
        "                // COLGRAM_CG86_BG_ROW_INPLACE = 1\n"
        "                if (colgramBackgroundProxyRow == position && holder.itemView instanceof TextInfoPrivacyCell) {\n"
        "                    ((TextInfoPrivacyCell) holder.itemView).setText(colgramBackgroundProxySummary());\n"
        "                    holder.itemView.requestLayout();\n"
        "                    return;\n"
        "                }\n"
        "                listAdapter.notifyItemChanged(position);\n"
        "                return;",
        "ProxyListActivity.java update bound rows cleanly without raw onBindViewHolder overlap (CG86)",
        marker="COLGRAM_CG86_BG_ROW_INPLACE",
        eol_patch_fn=eol_patch_fn,
    ))

    changed += int(_patch_once(
        path,
        [
            "                    } else if (position == colgramBackgroundProxyRow) {\n"
            "                        cell.setText(org.colgram.core.ColgramProxyManager.getBackgroundProxyStatus() + \" · \"\n"
            "                                + ColgramSubscriptionControls.label(\"Подробнее\", \"Details\"));",
        ],
        "                    } else if (position == colgramBackgroundProxyRow) {\n"
        "                        // COLGRAM_CG86_BG_BIND = 1\n"
        "                        cell.setText(colgramBackgroundProxySummary());",
        "ProxyListActivity.java bind concise 1-line colgramBackgroundProxyRow (CG86)",
        marker="COLGRAM_CG86_BG_BIND",
        eol_patch_fn=eol_patch_fn,
    ))

    # 1c. System-DPI description mentions automatic built-in WARP MASQUE fallback for L3-blocked apps.
    changed += int(_patch_once(
        path,
        [
            "        return \"YouTube, Discord, браузеры и звонки · без внешнего VPN · для L3-блокировок (например, AnyDesk) доступен WARP\";",
        ],
        "        // COLGRAM_CG86_SYSDPI_COPY = 1\n"
        "        return \"YouTube, Discord, браузеры и звонки · для L3-блокировок (например, AnyDesk) работает встроенный авто-переход на WARP MASQUE\";",
        "ProxyListActivity.java update System-DPI WARP MASQUE fallback copy (CG86)",
        marker="COLGRAM_CG86_SYSDPI_COPY",
        eol_patch_fn=eol_patch_fn,
    ))

    return changed


def _patch_application_loader(msg_dir: str, eol_patch_fn) -> int:
    path = os.path.join(msg_dir, "ApplicationLoader.java")
    changed = 0

    # Ensure unvalidated RU hotspots can wake tgnet when active internet or MASQUE is up,
    # preserving all existing bypass_bg_patches markers (colgram-cg42-suppress-validated-flap, etc.).
    changed += int(_patch_once(
        path,
        [
            "                                    // colgram-cg42-suppress-validated-flap\n"
            "                                    if (!vpnChanged\n"
            "                                            && handle == colgramLastNetHandle\n"
            "                                            && mask == colgramLastNetMask) {\n"
            "                                        colgramLastNetValidated = validated;\n"
            "                                        if (!validatedRecovered || !colgramAnyActivatedAccountRawDisconnected()) {\n"
            "                                            return;\n"
            "                                        }\n"
            "                                    }",
        ],
        "                                    // colgram-cg42-suppress-validated-flap\n"
        "                                    // colgram-cg86-unvalidated-hotspot-wake\n"
        "                                    if (!vpnChanged\n"
        "                                            && handle == colgramLastNetHandle\n"
        "                                            && mask == colgramLastNetMask) {\n"
        "                                        colgramLastNetValidated = validated;\n"
        "                                        boolean colgramUnvalHotspotReady = !validated\n"
        "                                                && networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)\n"
        "                                                && !networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)\n"
        "                                                && org.colgram.core.net.MasqueH2Engine.isConnected();\n"
        "                                        if ((!validatedRecovered && !colgramUnvalHotspotReady)\n"
        "                                                || !colgramAnyActivatedAccountRawDisconnected()) {\n"
        "                                            return;\n"
        "                                        }\n"
        "                                    }",
        "ApplicationLoader.java wake tgnet on unvalidated RU hotspot with live MASQUE (CG86)",
        marker="colgram-cg86-unvalidated-hotspot-wake",
        eol_patch_fn=eol_patch_fn,
    ))

    changed += int(_patch_once(
        path,
        [
            "            NetworkInfo netInfo = connectivityManager.getActiveNetworkInfo();\n"
            "            if (netInfo != null && (netInfo.isConnectedOrConnecting() || netInfo.isAvailable())) {",
        ],
        "            // colgram-cg86-unvalidated-hotspot-online\n"
        "            try {\n"
        "                if (org.colgram.core.net.MasqueH2Engine.isConnected()) {\n"
        "                    return true;\n"
        "                }\n"
        "            } catch (Throwable ignored) {}\n"
        "            NetworkInfo netInfo = connectivityManager.getActiveNetworkInfo();\n"
        "            if (netInfo != null && (netInfo.isConnectedOrConnecting() || netInfo.isAvailable())) {",
        "ApplicationLoader.java report online when MasqueH2Engine is connected on unvalidated hotspot (CG86)",
        marker="colgram-cg86-unvalidated-hotspot-online",
        eol_patch_fn=eol_patch_fn,
    ))

    return changed


def apply(repo_path: str, eol_patch_fn=None) -> int:
    """Apply all CG86 UI/hotspot Telegram-Src patches cleanly and idempotently."""
    ui_dir = os.path.join(repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "ui")
    msg_dir = os.path.join(repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger")
    total = 0
    total += _patch_proxy_list_activity(ui_dir, eol_patch_fn)
    total += _patch_application_loader(msg_dir, eol_patch_fn)
    return total
