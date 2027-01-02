#!/usr/bin/env python3
"""
tg_feature_unlocker.py — Automated Telegram feature-gate scanner, classifier, and safe auto-unlocker.

Scans an upstream DrKLO/Telegram source tree (or local Telegram-Src) without requiring a Java toolchain,
keys discovered gates by stable (rel_path, symbol_or_key, gate_kind) IDs rather than line numbers,
diffs against config/tg_feature_gates.json, enforces a strict hard-exclusion denylist, and applies
only manifest-approved EOL-preserving idempotent auto-unlock rules.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import sys
from pathlib import Path
from typing import Any, Callable, Dict, Iterable, List, Optional, Sequence, Set, Tuple

DEFAULT_MANIFEST_REL = os.path.join("config", "tg_feature_gates.json")
UNLOCK_MARKER_RE = re.compile(r"colgram-unlock:\s*([A-Za-z0-9_.-]+)")

# Hardcoded safety floor so even a modified/partial manifest can never unlock forbidden components.
HARD_DENY_FILE_PATTERNS: Tuple[str, ...] = (
    "messenger/UserConfig.java",
    "tgnet/ConnectionsManager.java",
    "tgnet/ConnectionsManager.cpp",
    "tgnet/ConnectionsManager.h",
    "messenger/BillingController.java",
    "messenger/FileLoader.java",
    "messenger/FileUploadOperation.java",
    "ui/Stars/StarsController.java",
    "ui/Stars/StarsIntroActivity.java",
    "ui/PaymentFormActivity.java",
    "ui/LoginActivity.java",
    "ui/TwoStepVerification",
    "ui/PasscodeActivity.java",
    "ui/PrivacyControlActivity.java",
    "ui/Business/QuickRepliesController.java",
    "ui/Components/ChatAttachAlertQuickRepliesLayout.java",
)

HARD_DENY_SYMBOL_PATTERNS: Tuple[str, ...] = (
    r"\bUserConfig\.isPremium\b",
    r"\bUserConfig\.hasPremiumOnAccounts\b",
    r"\bConnectionsManager\b",
    r"\bstars_purchase_blocked\b",
    r"\bpremium_purchase_blocked\b",
    r"\bstars_spend_",
    r"\bcontact_require_premium\b",
    r"\bisUserContactBlocked\b",
    r"\binvalidatePremiumBlocked\b",
    r"\bcheckPremiumFloodWait\b",
    r"\bfreeze_[a-z0-9_]*",
    r"\bverify_age_[a-z0-9_]*",
    r"\bneed_age_video_verification\b",
    r"\bignore_restriction_reasons\b",
    r"\bMAX_ACCOUNT_COUNT\b",
    r"\bTL_account_setPrivacy\b",
    r"\bTL_account_setGlobalPrivacySettings\b",
    r"\ballow_paid_stars\b",
    r"\bTL_messages_sendPaidReaction\b",
    r"\bPaymentForm\b",
    r"\bBillingController\b",
    r"\bStarsController\b",
)

HARD_DENY_PATCH_TEXT_PATTERNS: Tuple[str, ...] = (
    r"\bpublic\s+(?:static\s+)?boolean\s+(?:isPremium|hasPremiumOnAccounts)\s*\(",
    r"\bMAX_ACCOUNT_COUNT\s*=",
    r"\bcontact_require_premium\b",
    r"\bcheckPremiumFloodWait\b",
    r"\binvalidatePremiumBlocked\b",
    r"\bisUserContactBlocked\b",
    r"\bstars_purchase_blocked\b",
    r"\bpremium_purchase_blocked\b",
    r"\bignore_restriction_reasons\b",
    r"\bfreeze_[a-z0-9_]+",
    r"\bverify_age_[a-z0-9_]+",
    r"\bneed_age_video_verification\b",
    r"\bTL_account_setPrivacy\b",
    r"\bTL_account_setGlobalPrivacySettings\b",
    r"\bTL_messages_sendPaidReaction\b",
)

COLGRAM_FILE_SKIP_RE = re.compile(r"(?:^|/)(?:Colgram|Koliti)[^/]*\.java$")
JAVA_METHOD_DECL_RE = re.compile(
    r"(?:^|[\s;{}])(?:(?:public|protected|private)\s+)?"
    r"(?:(?:static|final|synchronized|abstract|native|default)\s+)*"
    r"(?:<[^>{};]+>\s+)?([\w.$<>\[\]]+)\s+([A-Za-z_]\w*)\s*\("
)
JAVA_CLASS_DECL_RE = re.compile(r"\b(?:class|interface|enum)\s+([A-Za-z_]\w*)\b")
JAVA_FIELD_NAME_RE = re.compile(r"\b(?:public|protected|private)\s+(?:(?:static|final)\s+)*[\w.<>\[\]]+\s+([A-Za-z_]\w*)\s*=")

IS_PREMIUM_RE = re.compile(r"\b(?:isPremium|isPremiumUser|hasPremiumOnAccounts)\s*\(\s*\)")
APP_CONFIG_CASE_RE = re.compile(r'\bcase\s+"([A-Za-z0-9_.-]+)"\s*:')
APP_GLOBAL_OF_RE = re.compile(
    r'\b([A-Za-z_]\w*)\s*=\s*of(Boolean|Int|Long|Double|String|Time)\s*\(\s*"([A-Za-z0-9_.-]+)"\s*,\s*([^;]+?)\s*\)\s*;'
)
# Telegram 13.4.x+ AppGlobalConfig switched from ofX(...) to ConfigX.builder().name("...").build(...)
APP_GLOBAL_BUILDER_RE = re.compile(
    r'\b([A-Za-z_]\w*)\s*=\s*Config(Boolean|Int|Long|Double|String|Time)\.builder\(\)'
    r'[^;]*?\.name\(\s*"([A-Za-z0-9_.-]+)"\s*\)([^;]*?);'
)
APP_GLOBAL_DEFAULT_VALUE_RE = re.compile(r"\.defaultValue\(\s*([^)]+?)\s*\)")
FEATURE_KEY_HINT_RE = re.compile(
    r"(?:enabled|available|allowed|disabled|blocked|hide|display|posting|tab|feed|news|post|"
    r"search|limit|premium|promo|upsell|beta|experimental|passkey|edited|rich|recommend|similar)",
    re.IGNORECASE,
)
DEBUG_GATE_RE = re.compile(
    r"\b(?:BuildVars\.DEBUG_(?:VERSION|PRIVATE_VERSION)|BuildConfig\.DEBUG_(?:VERSION|PRIVATE_VERSION))\b"
)
DEBUG_DIAGNOSTIC_RE = re.compile(
    r"\b(?:FileLog|Log\.[a-z]+|LOGS_ENABLED|printStackTrace|System\.out|System\.err|assert|dump|fps|showLogs)\b",
    re.IGNORECASE,
)
TL_HIDDEN_CLASS_RE = re.compile(
    r"\bpublic\s+static\s+class\s+(TL_[A-Za-z0-9_]*(?:_|(?<=[a-z0-9]))(?:[Ss]earch|[Ff]eed|[Nn]ews|[Pp]osts|[Rr]ecommend|[Tt]ab(?=[A-Z0-9_]|$))[A-Za-z0-9_]*)\b"
)
TAB_CONST_RE = re.compile(
    r"\bpublic\s+static\s+final\s+int\s+((?:TAB|POSITION)_[A-Z0-9_]+|[A-Z0-9_]+_(?:TYPE|TAB))\s*=\s*(-?\d+)\s*;"
)
UPSELL_RE = re.compile(
    r'\bnew\s+(PremiumPreviewFragment|PremiumFeatureBottomSheet)\s*\(|pendingSuggestions\.contains\(\s*"(PREMIUM_[A-Z0-9_]+)"'
)
SIGNAL_PATTERNS: Tuple[Tuple[str, re.Pattern[str]], ...] = (
    ("PremiumFeatureBottomSheet", re.compile(r"\bPremiumFeatureBottomSheet\b")),
    ("PremiumPreviewFragment", re.compile(r"\bPremiumPreviewFragment\b")),
    ("LimitReachedBottomSheet", re.compile(r"\bLimitReachedBottomSheet\b")),
    ("permission_locked", re.compile(r"\bpermission_locked\b")),
    ("mini_switch_lock", re.compile(r"\bmini_switch_lock\b")),
    ("msg_gallery_locked", re.compile(r"\bmsg_gallery_locked\d*\b")),
    ("sendRequest", re.compile(r"\bsendRequest\s*\(")),
    ("removeLinks", re.compile(r"\bremoveLinks\s*\(")),
)
RPC_ERROR_RE = re.compile(
    r"\b(PREMIUM_ACCOUNT_REQUIRED|FLOOD_WAIT_[A-Z0-9_]*OR_STARS(?:_\d+)?|CHANNELS_TOO_MUCH|"
    r"BOT_CREATE_LIMIT_EXCEEDED|STORIES_TOO_MUCH|BALANCE_TOO_LOW|USER_PRIVACY_RESTRICTED)\b"
)
JAVA_KEYWORDS: Set[str] = {
    "if", "for", "while", "switch", "catch", "try", "else", "return", "new", "throw", "synchronized",
    "case", "do", "extends", "implements", "import", "package", "instanceof", "super", "this",
}
APPLY_APP_CONFIG_SIG_RE = re.compile(r"\bvoid\s+applyAppConfig\s*\(")


def default_manifest_path() -> str:
    return os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), DEFAULT_MANIFEST_REL)


def load_manifest(manifest_path: Optional[str] = None) -> Dict[str, Any]:
    path = manifest_path or default_manifest_path()
    with open(path, "r", encoding="utf-8") as f:
        data = json.load(f)
    if not isinstance(data, dict):
        raise ValueError(f"Manifest must be a JSON object: {path}")
    return data


def make_gate_id(rel_path: str, symbol_or_key: str, gate_kind: str) -> str:
    rel_norm = rel_path.replace("\\", "/")
    material = f"{rel_norm}|{symbol_or_key}|{gate_kind}"
    digest = hashlib.sha1(material.encode("utf-8")).hexdigest()[:12]
    return f"{gate_kind}:{digest}"


def _make_fingerprint(gate_kind: str, extra: Dict[str, Any]) -> str:
    canonical = json.dumps(
        {
            "gate_kind": gate_kind,
            "signals": sorted(extra.get("signals") or []),
            "rpc_errors": sorted(extra.get("rpc_errors") or []),
            "default_value": extra.get("default_value"),
            "value_type": extra.get("value_type"),
            "const_value": extra.get("const_value"),
            "unlocked_by": sorted(extra.get("unlocked_by") or []),
        },
        sort_keys=True,
        ensure_ascii=False,
    )
    return hashlib.sha1(canonical.encode("utf-8")).hexdigest()[:16]


def strip_java_comments_keep_lines(source: str) -> Tuple[str, List[str]]:
    """Replaces Java // and /* */ comments with spaces while preserving newlines and colgram-unlock markers."""
    out_chars: List[str] = []
    i = 0
    n = len(source)
    in_str = False
    in_chr = False
    in_line = False
    in_block = False
    while i < n:
        ch = source[i]
        nxt = source[i + 1] if i + 1 < n else ""
        if in_line:
            if ch == "\n":
                in_line = False
                out_chars.append("\n")
            else:
                out_chars.append(" ")
            i += 1
            continue
        if in_block:
            if ch == "*" and nxt == "/":
                in_block = False
                out_chars.extend("  ")
                i += 2
            elif ch == "\n":
                out_chars.append("\n")
                i += 1
            else:
                out_chars.append(" ")
                i += 1
            continue
        if in_str:
            out_chars.append(ch)
            if ch == "\\" and i + 1 < n:
                out_chars.append(nxt)
                i += 2
                continue
            if ch == '"':
                in_str = False
            i += 1
            continue
        if in_chr:
            out_chars.append(ch)
            if ch == "\\" and i + 1 < n:
                out_chars.append(nxt)
                i += 2
                continue
            if ch == "'":
                in_chr = False
            i += 1
            continue
        if ch == "/" and nxt == "/":
            in_line = True
            out_chars.extend("  ")
            i += 2
            continue
        if ch == "/" and nxt == "*":
            in_block = True
            out_chars.extend("  ")
            i += 2
            continue
        if ch == '"':
            in_str = True
        elif ch == "'":
            in_chr = True
        out_chars.append(ch)
        i += 1
    cleaned = "".join(out_chars)
    return cleaned, cleaned.splitlines()


