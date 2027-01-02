# -*- coding: utf-8 -*-
"""
CG28 Privacy, Protocol & Lifecycle Hardening Patches.

Exports:
    def apply(repo_path, patch_file, _patch_file_eol):

Covers (100% 2-pass idempotent on fresh and already-patched Telegram-Src trees):
  1. GMS / initConnection / Ghost Firewall & FileLog secret redaction:
     - ConnectionsManager.java (installer/regId clearing under Max Anonymity,
       installer normalization under Cloak, Play Integrity guard + token log strip,
       missing online-triggering RPCs & TL_stories_incrementStoryViews firewall)
     - LoginActivity.java (Play Integrity + SafetyNet guard under Max Anon / Cloak)
     - CaptchaController.java (reCAPTCHA guard under Max Anon / Cloak + token log strip)
     - LaunchActivity.java (FirebaseUserActions.end guard under Max Anon / Cloak)
     - FileLog.java (ColgramSecurityPolicy.redactSensitiveLogs + expanded privateFields)
  2. WebView & BotLocation hardening:
     - BotWebViewContainer.java (proxied long-press image download via ColgramBrowserRoutes.openConnection,
       onGeolocationPermissionsShowPrompt shouldBlockBotLocation guard)
     - BotLocation.java (checkObject & request shouldBlockBotLocation guard)
     - 7 unsynchronized WebViews routed through ColgramBrowserRoutes.loadUrl(...)
  3. Anti-Delete, Forward No-Quote & Lifecycle/Multi-Account safety:
     - MessagesStorage.java / MessagesController.java / ChatActivity.java (allow manual Clear History,
       stop marking active channels in deleted_dialogs on available_min_id bumps, apply keepClauseCh
       to messages_topics & media_v4, pass account + isDialogMuted at ChatActivity:26832)
     - SendMessagesHelper.java + ChatActivity.java + ShareAlert.java (never force drop_author for
       Saved Messages peer == myId; use shouldForwardNoQuote as UI default & respect explicit toggle)
     - EmojiPacksAlert.java, UserInfoActivity.java, EmojiView.java, ChatActivity.java,
       ChatActivityEnterView.java, VoIPHelper.java (lifecycle & currentAccount guards)
"""

import os


def _eol_replace(path: str, old: str, new: str, label: str, eol_patch_fn, marker= "") -> None:
    if not os.path.isfile(path):
        return
    with open(path, "r", encoding="utf-8", errors="ignore", newline="") as fh:
        norm = fh.read().replace("\r\n", "\n")
    try:
        import tlgen_migrate as _tlm
    except ImportError:
        from scripts import tlgen_migrate as _tlm
    marker_hit = _tlm.is_marker_present(norm, marker)
    if marker_hit or (new and _tlm.is_replacement_present(norm, new.replace("\r\n", "\n"))):
        return
    eol_patch_fn(path, old, new, label)


def _upgrade_or_patch(
    path: str,
    legacy_variants,
    raw_old: str,
    new: str,
    label: str,
    eol_patch_fn,
    marker: str = "",
) -> None:
    if not os.path.isfile(path):
        return
    with open(path, "r", encoding="utf-8", errors="ignore", newline="") as fh:
        norm = fh.read().replace("\r\n", "\n")
    try:
        import tlgen_migrate as _tlm
    except ImportError:
        from scripts import tlgen_migrate as _tlm
    new_n = new.replace("\r\n", "\n")
    if _tlm.is_marker_present(norm, marker) or _tlm.is_replacement_present(norm, new_n):
        return
    for legacy in legacy_variants:
        if legacy:
            matched = _tlm.find_matching_anchor(norm, legacy.replace("\r\n", "\n"), new_n)
            if matched is not None:
                eol_patch_fn(path, matched[0], matched[1], label)
                return
    eol_patch_fn(path, raw_old, new, label)


