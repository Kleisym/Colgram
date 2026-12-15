"""CG24 Modular Mini-App Floating Persistence & Traffic/Data-Saver Patches."""
from __future__ import annotations

import os
from typing import Callable, Optional, Sequence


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
    filepath: str,
    anchors: Sequence[str],
    replacement: str,
    label: str,
    eol_patch_fn: Optional[Callable[[str, str, str, str], bool]] = None,
    marker: str | Sequence[str] = "",
) -> bool:
    """Apply an EOL-preserving, 2-pass idempotent, mtime-safe replacement."""
    if not os.path.isfile(filepath):
        return False
    norm, eol = _read_norm(filepath)
    repl_norm = replacement.replace("\r\n", "\n")
    marker_hit = (
        any(m in norm for m in marker)
        if isinstance(marker, (tuple, list))
        else bool(marker and marker in norm)
    )
    if marker_hit or (repl_norm and repl_norm in norm):
        return False
    for anchor in anchors:
        anchor_norm = anchor.replace("\r\n", "\n")
        if anchor_norm in norm:
            if eol_patch_fn is not None:
                return bool(eol_patch_fn(filepath, anchor, replacement, label))
            new_norm = norm.replace(anchor_norm, repl_norm, 1)
            return _write_if_changed(filepath, norm, new_norm, eol)
    if eol_patch_fn is not None and anchors:
        return bool(eol_patch_fn(filepath, anchors[0], replacement, label))
    raise RuntimeError(f"cg24_miniapp_traffic_patches: anchor missing for {label} in {filepath}")


def _patch_bot_web_view_sheet(repo_path: str, eol_patch_fn=None) -> None:
    path = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "bots", "BotWebViewSheet.java"
    )
    if not os.path.isfile(path):
        return

    # 1. Expose isColgramFloatingPinned() & guarantee colgramFloatingWindow field declaration
    _patch_eol_variants(
        path,
        [
            """    private org.telegram.ui.ColgramFloatWindowManager.FloatWindow colgramFloatingWindow;
    private org.telegram.messenger.pip.PipSource colgramPipSource;""",
            """    private org.telegram.messenger.pip.PipSource colgramPipSource;""",
        ],
        """    public boolean isColgramFloatingPinned() {
        return colgramFloatingWindow != null;
    }

    private org.telegram.ui.ColgramFloatWindowManager.FloatWindow colgramFloatingWindow;
    private org.telegram.messenger.pip.PipSource colgramPipSource;""",
        "BotWebViewSheet add isColgramFloatingPinned helper and field",
        eol_patch_fn=eol_patch_fn,
        marker="public boolean isColgramFloatingPinned()",
    )

    # 2. Remove pinned sheet from activeSheets so entering Archive/other fragments never dismisses floating mini-apps
    _patch_eol_variants(
        path,
        [
            """            if (floatWindow != null) {
                colgramFloatingWindow = floatWindow;
                hide();""",
        ],
        """            if (floatWindow != null) {
                colgramFloatingWindow = floatWindow;
                hide();
                activeSheets.remove(this);""",
        "BotWebViewSheet detach pinned floating window from activeSheets",
        eol_patch_fn=eol_patch_fn,
        marker="colgramFloatingWindow = floatWindow;\n                hide();\n                activeSheets.remove(this);",
    )

    # 3. Ensure restoring from floating window guards against dying Activity and requests layout cleanly
    _patch_eol_variants(
        path,
        [
            """                                        if (!dismissed) {
                                            show();
                                            if (windowView != null) {
                                                windowView.requestLayout();
                                            }
                                            webViewContainer.invalidateViewPortHeight(true, true);
                                        }""",
            """                                        if (!dismissed) {
                                            show();
                                            webViewContainer.invalidateViewPortHeight(true, true);
                                        }""",
        ],
        """                                        if (!dismissed) {
                                            android.app.Activity restoreAct = AndroidUtilities.findActivity(getContext());
                                            if (restoreAct == null || restoreAct.isFinishing() || restoreAct.isDestroyed()) {
                                                dismiss(false, null);
                                                return;
                                            }
                                            show();
                                            if (windowView != null) {
                                                windowView.requestLayout();
                                            }
                                            webViewContainer.invalidateViewPortHeight(true, true);
                                        }""",
        "BotWebViewSheet guard restore on finishing/destroyed Activity and requestLayout",
        eol_patch_fn=eol_patch_fn,
        marker="if (restoreAct == null || restoreAct.isFinishing() || restoreAct.isDestroyed()) {\n                                                dismiss(false, null);\n                                                return;\n                                            }\n                                            show();\n                                            if (windowView != null) {\n                                                windowView.requestLayout();\n                                            }\n                                            webViewContainer.invalidateViewPortHeight(true, true);",
    )

    # 4. Ensure dismiss(boolean, Runnable) tears down colgramFloatingWindow cleanly on explicit close
    _patch_eol_variants(
        path,
        [
            """    public void dismiss(boolean intoTabs, Runnable callback) {
        if (dismissed) {
            return;
        }
        if (onVerifiedAge != null) {""",
        ],
        """    public void dismiss(boolean intoTabs, Runnable callback) {
        if (dismissed) {
            return;
        }
        if (colgramFloatingWindow != null) {
            org.telegram.ui.ColgramFloatWindowManager.FloatWindow fw = colgramFloatingWindow;
            colgramFloatingWindow = null;
            fw.closeKeepingContent();
            colgramRestorePipMiniAppView();
        }
        if (onVerifiedAge != null) {""",
        "BotWebViewSheet tear down colgramFloatingWindow on explicit dismiss",
        eol_patch_fn=eol_patch_fn,
        marker="fw.closeKeepingContent();",
    )


