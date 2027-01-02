# -*- coding: utf-8 -*-
"""CG86 Track D privacy & security hardening patches.

2-pass idempotent, EOL-preserving patches for:
1. ConnectionsManager.java:
   - Guard InetAddress.getByName(currentHostName) with !ColgramNetworkPolicy.mustForbidSystemDns().
   - Enforce per-dialog Ghost-Only read RPC blocking in colgramShouldDropFirewallRequest()
     while preserving existing global Ghost Read checks and CG82 spam-mention allowances.
   - Ensure TL_messages_readMentions is included in colgramIsOnlineTriggeringRequest().
   - Register BuildVars.BUILD_VERSION_STRING in ColgramCloak.setRuntimeAppVersion(...) during init.
2. VoIPService.java:
   - When Mode.CURRENT has an active remote SOCKS5 proxy and no system VPN/WARP is active,
     pass Instance.Proxy(host, port, user, pass) into Instance.makeInstance(...).
   - Fail closed (callFailed(Instance.ERROR_PRIVACY)) when ColgramNetworkPolicy.isFailClosedPrivacyActive()
     and neither a system tunnel/external VPN nor a remote SOCKS5 proxy is available.
3. AndroidManifest.xml (TMessagesProj & TMessagesProj_AppStandalone):
   - Add android:dataExtractionRules="@xml/colgram_data_extraction_rules".
   - Set android:allowAudioPlaybackCapture="false".
   - Set android:exported="false" on GoogleVoiceClientService & GoogleVoiceClientActivity.
   - Write TMessagesProj/src/main/res/xml/colgram_data_extraction_rules.xml (pure LF).
4. ApplicationLoader.java:
   - Suppress real Build.MANUFACTURER/DEVICE/MODEL/PRODUCT in FileLog when
     ColgramConfig.isMaxAnonymityEnabled() || ColgramConfig.isCloakEnabled().
"""
from __future__ import annotations

import os
from typing import Callable, Optional, Sequence, Tuple


DATA_EXTRACTION_RULES_XML = """<?xml version="1.0" encoding="utf-8"?>
<data-extraction-rules>
    <cloud-backup>
        <exclude domain="root" path="." />
        <exclude domain="file" path="." />
        <exclude domain="database" path="." />
        <exclude domain="sharedpref" path="." />
        <exclude domain="external" path="." />
        <exclude domain="device_root" path="." />
        <exclude domain="device_file" path="." />
        <exclude domain="device_database" path="." />
        <exclude domain="device_sharedpref" path="." />
    </cloud-backup>
    <device-transfer>
        <exclude domain="root" path="." />
        <exclude domain="file" path="." />
        <exclude domain="database" path="." />
        <exclude domain="sharedpref" path="." />
        <exclude domain="external" path="." />
        <exclude domain="device_root" path="." />
        <exclude domain="device_file" path="." />
        <exclude domain="device_database" path="." />
        <exclude domain="device_sharedpref" path="." />
    </device-transfer>
</data-extraction-rules>
"""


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
    description: str,
    marker: str,
    eol_patch_fn: Optional[Callable[[str, str, str, str], bool]] = None,
) -> bool:
    if not os.path.isfile(path):
        if eol_patch_fn is not None:
            return bool(eol_patch_fn(path, targets[0], replacement, description))
        raise FileNotFoundError(f"Missing target for {description}: {path}")
    norm, _eol = _read_norm(path)
    if marker in norm:
        return False
    try:
        import tlgen_migrate as _tlm
    except ImportError:
        from scripts import tlgen_migrate as _tlm
    _repl_n = replacement.replace("\r\n", "\n")
    for tgt in targets:
        tgt_n = tgt.replace("\r\n", "\n")
        matched = _tlm.find_matching_anchor(norm, tgt_n, _repl_n)
        if matched is not None:
            m_old, m_new = matched
            if eol_patch_fn is not None:
                return bool(eol_patch_fn(path, m_old, m_new, description))
            updated = norm.replace(m_old, m_new, 1)
            return _write_norm(path, updated, _eol)
    if eol_patch_fn is not None:
        return bool(eol_patch_fn(path, targets[0], replacement, description))
    raise RuntimeError(f"CG86 patch anchor missed: {description} in {path}")


