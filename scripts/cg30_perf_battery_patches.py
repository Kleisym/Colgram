"""CG30 CPU, Rendering, Battery, SpamGuard & Mobile Traffic Patches.

Modular patch script exporting `apply_cg30_perf_battery_patches(repo_path, patch_file_eol=None)`:
1. Theme.java:
   - Remove permanent 60-120 FPS `motionBackgroundDrawable.setIndeterminateAnimation(true)` loop
     from `createDefaultWallpaper()` (keeps crisp static gradient + upstream send-driven motion).
   - Add UI-thread per-provider color cache (`WeakHashMap<ResourcesProvider, SparseIntArray>`
     invalidated on `colgramThemeRevision` / `ColgramDesignConfig.getRevision()`) in
     `getColor(int key, ResourcesProvider provider)` to eliminate per-frame WCAG contrast math.
2. MessagesStorage.java:
   - Remove redundant `ColgramHookHandler.colgramSpamVerdict(...)` duplicate scan in
     `colgramDispatchPlugins()` (unified single-pass + sender-burst verdict now runs inside
     `ColgramNativeColemailerBridge.onIncomingMessage()`). Preserves `apply-patches.py` Pass-2
     marker comment so repeated runs converge cleanly.
3. LiteMode.java:
   - Restore real power-saver flags (`FLAG_ANIMATED_EMOJI_CHAT | FLAG_ANIMATED_STICKERS_CHAT |
     FLAG_AUTOPLAY_GIFS | FLAG_AUTOPLAY_VIDEOS | FLAG_CHAT_BACKGROUND` alongside GPU cosmetics)
     and honor Android OS Battery Saver (`ColgramPowerGuard.isPowerSaveMode(...)`).
4. DialogCell.java:
   - Skip heavy `ColgramAeroStyler.drawDialogRowDecoration(...)` during LiteMode power saver,
     disabled chat-background LiteMode, OS Battery Saver, or active scroll/transition animations.
5. MessagesController.java:
   - Cap cellular visible-dialog emoji prefetch (`colgramPrefetchVisibleDialogsMediaAndEmojis`)
     to 16 docs (down from 64; keeps 64 on Wi-Fi).
   - Cap cellular `colgramTriggerHotMediaPrefetch` strictly to photos <= 256 KB respecting user
     auto-download masks (zero cellular document prefetch; keeps 25 MB docs on Wi-Fi).
"""
from __future__ import annotations

import os


def _read_norm(path: str) -> tuple[str, str]:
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