def _patch_launch_activity(repo_path: str, eol_patch_fn=None) -> None:
    path = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "LaunchActivity.java"
    )
    if not os.path.isfile(path):
        return

    # 1. dismissAllWeb(): skip floating pinned mini-apps
    _patch_eol_variants(
        path,
        [
            """        final ArrayList<BotWebViewSheet> botSheets = new ArrayList<>();
        for (BotWebViewSheet sheet : BotWebViewSheet.activeSheets)
            botSheets.add(sheet);
        for (BotWebViewSheet sheet : botSheets)
            sheet.dismiss(true);""",
        ],
        """        final ArrayList<BotWebViewSheet> botSheets = new ArrayList<>();
        for (BotWebViewSheet sheet : BotWebViewSheet.activeSheets) {
            if (sheet != null && !sheet.isColgramFloatingPinned()) {
                botSheets.add(sheet);
            }
        }
        for (BotWebViewSheet sheet : botSheets)
            sheet.dismiss(true);""",
        "LaunchActivity.dismissAllWeb skip pinned floating mini-apps",
        eol_patch_fn=eol_patch_fn,
        marker="if (sheet != null && !sheet.isColgramFloatingPinned()) {\n                botSheets.add(sheet);",
    )

    # 2. checkNavigationBarColor(): do not let hidden pinned mini-apps override host nav bar color
    _patch_eol_variants(
        path,
        [
            """                for (BotWebViewSheet sheet : BotWebViewSheet.activeSheets) {
                    color = sheet.getNavigationBarColor(color);
                    mode = 0;
                }""",
        ],
        """                for (BotWebViewSheet sheet : BotWebViewSheet.activeSheets) {
                    if (sheet != null && sheet.isColgramFloatingPinned()) {
                        continue;
                    }
                    color = sheet.getNavigationBarColor(color);
                    mode = 0;
                }""",
        "LaunchActivity.checkNavigationBarColor skip pinned floating mini-apps",
        eol_patch_fn=eol_patch_fn,
        marker="if (sheet != null && sheet.isColgramFloatingPinned()) {\n                        continue;\n                    }",
    )

    # 3. onDestroy(): close all floating windows on finish AND unconditionally detach overlays bound to dying Activity
    norm, _eol = _read_norm(path)
    if "org.telegram.ui.ColgramFloatWindowManager.closeForActivity(this);" not in norm:
        if "ColgramGlobalOrbController.getInstance().detachIfHost(this);" in norm:
            _patch_eol_variants(
                path,
                [
                    """        if (ColgramGlobalOrbController.getInstance() != null) {
            ColgramGlobalOrbController.getInstance().detachIfHost(this);
        }
        if (isFinishing()) {
            org.telegram.ui.ColgramFloatWindowManager.closeAll();
        }
        isActive = false;""",
                    """        if (ColgramGlobalOrbController.getInstance() != null) {
            ColgramGlobalOrbController.getInstance().detachIfHost(this);
        }
        isActive = false;""",
                ],
                """        if (ColgramGlobalOrbController.getInstance() != null) {
            ColgramGlobalOrbController.getInstance().detachIfHost(this);
        }
        if (isFinishing()) {
            org.telegram.ui.ColgramFloatWindowManager.closeAll();
        } else {
            org.telegram.ui.ColgramFloatWindowManager.closeForActivity(this);
        }
        isActive = false;""",
                "LaunchActivity.onDestroy close floating overlays bound to dying Activity",
                eol_patch_fn=eol_patch_fn,
                marker="org.telegram.ui.ColgramFloatWindowManager.closeForActivity(this);",
            )
        else:
            _patch_eol_variants(
                path,
                [
                    """    @Override
    protected void onDestroy() {
        isActive = false;""",
                ],
                """    @Override
    protected void onDestroy() {
        if (isFinishing()) {
            org.telegram.ui.ColgramFloatWindowManager.closeAll();
        } else {
            org.telegram.ui.ColgramFloatWindowManager.closeForActivity(this);
        }
        isActive = false;""",
                "LaunchActivity.onDestroy close floating overlays bound to dying Activity",
                eol_patch_fn=eol_patch_fn,
                marker="org.telegram.ui.ColgramFloatWindowManager.closeForActivity(this);",
            )


def _patch_bottom_sheet_tabs_overlay(repo_path: str, eol_patch_fn=None) -> None:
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
        "BottomSheetTabsOverlay.java",
    )
    if not os.path.isfile(path):
        return

    _patch_eol_variants(
        path,
        [
            """        if (!BotWebViewSheet.activeSheets.isEmpty()) {
            final HashSet<BotWebViewSheet> set = new HashSet<>(BotWebViewSheet.activeSheets);
            for (BotWebViewSheet sheet : set) {
                sheet.dismiss(true);
            }
            AndroidUtilities.runOnUIThread(this::openTabsView, 100);
            return;
        }""",
        ],
        """        if (!BotWebViewSheet.activeSheets.isEmpty()) {
            boolean dismissedAny = false;
            final HashSet<BotWebViewSheet> set = new HashSet<>(BotWebViewSheet.activeSheets);
            for (BotWebViewSheet sheet : set) {
                if (sheet != null && !sheet.isColgramFloatingPinned()) {
                    sheet.dismiss(true);
                    dismissedAny = true;
                }
            }
            if (dismissedAny) {
                AndroidUtilities.runOnUIThread(this::openTabsView, 100);
                return;
            }
        }""",
        "BottomSheetTabsOverlay.openTabsView skip pinned floating mini-apps and prevent 100ms loop",
        eol_patch_fn=eol_patch_fn,
        marker="boolean dismissedAny = false;",
    )