def _match_method_name(text: str) -> Optional[str]:
    for m in JAVA_METHOD_DECL_RE.finditer(text):
        ret_type, name = m.group(1), m.group(2)
        if ret_type in JAVA_KEYWORDS or name in JAVA_KEYWORDS:
            continue
        return name
    return None


def _find_enclosing_symbol(clean_lines: Sequence[str], line_idx: int, fallback: str) -> str:
    """Finds the nearest enclosing Java method/class/field declaration above line_idx."""
    # Track unmatched closing braces walking backwards so sibling methods are skipped accurately.
    depth = 0
    for idx in range(line_idx, -1, -1):
        line = clean_lines[idx]
        if idx < line_idx:
            # Count braces on preceding lines right-to-left only to skip completed sibling blocks.
            for ch in reversed(line):
                if ch == "}":
                    depth += 1
                elif ch == "{":
                    if depth > 0:
                        depth -= 1
                    else:
                        # Potential header line for our enclosing block.
                        m_name = _match_method_name(line)
                        if m_name:
                            return m_name
                        # Check previous 1-2 lines for multi-line method headers.
                        joined = " ".join(clean_lines[max(0, idx - 2) : idx + 1])
                        m_name = _match_method_name(joined)
                        if m_name:
                            return m_name
                        m_cls = JAVA_CLASS_DECL_RE.search(line)
                        if m_cls:
                            return m_cls.group(1)
        else:
            m_name = _match_method_name(line)
            if m_name:
                return m_name
            m_field = JAVA_FIELD_NAME_RE.search(line)
            if m_field:
                return m_field.group(1)
            m_cls = JAVA_CLASS_DECL_RE.search(line)
            if m_cls:
                return m_cls.group(1)
    return fallback