def _patch_eol_variants(
    path: str,
    anchors: list[str],
    replacement: str,
    label: str,
    patch_file_eol=None,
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
    try:
        import tlgen_migrate as _tlm
    except ImportError:
        from scripts import tlgen_migrate as _tlm
    if _tlm.is_replacement_present(norm, new_norm):
        return False
    for anchor in anchors:
        old_norm = anchor.replace("\r\n", "\n")
        matched = _tlm.find_matching_anchor(norm, old_norm, new_norm)
        if matched is not None:
            m_old, m_new = matched
            if patch_file_eol is not None:
                return bool(patch_file_eol(path, m_old, m_new, label))
            return _write_if_changed(path, norm, norm.replace(m_old, m_new, 1), eol)
    if patch_file_eol is not None:
        return bool(patch_file_eol(path, anchors[-1].replace("\r\n", "\n"), new_norm, label))
    raise RuntimeError(f"cg30_perf_battery_patches: anchor missing for {label} in {path}")


def _patch_theme(repo_path: str, patch_file_eol=None) -> None:
    theme_path = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "ActionBar", "Theme.java"
    )
    if not os.path.isfile(theme_path):
        return

    # 1a. Eliminate permanent 60-120 FPS idle wallpaper burn in createDefaultWallpaper()
    _patch_eol_variants(
        theme_path,
        [
            (
                "        if (!staticThumb) {\n"
                "            motionBackgroundDrawable.setIndeterminateSpeedScale(0.45f);\n"
                "            motionBackgroundDrawable.setIndeterminateAnimation(true);\n"
                "        }"
            ),
            (
                "        if (!staticThumb) {\n"
                "            motionBackgroundDrawable.setIndeterminateAnimation(true);\n"
                "        }"
            ),
        ],
        (
            "        if (!staticThumb) {\n"
            "            // CG30: static resting gradient + upstream event-driven shift on send (eliminates 60-120 FPS idle wallpaper burn).\n"
            "            motionBackgroundDrawable.setIndeterminateAnimation(false);\n"
            "        }"
        ),
        "Theme.createDefaultWallpaper disable permanent indeterminate wallpaper animation loop (CG30)",
        patch_file_eol=patch_file_eol,
        marker="motionBackgroundDrawable.setIndeterminateAnimation(false);",
    )

    # 1b. Opt-in static provider color cache contract on Theme.ResourcesProvider (CG33 P1-4)
    _patch_eol_variants(
        theme_path,
        [
            (
                "        default int getColorOrDefault(int key) {\n"
                "            return getColor(key);\n"
                "        }"
            ),
        ],
        (
            "        default boolean colgramSupportsStaticColorCache() {\n"
            "            return false;\n"
            "        }\n\n"
            "        default int getColorOrDefault(int key) {\n"
            "            return getColor(key);\n"
            "        }"
        ),
        "Theme.ResourcesProvider add opt-in colgramSupportsStaticColorCache() defaulting to false (CG33)",
        patch_file_eol=patch_file_eol,
        marker="default boolean colgramSupportsStaticColorCache()",
    )

    # 1c. UI-thread per-provider color cache (WeakHashMap<ResourcesProvider, SparseIntArray>)
    _patch_eol_variants(
        theme_path,
        [
            "    private static volatile ColgramColorCache colgramColorCache;",
        ],
        (
            "    private static volatile ColgramColorCache colgramColorCache;\n"
            "    private static final java.util.WeakHashMap<ResourcesProvider, SparseIntArray> colgramProviderColorCache =\n"
            "            new java.util.WeakHashMap<>();\n"
            "    private static long colgramProviderCacheThemeRev = -1L;\n"
            "    private static long colgramProviderCacheDesignRev = -1L;\n"
            "    private static boolean colgramProviderCacheCyber = false;\n"
            "    private static int colgramProviderCacheCustomSurf = 0;"
        ),
        "Theme add UI-thread WeakHashMap per-provider color cache fields (CG30)",
        patch_file_eol=patch_file_eol,
        marker="private static final java.util.WeakHashMap<ResourcesProvider, SparseIntArray> colgramProviderColorCache =",
    )

    _theme_norm, _ = _read_norm(theme_path)
    _theme_134_anchor = (
        "    public static int getColor(int key, ResourcesProvider provider) {\n"
        "        if (provider == null) {\n"
        "            return getColor(key);\n"
        "        }\n"
        "        if (org.colgram.core.ColgramConfig.isCyberThemeEnabled()) {\n"
        "            // Delegate to the shared palette so this path and the\n"
        "            // getColor(key, isDefault, ignoreAnimation) wrapper cannot disagree.\n"
        "            int colgramCyberColor = colgramCyberOverride(key);\n"
        "            if (colgramCyberColor != 0) {\n"
        "                return colgramGuard(key, colgramCyberColor, provider);\n"
        "            }\n"
        "        }\n"
        "        if (provider != null) {\n"
        "            if (provider.isCompactMode()) {\n"
        "                final Integer compactColor = getCompactColor(key, provider);\n"
        "                if (compactColor != null) {\n"
        "                    return colgramGuard(key, compactColor, provider);\n"
        "                }\n"
        "            }\n"
        "            int resolved = provider.getColor(key);\n"
        "            if (resolved == 0 && (provider.isDark() || colgramHasDarkSurface())) {\n"
        "                if (colgramNightHasKey(key)) {\n"
        "                    resolved = colgramNightColor(key);\n"
        "                } else if (colgramIsReadableKey(key)) {\n"
        "                    resolved = 0xffffffff;\n"
        "                } else if (colgramLooksLikeBackground(key)) {\n"
        "                    resolved = colgramNightColor(key_windowBackgroundWhite);\n"
        "                }\n"
        "            }\n"
        "            return colgramGuard(key, resolved, provider);\n"
        "        }\n"
        "        return getColor(key);\n"
        "    }"
    )
    _theme_134_guarded_anchor = (
        "    public static int getColor(int key, ResourcesProvider provider) {\n"
        "        if (provider == null || provider.colgramDelegatesToGlobalTheme()) {\n"
        "            return getColor(key);\n"
        "        }\n"
        "        int customSurf = org.colgram.core.ColgramDesignConfig.resolveCustomBaseSurfaceColor();\n"
        "        boolean colgramCyberActive = org.colgram.core.ColgramConfig.isCyberThemeEnabled()\n"
        "                && (customSurf != 0 ? org.colgram.core.ColgramThemePolicy.isDarkColor(customSurf) : provider.isDark());\n"
        "        if (colgramCyberActive) {\n"
        "            // Delegate to the shared palette so this path and the\n"
        "            // getColor(key, isDefault, ignoreAnimation) wrapper cannot disagree.\n"
        "            int colgramCyberColor = colgramCyberOverride(key);\n"
        "            if (colgramCyberColor != 0) {\n"
        "                if (colgramIsScrimOrOverlayBgKey(key)) {\n"
        "                    return colgramCyberColor;\n"
        "                }\n"
        "                return colgramGuard(key, colgramCyberColor, provider);\n"
        "            }\n"
        "        }\n"
        "        if (provider.isCompactMode()) {\n"
        "            final Integer compactColor = getCompactColor(key, provider);\n"
        "            if (compactColor != null) {\n"
        "                return colgramGuard(key, compactColor, provider);\n"
        "            }\n"
        "        }\n"
        "        int resolved = provider.getColor(key);\n"
        "        boolean colgramNeedsGuard = !provider.colgramReturnsGuardedColor();\n"
        "        boolean effectiveDark = customSurf != 0\n"
        "                ? org.colgram.core.ColgramThemePolicy.isDarkColor(customSurf)\n"
        "                : provider.isDark();\n"
        "        if (resolved == 0 && effectiveDark) {\n"
        "            if (colgramNightHasKey(key)) {\n"
        "                resolved = colgramNightColor(key);\n"
        "                colgramNeedsGuard = true;\n"
        "            } else if (colgramIsReadableKey(key)) {\n"
        "                resolved = 0xffffffff;\n"
        "                colgramNeedsGuard = true;\n"
        "            } else if (colgramLooksLikeBackground(key)) {\n"
        "                resolved = colgramNightColor(key_windowBackgroundWhite);\n"
        "                colgramNeedsGuard = true;\n"
        "            }\n"
        "        }\n"
        "        return colgramNeedsGuard ? colgramGuard(key, resolved, provider) : resolved;\n"
        "    }"
    )
    _theme_134_new = (
        "    public static int getColor(int key, ResourcesProvider provider) {\n"
        "        if (provider == null || provider.colgramDelegatesToGlobalTheme()) {\n"
        "            return getColor(key);\n"
        "        }\n"
        "        int customSurf = org.colgram.core.ColgramDesignConfig.resolveCustomBaseSurfaceColor();\n"
        "        boolean colgramCyberEnabled = org.colgram.core.ColgramConfig.isCyberThemeEnabled();\n"
        "        boolean colgramProviderDark = provider.isDark();\n"
        "        boolean colgramCyberActive = colgramCyberEnabled\n"
        "                && (customSurf != 0 ? org.colgram.core.ColgramThemePolicy.isDarkColor(customSurf) : colgramProviderDark);\n"
        "        boolean colgramProviderAlreadyGuarded = provider.colgramReturnsGuardedColor();\n"
        "        boolean colgramCompact = provider.isCompactMode();\n"
        "        boolean colgramUseProviderCache = colgramCanUseUiColorCache()\n"
        "                && animatingColors == null\n"
        "                && !colgramCompact\n"
        "                && !colgramProviderAlreadyGuarded\n"
        "                && provider.colgramSupportsStaticColorCache();\n"
        "        SparseIntArray colgramProviderEntries = null;\n"
        "        int colgramProviderCacheKey = 0;\n"
        "        if (colgramUseProviderCache) {\n"
        "            long themeRev = colgramThemeRevision;\n"
        "            long designRev = org.colgram.core.ColgramDesignConfig.getRevision();\n"
        "            if (colgramProviderCacheThemeRev != themeRev\n"
        "                    || colgramProviderCacheDesignRev != designRev\n"
        "                    || colgramProviderCacheCyber != colgramCyberEnabled\n"
        "                    || colgramProviderCacheCustomSurf != customSurf) {\n"
        "                colgramProviderColorCache.clear();\n"
        "                colgramProviderCacheThemeRev = themeRev;\n"
        "                colgramProviderCacheDesignRev = designRev;\n"
        "                colgramProviderCacheCyber = colgramCyberEnabled;\n"
        "                colgramProviderCacheCustomSurf = customSurf;\n"
        "            }\n"
        "            colgramProviderEntries = colgramProviderColorCache.get(provider);\n"
        "            colgramProviderCacheKey = (key << 1) | (colgramProviderDark ? 1 : 0);\n"
        "            if (colgramProviderEntries != null) {\n"
        "                int cachedIdx = colgramProviderEntries.indexOfKey(colgramProviderCacheKey);\n"
        "                if (cachedIdx >= 0) {\n"
        "                    return colgramProviderEntries.valueAt(cachedIdx);\n"
        "                }\n"
        "            }\n"
        "        }\n"
        "        int colgramFinalColor;\n"
        "        if (colgramCyberActive) {\n"
        "            // Delegate to the shared palette so this path and the\n"
        "            // getColor(key, isDefault, ignoreAnimation) wrapper cannot disagree.\n"
        "            int colgramCyberColor = colgramCyberOverride(key);\n"
        "            if (colgramCyberColor != 0) {\n"
        "                colgramFinalColor = colgramIsScrimOrOverlayBgKey(key)\n"
        "                        ? colgramCyberColor\n"
        "                        : colgramGuard(key, colgramCyberColor, provider);\n"
        "                if (colgramUseProviderCache) {\n"
        "                    if (colgramProviderEntries == null) {\n"
        "                        colgramProviderEntries = new SparseIntArray(64);\n"
        "                        colgramProviderColorCache.put(provider, colgramProviderEntries);\n"
        "                    }\n"
        "                    colgramProviderEntries.put(colgramProviderCacheKey, colgramFinalColor);\n"
        "                }\n"
        "                return colgramFinalColor;\n"
        "            }\n"
        "        }\n"
        "        if (colgramCompact) {\n"
        "            final Integer compactColor = getCompactColor(key, provider);\n"
        "            if (compactColor != null) {\n"
        "                return colgramGuard(key, compactColor, provider);\n"
        "            }\n"
        "        }\n"
        "        int resolved = provider.getColor(key);\n"
        "        boolean colgramNeedsGuard = !colgramProviderAlreadyGuarded;\n"
        "        boolean effectiveDark = customSurf != 0\n"
        "                ? org.colgram.core.ColgramThemePolicy.isDarkColor(customSurf)\n"
        "                : colgramProviderDark;\n"
        "        if (resolved == 0 && effectiveDark) {\n"
        "            if (colgramNightHasKey(key)) {\n"
        "                resolved = colgramNightColor(key);\n"
        "                colgramNeedsGuard = true;\n"
        "            } else if (colgramIsReadableKey(key)) {\n"
        "                resolved = 0xffffffff;\n"
        "                colgramNeedsGuard = true;\n"
        "            } else if (colgramLooksLikeBackground(key)) {\n"
        "                resolved = colgramNightColor(key_windowBackgroundWhite);\n"
        "                colgramNeedsGuard = true;\n"
        "            }\n"
        "        }\n"
        "        colgramFinalColor = colgramNeedsGuard ? colgramGuard(key, resolved, provider) : resolved;\n"
        "        if (colgramUseProviderCache) {\n"
        "            if (colgramProviderEntries == null) {\n"
        "                colgramProviderEntries = new SparseIntArray(64);\n"
        "                colgramProviderColorCache.put(provider, colgramProviderEntries);\n"
        "            }\n"
        "            colgramProviderEntries.put(colgramProviderCacheKey, colgramFinalColor);\n"
        "        }\n"
        "        return colgramFinalColor;\n"
        "    }"
    )
    if _theme_134_anchor in _theme_norm or _theme_134_guarded_anchor in _theme_norm:
        _active_theme_134_anchor = _theme_134_guarded_anchor if _theme_134_guarded_anchor in _theme_norm else _theme_134_anchor
        _patch_eol_variants(
            theme_path,
            [_active_theme_134_anchor],
            _theme_134_new,
            "Theme.getColor(key, provider) gate per-provider cache on opt-in colgramSupportsStaticColorCache (CG33)",
            patch_file_eol=patch_file_eol,
            marker="&& !colgramProviderAlreadyGuarded\n                && provider.colgramSupportsStaticColorCache();",
        )
        return
    _patch_eol_variants(
        theme_path,
        [
            (
                "    public static int getColor(int key, ResourcesProvider provider) {\n"
                "        if (provider == null || provider.colgramDelegatesToGlobalTheme()) {\n"
                "            return getColor(key);\n"
                "        }\n"
                "        int customSurf = org.colgram.core.ColgramDesignConfig.resolveCustomBaseSurfaceColor();\n"
                "        boolean colgramCyberEnabled = org.colgram.core.ColgramConfig.isCyberThemeEnabled();\n"
                "        boolean colgramProviderDark = provider.isDark();\n"
                "        boolean colgramCyberActive = colgramCyberEnabled\n"
                "                && (customSurf != 0 ? org.colgram.core.ColgramThemePolicy.isDarkColor(customSurf) : colgramProviderDark);\n"
                "        boolean colgramProviderAlreadyGuarded = provider.colgramReturnsGuardedColor();\n"
                "        boolean colgramUseProviderCache = colgramCanUseUiColorCache()\n"
                "                && animatingColors == null\n"
                "                && (!colgramProviderAlreadyGuarded || colgramCyberActive);\n"
                "        SparseIntArray colgramProviderEntries = null;\n"
                "        int colgramProviderCacheKey = 0;\n"
                "        if (colgramUseProviderCache) {\n"
                "            long themeRev = colgramThemeRevision;\n"
                "            long designRev = org.colgram.core.ColgramDesignConfig.getRevision();\n"
                "            if (colgramProviderCacheThemeRev != themeRev\n"
                "                    || colgramProviderCacheDesignRev != designRev\n"
                "                    || colgramProviderCacheCyber != colgramCyberEnabled\n"
                "                    || colgramProviderCacheCustomSurf != customSurf) {\n"
                "                colgramProviderColorCache.clear();\n"
                "                colgramProviderCacheThemeRev = themeRev;\n"
                "                colgramProviderCacheDesignRev = designRev;\n"
                "                colgramProviderCacheCyber = colgramCyberEnabled;\n"
                "                colgramProviderCacheCustomSurf = customSurf;\n"
                "            }\n"
                "            colgramProviderEntries = colgramProviderColorCache.get(provider);\n"
                "            colgramProviderCacheKey = (key << 1) | (colgramProviderDark ? 1 : 0);\n"
                "            if (colgramProviderEntries != null) {\n"
                "                int cachedIdx = colgramProviderEntries.indexOfKey(colgramProviderCacheKey);\n"
                "                if (cachedIdx >= 0) {\n"
                "                    return colgramProviderEntries.valueAt(cachedIdx);\n"
                "                }\n"
                "            }\n"
                "        }\n"
                "        int colgramFinalColor;\n"
                "        if (colgramCyberActive) {\n"
                "            // Delegate to the shared palette so this path and the\n"
                "            // getColor(key, isDefault, ignoreAnimation) wrapper cannot disagree.\n"
                "            int colgramCyberColor = colgramCyberOverride(key);\n"
                "            if (colgramCyberColor != 0) {\n"
                "                colgramFinalColor = colgramIsScrimOrOverlayBgKey(key)\n"
                "                        ? colgramCyberColor\n"
                "                        : colgramGuard(key, colgramCyberColor, provider);\n"
                "                if (colgramUseProviderCache) {\n"
                "                    if (colgramProviderEntries == null) {\n"
                "                        colgramProviderEntries = new SparseIntArray(64);\n"
                "                        colgramProviderColorCache.put(provider, colgramProviderEntries);\n"
                "                    }\n"
                "                    colgramProviderEntries.put(colgramProviderCacheKey, colgramFinalColor);\n"
                "                }\n"
                "                return colgramFinalColor;\n"
                "            }\n"
                "        }\n"
                "        int resolved = provider.getColor(key);\n"
                "        boolean colgramNeedsGuard = !provider.colgramReturnsGuardedColor();\n"
                "        boolean effectiveDark = customSurf != 0\n"
                "                ? org.colgram.core.ColgramThemePolicy.isDarkColor(customSurf)\n"
                "                : provider.isDark();\n"
                "        if (resolved == 0 && effectiveDark) {\n"
                "            if (colgramNightHasKey(key)) {\n"
                "                resolved = colgramNightColor(key);\n"
                "                colgramNeedsGuard = true;\n"
                "            } else if (colgramIsReadableKey(key)) {\n"
                "                resolved = 0xffffffff;\n"
                "                colgramNeedsGuard = true;\n"
                "            } else if (colgramLooksLikeBackground(key)) {\n"
                "                resolved = colgramNightColor(key_windowBackgroundWhite);\n"
                "                colgramNeedsGuard = true;\n"
                "            }\n"
                "        }\n"
                "        colgramFinalColor = colgramNeedsGuard ? colgramGuard(key, resolved, provider) : resolved;\n"
                "        if (colgramUseProviderCache) {\n"
                "            if (colgramProviderEntries == null) {\n"
                "                colgramProviderEntries = new SparseIntArray(64);\n"
                "                colgramProviderColorCache.put(provider, colgramProviderEntries);\n"
                "            }\n"
                "            colgramProviderEntries.put(colgramProviderCacheKey, colgramFinalColor);\n"
                "        }\n"
                "        return colgramFinalColor;\n"
                "    }"
            ),
            (
                "    public static int getColor(int key, ResourcesProvider provider) {\n"
                "        if (provider == null || provider.colgramDelegatesToGlobalTheme()) {\n"
                "            return getColor(key);\n"
                "        }\n"
                "        int customSurf = org.colgram.core.ColgramDesignConfig.resolveCustomBaseSurfaceColor();\n"
                "        boolean colgramCyberActive = org.colgram.core.ColgramConfig.isCyberThemeEnabled()\n"
                "                && (customSurf != 0 ? org.colgram.core.ColgramThemePolicy.isDarkColor(customSurf) : provider.isDark());\n"
                "        if (colgramCyberActive) {\n"
                "            // Delegate to the shared palette so this path and the\n"
                "            // getColor(key, isDefault, ignoreAnimation) wrapper cannot disagree.\n"
                "            int colgramCyberColor = colgramCyberOverride(key);\n"
                "            if (colgramCyberColor != 0) {\n"
                "                if (colgramIsScrimOrOverlayBgKey(key)) {\n"
                "                    return colgramCyberColor;\n"
                "                }\n"
                "                return colgramGuard(key, colgramCyberColor, provider);\n"
                "            }\n"
                "        }\n"
                "        int resolved = provider.getColor(key);\n"
                "        boolean colgramNeedsGuard = !provider.colgramReturnsGuardedColor();\n"
                "        boolean effectiveDark = customSurf != 0\n"
                "                ? org.colgram.core.ColgramThemePolicy.isDarkColor(customSurf)\n"
                "                : provider.isDark();\n"
                "        if (resolved == 0 && effectiveDark) {\n"
                "            if (colgramNightHasKey(key)) {\n"
                "                resolved = colgramNightColor(key);\n"
                "                colgramNeedsGuard = true;\n"
                "            } else if (colgramIsReadableKey(key)) {\n"
                "                resolved = 0xffffffff;\n"
                "                colgramNeedsGuard = true;\n"
                "            } else if (colgramLooksLikeBackground(key)) {\n"
                "                resolved = colgramNightColor(key_windowBackgroundWhite);\n"
                "                colgramNeedsGuard = true;\n"
                "            }\n"
                "        }\n"
                "        return colgramNeedsGuard ? colgramGuard(key, resolved, provider) : resolved;\n"
                "    }"
            ),
            (
                "    public static int getColor(int key, ResourcesProvider provider) {\n"
                "        if (provider == null || provider.colgramDelegatesToGlobalTheme()) {\n"
                "            return getColor(key);\n"
                "        }\n"
                "        int customSurf = org.colgram.core.ColgramDesignConfig.resolveCustomBaseSurfaceColor();\n"
                "        boolean colgramCyberActive = org.colgram.core.ColgramConfig.isCyberThemeEnabled()\n"
                "                && (customSurf == 0 || org.colgram.core.ColgramThemePolicy.isDarkColor(customSurf));\n"
                "        if (colgramCyberActive) {\n"
                "            // Delegate to the shared palette so this path and the\n"
                "            // getColor(key, isDefault, ignoreAnimation) wrapper cannot disagree.\n"
                "            int colgramCyberColor = colgramCyberOverride(key);\n"
                "            if (colgramCyberColor != 0) {\n"
                "                if (colgramIsScrimOrOverlayBgKey(key)) {\n"
                "                    return colgramCyberColor;\n"
                "                }\n"
                "                return colgramGuard(key, colgramCyberColor, provider);\n"
                "            }\n"
                "        }\n"
                "        int resolved = provider.getColor(key);\n"
                "        boolean colgramNeedsGuard = !provider.colgramReturnsGuardedColor();\n"
                "        boolean effectiveDark = customSurf != 0\n"
                "                ? org.colgram.core.ColgramThemePolicy.isDarkColor(customSurf)\n"
                "                : (provider.isDark() || colgramHasDarkSurface());\n"
                "        if (resolved == 0 && effectiveDark) {\n"
                "            if (colgramNightHasKey(key)) {\n"
                "                resolved = colgramNightColor(key);\n"
                "                colgramNeedsGuard = true;\n"
                "            } else if (colgramIsReadableKey(key)) {\n"
                "                resolved = 0xffffffff;\n"
                "                colgramNeedsGuard = true;\n"
                "            } else if (colgramLooksLikeBackground(key)) {\n"
                "                resolved = colgramNightColor(key_windowBackgroundWhite);\n"
                "                colgramNeedsGuard = true;\n"
                "            }\n"
                "        }\n"
                "        return colgramNeedsGuard ? colgramGuard(key, resolved, provider) : resolved;\n"
                "    }"
            ),
        ],
        (
            "    public static int getColor(int key, ResourcesProvider provider) {\n"
            "        if (provider == null || provider.colgramDelegatesToGlobalTheme()) {\n"
            "            return getColor(key);\n"
            "        }\n"
            "        int customSurf = org.colgram.core.ColgramDesignConfig.resolveCustomBaseSurfaceColor();\n"
            "        boolean colgramCyberEnabled = org.colgram.core.ColgramConfig.isCyberThemeEnabled();\n"
            "        boolean colgramProviderDark = provider.isDark();\n"
            "        boolean colgramCyberActive = colgramCyberEnabled\n"
            "                && (customSurf != 0 ? org.colgram.core.ColgramThemePolicy.isDarkColor(customSurf) : colgramProviderDark);\n"
            "        boolean colgramProviderAlreadyGuarded = provider.colgramReturnsGuardedColor();\n"
            "        boolean colgramUseProviderCache = colgramCanUseUiColorCache()\n"
            "                && animatingColors == null\n"
            "                && !colgramProviderAlreadyGuarded\n"
            "                && provider.colgramSupportsStaticColorCache();\n"
            "        SparseIntArray colgramProviderEntries = null;\n"
            "        int colgramProviderCacheKey = 0;\n"
            "        if (colgramUseProviderCache) {\n"
            "            long themeRev = colgramThemeRevision;\n"
            "            long designRev = org.colgram.core.ColgramDesignConfig.getRevision();\n"
            "            if (colgramProviderCacheThemeRev != themeRev\n"
            "                    || colgramProviderCacheDesignRev != designRev\n"
            "                    || colgramProviderCacheCyber != colgramCyberEnabled\n"
            "                    || colgramProviderCacheCustomSurf != customSurf) {\n"
            "                colgramProviderColorCache.clear();\n"
            "                colgramProviderCacheThemeRev = themeRev;\n"
            "                colgramProviderCacheDesignRev = designRev;\n"
            "                colgramProviderCacheCyber = colgramCyberEnabled;\n"
            "                colgramProviderCacheCustomSurf = customSurf;\n"
            "            }\n"
            "            colgramProviderEntries = colgramProviderColorCache.get(provider);\n"
            "            colgramProviderCacheKey = (key << 1) | (colgramProviderDark ? 1 : 0);\n"
            "            if (colgramProviderEntries != null) {\n"
            "                int cachedIdx = colgramProviderEntries.indexOfKey(colgramProviderCacheKey);\n"
            "                if (cachedIdx >= 0) {\n"
            "                    return colgramProviderEntries.valueAt(cachedIdx);\n"
            "                }\n"
            "            }\n"
            "        }\n"
            "        int colgramFinalColor;\n"
            "        if (colgramCyberActive) {\n"
            "            // Delegate to the shared palette so this path and the\n"
            "            // getColor(key, isDefault, ignoreAnimation) wrapper cannot disagree.\n"
            "            int colgramCyberColor = colgramCyberOverride(key);\n"
            "            if (colgramCyberColor != 0) {\n"
            "                colgramFinalColor = colgramIsScrimOrOverlayBgKey(key)\n"
            "                        ? colgramCyberColor\n"
            "                        : colgramGuard(key, colgramCyberColor, provider);\n"
            "                if (colgramUseProviderCache) {\n"
            "                    if (colgramProviderEntries == null) {\n"
            "                        colgramProviderEntries = new SparseIntArray(64);\n"
            "                        colgramProviderColorCache.put(provider, colgramProviderEntries);\n"
            "                    }\n"
            "                    colgramProviderEntries.put(colgramProviderCacheKey, colgramFinalColor);\n"
            "                }\n"
            "                return colgramFinalColor;\n"
            "            }\n"
            "        }\n"
            "        int resolved = provider.getColor(key);\n"
            "        boolean colgramNeedsGuard = !provider.colgramReturnsGuardedColor();\n"
            "        boolean effectiveDark = customSurf != 0\n"
            "                ? org.colgram.core.ColgramThemePolicy.isDarkColor(customSurf)\n"
            "                : provider.isDark();\n"
            "        if (resolved == 0 && effectiveDark) {\n"
            "            if (colgramNightHasKey(key)) {\n"
            "                resolved = colgramNightColor(key);\n"
            "                colgramNeedsGuard = true;\n"
            "            } else if (colgramIsReadableKey(key)) {\n"
            "                resolved = 0xffffffff;\n"
            "                colgramNeedsGuard = true;\n"
            "            } else if (colgramLooksLikeBackground(key)) {\n"
            "                resolved = colgramNightColor(key_windowBackgroundWhite);\n"
            "                colgramNeedsGuard = true;\n"
            "            }\n"
            "        }\n"
            "        colgramFinalColor = colgramNeedsGuard ? colgramGuard(key, resolved, provider) : resolved;\n"
            "        if (colgramUseProviderCache) {\n"
            "            if (colgramProviderEntries == null) {\n"
            "                colgramProviderEntries = new SparseIntArray(64);\n"
            "                colgramProviderColorCache.put(provider, colgramProviderEntries);\n"
            "            }\n"
            "            colgramProviderEntries.put(colgramProviderCacheKey, colgramFinalColor);\n"
            "        }\n"
            "        return colgramFinalColor;\n"
            "    }"
        ),
        "Theme.getColor(key, provider) gate per-provider cache on opt-in colgramSupportsStaticColorCache (CG33)",
        patch_file_eol=patch_file_eol,
        marker="&& !colgramProviderAlreadyGuarded\n                && provider.colgramSupportsStaticColorCache();",
    )