def _patch_download_controller(repo_path: str, eol_patch_fn=None) -> None:
    path = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger", "DownloadController.java"
    )
    if not os.path.isfile(path):
        return

    # 1. Data-saver guard for metered auto-downloads
    _patch_eol_variants(
        path,
        [
            """    private boolean isColgramAutoDownloadSizeOrPolicyBlocked(String fileName, String mimeType, long size) {
        org.colgram.core.ColgramShieldConfig.init(ApplicationLoader.applicationContext);
        boolean isWifi = ApplicationLoader.getAutodownloadNetworkType() == StatsController.TYPE_WIFI;
        long capBytes = org.colgram.core.ColgramShieldConfig.isStorageCapEnabled()
                ? org.colgram.core.ColgramShieldConfig.getStorageHardCapBytes() : 0L;
        return org.colgram.core.ColgramFileSafetyPolicy.shouldBlockAutoDownload(
                fileName, mimeType, size, isWifi, capBytes);
    }""",
        ],
        """    private boolean isColgramAutoDownloadSizeOrPolicyBlocked(String fileName, String mimeType, long size) {
        org.colgram.core.ColgramShieldConfig.init(ApplicationLoader.applicationContext);
        boolean isWifi = ApplicationLoader.getAutodownloadNetworkType() == StatsController.TYPE_WIFI;
        if (!isWifi && org.colgram.core.ColgramShieldConfig.isDataSaverModeEnabled()) {
            return true;
        }
        long capBytes = org.colgram.core.ColgramShieldConfig.isStorageCapEnabled()
                ? org.colgram.core.ColgramShieldConfig.getStorageHardCapBytes() : 0L;
        return org.colgram.core.ColgramFileSafetyPolicy.shouldBlockAutoDownload(
                fileName, mimeType, size, isWifi, capBytes);
    }""",
        "DownloadController data-saver guard on metered auto-downloads",
        eol_patch_fn=eol_patch_fn,
        marker=(
            "if (!isWifi && org.colgram.core.ColgramShieldConfig.isDataSaverModeEnabled())",
            "// colgram-cg44-strict-saver-dl",
        ),
    )

    # 2. Gate TYPE_STORY in canDownloadMedia(MessageObject)
    _patch_eol_variants(
        path,
        [
            """    public boolean canDownloadMedia(MessageObject messageObject) {
        if (isColgramAutoDownloadBlocked(messageObject, -1L)) {
            return false;
        }
        if (messageObject.type == MessageObject.TYPE_STORY) {
            if (!SharedConfig.isAutoplayVideo()) return false;
            TLRPC.TL_messageMediaStory mediaStory = (TLRPC.TL_messageMediaStory) MessageObject.getMedia(messageObject);
            TL_stories.StoryItem storyItem = mediaStory.storyItem;
            if (storyItem == null || storyItem.media == null || storyItem.media.document == null || !storyItem.isPublic) {
                return false;
            }
            return true;
        }""",
            """    public boolean canDownloadMedia(MessageObject messageObject) {
        if (messageObject.type == MessageObject.TYPE_STORY) {
            if (!SharedConfig.isAutoplayVideo()) return false;
            TLRPC.TL_messageMediaStory mediaStory = (TLRPC.TL_messageMediaStory) MessageObject.getMedia(messageObject);
            TL_stories.StoryItem storyItem = mediaStory.storyItem;
            if (storyItem == null || storyItem.media == null || storyItem.media.document == null || !storyItem.isPublic) {
                return false;
            }
            return true;
        }""",
        ],
        """    public boolean canDownloadMedia(MessageObject messageObject) {
        if (isColgramAutoDownloadBlocked(messageObject, -1L)) {
            return false;
        }
        if (messageObject.type == MessageObject.TYPE_STORY) {
            if (!SharedConfig.isAutoplayVideo() || !canPreloadStories()) return false;
            TLRPC.TL_messageMediaStory mediaStory = (TLRPC.TL_messageMediaStory) MessageObject.getMedia(messageObject);
            TL_stories.StoryItem storyItem = mediaStory.storyItem;
            if (storyItem == null || storyItem.media == null || storyItem.media.document == null || !storyItem.isPublic) {
                return false;
            }
            return canDownloadMedia(AUTODOWNLOAD_TYPE_VIDEO, storyItem.media.document.size);
        }""",
        "DownloadController.canDownloadMedia gate TYPE_STORY on presets and data saver",
        eol_patch_fn=eol_patch_fn,
        marker="return canDownloadMedia(AUTODOWNLOAD_TYPE_VIDEO, storyItem.media.document.size);",
    )

    # 3. Gate TYPE_STORY in canDownloadMediaType(MessageObject)
    _patch_eol_variants(
        path,
        [
            """    public int canDownloadMediaType(MessageObject messageObject) {
        if (isColgramAutoDownloadBlocked(messageObject, -1L)) {
            return 0;
        }
        if (messageObject.type == MessageObject.TYPE_STORY) {
            if (!SharedConfig.isAutoplayVideo()) return 0;
            TLRPC.TL_messageMediaStory mediaStory = (TLRPC.TL_messageMediaStory) MessageObject.getMedia(messageObject);
            TL_stories.StoryItem storyItem = mediaStory.storyItem;
            if (storyItem == null || storyItem.media == null || storyItem.media.document == null || !storyItem.isPublic) {
                return 0;
            }
            return 2;
        }""",
            """    public int canDownloadMediaType(MessageObject messageObject) {
        if (messageObject.type == MessageObject.TYPE_STORY) {
            if (!SharedConfig.isAutoplayVideo()) return 0;
            TLRPC.TL_messageMediaStory mediaStory = (TLRPC.TL_messageMediaStory) MessageObject.getMedia(messageObject);
            TL_stories.StoryItem storyItem = mediaStory.storyItem;
            if (storyItem == null || storyItem.media == null || storyItem.media.document == null || !storyItem.isPublic) {
                return 0;
            }
            return 2;
        }""",
        ],
        """    public int canDownloadMediaType(MessageObject messageObject) {
        if (isColgramAutoDownloadBlocked(messageObject, -1L)) {
            return 0;
        }
        if (messageObject.type == MessageObject.TYPE_STORY) {
            if (!SharedConfig.isAutoplayVideo() || !canPreloadStories()) return 0;
            TLRPC.TL_messageMediaStory mediaStory = (TLRPC.TL_messageMediaStory) MessageObject.getMedia(messageObject);
            TL_stories.StoryItem storyItem = mediaStory.storyItem;
            if (storyItem == null || storyItem.media == null || storyItem.media.document == null || !storyItem.isPublic) {
                return 0;
            }
            return canDownloadMedia(AUTODOWNLOAD_TYPE_VIDEO, storyItem.media.document.size) ? 2 : 0;
        }""",
        "DownloadController.canDownloadMediaType(1) gate TYPE_STORY on presets and data saver",
        eol_patch_fn=eol_patch_fn,
        marker="public int canDownloadMediaType(MessageObject messageObject) {\n        if (isColgramAutoDownloadBlocked(messageObject, -1L)) {\n            return 0;\n        }\n        if (messageObject.type == MessageObject.TYPE_STORY) {\n            if (!SharedConfig.isAutoplayVideo() || !canPreloadStories()) return 0;",
    )

    # 4. Gate TYPE_STORY in canDownloadMediaType(MessageObject, long)
    _patch_eol_variants(
        path,
        [
            """    public int canDownloadMediaType(MessageObject messageObject, long overrideSize) {
        if (isColgramAutoDownloadBlocked(messageObject, overrideSize)) {
            return 0;
        }
        if (messageObject.type == MessageObject.TYPE_STORY) {
            if (!SharedConfig.isAutoplayVideo()) return 0;
            TLRPC.TL_messageMediaStory mediaStory = (TLRPC.TL_messageMediaStory) MessageObject.getMedia(messageObject);
            TL_stories.StoryItem storyItem = mediaStory.storyItem;
            if (storyItem == null || storyItem.media == null || storyItem.media.document == null || !storyItem.isPublic) {
                return 0;
            }
            return 2;
        }""",
            """    public int canDownloadMediaType(MessageObject messageObject, long overrideSize) {
        if (messageObject.type == MessageObject.TYPE_STORY) {
            if (!SharedConfig.isAutoplayVideo()) return 0;
            TLRPC.TL_messageMediaStory mediaStory = (TLRPC.TL_messageMediaStory) MessageObject.getMedia(messageObject);
            TL_stories.StoryItem storyItem = mediaStory.storyItem;
            if (storyItem == null || storyItem.media == null || storyItem.media.document == null || !storyItem.isPublic) {
                return 0;
            }
            return 2;
        }""",
        ],
        """    public int canDownloadMediaType(MessageObject messageObject, long overrideSize) {
        if (isColgramAutoDownloadBlocked(messageObject, overrideSize)) {
            return 0;
        }
        if (messageObject.type == MessageObject.TYPE_STORY) {
            if (!SharedConfig.isAutoplayVideo() || !canPreloadStories()) return 0;
            TLRPC.TL_messageMediaStory mediaStory = (TLRPC.TL_messageMediaStory) MessageObject.getMedia(messageObject);
            TL_stories.StoryItem storyItem = mediaStory.storyItem;
            if (storyItem == null || storyItem.media == null || storyItem.media.document == null || !storyItem.isPublic) {
                return 0;
            }
            return canDownloadMedia(AUTODOWNLOAD_TYPE_VIDEO, storyItem.media.document.size) ? 2 : 0;
        }""",
        "DownloadController.canDownloadMediaType(2) gate TYPE_STORY on presets and data saver",
        eol_patch_fn=eol_patch_fn,
        marker="public int canDownloadMediaType(MessageObject messageObject, long overrideSize) {\n        if (isColgramAutoDownloadBlocked(messageObject, overrideSize)) {\n            return 0;\n        }\n        if (messageObject.type == MessageObject.TYPE_STORY) {\n            if (!SharedConfig.isAutoplayVideo() || !canPreloadStories()) return 0;",
    )

    # 5. Gate canPreloadStories() on HideStories, PowerSave, DataSaver, Android RestrictBackgroundStatus, and CG35 TrafficSaver
    _patch_eol_variants(
        path,
        [
            """    public boolean canPreloadStories() {
        Preset preset;""",
        ],
        """    public boolean isColgramStoryTrafficBlocked() {
        android.content.Context ctx = ApplicationLoader.applicationContext;
        org.colgram.core.ColgramShieldConfig.init(ctx);
        if (org.colgram.core.ColgramPremiumConfig.isHideStoriesEnabled()) {
            return true;
        }
        if (org.colgram.core.ColgramShieldConfig.isDataSaverModeEnabled()) {
            return true;
        }
        if (org.colgram.core.ColgramPowerGuard.isPowerSaveMode(ctx)) {
            return true;
        }
        if (ctx != null && android.os.Build.VERSION.SDK_INT >= 24) {
            try {
                android.net.ConnectivityManager cm = (android.net.ConnectivityManager) ctx.getSystemService(android.content.Context.CONNECTIVITY_SERVICE);
                if (cm != null && cm.isActiveNetworkMetered()
                        && cm.getRestrictBackgroundStatus() == android.net.ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED) {
                    return true;
                }
            } catch (Throwable ignored) {}
        }
        org.colgram.core.ColgramTrafficSaver.init(ctx);
        if (org.colgram.core.ColgramTrafficSaver.shouldBlockStoryPreload(
                true, 0L, ApplicationLoader.getAutodownloadNetworkType() == StatsController.TYPE_WIFI)) {
            return true;
        }
        return false;
    }

    public boolean canPreloadStories() {
        if (isColgramStoryTrafficBlocked()) {
            return false;
        }
        Preset preset;""",
        "DownloadController.canPreloadStories gate on hideStories/powerSave/dataSaver/Android Data Saver",
        eol_patch_fn=eol_patch_fn,
        marker="public boolean isColgramStoryTrafficBlocked()",
    )

    # 6. CG35 TrafficSaver story gate upgrade when isColgramStoryTrafficBlocked already exists
    _patch_eol_variants(
        path,
        [
            """                if (cm != null && cm.isActiveNetworkMetered()
                        && cm.getRestrictBackgroundStatus() == android.net.ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED) {
                    return true;
                }
            } catch (Throwable ignored) {}
        }
        return false;
    }

    public boolean canPreloadStories() {""",
        ],
        """                if (cm != null && cm.isActiveNetworkMetered()
                        && cm.getRestrictBackgroundStatus() == android.net.ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED) {
                    return true;
                }
            } catch (Throwable ignored) {}
        }
        org.colgram.core.ColgramTrafficSaver.init(ctx);
        if (org.colgram.core.ColgramTrafficSaver.shouldBlockStoryPreload(
                true, 0L, ApplicationLoader.getAutodownloadNetworkType() == StatsController.TYPE_WIFI)) {
            return true;
        }
        return false;
    }

    public boolean canPreloadStories() {""",
        "DownloadController.isColgramStoryTrafficBlocked wire CG35 ColgramTrafficSaver story gate",
        eol_patch_fn=eol_patch_fn,
        marker="org.colgram.core.ColgramTrafficSaver.shouldBlockStoryPreload(",
    )

    # 7. CG35 TrafficSaver auto-download policy with strict Anti-Delete Media Exemption
    _patch_eol_variants(
        path,
        [
            """        TLRPC.Document doc = messageObject.getDocument();
        String name = doc != null ? FileLoader.getDocumentFileName(doc) : null;
        String mime = doc != null ? doc.mime_type : null;
        long sz = overrideSize >= 0L ? overrideSize : (doc != null ? doc.size : MessageObject.getMessageSize(messageObject.messageOwner));
        return isColgramAutoDownloadSizeOrPolicyBlocked(name, mime, sz);
    }

    private boolean isColgramRawMessageBlocked(TLRPC.Message message, TLRPC.MessageMedia media) {
        if (message == null) {
            return true;
        }
        org.colgram.core.ColgramShieldConfig.init(ApplicationLoader.applicationContext);
        TLRPC.Document doc = media != null ? media.document : MessageObject.getDocument(message);
        String name = doc != null ? FileLoader.getDocumentFileName(doc) : null;
        String mime = doc != null ? doc.mime_type : null;
        long sz = media != null ? MessageObject.getMediaSize(media) : MessageObject.getMessageSize(message);
        return isColgramAutoDownloadSizeOrPolicyBlocked(name, mime, sz);
    }""",
        """        TLRPC.Document doc = messageObject.getDocument();
        String name = doc != null ? FileLoader.getDocumentFileName(doc) : null;
        String mime = doc != null ? doc.mime_type : null;
        long sz = overrideSize >= 0L ? overrideSize : (doc != null ? doc.size : MessageObject.getMessageSize(messageObject.messageOwner));
        org.colgram.core.ColgramTrafficSaver.init(ApplicationLoader.applicationContext);
        boolean colgramWifi = ApplicationLoader.getAutodownloadNetworkType() == StatsController.TYPE_WIFI;
        boolean colgramFg = !ApplicationLoader.mainInterfacePaused && org.colgram.core.ColgramUiBridge.isAppInForeground();
        long colgramDid = messageObject.getDialogId();
        boolean colgramPmOrSmall = colgramDid > 0L
                || (messageObject.messageOwner != null && messageObject.messageOwner.peer_id instanceof TLRPC.TL_peerChat);
        boolean colgramTtl = messageObject.messageOwner != null
                && (messageObject.messageOwner.ttl > 0
                        || (messageObject.messageOwner.media != null && messageObject.messageOwner.media.ttl_seconds > 0));
        boolean colgramAntiDel = org.colgram.core.ColgramConfig.isAntiDeleteEnabled();
        int colgramKind;
        if (messageObject.isVoice()) {
            colgramKind = org.colgram.core.ColgramTrafficSaver.MEDIA_VOICE_AUDIO;
        } else if (messageObject.isRoundVideo()) {
            colgramKind = org.colgram.core.ColgramTrafficSaver.MEDIA_ROUND_VIDEO;
        } else if (messageObject.isGif()) {
            colgramKind = org.colgram.core.ColgramTrafficSaver.MEDIA_GIF;
        } else if (messageObject.isAnimatedSticker() || messageObject.isVideoSticker()) {
            colgramKind = org.colgram.core.ColgramTrafficSaver.MEDIA_GIF;
        } else if (messageObject.isVideo()) {
            colgramKind = org.colgram.core.ColgramTrafficSaver.MEDIA_VIDEO;
        } else if (messageObject.isPhoto()) {
            colgramKind = org.colgram.core.ColgramTrafficSaver.MEDIA_PHOTO;
        } else {
            colgramKind = org.colgram.core.ColgramTrafficSaver.MEDIA_DOCUMENT;
        }
        if (org.colgram.core.ColgramTrafficSaver.shouldBlockAutoDownload(
                colgramKind, sz, colgramWifi, colgramFg, colgramPmOrSmall, colgramTtl, colgramAntiDel)) {
            return true;
        }
        if (org.colgram.core.ColgramTrafficSaver.isExemptForAntiDelete(
                colgramKind, sz, colgramPmOrSmall, colgramTtl, colgramAntiDel)) {
            long capBytes = org.colgram.core.ColgramShieldConfig.isStorageCapEnabled()
                    ? org.colgram.core.ColgramShieldConfig.getStorageHardCapBytes() : 0L;
            return org.colgram.core.ColgramFileSafetyPolicy.shouldBlockAutoDownload(
                    name, mime, sz, colgramWifi, capBytes);
        }
        return isColgramAutoDownloadSizeOrPolicyBlocked(name, mime, sz);
    }

    private boolean isColgramRawMessageBlocked(TLRPC.Message message, TLRPC.MessageMedia media) {
        if (message == null) {
            return true;
        }
        org.colgram.core.ColgramShieldConfig.init(ApplicationLoader.applicationContext);
        TLRPC.Document doc = media != null ? media.document : MessageObject.getDocument(message);
        String name = doc != null ? FileLoader.getDocumentFileName(doc) : null;
        String mime = doc != null ? doc.mime_type : null;
        long sz = media != null ? MessageObject.getMediaSize(media) : MessageObject.getMessageSize(message);
        org.colgram.core.ColgramTrafficSaver.init(ApplicationLoader.applicationContext);
        boolean colgramWifi = ApplicationLoader.getAutodownloadNetworkType() == StatsController.TYPE_WIFI;
        boolean colgramFg = !ApplicationLoader.mainInterfacePaused && org.colgram.core.ColgramUiBridge.isAppInForeground();
        boolean colgramPmOrSmall = message.peer_id instanceof TLRPC.TL_peerUser
                || message.peer_id instanceof TLRPC.TL_peerChat;
        TLRPC.MessageMedia effMedia = media != null ? media : message.media;
        boolean colgramTtl = message.ttl > 0 || (effMedia != null && effMedia.ttl_seconds > 0);
        boolean colgramAntiDel = org.colgram.core.ColgramConfig.isAntiDeleteEnabled();
        int colgramKind;
        if (MessageObject.isVoiceDocument(doc)) {
            colgramKind = org.colgram.core.ColgramTrafficSaver.MEDIA_VOICE_AUDIO;
        } else if (MessageObject.isRoundVideoDocument(doc)) {
            colgramKind = org.colgram.core.ColgramTrafficSaver.MEDIA_ROUND_VIDEO;
        } else if (MessageObject.isGifDocument(doc)) {
            colgramKind = org.colgram.core.ColgramTrafficSaver.MEDIA_GIF;
        } else if ("application/x-tgsticker".equals(mime) || "video/webm".equals(mime)) {
            colgramKind = org.colgram.core.ColgramTrafficSaver.MEDIA_GIF;
        } else if (MessageObject.isVideoDocument(doc)) {
            colgramKind = org.colgram.core.ColgramTrafficSaver.MEDIA_VIDEO;
        } else if (effMedia instanceof TLRPC.TL_messageMediaPhoto) {
            colgramKind = org.colgram.core.ColgramTrafficSaver.MEDIA_PHOTO;
        } else {
            colgramKind = org.colgram.core.ColgramTrafficSaver.MEDIA_DOCUMENT;
        }
        if (org.colgram.core.ColgramTrafficSaver.shouldBlockAutoDownload(
                colgramKind, sz, colgramWifi, colgramFg, colgramPmOrSmall, colgramTtl, colgramAntiDel)) {
            return true;
        }
        if (org.colgram.core.ColgramTrafficSaver.isExemptForAntiDelete(
                colgramKind, sz, colgramPmOrSmall, colgramTtl, colgramAntiDel)) {
            long capBytes = org.colgram.core.ColgramShieldConfig.isStorageCapEnabled()
                    ? org.colgram.core.ColgramShieldConfig.getStorageHardCapBytes() : 0L;
            return org.colgram.core.ColgramFileSafetyPolicy.shouldBlockAutoDownload(
                    name, mime, sz, colgramWifi, capBytes);
        }
        return isColgramAutoDownloadSizeOrPolicyBlocked(name, mime, sz);
    }""",
        ],
        """        TLRPC.Document doc = messageObject.getDocument();
        String name = doc != null ? FileLoader.getDocumentFileName(doc) : null;
        String mime = doc != null ? doc.mime_type : null;
        long sz = overrideSize >= 0L ? overrideSize : (doc != null ? doc.size : MessageObject.getMessageSize(messageObject.messageOwner));
        org.colgram.core.ColgramTrafficSaver.init(ApplicationLoader.applicationContext);
        boolean colgramWifi = ApplicationLoader.getAutodownloadNetworkType() == StatsController.TYPE_WIFI;
        boolean colgramFg = !ApplicationLoader.mainInterfacePaused || org.colgram.core.ColgramUiBridge.isForegroundOrLaunching();
        long colgramDid = messageObject.getDialogId();
        boolean colgramPmOrSmall = colgramDid > 0L
                || (messageObject.messageOwner != null && messageObject.messageOwner.peer_id instanceof TLRPC.TL_peerChat);
        boolean colgramTtl = messageObject.messageOwner != null
                && (messageObject.messageOwner.ttl > 0
                        || (messageObject.messageOwner.media != null && messageObject.messageOwner.media.ttl_seconds > 0));
        boolean colgramAntiDel = org.colgram.core.ColgramConfig.isAntiDeleteEnabled();
        int colgramKind;
        if (messageObject.isVoice()) {
            colgramKind = org.colgram.core.ColgramTrafficSaver.MEDIA_VOICE_AUDIO;
        } else if (messageObject.isRoundVideo()) {
            colgramKind = org.colgram.core.ColgramTrafficSaver.MEDIA_ROUND_VIDEO;
        } else if (messageObject.isGif()) {
            colgramKind = org.colgram.core.ColgramTrafficSaver.MEDIA_GIF;
        } else if (messageObject.isAnimatedSticker() || messageObject.isVideoSticker()) {
            colgramKind = org.colgram.core.ColgramTrafficSaver.MEDIA_STICKER;
        } else if (messageObject.isVideo()) {
            colgramKind = org.colgram.core.ColgramTrafficSaver.MEDIA_VIDEO;
        } else if (messageObject.isPhoto()) {
            colgramKind = org.colgram.core.ColgramTrafficSaver.MEDIA_PHOTO;
        } else {
            colgramKind = org.colgram.core.ColgramTrafficSaver.MEDIA_DOCUMENT;
        }
        if (org.colgram.core.ColgramTrafficSaver.shouldBlockAutoDownload(
                colgramKind, sz, colgramWifi, colgramFg, colgramPmOrSmall, colgramTtl, colgramAntiDel)) {
            return true;
        }
        if (org.colgram.core.ColgramTrafficSaver.isExemptForAntiDelete(
                colgramKind, sz, colgramPmOrSmall, colgramTtl, colgramAntiDel)) {
            long capBytes = org.colgram.core.ColgramShieldConfig.isStorageCapEnabled()
                    ? org.colgram.core.ColgramShieldConfig.getStorageHardCapBytes() : 0L;
            return org.colgram.core.ColgramFileSafetyPolicy.shouldBlockAutoDownload(
                    name, mime, sz, colgramWifi, capBytes);
        }
        return isColgramAutoDownloadSizeOrPolicyBlocked(name, mime, sz);
    }

    private boolean isColgramRawMessageBlocked(TLRPC.Message message, TLRPC.MessageMedia media) {
        if (message == null) {
            return true;
        }
        org.colgram.core.ColgramShieldConfig.init(ApplicationLoader.applicationContext);
        TLRPC.Document doc = media != null ? media.document : MessageObject.getDocument(message);
        String name = doc != null ? FileLoader.getDocumentFileName(doc) : null;
        String mime = doc != null ? doc.mime_type : null;
        long sz = media != null ? MessageObject.getMediaSize(media) : MessageObject.getMessageSize(message);
        org.colgram.core.ColgramTrafficSaver.init(ApplicationLoader.applicationContext);
        boolean colgramWifi = ApplicationLoader.getAutodownloadNetworkType() == StatsController.TYPE_WIFI;
        boolean colgramFg = !ApplicationLoader.mainInterfacePaused || org.colgram.core.ColgramUiBridge.isForegroundOrLaunching();
        boolean colgramPmOrSmall = message.peer_id instanceof TLRPC.TL_peerUser
                || message.peer_id instanceof TLRPC.TL_peerChat;
        TLRPC.MessageMedia effMedia = media != null ? media : message.media;
        boolean colgramTtl = message.ttl > 0 || (effMedia != null && effMedia.ttl_seconds > 0);
        boolean colgramAntiDel = org.colgram.core.ColgramConfig.isAntiDeleteEnabled();
        int colgramKind;
        if (MessageObject.isVoiceDocument(doc)) {
            colgramKind = org.colgram.core.ColgramTrafficSaver.MEDIA_VOICE_AUDIO;
        } else if (MessageObject.isRoundVideoDocument(doc)) {
            colgramKind = org.colgram.core.ColgramTrafficSaver.MEDIA_ROUND_VIDEO;
        } else if (MessageObject.isGifDocument(doc)) {
            colgramKind = org.colgram.core.ColgramTrafficSaver.MEDIA_GIF;
        } else if ("application/x-tgsticker".equals(mime) || "video/webm".equals(mime)) {
            colgramKind = org.colgram.core.ColgramTrafficSaver.MEDIA_STICKER;
        } else if (MessageObject.isVideoDocument(doc)) {
            colgramKind = org.colgram.core.ColgramTrafficSaver.MEDIA_VIDEO;
        } else if (effMedia instanceof TLRPC.TL_messageMediaPhoto) {
            colgramKind = org.colgram.core.ColgramTrafficSaver.MEDIA_PHOTO;
        } else {
            colgramKind = org.colgram.core.ColgramTrafficSaver.MEDIA_DOCUMENT;
        }
        if (org.colgram.core.ColgramTrafficSaver.shouldBlockAutoDownload(
                colgramKind, sz, colgramWifi, colgramFg, colgramPmOrSmall, colgramTtl, colgramAntiDel)) {
            return true;
        }
        if (org.colgram.core.ColgramTrafficSaver.isExemptForAntiDelete(
                colgramKind, sz, colgramPmOrSmall, colgramTtl, colgramAntiDel)) {
            long capBytes = org.colgram.core.ColgramShieldConfig.isStorageCapEnabled()
                    ? org.colgram.core.ColgramShieldConfig.getStorageHardCapBytes() : 0L;
            return org.colgram.core.ColgramFileSafetyPolicy.shouldBlockAutoDownload(
                    name, mime, sz, colgramWifi, capBytes);
        }
        return isColgramAutoDownloadSizeOrPolicyBlocked(name, mime, sz);
    }""",
        "DownloadController wire CG36 ColgramTrafficSaver (never stall visible foreground media/stickers)",
        eol_patch_fn=eol_patch_fn,
        marker="org.colgram.core.ColgramTrafficSaver.MEDIA_STICKER;",
    )