def _extract_method_body(clean_source: str, sig_pattern: re.Pattern[str]) -> str:
    m = sig_pattern.search(clean_source)
    if not m:
        return ""
    brace_start = clean_source.find("{", m.end())
    if brace_start < 0:
        return ""
    depth = 0
    i = brace_start
    n = len(clean_source)
    while i < n:
        ch = clean_source[i]
        if ch == "{":
            depth += 1
        elif ch == "}":
            depth -= 1
            if depth == 0:
                return clean_source[brace_start : i + 1]
        i += 1
    return clean_source[brace_start:]


def _collect_context(clean_lines: Sequence[str], line_idx: int, radius_before: int = 4, radius_after: int = 24) -> Tuple[List[str], List[str]]:
    start = max(0, line_idx - radius_before)
    end = min(len(clean_lines), line_idx + radius_after)
    window = "\n".join(clean_lines[start:end])
    signals = [name for name, pat in SIGNAL_PATTERNS if pat.search(window)]
    rpc_errors = sorted(set(RPC_ERROR_RE.findall(window)))
    return signals, rpc_errors


DEBUG_DIAGNOSTIC_SYMBOL_RE = re.compile(
    r"^(?:dump\w*|log[A-Z]\w*|printStackTrace)$"
)


def _is_pure_diagnostic_debug_gate(clean_lines: Sequence[str], line_idx: int, rel_path: str = "", sym: str = "") -> bool:
    if rel_path.endswith("messenger/BuildVars.java") and "public static boolean DEBUG_" in clean_lines[line_idx]:
        return True
    if sym and DEBUG_DIAGNOSTIC_SYMBOL_RE.search(sym):
        return True
    line = clean_lines[line_idx]
    if DEBUG_DIAGNOSTIC_RE.search(line):
        return True
    # Also ignore short multi-line `if (BuildVars.DEBUG_VERSION) { FileLog...; }` blocks.
    stripped = line.strip()
    if stripped.startswith("if") and "DEBUG_" in stripped:
        snippet_lines = [l.strip() for l in clean_lines[line_idx + 1 : min(len(clean_lines), line_idx + 5)] if l.strip()]
        if snippet_lines:
            body_lines: List[str] = []
            for s in snippet_lines:
                if s in ("{", "}"):
                    if s == "}" and body_lines:
                        break
                    continue
                body_lines.append(s)
                if not s.endswith(";") and len(body_lines) >= 2:
                    break
            if body_lines and all(DEBUG_DIAGNOSTIC_RE.search(b) for b in body_lines):
                return True
    return False


def _add_or_merge_gate(
    gates_by_id: Dict[str, Dict[str, Any]],
    *,
    rel_path: str,
    symbol_or_key: str,
    gate_kind: str,
    line: int,
    signals: Optional[Iterable[str]] = None,
    rpc_errors: Optional[Iterable[str]] = None,
    unlocked_by: Optional[Iterable[str]] = None,
    extra: Optional[Dict[str, Any]] = None,
) -> None:
    rel_norm = rel_path.replace("\\", "/")
    gid = make_gate_id(rel_norm, symbol_or_key, gate_kind)
    entry = gates_by_id.get(gid)
    if entry is None:
        entry = {
            "id": gid,
            "rel_path": rel_norm,
            "symbol_or_key": symbol_or_key,
            "gate_kind": gate_kind,
            "lines": [line],
            "count": 1,
            "signals": sorted(set(signals or [])),
            "rpc_errors": sorted(set(rpc_errors or [])),
            "unlocked_by": sorted(set(unlocked_by or [])),
        }
        if extra:
            entry.update(extra)
        gates_by_id[gid] = entry
    else:
        entry["count"] += 1
        if line not in entry["lines"]:
            entry["lines"].append(line)
            entry["lines"].sort()
        entry["signals"] = sorted(set(entry["signals"]) | set(signals or []))
        entry["rpc_errors"] = sorted(set(entry["rpc_errors"]) | set(rpc_errors or []))
        entry["unlocked_by"] = sorted(set(entry["unlocked_by"]) | set(unlocked_by or []))
        if extra:
            for k, v in extra.items():
                if v is not None and k not in entry:
                    entry[k] = v


def _iter_java_files(telegram_src: str) -> List[Tuple[str, str]]:
    java_root = os.path.join(telegram_src, "TMessagesProj", "src", "main", "java")
    if not os.path.isdir(java_root):
        # Support passing a direct java source root in tests if needed.
        if os.path.isdir(telegram_src):
            java_root = telegram_src
        else:
            return []
    found: List[Tuple[str, str]] = []
    for base, _dirs, names in os.walk(java_root):
        for name in sorted(names):
            if not name.endswith(".java"):
                continue
            full_path = os.path.join(base, name)
            rel_path = os.path.relpath(full_path, telegram_src).replace("\\", "/")
            if "/org/colgram/" in f"/{rel_path}" or COLGRAM_FILE_SKIP_RE.search(rel_path):
                continue
            found.append((rel_path, full_path))
    found.sort(key=lambda item: item[0])
    return found