def _patch_messages_storage(repo_path: str, patch_file_eol=None) -> None:
    ms_path = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger", "MessagesStorage.java"
    )
    if not os.path.isfile(ms_path):
        return

    # 2. Remove redundant colgramSpamVerdict duplicate scan in colgramDispatchPlugins
    #    (keep the token `colgramSpamVerdict` in a comment so apply-patches.py Pass-2 stays converged).
    _patch_eol_variants(
        ms_path,
        [
            (
                "                if (!colgramIsBotAccount && colgramDialogId < 0 && colgramSender != 0) {\n"
                "                    int colgramVerdict = org.colgram.core.ColgramHookHandler.colgramSpamVerdict(\n"
                "                            currentAccount, colgramDialogId, colgramSender, colgramMessage.message, true);\n"
                "                    if (colgramVerdict >= org.colgram.core.ColgramSpamGuard.VERDICT_MUTE) {\n"
                "                        org.colgram.core.ColgramHookHandler.setNotificationsBlocked(colgramSender, true);\n"
                "                    }\n"
                "                }"
            ),
            (
                "                long colgramSender = colgramMessage.from_id != null\n"
                "                        ? colgramMessage.from_id.user_id : 0L;\n"
                "                if (colgramSender != 0 && colgramSender\n"
                "                        != UserConfig.getInstance(currentAccount).getClientUserId()) {\n"
                "                    int colgramVerdict = org.colgram.core.ColgramHookHandler.colgramSpamVerdict(\n"
                "                            colgramDialogId, colgramSender, colgramMessage.message,\n"
                "                            colgramDialogId < 0);\n"
                "                    if (colgramVerdict >= org.colgram.core.ColgramSpamGuard.VERDICT_MUTE) {\n"
                "                        org.colgram.core.ColgramHookHandler.setNotificationsBlocked(colgramSender, true);\n"
                "                    }\n"
                "                }"
            ),
        ],
        (
            "                // CG30: redundant colgramSpamVerdict duplicate scan removed\n"
            "                // (unified LRU verdict + sender-burst scoring now runs inside ColgramNativeColemailerBridge.onIncomingMessage)."
        ),
        "MessagesStorage.colgramDispatchPlugins remove duplicate colgramSpamVerdict scan (CG30)",
        patch_file_eol=patch_file_eol,
        marker="// CG30: redundant colgramSpamVerdict duplicate scan removed",
    )


