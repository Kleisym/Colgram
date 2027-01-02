"""CG29 Real-Device Bugfix Patches:
1. ConnectionsManager.java: debounce instant-wake checkConnection() calls (>= 4s cooldown) so
   reconnect bursts never spam native_setNetworkAvailable.
2. MessagesController.java:
   - Fix resetDialogs(true, ...) RPC error wedge (clear resetingDialogs, gettingDifference, and
     setIsUpdating(false) on error with delayed retry instead of hanging forever in "Updating...").
   - Add 35s hung-gettingDifference recovery watchdog in updateTimerProc() that cancels stuck
     getDifference requests and cleanly recovers from ConnectionStateUpdating wedges.
   - Add 2s backoff on loadCurrentState() non-401 error instead of tight recursion.
3. ProxyListActivity.java:
   - Call ColgramProxyManager.hydrateStockProxyListNow() synchronously on onFragmentCreate() and
     onResume() before updateRows(true) so re-entering Connection Settings never resets or hides
     working proxies.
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


def _eol_replace(path: str, old: str, new: str, label: str, eol_patch_fn=None, marker: str = "") -> bool:
    if not os.path.isfile(path):
        return False
    norm, eol = _read_norm(path)
    new_norm = new.replace("\r\n", "\n")
    old_norm = old.replace("\r\n", "\n")
    try:
        import tlgen_migrate as _tlm
    except ImportError:
        from scripts import tlgen_migrate as _tlm
    if _tlm.is_marker_present(norm, marker) or _tlm.is_replacement_present(norm, new_norm):
        return False
    matched = _tlm.find_matching_anchor(norm, old_norm, new_norm)
    if matched is None:
        if eol_patch_fn is not None:
            return bool(eol_patch_fn(path, old, new, label))
        raise RuntimeError(f"cg29_fixes_patches: anchor missing for {label} in {path}")
    m_old, m_new = matched
    if eol_patch_fn is not None:
        return bool(eol_patch_fn(path, m_old, m_new, label))
    return _write_if_changed(path, norm, norm.replace(m_old, m_new, 1), eol)


def _upgrade_or_patch(
    path: str,
    legacy_variants,
    raw_old: str,
    new: str,
    label: str,
    eol_patch_fn=None,
    marker: str = "",
) -> bool:
    if not os.path.isfile(path):
        return False
    norm, eol = _read_norm(path)
    new_norm = new.replace("\r\n", "\n")
    try:
        import tlgen_migrate as _tlm
    except ImportError:
        from scripts import tlgen_migrate as _tlm
    if _tlm.is_marker_present(norm, marker) or _tlm.is_replacement_present(norm, new_norm):
        return False
    for legacy in legacy_variants:
        if not legacy:
            continue
        leg_norm = legacy.replace("\r\n", "\n")
        matched = _tlm.find_matching_anchor(norm, leg_norm, new_norm)
        if matched is not None:
            m_old, m_new = matched
            if eol_patch_fn is not None:
                return bool(eol_patch_fn(path, m_old, m_new, label))
            return _write_if_changed(path, norm, norm.replace(m_old, m_new, 1), eol)
    return _eol_replace(path, raw_old, new, label, eol_patch_fn=eol_patch_fn, marker=marker)


def _patch_connections_manager(repo_path: str, eol_patch_fn=None) -> None:
    cm_path = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "tgnet", "ConnectionsManager.java"
    )
    if not os.path.isfile(cm_path):
        return

    _eol_replace(
        cm_path,
        "    private AtomicInteger lastRequestToken = new AtomicInteger(1);",
        (
            "    private AtomicInteger lastRequestToken = new AtomicInteger(1);\n"
            "    private volatile long colgramLastInstantConnCheckMs;"
        ),
        "ConnectionsManager add colgramLastInstantConnCheckMs field",
        eol_patch_fn=eol_patch_fn,
        marker="private volatile long colgramLastInstantConnCheckMs;",
    )

    _eol_replace(
        cm_path,
        (
            "            if (colgramInstantWake) {\n"
            "                final boolean colgramNeedConnCheck = colgramIsRawDisconnected();\n"
            "                final boolean colgramNeedBypassWake = org.colgram.core.ColgramHookHandler.canAutoRestartDpiBypass()\n"
            "                        && !org.colgram.core.ColgramDpiBypass.isBound();\n"
            "                if (colgramNeedConnCheck || colgramNeedBypassWake) {\n"
            "                    Utilities.globalQueue.postRunnable(() -> {\n"
            "                        if (colgramNeedConnCheck) {\n"
            "                            checkConnection();\n"
            "                        }\n"
            "                        if (colgramNeedBypassWake) {\n"
            "                            try {\n"
            "                                org.colgram.core.ColgramDpiBypass.restartIfDead();\n"
            "                            } catch (Throwable ignored) {}\n"
            "                        }\n"
            "                    });\n"
            "                }\n"
            "            }"
        ),
        (
            "            if (colgramInstantWake) {\n"
            "                final long colgramWakeNow = android.os.SystemClock.elapsedRealtime();\n"
            "                final boolean colgramNeedConnCheck = colgramIsRawDisconnected()\n"
            "                        && (colgramLastInstantConnCheckMs == 0L || colgramWakeNow - colgramLastInstantConnCheckMs >= 4_000L);\n"
            "                if (colgramNeedConnCheck) {\n"
            "                    colgramLastInstantConnCheckMs = colgramWakeNow;\n"
            "                }\n"
            "                final boolean colgramNeedBypassWake = org.colgram.core.ColgramHookHandler.canAutoRestartDpiBypass()\n"
            "                        && !org.colgram.core.ColgramDpiBypass.isBound();\n"
            "                if (colgramNeedConnCheck || colgramNeedBypassWake) {\n"
            "                    Utilities.globalQueue.postRunnable(() -> {\n"
            "                        if (colgramNeedConnCheck) {\n"
            "                            checkConnection();\n"
            "                        }\n"
            "                        if (colgramNeedBypassWake) {\n"
            "                            try {\n"
            "                                org.colgram.core.ColgramDpiBypass.restartIfDead();\n"
            "                            } catch (Throwable ignored) {}\n"
            "                        }\n"
            "                    });\n"
            "                }\n"
            "            }"
        ),
        "ConnectionsManager debounce instant-wake checkConnection >= 4s (CG29)",
        eol_patch_fn=eol_patch_fn,
        marker="colgramWakeNow - colgramLastInstantConnCheckMs >= 4_000L",
    )


def _patch_messages_controller(repo_path: str, eol_patch_fn=None) -> None:
    mc_path = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger", "MessagesController.java"
    )
    if not os.path.isfile(mc_path):
        return

    # 1. Track active getDifference start time & request token for hung-Updating recovery
    _eol_replace(
        mc_path,
        "    public boolean gettingDifference;",
        (
            "    public boolean gettingDifference;\n"
            "    private volatile long colgramGettingDifferenceSinceMs;\n"
            "    private volatile int colgramGetDifferenceReqId;"
        ),
        "MessagesController add colgramGettingDifferenceSinceMs & colgramGetDifferenceReqId fields",
        eol_patch_fn=eol_patch_fn,
        marker="private volatile long colgramGettingDifferenceSinceMs;",
    )

    _eol_replace(
        mc_path,
        "    private boolean resetingDialogs;",
        (
            "    private volatile boolean resetingDialogs;\n"
            "    private volatile long colgramResetDialogsSinceMs;\n"
            "    private volatile int colgramResetDialogsGen;\n"
            "    private volatile int colgramResetPinnedReqId;\n"
            "    private volatile int colgramResetAllReqId;"
        ),
        "MessagesController make resetingDialogs volatile & add resetDialogs tracking fields (CG30)",
        eol_patch_fn=eol_patch_fn,
        marker="private volatile boolean resetingDialogs;",
    )

    # 2. Clear tracking fields in cleanup() (upgrades both raw stock and legacy CG29)
    _upgrade_or_patch(
        mc_path,
        [
            (
                "            gettingDifference = false;\n"
                "            colgramGettingDifferenceSinceMs = 0L;\n"
                "            colgramGetDifferenceReqId = 0;\n"
                "            resetDialogsPinned = null;\n"
                "            resetDialogsAll = null;"
            ),
        ],
        (
            "            gettingDifference = false;\n"
            "            resetDialogsPinned = null;\n"
            "            resetDialogsAll = null;"
        ),
        (
            "            gettingDifference = false;\n"
            "            colgramGettingDifferenceSinceMs = 0L;\n"
            "            colgramGetDifferenceReqId = 0;\n"
            "            colgramResetDialogsGen++;\n"
            "            colgramResetDialogsSinceMs = 0L;\n"
            "            colgramResetPinnedReqId = 0;\n"
            "            colgramResetAllReqId = 0;\n"
            "            resetDialogsPinned = null;\n"
            "            resetDialogsAll = null;"
        ),
        "MessagesController.cleanup clear getDifference & resetDialogs tracking fields (CG29/CG30)",
        eol_patch_fn=eol_patch_fn,
        marker="            colgramResetDialogsGen++;\n            colgramResetDialogsSinceMs = 0L;",
    )

    # 3. 35s hung-gettingDifference + 45s hung-resetingDialogs recovery watchdogs in updateTimerProc()
    _upgrade_or_patch(
        mc_path,
        [
            (
                '                        FileLog.d(a + " QUEUE UPDATES WAIT TIMEOUT - CHECK QUEUE");\n'
                "                    }\n"
                "                    processUpdatesQueue(a, 0);\n"
                "                }\n"
                "            }\n"
                "            if (gettingDifference && !resetingDialogs && colgramGettingDifferenceSinceMs > 0L\n"
                "                    && getConnectionsManager().getConnectionState() == ConnectionsManager.ConnectionStateUpdating\n"
                "                    && SystemClock.elapsedRealtime() - colgramGettingDifferenceSinceMs >= 35_000L) {\n"
                "                int staleReqId = colgramGetDifferenceReqId;\n"
                "                colgramGetDifferenceReqId = 0;\n"
                "                colgramGettingDifferenceSinceMs = 0L;\n"
                "                gettingDifference = false;\n"
                "                if (staleReqId != 0) {\n"
                "                    getConnectionsManager().cancelRequest(staleReqId, true);\n"
                "                }\n"
                "                getConnectionsManager().setIsUpdating(false);\n"
                '                FileLog.w("colgram: recovered stalled getDifference (>35s in Updating)");\n'
                "                Utilities.stageQueue.postRunnable(this::getDifference, 600);\n"
                "            }\n"
                "        }\n"
                "        int currentServerTime = getConnectionsManager().getCurrentTime();"
            ),
        ],
        (
            '                        FileLog.d(a + " QUEUE UPDATES WAIT TIMEOUT - CHECK QUEUE");\n'
            "                    }\n"
            "                    processUpdatesQueue(a, 0);\n"
            "                }\n"
            "            }\n"
            "        }\n"
            "        int currentServerTime = getConnectionsManager().getCurrentTime();"
        ),
        (
            '                        FileLog.d(a + " QUEUE UPDATES WAIT TIMEOUT - CHECK QUEUE");\n'
            "                    }\n"
            "                    processUpdatesQueue(a, 0);\n"
            "                }\n"
            "            }\n"
            "            long colgramWatchNow = SystemClock.elapsedRealtime();\n"
            "            if (gettingDifference && !resetingDialogs && colgramGettingDifferenceSinceMs > 0L\n"
            "                    && getConnectionsManager().getConnectionState() == ConnectionsManager.ConnectionStateUpdating\n"
            "                    && colgramWatchNow - colgramGettingDifferenceSinceMs >= 35_000L) {\n"
            "                int staleReqId = colgramGetDifferenceReqId;\n"
            "                colgramGetDifferenceReqId = 0;\n"
            "                colgramGettingDifferenceSinceMs = 0L;\n"
            "                gettingDifference = false;\n"
            "                if (staleReqId != 0) {\n"
            "                    getConnectionsManager().cancelRequest(staleReqId, true);\n"
            "                }\n"
            "                getConnectionsManager().setIsUpdating(false);\n"
            '                FileLog.w("colgram: recovered stalled getDifference (>35s in Updating)");\n'
            "                Utilities.stageQueue.postRunnable(this::getDifference, 600);\n"
            "            }\n"
            "            if (resetingDialogs && colgramResetDialogsSinceMs > 0L\n"
            "                    && colgramWatchNow - colgramResetDialogsSinceMs >= 45_000L) {\n"
            "                colgramResetDialogsGen++;\n"
            "                int stalePinnedReq = colgramResetPinnedReqId;\n"
            "                int staleAllReq = colgramResetAllReqId;\n"
            "                int staleDiffReq = colgramGetDifferenceReqId;\n"
            "                colgramResetPinnedReqId = 0;\n"
            "                colgramResetAllReqId = 0;\n"
            "                colgramResetDialogsSinceMs = 0L;\n"
            "                colgramGetDifferenceReqId = 0;\n"
            "                colgramGettingDifferenceSinceMs = 0L;\n"
            "                resetDialogsPinned = null;\n"
            "                resetDialogsAll = null;\n"
            "                resetingDialogs = false;\n"
            "                gettingDifference = false;\n"
            "                if (stalePinnedReq != 0) {\n"
            "                    getConnectionsManager().cancelRequest(stalePinnedReq, true);\n"
            "                }\n"
            "                if (staleAllReq != 0) {\n"
            "                    getConnectionsManager().cancelRequest(staleAllReq, true);\n"
            "                }\n"
            "                if (staleDiffReq != 0) {\n"
            "                    getConnectionsManager().cancelRequest(staleDiffReq, true);\n"
            "                }\n"
            "                getConnectionsManager().setIsUpdating(false);\n"
            '                FileLog.w("colgram: recovered stalled resetDialogs (>45s in Updating)");\n'
            "                Utilities.stageQueue.postRunnable(this::getDifference, 600);\n"
            "            }\n"
            "        }\n"
            "        int currentServerTime = getConnectionsManager().getCurrentTime();"
        ),
        "MessagesController.updateTimerProc recover stalled getDifference (>35s) & resetDialogs (>45s)",
        eol_patch_fn=eol_patch_fn,
        marker="recovered stalled resetDialogs (>45s in Updating)",
    )

    # 4. Harden resetDialogs(true, ...) with generation guard, reqId tracking, sibling RPC cancel, and error recovery
    _eol_replace(
        mc_path,
        (
            "        if (getUserConfig().getCurrentUser() != null && getUserConfig().getCurrentUser().bot) {\n"
            "            resetingDialogs = false;\n"
            "            gettingDifference = false;"
        ),
        (
            "        if (getUserConfig().getCurrentUser() != null && getUserConfig().getCurrentUser().bot) {\n"
            "            resetingDialogs = false;\n"
            "            colgramResetDialogsSinceMs = 0L;\n"
            "            gettingDifference = false;\n"
            "            colgramGettingDifferenceSinceMs = 0L;\n"
            "            colgramGetDifferenceReqId = 0;"
        ),
        "MessagesController.resetDialogs bot path clear reset/diff timers (CG30)",
        eol_patch_fn=eol_patch_fn,
        marker="resetingDialogs = false;\n            colgramResetDialogsSinceMs = 0L;\n            gettingDifference = false;",
    )

    _upgrade_or_patch(
        mc_path,
        [
            (
                "            getUserConfig().setPinnedDialogsLoaded(1, false);\n"
                "            resetingDialogs = true;\n"
                "            TLRPC.TL_messages_getPinnedDialogs req = new TLRPC.TL_messages_getPinnedDialogs();\n"
                "            getConnectionsManager().sendRequest(req, (response, error) -> {\n"
                "                if (response != null) {\n"
                "                    resetDialogsPinned = (TLRPC.TL_messages_peerDialogs) response;\n"
                "                    for (int a = 0; a < resetDialogsPinned.dialogs.size(); a++) {\n"
                "                        TLRPC.Dialog d = resetDialogsPinned.dialogs.get(a);\n"
                "                        d.pinned = true;\n"
                "                    }\n"
                "                    resetDialogs(false, seq, newPts, date, qts);\n"
                "                } else {\n"
                "                    resetingDialogs = false;\n"
                "                    resetDialogsPinned = null;\n"
                "                    resetDialogsAll = null;\n"
                "                    gettingDifference = false;\n"
                "                    colgramGettingDifferenceSinceMs = 0L;\n"
                "                    colgramGetDifferenceReqId = 0;\n"
                "                    getConnectionsManager().setIsUpdating(false);\n"
                "                    if (error == null || error.code != 401) {\n"
                "                        Utilities.stageQueue.postRunnable(this::getDifference, 2000);\n"
                "                    }\n"
                "                }\n"
                "            });\n"
                "            TLRPC.TL_messages_getDialogs req2 = new TLRPC.TL_messages_getDialogs();\n"
                "            req2.limit = 100;\n"
                "            req2.exclude_pinned = true;\n"
                "            req2.offset_peer = new TLRPC.TL_inputPeerEmpty();\n"
                "            getConnectionsManager().sendRequest(req2, (response, error) -> {\n"
                "                if (error == null && response != null) {\n"
                "                    resetDialogsAll = (TLRPC.messages_Dialogs) response;\n"
                "                    resetDialogs(false, seq, newPts, date, qts);\n"
                "                } else {\n"
                "                    resetingDialogs = false;\n"
                "                    resetDialogsPinned = null;\n"
                "                    resetDialogsAll = null;\n"
                "                    gettingDifference = false;\n"
                "                    colgramGettingDifferenceSinceMs = 0L;\n"
                "                    colgramGetDifferenceReqId = 0;\n"
                "                    getConnectionsManager().setIsUpdating(false);\n"
                "                    if (error == null || error.code != 401) {\n"
                "                        Utilities.stageQueue.postRunnable(this::getDifference, 2000);\n"
                "                    }\n"
                "                }\n"
                "            });"
            ),
        ],
        (
            "            getUserConfig().setPinnedDialogsLoaded(1, false);\n"
            "            resetingDialogs = true;\n"
            "            TLRPC.TL_messages_getPinnedDialogs req = new TLRPC.TL_messages_getPinnedDialogs();\n"
            "            getConnectionsManager().sendRequest(req, (response, error) -> {\n"
            "                if (response != null) {\n"
            "                    resetDialogsPinned = (TLRPC.TL_messages_peerDialogs) response;\n"
            "                    for (int a = 0; a < resetDialogsPinned.dialogs.size(); a++) {\n"
            "                        TLRPC.Dialog d = resetDialogsPinned.dialogs.get(a);\n"
            "                        d.pinned = true;\n"
            "                    }\n"
            "                    resetDialogs(false, seq, newPts, date, qts);\n"
            "                }\n"
            "            });\n"
            "            TLRPC.TL_messages_getDialogs req2 = new TLRPC.TL_messages_getDialogs();\n"
            "            req2.limit = 100;\n"
            "            req2.exclude_pinned = true;\n"
            "            req2.offset_peer = new TLRPC.TL_inputPeerEmpty();\n"
            "            getConnectionsManager().sendRequest(req2, (response, error) -> {\n"
            "                if (error == null) {\n"
            "                    resetDialogsAll = (TLRPC.messages_Dialogs) response;\n"
            "                    resetDialogs(false, seq, newPts, date, qts);\n"
            "                }\n"
            "            });"
        ),
        (
            "            getUserConfig().setPinnedDialogsLoaded(1, false);\n"
            "            resetingDialogs = true;\n"
            "            colgramResetDialogsSinceMs = SystemClock.elapsedRealtime();\n"
            "            final int resetGen = ++colgramResetDialogsGen;\n"
            "            resetDialogsPinned = null;\n"
            "            resetDialogsAll = null;\n"
            "            // colgram-cg41-resetdialogs-stagequeue-sync\n"
            "            TLRPC.TL_messages_getPinnedDialogs req = new TLRPC.TL_messages_getPinnedDialogs();\n"
            "            colgramResetPinnedReqId = getConnectionsManager().sendRequest(req, (response, error) -> Utilities.stageQueue.postRunnable(() -> {\n"
            "                if (resetGen != colgramResetDialogsGen) {\n"
            "                    return;\n"
            "                }\n"
            "                colgramResetPinnedReqId = 0;\n"
            "                if (response != null) {\n"
            "                    TLRPC.TL_messages_peerDialogs pinnedRes = (TLRPC.TL_messages_peerDialogs) response;\n"
            "                    for (int a = 0; a < pinnedRes.dialogs.size(); a++) {\n"
            "                        TLRPC.Dialog d = pinnedRes.dialogs.get(a);\n"
            "                        d.pinned = true;\n"
            "                    }\n"
            "                    resetDialogsPinned = pinnedRes;\n"
            "                    resetDialogs(false, seq, newPts, date, qts);\n"
            "                } else {\n"
            "                    colgramResetDialogsGen++;\n"
            "                    int siblingReq = colgramResetAllReqId;\n"
            "                    colgramResetAllReqId = 0;\n"
            "                    if (siblingReq != 0) {\n"
            "                        getConnectionsManager().cancelRequest(siblingReq, true);\n"
            "                    }\n"
            "                    resetingDialogs = false;\n"
            "                    colgramResetDialogsSinceMs = 0L;\n"
            "                    resetDialogsPinned = null;\n"
            "                    resetDialogsAll = null;\n"
            "                    gettingDifference = false;\n"
            "                    colgramGettingDifferenceSinceMs = 0L;\n"
            "                    colgramGetDifferenceReqId = 0;\n"
            "                    getConnectionsManager().setIsUpdating(false);\n"
            "                    if (error == null || error.code != 401) {\n"
            "                        Utilities.stageQueue.postRunnable(this::getDifference, 2000);\n"
            "                    }\n"
            "                }\n"
            "            }));\n"
            "            TLRPC.TL_messages_getDialogs req2 = new TLRPC.TL_messages_getDialogs();\n"
            "            req2.limit = 100;\n"
            "            req2.exclude_pinned = true;\n"
            "            req2.offset_peer = new TLRPC.TL_inputPeerEmpty();\n"
            "            colgramResetAllReqId = getConnectionsManager().sendRequest(req2, (response, error) -> Utilities.stageQueue.postRunnable(() -> {\n"
            "                if (resetGen != colgramResetDialogsGen) {\n"
            "                    return;\n"
            "                }\n"
            "                colgramResetAllReqId = 0;\n"
            "                if (error == null && response != null) {\n"
            "                    resetDialogsAll = (TLRPC.messages_Dialogs) response;\n"
            "                    resetDialogs(false, seq, newPts, date, qts);\n"
            "                } else {\n"
            "                    colgramResetDialogsGen++;\n"
            "                    int siblingReq = colgramResetPinnedReqId;\n"
            "                    colgramResetPinnedReqId = 0;\n"
            "                    if (siblingReq != 0) {\n"
            "                        getConnectionsManager().cancelRequest(siblingReq, true);\n"
            "                    }\n"
            "                    resetingDialogs = false;\n"
            "                    colgramResetDialogsSinceMs = 0L;\n"
            "                    resetDialogsPinned = null;\n"
            "                    resetDialogsAll = null;\n"
            "                    gettingDifference = false;\n"
            "                    colgramGettingDifferenceSinceMs = 0L;\n"
            "                    colgramGetDifferenceReqId = 0;\n"
            "                    getConnectionsManager().setIsUpdating(false);\n"
            "                    if (error == null || error.code != 401) {\n"
            "                        Utilities.stageQueue.postRunnable(this::getDifference, 2000);\n"
            "                    }\n"
            "                }\n"
            "            }));"
        ),
        "MessagesController.resetDialogs generation guard, sibling cancel & Updating recovery (CG29/CG30)",
        eol_patch_fn=eol_patch_fn,
        marker="final int resetGen = ++colgramResetDialogsGen;",
    )

    # 4b. Clear diff/reset timers in completeDialogsReset() & add storage-error recovery helper
    _eol_replace(
        mc_path,
        (
            "    protected void completeDialogsReset(final TLRPC.messages_Dialogs dialogsRes, int messagesCount, int seq, int newPts, int date, int qts, LongSparseArray<TLRPC.Dialog> new_dialogs_dict, LongSparseArray<ArrayList<MessageObject>> new_dialogMessage, TLRPC.Message lastMessage) {\n"
            "        Utilities.stageQueue.postRunnable(() -> {\n"
            "            gettingDifference = false;\n"
            "            getMessagesStorage().setLastPtsValue(newPts);"
        ),
        (
            "    protected void colgramRecoverResetDialogsStorageError() {\n"
            "        AndroidUtilities.runOnUIThread(() -> {\n"
            "            resetingDialogs = false;\n"
            "            colgramResetDialogsSinceMs = 0L;\n"
            "            gettingDifference = false;\n"
            "            colgramGettingDifferenceSinceMs = 0L;\n"
            "            colgramGetDifferenceReqId = 0;\n"
            "            getConnectionsManager().setIsUpdating(false);\n"
            "        });\n"
            "        Utilities.stageQueue.postRunnable(() -> {\n"
            "            colgramResetDialogsGen++;\n"
            "            int stalePinnedReq = colgramResetPinnedReqId;\n"
            "            int staleAllReq = colgramResetAllReqId;\n"
            "            colgramResetPinnedReqId = 0;\n"
            "            colgramResetAllReqId = 0;\n"
            "            colgramResetDialogsSinceMs = 0L;\n"
            "            resetDialogsPinned = null;\n"
            "            resetDialogsAll = null;\n"
            "            resetingDialogs = false;\n"
            "            gettingDifference = false;\n"
            "            colgramGettingDifferenceSinceMs = 0L;\n"
            "            colgramGetDifferenceReqId = 0;\n"
            "            if (stalePinnedReq != 0) {\n"
            "                getConnectionsManager().cancelRequest(stalePinnedReq, true);\n"
            "            }\n"
            "            if (staleAllReq != 0) {\n"
            "                getConnectionsManager().cancelRequest(staleAllReq, true);\n"
            "            }\n"
            "            getConnectionsManager().setIsUpdating(false);\n"
            "            Utilities.stageQueue.postRunnable(this::getDifference, 2000);\n"
            "        });\n"
            "    }\n\n"
            "    protected void completeDialogsReset(final TLRPC.messages_Dialogs dialogsRes, int messagesCount, int seq, int newPts, int date, int qts, LongSparseArray<TLRPC.Dialog> new_dialogs_dict, LongSparseArray<ArrayList<MessageObject>> new_dialogMessage, TLRPC.Message lastMessage) {\n"
            "        Utilities.stageQueue.postRunnable(() -> {\n"
            "            gettingDifference = false;\n"
            "            colgramGettingDifferenceSinceMs = 0L;\n"
            "            colgramGetDifferenceReqId = 0;\n"
            "            colgramResetDialogsSinceMs = 0L;\n"
            "            colgramResetPinnedReqId = 0;\n"
            "            colgramResetAllReqId = 0;\n"
            "            getMessagesStorage().setLastPtsValue(newPts);"
        ),
        "MessagesController.completeDialogsReset clear diff/reset timers & add storage-error recovery (CG30)",
        eol_patch_fn=eol_patch_fn,
        marker="protected void colgramRecoverResetDialogsStorageError()",
    )

    # 5. Backoff loadCurrentState() retry on non-401 error so it cannot spin-hammer tgnet
    _eol_replace(
        mc_path,
        (
            "                if (error.code != 401 && !isBotInvalid) {\n"
            "                    loadCurrentState();\n"
            "                }"
        ),
        (
            "                if (error.code != 401 && !isBotInvalid) {\n"
            "                    Utilities.stageQueue.postRunnable(this::loadCurrentState, 2000);\n"
            "                }"
        ),
        "MessagesController.loadCurrentState backoff 2s on transient RPC error (CG29)",
        eol_patch_fn=eol_patch_fn,
        marker="Utilities.stageQueue.postRunnable(this::loadCurrentState, 2000);",
    )

    # 6. Record getDifference start timestamp + reqId and clear them on completion/empty/error
    _eol_replace(
        mc_path,
        (
            "        gettingDifference = true;\n"
            "        TLRPC.TL_updates_getDifference req = new TLRPC.TL_updates_getDifference();"
        ),
        (
            "        gettingDifference = true;\n"
            "        colgramGettingDifferenceSinceMs = SystemClock.elapsedRealtime();\n"
            "        TLRPC.TL_updates_getDifference req = new TLRPC.TL_updates_getDifference();"
        ),
        "MessagesController.getDifference record colgramGettingDifferenceSinceMs",
        eol_patch_fn=eol_patch_fn,
        marker="colgramGettingDifferenceSinceMs = SystemClock.elapsedRealtime();",
    )

    _eol_replace(
        mc_path,
        (
            "        getConnectionsManager().setIsUpdating(true);\n"
            "        getConnectionsManager().sendRequest(req, (response, error) -> {"
        ),
        (
            "        getConnectionsManager().setIsUpdating(true);\n"
            "        colgramGetDifferenceReqId = getConnectionsManager().sendRequest(req, (response, error) -> {"
        ),
        "MessagesController.getDifference record colgramGetDifferenceReqId",
        eol_patch_fn=eol_patch_fn,
        marker="colgramGetDifferenceReqId = getConnectionsManager().sendRequest(req, (response, error) -> {",
    )

    _eol_replace(
        mc_path,
        (
            "                            if (res instanceof TLRPC.TL_updates_difference) {\n"
            "                                gettingDifference = false;"
        ),
        (
            "                            if (res instanceof TLRPC.TL_updates_difference) {\n"
            "                                gettingDifference = false;\n"
            "                                colgramGettingDifferenceSinceMs = 0L;\n"
            "                                colgramGetDifferenceReqId = 0;"
        ),
        "MessagesController.getDifference clear timer on TL_updates_difference",
        eol_patch_fn=eol_patch_fn,
        marker="if (res instanceof TLRPC.TL_updates_difference) {\n                                gettingDifference = false;\n                                colgramGettingDifferenceSinceMs = 0L;",
    )

    _eol_replace(
        mc_path,
        (
            "                            } else if (res instanceof TLRPC.TL_updates_differenceEmpty) {\n"
            "                                gettingDifference = false;"
        ),
        (
            "                            } else if (res instanceof TLRPC.TL_updates_differenceEmpty) {\n"
            "                                gettingDifference = false;\n"
            "                                colgramGettingDifferenceSinceMs = 0L;\n"
            "                                colgramGetDifferenceReqId = 0;"
        ),
        "MessagesController.getDifference clear timer on TL_updates_differenceEmpty",
        eol_patch_fn=eol_patch_fn,
        marker="} else if (res instanceof TLRPC.TL_updates_differenceEmpty) {\n                                gettingDifference = false;\n                                colgramGettingDifferenceSinceMs = 0L;",
    )

    _eol_replace(
        mc_path,
        (
            "            } else {\n"
            "                gettingDifference = false;\n"
            "                getConnectionsManager().setIsUpdating(false);\n"
            "                FileLog.d(\"received: isUpdating = false\");\n"
            "            }"
        ),
        (
            "            } else {\n"
            "                gettingDifference = false;\n"
            "                colgramGettingDifferenceSinceMs = 0L;\n"
            "                colgramGetDifferenceReqId = 0;\n"
            "                getConnectionsManager().setIsUpdating(false);\n"
            "                FileLog.d(\"received: isUpdating = false\");\n"
            "            }"
        ),
        "MessagesController.getDifference clear timer on RPC error",
        eol_patch_fn=eol_patch_fn,
        marker="gettingDifference = false;\n                colgramGettingDifferenceSinceMs = 0L;\n                colgramGetDifferenceReqId = 0;\n                getConnectionsManager().setIsUpdating(false);",
    )

    # 7. CG33: a 401 (SESSION_REVOKED / AUTH_KEY_UNREGISTERED) on getDifference must not wedge the
    #    account in an endless "Updating..." loop (bot slots skip onLogout, so tgnet keeps a dead key
    #    and every retried getDifference hangs until the 35s watchdog re-fires it forever).
    _eol_replace(
        mc_path,
        (
            "    private volatile long colgramGettingDifferenceSinceMs;\n"
            "    private volatile int colgramGetDifferenceReqId;"
        ),
        (
            "    private volatile long colgramGettingDifferenceSinceMs;\n"
            "    private volatile int colgramGetDifferenceReqId;\n"
            "    private volatile long colgramDiffAuthRevokedAtMs;\n"
            "    private volatile int colgramConsecutiveDiffStalls;"
        ),
        "MessagesController add colgramDiffAuthRevokedAtMs & colgramConsecutiveDiffStalls fields (CG33)",
        eol_patch_fn=eol_patch_fn,
        marker="private volatile int colgramConsecutiveDiffStalls;",
    )

    _eol_replace(
        mc_path,
        (
            "        if (!slice && gettingDifference) {\n"
            "            return;\n"
            "        }\n"
            "        gettingDifference = true;\n"
            "        colgramGettingDifferenceSinceMs = SystemClock.elapsedRealtime();"
        ),
        (
            "        if (!slice && gettingDifference) {\n"
            "            return;\n"
            "        }\n"
            "        if (colgramDiffAuthRevokedAtMs > 0L) {\n"
            "            if (SystemClock.elapsedRealtime() - colgramDiffAuthRevokedAtMs < 300_000L) {\n"
            "                getConnectionsManager().setIsUpdating(false);\n"
            "                return;\n"
            "            }\n"
            "            colgramDiffAuthRevokedAtMs = 0L;\n"
            "        }\n"
            "        gettingDifference = true;\n"
            "        colgramGettingDifferenceSinceMs = SystemClock.elapsedRealtime();"
        ),
        "MessagesController.getDifference pause retries 5m after 401 auth revocation (CG33)",
        eol_patch_fn=eol_patch_fn,
        marker="if (colgramDiffAuthRevokedAtMs > 0L) {",
    )

    _eol_replace(
        mc_path,
        (
            "            } else {\n"
            "                gettingDifference = false;\n"
            "                colgramGettingDifferenceSinceMs = 0L;\n"
            "                colgramGetDifferenceReqId = 0;\n"
            "                getConnectionsManager().setIsUpdating(false);\n"
            "                FileLog.d(\"received: isUpdating = false\");\n"
            "            }"
        ),
        (
            "            } else {\n"
            "                if (error != null && error.code == 401) {\n"
            "                    colgramDiffAuthRevokedAtMs = SystemClock.elapsedRealtime();\n"
            "                    FileLog.w(\"colgram: getDifference 401 \" + error.text + \" slot=\" + currentAccount\n"
            "                            + \"; pausing getDifference retries for 5m\");\n"
            "                }\n"
            "                gettingDifference = false;\n"
            "                colgramGettingDifferenceSinceMs = 0L;\n"
            "                colgramGetDifferenceReqId = 0;\n"
            "                getConnectionsManager().setIsUpdating(false);\n"
            "                FileLog.d(\"received: isUpdating = false\");\n"
            "            }"
        ),
        "MessagesController.getDifference record 401 auth revocation on RPC error (CG33)",
        eol_patch_fn=eol_patch_fn,
        marker="colgramDiffAuthRevokedAtMs = SystemClock.elapsedRealtime();",
    )

    _eol_replace(
        mc_path,
        (
            "            colgramGettingDifferenceSinceMs = 0L;\n"
            "            colgramGetDifferenceReqId = 0;\n"
            "            colgramResetDialogsGen++;"
        ),
        (
            "            colgramGettingDifferenceSinceMs = 0L;\n"
            "            colgramGetDifferenceReqId = 0;\n"
            "            colgramDiffAuthRevokedAtMs = 0L;\n"
            "            colgramConsecutiveDiffStalls = 0;\n"
            "            colgramResetDialogsGen++;"
        ),
        "MessagesController.cleanup clear colgramDiffAuthRevokedAtMs & stall counter (CG33)",
        eol_patch_fn=eol_patch_fn,
        marker="colgramConsecutiveDiffStalls = 0;\n            colgramResetDialogsGen++;",
    )

    _eol_replace(
        mc_path,
        (
            "                            if (res instanceof TLRPC.TL_updates_difference) {\n"
            "                                gettingDifference = false;\n"
            "                                colgramGettingDifferenceSinceMs = 0L;\n"
            "                                colgramGetDifferenceReqId = 0;"
        ),
        (
            "                            if (res instanceof TLRPC.TL_updates_difference) {\n"
            "                                gettingDifference = false;\n"
            "                                colgramGettingDifferenceSinceMs = 0L;\n"
            "                                colgramGetDifferenceReqId = 0;\n"
            "                                colgramConsecutiveDiffStalls = 0;"
        ),
        "MessagesController.getDifference reset stall counter on TL_updates_difference (CG33)",
        eol_patch_fn=eol_patch_fn,
        marker="if (res instanceof TLRPC.TL_updates_difference) {\n                                gettingDifference = false;\n                                colgramGettingDifferenceSinceMs = 0L;\n                                colgramGetDifferenceReqId = 0;\n                                colgramConsecutiveDiffStalls = 0;",
    )

    _eol_replace(
        mc_path,
        (
            "                            } else if (res instanceof TLRPC.TL_updates_differenceEmpty) {\n"
            "                                gettingDifference = false;\n"
            "                                colgramGettingDifferenceSinceMs = 0L;\n"
            "                                colgramGetDifferenceReqId = 0;"
        ),
        (
            "                            } else if (res instanceof TLRPC.TL_updates_differenceEmpty) {\n"
            "                                gettingDifference = false;\n"
            "                                colgramGettingDifferenceSinceMs = 0L;\n"
            "                                colgramGetDifferenceReqId = 0;\n"
            "                                colgramConsecutiveDiffStalls = 0;"
        ),
        "MessagesController.getDifference reset stall counter on TL_updates_differenceEmpty (CG33)",
        eol_patch_fn=eol_patch_fn,
        marker="} else if (res instanceof TLRPC.TL_updates_differenceEmpty) {\n                                gettingDifference = false;\n                                colgramGettingDifferenceSinceMs = 0L;\n                                colgramGetDifferenceReqId = 0;\n                                colgramConsecutiveDiffStalls = 0;",
    )

    _eol_replace(
        mc_path,
        (
            '                FileLog.w("colgram: recovered stalled getDifference (>35s in Updating)");\n'
            "                Utilities.stageQueue.postRunnable(this::getDifference, 600);"
        ),
        (
            '                FileLog.w("colgram: recovered stalled getDifference (>35s in Updating)");\n'
            "                // colgram-cg41-no-5m-diff-stall-blackout\n"
            "                int colgramStalls = ++colgramConsecutiveDiffStalls;\n"
            "                boolean colgramIsBot = getUserConfig().getCurrentUser() != null && getUserConfig().getCurrentUser().bot;\n"
            "                if (colgramIsBot) {\n"
            "                    colgramDiffAuthRevokedAtMs = colgramWatchNow;\n"
            '                    FileLog.w("colgram: pausing bot getDifference retries for 5m after " + colgramStalls\n'
            '                            + " stalls (slot=" + currentAccount + ")");\n'
            "                } else {\n"
            "                    long colgramStallBackoffMs = colgramStalls <= 2 ? 600L : Math.min(15_000L, 3_000L * (colgramStalls - 1));\n"
            "                    Utilities.stageQueue.postRunnable(this::getDifference, colgramStallBackoffMs);\n"
            "                }"
        ),
        "MessagesController.updateTimerProc pause repeated getDifference stalls on revoked/bot slots (CG33)",
        eol_patch_fn=eol_patch_fn,
        marker="int colgramStalls = ++colgramConsecutiveDiffStalls;",
    )


def _patch_proxy_list_activity(repo_path: str, eol_patch_fn=None) -> None:
    pl_path = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "ProxyListActivity.java"
    )
    if not os.path.isfile(pl_path):
        return

    _eol_replace(
        pl_path,
        (
            "        SharedConfig.loadProxyList();\n"
            "        currentConnectionState = ConnectionsManager.getInstance(currentAccount).getConnectionState();"
        ),
        (
            "        SharedConfig.loadProxyList();\n"
            "        org.colgram.core.ColgramProxyManager.hydrateStockProxyListNow();\n"
            "        currentConnectionState = ConnectionsManager.getInstance(currentAccount).getConnectionState();"
        ),
        "ProxyListActivity.onFragmentCreate hydrate working proxies immediately (CG29)",
        eol_patch_fn=eol_patch_fn,
        marker="SharedConfig.loadProxyList();\n        org.colgram.core.ColgramProxyManager.hydrateStockProxyListNow();",
    )

    _eol_replace(
        pl_path,
        (
            "        super.onResume();\n"
            "        org.colgram.core.ColgramProxyManager.ensureCatalogPopulated();\n"
            "        colgramSeedLastRouteState();\n"
            "        colgramRouteHandler.removeCallbacks(colgramRouteRefresh);\n"
            "        colgramRouteHandler.postDelayed(colgramRouteRefresh, 1000L);\n"
            "        if (listAdapter != null) {\n"
            "            listAdapter.notifyDataSetChanged();\n"
            "        }"
        ),
        (
            "        super.onResume();\n"
            "        org.colgram.core.ColgramProxyManager.ensureCatalogPopulated();\n"
            "        org.colgram.core.ColgramProxyManager.hydrateStockProxyListNow();\n"
            "        colgramSeedLastRouteState();\n"
            "        colgramRouteHandler.removeCallbacks(colgramRouteRefresh);\n"
            "        colgramRouteHandler.postDelayed(colgramRouteRefresh, 1000L);\n"
            "        updateRows(true);"
        ),
        "ProxyListActivity.onResume hydrate working proxies and refresh rows immediately (CG29)",
        eol_patch_fn=eol_patch_fn,
        marker="org.colgram.core.ColgramProxyManager.ensureCatalogPopulated();\n        org.colgram.core.ColgramProxyManager.hydrateStockProxyListNow();",
    )


def apply_cg29_fixes_patches(repo_path: str, eol_patch_fn=None) -> None:
    _patch_connections_manager(repo_path, eol_patch_fn)
    _patch_messages_controller(repo_path, eol_patch_fn)
    _patch_proxy_list_activity(repo_path, eol_patch_fn)
