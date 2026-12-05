"""Workstream C patches for QR login push unwrapping in ConnectionsManager.onUnparsedMessageReceived."""
from __future__ import annotations

import os


def _patch_eol_variants(eol_patch_fn, filepath: str, anchors: list[str], replacement: str, desc: str) -> None:
    """Apply an idempotent EOL-normalized patch matching whichever anchor state the target file holds."""
    if os.path.exists(filepath):
        with open(filepath, "r", encoding="utf-8", errors="ignore") as f:
            norm = f.read().replace("\r\n", "\n")
        if replacement.replace("\r\n", "\n").strip() in norm:
            if eol_patch_fn is not None:
                eol_patch_fn(filepath, replacement, replacement, desc)
            return
        for anchor in anchors:
            if anchor.replace("\r\n", "\n") in norm:
                if eol_patch_fn is not None:
                    eol_patch_fn(filepath, anchor, replacement, desc)
                else:
                    eol = "\r\n" if "\r\n" in open(filepath, "rb").read().decode("utf-8", errors="ignore") else "\n"
                    updated = norm.replace(anchor.replace("\r\n", "\n"), replacement.replace("\r\n", "\n"), 1)
                    with open(filepath, "w", encoding="utf-8", newline="") as wf:
                        wf.write(updated.replace("\n", eol))
                return
    if eol_patch_fn is not None:
        eol_patch_fn(filepath, anchors[-1], replacement, desc)


def _patch_connections_manager(repo_path: str, eol_patch_fn) -> None:
    conn_mgr = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "tgnet", "ConnectionsManager.java"
    )

    _patch_eol_variants(
        eol_patch_fn,
        conn_mgr,
        [
            """            FileLog.dumpUnparsedMessage(message, messageId, currentAccount);
            if (constructor == 0x564fe691 || message instanceof org.telegram.tgnet.tl.TL_update.TL_updateLoginToken) {
                org.telegram.ui.ColgramQRLoginBottomSheet.onLoginTokenUpdate(currentAccount);
            }""",
            """            FileLog.dumpUnparsedMessage(message, messageId, currentAccount);""",
        ],
        """            FileLog.dumpUnparsedMessage(message, messageId, currentAccount);
            // colgram-cg20-qr-push-unwrap
            if (colgramContainsLoginTokenUpdate(constructor, message)) {
                org.telegram.ui.ColgramQRLoginBottomSheet.onLoginTokenUpdate(currentAccount);
            }""",
        "ConnectionsManager.onUnparsedMessageReceived unwrap TL_updateShort/TL_updates/TL_updatesCombined for TL_updateLoginToken",
    )

    _patch_eol_variants(
        eol_patch_fn,
        conn_mgr,
        [
            """        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    public static void onUpdate(final int currentAccount) {"""
        ],
        """        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    private static boolean colgramContainsLoginTokenUpdate(int constructor, TLObject message) {
        if (constructor == 0x564fe691 || message instanceof org.telegram.tgnet.tl.TL_update.TL_updateLoginToken) {
            return true;
        }
        if (message instanceof TLRPC.TL_updateShort) {
            return ((TLRPC.TL_updateShort) message).update instanceof org.telegram.tgnet.tl.TL_update.TL_updateLoginToken;
        }
        if (message instanceof TLRPC.TL_updates) {
            ArrayList<TLRPC.Update> nested = ((TLRPC.TL_updates) message).updates;
            if (nested != null) {
                for (int i = 0, size = nested.size(); i < size; i++) {
                    if (nested.get(i) instanceof org.telegram.tgnet.tl.TL_update.TL_updateLoginToken) {
                        return true;
                    }
                }
            }
        } else if (message instanceof TLRPC.TL_updatesCombined) {
            ArrayList<TLRPC.Update> nested = ((TLRPC.TL_updatesCombined) message).updates;
            if (nested != null) {
                for (int i = 0, size = nested.size(); i < size; i++) {
                    if (nested.get(i) instanceof org.telegram.tgnet.tl.TL_update.TL_updateLoginToken) {
                        return true;
                    }
                }
            }
        } else if (message instanceof TLRPC.Updates) {
            TLRPC.Updates updatesObj = (TLRPC.Updates) message;
            if (updatesObj.update instanceof org.telegram.tgnet.tl.TL_update.TL_updateLoginToken) {
                return true;
            }
            if (updatesObj.updates != null) {
                for (int i = 0, size = updatesObj.updates.size(); i < size; i++) {
                    if (updatesObj.updates.get(i) instanceof org.telegram.tgnet.tl.TL_update.TL_updateLoginToken) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    public static void onUpdate(final int currentAccount) {""",
        "ConnectionsManager add colgramContainsLoginTokenUpdate helper",
    )


def apply(repo_path: str, patch_file_fn, eol_patch_fn) -> None:
    """Apply QR login push unwrap patches cleanly and 2-pass idempotently."""
    _patch_connections_manager(repo_path, eol_patch_fn)