def _patch_lite_mode(repo_path: str, patch_file_eol=None) -> None:
    lite_path = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger", "LiteMode.java"
    )
    if not os.path.isfile(lite_path):
        return

    # 3. Restore real power-saver flags and honor OS Battery Saver
    _lite_norm, _ = _read_norm(lite_path)
    _lite_134_anchor = (
        "        if (!ignorePowerSaving) {\n"
        "            if (powerSaverLevel > 0 && isBatteryLow(getBatteryLevel())) {\n"
        "                if (!lastPowerSaverApplied) {\n"
        "                    onPowerSaverApplied(lastPowerSaverApplied = true);\n"
        "                }\n"
        "                // Colgram: keep every feature the user enabled. Only the GPU-heavy\n"
        "                // cosmetics go; ColgramPowerGuard stretches the background radio work.\n"
        "                int colgramPowerSaverMask = FLAG_CHAT_BLUR | FLAG_PARTICLES\n"
        "                        | FLAG_LIQUID_GLASS | FLAG_CHAT_SCALE | FLAG_CHAT_THANOS;\n"
        "                return value & ~colgramPowerSaverMask;\n"
        "            }"
    )
    if _lite_134_anchor in _lite_norm:
        _patch_eol_variants(
            lite_path,
            [_lite_134_anchor],
            (
                "        if (!ignorePowerSaving) {\n"
                "            boolean colgramPowerSaveActive = (powerSaverLevel > 0 && isBatteryLow(getBatteryLevel()))\n"
                "                    || org.colgram.core.ColgramPowerGuard.isPowerSaveMode(ApplicationLoader.applicationContext);\n"
                "            if (colgramPowerSaveActive) {\n"
                "                if (!lastPowerSaverApplied) {\n"
                "                    onPowerSaverApplied(lastPowerSaverApplied = true);\n"
                "                }\n"
                "                // CG30: strip GPU cosmetics plus animated emoji/stickers, autoplay media, and chat background motion.\n"
                "                int colgramPowerSaverMask = FLAG_CHAT_BLUR | FLAG_PARTICLES\n"
                "                        | FLAG_LIQUID_GLASS | FLAG_CHAT_SCALE | FLAG_CHAT_THANOS\n"
                "                        | FLAG_ANIMATED_EMOJI_CHAT | FLAG_ANIMATED_STICKERS_CHAT\n"
                "                        | FLAG_AUTOPLAY_GIFS | FLAG_AUTOPLAY_VIDEOS | FLAG_CHAT_BACKGROUND;\n"
                "                return value & ~colgramPowerSaverMask;\n"
                "            }"
            ),
            "LiteMode.getValue restore real power-saver flags and OS Battery Saver gating (CG30)",
            patch_file_eol=patch_file_eol,
            marker="| FLAG_ANIMATED_EMOJI_CHAT | FLAG_ANIMATED_STICKERS_CHAT",
        )
        return
    _patch_eol_variants(
        lite_path,
        [
            (
                "        if (!ignorePowerSaving && Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {\n"
                "            if (getBatteryLevel() <= powerSaverLevel && powerSaverLevel > 0) {\n"
                "                if (!lastPowerSaverApplied) {\n"
                "                    onPowerSaverApplied(lastPowerSaverApplied = true);\n"
                "                }\n"
                "                // Colgram: keep every feature the user enabled. Only the GPU-heavy\n"
                "                // cosmetics go; ColgramPowerGuard stretches the background radio work.\n"
                "                int colgramPowerSaverMask = FLAG_CHAT_BLUR | FLAG_PARTICLES\n"
                "                        | FLAG_LIQUID_GLASS | FLAG_CHAT_SCALE | FLAG_CHAT_THANOS;\n"
                "                return value & ~colgramPowerSaverMask;\n"
                "            }"
            ),
            (
                "        if (!ignorePowerSaving && Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {\n"
                "            if (getBatteryLevel() <= powerSaverLevel && powerSaverLevel > 0) {\n"
                "                if (!lastPowerSaverApplied) {\n"
                "                    onPowerSaverApplied(lastPowerSaverApplied = true);\n"
                "                }\n"
                "                return PRESET_POWER_SAVER;\n"
                "            }"
            ),
        ],
        (
            "        if (!ignorePowerSaving && Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {\n"
            "            boolean colgramPowerSaveActive = (getBatteryLevel() <= powerSaverLevel && powerSaverLevel > 0)\n"
            "                    || org.colgram.core.ColgramPowerGuard.isPowerSaveMode(ApplicationLoader.applicationContext);\n"
            "            if (colgramPowerSaveActive) {\n"
            "                if (!lastPowerSaverApplied) {\n"
            "                    onPowerSaverApplied(lastPowerSaverApplied = true);\n"
            "                }\n"
            "                // CG30: strip GPU cosmetics plus animated emoji/stickers, autoplay media, and chat background motion.\n"
            "                int colgramPowerSaverMask = FLAG_CHAT_BLUR | FLAG_PARTICLES\n"
            "                        | FLAG_LIQUID_GLASS | FLAG_CHAT_SCALE | FLAG_CHAT_THANOS\n"
            "                        | FLAG_ANIMATED_EMOJI_CHAT | FLAG_ANIMATED_STICKERS_CHAT\n"
            "                        | FLAG_AUTOPLAY_GIFS | FLAG_AUTOPLAY_VIDEOS | FLAG_CHAT_BACKGROUND;\n"
            "                return value & ~colgramPowerSaverMask;\n"
            "            }"
        ),
        "LiteMode.getValue restore real power-saver flags and OS Battery Saver gating (CG30)",
        patch_file_eol=patch_file_eol,
        marker="| FLAG_ANIMATED_EMOJI_CHAT | FLAG_ANIMATED_STICKERS_CHAT",
    )