def _extract_method_range(norm: str, signature: str) -> Optional[Tuple[int, int]]:
    idx = norm.find(signature)
    if idx < 0:
        return None
    brace = norm.find("{", idx)
    if brace < 0:
        return None
    depth = 0
    for pos in range(brace, len(norm)):
        ch = norm[pos]
        if ch == "{":
            depth += 1
        elif ch == "}":
            depth -= 1
            if depth == 0:
                return idx, pos + 1
    return None


def _patch_connections_manager(repo_path: str, eol_patch_fn=None) -> int:
    path = os.path.join(
        repo_path,
        "TMessagesProj", "src", "main", "java", "org", "telegram", "tgnet",
        "ConnectionsManager.java",
    )
    changed = 0

    # 1. Guard InetAddress.getByName(currentHostName) with centralized ColgramNetworkPolicy.mustForbidSystemDns().
    _cm_has_inet = False
    if os.path.isfile(path):
        with open(path, "r", encoding="utf-8", errors="ignore") as _cf:
            _cm_has_inet = "InetAddress.getByName(" in _cf.read()
    if not _cm_has_inet:
        print(" [=] Skipped (deleted upstream in 13.5.0, ResolveHostByNameTask removed): ConnectionsManager InetAddress.getByName guard (CG86)")
    elif _patch_once(
        path,
        [
            "            if (!done && !org.colgram.core.ColgramConfig.isStrictProxySecurityEnabled()) {\n"
            "                try {\n"
            "                    InetAddress address = InetAddress.getByName(currentHostName);",
        ],
        "            // COLGRAM_CG86_NO_SYSTEM_DNS_FALLBACK = 1\n"
        "            if (!done && !org.colgram.core.ColgramNetworkPolicy.mustForbidSystemDns()) {\n"
        "                try {\n"
        "                    InetAddress address = InetAddress.getByName(currentHostName);",
        "ConnectionsManager guard InetAddress.getByName with ColgramNetworkPolicy.mustForbidSystemDns (CG86)",
        marker="COLGRAM_CG86_NO_SYSTEM_DNS_FALLBACK = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    # 2a. Ensure TL_messages_readMentions is inside colgramIsOnlineTriggeringRequest().
    if os.path.isfile(path):
        norm, _eol = _read_norm(path)
        rng = _extract_method_range(norm, "private static boolean colgramIsOnlineTriggeringRequest(")
        if rng is not None:
            method_body = norm[rng[0]:rng[1]]
            if "TLRPC.TL_messages_readMentions" not in method_body:
                anchor = "                || object instanceof TLRPC.TL_messages_readHistory\n"
                repl = (
                    "                // COLGRAM_CG86_READ_MENTIONS_ONLINE = 1\n"
                    "                || object instanceof TLRPC.TL_messages_readMentions\n"
                    "                || object instanceof TLRPC.TL_messages_readHistory\n"
                )
                if _patch_once(
                    path,
                    [anchor],
                    repl,
                    "ConnectionsManager colgramIsOnlineTriggeringRequest include TL_messages_readMentions (CG86)",
                    marker="COLGRAM_CG86_READ_MENTIONS_ONLINE = 1",
                    eol_patch_fn=eol_patch_fn,
                ):
                    changed += 1

    # 2b. Per-dialog Ghost-Only read RPC firewall blocking (preserving global ghost + CG82 mention clear allowance).
    fw_helper = (
        "    private static long colgramExtractReadDialogId(TLObject object) {\n"
        "        if (object instanceof TLRPC.TL_messages_readHistory) {\n"
        "            return org.telegram.messenger.DialogObject.getPeerDialogId(((TLRPC.TL_messages_readHistory) object).peer);\n"
        "        }\n"
        "        if (object instanceof TLRPC.TL_channels_readHistory) {\n"
        "            TLRPC.InputChannel ch = ((TLRPC.TL_channels_readHistory) object).channel;\n"
        "            return ch != null && ch.channel_id != 0L ? -ch.channel_id : 0L;\n"
        "        }\n"
        "        if (object instanceof TLRPC.TL_messages_readDiscussion) {\n"
        "            return org.telegram.messenger.DialogObject.getPeerDialogId(((TLRPC.TL_messages_readDiscussion) object).peer);\n"
        "        }\n"
        "        if (object instanceof TLRPC.TL_messages_readSavedHistory) {\n"
        "            return org.telegram.messenger.DialogObject.getPeerDialogId(((TLRPC.TL_messages_readSavedHistory) object).peer);\n"
        "        }\n"
        "        if (object instanceof TLRPC.TL_messages_readReactions) {\n"
        "            return org.telegram.messenger.DialogObject.getPeerDialogId(((TLRPC.TL_messages_readReactions) object).peer);\n"
        "        }\n"
        "        if (object instanceof TLRPC.TL_messages_readPollVotes) {\n"
        "            return org.telegram.messenger.DialogObject.getPeerDialogId(((TLRPC.TL_messages_readPollVotes) object).peer);\n"
        "        }\n"
        "        if (object instanceof TLRPC.TL_messages_readEncryptedHistory) {\n"
        "            TLRPC.TL_inputEncryptedChat enc = ((TLRPC.TL_messages_readEncryptedHistory) object).peer;\n"
        "            return enc != null ? org.telegram.messenger.DialogObject.makeEncryptedDialogId(enc.chat_id) : 0L;\n"
        "        }\n"
        "        if (object instanceof TLRPC.TL_messages_readMentions) {\n"
        "            return org.telegram.messenger.DialogObject.getPeerDialogId(((TLRPC.TL_messages_readMentions) object).peer);\n"
        "        }\n"
        "        if (object instanceof TLRPC.TL_channels_readMessageContents) {\n"
        "            TLRPC.InputChannel ch = ((TLRPC.TL_channels_readMessageContents) object).channel;\n"
        "            return ch != null && ch.channel_id != 0L ? -ch.channel_id : 0L;\n"
        "        }\n"
        "        return 0L;\n"
        "    }\n\n"
        "    private static boolean colgramIsReadRpc(TLObject object) {\n"
        "        return object instanceof TLRPC.TL_messages_readHistory\n"
        "                || object instanceof TLRPC.TL_channels_readHistory\n"
        "                || object instanceof TLRPC.TL_messages_readDiscussion\n"
        "                || object instanceof TLRPC.TL_messages_readSavedHistory\n"
        "                || object instanceof TLRPC.TL_messages_readReactions\n"
        "                || object instanceof TLRPC.TL_messages_readPollVotes\n"
        "                || object instanceof TLRPC.TL_messages_readEncryptedHistory;\n"
        "    }\n\n"
        "    private static boolean colgramIsMentionOrContentReadRpc(TLObject object) {\n"
        "        return object instanceof TLRPC.TL_messages_readMentions\n"
        "                || object instanceof TLRPC.TL_messages_readMessageContents\n"
        "                || object instanceof TLRPC.TL_channels_readMessageContents;\n"
        "    }\n\n"
        "    private static boolean colgramShouldDropFirewallRequest(TLObject object) {\n"
        "        return colgramShouldDropFirewallRequest(object, org.telegram.messenger.UserConfig.selectedAccount);\n"
        "    }\n\n"
        "    private static boolean colgramShouldDropFirewallRequest(TLObject object, int account) {"
    )
    if _patch_once(
        path,
        [
            "    private static boolean colgramShouldDropFirewallRequest(TLObject object) {",
        ],
        "    // COLGRAM_CG86_GHOST_ONLY_FW_HELPER = 1\n" + fw_helper,
        "ConnectionsManager add ghost-only firewall peer extraction helpers (CG86)",
        marker="COLGRAM_CG86_GHOST_ONLY_FW_HELPER = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "            if (!org.colgram.core.ColgramGhostMode.isAllowingSpamMentionClear()\n"
            "                    && (object instanceof TLRPC.TL_messages_readMentions\n"
            "                            || object instanceof TLRPC.TL_messages_readMessageContents\n"
            "                            || object instanceof TLRPC.TL_channels_readMessageContents)) {\n"
            "                return true;\n"
            "            }\n"
            "        }\n"
            "        return false;",
        ],
        "            if (!org.colgram.core.ColgramGhostMode.isAllowingSpamMentionClear()\n"
        "                    && (object instanceof TLRPC.TL_messages_readMentions\n"
        "                            || object instanceof TLRPC.TL_messages_readMessageContents\n"
        "                            || object instanceof TLRPC.TL_channels_readMessageContents)) {\n"
        "                return true;\n"
        "            }\n"
        "        }\n"
        "        // COLGRAM_CG86_GHOST_ONLY_FW_CHECK = 1\n"
        "        if (colgramIsReadRpc(object)\n"
        "                || (!org.colgram.core.ColgramGhostMode.isAllowingSpamMentionClear()\n"
        "                        && colgramIsMentionOrContentReadRpc(object))) {\n"
        "            long colgramReadDid = colgramExtractReadDialogId(object);\n"
        "            if (colgramReadDid != 0L\n"
        "                    && org.colgram.core.ColgramLocalReadStore.isGhostOnlyDialog(\n"
        "                            ApplicationLoader.applicationContext, account, colgramReadDid)) {\n"
        "                return true;\n"
        "            }\n"
        "        }\n"
        "        return false;",
        "ConnectionsManager colgramShouldDropFirewallRequest block ghost-only dialog read RPCs (CG86)",
        marker="COLGRAM_CG86_GHOST_ONLY_FW_CHECK = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        path,
        [
            "        if (colgramShouldDropFirewallRequest(object)) {",
        ],
        "        // COLGRAM_CG86_FW_PASS_ACCOUNT = 1\n"
        "        if (colgramShouldDropFirewallRequest(object, currentAccount)) {",
        "ConnectionsManager sendRequestInternal pass currentAccount to firewall check (CG86)",
        marker="COLGRAM_CG86_FW_PASS_ACCOUNT = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    # 3. Populate ColgramCloak runtime app version from BuildVars.BUILD_VERSION_STRING early in init().
    if _patch_once(
        path,
        [
            "        regId = org.colgram.core.ColgramSessionHygiene.sanitizeDeviceToken(regId);\n"
            "        systemVersion = org.colgram.core.ColgramSessionHygiene.normalizeAndroidSystemVersion(systemVersion);\n"
            "        appVersion = org.colgram.core.ColgramSessionHygiene.stripColgramVersionPreservingBuild(appVersion);",
        ],
        "        // COLGRAM_CG86_CLOAK_RUNTIME_VERSION = 1\n"
        "        org.colgram.core.ColgramCloak.setRuntimeAppVersion(BuildVars.BUILD_VERSION_STRING);\n"
        "        regId = org.colgram.core.ColgramSessionHygiene.sanitizeDeviceToken(regId);\n"
        "        systemVersion = org.colgram.core.ColgramSessionHygiene.normalizeAndroidSystemVersion(systemVersion);\n"
        "        appVersion = org.colgram.core.ColgramSessionHygiene.stripColgramVersionPreservingBuild(appVersion);",
        "ConnectionsManager.init register BuildVars.BUILD_VERSION_STRING in ColgramCloak (CG86)",
        marker="COLGRAM_CG86_CLOAK_RUNTIME_VERSION = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    return changed


def _patch_voip_service(repo_path: str, eol_patch_fn=None) -> int:
    path = os.path.join(
        repo_path,
        "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger", "voip",
        "VoIPService.java",
    )
    changed = 0
    if _patch_once(
        path,
        [
            "\t\t\tNativeInstance.setOwnAudioLevelMeter(true);\n"
            "\t\t\ttgVoip[CAPTURE_DEVICE_CAMERA] = Instance.makeInstance(privateCall.protocol.library_versions.get(0), config, persistentStateFilePath, endpoints, null, getNetworkType(), encryptionKey, remoteSink[CAPTURE_DEVICE_CAMERA], captureDevice[CAPTURE_DEVICE_CAMERA], (uids, levels, voice) -> {",
        ],
        "\t\t\t// COLGRAM_CG86_VOIP_SOCKS_PROXY = 1\n"
        "\t\t\tInstance.Proxy colgramVoipProxy = null;\n"
        "\t\t\tif (colgramPrivateCallRoute == org.colgram.core.ColgramCallRoutePolicy.Mode.CURRENT\n"
        "\t\t\t\t\t&& !org.colgram.core.ColgramNetworkPolicy.isSystemTunnelActive()\n"
        "\t\t\t\t\t&& !org.colgram.core.ColgramHttp.isExternalAnonymizingVpnActive()) {\n"
        "\t\t\t\tif (org.telegram.messenger.SharedConfig.isProxyEnabled()\n"
        "\t\t\t\t\t\t&& org.telegram.messenger.SharedConfig.currentProxy != null\n"
        "\t\t\t\t\t\t&& org.telegram.messenger.SharedConfig.currentProxy.settings != null\n"
        "\t\t\t\t\t\t&& org.telegram.messenger.SharedConfig.currentProxy.settings.getType() == org.telegram.utils.proxy.ProxySettings.Type.SOCKS5) {\n"
        "\t\t\t\t\torg.telegram.utils.proxy.ProxySettings colgramPs = org.telegram.messenger.SharedConfig.currentProxy.settings;\n"
        "\t\t\t\t\tString colgramHost = colgramPs.getAddress();\n"
        "\t\t\t\t\tint colgramPort = colgramPs.getPort();\n"
        "\t\t\t\t\tif (colgramHost != null && !colgramHost.isEmpty() && colgramPort > 0\n"
        "\t\t\t\t\t\t\t&& !org.colgram.core.ColgramDohResolver.isLoopbackHost(colgramHost)) {\n"
        "\t\t\t\t\t\tcolgramVoipProxy = new Instance.Proxy(colgramHost, colgramPort, colgramPs.getUser(), colgramPs.getPassword());\n"
        "\t\t\t\t\t}\n"
        "\t\t\t\t}\n"
        "\t\t\t\tif (colgramVoipProxy == null && org.colgram.core.ColgramNetworkPolicy.isFailClosedPrivacyActive()) {\n"
        "\t\t\t\t\tcallFailed(Instance.ERROR_PRIVACY);\n"
        "\t\t\t\t\treturn;\n"
        "\t\t\t\t}\n"
        "\t\t\t}\n"
        "\t\t\tNativeInstance.setOwnAudioLevelMeter(true);\n"
        "\t\t\ttgVoip[CAPTURE_DEVICE_CAMERA] = Instance.makeInstance(privateCall.protocol.library_versions.get(0), config, persistentStateFilePath, endpoints, colgramVoipProxy, getNetworkType(), encryptionKey, remoteSink[CAPTURE_DEVICE_CAMERA], captureDevice[CAPTURE_DEVICE_CAMERA], (uids, levels, voice) -> {",
        "VoIPService pass active remote SOCKS5 proxy to Instance.makeInstance and fail closed (CG86)",
        marker="COLGRAM_CG86_VOIP_SOCKS_PROXY = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1
    return changed


def _patch_application_loader(repo_path: str, eol_patch_fn=None) -> int:
    path = os.path.join(
        repo_path,
        "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger",
        "ApplicationLoader.java",
    )
    changed = 0
    if _patch_once(
        path,
        [
            "            if (org.colgram.core.ColgramConfig.isCloakEnabled()) {\n"
            '                FileLog.d("device = manufacturer=" + org.colgram.core.ColgramCloak.getEffectiveManufacturer() + ", model=" + org.colgram.core.ColgramCloak.getEffectiveDeviceModel());\n'
            "            } else {\n"
            '                FileLog.d("device = manufacturer=" + Build.MANUFACTURER + ", device=" + Build.DEVICE + ", model=" + Build.MODEL + ", product=" + Build.PRODUCT);\n'
            "            }",
        ],
        "            // COLGRAM_CG86_NO_HW_FILELOG = 1\n"
        "            if (org.colgram.core.ColgramConfig.isMaxAnonymityEnabled()\n"
        "                    || org.colgram.core.ColgramConfig.isCloakEnabled()) {\n"
        '                FileLog.d("device = manufacturer=" + org.colgram.core.ColgramCloak.getEffectiveManufacturer() + ", model=" + org.colgram.core.ColgramCloak.getEffectiveDeviceModel());\n'
        "            } else {\n"
        '                FileLog.d("device = manufacturer=" + Build.MANUFACTURER + ", device=" + Build.DEVICE + ", model=" + Build.MODEL + ", product=" + Build.PRODUCT);\n'
        "            }",
        "ApplicationLoader suppress real hardware identifiers in FileLog under Max Anonymity or Cloak (CG86)",
        marker="COLGRAM_CG86_NO_HW_FILELOG = 1",
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1
    return changed


def _patch_manifests_and_rules(repo_path: str, eol_patch_fn=None) -> int:
    changed = 0

    # Write pure-LF data extraction rules XML resource.
    rules_path = os.path.join(
        repo_path,
        "TMessagesProj", "src", "main", "res", "xml",
        "colgram_data_extraction_rules.xml",
    )
    os.makedirs(os.path.dirname(rules_path), exist_ok=True)
    existing_xml = None
    if os.path.isfile(rules_path):
        with open(rules_path, "r", encoding="utf-8", errors="ignore", newline="") as fh:
            existing_xml = fh.read()
    if existing_xml != DATA_EXTRACTION_RULES_XML:
        with open(rules_path, "w", encoding="utf-8", newline="\n") as fh:
            fh.write(DATA_EXTRACTION_RULES_XML)
        changed += 1

    # TMessagesProj/src/main/AndroidManifest.xml
    main_manifest = os.path.join(repo_path, "TMessagesProj", "src", "main", "AndroidManifest.xml")
    if _patch_once(
        main_manifest,
        [
            '        android:allowBackup="false"\n',
        ],
        '        android:allowBackup="false"\n'
        '        android:dataExtractionRules="@xml/colgram_data_extraction_rules"\n',
        "TMessagesProj AndroidManifest add dataExtractionRules (CG86)",
        marker='android:dataExtractionRules="@xml/colgram_data_extraction_rules"',
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        main_manifest,
        [
            '        android:allowAudioPlaybackCapture="true"\n',
        ],
        '        android:allowAudioPlaybackCapture="false"\n',
        "TMessagesProj AndroidManifest disable allowAudioPlaybackCapture (CG86)",
        marker='android:allowAudioPlaybackCapture="false"',
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    # TMessagesProj_AppStandalone/src/main/AndroidManifest.xml
    sa_manifest = os.path.join(repo_path, "TMessagesProj_AppStandalone", "src", "main", "AndroidManifest.xml")
    if _patch_once(
        sa_manifest,
        [
            '<application android:name="org.telegram.messenger.ApplicationLoaderImpl" android:icon="@mipmap/ic_launcher_sa" android:roundIcon="@mipmap/ic_launcher_sa" android:label="Colgram" tools:replace="name,icon,roundIcon,label">',
        ],
        '<application android:name="org.telegram.messenger.ApplicationLoaderImpl" android:icon="@mipmap/ic_launcher_sa" android:roundIcon="@mipmap/ic_launcher_sa" android:label="Colgram" android:allowAudioPlaybackCapture="false" android:dataExtractionRules="@xml/colgram_data_extraction_rules" tools:replace="name,icon,roundIcon,label">',
        "TMessagesProj_AppStandalone AndroidManifest add dataExtractionRules and disable audio capture (CG86)",
        marker='android:dataExtractionRules="@xml/colgram_data_extraction_rules"',
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        sa_manifest,
        [
            '            android:name="org.telegram.messenger.GoogleVoiceClientService"\n'
            '            android:exported="true"',
        ],
        '            android:name="org.telegram.messenger.GoogleVoiceClientService"\n'
        '            android:exported="false"',
        "TMessagesProj_AppStandalone unexport GoogleVoiceClientService (CG86)",
        marker='android:name="org.telegram.messenger.GoogleVoiceClientService"\n            android:exported="false"',
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    if _patch_once(
        sa_manifest,
        [
            '            android:name="org.telegram.messenger.GoogleVoiceClientActivity"\n'
            '            android:exported="true">',
        ],
        '            android:name="org.telegram.messenger.GoogleVoiceClientActivity"\n'
        '            android:exported="false">',
        "TMessagesProj_AppStandalone unexport GoogleVoiceClientActivity (CG86)",
        marker='android:name="org.telegram.messenger.GoogleVoiceClientActivity"\n            android:exported="false">',
        eol_patch_fn=eol_patch_fn,
    ):
        changed += 1

    return changed


def apply(repo_path: str, eol_patch_fn=None) -> int:
    changed = 0
    changed += _patch_connections_manager(repo_path, eol_patch_fn=eol_patch_fn)
    changed += _patch_voip_service(repo_path, eol_patch_fn=eol_patch_fn)
    changed += _patch_application_loader(repo_path, eol_patch_fn=eol_patch_fn)
    changed += _patch_manifests_and_rules(repo_path, eol_patch_fn=eol_patch_fn)
    return changed