def _patch_stories_controller(repo_path: str, eol_patch_fn=None) -> None:
    path = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "Stories", "StoriesController.java"
    )
    if not os.path.isfile(path):
        return

    _patch_eol_variants(
        path,
        [
            """    private void preloadStory(long dialogId, TL_stories.StoryItem storyItem) {
        if (storyItem.attachPath != null) {
            return;
        }
        boolean canPreloadStories = DownloadController.getInstance(currentAccount).canPreloadStories();""",
        ],
        """    private void preloadStory(long dialogId, TL_stories.StoryItem storyItem) {
        if (storyItem.attachPath != null) {
            return;
        }
        org.colgram.core.ColgramTrafficSaver.init(ApplicationLoader.applicationContext);
        boolean colgramStoryWifi = ApplicationLoader.getAutodownloadNetworkType() == org.telegram.messenger.StatsController.TYPE_WIFI;
        boolean colgramStoryIsVideo = storyItem.media != null && MessageObject.isVideoDocument(storyItem.media.getDocument());
        long colgramStoryBytes = (colgramStoryIsVideo && storyItem.media.getDocument() != null)
                ? storyItem.media.getDocument().size : (512L * 1024L);
        if (org.colgram.core.ColgramTrafficSaver.shouldBlockStoryPreload(colgramStoryIsVideo, colgramStoryBytes, colgramStoryWifi)) {
            return;
        }
        boolean canPreloadStories = DownloadController.getInstance(currentAccount).canPreloadStories();""",
        "StoriesController.preloadStory block and meter story preloads via ColgramTrafficSaver",
        eol_patch_fn=eol_patch_fn,
        marker="org.colgram.core.ColgramTrafficSaver.shouldBlockStoryPreload(colgramStoryIsVideo, colgramStoryBytes, colgramStoryWifi)",
    )

    _patch_eol_variants(
        path,
        [
            """        if (isVideo) {
            TLRPC.PhotoSize size = FileLoader.getClosestPhotoSizeWithSize(storyItem.media.getDocument().thumbs, 1000);
            FileLoader.getInstance(currentAccount).loadFile(storyItem.media.getDocument(), storyItem, FileLoader.PRIORITY_LOW, 1);
            FileLoader.getInstance(currentAccount).loadFile(ImageLocation.getForDocument(size, storyItem.media.getDocument()), storyItem, "jpg", FileLoader.PRIORITY_LOW, 1);
        } else {
            TLRPC.Photo photo = storyItem.media == null ? null : storyItem.media.photo;
            if (photo != null && photo.sizes != null) {
                TLRPC.PhotoSize size = FileLoader.getClosestPhotoSizeWithSize(photo.sizes, Integer.MAX_VALUE);
                FileLoader.getInstance(currentAccount).loadFile(ImageLocation.getForPhoto(size, photo), storyItem, "jpg", FileLoader.PRIORITY_LOW, 1);
            }
        }""",
        ],
        """        if (isVideo) {
            TLRPC.PhotoSize size = FileLoader.getClosestPhotoSizeWithSize(storyItem.media.getDocument().thumbs, 1000);
            FileLoader.getInstance(currentAccount).loadFile(storyItem.media.getDocument(), storyItem, FileLoader.PRIORITY_LOW, 1, true);
            FileLoader.getInstance(currentAccount).loadFile(ImageLocation.getForDocument(size, storyItem.media.getDocument()), storyItem, "jpg", FileLoader.PRIORITY_LOW, 1);
        } else {
            TLRPC.Photo photo = storyItem.media == null ? null : storyItem.media.photo;
            if (photo != null && photo.sizes != null) {
                int maxPhotoSide = org.telegram.messenger.ApplicationLoader.getAutodownloadNetworkType() == org.telegram.messenger.StatsController.TYPE_WIFI ? Integer.MAX_VALUE : 1280;
                TLRPC.PhotoSize size = FileLoader.getClosestPhotoSizeWithSize(photo.sizes, maxPhotoSide);
                FileLoader.getInstance(currentAccount).loadFile(ImageLocation.getForPhoto(size, photo), storyItem, "jpg", FileLoader.PRIORITY_LOW, 1);
            }
        }""",
        "StoriesController.preloadStory route video through auto-download shield and cap cellular photo size",
        eol_patch_fn=eol_patch_fn,
        marker="loadFile(storyItem.media.getDocument(), storyItem, FileLoader.PRIORITY_LOW, 1, true);",
    )