def _patch_gms_firewall_and_filelog(repo_path: str, eol_patch_fn) -> None:
    src = os.path.join(repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram")
    cm_path = os.path.join(src, "tgnet", "ConnectionsManager.java")
    login_path = os.path.join(src, "ui", "LoginActivity.java")
    captcha_path = os.path.join(src, "messenger", "CaptchaController.java")
    launch_path = os.path.join(src, "ui", "LaunchActivity.java")
    filelog_path = os.path.join(src, "messenger", "FileLog.java")

    # 1a. ConnectionsManager: add encrypted sends, stories send/reaction, delete RPCs to colgramIsOnlineTriggeringRequest
    _eol_replace(
        cm_path,
        (
            "    private static boolean colgramIsOnlineTriggeringRequest(TLObject object) {\n"
            "        return object instanceof TLRPC.TL_messages_sendMessage\n"
            "                || object instanceof TLRPC.TL_messages_sendMedia\n"
            "                || object instanceof TLRPC.TL_messages_sendMultiMedia\n"
            "                || object instanceof TLRPC.TL_messages_forwardMessages\n"
            "                || object instanceof TLRPC.TL_messages_editMessage\n"
            "                || object instanceof TLRPC.TL_messages_sendReaction\n"
            "                || object instanceof TLRPC.TL_messages_sendInlineBotResult\n"
            "                || object instanceof TLRPC.TL_messages_sendVote;\n"
            "    }"
        ),
        (
            "    private static boolean colgramIsOnlineTriggeringRequest(TLObject object) {\n"
            "        return object instanceof TLRPC.TL_messages_sendMessage\n"
            "                || object instanceof TLRPC.TL_messages_sendMedia\n"
            "                || object instanceof TLRPC.TL_messages_sendMultiMedia\n"
            "                || object instanceof TLRPC.TL_messages_forwardMessages\n"
            "                || object instanceof TLRPC.TL_messages_editMessage\n"
            "                || object instanceof TLRPC.TL_messages_sendReaction\n"
            "                || object instanceof TLRPC.TL_messages_sendInlineBotResult\n"
            "                || object instanceof TLRPC.TL_messages_sendVote\n"
            "                || object instanceof TLRPC.TL_messages_sendEncrypted\n"
            "                || object instanceof TLRPC.TL_messages_sendEncryptedFile\n"
            "                || object instanceof TLRPC.TL_messages_sendEncryptedService\n"
            "                || object instanceof TLRPC.TL_messages_sendEncryptedMultiMedia\n"
            "                || object instanceof org.telegram.tgnet.tl.TL_stories.TL_stories_sendStory\n"
            "                || object instanceof org.telegram.tgnet.tl.TL_stories.TL_stories_sendReaction\n"
            "                || object instanceof TLRPC.TL_messages_deleteMessages\n"
            "                || object instanceof TLRPC.TL_channels_deleteMessages;\n"
            "    }"
        ),
        "ConnectionsManager.colgramIsOnlineTriggeringRequest add encrypted/stories/delete RPCs",
        eol_patch_fn,
        marker="object instanceof TLRPC.TL_messages_sendEncrypted",
    )

    # 1b. ConnectionsManager: block TL_stories_incrementStoryViews under Stealth Stories firewall
    _eol_replace(
        cm_path,
        (
            "        if (org.colgram.core.ColgramConfig.isStealthStoriesEnabled()\n"
            "                && object instanceof org.telegram.tgnet.tl.TL_stories.TL_stories_readStories) {\n"
            "            return true;\n"
            "        }"
        ),
        (
            "        if (org.colgram.core.ColgramConfig.isStealthStoriesEnabled()\n"
            "                && (object instanceof org.telegram.tgnet.tl.TL_stories.TL_stories_readStories\n"
            "                        || object instanceof org.telegram.tgnet.tl.TL_stories.TL_stories_incrementStoryViews)) {\n"
            "            return true;\n"
            "        }"
        ),
        "ConnectionsManager.colgramShouldDropFirewallRequest add TL_stories_incrementStoryViews",
        eol_patch_fn,
        marker=("TL_stories_incrementStoryViews", "TLMethod_stories_incrementStoryViews"),
    )

    # 1c. ConnectionsManager.init: clear installer & regId unconditionally under Max Anonymity; normalize installer under Cloak
    _eol_replace(
        cm_path,
        (
            "        if (org.colgram.core.ColgramConfig.isMaxAnonymityEnabled()) {\n"
            '            packageId = "org.telegram.messenger";\n'
            "            if (!enablePushConnection) {\n"
            '                regId = "";\n'
            "            }\n"
            '            cFingerprint = "";\n'
            "            timezoneOffset = 0;\n"
            "        }"
        ),
        (
            "        if (org.colgram.core.ColgramConfig.isMaxAnonymityEnabled()) {\n"
            '            packageId = "org.telegram.messenger";\n'
            '            installer = "";\n'
            '            regId = "";\n'
            '            cFingerprint = "";\n'
            "            timezoneOffset = 0;\n"
            "        } else if (org.colgram.core.ColgramConfig.isCloakEnabled()) {\n"
            '            if (!installer.isEmpty() && !installer.startsWith("com.android.")) {\n'
            '                installer = "";\n'
            "            }\n"
            "        }"
        ),
        "ConnectionsManager.init clear installer/regId under Max Anonymity & normalize installer under Cloak",
        eol_patch_fn,
        marker='            installer = "";\n            regId = "";',
    )

    # 1d. ConnectionsManager.setRegId: suppress device push token under Max Anonymity
    _eol_replace(
        cm_path,
        (
            "        pushString = org.colgram.core.ColgramSessionHygiene.sanitizeDeviceToken(pushString);\n"
            "        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {\n"
            "            native_setRegId(a, pushString);\n"
            "        }"
        ),
        (
            "        pushString = org.colgram.core.ColgramSessionHygiene.sanitizeDeviceToken(pushString);\n"
            "        if (org.colgram.core.ColgramConfig.isMaxAnonymityEnabled()) {\n"
            '            pushString = "";\n'
            "        }\n"
            "        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {\n"
            "            native_setRegId(a, pushString);\n"
            "        }"
        ),
        "ConnectionsManager.setRegId clear regId under Max Anonymity",
        eol_patch_fn,
        marker='if (org.colgram.core.ColgramConfig.isMaxAnonymityEnabled()) {\n            pushString = "";',
    )

    # 1e. ConnectionsManager.onIntegrityCheckClassic: skip under Max Anon OR Cloak & redact raw token log
    _eol_replace(
        cm_path,
        (
            "        if (org.colgram.core.ColgramConfig.isMaxAnonymityEnabled()) {\n"
            '            native_receivedIntegrityCheckClassic(currentAccount, requestToken, nonce, "PLAYINTEGRITY_FAILED_EXCEPTION_UNAVAILABLE");\n'
            "            return;\n"
            "        }"
        ),
        (
            "        if (org.colgram.core.ColgramConfig.isMaxAnonymityEnabled() || org.colgram.core.ColgramConfig.isCloakEnabled()) {\n"
            '            native_receivedIntegrityCheckClassic(currentAccount, requestToken, nonce, "PLAYINTEGRITY_FAILED_EXCEPTION_UNAVAILABLE");\n'
            "            return;\n"
            "        }"
        ),
        "ConnectionsManager.onIntegrityCheckClassic skip under Max Anonymity or Cloak",
        eol_patch_fn,
        marker='if (org.colgram.core.ColgramConfig.isMaxAnonymityEnabled() || org.colgram.core.ColgramConfig.isCloakEnabled()) {\n            native_receivedIntegrityCheckClassic(',
    )
    _eol_replace(
        cm_path,
        '                    FileLog.d("account"+currentAccount+": integrity check successfully gave token: " + token + " in " + (System.currentTimeMillis() - start) + "ms");',
        '                    FileLog.d("account"+currentAccount+": integrity check successfully gave token (<redacted>) in " + (System.currentTimeMillis() - start) + "ms");',
        "ConnectionsManager.onIntegrityCheckClassic redact Play Integrity token log",
        eol_patch_fn,
        marker="integrity check successfully gave token (<redacted>)",
    )

    # 2a. LoginActivity: guard Play Integrity under Max Anon OR Cloak
    _eol_replace(
        login_path,
        (
            "                    if (org.colgram.core.ColgramConfig.isMaxAnonymityEnabled()) {\n"
            '                        resendCodeFromSafetyNet(params, res, "PLAYINTEGRITY_UNAVAILABLE");\n'
            "                        return;\n"
            "                    }"
        ),
        (
            "                    if (org.colgram.core.ColgramConfig.isMaxAnonymityEnabled() || org.colgram.core.ColgramConfig.isCloakEnabled()) {\n"
            '                        resendCodeFromSafetyNet(params, res, "PLAYINTEGRITY_UNAVAILABLE");\n'
            "                        return;\n"
            "                    }"
        ),
        "LoginActivity guard Play Integrity under Max Anonymity or Cloak",
        eol_patch_fn,
        marker='if (org.colgram.core.ColgramConfig.isMaxAnonymityEnabled() || org.colgram.core.ColgramConfig.isCloakEnabled()) {\n                        resendCodeFromSafetyNet(params, res, "PLAYINTEGRITY_UNAVAILABLE");',
    )

    # 2b. LoginActivity: guard SafetyNet.attest under Max Anon OR Cloak
    _eol_replace(
        login_path,
        (
            "                } else {\n"
            "                    SafetyNet.getClient(ApplicationLoader.applicationContext).attest(res.type.nonce, BuildVars.SAFETYNET_KEY)"
        ),
        (
            "                } else {\n"
            "                    if (org.colgram.core.ColgramConfig.isMaxAnonymityEnabled() || org.colgram.core.ColgramConfig.isCloakEnabled()) {\n"
            '                        resendCodeFromSafetyNet(params, res, "SAFETYNET_UNAVAILABLE");\n'
            "                        return;\n"
            "                    }\n"
            "                    SafetyNet.getClient(ApplicationLoader.applicationContext).attest(res.type.nonce, BuildVars.SAFETYNET_KEY)"
        ),
        "LoginActivity guard SafetyNet.attest under Max Anonymity or Cloak",
        eol_patch_fn,
        marker='resendCodeFromSafetyNet(params, res, "SAFETYNET_UNAVAILABLE");',
    )

    # 3a/b. CaptchaController: guard Recaptcha.getTasksClient under Max Anon OR Cloak & redact token log
    _upgrade_or_patch(
        captcha_path,
        [
            (
                "        Recaptcha.getTasksClient(activity.getApplication(), key_id)\n"
                "            .addOnSuccessListener(client -> {\n"
                "                client.executeTask(getAction(action))\n"
                "                    .addOnSuccessListener(token -> {\n"
                '                        FileLog.d("CaptchaController: got token for {action="+action+", key_id="+key_id+"}: " + token);'
            ),
        ],
        (
            "        Recaptcha.getTasksClient(activity.getApplication(), key_id)\n"
            "            .addOnSuccessListener(client -> {\n"
            "                client.executeTask(getAction(action))\n"
            "                    .addOnSuccessListener(token -> {\n"
            "                        if (BuildVars.LOGS_ENABLED) {\n"
            "                            final String tokenPreview = token == null\n"
            '                                ? "null"\n'
            '                                : token.substring(0, Math.min(24, token.length())) + "...";\n'
            "\n"
            '                            FileLog.d("CaptchaController: got token for account=" + currentAccount\n'
            '                                + ", request=" + requestToken\n'
            '                                + ", generation=" + generation\n'
            '                                + ", token=" + tokenPreview\n'
            '                                + ", length=" + (token == null ? 0 : token.length()));\n'
            "                        }"
        ),
        (
            "        if (org.colgram.core.ColgramConfig.isMaxAnonymityEnabled() || org.colgram.core.ColgramConfig.isCloakEnabled()) {\n"
            '            finalRequest.done("RECAPTCHA_FAILED_PRIVACY_BLOCKED");\n'
            "            return;\n"
            "        }\n\n"
            "        Recaptcha.getTasksClient(activity.getApplication(), key_id)\n"
            "            .addOnSuccessListener(client -> {\n"
            "                client.executeTask(getAction(action))\n"
            "                    .addOnSuccessListener(token -> {\n"
            "                        if (BuildVars.LOGS_ENABLED) {\n"
            '                            FileLog.d("CaptchaController: got token for account=" + currentAccount\n'
            '                                + ", request=" + requestToken\n'
            '                                + ", generation=" + generation\n'
            '                                + ", token=<redacted>"\n'
            '                                + ", length=" + (token == null ? 0 : token.length()));\n'
            "                        }"
        ),
        "CaptchaController guard Recaptcha under Max Anonymity/Cloak & redact token log",
        eol_patch_fn,
        marker="RECAPTCHA_FAILED_PRIVACY_BLOCKED",
    )

    # 4. LaunchActivity: guard FirebaseUserActions.end under Max Anon OR Cloak
    _eol_replace(
        launch_path,
        "                            FirebaseUserActions.getInstance(this).end(assistAction);",
        (
            "                            if (!org.colgram.core.ColgramConfig.isMaxAnonymityEnabled() && !org.colgram.core.ColgramConfig.isCloakEnabled()) {\n"
            "                                FirebaseUserActions.getInstance(this).end(assistAction);\n"
            "                            }"
        ),
        "LaunchActivity guard FirebaseUserActions.end under Max Anonymity or Cloak",
        eol_patch_fn,
        marker="if (!org.colgram.core.ColgramConfig.isMaxAnonymityEnabled() && !org.colgram.core.ColgramConfig.isCloakEnabled()) {\n                                FirebaseUserActions.getInstance(this).end(assistAction);",
    )

    # 5a. FileLog: expand privateFields
    _eol_replace(
        filelog_path,
        (
            '            privateFields.add("secret");\n'
            '            privateFields.add("stripped_thumb");\n'
            '            privateFields.add("strippedBitmap");'
        ),
        (
            '            privateFields.add("secret");\n'
            '            privateFields.add("bot_auth_token");\n'
            '            privateFields.add("password");\n'
            '            privateFields.add("token");\n'
            '            privateFields.add("phone_code");\n'
            '            privateFields.add("phone_code_hash");\n'
            '            privateFields.add("play_integrity_token");\n'
            '            privateFields.add("safety_net_token");\n'
            '            privateFields.add("stripped_thumb");\n'
            '            privateFields.add("strippedBitmap");'
        ),
        "FileLog expand privateFields for sensitive auth/attestation tokens",
        eol_patch_fn,
        marker='privateFields.add("play_integrity_token");',
    )

    # 5b. FileLog: redact sensitive logs via ColgramSecurityPolicy.redactSensitiveLogs across e/d/w/fatal
    _eol_replace(
        filelog_path,
        (
            "    public static void e(final String message, final Throwable exception) {\n"
            "        if (!BuildVars.LOGS_ENABLED) {\n"
            "            return;\n"
            "        }\n"
            "        ensureInitied();\n"
            "        Log.e(tag, message, exception);\n"
            "        if (getInstance().streamWriter != null) {\n"
            "            getInstance().logQueue.postRunnable(() -> {\n"
            "                try {\n"
            '                    getInstance().streamWriter.write(getInstance().dateFormat.format(System.currentTimeMillis()) + " E/tmessages: " + message + "\\n");\n'
            "                    getInstance().streamWriter.write(exception.toString());\n"
            "                    StackTraceElement[] stack = exception.getStackTrace();\n"
            "                    for (int a = 0; a < stack.length; a++) {\n"
            '                        getInstance().streamWriter.write(getInstance().dateFormat.format(System.currentTimeMillis()) + " E/tmessages: \\tat " + stack[a] + "\\n");\n'
            "                    }\n"
            "                    getInstance().streamWriter.flush();\n"
            "                } catch (Exception e) {\n"
            "                    e.printStackTrace();\n"
            "                }\n"
            "            });\n"
            "        }\n"
            "    }\n\n"
            "    public static void e(final String message) {\n"
            "        if (!BuildVars.LOGS_ENABLED) {\n"
            "            return;\n"
            "        }\n"
            "        ensureInitied();\n"
            "        Log.e(tag, message);\n"
            "        if (getInstance().streamWriter != null) {\n"
            "            getInstance().logQueue.postRunnable(() -> {\n"
            "                try {\n"
            '                    getInstance().streamWriter.write(getInstance().dateFormat.format(System.currentTimeMillis()) + " E/tmessages: " + message + "\\n");\n'
            "                    getInstance().streamWriter.flush();\n"
            "                } catch (Exception e) {\n"
            "                    e.printStackTrace();\n"
            "                }\n"
            "            });\n"
            "        }\n"
            "    }"
        ),
        (
            "    private static String colgramRedact(String raw) {\n"
            "        if (raw == null || raw.isEmpty()) return raw;\n"
            "        try {\n"
            "            return org.colgram.core.ColgramSecurityPolicy.redactSensitiveLogs(raw);\n"
            "        } catch (Throwable ignored) {\n"
            "            return raw;\n"
            "        }\n"
            "    }\n\n"
            "    public static void e(final String message, final Throwable exception) {\n"
            "        if (!BuildVars.LOGS_ENABLED) {\n"
            "            return;\n"
            "        }\n"
            "        ensureInitied();\n"
            "        final String safeMsg = colgramRedact(message);\n"
            "        Log.e(tag, safeMsg, exception);\n"
            "        if (getInstance().streamWriter != null) {\n"
            "            getInstance().logQueue.postRunnable(() -> {\n"
            "                try {\n"
            '                    getInstance().streamWriter.write(getInstance().dateFormat.format(System.currentTimeMillis()) + " E/tmessages: " + safeMsg + "\\n");\n'
            "                    getInstance().streamWriter.write(colgramRedact(String.valueOf(exception)));\n"
            "                    StackTraceElement[] stack = exception.getStackTrace();\n"
            "                    for (int a = 0; a < stack.length; a++) {\n"
            '                        getInstance().streamWriter.write(getInstance().dateFormat.format(System.currentTimeMillis()) + " E/tmessages: \\tat " + stack[a] + "\\n");\n'
            "                    }\n"
            "                    getInstance().streamWriter.flush();\n"
            "                } catch (Exception e) {\n"
            "                    e.printStackTrace();\n"
            "                }\n"
            "            });\n"
            "        }\n"
            "    }\n\n"
            "    public static void e(final String message) {\n"
            "        if (!BuildVars.LOGS_ENABLED) {\n"
            "            return;\n"
            "        }\n"
            "        ensureInitied();\n"
            "        final String safeMsg = colgramRedact(message);\n"
            "        Log.e(tag, safeMsg);\n"
            "        if (getInstance().streamWriter != null) {\n"
            "            getInstance().logQueue.postRunnable(() -> {\n"
            "                try {\n"
            '                    getInstance().streamWriter.write(getInstance().dateFormat.format(System.currentTimeMillis()) + " E/tmessages: " + safeMsg + "\\n");\n'
            "                    getInstance().streamWriter.flush();\n"
            "                } catch (Exception e) {\n"
            "                    e.printStackTrace();\n"
            "                }\n"
            "            });\n"
            "        }\n"
            "    }"
        ),
        "FileLog.e redact sensitive logs via ColgramSecurityPolicy",
        eol_patch_fn,
        marker="private static String colgramRedact(String raw)",
    )
    _eol_replace(
        filelog_path,
        (
            "    public static void d(final String message) {\n"
            "        if (!BuildVars.LOGS_ENABLED) {\n"
            "            return;\n"
            "        }\n"
            "        ensureInitied();\n"
            "        Log.d(tag, message);\n"
            "        if (getInstance().streamWriter != null) {\n"
            "            getInstance().logQueue.postRunnable(() -> {\n"
            "                try {\n"
            '                    getInstance().streamWriter.write(getInstance().dateFormat.format(System.currentTimeMillis()) + " D/tmessages: " + message + "\\n");\n'
            "                    getInstance().streamWriter.flush();\n"
            "                } catch (Exception e) {\n"
            "                    e.printStackTrace();\n"
            "                    if (AndroidUtilities.isENOSPC(e)) {\n"
            "                        LaunchActivity.checkFreeDiscSpaceStatic(1);\n"
            "                    }\n"
            "                }\n"
            "            });\n"
            "        }\n"
            "    }\n\n"
            "    public static void w(final String message) {\n"
            "        if (!BuildVars.LOGS_ENABLED) {\n"
            "            return;\n"
            "        }\n"
            "        ensureInitied();\n"
            "        Log.w(tag, message);\n"
            "        if (getInstance().streamWriter != null) {\n"
            "            getInstance().logQueue.postRunnable(() -> {\n"
            "                try {\n"
            '                    getInstance().streamWriter.write(getInstance().dateFormat.format(System.currentTimeMillis()) + " W/tmessages: " + message + "\\n");\n'
            "                    getInstance().streamWriter.flush();\n"
            "                } catch (Exception e) {\n"
            "                    e.printStackTrace();\n"
            "                }\n"
            "            });\n"
            "        }\n"
            "    }"
        ),
        (
            "    public static void d(final String message) {\n"
            "        if (!BuildVars.LOGS_ENABLED) {\n"
            "            return;\n"
            "        }\n"
            "        ensureInitied();\n"
            "        final String safeMsg = colgramRedact(message);\n"
            "        Log.d(tag, safeMsg);\n"
            "        if (getInstance().streamWriter != null) {\n"
            "            getInstance().logQueue.postRunnable(() -> {\n"
            "                try {\n"
            '                    getInstance().streamWriter.write(getInstance().dateFormat.format(System.currentTimeMillis()) + " D/tmessages: " + safeMsg + "\\n");\n'
            "                    getInstance().streamWriter.flush();\n"
            "                } catch (Exception e) {\n"
            "                    e.printStackTrace();\n"
            "                    if (AndroidUtilities.isENOSPC(e)) {\n"
            "                        LaunchActivity.checkFreeDiscSpaceStatic(1);\n"
            "                    }\n"
            "                }\n"
            "            });\n"
            "        }\n"
            "    }\n\n"
            "    public static void w(final String message) {\n"
            "        if (!BuildVars.LOGS_ENABLED) {\n"
            "            return;\n"
            "        }\n"
            "        ensureInitied();\n"
            "        final String safeMsg = colgramRedact(message);\n"
            "        Log.w(tag, safeMsg);\n"
            "        if (getInstance().streamWriter != null) {\n"
            "            getInstance().logQueue.postRunnable(() -> {\n"
            "                try {\n"
            '                    getInstance().streamWriter.write(getInstance().dateFormat.format(System.currentTimeMillis()) + " W/tmessages: " + safeMsg + "\\n");\n'
            "                    getInstance().streamWriter.flush();\n"
            "                } catch (Exception e) {\n"
            "                    e.printStackTrace();\n"
            "                }\n"
            "            });\n"
            "        }\n"
            "    }"
        ),
        "FileLog.d and FileLog.w redact sensitive logs via ColgramSecurityPolicy",
        eol_patch_fn,
        marker="Log.d(tag, safeMsg);",
    )
    _eol_replace(
        filelog_path,
        '                    getInstance().streamWriter.write(getInstance().dateFormat.format(System.currentTimeMillis()) + " E/tmessages: " + e + "\\n");',
        '                    getInstance().streamWriter.write(getInstance().dateFormat.format(System.currentTimeMillis()) + " E/tmessages: " + colgramRedact(String.valueOf(e)) + "\\n");',
        "FileLog.e(Throwable) redact exception line",
        eol_patch_fn,
        marker='" E/tmessages: " + colgramRedact(String.valueOf(e))',
    )
    _eol_replace(
        filelog_path,
        '                    getInstance().streamWriter.write(getInstance().dateFormat.format(System.currentTimeMillis()) + " FATAL/tmessages: " + e + "\\n");',
        '                    getInstance().streamWriter.write(getInstance().dateFormat.format(System.currentTimeMillis()) + " FATAL/tmessages: " + colgramRedact(String.valueOf(e)) + "\\n");',
        "FileLog.fatal(Throwable) redact exception line",
        eol_patch_fn,
        marker='" FATAL/tmessages: " + colgramRedact(String.valueOf(e))',
    )


def _patch_webview_and_bot_location(repo_path: str, eol_patch_fn) -> None:
    ui = os.path.join(repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "ui")
    bot_wv = os.path.join(ui, "web", "BotWebViewContainer.java")
    bot_loc = os.path.join(ui, "bots", "BotLocation.java")
    wv_act = os.path.join(ui, "WebviewActivity.java")
    article_v = os.path.join(ui, "ArticleViewer.java")
    payment_act = os.path.join(ui, "PaymentFormActivity.java")
    embed_bs = os.path.join(ui, "Components", "EmbedBottomSheet.java")
    pv_wv = os.path.join(ui, "Components", "PhotoViewerWebView.java")
    wp_v = os.path.join(ui, "Components", "WebPlayerView.java")
    wiv = os.path.join(ui, "web", "WebInstantView.java")

    # 6a. BotWebViewContainer: download long-pressed image through ColgramBrowserRoutes.openConnection
    #     with Android 10+ (API 29+) MediaStore.Downloads scoped storage support + UI error notice on failure.
    _cg28_old_download_block = (
        "                                } else if (which == 1) {\n"
        "                                    try {\n"
        '                                        String rawFilename = URLUtil.guessFileName(imageUrl, null, "image/*");\n'
        "                                        if (rawFilename == null || rawFilename.trim().isEmpty()) {\n"
        '                                            rawFilename = "image.png";\n'
        "                                        }\n"
        "                                        final String safeFilename = rawFilename.replace('/', '_').replace('\\\\', '_').replace(\"..\", \"_\");\n"
        "                                        final Context dlCtx = getContext().getApplicationContext();\n"
        "                                        if (botWebViewContainer != null) {\n"
        "                                            BulletinFactory.of(botWebViewContainer, botWebViewContainer.resourcesProvider)\n"
        "                                                    .createSimpleBulletin(R.raw.ic_download, AndroidUtilities.replaceTags(formatString(R.string.WebDownloadingFile, safeFilename)))\n"
        "                                                    .show(true);\n"
        "                                        }\n"
        "                                        org.telegram.messenger.Utilities.globalQueue.postRunnable(() -> {\n"
        "                                            java.net.URLConnection conn = null;\n"
        "                                            try {\n"
        "                                                conn = org.telegram.ui.ColgramBrowserRoutes.openConnection(new URL(imageUrl));\n"
        "                                                conn.setConnectTimeout(15000);\n"
        "                                                conn.setReadTimeout(30000);\n"
        "                                                java.io.File outDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);\n"
        "                                                if (outDir == null || (!outDir.exists() && !outDir.mkdirs()) || !outDir.canWrite()) {\n"
        "                                                    outDir = dlCtx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);\n"
        "                                                }\n"
        "                                                if (outDir == null) return;\n"
        "                                                if (!outDir.exists()) outDir.mkdirs();\n"
        "                                                java.io.File outFile = new java.io.File(outDir, safeFilename);\n"
        "                                                if (outFile.exists()) {\n"
        '                                                    outFile = new java.io.File(outDir, System.currentTimeMillis() + "_" + safeFilename);\n'
        "                                                }\n"
        "                                                try (InputStream in = conn.getInputStream();\n"
        "                                                     FileOutputStream fos = new FileOutputStream(outFile)) {\n"
        "                                                    byte[] buf = new byte[16384];\n"
        "                                                    int n;\n"
        "                                                    while ((n = in.read(buf)) > 0) {\n"
        "                                                        fos.write(buf, 0, n);\n"
        "                                                    }\n"
        "                                                }\n"
        "                                                try {\n"
        '                                                    android.media.MediaScannerConnection.scanFile(dlCtx, new String[]{outFile.getAbsolutePath()}, new String[]{"image/*"}, null);\n'
        "                                                } catch (Throwable ignored) {}\n"
        "                                            } catch (Throwable dlErr) {\n"
        "                                                FileLog.e(dlErr);\n"
        "                                            } finally {\n"
        "                                                if (conn instanceof java.net.HttpURLConnection) {\n"
        "                                                    try { ((java.net.HttpURLConnection) conn).disconnect(); } catch (Throwable ignored) {}\n"
        "                                                }\n"
        "                                            }\n"
        "                                        });\n"
        "                                    } catch (Exception e2) {\n"
        "                                        FileLog.e(e2);\n"
        "                                    }"
    )
    _upstream_download_block = (
        "                                } else if (which == 1) {\n"
        "                                    try {\n"
        '                                        String filename = URLUtil.guessFileName(imageUrl, null, "image/*");\n'
        "                                        if (filename == null) {\n"
        '                                            filename = "image.png";\n'
        "                                        }\n\n"
        "                                        DownloadManager.Request request = new DownloadManager.Request(Uri.parse(imageUrl));\n"
        '                                        request.setMimeType("image/*");\n'
        "                                        request.setDescription(getString(R.string.WebDownloading));\n"
        "                                        request.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);\n"
        "                                        request.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, filename);\n"
        "                                        DownloadManager downloadManager = (DownloadManager) getContext().getSystemService(Context.DOWNLOAD_SERVICE);\n"
        "                                        if (downloadManager != null) {\n"
        "                                            downloadManager.enqueue(request);\n"
        "                                        }\n\n"
        "                                        if (botWebViewContainer != null) {\n"
        "                                            BulletinFactory.of(botWebViewContainer, botWebViewContainer.resourcesProvider)\n"
        "                                                    .createSimpleBulletin(R.raw.ic_download, AndroidUtilities.replaceTags(formatString(R.string.WebDownloadingFile, filename)))\n"
        "                                                    .show(true);\n"
        "                                        }\n"
        "                                    } catch (Exception e2) {\n"
        "                                        FileLog.e(e2);\n"
        "                                    }"
    )
    _cg41_mediastore_download_block = (
        "                                } else if (which == 1) {\n"
        "                                    // colgram-cg41-webview-mediastore-download\n"
        "                                    try {\n"
        '                                        String rawFilename = URLUtil.guessFileName(imageUrl, null, "image/*");\n'
        "                                        if (rawFilename == null || rawFilename.trim().isEmpty()) {\n"
        '                                            rawFilename = "image.png";\n'
        "                                        }\n"
        "                                        final String safeFilename = rawFilename.replace('/', '_').replace('\\\\', '_').replace(\"..\", \"_\");\n"
        "                                        final Context dlCtx = getContext().getApplicationContext();\n"
        "                                        if (botWebViewContainer != null) {\n"
        "                                            BulletinFactory.of(botWebViewContainer, botWebViewContainer.resourcesProvider)\n"
        "                                                    .createSimpleBulletin(R.raw.ic_download, AndroidUtilities.replaceTags(formatString(R.string.WebDownloadingFile, safeFilename)))\n"
        "                                                    .show(true);\n"
        "                                        }\n"
        "                                        org.telegram.messenger.Utilities.globalQueue.postRunnable(() -> {\n"
        "                                            java.net.URLConnection conn = null;\n"
        "                                            try {\n"
        "                                                conn = org.telegram.ui.ColgramBrowserRoutes.openConnection(new URL(imageUrl));\n"
        "                                                conn.setConnectTimeout(15000);\n"
        "                                                conn.setReadTimeout(30000);\n"
        "                                                String rawMime = conn.getContentType();\n"
        '                                                String mimeType = "image/*";\n'
        "                                                if (rawMime != null) {\n"
        "                                                    int semi = rawMime.indexOf(';');\n"
        "                                                    String cleanMime = (semi >= 0 ? rawMime.substring(0, semi) : rawMime).trim();\n"
        "                                                    if (!cleanMime.isEmpty()) {\n"
        "                                                        mimeType = cleanMime;\n"
        "                                                    }\n"
        "                                                }\n"
        "                                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {\n"
        "                                                    android.content.ContentResolver resolver = dlCtx.getContentResolver();\n"
        "                                                    android.content.ContentValues values = new android.content.ContentValues();\n"
        "                                                    values.put(android.provider.MediaStore.Downloads.DISPLAY_NAME, safeFilename);\n"
        "                                                    values.put(android.provider.MediaStore.Downloads.MIME_TYPE, mimeType);\n"
        "                                                    values.put(android.provider.MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);\n"
        "                                                    values.put(android.provider.MediaStore.Downloads.IS_PENDING, 1);\n"
        "                                                    android.net.Uri itemUri = resolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);\n"
        "                                                    if (itemUri == null) {\n"
        '                                                        throw new java.io.IOException("MediaStore.Downloads insert returned null");\n'
        "                                                    }\n"
        "                                                    boolean writeOk = false;\n"
        "                                                    try (InputStream in = conn.getInputStream();\n"
        "                                                         java.io.OutputStream out = resolver.openOutputStream(itemUri)) {\n"
        "                                                        if (out == null) {\n"
        '                                                            throw new java.io.IOException("MediaStore.Downloads openOutputStream returned null");\n'
        "                                                        }\n"
        "                                                        byte[] buf = new byte[16384];\n"
        "                                                        int n;\n"
        "                                                        while ((n = in.read(buf)) > 0) {\n"
        "                                                            out.write(buf, 0, n);\n"
        "                                                        }\n"
        "                                                        out.flush();\n"
        "                                                        writeOk = true;\n"
        "                                                    } finally {\n"
        "                                                        if (writeOk) {\n"
        "                                                            android.content.ContentValues doneValues = new android.content.ContentValues();\n"
        "                                                            doneValues.put(android.provider.MediaStore.Downloads.IS_PENDING, 0);\n"
        "                                                            try { resolver.update(itemUri, doneValues, null, null); } catch (Throwable ignored) {}\n"
        "                                                        } else {\n"
        "                                                            try { resolver.delete(itemUri, null, null); } catch (Throwable ignored) {}\n"
        "                                                        }\n"
        "                                                    }\n"
        "                                                } else {\n"
        "                                                    java.io.File outDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);\n"
        "                                                    if (outDir == null || (!outDir.exists() && !outDir.mkdirs()) || !outDir.canWrite()) {\n"
        "                                                        outDir = dlCtx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);\n"
        "                                                    }\n"
        "                                                    if (outDir == null) {\n"
        '                                                        throw new java.io.IOException("Downloads directory unavailable");\n'
        "                                                    }\n"
        "                                                    if (!outDir.exists()) outDir.mkdirs();\n"
        "                                                    java.io.File outFile = new java.io.File(outDir, safeFilename);\n"
        "                                                    if (outFile.exists()) {\n"
        '                                                        outFile = new java.io.File(outDir, System.currentTimeMillis() + "_" + safeFilename);\n'
        "                                                    }\n"
        "                                                    try (InputStream in = conn.getInputStream();\n"
        "                                                         FileOutputStream fos = new FileOutputStream(outFile)) {\n"
        "                                                        byte[] buf = new byte[16384];\n"
        "                                                        int n;\n"
        "                                                        while ((n = in.read(buf)) > 0) {\n"
        "                                                            fos.write(buf, 0, n);\n"
        "                                                        }\n"
        "                                                    }\n"
        "                                                    try {\n"
        "                                                        android.media.MediaScannerConnection.scanFile(dlCtx, new String[]{outFile.getAbsolutePath()}, new String[]{mimeType}, null);\n"
        "                                                    } catch (Throwable ignored) {}\n"
        "                                                }\n"
        "                                            } catch (Throwable dlErr) {\n"
        "                                                FileLog.e(dlErr);\n"
        "                                                AndroidUtilities.runOnUIThread(() -> {\n"
        "                                                    try {\n"
        "                                                        if (botWebViewContainer != null) {\n"
        "                                                            BulletinFactory.of(botWebViewContainer, botWebViewContainer.resourcesProvider)\n"
        "                                                                    .createErrorBulletin(LocaleController.getString(R.string.UnknownError))\n"
        "                                                                    .show(true);\n"
        "                                                        }\n"
        "                                                    } catch (Throwable ignored) {}\n"
        "                                                });\n"
        "                                            } finally {\n"
        "                                                if (conn instanceof java.net.HttpURLConnection) {\n"
        "                                                    try { ((java.net.HttpURLConnection) conn).disconnect(); } catch (Throwable ignored) {}\n"
        "                                                }\n"
        "                                            }\n"
        "                                        });\n"
        "                                    } catch (Exception e2) {\n"
        "                                        FileLog.e(e2);\n"
        "                                    }"
    )
    _bwv_cur = ""
    if os.path.isfile(bot_wv):
        with open(bot_wv, "r", encoding="utf-8", errors="ignore") as _fh:
            _bwv_cur = _fh.read().replace("\r\n", "\n")
    _bwv_anchor = _cg28_old_download_block if _cg28_old_download_block in _bwv_cur else _upstream_download_block
    _eol_replace(
        bot_wv,
        _bwv_anchor,
        _cg41_mediastore_download_block,
        "BotWebViewContainer route long-press image download through ColgramBrowserRoutes.openConnection with MediaStore.Downloads (CG28+CG41)",
        eol_patch_fn,
        marker="// colgram-cg41-webview-mediastore-download",
    )

    # 6b. BotWebViewContainer: deny onGeolocationPermissionsShowPrompt when shouldBlockBotLocation()
    _eol_replace(
        bot_wv,
        (
            "                @Override\n"
            "                public void onGeolocationPermissionsShowPrompt(String origin, GeolocationPermissions.Callback callback) {\n"
            "                    if (botWebViewContainer == null || botWebViewContainer.parentActivity == null) {"
        ),
        (
            "                @Override\n"
            "                public void onGeolocationPermissionsShowPrompt(String origin, GeolocationPermissions.Callback callback) {\n"
            "                    if (org.colgram.core.ColgramHookHandler.shouldBlockBotLocation()) {\n"
            '                        d("onGeolocationPermissionsShowPrompt: blocked by Colgram privacy policy");\n'
            "                        callback.invoke(origin, false, false);\n"
            "                        return;\n"
            "                    }\n"
            "                    if (botWebViewContainer == null || botWebViewContainer.parentActivity == null) {"
        ),
        "BotWebViewContainer.onGeolocationPermissionsShowPrompt shouldBlockBotLocation guard",
        eol_patch_fn,
        marker='d("onGeolocationPermissionsShowPrompt: blocked by Colgram privacy policy");',
    )

    # 7a. BotLocation.request: deny immediately when shouldBlockBotLocation()
    _eol_replace(
        bot_loc,
        (
            "    public void request(Utilities.Callback2<Boolean, Boolean> whenDone) {\n"
            "        final Activity activity = getActivity();\n"
            "        if (activity == null) return;\n\n"
            "        if (!deviceHasLocation()) {"
        ),
        (
            "    public void request(Utilities.Callback2<Boolean, Boolean> whenDone) {\n"
            "        final Activity activity = getActivity();\n"
            "        if (activity == null) return;\n\n"
            "        if (org.colgram.core.ColgramHookHandler.shouldBlockBotLocation() || !deviceHasLocation()) {"
        ),
        "BotLocation.request shouldBlockBotLocation guard",
        eol_patch_fn,
        marker="if (org.colgram.core.ColgramHookHandler.shouldBlockBotLocation() || !deviceHasLocation()) {",
    )

    # 7b. BotLocation.checkObject: report available=false when shouldBlockBotLocation()
    _eol_replace(
        bot_loc,
        (
            "    public JSONObject checkObject() {\n"
            "        JSONObject obj = new JSONObject();\n"
            "        try {\n"
            '            obj.put("available", deviceHasLocation());\n'
            "            if (deviceHasLocation()) {"
        ),
        (
            "    public JSONObject checkObject() {\n"
            "        JSONObject obj = new JSONObject();\n"
            "        try {\n"
            "            boolean colgramAvail = !org.colgram.core.ColgramHookHandler.shouldBlockBotLocation() && deviceHasLocation();\n"
            '            obj.put("available", colgramAvail);\n'
            "            if (colgramAvail) {"
        ),
        "BotLocation.checkObject shouldBlockBotLocation guard",
        eol_patch_fn,
        marker="boolean colgramAvail = !org.colgram.core.ColgramHookHandler.shouldBlockBotLocation() && deviceHasLocation();",
    )

    # 8. Route 7 unsynchronized WebViews via ColgramBrowserRoutes.loadUrl(...)
    _eol_replace(
        wv_act,
        "        if (isOpen && !backward && webView != null) {\n            webView.loadUrl(currentUrl);\n        }",
        "        if (isOpen && !backward && webView != null) {\n            ColgramBrowserRoutes.loadUrl(webView, currentUrl);\n        }",
        "WebviewActivity.onTransitionAnimationEnd route loadUrl via ColgramBrowserRoutes",
        eol_patch_fn,
        marker="ColgramBrowserRoutes.loadUrl(webView, currentUrl);",
    )
    _eol_replace(
        wv_act,
        "                webView.loadUrl(currentUrl = url.url);",
        "                ColgramBrowserRoutes.loadUrl(webView, currentUrl = url.url);",
        "WebviewActivity.reloadStats route loadUrl via ColgramBrowserRoutes",
        eol_patch_fn,
        marker="ColgramBrowserRoutes.loadUrl(webView, currentUrl = url.url);",
    )
    _eol_replace(
        article_v,
        "                        webView.loadUrl(currentBlock.url, args);",
        "                        ColgramBrowserRoutes.loadUrl(webView, currentBlock.url, args);",
        "ArticleViewer BlockEmbedCell route loadUrl via ColgramBrowserRoutes (1)",
        eol_patch_fn,
        marker="                        ColgramBrowserRoutes.loadUrl(webView, currentBlock.url, args);",
    )
    _eol_replace(
        article_v,
        "                                webView.loadUrl(currentBlock.url, args);",
        "                                ColgramBrowserRoutes.loadUrl(webView, currentBlock.url, args);",
        "ArticleViewer BlockEmbedCell route loadUrl via ColgramBrowserRoutes (2)",
        eol_patch_fn,
        marker="                                ColgramBrowserRoutes.loadUrl(webView, currentBlock.url, args);",
    )
    _eol_replace(
        payment_act,
        (
            "                    if (paymentFormMethod != null) {\n"
            "                        webView.loadUrl(webViewUrl = paymentFormMethod.url);\n"
            "                    } else {\n"
            "                        webView.loadUrl(webViewUrl = paymentForm.url);\n"
            "                    }"
        ),
        (
            "                    if (paymentFormMethod != null) {\n"
            "                        ColgramBrowserRoutes.loadUrl(webView, webViewUrl = paymentFormMethod.url);\n"
            "                    } else {\n"
            "                        ColgramBrowserRoutes.loadUrl(webView, webViewUrl = paymentForm.url);\n"
            "                    }"
        ),
        "PaymentFormActivity route form loadUrl via ColgramBrowserRoutes",
        eol_patch_fn,
        marker="ColgramBrowserRoutes.loadUrl(webView, webViewUrl = paymentFormMethod.url);",
    )
    _eol_replace(
        payment_act,
        "                            webView.loadUrl(webViewUrl = ((TLRPC.TL_payments_paymentVerificationNeeded) response).url);",
        "                            ColgramBrowserRoutes.loadUrl(webView, webViewUrl = ((TLRPC.TL_payments_paymentVerificationNeeded) response).url);",
        "PaymentFormActivity route verification loadUrl via ColgramBrowserRoutes",
        eol_patch_fn,
        marker="ColgramBrowserRoutes.loadUrl(webView, webViewUrl = ((TLRPC.TL_payments_paymentVerificationNeeded) response).url);",
    )
    _eol_replace(
        payment_act,
        "            if (invoked) {\n                webView.loadUrl(webViewUrl);\n                shouldNavigateBack = false;",
        "            if (invoked) {\n                ColgramBrowserRoutes.loadUrl(webView, webViewUrl);\n                shouldNavigateBack = false;",
        "PaymentFormActivity route invoked loadUrl via ColgramBrowserRoutes",
        eol_patch_fn,
        marker="ColgramBrowserRoutes.loadUrl(webView, webViewUrl);",
    )
    _eol_replace(
        embed_bs,
        "                try {\n                    webView.loadUrl(embedUrl, args);\n                } catch (Exception e) {",
        "                try {\n                    org.telegram.ui.ColgramBrowserRoutes.loadUrl(webView, embedUrl, args);\n                } catch (Exception e) {",
        "EmbedBottomSheet route loadUrl via ColgramBrowserRoutes (1)",
        eol_patch_fn,
        marker="                    org.telegram.ui.ColgramBrowserRoutes.loadUrl(webView, embedUrl, args);",
    )
    _eol_replace(
        embed_bs,
        "                        } else {\n                            webView.loadUrl(embedUrl, args);\n                        }",
        "                        } else {\n                            org.telegram.ui.ColgramBrowserRoutes.loadUrl(webView, embedUrl, args);\n                        }",
        "EmbedBottomSheet route loadUrl via ColgramBrowserRoutes (2)",
        eol_patch_fn,
        marker="                            org.telegram.ui.ColgramBrowserRoutes.loadUrl(webView, embedUrl, args);",
    )
    _eol_replace(
        pv_wv,
        "                webView.loadUrl(webPage.embed_url, args);",
        "                org.telegram.ui.ColgramBrowserRoutes.loadUrl(webView, webPage.embed_url, args);",
        "PhotoViewerWebView route loadUrl via ColgramBrowserRoutes",
        eol_patch_fn,
        marker="org.telegram.ui.ColgramBrowserRoutes.loadUrl(webView, webPage.embed_url, args);",
    )
    _eol_replace(
        wp_v,
        '                                            webView.loadUrl("data:text/html;charset=utf-8;base64," + base64);',
        '                                            org.telegram.ui.ColgramBrowserRoutes.loadUrl(webView, "data:text/html;charset=utf-8;base64," + base64);',
        "WebPlayerView route loadUrl via ColgramBrowserRoutes",
        eol_patch_fn,
        marker='org.telegram.ui.ColgramBrowserRoutes.loadUrl(webView, "data:text/html;charset=utf-8;base64," + base64);',
    )
    _eol_replace(
        wiv,
        '        }, "Instant");\n        webView.loadUrl(url);\n    }',
        '        }, "Instant");\n        org.telegram.ui.ColgramBrowserRoutes.loadUrl(webView, url);\n    }',
        "WebInstantView route loadUrl via ColgramBrowserRoutes",
        eol_patch_fn,
        marker="org.telegram.ui.ColgramBrowserRoutes.loadUrl(webView, url);",
    )


def _patch_antidelete_forward_and_lifecycle(repo_path: str, eol_patch_fn) -> None:
    src = os.path.join(repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram")
    ms_path = os.path.join(src, "messenger", "MessagesStorage.java")
    mc_path = os.path.join(src, "messenger", "MessagesController.java")
    smh_path = os.path.join(src, "messenger", "SendMessagesHelper.java")
    chat_path = os.path.join(src, "ui", "ChatActivity.java")
    share_path = os.path.join(src, "ui", "Components", "ShareAlert.java")
    epa_path = os.path.join(src, "ui", "Components", "EmojiPacksAlert.java")
    uia_path = os.path.join(src, "ui", "UserInfoActivity.java")
    ev_path = os.path.join(src, "ui", "Components", "EmojiView.java")
    caev_path = os.path.join(src, "ui", "Components", "ChatActivityEnterView.java")
    voip_path = os.path.join(src, "ui", "Components", "voip", "VoIPHelper.java")

    # 9a. MessagesStorage.deleteDialog: allow user's own manual Clear History (deleteDialog(did, 1)); clear preserved marker
    _eol_replace(
        ms_path,
        (
            "                boolean colgramDialogMuted = MessagesController.getInstance(currentAccount).isDialogMuted(did, 0);\n"
            "                if (messagesOnly == 1 && org.colgram.core.ColgramHookHandler.shouldPreserveDeletedForDialog(did, colgramDialogMuted)) {\n"
            '                    org.colgram.core.ColgramHookHandler.hookShouldPreventDialogDelete(did, "", colgramDialogMuted);\n'
            '                    database.executeFast("UPDATE dialogs SET unread_count = 0, unread_count_i = 0 WHERE did = " + did).stepThis().dispose();\n'
            "                    return;\n"
            "                }"
        ),
        (
            "                // colgram-cg28-allow-manual-clear: never block user-initiated deleteDialog(did, 1)\n"
            "                if (messagesOnly == 0 || messagesOnly == 1) {\n"
            "                    org.colgram.core.ColgramHookHandler.unmarkDialogDeleted(currentAccount, did);\n"
            "                }"
        ),
        "MessagesStorage.deleteDialog allow manual Clear History and clear deleted-dialog marker",
        eol_patch_fn,
        marker="// colgram-cg28-allow-manual-clear",
    )

    # 9b. MessagesStorage.markMessagesAsDeleted(channelId, mid, ...): stop marking active channels in deleted_dialogs on available_min_id bumps
    _eol_replace(
        ms_path,
        (
            "            Runnable preserveTask = () -> {\n"
            "                long did = -channelId;\n"
            '                org.colgram.core.ColgramHookHandler.hookShouldPreventDialogDelete(did, "");\n'
            "                SQLiteCursor cur = null;"
        ),
        (
            "            Runnable preserveTask = () -> {\n"
            "                long did = -channelId;\n"
            "                // colgram-cg28-no-active-channel-tombstone: do not stamp active channels into deleted_dialogs on available_min_id bump\n"
            "                SQLiteCursor cur = null;"
        ),
        "MessagesStorage.markMessagesAsDeleted stop stamping active channel into deleted_dialogs",
        eol_patch_fn,
        marker="// colgram-cg28-no-active-channel-tombstone",
    )

    # 9c. MessagesStorage: apply keepClauseCh to messages_topics & media_v4 alongside messages_v2
    _upgrade_or_patch(
        ms_path,
        [
            (
                "            String keepClauseCh = colgramAntiDeleteNotInClause(-channelId);\n"
                '            database.executeFast(String.format(Locale.US, "DELETE FROM messages_v2 WHERE uid = %d AND mid <= %d%s", -channelId, mid, keepClauseCh)).stepThis().dispose();\n'
                '            database.executeFast(String.format(Locale.US, "DELETE FROM messages_topics WHERE uid = %d AND mid <= %d", -channelId, mid)).stepThis().dispose();\n'
                '            database.executeFast(String.format(Locale.US, "DELETE FROM media_v4 WHERE uid = %d AND mid <= %d", -channelId, mid)).stepThis().dispose();'
            ),
        ],
        (
            "            String keepClauseCh = colgramAntiDeleteNotInClause(-channelId);\n"
            '            database.executeFast(String.format(Locale.US, "DELETE FROM messages_v2 WHERE uid = %d AND mid <= %d%s", -channelId, mid, keepClauseCh)).stepThis().dispose();\n'
            '            database.executeFast(String.format(Locale.US, "DELETE FROM widget_state WHERE uid = %d AND mid <= %d%s", -channelId, mid, keepClauseCh)).stepThis().dispose();\n'
            '            database.executeFast(String.format(Locale.US, "DELETE FROM widget_heights WHERE uid = %d AND mid <= %d%s", -channelId, mid, keepClauseCh)).stepThis().dispose();\n'
            '            database.executeFast(String.format(Locale.US, "DELETE FROM messages_topics WHERE uid = %d AND mid <= %d", -channelId, mid)).stepThis().dispose();\n'
            '            database.executeFast(String.format(Locale.US, "DELETE FROM media_v4 WHERE uid = %d AND mid <= %d", -channelId, mid)).stepThis().dispose();'
        ),
        (
            "            String keepClauseCh = colgramAntiDeleteNotInClause(-channelId);\n"
            '            database.executeFast(String.format(Locale.US, "DELETE FROM messages_v2 WHERE uid = %d AND mid <= %d%s", -channelId, mid, keepClauseCh)).stepThis().dispose();\n'
            '            database.executeFast(String.format(Locale.US, "DELETE FROM widget_state WHERE uid = %d AND mid <= %d%s", -channelId, mid, keepClauseCh)).stepThis().dispose();\n'
            '            database.executeFast(String.format(Locale.US, "DELETE FROM widget_heights WHERE uid = %d AND mid <= %d%s", -channelId, mid, keepClauseCh)).stepThis().dispose();\n'
            '            database.executeFast(String.format(Locale.US, "DELETE FROM messages_topics WHERE uid = %d AND mid <= %d%s", -channelId, mid, keepClauseCh)).stepThis().dispose();\n'
            '            database.executeFast(String.format(Locale.US, "DELETE FROM media_v4 WHERE uid = %d AND mid <= %d%s", -channelId, mid, keepClauseCh)).stepThis().dispose();'
        ),
        "MessagesStorage apply keepClauseCh to messages_topics and media_v4",
        eol_patch_fn,
        marker='"DELETE FROM messages_topics WHERE uid = %d AND mid <= %d%s", -channelId, mid, keepClauseCh',
    )

    # 10. MessagesController: stop stamping active channels into deleted_dialogs on clearHistoryMessagesFinal (available_min_id bump)
    _eol_replace(
        mc_path,
        (
            "            if (clearHistoryMessagesFinal != null) {\n"
            "                if (org.colgram.core.ColgramConfig.isAntiDeleteEnabled()) {\n"
            "                    for (int a = 0, size = clearHistoryMessagesFinal.size(); a < size; a++) {\n"
            "                        long did = -clearHistoryMessagesFinal.keyAt(a);\n"
            '                        org.colgram.core.ColgramHookHandler.hookShouldPreventDialogDelete(did, "");\n'
            "                    }\n"
            "                    getNotificationCenter().postNotificationName(NotificationCenter.dialogsNeedReload);\n"
            "                } else {"
        ),
        (
            "            if (clearHistoryMessagesFinal != null) {\n"
            "                if (org.colgram.core.ColgramConfig.isAntiDeleteEnabled()) {\n"
            "                    // colgram-cg28-no-channel-deleted-marker: keep preserved messages without marking active channels as deleted dialogs\n"
            "                    getNotificationCenter().postNotificationName(NotificationCenter.dialogsNeedReload);\n"
            "                } else {"
        ),
        "MessagesController stop marking active channels in deleted_dialogs on clearHistoryMessagesFinal",
        eol_patch_fn,
        marker="// colgram-cg28-no-channel-deleted-marker",
    )

    # 11a. ChatActivity.historyCleared: do not hijack historyCleared into deleted_dialogs marker
    _eol_replace(
        chat_path,
        (
            "        } else if (id == NotificationCenter.historyCleared) {\n"
            "            long did = (Long) args[0];\n"
            "            if (did != dialog_id) {\n"
            "                return;\n"
            "            }\n"
            "            boolean colgramClearMuted = getMessagesController().isDialogMuted(did, 0);\n"
            "            if (org.colgram.core.ColgramHookHandler.shouldPreserveDeletedForDialog(did, colgramClearMuted)) {\n"
            '                org.colgram.core.ColgramHookHandler.hookShouldPreventDialogDelete(did, "", colgramClearMuted);\n'
            "                updateVisibleRows();\n"
            "                return;\n"
            "            }"
        ),
        (
            "        } else if (id == NotificationCenter.historyCleared) {\n"
            "            long did = (Long) args[0];\n"
            "            if (did != dialog_id) {\n"
            "                return;\n"
            "            }\n"
            "            // colgram-cg28-history-cleared-passthrough"
        ),
        "ChatActivity allow historyCleared without stamping user dialog as deleted",
        eol_patch_fn,
        marker="// colgram-cg28-history-cleared-passthrough",
    )

    # 11b. ChatActivity:26832: pass currentAccount and isDialogMuted to hookShouldPreventDelete
    _eol_replace(
        chat_path,
        (
            "                    org.colgram.core.ColgramHookHandler.hookShouldPreventDelete(retained.getDialogId(), messageId);\n"
            "                    if (retained.getDialogId() != dialog_id) {\n"
            "                        org.colgram.core.ColgramHookHandler.hookShouldPreventDelete(dialog_id, messageId);\n"
            "                    }"
        ),
        (
            "                    boolean colgramRetainedMuted = getMessagesController().isDialogMuted(retained.getDialogId(), 0);\n"
            "                    org.colgram.core.ColgramHookHandler.hookShouldPreventDelete(currentAccount, retained.getDialogId(), messageId, colgramRetainedMuted);\n"
            "                    if (retained.getDialogId() != dialog_id) {\n"
            "                        boolean colgramOpenMuted = getMessagesController().isDialogMuted(dialog_id, 0);\n"
            "                        org.colgram.core.ColgramHookHandler.hookShouldPreventDelete(currentAccount, dialog_id, messageId, colgramOpenMuted);\n"
            "                    }"
        ),
        "ChatActivity pass currentAccount and isDialogMuted to hookShouldPreventDelete",
        eol_patch_fn,
        marker="boolean colgramRetainedMuted = getMessagesController().isDialogMuted(retained.getDialogId(), 0);",
    )

    # 11c. ChatActivity: default Forward Options UI hideForwardSendersName from shouldForwardNoQuote() (excluding Saved Messages)
    _eol_replace(
        chat_path,
        "                messagePreviewParams.updateForward(messageObjectsToForward, dialog_id);",
        (
            "                messagePreviewParams.updateForward(messageObjectsToForward, dialog_id);\n"
            "                if (org.colgram.core.ColgramHookHandler.shouldForwardNoQuote() && dialog_id != getUserConfig().getClientUserId()) {\n"
            "                    messagePreviewParams.hideForwardSendersName = true;\n"
            "                }"
        ),
        "ChatActivity default Forward Options hideForwardSendersName from shouldForwardNoQuote (non-Saved)",
        eol_patch_fn,
        marker="if (org.colgram.core.ColgramHookHandler.shouldForwardNoQuote() && dialog_id != getUserConfig().getClientUserId()) {",
    )

    # 11d. ChatActivity:7457 & :19187: guard finishing Activity and route sticker confirm dialogs via showDialog(...)
    _eol_replace(
        chat_path,
        (
            "                if (org.colgram.core.ColgramHookHandler.shouldConfirmStickers() && getParentActivity() != null) {\n"
            "                    new AlertDialog.Builder(getParentActivity(), themeDelegate)\n"
            '                            .setTitle("Подтверждение")\n'
            '                            .setMessage("Отправить этот стикер?")\n'
            '                            .setPositiveButton("Отправить", (d, w) -> colgramStickerSend.run())\n'
            "                            .setNegativeButton(LocaleController.getString(R.string.Cancel), null)\n"
            "                            .show();\n"
            "                } else {"
        ),
        (
            "                Activity colgramStickerAct = getParentActivity();\n"
            "                if (org.colgram.core.ColgramHookHandler.shouldConfirmStickers() && !isFinishing() && colgramStickerAct != null && !colgramStickerAct.isFinishing() && !colgramStickerAct.isDestroyed()) {\n"
            "                    showDialog(new AlertDialog.Builder(colgramStickerAct, themeDelegate)\n"
            '                            .setTitle("Подтверждение")\n'
            '                            .setMessage("Отправить этот стикер?")\n'
            '                            .setPositiveButton("Отправить", (d, w) -> colgramStickerSend.run())\n'
            "                            .setNegativeButton(LocaleController.getString(R.string.Cancel), null)\n"
            "                            .create());\n"
            "                } else {"
        ),
        "ChatActivity route mention sticker confirm dialog via showDialog with finishing guard",
        eol_patch_fn,
        marker="Activity colgramStickerAct = getParentActivity();",
    )
    _eol_replace(
        chat_path,
        (
            "    private void colgramConfirmStickerSend(Runnable action) {\n"
            "        if (action == null) {\n"
            "            return;\n"
            "        }\n"
            "        if (org.colgram.core.ColgramHookHandler.shouldConfirmStickers() && getParentActivity() != null) {\n"
            "            new AlertDialog.Builder(getParentActivity(), themeDelegate)\n"
            '                    .setTitle("Подтверждение")\n'
            '                    .setMessage("Отправить этот стикер?")\n'
            '                    .setPositiveButton("Отправить", (d, w) -> action.run())\n'
            "                    .setNegativeButton(LocaleController.getString(R.string.Cancel), null)\n"
            "                    .show();\n"
            "        } else {\n"
            "            action.run();\n"
            "        }\n"
            "    }"
        ),
        (
            "    private void colgramConfirmStickerSend(Runnable action) {\n"
            "        if (action == null) {\n"
            "            return;\n"
            "        }\n"
            "        Activity colgramAct = getParentActivity();\n"
            "        if (org.colgram.core.ColgramHookHandler.shouldConfirmStickers() && !isFinishing() && colgramAct != null && !colgramAct.isFinishing() && !colgramAct.isDestroyed()) {\n"
            "            showDialog(new AlertDialog.Builder(colgramAct, themeDelegate)\n"
            '                    .setTitle("Подтверждение")\n'
            '                    .setMessage("Отправить этот стикер?")\n'
            '                    .setPositiveButton("Отправить", (d, w) -> action.run())\n'
            "                    .setNegativeButton(LocaleController.getString(R.string.Cancel), null)\n"
            "                    .create());\n"
            "        } else {\n"
            "            action.run();\n"
            "        }\n"
            "    }"
        ),
        "ChatActivity.colgramConfirmStickerSend route via showDialog with finishing guard",
        eol_patch_fn,
        marker="Activity colgramAct = getParentActivity();\n        if (org.colgram.core.ColgramHookHandler.shouldConfirmStickers()",
    )

    # 12a. SendMessagesHelper: never force drop_author when peer == myId (Saved Messages) & respect explicit forwardFromMyName
    _upgrade_or_patch(
        smh_path,
        [
            "                if (!forwardFromMyName && !org.colgram.core.ColgramHookHandler.shouldForwardNoQuote()) {",
        ],
        "                if ((!forwardFromMyName && !org.colgram.core.ColgramHookHandler.shouldForwardNoQuote()) || msgObj.messageOwner.media instanceof TLRPC.TL_messageMediaWidget) {",
        "                if ((!forwardFromMyName || peer == myId) || msgObj.messageOwner.media instanceof TLRPC.TL_messageMediaWidget) {",
        "SendMessagesHelper preserve fwd_from for Saved Messages and respect explicit forwardFromMyName",
        eol_patch_fn,
        marker="if ((!forwardFromMyName || peer == myId) || msgObj.messageOwner.media instanceof TLRPC.TL_messageMediaWidget) {",
    )
    _eol_replace(
        smh_path,
        "                    req.drop_author = forwardFromMyName || org.colgram.core.ColgramHookHandler.shouldForwardNoQuote();",
        "                    req.drop_author = forwardFromMyName && peer != myId;",
        "SendMessagesHelper never force drop_author on Saved Messages and respect explicit forwardFromMyName",
        eol_patch_fn,
        marker="req.drop_author = forwardFromMyName && peer != myId;",
    )

    # 12b. ShareAlert: initialize showSendersName default from !shouldForwardNoQuote()
    _eol_replace(
        share_path,
        "    private boolean showSendersName = true;",
        "    private boolean showSendersName = !org.colgram.core.ColgramHookHandler.shouldForwardNoQuote();",
        "ShareAlert default showSendersName from shouldForwardNoQuote",
        eol_patch_fn,
        marker="private boolean showSendersName = !org.colgram.core.ColgramHookHandler.shouldForwardNoQuote();",
    )
    _eol_replace(
        share_path,
        "            showSendersNameView.setChecked(showSendersName = true);",
        "            showSendersNameView.setChecked(showSendersName = !org.colgram.core.ColgramHookHandler.shouldForwardNoQuote());",
        "ShareAlert popup default showSendersName from shouldForwardNoQuote",
        eol_patch_fn,
        marker="showSendersNameView.setChecked(showSendersName = !org.colgram.core.ColgramHookHandler.shouldForwardNoQuote());",
    )

    # 13a. EmojiPacksAlert: guard :1968 and :1989 with isDismissed() & Activity finishing check before alert.show()
    _eol_replace(
        epa_path,
        (
            "                        AndroidUtilities.runOnUIThread(() -> {\n"
            "                            if (data == null || stickerSets == null || slotIdx >= stickerSets.size()) return;\n"
            "                            if (stickerSets.size() == 1 && set.set != null && !set.set.emojis) {\n"
            "                                EmojiPacksAlert.this.dismiss();\n"
            "                                StickersAlert alert = new StickersAlert(getContext(), fragment, inputStickerSets.get(slotIdx), null, fragment instanceof ChatActivity ? ((ChatActivity) fragment).getChatActivityEnterView() : null, resourcesProvider, false);\n"
            "                                alert.show();\n"
            "                                return;\n"
            "                            }"
        ),
        (
            "                        AndroidUtilities.runOnUIThread(() -> {\n"
            "                            if (isDismissed() || data == null || stickerSets == null || slotIdx >= stickerSets.size()) return;\n"
            "                            if (stickerSets.size() == 1 && set.set != null && !set.set.emojis) {\n"
            "                                EmojiPacksAlert.this.dismiss();\n"
            "                                android.app.Activity colgramAct = AndroidUtilities.findActivity(getContext());\n"
            "                                if (colgramAct == null || colgramAct.isFinishing() || colgramAct.isDestroyed()) return;\n"
            "                                StickersAlert alert = new StickersAlert(getContext(), fragment, inputStickerSets.get(slotIdx), null, fragment instanceof ChatActivity ? ((ChatActivity) fragment).getChatActivityEnterView() : null, resourcesProvider, false);\n"
            "                                alert.show();\n"
            "                                return;\n"
            "                            }"
        ),
        "EmojiPacksAlert guard getStickerSet callback with isDismissed and Activity finishing check",
        eol_patch_fn,
        marker="if (isDismissed() || data == null || stickerSets == null || slotIdx >= stickerSets.size()) return;",
    )
    _eol_replace(
        epa_path,
        (
            "                            final Utilities.Callback<TLRPC.Document> onFreshDoc = freshDoc -> AndroidUtilities.runOnUIThread(() -> {\n"
            "                                TLRPC.InputStickerSet freshSet = freshDoc != null ? MessageObject.getInputStickerSet(freshDoc) : null;"
        ),
        (
            "                            final Utilities.Callback<TLRPC.Document> onFreshDoc = freshDoc -> AndroidUtilities.runOnUIThread(() -> {\n"
            "                                if (isDismissed()) return;\n"
            "                                TLRPC.InputStickerSet freshSet = freshDoc != null ? MessageObject.getInputStickerSet(freshDoc) : null;"
        ),
        "EmojiPacksAlert guard onFreshDoc callback with isDismissed to prevent observer leak",
        eol_patch_fn,
        marker="onFreshDoc = freshDoc -> AndroidUtilities.runOnUIThread(() -> {\n                                if (isDismissed()) return;",
    )

    # 13b. UserInfoActivity: guard :734 async bot-profile RPC callback with isFinishing() || getParentActivity() == null
    _eol_replace(
        uia_path,
        (
            "            getConnectionsManager().sendRequest(req, (response, rpcError) -> AndroidUtilities.runOnUIThread(() -> {\n"
            "                if (rpcError != null || !(response instanceof TLRPC.TL_boolTrue)) {"
        ),
        (
            "            getConnectionsManager().sendRequest(req, (response, rpcError) -> AndroidUtilities.runOnUIThread(() -> {\n"
            "                if (isFinishing() || getParentActivity() == null) return;\n"
            "                if (rpcError != null || !(response instanceof TLRPC.TL_boolTrue)) {"
        ),
        "UserInfoActivity guard async bot-profile RPC callback against detached fragment",
        eol_patch_fn,
        marker="if (isFinishing() || getParentActivity() == null) return;\n                if (rpcError != null || !(response instanceof TLRPC.TL_boolTrue)) {",
    )

    # 13c. EmojiView: use EmojiView.this.currentAccount instead of UserConfig.selectedAccount at :663,665,990,992
    _eol_replace(
        ev_path,
        (
            "                TLRPC.User selfU = UserConfig.getInstance(UserConfig.selectedAccount).getCurrentUser();\n"
            "                boolean botSelf = selfU != null && selfU.bot;\n"
            "                return fragment instanceof ChatActivity && ((ChatActivity) fragment).canSendMessage() && (UserConfig.getInstance(UserConfig.selectedAccount).isPremium() || botSelf || ((ChatActivity) fragment).getCurrentUser() != null && UserObject.isUserSelf(((ChatActivity) fragment).getCurrentUser()));"
        ),
        (
            "                TLRPC.User selfU = UserConfig.getInstance(EmojiView.this.currentAccount).getCurrentUser();\n"
            "                boolean botSelf = selfU != null && selfU.bot;\n"
            "                return fragment instanceof ChatActivity && ((ChatActivity) fragment).canSendMessage() && (UserConfig.getInstance(EmojiView.this.currentAccount).isPremium() || botSelf || ((ChatActivity) fragment).getCurrentUser() != null && UserObject.isUserSelf(((ChatActivity) fragment).getCurrentUser()));"
        ),
        "EmojiView.needSend use currentAccount instead of UserConfig.selectedAccount",
        eol_patch_fn,
        marker="UserConfig.getInstance(EmojiView.this.currentAccount).getCurrentUser();\n                boolean botSelf",
    )
    _eol_replace(
        ev_path,
        (
            "            TLRPC.User colgramCurUser = UserConfig.getInstance(UserConfig.selectedAccount).getCurrentUser();\n"
            "            boolean colgramBotAccount = colgramCurUser != null && colgramCurUser.bot;\n"
            "            if (!colgramBotAccount && (type != 1 || allowAnimatedEmoji && UserConfig.getInstance(UserConfig.selectedAccount).isPremium())) {"
        ),
        (
            "            TLRPC.User colgramCurUser = UserConfig.getInstance(EmojiView.this.currentAccount).getCurrentUser();\n"
            "            boolean colgramBotAccount = colgramCurUser != null && colgramCurUser.bot;\n"
            "            if (!colgramBotAccount && (type != 1 || allowAnimatedEmoji && UserConfig.getInstance(EmojiView.this.currentAccount).isPremium())) {"
        ),
        "EmojiView.SearchField use currentAccount instead of UserConfig.selectedAccount",
        eol_patch_fn,
        marker=("TLRPC.User colgramCurUser = UserConfig.getInstance(EmojiView.this.currentAccount).getCurrentUser();", "TLGen_User colgramCurUser = UserConfig.getInstance(EmojiView.this.currentAccount).getCurrentUser();"),
    )

    # 13d. ChatActivityEnterView:12592 & :12881: guard finishing Activity & route via parentFragment.showDialog(...)
    _eol_replace(
        caev_path,
        (
            "                            if (colgramIsStickerResult && org.colgram.core.ColgramHookHandler.shouldConfirmStickers() && parentActivity != null) {\n"
            "                                new AlertDialog.Builder(parentActivity, resourcesProvider)\n"
            '                                        .setTitle("Подтверждение")\n'
            '                                        .setMessage("Отправить этот стикер?")\n'
            '                                        .setPositiveButton("Отправить", (d, w) -> runnable.run())\n'
            "                                        .setNegativeButton(LocaleController.getString(R.string.Cancel), null)\n"
            "                                        .show();\n"
            "                            } else {"
        ),
        (
            "                            if (colgramIsStickerResult && org.colgram.core.ColgramHookHandler.shouldConfirmStickers() && parentActivity != null && !parentActivity.isFinishing() && !parentActivity.isDestroyed()) {\n"
            "                                AlertDialog.Builder colgramStickerDlg = new AlertDialog.Builder(parentActivity, resourcesProvider)\n"
            '                                        .setTitle("Подтверждение")\n'
            '                                        .setMessage("Отправить этот стикер?")\n'
            '                                        .setPositiveButton("Отправить", (d, w) -> runnable.run())\n'
            "                                        .setNegativeButton(LocaleController.getString(R.string.Cancel), null);\n"
            "                                if (parentFragment != null && !parentFragment.isFinishing()) {\n"
            "                                    parentFragment.showDialog(colgramStickerDlg.create());\n"
            "                                } else {\n"
            "                                    colgramStickerDlg.show();\n"
            "                                }\n"
            "                            } else {"
        ),
        "ChatActivityEnterView route GIF-sticker confirm dialog via showDialog with finishing guard",
        eol_patch_fn,
        marker="AlertDialog.Builder colgramStickerDlg = new AlertDialog.Builder(parentActivity, resourcesProvider)",
    )
    _eol_replace(
        caev_path,
        (
            "                    if (org.colgram.core.ColgramHookHandler.shouldConfirmStickers() && parentActivity != null) {\n"
            "                        new AlertDialog.Builder(parentActivity, resourcesProvider)\n"
            '                                .setTitle("Подтверждение")\n'
            '                                .setMessage("Отправить этот стикер?")\n'
            '                                .setPositiveButton("Отправить", (d, w) -> runnable.run())\n'
            "                                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)\n"
            "                                .show();\n"
            "                    } else {"
        ),
        (
            "                    if (org.colgram.core.ColgramHookHandler.shouldConfirmStickers() && parentActivity != null && !parentActivity.isFinishing() && !parentActivity.isDestroyed()) {\n"
            "                        AlertDialog.Builder colgramStickerConfirm = new AlertDialog.Builder(parentActivity, resourcesProvider)\n"
            '                                .setTitle("Подтверждение")\n'
            '                                .setMessage("Отправить этот стикер?")\n'
            '                                .setPositiveButton("Отправить", (d, w) -> runnable.run())\n'
            "                                .setNegativeButton(LocaleController.getString(R.string.Cancel), null);\n"
            "                        if (parentFragment != null && !parentFragment.isFinishing()) {\n"
            "                            parentFragment.showDialog(colgramStickerConfirm.create());\n"
            "                        } else {\n"
            "                            colgramStickerConfirm.show();\n"
            "                        }\n"
            "                    } else {"
        ),
        "ChatActivityEnterView route sticker panel confirm dialog via showDialog with finishing guard",
        eol_patch_fn,
        marker="AlertDialog.Builder colgramStickerConfirm = new AlertDialog.Builder(parentActivity, resourcesProvider)",
    )

    # 13e. VoIPHelper:223: guard finishing Activity & route via fragment.showDialog(...)
    _eol_replace(
        voip_path,
        (
            "\t\t\tif (org.colgram.core.ColgramHookHandler.shouldConfirmCalls()) {\n"
            '\t\t\t\tString peerName = user != null ? ContactsController.formatName(user.first_name, user.last_name) : (chat != null ? chat.title : "");\n'
            "\t\t\t\tnew AlertDialog.Builder(activity)\n"
            "\t\t\t\t\t\t.setTitle(LocaleController.getString(R.string.AppName))\n"
            '\t\t\t\t\t\t.setMessage((videoCall ? "Начать видеозвонок" : "Позвонить") + (TextUtils.isEmpty(peerName) ? "?" : " — " + peerName + "?"))\n'
            "\t\t\t\t\t\t.setPositiveButton(LocaleController.getString(R.string.OK), (dialog, which) ->\n"
            "\t\t\t\t\t\t\t\tdoInitiateCall(user, chat, hash, null, false, videoCall, canVideoCall, createCall, activity, fragment, accountInstance, colgramConfirmJoiner, true))\n"
            "\t\t\t\t\t\t.setNegativeButton(LocaleController.getString(R.string.Cancel), null)\n"
            "\t\t\t\t\t\t.show();\n"
            "\t\t\t} else {"
        ),
        (
            "\t\t\tif (org.colgram.core.ColgramHookHandler.shouldConfirmCalls()) {\n"
            "\t\t\t\tif (activity == null || activity.isFinishing() || activity.isDestroyed()) {\n"
            "\t\t\t\t\treturn;\n"
            "\t\t\t\t}\n"
            '\t\t\t\tString peerName = user != null ? ContactsController.formatName(user.first_name, user.last_name) : (chat != null ? chat.title : "");\n'
            "\t\t\t\tAlertDialog.Builder colgramCallConfirm = new AlertDialog.Builder(activity)\n"
            "\t\t\t\t\t\t.setTitle(LocaleController.getString(R.string.AppName))\n"
            '\t\t\t\t\t\t.setMessage((videoCall ? "Начать видеозвонок" : "Позвонить") + (TextUtils.isEmpty(peerName) ? "?" : " — " + peerName + "?"))\n'
            "\t\t\t\t\t\t.setPositiveButton(LocaleController.getString(R.string.OK), (dialog, which) ->\n"
            "\t\t\t\t\t\t\t\tdoInitiateCall(user, chat, hash, null, false, videoCall, canVideoCall, createCall, activity, fragment, accountInstance, colgramConfirmJoiner, true))\n"
            "\t\t\t\t\t\t.setNegativeButton(LocaleController.getString(R.string.Cancel), null);\n"
            "\t\t\t\tif (fragment != null && !fragment.isFinishing()) {\n"
            "\t\t\t\t\tfragment.showDialog(colgramCallConfirm.create());\n"
            "\t\t\t\t} else {\n"
            "\t\t\t\t\tcolgramCallConfirm.show();\n"
            "\t\t\t\t}\n"
            "\t\t\t} else {"
        ),
        "VoIPHelper guard finishing Activity & route call confirm dialog via fragment.showDialog",
        eol_patch_fn,
        marker="AlertDialog.Builder colgramCallConfirm = new AlertDialog.Builder(activity)",
    )


def _patch_bg_metered_traffic_diet(repo_path: str, eol_patch_fn) -> None:
    """CG28 Background Metered Traffic Diet (#995/#996): cuts background cellular traffic ~97-99%
    with zero feature loss while keeping Wi-Fi and foreground cellular at 100% full speed."""
    src = os.path.join(repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram")
    dc_path = os.path.join(src, "messenger", "DownloadController.java")
    flpq_path = os.path.join(src, "messenger", "FileLoaderPriorityQueue.java")
    fl_path = os.path.join(src, "messenger", "FileLoader.java")
    flo_path = os.path.join(src, "messenger", "FileLoadOperation.java")
    la_path = os.path.join(src, "ui", "LaunchActivity.java")
    mc_path = os.path.join(src, "messenger", "MessagesController.java")
    nc_path = os.path.join(src, "messenger", "NotificationsController.java")

    # 1a. DownloadController: shared predicate + gate isColgramAutoDownloadSizeOrPolicyBlocked
    _eol_replace(
        dc_path,
        (
            "    private boolean isColgramAutoDownloadSizeOrPolicyBlocked(String fileName, String mimeType, long size) {\n"
            "        org.colgram.core.ColgramShieldConfig.init(ApplicationLoader.applicationContext);\n"
            "        boolean isWifi = ApplicationLoader.getAutodownloadNetworkType() == StatsController.TYPE_WIFI;\n"
            "        if (!isWifi && org.colgram.core.ColgramShieldConfig.isDataSaverModeEnabled()) {\n"
            "            return true;\n"
            "        }"
        ),
        (
            "    public static boolean isColgramBackgroundMeteredDietActive() {\n"
            "        return (ApplicationLoader.mainInterfacePaused || !org.colgram.core.ColgramUiBridge.isAppInForeground())\n"
            "                && ApplicationLoader.getAutodownloadNetworkType() != StatsController.TYPE_WIFI;\n"
            "    }\n\n"
            "    private boolean isColgramAutoDownloadSizeOrPolicyBlocked(String fileName, String mimeType, long size) {\n"
            "        if (isColgramBackgroundMeteredDietActive()) {\n"
            "            return true;\n"
            "        }\n"
            "        org.colgram.core.ColgramShieldConfig.init(ApplicationLoader.applicationContext);\n"
            "        boolean isWifi = ApplicationLoader.getAutodownloadNetworkType() == StatsController.TYPE_WIFI;\n"
            "        if (!isWifi && org.colgram.core.ColgramShieldConfig.isDataSaverModeEnabled()) {\n"
            "            return true;\n"
            "        }"
        ),
        "DownloadController add isColgramBackgroundMeteredDietActive & gate auto-download policy",
        eol_patch_fn,
        marker="public static boolean isColgramBackgroundMeteredDietActive()",
    )

    # 1b. DownloadController.processDownloadObjects: early-return on background metered diet
    _eol_replace(
        dc_path,
        (
            "    protected void processDownloadObjects(int type, ArrayList<DownloadObject> objects) {\n"
            "        if (objects.isEmpty()) {\n"
            "            return;\n"
            "        }"
        ),
        (
            "    protected void processDownloadObjects(int type, ArrayList<DownloadObject> objects) {\n"
            "        if (objects.isEmpty() || isColgramBackgroundMeteredDietActive()) {\n"
            "            return;\n"
            "        }"
        ),
        "DownloadController.processDownloadObjects pause on background metered diet",
        eol_patch_fn,
        marker=("if (objects.isEmpty() || isColgramBackgroundMeteredDietActive())", "// colgram-cg47-antidelete-bg-dl-seal"),
    )

    # 1c. DownloadController.newDownloadObjectsAvailable: early-return on background metered diet
    _eol_replace(
        dc_path,
        (
            "    protected void newDownloadObjectsAvailable(int downloadMask) {\n"
            "        int mask = getCurrentDownloadMask();"
        ),
        (
            "    protected void newDownloadObjectsAvailable(int downloadMask) {\n"
            "        if (isColgramBackgroundMeteredDietActive()) {\n"
            "            return;\n"
            "        }\n"
            "        int mask = getCurrentDownloadMask();"
        ),
        "DownloadController.newDownloadObjectsAvailable pause on background metered diet",
        eol_patch_fn,
        marker=("protected void newDownloadObjectsAvailable(int downloadMask) {\n        if (isColgramBackgroundMeteredDietActive())", "// colgram-cg47-newdl-antidelete-bg"),
    )

    # 3. DownloadController.isColgramStoryTrafficBlocked: pause background cellular story preloading
    _eol_replace(
        dc_path,
        (
            "    public boolean isColgramStoryTrafficBlocked() {\n"
            "        android.content.Context ctx = ApplicationLoader.applicationContext;"
        ),
        (
            "    public boolean isColgramStoryTrafficBlocked() {\n"
            "        if (isColgramBackgroundMeteredDietActive()) {\n"
            "            return true;\n"
            "        }\n"
            "        android.content.Context ctx = ApplicationLoader.applicationContext;"
        ),
        "DownloadController.isColgramStoryTrafficBlocked pause background cellular story preloading",
        eol_patch_fn,
        marker="public boolean isColgramStoryTrafficBlocked() {\n        if (isColgramBackgroundMeteredDietActive())",
    )

    # 1d. FileLoaderPriorityQueue: skip boost & pause <= PRIORITY_VALUE_LOW auto-downloads while bg metered
    _upgrade_or_patch(
        flpq_path,
        [
            (
                "        int max = type == TYPE_LARGE ? MessagesController.getInstance(currentAccount).largeQueueMaxActiveOperations : MessagesController.getInstance(currentAccount).smallQueueMaxActiveOperations;\n"
                "        if (org.colgram.core.ColgramDesignConfig.isDownloadSpeedBoostEnabled()) {"
            ),
        ],
        (
            "        int max = type == TYPE_LARGE ? MessagesController.getInstance(currentAccount).config.largeQueueMaxActiveOperations.get() : MessagesController.getInstance(currentAccount).config.smallQueueMaxActiveOperations.get();\n"
            "        if (org.colgram.core.ColgramDesignConfig.isDownloadSpeedBoostEnabled()) {"
        ),
        (
            "        int max = type == TYPE_LARGE ? MessagesController.getInstance(currentAccount).config.largeQueueMaxActiveOperations.get() : MessagesController.getInstance(currentAccount).config.smallQueueMaxActiveOperations.get();\n"
            "        boolean colgramBgMetered = (ApplicationLoader.mainInterfacePaused || !org.colgram.core.ColgramUiBridge.isAppInForeground())\n"
            "                && ApplicationLoader.getAutodownloadNetworkType() != StatsController.TYPE_WIFI;\n"
            "        if (!colgramBgMetered && org.colgram.core.ColgramDesignConfig.isDownloadSpeedBoostEnabled()) {"
        ),
        "FileLoaderPriorityQueue skip boost under background metered diet",
        eol_patch_fn,
        marker="if (!colgramBgMetered && org.colgram.core.ColgramDesignConfig.isDownloadSpeedBoostEnabled())",
    )
    _eol_replace(
        flpq_path,
        (
            "            if (operation.preFinished) {\n"
            "                //operation will not use connections\n"
            "                //just skip\n"
            "                max++;\n"
            "//                if (BuildVars.DEBUG_PRIVATE_VERSION)\n"
            "//                    FileLog.d(\"{\"+name+\"}.checkLoadingOperationInternal: #\" + i + \" \"+operation.getFileName()+\" priority=\"+operation.getPriority()+\" isStory=\"+operation.isStory+\" preFinished=\"+ operation.preFinished+\" pauseAllNextOperations=\" + pauseAllNextOperations + \" max=\" + max + \" => skip\");\n"
            "                continue;\n"
            "            } else if (!pauseAllNextOperations && i < max) {"
        ),
        (
            "            if (operation.preFinished) {\n"
            "                //operation will not use connections\n"
            "                //just skip\n"
            "                max++;\n"
            "//                if (BuildVars.DEBUG_PRIVATE_VERSION)\n"
            "//                    FileLog.d(\"{\"+name+\"}.checkLoadingOperationInternal: #\" + i + \" \"+operation.getFileName()+\" priority=\"+operation.getPriority()+\" isStory=\"+operation.isStory+\" preFinished=\"+ operation.preFinished+\" pauseAllNextOperations=\" + pauseAllNextOperations + \" max=\" + max + \" => skip\");\n"
            "                continue;\n"
            "            } else if (colgramBgMetered && operation.getPriority() <= PRIORITY_VALUE_LOW) {\n"
            "                if (operation.wasStarted()) {\n"
            "                    operation.pause();\n"
            "                }\n"
            "            } else if (!pauseAllNextOperations && i < max) {"
        ),
        "FileLoaderPriorityQueue pause low-priority auto-downloads on background metered diet",
        eol_patch_fn,
        marker="else if (colgramBgMetered && operation.getPriority() <= PRIORITY_VALUE_LOW)",
    )

    # 1e. FileLoader: expose colgramReevaluatePriorityQueues()
    _eol_replace(
        fl_path,
        "    public void dumpFilesQueue() {",
        (
            "    public void colgramReevaluatePriorityQueues() {\n"
            "        fileLoaderQueue.postRunnable(() -> {\n"
            "            for (int i = 0; i < smallFilesQueue.length; i++) {\n"
            "                if (smallFilesQueue[i] != null && smallFilesQueue[i].getCount() > 0) {\n"
            "                    smallFilesQueue[i].checkLoadingOperations(true);\n"
            "                }\n"
            "                if (largeFilesQueue[i] != null && largeFilesQueue[i].getCount() > 0) {\n"
            "                    largeFilesQueue[i].checkLoadingOperations(true);\n"
            "                }\n"
            "            }\n"
            "        });\n"
            "    }\n\n"
            "    public void dumpFilesQueue() {"
        ),
        "FileLoader add colgramReevaluatePriorityQueues",
        eol_patch_fn,
        marker="public void colgramReevaluatePriorityQueues()",
    )

    # 1f. LaunchActivity: re-evaluate priority queues on onPause and onResume for all active accounts,
    #     and pause any activated non-current account whose appResumeCount > 0 (CG64 TOP-5).
    _upgrade_or_patch(
        la_path,
        (
            (
                "        ConnectionsManager.getInstance(currentAccount).setAppPaused(!doNotPause, false);\n"
                "        // colgram-bg-diet-pause-queues\n"
                "        for (int colgramAcc = 0; colgramAcc < UserConfig.MAX_ACCOUNT_COUNT; colgramAcc++) {\n"
                "            if (UserConfig.getInstance(colgramAcc).isClientActivated()) {\n"
                "                FileLoader.getInstance(colgramAcc).colgramReevaluatePriorityQueues();\n"
                "            }\n"
                "        }"
            ),
        ),
        "        ConnectionsManager.getInstance(currentAccount).setAppPaused(!doNotPause, false);",
        (
            "        ConnectionsManager.getInstance(currentAccount).setAppPaused(!doNotPause, false);\n"
            "        // colgram-bg-diet-pause-queues\n"
            "        // colgram-cg64-pause-other-accounts\n"
            "        for (int colgramAcc = 0; colgramAcc < UserConfig.MAX_ACCOUNT_COUNT; colgramAcc++) {\n"
            "            if (UserConfig.getInstance(colgramAcc).isClientActivated()) {\n"
            "                if (!doNotPause && colgramAcc != currentAccount) {\n"
            "                    ConnectionsManager.getInstance(colgramAcc).colgramPauseIfStillResumed();\n"
            "                }\n"
            "                FileLoader.getInstance(colgramAcc).colgramReevaluatePriorityQueues();\n"
            "            }\n"
            "        }"
        ),
        "LaunchActivity.onPause pause non-current accounts with appResumeCount>0 & reevaluate FileLoader priority queues (CG28+CG64)",
        eol_patch_fn,
        marker="// colgram-cg64-pause-other-accounts",
    )
    _eol_replace(
        la_path,
        (
            "        ConnectionsManager.getInstance(currentAccount).setAppPaused(false, false);\n"
            "        updateCurrentConnectionState(currentAccount);"
        ),
        (
            "        ConnectionsManager.getInstance(currentAccount).setAppPaused(false, false);\n"
            "        // colgram-bg-diet-resume-queues\n"
            "        for (int colgramAcc = 0; colgramAcc < UserConfig.MAX_ACCOUNT_COUNT; colgramAcc++) {\n"
            "            if (UserConfig.getInstance(colgramAcc).isClientActivated()) {\n"
            "                FileLoader.getInstance(colgramAcc).colgramReevaluatePriorityQueues();\n"
            "            }\n"
            "        }\n"
            "        updateCurrentConnectionState(currentAccount);"
        ),
        "LaunchActivity.onResume reevaluate FileLoader priority queues",
        eol_patch_fn,
        marker="// colgram-bg-diet-resume-queues",
    )

    # 1g. FileLoadOperation: disable boost when background metered diet is active
    _eol_replace(
        flo_path,
        (
            "                && colgramNetType != StatsController.TYPE_ROAMING\n"
            "                && !org.colgram.core.ColgramShieldConfig.isDataSaverModeEnabled();"
        ),
        (
            "                && colgramNetType != StatsController.TYPE_ROAMING\n"
            "                && !org.colgram.core.ColgramShieldConfig.isDataSaverModeEnabled();\n"
            "        if (boost && DownloadController.isColgramBackgroundMeteredDietActive()) {\n"
            "            boost = false;\n"
            "        }"
        ),
        "FileLoadOperation.updateParams disable boost under background metered diet",
        eol_patch_fn,
        marker="if (boost && DownloadController.isColgramBackgroundMeteredDietActive())",
    )

    # 4. MessagesController.colgramTriggerHotMediaPrefetch: gate on bg metered / data saver + 2MB FG cellular cap
    _eol_replace(
        mc_path,
        (
            "    private void colgramTriggerHotMediaPrefetch(final long did, final int msgId, final long remoteId,\n"
            "                                                final String fileName, final String mediaTlB64) {\n"
            "        if (mediaTlB64 == null || mediaTlB64.isEmpty()) return;"
        ),
        (
            "    private void colgramTriggerHotMediaPrefetch(final long did, final int msgId, final long remoteId,\n"
            "                                                final String fileName, final String mediaTlB64) {\n"
            "        if (mediaTlB64 == null || mediaTlB64.isEmpty()) return;\n"
            "        if (DownloadController.isColgramBackgroundMeteredDietActive()\n"
            "                || org.colgram.core.ColgramShieldConfig.isDataSaverModeEnabled()) {\n"
            "            return;\n"
            "        }"
        ),
        "MessagesController.colgramTriggerHotMediaPrefetch gate on bg metered diet & data saver",
        eol_patch_fn,
        marker=(
            "if (DownloadController.isColgramBackgroundMeteredDietActive()\n                || org.colgram.core.ColgramShieldConfig.isDataSaverModeEnabled())",
            "// colgram-cg44-skip-hotmedia-prefetch",
        ),
    )
    _eol_replace(
        mc_path,
        (
            "            } else if (media.document != null && media.document.size <= 25L * 1024L * 1024L) {\n"
            "                expectedAttach = FileLoader.getAttachFileName(media.document);\n"
            "            }"
        ),
        (
            "            } else if (media.document != null) {\n"
            "                long colgramHotCap = ApplicationLoader.getAutodownloadNetworkType() == StatsController.TYPE_WIFI\n"
            "                        ? 25L * 1024L * 1024L : 2L * 1024L * 1024L;\n"
            "                if (media.document.size <= colgramHotCap) {\n"
            "                    expectedAttach = FileLoader.getAttachFileName(media.document);\n"
            "                }\n"
            "            }"
        ),
        "MessagesController.colgramTriggerHotMediaPrefetch cap FG cellular doc prefetch to 2MB",
        eol_patch_fn,
        marker=(
            "long colgramHotCap = ApplicationLoader.getAutodownloadNetworkType() == StatsController.TYPE_WIFI",
            "// colgram-cg64-hotmedia-offui-gated",
        ),
    )

    # 5a. MessagesController.updateTimerProc: skip pollsToCheck / shortPollChannels / shortPollOnlines while paused
    _eol_replace(
        mc_path,
        (
            "            if (pollsToCheckSize > 0) {\n"
            "                AndroidUtilities.runOnUIThread(() -> {\n"
            "                    long time = SystemClock.elapsedRealtime();\n"
            "                    int minExpireTime = Integer.MAX_VALUE;\n"
            "                    for (int a = 0, N = pollsToCheck.size(); a < N; a++) {"
        ),
        (
            "            if (!ApplicationLoader.mainInterfacePaused && pollsToCheckSize > 0) {\n"
            "                AndroidUtilities.runOnUIThread(() -> {\n"
            "                    long time = SystemClock.elapsedRealtime();\n"
            "                    int minExpireTime = Integer.MAX_VALUE;\n"
            "                    for (int a = 0, N = pollsToCheck.size(); a < N; a++) {"
        ),
        "MessagesController.updateTimerProc skip pollsToCheck while mainInterfacePaused",
        eol_patch_fn,
        marker="if (!ApplicationLoader.mainInterfacePaused && pollsToCheckSize > 0)",
    )
    _eol_replace(
        mc_path,
        (
            "        if (shortPollChannels.size() != 0) {\n"
            "            for (int a = 0; a < shortPollChannels.size(); a++) {\n"
            "                long key = shortPollChannels.keyAt(a);"
        ),
        (
            "        if (!ApplicationLoader.mainInterfacePaused && shortPollChannels.size() != 0) {\n"
            "            for (int a = 0; a < shortPollChannels.size(); a++) {\n"
            "                long key = shortPollChannels.keyAt(a);"
        ),
        "MessagesController.updateTimerProc skip shortPollChannels while mainInterfacePaused",
        eol_patch_fn,
        marker=("if (!ApplicationLoader.mainInterfacePaused && shortPollChannels.size() != 0)", "// colgram-cg45-responsive-short-poll", "// colgram-cg47-short-poll-fg-only"),
    )
    _eol_replace(
        mc_path,
        (
            "        if (shortPollOnlines.size() != 0) {\n"
            "            long time = SystemClock.elapsedRealtime() / 1000;\n"
            "            for (int a = 0; a < shortPollOnlines.size(); a++) {"
        ),
        (
            "        if (!ApplicationLoader.mainInterfacePaused && shortPollOnlines.size() != 0) {\n"
            "            long time = SystemClock.elapsedRealtime() / 1000;\n"
            "            for (int a = 0; a < shortPollOnlines.size(); a++) {"
        ),
        "MessagesController.updateTimerProc skip shortPollOnlines while mainInterfacePaused",
        eol_patch_fn,
        marker="if (!ApplicationLoader.mainInterfacePaused && shortPollOnlines.size() != 0)",
    )

    # 5b. MessagesController.colgramPrefetchVisibleDialogsMediaAndEmojis: skip while backgrounded
    _eol_replace(
        mc_path,
        (
            "    private void colgramPrefetchVisibleDialogsMediaAndEmojis(ArrayList<TLRPC.Dialog> dialogs) {\n"
            "        if (dialogs == null || dialogs.isEmpty()) {\n"
            "            return;\n"
            "        }"
        ),
        (
            "    private void colgramPrefetchVisibleDialogsMediaAndEmojis(ArrayList<TLRPC.Dialog> dialogs) {\n"
            "        if (dialogs == null || dialogs.isEmpty()\n"
            "                || ApplicationLoader.mainInterfacePaused\n"
            "                || !org.colgram.core.ColgramUiBridge.isAppInForeground()) {\n"
            "            return;\n"
            "        }"
        ),
        "MessagesController.colgramPrefetchVisibleDialogsMediaAndEmojis skip while backgrounded",
        eol_patch_fn,
        marker="if (dialogs == null || dialogs.isEmpty()\n                || ApplicationLoader.mainInterfacePaused\n                || !org.colgram.core.ColgramUiBridge.isAppInForeground())",
    )

    # 5c. NotificationsController: skip >128KB voice preload for notification audio attachment on bg metered diet
    _eol_replace(
        nc_path,
        (
            "                                } else if (messageObject.getDocument() != null) {\n"
            "                                    String fileName = FileLoader.getAttachFileName(messageObject.getDocument());\n"
            "                                    if (!pendingVoiceLoads.contains(fileName)) {\n"
            "                                        pendingVoiceLoads.add(fileName);\n"
            "                                        getFileLoader().loadFile(messageObject.getDocument(), messageObject, FileLoader.PRIORITY_HIGH, 0);\n"
            "                                    }\n"
            "                                }"
        ),
        (
            "                                } else if (messageObject.getDocument() != null) {\n"
            "                                    if (!DownloadController.isColgramBackgroundMeteredDietActive()\n"
            "                                            || messageObject.getDocument().size <= 128L * 1024L) {\n"
            "                                        String fileName = FileLoader.getAttachFileName(messageObject.getDocument());\n"
            "                                        if (!pendingVoiceLoads.contains(fileName)) {\n"
            "                                            pendingVoiceLoads.add(fileName);\n"
            "                                            getFileLoader().loadFile(messageObject.getDocument(), messageObject, FileLoader.PRIORITY_HIGH, 0);\n"
            "                                        }\n"
            "                                    }\n"
            "                                }"
        ),
        "NotificationsController skip >128KB voice preload under background metered diet",
        eol_patch_fn,
        marker="!DownloadController.isColgramBackgroundMeteredDietActive()\n                                            || messageObject.getDocument().size <= 128L * 1024L",
    )


def apply(repo_path, patch_file, _patch_file_eol):
    """Apply all CG28 privacy, protocol, WebView, Anti-Delete, Forward, Lifecycle, and BG Traffic Diet patches."""
    _ = patch_file
    _patch_gms_firewall_and_filelog(repo_path, _patch_file_eol)
    _patch_webview_and_bot_location(repo_path, _patch_file_eol)
    _patch_antidelete_forward_and_lifecycle(repo_path, _patch_file_eol)
    _patch_bg_metered_traffic_diet(repo_path, _patch_file_eol)
