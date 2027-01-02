# -*- coding: utf-8 -*-
"""CG34 Interactive Guides & Live Spotlight Walkthroughs Patch Helper.

Exports:
    GUIDE_TEMPLATE_FILES: tuple of the 3 new interactive guide Java templates
    UPDATED_TEMPLATE_FILES: tuple of existing templates updated with guide buttons & tags
    sync_guide_templates(repo_path, root_dir=None, include_updated=True) -> list[str]
    patch_proxy_list_activity(repo_path, patch_file_eol=None) -> bool
    apply_cg34_guides_patches(repo_path, patch_file_eol=None, root_dir=None) -> None
    apply = apply_cg34_guides_patches

Notes for apply-patches.py wiring (done by coordinator):
  1. Add the 3 files in GUIDE_TEMPLATE_FILES to BOTH template copy lists in scripts/apply-patches.py:
       - section 24.1 (~line 2999)
       - sync_colgram_extra_templates_and_assets() (~lines 8324-8373)
  2. Call `cg34_guides_patches.apply(repo_path, patch_file_eol=_patch_file_eol, root_dir=ROOT_DIR)`
     (syncs the 3 guide templates idempotently and wires `?` guide icon + spotlight tags in ProxyListActivity).

Strictly 2-pass idempotent and EOL-preserving across live Telegram-Src and pristine+010 trees.
"""
from __future__ import annotations

import os
from typing import Callable, List, Optional, Sequence, Tuple


GUIDE_TEMPLATE_FILES: Tuple[str, ...] = (
    "ColgramGuideStageView.java",
    "ColgramGuideSheet.java",
    "ColgramSpotlightOverlay.java",
)

UPDATED_TEMPLATE_FILES: Tuple[str, ...] = (
    "ColgramBroadcastActivity.java",
    "ColgramPluginsActivity.java",
    "ColgramLocalProfileActivity.java",
)


def _default_root_dir() -> str:
    return os.path.dirname(os.path.dirname(os.path.abspath(__file__)))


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


def _sync_bytes_if_changed(src_path: str, dst_path: str) -> bool:
    try:
        import tlgen_migrate as _tlm
    except ImportError:
        from scripts import tlgen_migrate as _tlm
    active = _tlm.get_active_renames()
    if active and src_path.endswith((".java", ".kt")) and os.path.isfile(src_path):
        with open(src_path, "r", encoding="utf-8", errors="ignore", newline="") as fh:
            raw = fh.read()
        translated, _ = _tlm.translate_java_source(raw, active)
        src_data = translated.encode("utf-8")
    else:
        with open(src_path, "rb") as fh:
            src_data = fh.read()
    if os.path.isfile(dst_path):
        with open(dst_path, "rb") as fh:
            if fh.read() == src_data:
                return False
    os.makedirs(os.path.dirname(dst_path), exist_ok=True)
    with open(dst_path, "wb") as fh:
        fh.write(src_data)
    return True


def _patch_pairs(
    filepath: str,
    pairs: Sequence[Tuple[str, str]],
    label: str,
    marker: str = "",
    patch_file_eol: Optional[Callable[[str, str, str, str], bool]] = None,
) -> bool:
    """Apply the first matching (anchor, replacement) pair with EOL preservation and 2-pass idempotency."""
    if not os.path.isfile(filepath):
        return False
    norm, eol = _read_norm(filepath)
    if marker and marker in norm:
        return False
    for anchor, replacement in pairs:
        anchor_norm = anchor.replace("\r\n", "\n")
        repl_norm = replacement.replace("\r\n", "\n")
        if repl_norm and repl_norm in norm:
            return False
        if anchor_norm in norm:
            if patch_file_eol is not None:
                return bool(patch_file_eol(filepath, anchor, replacement, label))
            new_norm = norm.replace(anchor_norm, repl_norm, 1)
            return _write_if_changed(filepath, norm, new_norm, eol)
    if patch_file_eol is not None and pairs:
        return bool(patch_file_eol(filepath, pairs[0][0], pairs[0][1], label))
    raise RuntimeError(f"cg34_guides_patches: anchor missing for {label} in {filepath}")


def sync_guide_templates(
    repo_path: str,
    root_dir: Optional[str] = None,
    include_updated: bool = True,
) -> List[str]:
    """Copy guide Java templates from scripts/templates/ into Telegram-Src/.../org/telegram/ui/ if changed."""
    base = root_dir or _default_root_dir()
    template_dir = os.path.join(base, "scripts", "templates")
    ui_dest_dir = os.path.join(repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "ui")
    os.makedirs(ui_dest_dir, exist_ok=True)

    names = list(GUIDE_TEMPLATE_FILES)
    if include_updated:
        names.extend(UPDATED_TEMPLATE_FILES)

    synced: List[str] = []
    for name in names:
        src = os.path.join(template_dir, name)
        if not os.path.isfile(src):
            raise FileNotFoundError(f"cg34_guides_patches: missing template {src}")
        dst = os.path.join(ui_dest_dir, name)
        if _sync_bytes_if_changed(src, dst):
            synced.append(name)
    return synced


