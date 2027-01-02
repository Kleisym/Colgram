"""Workstream A contracts for session hygiene & anti-detect (AD-01..AD-11)."""
from __future__ import annotations

import os
import re
import shutil
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SCRIPTS = ROOT / "scripts"
CORE = ROOT / "colgram-core" / "src" / "main" / "java" / "org" / "colgram" / "core"
TEMPLATES = SCRIPTS / "templates"
TELEGRAM = ROOT / "Telegram-Src"

if str(SCRIPTS) not in sys.path:
    sys.path.insert(0, str(SCRIPTS))


def read_text(path: Path) -> str:
    return path.read_text(encoding="utf-8", errors="ignore")


class SessionHygieneContractsTest(unittest.TestCase):
    TARGET_RELS = (
        "TMessagesProj/jni/tgnet/ConnectionsManager.h",
        "TMessagesProj/jni/tgnet/ConnectionsManager.cpp",
        "TMessagesProj/jni/TgNetWrapper.cpp",
        "TMessagesProj/src/main/java/org/telegram/messenger/BuildVars.java",
        "TMessagesProj/src/main/java/org/telegram/messenger/UserConfig.java",
        "TMessagesProj/src/main/java/org/telegram/messenger/ApplicationLoader.java",
        "TMessagesProj/src/main/java/org/telegram/messenger/PushListenerController.java",
        "TMessagesProj/src/main/java/org/telegram/messenger/MessagesController.java",
        "TMessagesProj/src/main/java/org/telegram/tgnet/ConnectionsManager.java",
        "TMessagesProj/src/main/java/org/telegram/ui/IntroActivity.java",
        "TMessagesProj/src/main/java/org/telegram/ui/LoginActivity.java",
        "TMessagesProj/src/main/java/org/telegram/ui/PassportActivity.java",
        "TMessagesProj/src/main/java/org/telegram/ui/ProfileActivity.java",
        "TMessagesProj/src/main/java/org/telegram/ui/SettingsActivity.java",
    )

    def _copy_targets(self, dst_root: Path) -> None:
        for rel in self.TARGET_RELS:
            src = TELEGRAM / rel
            dst = dst_root / rel
            dst.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(src, dst)

    def test_session_hygiene_patches_idempotent_two_pass_and_env_override(self) -> None:
        import importlib.util

        ap_spec = importlib.util.spec_from_file_location("apply_patches_mod", SCRIPTS / "apply-patches.py")
        ap = importlib.util.module_from_spec(ap_spec)
        ap_spec.loader.exec_module(ap)
        import session_hygiene_patches

        # Pass 1 & 2 on temp copies of current Telegram-Src baseline (no env override)
        with tempfile.TemporaryDirectory() as tmpdir:
            tmp_path = Path(tmpdir)
            self._copy_targets(tmp_path)

            old_id = os.environ.pop("COLGRAM_API_ID", None)
            old_hash = os.environ.pop("COLGRAM_API_HASH", None)
            try:
                ap.PATCH_MISSES.clear()
                session_hygiene_patches.apply(str(tmp_path), ap.patch_file, ap._patch_file_eol)
                mc_txt = read_text(tmp_path / "TMessagesProj/src/main/java/org/telegram/messenger/MessagesController.java")
                unexpected = [
                    m for m in ap.PATCH_MISSES
                    if not (
                        m == "MessagesController.java coalesce scheduleGhostOfflineAfterActivity to single >=5s debounced updateStatus"
                        and "colgramPendingGhostOfflineResend" in mc_txt
                    )
                ]
                self.assertEqual(unexpected, [], f"Pass 1 misses: {unexpected}")

                snap1 = {rel: read_text(tmp_path / rel) for rel in self.TARGET_RELS}
                ap.PATCH_MISSES.clear()
                session_hygiene_patches.apply(str(tmp_path), ap.patch_file, ap._patch_file_eol)
                unexpected2 = [
                    m for m in ap.PATCH_MISSES
                    if not (
                        m == "MessagesController.java coalesce scheduleGhostOfflineAfterActivity to single >=5s debounced updateStatus"
                        and "colgramPendingGhostOfflineResend" in mc_txt
                    )
                ]
                self.assertEqual(unexpected2, [], f"Pass 2 misses: {unexpected2}")
                for rel in self.TARGET_RELS:
                    self.assertEqual(read_text(tmp_path / rel), snap1[rel], f"Pass 2 drifted on {rel}")
            finally:
                if old_id is not None:
                    os.environ["COLGRAM_API_ID"] = old_id
                if old_hash is not None:
                    os.environ["COLGRAM_API_HASH"] = old_hash

            cpp = snap1["TMessagesProj/jni/tgnet/ConnectionsManager.cpp"]
            self.assertIn("bool isLoopbackProxy = false;", cpp)
            self.assertIn("&& !isLoopbackProxy)", cpp)
            self.assertIn("void ConnectionsManager::setDeviceIdentity(", cpp)
            self.assertIn("datacenter.second->resetInitVersion();", cpp)
            self.assertIn("updateDcSettings(0, false, false);", cpp)

            ch = snap1["TMessagesProj/jni/tgnet/ConnectionsManager.h"]
            self.assertIn(
                "void setDeviceIdentity(std::string deviceModel, std::string systemVersion, int32_t performanceClass, uint32_t version);",
                ch,
            )

            wrapper = snap1["TMessagesProj/jni/TgNetWrapper.cpp"]
            self.assertIn("void setDeviceIdentity(JNIEnv *env", wrapper)
            self.assertIn("deviceModel != nullptr ? env->GetStringUTFChars(deviceModel, 0) : nullptr", wrapper)
            self.assertIn("systemVersion != nullptr ? env->GetStringUTFChars(systemVersion, 0) : nullptr", wrapper)
            self.assertIn('{"native_setDeviceIdentity", "(ILjava/lang/String;Ljava/lang/String;II)V", (void *) setDeviceIdentity}', wrapper)

            bv = snap1["TMessagesProj/src/main/java/org/telegram/messenger/BuildVars.java"]
            self.assertIn("public static boolean SUPPORTS_PASSKEYS = false;", bv)
            self.assertNotIn("public static boolean SUPPORTS_PASSKEYS = true;", bv)

            uc = snap1["TMessagesProj/src/main/java/org/telegram/messenger/UserConfig.java"]
            has_prem_idx = uc.index("public static boolean hasPremiumOnAccounts()")
            self.assertNotIn("if (true) return true;", uc[has_prem_idx:has_prem_idx + 120])
            is_prem_idx = uc.index("public boolean isPremium()")
            self.assertNotIn("if (true) return true;", uc[is_prem_idx:is_prem_idx + 120])

            al = snap1["TMessagesProj/src/main/java/org/telegram/messenger/ApplicationLoader.java"]
            pl = snap1["TMessagesProj/src/main/java/org/telegram/messenger/PushListenerController.java"]
            self.assertNotIn("__FIREBASE_DISABLED__", al)
            self.assertIn("__FIREBASE_FAILED__", al)
            self.assertIn("ColgramConfig.init(", al)
            on_create_idx = al.index("public void onCreate()")
            self.assertLess(
                al.index("org.colgram.core.ColgramConfig.init(", on_create_idx),
                al.index("if (BuildVars.LOGS_ENABLED)", on_create_idx),
            )
            self.assertEqual(1, al.count("org.colgram.core.ColgramConfig.init("))
            self.assertNotIn("__FIREBASE_DISABLED__", pl)
            self.assertIn("__FIREBASE_FAILED__", pl)

            mc = snap1["TMessagesProj/src/main/java/org/telegram/messenger/MessagesController.java"]
            self.assertNotIn("colgramGhostOfflineConfirmRunnable", mc)
            self.assertIn("colgramLastGhostOfflineAtMs", mc)
            self.assertIn("5000L", mc)

            cm = snap1["TMessagesProj/src/main/java/org/telegram/tgnet/ConnectionsManager.java"]
            self.assertNotIn('installer = "com.android.vending";', cm)
            self.assertNotIn("iPhone OS 10_0", cm)
            self.assertNotIn("ColgramConfig.getSpoofLang()", cm)
            self.assertIn("ColgramSessionHygiene.sanitizeDeviceToken(", cm)
            self.assertIn("ColgramSessionHygiene.normalizeAndroidSystemVersion(", cm)
            self.assertIn("ColgramSessionHygiene.stripColgramVersionPreservingBuild(", cm)
            self.assertIn("ColgramSessionHygiene.buildRealDeviceModel(Build.MANUFACTURER, Build.MODEL)", cm)
            self.assertIn("ColgramSessionHygiene.getStableAndroidWebUa()", cm)
            self.assertIn("public static native void native_setDeviceIdentity(", cm)
            self.assertIn("public static boolean colgramReloadDeviceIdentity()", cm)
            self.assertIn("colgramDeviceIdentityRestartPending = !appliedLive;", cm)
            self.assertIn("public static boolean colgramIsDeviceIdentityRestartPending()", cm)
            self.assertIn("public static String colgramGetConfiguredWireModel()", cm)
            self.assertIn("if (Instance[a] != null)", cm)
            self.assertIn("public static String colgramGetLiveWireIdentity()", cm)
            self.assertIn("public static String colgramGetLiveWireModel()", cm)
            self.assertNotIn(
                "updateDeviceLocked\n                && (org.colgram.core.ColgramConfig.isCloakEnabled()",
                cm.replace("\r\n", "\n"),
            )

            intro = snap1["TMessagesProj/src/main/java/org/telegram/ui/IntroActivity.java"]
            login = snap1["TMessagesProj/src/main/java/org/telegram/ui/LoginActivity.java"]
            passport = snap1["TMessagesProj/src/main/java/org/telegram/ui/PassportActivity.java"]
            profile = snap1["TMessagesProj/src/main/java/org/telegram/ui/ProfileActivity.java"]
            settings = snap1["TMessagesProj/src/main/java/org/telegram/ui/SettingsActivity.java"]
            self.assertIn("ColgramPreLoginCloakSheet.show(", intro)
            self.assertIn("colgramUpdateCloakBadge()", intro)
            self.assertIn("ColgramPreLoginCloakSheet.show(", login)
            self.assertIn("colgramUpdateCloakBadge()", login)
            for ui_src in (login, passport, profile, settings):
                self.assertNotIn('getEffectiveManufacturer() + " " + org.colgram.core.ColgramCloak.getEffectiveDeviceModel()', ui_src)
                self.assertNotIn('getEffectiveManufacturer()).append(" ").append(org.colgram.core.ColgramCloak.getEffectiveDeviceModel()', ui_src)
                self.assertNotIn('getEffectiveManufacturer()).append(", ").append(org.colgram.core.ColgramCloak.getEffectiveDeviceModel()', ui_src)

        # Pass 1 & 2 from 010/legacy ConnectionsManager baseline + COLGRAM_API_ID override
        with tempfile.TemporaryDirectory() as tmpdir2:
            tmp2 = Path(tmpdir2)
            self._copy_targets(tmp2)
            cm_path = tmp2 / "TMessagesProj/src/main/java/org/telegram/tgnet/ConnectionsManager.java"
            cm_raw = read_text(cm_path).replace("\r\n", "\n")
            legacy_block = """        if (org.colgram.core.ColgramConfig.isCloakEnabled()) {
            installer = "com.android.vending";
        }
        if (org.colgram.core.ColgramConfig.isMaxAnonymityEnabled()) {
            installer = "com.android.vending";
            packageId = "org.telegram.messenger";
            if (!enablePushConnection) {
                regId = "";
            }
            cFingerprint = "";
            timezoneOffset = 0;
        }"""
            already_patched_block = """        regId = org.colgram.core.ColgramSessionHygiene.sanitizeDeviceToken(regId);
        systemVersion = org.colgram.core.ColgramSessionHygiene.normalizeAndroidSystemVersion(systemVersion);
        appVersion = org.colgram.core.ColgramSessionHygiene.stripColgramVersionPreservingBuild(appVersion);
        if (org.colgram.core.ColgramConfig.isMaxAnonymityEnabled()) {
            packageId = "org.telegram.messenger";
            if (!enablePushConnection) {
                regId = "";
            }
            cFingerprint = "";
            timezoneOffset = 0;
        }"""
            cg28_patched_block = """        regId = org.colgram.core.ColgramSessionHygiene.sanitizeDeviceToken(regId);
        systemVersion = org.colgram.core.ColgramSessionHygiene.normalizeAndroidSystemVersion(systemVersion);
        appVersion = org.colgram.core.ColgramSessionHygiene.stripColgramVersionPreservingBuild(appVersion);
        if (org.colgram.core.ColgramConfig.isMaxAnonymityEnabled()) {
            packageId = "org.telegram.messenger";
            installer = "";
            regId = "";
            cFingerprint = "";
            timezoneOffset = 0;
        } else if (org.colgram.core.ColgramConfig.isCloakEnabled()) {
            if (!installer.isEmpty() && !installer.startsWith("com.android.")) {
                installer = "";
            }
        }"""
            zero10_block = """        if (org.colgram.core.ColgramConfig.isCloakEnabled()) {
            installer = "com.android.vending";
        }"""
            cg86_hdr = (
                "        // COLGRAM_CG86_CLOAK_RUNTIME_VERSION = 1\n"
                "        org.colgram.core.ColgramCloak.setRuntimeAppVersion(BuildVars.BUILD_VERSION_STRING);\n"
            )
            cm_base = cm_raw.replace(cg86_hdr, "", 1)
            if cg28_patched_block in cm_base:
                cm_path.write_text(cm_base.replace(cg28_patched_block, zero10_block, 1), encoding="utf-8", newline="\n")
            elif legacy_block in cm_base:
                cm_path.write_text(cm_base.replace(legacy_block, zero10_block, 1), encoding="utf-8", newline="\n")
            elif already_patched_block in cm_base:
                cm_path.write_text(cm_base.replace(already_patched_block, zero10_block, 1), encoding="utf-8", newline="\n")
            else:
                self.fail("Neither cg28_patched_block, legacy_block nor already_patched_block found in ConnectionsManager.java")

            old_id = os.environ.get("COLGRAM_API_ID")
            old_hash = os.environ.get("COLGRAM_API_HASH")
            os.environ["COLGRAM_API_ID"] = "123456"
            os.environ["COLGRAM_API_HASH"] = "0123456789abcdef0123456789abcdef"
            try:
                ap.PATCH_MISSES.clear()
                session_hygiene_patches.apply(str(tmp2), ap.patch_file, ap._patch_file_eol)
                mc2_txt = read_text(tmp2 / "TMessagesProj/src/main/java/org/telegram/messenger/MessagesController.java")
                unexpected_a = [
                    m for m in ap.PATCH_MISSES
                    if not (
                        m == "MessagesController.java coalesce scheduleGhostOfflineAfterActivity to single >=5s debounced updateStatus"
                        and "colgramPendingGhostOfflineResend" in mc2_txt
                    )
                ]
                self.assertEqual(unexpected_a, [], f"010-baseline Pass 1 misses: {unexpected_a}")

                snap_a = {rel: read_text(tmp2 / rel) for rel in self.TARGET_RELS}
                ap.PATCH_MISSES.clear()
                session_hygiene_patches.apply(str(tmp2), ap.patch_file, ap._patch_file_eol)
                unexpected_b = [
                    m for m in ap.PATCH_MISSES
                    if not (
                        m == "MessagesController.java coalesce scheduleGhostOfflineAfterActivity to single >=5s debounced updateStatus"
                        and "colgramPendingGhostOfflineResend" in mc2_txt
                    )
                ]
                self.assertEqual(unexpected_b, [], f"010-baseline Pass 2 misses: {unexpected_b}")
                for rel in self.TARGET_RELS:
                    self.assertEqual(read_text(tmp2 / rel), snap_a[rel], f"010-baseline Pass 2 drifted on {rel}")
                self.assertIn("APP_ID = 123456;", snap_a["TMessagesProj/src/main/java/org/telegram/messenger/BuildVars.java"])
                self.assertIn('APP_HASH = "0123456789abcdef0123456789abcdef";', snap_a["TMessagesProj/src/main/java/org/telegram/messenger/BuildVars.java"])
            finally:
                if old_id is None:
                    os.environ.pop("COLGRAM_API_ID", None)
                else:
                    os.environ["COLGRAM_API_ID"] = old_id
                if old_hash is None:
                    os.environ.pop("COLGRAM_API_HASH", None)
                else:
                    os.environ["COLGRAM_API_HASH"] = old_hash

    def test_core_and_template_anti_detect_contracts(self) -> None:
        guest = read_text(TEMPLATES / "ColgramGuestProxyService.java")
        self.assertNotIn("UserConfig", guest)
        self.assertNotIn("getFilesDir", guest)
        self.assertIn("ColgramSessionHygiene.buildRealDeviceModel(", guest)
        self.assertIn("ColgramSessionHygiene.formatWireAppVersion(", guest)

        bridge = read_text(TEMPLATES / "ColgramNativeColemailerBridge.java")
        self.assertIn("401", bridge)
        self.assertIn("ColgramSessionHygiene.redactBotToken(", bridge)
        self.assertIn("interceptIncomingSpamPing", bridge)

        rr = read_text(TEMPLATES / "ColgramReadReceiptsHelper.java")
        self.assertIn("ColgramSessionHygiene.allowReadReceiptRpc(currentAccount)", rr)
        self.assertIn("CACHE_TTL_MS = 15_000L;", rr)
        self.assertIn("GROUP_CACHE", rr)
        self.assertIn("PRIVATE_CACHE", rr)

        cfg = read_text(CORE / "ColgramConfig.java")
        self.assertIn('DEFAULT_SYSTEM_VERSION = "SDK 34"', cfg)
        self.assertIn("cloakEnabled = true", cfg)
        self.assertIn("KEY_CLOAK_USER_EXPLICIT", cfg)
        self.assertIn("colgram_cloak_v3_default_on", cfg)
        self.assertIn("initialized = false", cfg)
        self.assertIn("autoHidePhoneEnabled = false", cfg)
        self.assertIn("stealthStoriesEnabled = false", cfg)
        self.assertIn("sealBotSecret(", cfg)
        self.assertIn("unsealBotSecret(", cfg)

        cloak = read_text(CORE / "ColgramCloak.java")
        self.assertIn('"samsung SM-S918B"', cloak)
        self.assertIn("getPresetProfiles()", cloak)
        self.assertIn("canonicalizeModel(", cloak)
        self.assertNotIn("ColgramConfig.getSpoofLang()", cloak)

        prelogin = read_text(TEMPLATES / "ColgramPreLoginCloakSheet.java")
        for forbidden in ("ColgramAi", "ColgramGlobalOrbController", "llama", "Toast.makeText"):
            self.assertNotIn(forbidden, prelogin)
        self.assertIn("fragment.showDialog(sheet)", prelogin)
        self.assertIn("ConnectionsManager.colgramReloadDeviceIdentity()", prelogin)
        self.assertIn("ConnectionsManager.colgramIsDeviceIdentityRestartPending()", prelogin)
        self.assertIn("restartApplicationCleanly(", prelogin)
        self.assertIn("ColgramCloak.getPresetProfiles()", prelogin)
        self.assertIn("ConnectionsManager.colgramGetLiveWireModel()", prelogin)

        ws = read_text(CORE / "ColgramTelegramWsBridge.java")
        self.assertIn("PREWARM_MAX_PER_BUCKET = 1;", ws)
        self.assertIn("PREWARM_MEDIA_MAX_PER_BUCKET = 2;", ws)
        self.assertIn("PREWARM_TTL_MS = 75_000L;", ws)
        self.assertIn("PREWARM_REFRESH_MS = 60_000L;", ws)

        stealth = read_text(CORE / "ColgramPolymorphicStealth.java")
        self.assertNotIn("Windows NT", stealth)
        self.assertNotIn("Edg/", stealth)
        self.assertNotIn("YaBrowser", stealth)
        self.assertIn("ColgramSessionHygiene.getStableAndroidWebUa()", stealth)

        dpi = read_text(CORE / "ColgramDpiBypass.java")
        self.assertIn("ColgramSessionHygiene.EgressMode", dpi)
        self.assertIn("shouldAllowL3RelayFallback(", dpi)
        self.assertIn("shouldRaceDirectAgainstL3Relay(", dpi)

        http = read_text(CORE / "ColgramHttp.java")
        self.assertIn("allowUntrustedRelayForUrl(", http)
        self.assertIn("pickSafeBotApiProxy(", http)

        bot_sync = read_text(CORE / "ColgramBotSync.java")
        self.assertIn("isMtprotoBotAccount(", bot_sync)
        self.assertIn("isSafeBotApiProxy(", bot_sync)

        vp = read_text(SCRIPTS / "verify-privacy.py")
        self.assertIn("ColgramConfig.isMaxAnonymityEnabled", vp)


if __name__ == "__main__":
    unittest.main()