def scan_telegram_source(telegram_src: str) -> Dict[str, Any]:
    """Scans Telegram source tree for client-side gates, config keys, debug flags, hidden UI, and upsells."""
    gates_by_id: Dict[str, Dict[str, Any]] = {}
    java_files = _iter_java_files(telegram_src)

    for rel_path, full_path in java_files:
        try:
            raw = Path(full_path).read_text(encoding="utf-8", errors="ignore")
        except OSError:
            continue
        raw_norm = raw.replace("\r\n", "\n")
        raw_lines = raw_norm.splitlines()
        clean_text, clean_lines = strip_java_comments_keep_lines(raw_norm)
        stem = os.path.splitext(os.path.basename(rel_path))[0]
        is_tgnet = "/tgnet/" in rel_path
        is_app_global_config = rel_path.endswith("messenger/AppGlobalConfig.java")
        is_messages_controller = rel_path.endswith("messenger/MessagesController.java")
        is_main_tabs = os.path.basename(rel_path).startswith("MainTabs")
        is_search_vp = rel_path.endswith("ui/Components/SearchViewPager.java")
        is_shared_media = rel_path.endswith("ui/Components/SharedMediaLayout.java")

        # 1) app_config_key (MessagesController.applyAppConfig + AppGlobalConfig)
        if is_messages_controller:
            body = _extract_method_body(clean_text, APPLY_APP_CONFIG_SIG_RE)
            if body:
                body_offset = clean_text.find(body)
                base_line = clean_text.count("\n", 0, max(0, body_offset)) + 1
                for m in APP_CONFIG_CASE_RE.finditer(body):
                    key = m.group(1)
                    line_no = base_line + body.count("\n", 0, m.start())
                    _add_or_merge_gate(
                        gates_by_id,
                        rel_path=rel_path,
                        symbol_or_key=key,
                        gate_kind="app_config_key",
                        line=line_no,
                        extra={
                            "source": "MessagesController.applyAppConfig",
                            "feature_flag_hint": bool(FEATURE_KEY_HINT_RE.search(key)),
                        },
                    )

        if is_app_global_config:
            for m in APP_GLOBAL_OF_RE.finditer(clean_text):
                field_name, value_type, key, default_expr = m.group(1), m.group(2), m.group(3), " ".join(m.group(4).split())
                line_no = clean_text.count("\n", 0, m.start()) + 1
                raw_line = raw_lines[line_no - 1] if line_no - 1 < len(raw_lines) else ""
                markers = UNLOCK_MARKER_RE.findall(raw_line)
                _add_or_merge_gate(
                    gates_by_id,
                    rel_path=rel_path,
                    symbol_or_key=key,
                    gate_kind="app_config_key",
                    line=line_no,
                    unlocked_by=markers,
                    extra={
                        "source": f"AppGlobalConfig.{field_name}",
                        "value_type": value_type,
                        "default_value": default_expr,
                        "feature_flag_hint": bool(FEATURE_KEY_HINT_RE.search(key)),
                    },
                )
            for m in APP_GLOBAL_BUILDER_RE.finditer(clean_text):
                field_name, value_type, key, tail = m.group(1), m.group(2), m.group(3), m.group(4)
                dm = APP_GLOBAL_DEFAULT_VALUE_RE.search(tail)
                default_expr = " ".join(dm.group(1).split()) if dm else ""
                line_no = clean_text.count("\n", 0, m.start()) + 1
                raw_line = raw_lines[line_no - 1] if line_no - 1 < len(raw_lines) else ""
                markers = UNLOCK_MARKER_RE.findall(raw_line)
                _add_or_merge_gate(
                    gates_by_id,
                    rel_path=rel_path,
                    symbol_or_key=key,
                    gate_kind="app_config_key",
                    line=line_no,
                    unlocked_by=markers,
                    extra={
                        "source": f"AppGlobalConfig.{field_name}",
                        "value_type": value_type,
                        "default_value": default_expr,
                        "feature_flag_hint": bool(FEATURE_KEY_HINT_RE.search(key)),
                    },
                )

        # 2) Line-level scans: is_premium_gate, debug_gate, hidden_tab_or_ui, upsell_suppression
        for idx, line in enumerate(clean_lines):
            if not line.strip():
                continue
            line_no = idx + 1
            raw_line = raw_lines[idx] if idx < len(raw_lines) else ""
            if "colgram" in raw_line.lower() and "colgram-unlock:" not in raw_line.lower():
                # Skip Colgram-injected lines (e.g. POSITION_NEWS, ColgramUiKit) unless marked as an auto-unlock.
                continue
            markers = UNLOCK_MARKER_RE.findall(raw_line)

            if IS_PREMIUM_RE.search(line):
                sym = _find_enclosing_symbol(clean_lines, idx, stem)
                signals, rpc_errors = _collect_context(clean_lines, idx)
                _add_or_merge_gate(
                    gates_by_id,
                    rel_path=rel_path,
                    symbol_or_key=sym,
                    gate_kind="is_premium_gate",
                    line=line_no,
                    signals=signals,
                    rpc_errors=rpc_errors,
                    unlocked_by=markers,
                )

            if DEBUG_GATE_RE.search(line):
                sym = _find_enclosing_symbol(clean_lines, idx, stem)
                if not _is_pure_diagnostic_debug_gate(clean_lines, idx, rel_path, sym):
                    signals, rpc_errors = _collect_context(clean_lines, idx, radius_before=2, radius_after=10)
                    _add_or_merge_gate(
                        gates_by_id,
                        rel_path=rel_path,
                        symbol_or_key=sym,
                        gate_kind="debug_gate",
                        line=line_no,
                        signals=signals,
                        rpc_errors=rpc_errors,
                        unlocked_by=markers,
                    )

            if is_tgnet:
                m_tl = TL_HIDDEN_CLASS_RE.search(line)
                if m_tl:
                    _add_or_merge_gate(
                        gates_by_id,
                        rel_path=rel_path,
                        symbol_or_key=m_tl.group(1),
                        gate_kind="hidden_tab_or_ui",
                        line=line_no,
                        unlocked_by=markers,
                        extra={"source": "tgnet_tl"},
                    )

            if is_main_tabs or is_search_vp or is_shared_media:
                m_tab = TAB_CONST_RE.search(line)
                if m_tab:
                    _add_or_merge_gate(
                        gates_by_id,
                        rel_path=rel_path,
                        symbol_or_key=m_tab.group(1),
                        gate_kind="hidden_tab_or_ui",
                        line=line_no,
                        unlocked_by=markers,
                        extra={"const_value": int(m_tab.group(2))},
                    )

            for m_up in UPSELL_RE.finditer(line):
                target_tok = m_up.group(1) or m_up.group(2)
                sym = _find_enclosing_symbol(clean_lines, idx, stem)
                _add_or_merge_gate(
                    gates_by_id,
                    rel_path=rel_path,
                    symbol_or_key=f"{sym}:{target_tok}",
                    gate_kind="upsell_suppression",
                    line=line_no,
                    signals=[target_tok],
                    unlocked_by=markers,
                )

    gates = sorted(gates_by_id.values(), key=lambda g: (g["gate_kind"], g["rel_path"], g["symbol_or_key"]))
    for g in gates:
        g["fingerprint"] = _make_fingerprint(g["gate_kind"], g)

    by_kind: Dict[str, int] = {}
    for g in gates:
        by_kind[g["gate_kind"]] = by_kind.get(g["gate_kind"], 0) + 1

    return {
        "telegram_src": os.path.abspath(telegram_src),
        "scanned_java_files": len(java_files),
        "total_gates": len(gates),
        "counts_by_kind": dict(sorted(by_kind.items())),
        "gates": gates,
    }