def patch_proxy_list_activity(repo_path: str, patch_file_eol=None) -> bool:
    """Wire '?' guide button (R.drawable.msg_info) and live spotlight row tags into ProxyListActivity.java."""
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

    # 1. Declare menu item constant
    changed |= _patch_pairs(
        path,
        [
            (
                "    private static final int MENU_SHARE = 1;",
                "    private static final int MENU_SHARE = 1;\n"
                "    private static final int COLGRAM_MENU_GUIDE = 94;",
            ),
        ],
        "ProxyListActivity declare COLGRAM_MENU_GUIDE constant (CG34)",
        marker="private static final int COLGRAM_MENU_GUIDE = 94;",
        patch_file_eol=patch_file_eol,
    )

    # 2. Add '?' guide action button in ActionBar / SimpleActionBar menu (no opaque chrome over glass)
    changed |= _patch_pairs(
        path,
        [
            (
                '        simpleActionBar.setTitle(ColgramSubscriptionControls.label("Настройки подключения", "Connection Settings"));',
                '        simpleActionBar.setTitle(ColgramSubscriptionControls.label("Настройки подключения", "Connection Settings"));\n'
                "        // COLGRAM_PROXY_GUIDE_MENU = 1\n"
                "        org.telegram.ui.ActionBar.SimpleActionBarMenu colgramGuideMenu = simpleActionBar.getMenu() != null ? simpleActionBar.getMenu() : simpleActionBar.createMenu();\n"
                "        org.telegram.ui.ActionBar.SimpleActionBarMenuItem colgramGuideBtn = colgramGuideMenu.addItem(COLGRAM_MENU_GUIDE, R.drawable.msg_info);\n"
                '        colgramGuideBtn.setContentDescription(ColgramSubscriptionControls.label("Интерактивный гайд", "Interactive Guide"));\n'
                '        colgramGuideBtn.setTag(ColgramSpotlightOverlay.TAG_GUIDE_KEY, "guide_vpn_help");',
            ),
            (
                "        ColgramMenuChrome.styleActionBar(actionBar);",
                "        ColgramMenuChrome.styleActionBar(actionBar);\n"
                "        // COLGRAM_PROXY_GUIDE_MENU = 1\n"
                "        org.telegram.ui.ActionBar.ActionBarMenuItem colgramGuideBtn = actionBar.createMenu().addItem(COLGRAM_MENU_GUIDE, R.drawable.msg_info);\n"
                "        colgramGuideBtn.setContentDescription(ColgramSubscriptionControls.label(\"Интерактивный гайд\", \"Interactive Guide\"));\n"
                "        colgramGuideBtn.setTag(ColgramSpotlightOverlay.TAG_GUIDE_KEY, \"guide_vpn_help\");",
            ),
        ],
        "ProxyListActivity add '?' guide menu item (CG34)",
        marker="// COLGRAM_PROXY_GUIDE_MENU = 1",
        patch_file_eol=patch_file_eol,
    )

    # 3. Dispatch click on COLGRAM_MENU_GUIDE to ColgramGuideSheet.showGuide(..., GUIDE_VPN)
    changed |= _patch_pairs(
        path,
        [
            (
                "                    case MENU_DELETE:",
                "                    case COLGRAM_MENU_GUIDE:\n"
                "                        ColgramGuideSheet.showGuide(ProxyListActivity.this, ColgramGuideSheet.GUIDE_VPN);\n"
                "                        break;\n"
                "                    case MENU_DELETE:",
            ),
        ],
        "ProxyListActivity handle COLGRAM_MENU_GUIDE click (CG34)",
        marker="case COLGRAM_MENU_GUIDE:",
        patch_file_eol=patch_file_eol,
    )

    # 4. Bind/clear keyed spotlight tags at entry of ListAdapter.onBindViewHolder (disjoint from row switch bodies)
    changed |= _patch_pairs(
        path,
        [
            (
                "        @Override\n"
                "        public void onBindViewHolder(RecyclerView.ViewHolder holder, int position) {\n"
                "            switch (holder.getItemViewType()) {",
                "        @Override\n"
                "        public void onBindViewHolder(RecyclerView.ViewHolder holder, int position) {\n"
                "            // COLGRAM_PROXY_GUIDE_TAGS = 1\n"
                "            String colgramGuideTag = null;\n"
                "            if (position == colgramDpiRow) colgramGuideTag = \"guide_vpn_local\";\n"
                "            else if (position == colgramSystemDpiRow) colgramGuideTag = \"guide_vpn_system\";\n"
                "            else if (position == colgramSubscriptionImportRow) colgramGuideTag = \"guide_vpn_sub_import\";\n"
                "            else if (position == callsRow) colgramGuideTag = \"guide_vpn_calls\";\n"
                "            else if (position == useProxyRow) colgramGuideTag = \"guide_vpn_proxy\";\n"
                "            else if (position == warpRow) colgramGuideTag = \"guide_vpn_warp\";\n"
                "            holder.itemView.setTag(ColgramSpotlightOverlay.TAG_GUIDE_KEY, colgramGuideTag);\n"
                "            switch (holder.getItemViewType()) {",
            ),
        ],
        "ProxyListActivity bind spotlight row tags (CG34)",
        marker="// COLGRAM_PROXY_GUIDE_TAGS = 1",
        patch_file_eol=patch_file_eol,
    )

    return changed


def apply_cg34_guides_patches(
    repo_path: str,
    patch_file_eol=None,
    root_dir: Optional[str] = None,
) -> None:
    sync_guide_templates(repo_path, root_dir=root_dir, include_updated=True)
    patch_proxy_list_activity(repo_path, patch_file_eol=patch_file_eol)


apply = apply_cg34_guides_patches