def _patch_dialog_cell(repo_path: str, patch_file_eol=None) -> None:
    dc_path = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "Cells", "DialogCell.java"
    )
    if not os.path.isfile(dc_path):
        return

    # 4. Skip heavy drawDialogRowDecoration during LiteMode / Power Saver / active scroll animation
    _patch_eol_variants(
        dc_path,
        [
            (
                "        if (currentDialogFolderId == 0 && rightFragmentOpenedProgress < 0.85f && translationX == 0f) {\n"
                "            org.telegram.ui.ColgramAeroStyler.drawDialogRowDecoration("
            ),
        ],
        (
            "        if (currentDialogFolderId == 0 && rightFragmentOpenedProgress < 0.85f && translationX == 0f\n"
            "                && !LiteMode.isPowerSaverApplied()\n"
            "                && LiteMode.isEnabled(LiteMode.FLAG_CHAT_BACKGROUND)\n"
            "                && !org.colgram.core.ColgramPowerGuard.isPowerSaveMode(getContext())\n"
            "                && !org.telegram.messenger.NotificationCenter.getInstance(currentAccount).isAnimationInProgress()) {\n"
            "            org.telegram.ui.ColgramAeroStyler.drawDialogRowDecoration("
        ),
        "DialogCell skip heavy Aero row decoration during LiteMode, Power Saver, or scroll animation (CG30)",
        patch_file_eol=patch_file_eol,
        marker="&& !LiteMode.isPowerSaverApplied()\n                && LiteMode.isEnabled(LiteMode.FLAG_CHAT_BACKGROUND)",
    )