def _compile_denylist(manifest: Optional[Dict[str, Any]]) -> Tuple[List[str], List[re.Pattern[str]], List[re.Pattern[str]]]:
    file_patterns: List[str] = list(HARD_DENY_FILE_PATTERNS)
    symbol_patterns: List[str] = list(HARD_DENY_SYMBOL_PATTERNS)
    patch_patterns: List[str] = list(HARD_DENY_PATCH_TEXT_PATTERNS)
    if manifest:
        for entry in manifest.get("denylist") or []:
            if not isinstance(entry, dict):
                continue
            for fp in entry.get("file_patterns") or []:
                if fp and fp not in file_patterns:
                    file_patterns.append(str(fp))
            for sp in entry.get("symbol_patterns") or []:
                if sp and sp not in symbol_patterns:
                    symbol_patterns.append(str(sp))
            for pp in entry.get("patch_text_patterns") or []:
                if pp and pp not in patch_patterns:
                    patch_patterns.append(str(pp))
    return (
        file_patterns,
        [re.compile(p, re.IGNORECASE) for p in symbol_patterns],
        [re.compile(p, re.IGNORECASE) for p in patch_patterns],
    )


def match_denylist(
    rel_path: str,
    symbol_or_key: str,
    manifest: Optional[Dict[str, Any]] = None,
    patch_text: str = "",
) -> Optional[str]:
    """Returns matched denylist reason string if excluded, else None."""
    rel_norm = rel_path.replace("\\", "/")
    file_patterns, sym_res, patch_res = _compile_denylist(manifest)
    for fp in file_patterns:
        if fp.replace("\\", "/") in rel_norm:
            return f"denied_file:{fp}"
    combined_sym = f"{rel_norm}:{symbol_or_key}"
    for rx in sym_res:
        if rx.search(combined_sym) or rx.search(symbol_or_key):
            return f"denied_symbol:{rx.pattern}"
    if patch_text:
        for rx in patch_res:
            if rx.search(patch_text):
                return f"denied_patch_text:{rx.pattern}"
    return None


def _match_server_enforced(gate: Dict[str, Any], manifest: Dict[str, Any]) -> Optional[str]:
    rel_norm = gate["rel_path"].replace("\\", "/")
    sym = gate["symbol_or_key"]
    for entry in manifest.get("server_enforced_registry") or []:
        if not isinstance(entry, dict):
            continue
        ep = str(entry.get("rel_path_substr") or "").replace("\\", "/")
        if ep and ep not in rel_norm:
            continue
        es = entry.get("symbol_patterns") or []
        if es:
            if any(re.search(str(p), sym, re.IGNORECASE) for p in es):
                return str(entry.get("reason") or entry.get("id") or "server_enforced")
        elif ep:
            return str(entry.get("reason") or entry.get("id") or "server_enforced")
    return None


def _rule_targets_gate(rule: Dict[str, Any], gate: Dict[str, Any]) -> bool:
    if gate["id"] in (rule.get("gate_ids") or []):
        return True
    if rule.get("rel_path", "").replace("\\", "/") != gate["rel_path"].replace("\\", "/"):
        return False
    target_syms = set(rule.get("symbols") or [])
    if target_syms and gate["symbol_or_key"] in target_syms:
        return True
    return False


def classify_gate(gate: Dict[str, Any], manifest: Dict[str, Any]) -> Tuple[str, str]:
    """Classifies a gate into AUTO_SAFE, NEEDS_REVIEW, SERVER_ENFORCED, or DENY."""
    deny_reason = match_denylist(gate["rel_path"], gate["symbol_or_key"], manifest)
    if deny_reason:
        return "DENY", deny_reason

    for rule in manifest.get("auto_unlock_rules") or []:
        if isinstance(rule, dict) and rule.get("enabled", True) and _rule_targets_gate(rule, gate):
            return "AUTO_SAFE", f"rule:{rule['id']}"

    if gate.get("unlocked_by"):
        return "AUTO_SAFE", f"unlocked:{','.join(gate['unlocked_by'])}"

    srv_reason = _match_server_enforced(gate, manifest)
    if srv_reason:
        return "SERVER_ENFORCED", srv_reason

    if gate.get("rpc_errors"):
        return "SERVER_ENFORCED", f"rpc_errors:{','.join(gate['rpc_errors'])}"

    return "NEEDS_REVIEW", "unclassified"


def diff_scan_with_baseline(scan_result: Dict[str, Any], manifest: Dict[str, Any]) -> Dict[str, Any]:
    """Diffs scanned gates against manifest known_gates[] using stable gate IDs."""
    known_map: Dict[str, Dict[str, Any]] = {}
    for kg in manifest.get("known_gates") or []:
        if isinstance(kg, dict) and kg.get("id"):
            known_map[str(kg["id"])] = kg

    current_gates: List[Dict[str, Any]] = list(scan_result.get("gates") or [])
    current_map: Dict[str, Dict[str, Any]] = {}
    class_counts: Dict[str, int] = {"AUTO_SAFE": 0, "NEEDS_REVIEW": 0, "SERVER_ENFORCED": 0, "DENY": 0}
    new_class_counts: Dict[str, int] = {"AUTO_SAFE": 0, "NEEDS_REVIEW": 0, "SERVER_ENFORCED": 0, "DENY": 0}

    new_gates: List[Dict[str, Any]] = []
    changed_gates: List[Dict[str, Any]] = []
    unchanged_count = 0

    for g in current_gates:
        cls, reason = classify_gate(g, manifest)
        annotated = dict(g)
        annotated["classification"] = cls
        annotated["classification_reason"] = reason
        current_map[g["id"]] = annotated
        class_counts[cls] = class_counts.get(cls, 0) + 1

        prev = known_map.get(g["id"])
        if prev is None:
            new_gates.append(annotated)
            new_class_counts[cls] = new_class_counts.get(cls, 0) + 1
        elif prev.get("fingerprint") != g.get("fingerprint"):
            changed_gates.append(
                {
                    "id": g["id"],
                    "rel_path": g["rel_path"],
                    "symbol_or_key": g["symbol_or_key"],
                    "gate_kind": g["gate_kind"],
                    "classification": cls,
                    "classification_reason": reason,
                    "old_fingerprint": prev.get("fingerprint"),
                    "new_fingerprint": g.get("fingerprint"),
                    "old_default": prev.get("default_value"),
                    "new_default": g.get("default_value"),
                    "old_rpc_errors": prev.get("rpc_errors"),
                    "new_rpc_errors": g.get("rpc_errors"),
                }
            )
        else:
            unchanged_count += 1

    disappeared_gates = [
        {
            "id": gid,
            "rel_path": kg.get("rel_path", ""),
            "symbol_or_key": kg.get("symbol_or_key", ""),
            "gate_kind": kg.get("gate_kind", ""),
            "previous_classification": kg.get("classification", "UNKNOWN"),
        }
        for gid, kg in sorted(known_map.items())
        if gid not in current_map
    ]

    rule_status = inspect_auto_unlock_rules(scan_result["telegram_src"], manifest)

    return {
        "baseline_version": manifest.get("baseline_version", "unknown"),
        "scanned_java_files": scan_result.get("scanned_java_files", 0),
        "total_gates": scan_result.get("total_gates", 0),
        "counts_by_kind": scan_result.get("counts_by_kind", {}),
        "classification_counts": class_counts,
        "new_classification_counts": new_class_counts,
        "new_gates": new_gates,
        "changed_gates": changed_gates,
        "disappeared_gates": disappeared_gates,
        "unchanged_count": unchanged_count,
        "auto_unlock_rule_status": rule_status,
    }