def _patch_file_load_operation(repo_path: str, eol_patch_fn=None) -> None:
    path = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger", "FileLoadOperation.java"
    )
    if not os.path.isfile(path):
        return

    # Disable download boost on roaming, data saver, or video preload while keeping all locked lines verbatim
    _patch_eol_variants(
        path,
        [
            """    private void updateParams() {
        boolean boost = org.colgram.core.ColgramDesignConfig.isDownloadSpeedBoostEnabled();""",
        ],
        """    private void updateParams() {
        int colgramNetType = ApplicationLoader.getAutodownloadNetworkType();
        boolean boost = org.colgram.core.ColgramDesignConfig.isDownloadSpeedBoostEnabled()
                && !isPreloadVideoOperation
                && colgramNetType != StatsController.TYPE_ROAMING
                && !org.colgram.core.ColgramShieldConfig.isDataSaverModeEnabled();""",
        "FileLoadOperation.updateParams disable boost on roaming, data saver, or video preload",
        eol_patch_fn=eol_patch_fn,
        marker="&& !org.colgram.core.ColgramShieldConfig.isDataSaverModeEnabled();",
    )
    _patch_eol_variants(
        path,
        [
            """        boolean experimental = preloadPrefixSize > 0 || MessagesController.getInstance(currentAccount).getfileExperimentalParams;""",
        ],
        """        if (boost && org.colgram.core.ColgramTrafficSaver.shouldSuppressSpeedBoost(
                isPreloadVideoOperation, colgramNetType == StatsController.TYPE_WIFI, priority <= FileLoader.PRIORITY_LOW)) {
            boost = false;
        }
        boolean experimental = preloadPrefixSize > 0 || MessagesController.getInstance(currentAccount).getfileExperimentalParams;""",
        "FileLoadOperation.updateParams suppress speed boost under ColgramTrafficSaver",
        eol_patch_fn=eol_patch_fn,
        marker="org.colgram.core.ColgramTrafficSaver.shouldSuppressSpeedBoost(",
    )
    _patch_eol_variants(
        path,
        [
            """        maxCdnParts = (int) (FileLoader.DEFAULT_MAX_FILE_SIZE / downloadChunkSizeBig);""",
        ],
        """        if (boost && !forceSmallChunk && !colgramWifi && priority > FileLoader.PRIORITY_LOW && !isPreloadVideoOperation) {
            downloadChunkSize = isSmallOrThumbOrAvatar
                    ? (totalBytesCount > 64 * 1024 ? 1024 * 128 : 1024 * 64)
                    : 1024 * 128;
            downloadChunkSizeBig = totalBytesCount >= 1024 * 1024 ? 1024 * 256 : 1024 * 128;
            maxDownloadRequests = 6;
            maxDownloadRequestsBig = 6;
            maxDownloadRequestsAnimation = 6;
        }
        maxCdnParts = (int) (FileLoader.DEFAULT_MAX_FILE_SIZE / downloadChunkSizeBig);""",
        "FileLoadOperation.updateParams accelerate visible foreground cellular photo/video downloads",
        eol_patch_fn=eol_patch_fn,
        marker="downloadChunkSizeBig = totalBytesCount >= 1024 * 1024 ? 1024 * 256 : 1024 * 128;",
    )
    _patch_eol_variants(
        path,
        [
            """        } else if (experimental && !forceSmallChunk) {
            downloadChunkSize = 1024 * 32;
            downloadChunkSizeBig = 1024 * 512;
            maxDownloadRequests = 8;
            maxDownloadRequestsBig = 8;""",
        ],
        """        } else if (experimental && !forceSmallChunk && ApplicationLoader.isConnectedToWiFi()) {
            downloadChunkSize = 1024 * 32;
            downloadChunkSizeBig = 1024 * 512;
            maxDownloadRequests = 8;
            maxDownloadRequestsBig = 8;""",
        "FileLoadOperation.updateParams restrict 512KB/8-req experimental branch to Wi-Fi only",
        eol_patch_fn=eol_patch_fn,
        marker="} else if (experimental && !forceSmallChunk && ApplicationLoader.isConnectedToWiFi()) {",
    )