def _patch_messages_controller(repo_path: str, patch_file_eol=None) -> None:
    mc_path = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger", "MessagesController.java"
    )
    if not os.path.isfile(mc_path):
        return

    # 5a. Cap cellular visible-dialog emoji prefetch to 16 docs (64 on Wi-Fi)
    _patch_eol_variants(
        mc_path,
        [
            (
                "            boolean prefetchAvatarsWifi = !org.colgram.core.ColgramDpiBypass.isCellularNetwork();\n"
                "            java.util.HashSet<Long> emojiIds = new java.util.HashSet<>(32);\n"
                "            int limit = Math.min(15, dialogs.size());\n"
                "            for (int i = 0; i < limit; i++) {\n"
                "                TLRPC.Dialog dialog = dialogs.get(i);\n"
                "                if (dialog == null) {\n"
                "                    continue;\n"
                "                }\n"
                "                long did = dialog.id;\n"
                "                TLObject peerObj = null;\n"
                "                if (DialogObject.isUserDialog(did)) {\n"
                "                    TLRPC.User u = getUser(did);\n"
                "                    if (u != null) {\n"
                "                        peerObj = u;\n"
                "                        long statusId = DialogObject.getEmojiStatusDocumentId(u.emoji_status);\n"
                "                        if (statusId != 0 && emojiIds.size() < 64) {\n"
                "                            emojiIds.add(statusId);\n"
                "                        }\n"
                "                    }\n"
                "                } else if (DialogObject.isChatDialog(did)) {\n"
                "                    TLRPC.Chat c = getChat(-did);\n"
                "                    if (c != null) {\n"
                "                        peerObj = c;\n"
                "                        long statusId = DialogObject.getEmojiStatusDocumentId(c.emoji_status);\n"
                "                        if (statusId != 0 && emojiIds.size() < 64) {\n"
                "                            emojiIds.add(statusId);\n"
                "                        }\n"
                "                    }\n"
                "                }\n"
                "                ArrayList<MessageObject> msgs = dialogMessage.get(did);\n"
                "                if (msgs != null && !msgs.isEmpty()) {\n"
                "                    MessageObject topMsg = msgs.get(0);\n"
                "                    if (topMsg != null && topMsg.messageOwner != null && topMsg.messageOwner.entities != null) {\n"
                "                        ArrayList<TLRPC.MessageEntity> entities = topMsg.messageOwner.entities;\n"
                "                        for (int e = 0; e < entities.size() && emojiIds.size() < 64; e++) {"
            ),
        ],
        (
            "            boolean prefetchAvatarsWifi = !org.colgram.core.ColgramDpiBypass.isCellularNetwork();\n"
            "            int colgramMaxEmojiPrefetch = ApplicationLoader.isConnectedToWiFi() ? 64 : 16;\n"
            "            java.util.HashSet<Long> emojiIds = new java.util.HashSet<>(32);\n"
            "            int limit = Math.min(15, dialogs.size());\n"
            "            for (int i = 0; i < limit; i++) {\n"
            "                TLRPC.Dialog dialog = dialogs.get(i);\n"
            "                if (dialog == null) {\n"
            "                    continue;\n"
            "                }\n"
            "                long did = dialog.id;\n"
            "                TLObject peerObj = null;\n"
            "                if (DialogObject.isUserDialog(did)) {\n"
            "                    TLRPC.User u = getUser(did);\n"
            "                    if (u != null) {\n"
            "                        peerObj = u;\n"
            "                        long statusId = DialogObject.getEmojiStatusDocumentId(u.emoji_status);\n"
            "                        if (statusId != 0 && emojiIds.size() < colgramMaxEmojiPrefetch) {\n"
            "                            emojiIds.add(statusId);\n"
            "                        }\n"
            "                    }\n"
            "                } else if (DialogObject.isChatDialog(did)) {\n"
            "                    TLRPC.Chat c = getChat(-did);\n"
            "                    if (c != null) {\n"
            "                        peerObj = c;\n"
            "                        long statusId = DialogObject.getEmojiStatusDocumentId(c.emoji_status);\n"
            "                        if (statusId != 0 && emojiIds.size() < colgramMaxEmojiPrefetch) {\n"
            "                            emojiIds.add(statusId);\n"
            "                        }\n"
            "                    }\n"
            "                }\n"
            "                ArrayList<MessageObject> msgs = dialogMessage.get(did);\n"
            "                if (msgs != null && !msgs.isEmpty()) {\n"
            "                    MessageObject topMsg = msgs.get(0);\n"
            "                    if (topMsg != null && topMsg.messageOwner != null && topMsg.messageOwner.entities != null) {\n"
            "                        ArrayList<TLRPC.MessageEntity> entities = topMsg.messageOwner.entities;\n"
            "                        for (int e = 0; e < entities.size() && emojiIds.size() < colgramMaxEmojiPrefetch; e++) {"
        ),
        "MessagesController.colgramPrefetchVisibleDialogsMediaAndEmojis cap cellular emoji prefetch to 16 (CG30)",
        patch_file_eol=patch_file_eol,
        marker="int colgramMaxEmojiPrefetch = ApplicationLoader.isConnectedToWiFi() ? 64 : 16;",
    )

    # 5b. Cap cellular colgramTriggerHotMediaPrefetch strictly to photos <= 256 KB respecting user auto-download
    _patch_eol_variants(
        mc_path,
        [
            (
                "            final TLRPC.MessageMedia media = parsed;\n"
                "            TLRPC.PhotoSize bestPs = null;\n"
                "            String expectedAttach = null;\n"
                "            if (media.photo != null && media.photo.sizes != null) {\n"
                "                bestPs = FileLoader.getClosestPhotoSizeWithSize(media.photo.sizes, AndroidUtilities.getPhotoSize(), false, null, true);\n"
                "                if (bestPs == null) {\n"
                "                    for (int i = media.photo.sizes.size() - 1; i >= 0; i--) {\n"
                "                        TLRPC.PhotoSize ps = media.photo.sizes.get(i);\n"
                "                        if (ps != null && !(ps instanceof TLRPC.TL_photoStrippedSize) && !(ps instanceof TLRPC.TL_photoPathSize)) {\n"
                "                            bestPs = ps;\n"
                "                            break;\n"
                "                        }\n"
                "                    }\n"
                "                }\n"
                "                if (bestPs != null) expectedAttach = FileLoader.getAttachFileName(bestPs);\n"
                "            } else if (media.document != null) {\n"
                "                long colgramHotCap = ApplicationLoader.getAutodownloadNetworkType() == StatsController.TYPE_WIFI\n"
                "                        ? 25L * 1024L * 1024L : 2L * 1024L * 1024L;\n"
                "                if (media.document.size <= colgramHotCap) {\n"
                "                    expectedAttach = FileLoader.getAttachFileName(media.document);\n"
                "                }\n"
                "            }"
            ),
            (
                "            final TLRPC.MessageMedia media = parsed;\n"
                "            TLRPC.PhotoSize bestPs = null;\n"
                "            String expectedAttach = null;\n"
                "            if (media.photo != null && media.photo.sizes != null) {\n"
                "                bestPs = FileLoader.getClosestPhotoSizeWithSize(media.photo.sizes, AndroidUtilities.getPhotoSize(), false, null, true);\n"
                "                if (bestPs == null) {\n"
                "                    for (int i = media.photo.sizes.size() - 1; i >= 0; i--) {\n"
                "                        TLRPC.PhotoSize ps = media.photo.sizes.get(i);\n"
                "                        if (ps != null && !(ps instanceof TLRPC.TL_photoStrippedSize) && !(ps instanceof TLRPC.TL_photoPathSize)) {\n"
                "                            bestPs = ps;\n"
                "                            break;\n"
                "                        }\n"
                "                    }\n"
                "                }\n"
                "                if (bestPs != null) expectedAttach = FileLoader.getAttachFileName(bestPs);\n"
                "            } else if (media.document != null && media.document.size <= 25L * 1024L * 1024L) {\n"
                "                expectedAttach = FileLoader.getAttachFileName(media.document);\n"
                "            }"
            ),
        ],
        (
            "            final TLRPC.MessageMedia media = parsed;\n"
            "            boolean colgramWifiHot = ApplicationLoader.getAutodownloadNetworkType() == StatsController.TYPE_WIFI;\n"
            "            TLRPC.PhotoSize bestPs = null;\n"
            "            String expectedAttach = null;\n"
            "            if (media.photo != null && media.photo.sizes != null) {\n"
            "                int colgramAutoMask = colgramWifiHot ? -1 : getDownloadController().getAutodownloadMask();\n"
            "                boolean colgramPhotoAutoAllowed = colgramWifiHot\n"
            "                        || (colgramAutoMask != 0 && ((did > 0L ? (colgramAutoMask & 0x0101) : (colgramAutoMask & 0x01010000)) != 0));\n"
            "                if (colgramPhotoAutoAllowed) {\n"
            "                    bestPs = FileLoader.getClosestPhotoSizeWithSize(media.photo.sizes, colgramWifiHot ? AndroidUtilities.getPhotoSize() : 800, false, null, true);\n"
            "                    if (bestPs == null) {\n"
            "                        for (int i = media.photo.sizes.size() - 1; i >= 0; i--) {\n"
            "                            TLRPC.PhotoSize ps = media.photo.sizes.get(i);\n"
            "                            if (ps != null && !(ps instanceof TLRPC.TL_photoStrippedSize) && !(ps instanceof TLRPC.TL_photoPathSize)) {\n"
            "                                bestPs = ps;\n"
            "                                break;\n"
            "                            }\n"
            "                        }\n"
            "                    }\n"
            "                    if (bestPs != null && (colgramWifiHot || (bestPs.size > 0 && bestPs.size <= 256 * 1024))) {\n"
            "                        expectedAttach = FileLoader.getAttachFileName(bestPs);\n"
            "                    }\n"
            "                }\n"
            "            } else if (media.document != null) {\n"
            "                long colgramHotCap = ApplicationLoader.getAutodownloadNetworkType() == StatsController.TYPE_WIFI\n"
            "                        ? 25L * 1024L * 1024L : 0L;\n"
            "                if (colgramHotCap > 0L && media.document.size <= colgramHotCap) {\n"
            "                    expectedAttach = FileLoader.getAttachFileName(media.document);\n"
            "                }\n"
            "            }"
        ),
        "MessagesController.colgramTriggerHotMediaPrefetch cap cellular prefetch to <=256KB photos respecting auto-download (CG30)",
        patch_file_eol=patch_file_eol,
        marker="boolean colgramPhotoAutoAllowed = colgramWifiHot",
    )


def apply_cg30_perf_battery_patches(repo_path: str, patch_file_eol=None) -> None:
    """Apply all CG30 CPU, rendering, battery, SpamGuard, and cellular media hygiene patches."""
    _patch_theme(repo_path, patch_file_eol=patch_file_eol)
    _patch_messages_storage(repo_path, patch_file_eol=patch_file_eol)
    _patch_lite_mode(repo_path, patch_file_eol=patch_file_eol)
    _patch_dialog_cell(repo_path, patch_file_eol=patch_file_eol)
    _patch_messages_controller(repo_path, patch_file_eol=patch_file_eol)