def _iter_rule_hunks(rule: Dict[str, Any]) -> List[Dict[str, Any]]:
    if isinstance(rule.get("hunks"), list) and rule["hunks"]:
        return [h for h in rule["hunks"] if isinstance(h, dict)]
    if "target" in rule and "replacement" in rule:
        return [
            {
                "id": rule.get("id", "rule"),
                "target": rule["target"],
                "replacement": rule["replacement"],
                "marker": rule.get("marker"),
            }
        ]
    return []


def _rule_denylist_reason(rule: Dict[str, Any], manifest: Dict[str, Any]) -> Optional[str]:
    rel_path = str(rule.get("rel_path") or "")
    symbols = " ".join(str(s) for s in (rule.get("symbols") or []))
    rule_id = str(rule.get("id") or "")
    patch_chunks: List[str] = []
    for h in _iter_rule_hunks(rule):
        patch_chunks.append(str(h.get("target") or ""))
        patch_chunks.append(str(h.get("replacement") or ""))
    return match_denylist(rel_path, f"{rule_id} {symbols}".strip(), manifest, "\n".join(patch_chunks))


def _server_registry_block_reason(rule: Dict[str, Any], manifest: Dict[str, Any]) -> Optional[str]:
    if rule.get("allow_shell_only_with_fallback") and rule.get("server_fallback"):
        return None
    rel_norm = str(rule.get("rel_path") or "").replace("\\", "/")
    symbols = [str(s) for s in (rule.get("symbols") or [])]
    for entry in manifest.get("server_enforced_registry") or []:
        if not isinstance(entry, dict):
            continue
        ep = str(entry.get("rel_path_substr") or "").replace("\\", "/")
        if ep and ep not in rel_norm:
            continue
        es = [str(p) for p in (entry.get("symbol_patterns") or [])]
        if es and any(re.search(p, sym, re.IGNORECASE) for p in es for sym in symbols):
            return str(entry.get("reason") or entry.get("id") or "server_enforced")
    return None


def _builtin_patch_file_eol(filepath: str, target: str, replacement: str, description: str = "") -> bool:
    if not os.path.isfile(filepath):
        return False
    with open(filepath, "r", encoding="utf-8", errors="ignore", newline="") as f:
        raw = f.read()
    file_eol = "\r\n" if "\r\n" in raw else "\n"
    content = raw.replace("\r\n", "\n")
    target_norm = target.replace("\r\n", "\n")
    repl_norm = replacement.replace("\r\n", "\n")
    if repl_norm and (repl_norm in content or _tlm_is_replacement_present(content, repl_norm)):
        return True
    matched = _tlm_find_matching_anchor(content, target_norm, repl_norm)
    if matched is not None:
        m_old, m_new = matched
        if content.count(m_old) != 1:
            return False
        updated = content.replace(m_old, m_new, 1)
    elif content.count(target_norm) == 1:
        updated = content.replace(target_norm, repl_norm, 1)
    else:
        return False
    with open(filepath, "w", encoding="utf-8", newline="") as f:
        f.write(updated.replace("\n", file_eol))
    return True


def _rule_severity(rule: Dict[str, Any]) -> str:
    raw = str(rule.get("severity") or "required").strip().lower()
    return "optional" if raw == "optional" else "required"


def _load_tlm():
    try:
        import tlgen_migrate as _tlm
    except ImportError:
        from scripts import tlgen_migrate as _tlm
    return _tlm


def _tlm_is_replacement_present(content: str, repl_norm: str) -> bool:
    return _load_tlm().is_replacement_present(content, repl_norm)


def _tlm_find_matching_anchor(content: str, target_norm: str, repl_norm: str):
    return _load_tlm().find_matching_anchor(content, target_norm, repl_norm)


def inspect_auto_unlock_rules(repo_path: str, manifest: Dict[str, Any]) -> Dict[str, List[str]]:
    _tlm = _load_tlm()
    prev_renames = _tlm.get_active_renames()
    loaded_temp = False
    if not prev_renames:
        auto_renames = _tlm.load_renames(repo_path)
        if auto_renames:
            _tlm.set_active_renames(auto_renames)
            loaded_temp = True
    try:
        return _inspect_auto_unlock_rules_impl(repo_path, manifest)
    finally:
        if loaded_temp:
            _tlm.set_active_renames(prev_renames)


def _inspect_auto_unlock_rules_impl(repo_path: str, manifest: Dict[str, Any]) -> Dict[str, List[str]]:
    already_unlocked: List[str] = []
    ready_to_apply: List[str] = []
    missing_anchor: List[str] = []
    optional_missing_anchor: List[str] = []
    denied_refused: List[str] = []
    for rule in manifest.get("auto_unlock_rules") or []:
        if not isinstance(rule, dict) or not rule.get("enabled", True):
            continue
        rid = str(rule.get("id") or "unnamed")
        target_missing = optional_missing_anchor if _rule_severity(rule) == "optional" else missing_anchor
        deny_reason = _rule_denylist_reason(rule, manifest)
        srv_reason = _server_registry_block_reason(rule, manifest)
        if deny_reason or srv_reason:
            denied_refused.append(f"{rid} ({deny_reason or srv_reason})")
            continue
        fpath = os.path.join(repo_path, str(rule.get("rel_path") or "").replace("/", os.sep))
        if not os.path.isfile(fpath):
            target_missing.append(f"{rid} (missing file)")
            continue
        content = Path(fpath).read_text(encoding="utf-8", errors="ignore").replace("\r\n", "\n")
        hunks = _iter_rule_hunks(rule)
        if not hunks:
            target_missing.append(f"{rid} (no hunks)")
            continue
        try:
            import tlgen_migrate as _tlm
        except ImportError:
            from scripts import tlgen_migrate as _tlm
        states: List[str] = []
        for h in hunks:
            marker = h.get("marker")
            repl_norm = str(h.get("replacement") or "").replace("\r\n", "\n")
            target_norm = str(h.get("target") or "").replace("\r\n", "\n")
            if _tlm.is_marker_present(content, marker) or _tlm.is_replacement_present(content, repl_norm):
                states.append("applied")
            elif _tlm.find_matching_anchor(content, target_norm, repl_norm) is not None:
                states.append("ready")
            else:
                states.append("missing")
        if all(s == "applied" for s in states):
            already_unlocked.append(rid)
        elif "missing" in states:
            target_missing.append(rid)
        else:
            ready_to_apply.append(rid)
    return {
        "already_unlocked": already_unlocked,
        "ready_to_apply": ready_to_apply,
        "missing_anchor": missing_anchor,
        "optional_missing_anchor": optional_missing_anchor,
        "denied_refused": denied_refused,
    }