def _patch_file_loader(repo_path: str, eol_patch_fn=None) -> None:
    path = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger", "FileLoader.java"
    )
    if not os.path.isfile(path):
        return

    norm, _eol = _read_norm(path)
    # 1. Deduplicate redundant low-priority auto-download retries ONLY when the target file
    # already exists non-empty on disk (CG36: never drop missing/evicted files into infinite spinners!)
    if "final boolean isAutoDownload" in norm:
        _patch_eol_variants(
            path,
            [
                """        if (isAutoDownload && !TextUtils.isEmpty(fileName)) {
            long colgramExpectedBytes = document != null ? document.size : locationSize;
            if (org.colgram.core.ColgramTrafficSaver.isDuplicateRecentTransfer(
                    fileName, colgramExpectedBytes, System.currentTimeMillis())) {
                return;
            }
        }
        Runnable runnable = () -> loadFileInternal(document, secureDocument, webDocument, location, imageLocation, parentObject, locationExt, locationSize, priority, null, 0, false, cacheType, isAutoDownload);
        if (cacheType != 10 && !TextUtils.isEmpty(fileName) && !fileName.contains("" + Integer.MIN_VALUE)) {""",
                """        Runnable runnable = () -> loadFileInternal(document, secureDocument, webDocument, location, imageLocation, parentObject, locationExt, locationSize, priority, null, 0, false, cacheType, isAutoDownload);
        if (cacheType != 10 && !TextUtils.isEmpty(fileName) && !fileName.contains("" + Integer.MIN_VALUE)) {""",
            ],
            """        if (isAutoDownload && priority <= PRIORITY_LOW && !TextUtils.isEmpty(fileName)) {
            long colgramExpectedBytes = document != null ? document.size : locationSize;
            File colgramExisting = location != null
                    ? getPathToAttach(location, locationExt, cacheType == 1)
                    : (document != null ? getPathToAttach(document, cacheType == 1) : null);
            boolean colgramOnDisk = colgramExisting != null && colgramExisting.isFile() && colgramExisting.length() > 0L;
            if (colgramOnDisk && org.colgram.core.ColgramTrafficSaver.isDuplicateRecentTransfer(
                    fileName, colgramExpectedBytes, System.currentTimeMillis())) {
                return;
            }
        }
        Runnable runnable = () -> loadFileInternal(document, secureDocument, webDocument, location, imageLocation, parentObject, locationExt, locationSize, priority, null, 0, false, cacheType, isAutoDownload);
        if (cacheType != 10 && !TextUtils.isEmpty(fileName) && !fileName.contains("" + Integer.MIN_VALUE)) {""",
            "FileLoader.loadFile skip duplicate low-priority retries ONLY when non-empty file exists on disk",
            eol_patch_fn=eol_patch_fn,
            marker="boolean colgramOnDisk = colgramExisting != null && colgramExisting.isFile() && colgramExisting.length() > 0L;",
        )

    # 2. Record completed FULL non-empty transfers (never preloads!) & pin Anti-Delete media
    _patch_eol_variants(
        path,
        [
            """                if (parentObject instanceof MessageObject) {
                    MessageObject messageObject = (MessageObject) parentObject;
                    if (document != null && messageObject.putInDownloadsStore) {
                        getDownloadController().onDownloadComplete(messageObject);
                    }
                }

                org.colgram.core.ColgramTrafficSaver.markTransferCompleted(fileName, System.currentTimeMillis());
                if (finalFile != null && finalFile.isFile()
                        && parentObject instanceof MessageObject
                        && org.colgram.core.ColgramConfig.isAntiDeleteEnabled()) {
                    MessageObject colgramMo = (MessageObject) parentObject;
                    long colgramDid = colgramMo.getDialogId();
                    boolean colgramPmOrSmall = colgramDid > 0L
                            || (colgramMo.messageOwner != null && colgramMo.messageOwner.peer_id instanceof TLRPC.TL_peerChat);
                    boolean colgramTtl = colgramMo.messageOwner != null
                            && (colgramMo.messageOwner.ttl > 0
                                    || (colgramMo.messageOwner.media != null && colgramMo.messageOwner.media.ttl_seconds > 0));
                    if ((colgramPmOrSmall || colgramTtl)
                            && finalFile.length() <= org.colgram.core.ColgramTrafficSaver.ANTI_DELETE_MAX_VIDEO_BYTES) {
                        org.colgram.core.ColgramInfiniteStorage.pinAntiDeleteMedia(
                                ApplicationLoader.applicationContext, colgramDid, colgramMo.getId(), finalFile);
                    }
                }
                if (!operation.isPreloadVideoOperation()) {""",
            """                if (parentObject instanceof MessageObject) {
                    MessageObject messageObject = (MessageObject) parentObject;
                    if (document != null && messageObject.putInDownloadsStore) {
                        getDownloadController().onDownloadComplete(messageObject);
                    }
                }

                if (!operation.isPreloadVideoOperation()) {""",
        ],
        """                if (parentObject instanceof MessageObject) {
                    MessageObject messageObject = (MessageObject) parentObject;
                    if (document != null && messageObject.putInDownloadsStore) {
                        getDownloadController().onDownloadComplete(messageObject);
                    }
                }

                if (!operation.isPreloadVideoOperation()
                        && finalFile != null && finalFile.isFile() && finalFile.length() > 0L) {
                    org.colgram.core.ColgramTrafficSaver.markTransferCompleted(fileName, System.currentTimeMillis());
                }
                if (finalFile != null && finalFile.isFile()
                        && parentObject instanceof MessageObject
                        && org.colgram.core.ColgramConfig.isAntiDeleteEnabled()) {
                    MessageObject colgramMo = (MessageObject) parentObject;
                    long colgramDid = colgramMo.getDialogId();
                    boolean colgramPmOrSmall = colgramDid > 0L
                            || (colgramMo.messageOwner != null && colgramMo.messageOwner.peer_id instanceof TLRPC.TL_peerChat);
                    boolean colgramTtl = colgramMo.messageOwner != null
                            && (colgramMo.messageOwner.ttl > 0
                                    || (colgramMo.messageOwner.media != null && colgramMo.messageOwner.media.ttl_seconds > 0));
                    if ((colgramPmOrSmall || colgramTtl)
                            && finalFile.length() <= org.colgram.core.ColgramTrafficSaver.ANTI_DELETE_MAX_VIDEO_BYTES) {
                        org.colgram.core.ColgramInfiniteStorage.pinAntiDeleteMedia(
                                ApplicationLoader.applicationContext, colgramDid, colgramMo.getId(), finalFile);
                    }
                }
                if (!operation.isPreloadVideoOperation()) {""",
        "FileLoader.didFinishLoadingFile record full non-empty transfer and pin Anti-Delete media",
        eol_patch_fn=eol_patch_fn,
        marker="if (!operation.isPreloadVideoOperation()\n                        && finalFile != null && finalFile.isFile() && finalFile.length() > 0L) {\n                    org.colgram.core.ColgramTrafficSaver.markTransferCompleted(",
    )


def apply(repo_path: str, patch_file_fn=None, eol_patch_fn=None) -> None:
    """Apply CG24 mini-app floating persistence and traffic/data-saver patches idempotently."""
    _patch_bot_web_view_sheet(repo_path, eol_patch_fn=eol_patch_fn)
    _patch_launch_activity(repo_path, eol_patch_fn=eol_patch_fn)
    _patch_bottom_sheet_tabs_overlay(repo_path, eol_patch_fn=eol_patch_fn)
    _patch_download_controller(repo_path, eol_patch_fn=eol_patch_fn)
    _patch_stories_controller(repo_path, eol_patch_fn=eol_patch_fn)
    _patch_file_load_operation(repo_path, eol_patch_fn=eol_patch_fn)
    _patch_file_loader(repo_path, eol_patch_fn=eol_patch_fn)
