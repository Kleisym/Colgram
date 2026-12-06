#!/usr/bin/env python3
"""
CG24 WS-3 upstream patches: opt-in Saved-Messages `!инструкция` Colemailer command hook
in SendMessagesHelper.java.

Called from scripts/apply-patches.py as:
    cg24_def_mail_patches.apply(repo_path, patch_file, _patch_file_eol)

Hard locks preserved:
- Keeps `ColgramHookHandler.startsWithCommandPrefix(sendMessageParams.message)` untouched.
- Keeps `ColgramHookHandler.startsWithDotCommand(sendMessageParams.message)` untouched.
- Strictly 2-pass idempotent (0 misses, 0 Pass-2 rewrites).
"""

import os


def _join(repo_path: str, rel: str) -> str:
    return os.path.join(repo_path, *rel.split("/"))


def apply(repo_path: str, patch_file_fn, eol_patch_fn) -> None:
    send_helper = _join(
        repo_path,
        "TMessagesProj/src/main/java/org/telegram/messenger/SendMessagesHelper.java",
    )
    if not os.path.isfile(send_helper):
        return

    anchor = (
        "                if (org.colgram.core.ColgramHookHandler.hookOnSendMessage("
        "currentAccount, sendMessageParams.peer, replyId, sendMessageParams.message, colgramReplySender)) {\n"
        "                    return;\n"
        "                }\n"
        "            } else if (colgramHasAnyPendingReply) {"
    )
    replacement = (
        "                if (org.colgram.core.ColgramHookHandler.hookOnSendMessage("
        "currentAccount, sendMessageParams.peer, replyId, sendMessageParams.message, colgramReplySender)) {\n"
        "                    return;\n"
        "                }\n"
        "            } else if (sendMessageParams.message.startsWith(\"!\")\n"
        "                    && ColgramNativeColemailerBridge.tryHandleSelfSavedCommand("
        "currentAccount, sendMessageParams.peer, sendMessageParams.message)) {\n"
        "                return;\n"
        "            } else if (colgramHasAnyPendingReply) {"
    )

    eol_patch_fn(
        send_helper,
        anchor,
        replacement,
        "SendMessagesHelper.java CG24 opt-in Saved-Messages !command hook",
    )