def apply_auto_unlocks(
    repo_path: str,
    manifest_path: Optional[str] = None,
    eol_patch_fn: Optional[Callable[..., bool]] = None,
) -> Dict[str, Any]:
    """
    Applies manifest-approved AUTO_SAFE rules cleanly with EOL preservation and 2-pass idempotency.
    Designed to be called from scripts/apply-patches.py with eol_patch_fn=_patch_file_eol.
    """
    mpath = manifest_path or default_manifest_path()
    manifest = load_manifest(mpath)
    patcher = eol_patch_fn or _builtin_patch_file_eol

    _tlm = _load_tlm()
    prev_renames = _tlm.get_active_renames()
    loaded_temp = False
    if not prev_renames:
        auto_renames = _tlm.load_renames(repo_path)
        if auto_renames:
            _tlm.set_active_renames(auto_renames)
            loaded_temp = True
    try:
        return _apply_auto_unlocks_impl(repo_path, mpath, manifest, patcher)
    finally:
        if loaded_temp:
            _tlm.set_active_renames(prev_renames)


def _apply_auto_unlocks_impl(
    repo_path: str,
    mpath: str,
    manifest: Dict[str, Any],
    patcher: Callable[..., bool],
) -> Dict[str, Any]:

    applied: List[str] = []
    already_applied: List[str] = []
    missed: List[str] = []
    optional_missed: List[str] = []
    denied_refused: List[str] = []

    for rule in manifest.get("auto_unlock_rules") or []:
        if not isinstance(rule, dict) or not rule.get("enabled", True):
            continue
        rid = str(rule.get("id") or "unnamed")
        rel_path = str(rule.get("rel_path") or "")
        desc = str(rule.get("description") or f"tg_feature_unlocker:{rid}")
        target_missed = optional_missed if _rule_severity(rule) == "optional" else missed

        deny_reason = _rule_denylist_reason(rule, manifest)
        if deny_reason:
            denied_refused.append(f"{rid} ({deny_reason})")
            continue
        srv_reason = _server_registry_block_reason(rule, manifest)
        if srv_reason:
            denied_refused.append(f"{rid} (server_enforced:{srv_reason})")
            continue

        fpath = os.path.join(repo_path, rel_path.replace("/", os.sep))
        if not os.path.isfile(fpath):
            target_missed.append(f"{rid} (missing file: {rel_path})")
            continue

        hunks = _iter_rule_hunks(rule)
        if not hunks:
            target_missed.append(f"{rid} (empty hunks)")
            continue

        content = Path(fpath).read_text(encoding="utf-8", errors="ignore").replace("\r\n", "\n")
        try:
            import tlgen_migrate as _tlm
        except ImportError:
            from scripts import tlgen_migrate as _tlm
        hunk_plan: List[Tuple[Dict[str, Any], str]] = []
        valid_all = True
        for h in hunks:
            marker = h.get("marker")
            target = str(h.get("target") or "")
            replacement = str(h.get("replacement") or "")
            target_norm = target.replace("\r\n", "\n")
            repl_norm = replacement.replace("\r\n", "\n")
            if _tlm.is_marker_present(content, marker) or _tlm.is_replacement_present(content, repl_norm):
                hunk_plan.append((h, "already"))
            elif _tlm.find_matching_anchor(content, target_norm, repl_norm) is not None:
                hunk_plan.append((h, "patch"))
            else:
                valid_all = False
                break

        if not valid_all:
            target_missed.append(rid)
            continue

        if all(state == "already" for _h, state in hunk_plan):
            already_applied.append(rid)
            continue

        rule_ok = True
        for h, state in hunk_plan:
            if state != "patch":
                continue
            h_desc = f"{desc} [{h.get('id') or rid}]"
            ok = bool(patcher(fpath, str(h["target"]), str(h["replacement"]), h_desc))
            if not ok:
                rule_ok = False
                break
        if rule_ok:
            applied.append(rid)
        else:
            target_missed.append(rid)

    return {
        "manifest_path": os.path.abspath(mpath),
        "baseline_version": str(manifest.get("baseline_version") or "unknown"),
        "applied": applied,
        "already_applied": already_applied,
        "missed": missed,
        "optional_missed": optional_missed,
        "denied_refused": denied_refused,
        "ok": not missed and not denied_refused,
    }


def seed_known_gates_from_scan(scan_result: Dict[str, Any], manifest: Dict[str, Any]) -> List[Dict[str, Any]]:
    """Builds sorted baseline known_gates[] list from scan output and manifest classification rules."""
    entries: List[Dict[str, Any]] = []
    for g in scan_result.get("gates") or []:
        cls, reason = classify_gate(g, manifest)
        item: Dict[str, Any] = {
            "id": g["id"],
            "rel_path": g["rel_path"],
            "symbol_or_key": g["symbol_or_key"],
            "gate_kind": g["gate_kind"],
            "fingerprint": g["fingerprint"],
            "classification": cls,
            "classification_reason": reason,
        }
        if g.get("default_value") is not None:
            item["default_value"] = g["default_value"]
        if g.get("rpc_errors"):
            item["rpc_errors"] = g["rpc_errors"]
        if g.get("signals"):
            item["signals"] = g["signals"]
        entries.append(item)
    return entries


def format_markdown_report(report: Dict[str, Any]) -> str:
    """Formats scan/diff/apply result concisely as Markdown for CI summaries and bump issues."""
    lines: List[str] = ["### Newly Discovered TG Feature Gates"]
    if "new_gates" in report:
        new_count = len(report["new_gates"])
        new_review = report["new_classification_counts"].get("NEEDS_REVIEW", 0)
        cls_counts = report.get("classification_counts") or {}
        rs = report.get("auto_unlock_rule_status") or {}
        lines.append(
            f"- **Summary:** `{new_count}` new (`{new_review}` needs review) / "
            f"`{len(rs.get('already_unlocked', []))}` already auto-unlocked / "
            f"`{len(rs.get('ready_to_apply', []))}` ready to apply / "
            f"`{cls_counts.get('SERVER_ENFORCED', 0)}` server-enforced / "
            f"`{cls_counts.get('DENY', 0)}` denied"
        )
        lines.append(
            f"- **Baseline:** `{report.get('baseline_version', 'unknown')}` "
            f"(total `{report.get('total_gates', 0)}` gates across `{report.get('scanned_java_files', 0)}` Java files; "
            f"`{len(report.get('changed_gates', []))}` changed, `{len(report.get('disappeared_gates', []))}` disappeared)"
        )
        if report["new_gates"]:
            lines.append("")
            lines.append("| Classification | Kind | Path | Symbol/Key | Reason |")
            lines.append("|---|---|---|---|---|")
            for g in report["new_gates"][:40]:
                lines.append(
                    f"| `{g['classification']}` | `{g['gate_kind']}` | `{g['rel_path']}` | "
                    f"`{g['symbol_or_key']}` | `{g['classification_reason']}` |"
                )
            if len(report["new_gates"]) > 40:
                lines.append(f"\n_...and {len(report['new_gates']) - 40} more new gate(s)._")
        if report.get("changed_gates"):
            lines.append("")
            lines.append(f"- **Changed gates ({len(report['changed_gates'])}):** " + ", ".join(
                f"`{g['rel_path']}:{g['symbol_or_key']}`" for g in report["changed_gates"][:15]
            ))
        if report.get("disappeared_gates"):
            lines.append("")
            lines.append(f"- **Disappeared gates ({len(report['disappeared_gates'])}):** " + ", ".join(
                f"`{g['rel_path']}:{g['symbol_or_key']}`" for g in report["disappeared_gates"][:15]
            ))
        if rs.get("missing_anchor"):
            lines.append(f"- **Missing auto-unlock anchors:** {', '.join(f'`{x}`' for x in rs['missing_anchor'])}")
        if rs.get("optional_missing_anchor"):
            lines.append(f"- **Optional missing auto-unlock anchors (warning):** {', '.join(f'`{x}`' for x in rs['optional_missing_anchor'])}")
        if rs.get("denied_refused"):
            lines.append(f"- **Refused (denylist/server-enforced):** {', '.join(f'`{x}`' for x in rs['denied_refused'])}")
    elif "applied" in report:
        lines.append(
            f"- **Auto-unlock apply:** `{len(report['applied'])}` applied / "
            f"`{len(report['already_applied'])}` already applied / "
            f"`{len(report['missed'])}` missed / "
            f"`{len(report.get('optional_missed') or [])}` optional missed / "
            f"`{len(report['denied_refused'])}` refused"
        )
    else:
        lines.append(
            f"- **Scanned:** `{report.get('total_gates', 0)}` gates across `{report.get('scanned_java_files', 0)}` Java files"
        )
        for kind, count in sorted((report.get("counts_by_kind") or {}).items()):
            lines.append(f"  - `{kind}`: `{count}`")
    return "\n".join(lines) + "\n"


def _write_text_lf(path: str, text: str) -> None:
    parent = os.path.dirname(os.path.abspath(path))
    if parent:
        os.makedirs(parent, exist_ok=True)
    with open(path, "w", encoding="utf-8", newline="\n") as f:
        f.write(text)


def main(argv: Optional[Sequence[str]] = None) -> int:
    parser = argparse.ArgumentParser(
        description="Scan, diff, and safely auto-unlock verified client-side Telegram feature gates."
    )
    parser.add_argument("--scan", default=None, metavar="TELEGRAM_SRC", help="Scan Telegram source tree for gates")
    parser.add_argument(
        "--diff-baseline",
        default=None,
        metavar="MANIFEST",
        help="Diff scan results against manifest known_gates[]",
    )
    parser.add_argument(
        "--apply",
        default=None,
        metavar="TELEGRAM_SRC",
        help="Apply manifest auto_unlock_rules[] cleanly (EOL-preserving, idempotent)",
    )
    parser.add_argument(
        "--manifest",
        default=None,
        metavar="MANIFEST",
        help="Manifest path for --apply (defaults to config/tg_feature_gates.json)",
    )
    parser.add_argument("--strict-report", action="store_true", help="Exit 2 on NEEDS_REVIEW new gates, misses, or denied rules")
    parser.add_argument("--json", default=None, metavar="OUT", help="Write JSON report to path (or '-' for stdout)")
    parser.add_argument("--markdown-out", default=None, metavar="OUT", help="Write Markdown report to path")
    parser.add_argument(
        "--write-baseline",
        action="store_true",
        help="Internal helper: update known_gates[] in --diff-baseline manifest from --scan",
    )
    args = parser.parse_args(argv)

    if not args.scan and not args.apply:
        parser.error("Provide --scan <telegram_src> and/or --apply <telegram_src>.")

    report: Dict[str, Any] = {}
    exit_code = 0

    if args.apply:
        manifest_path = args.manifest or args.diff_baseline or default_manifest_path()
        apply_report = apply_auto_unlocks(args.apply, manifest_path=manifest_path)
        report["apply"] = apply_report
        if not args.scan:
            report = apply_report
        if args.strict_report and not apply_report["ok"]:
            exit_code = 2

    if args.scan:
        scan_result = scan_telegram_source(args.scan)
        if args.diff_baseline:
            manifest = load_manifest(args.diff_baseline)
            if args.write_baseline:
                manifest["known_gates"] = seed_known_gates_from_scan(scan_result, manifest)
                _write_text_lf(
                    args.diff_baseline,
                    json.dumps(manifest, indent=2, ensure_ascii=False) + "\n",
                )
            diff_report = diff_scan_with_baseline(scan_result, manifest)
            if args.apply:
                report["diff"] = diff_report
            else:
                report = diff_report
            new_review = diff_report["new_classification_counts"].get("NEEDS_REVIEW", 0)
            rs = diff_report["auto_unlock_rule_status"]
            if args.strict_report and (new_review > 0 or rs.get("missing_anchor") or rs.get("denied_refused")):
                exit_code = 2
        else:
            if args.apply:
                report["scan"] = scan_result
            else:
                report = scan_result

    md_target = report.get("diff") or report
    if args.markdown_out:
        _write_text_lf(args.markdown_out, format_markdown_report(md_target))

    if args.json == "-":
        print(json.dumps(report, indent=2, ensure_ascii=False))
    else:
        if args.json:
            _write_text_lf(args.json, json.dumps(report, indent=2, ensure_ascii=False) + "\n")
        print(format_markdown_report(md_target), end="")

    return exit_code


if __name__ == "__main__":
    raise SystemExit(main())
