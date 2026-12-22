#!/usr/bin/env python3
"""CG41 Engineer 3 — Manifest Regex, Reflection, Core Engine & Patcher Hardening Contract Tests.

Verifies:
1. Manifest regex safety (`[^/>]*`) at all 4 sites in `scripts/apply-patches.py` + idempotent recovery
   guards for `ColgramBootReceiver` and `ColgramNotificationListenerService`, plus zero duplicate
   single-line `BuildVars` rule and upgraded ProGuard rules in `scripts/koliti_split_patches.py`.
2. Core reflection, concurrency, performance, and hygiene fixes across `ColgramPythonEngine`,
   `ColgramBotSync`, `ColgramCloudVault`, `ColgramPluginManager`, `ColgramUpdater`, and `ColgramConfig`
   (including real JVM compile + unit execution against `android.jar` when available).
3. Isolated temp-copy 2-pass idempotency, EOL preservation, semantic invariants, and
   `colgram-check.py --syntax` across every patched `Telegram-Src` file for `apply-patches.py`,
   `koliti_split_patches.py`, `cg36_chatload_patches.py`, `cg36_warp_ui_patches.py`,
   `bypass_bg_patches.py`, `cg34_msg_adblock_patches.py`, and `cg28_privacy_protocol_patches.py`.
"""
from __future__ import annotations

import hashlib
import importlib.util
import os
import pathlib
import re
import shutil
import subprocess
import sys
import tempfile
import unittest
import xml.etree.ElementTree as ET

REPO_ROOT = pathlib.Path(__file__).resolve().parent.parent
SCRIPTS_DIR = REPO_ROOT / "scripts"
CORE_DIR = REPO_ROOT / "colgram-core" / "src" / "main" / "java" / "org" / "colgram" / "core"
TG_SRC = REPO_ROOT / "Telegram-Src"

if str(SCRIPTS_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPTS_DIR))


def _load_apply_patches():
    spec = importlib.util.spec_from_file_location("apply_patches_cg41", SCRIPTS_DIR / "apply-patches.py")
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


def _read_norm(path: pathlib.Path) -> str:
    return path.read_text(encoding="utf-8", errors="ignore").replace("\r\n", "\n")


def _sha256(path: pathlib.Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def _assert_uniform_eol(tc: unittest.TestCase, path: pathlib.Path, expect_crlf: bool) -> None:
    raw = path.read_bytes()
    crlf = raw.count(b"\r\n")
    bare_lf = raw.count(b"\n") - crlf
    if expect_crlf:
        tc.assertEqual(bare_lf, 0, f"{path.name} must be pure CRLF (found {bare_lf} bare LF)")
        tc.assertGreater(crlf, 0, f"{path.name} must have CRLF lines")
    else:
        tc.assertEqual(crlf, 0, f"{path.name} must be pure LF (found {crlf} CRLF)")
        tc.assertGreater(bare_lf, 0, f"{path.name} must have LF lines")


def _find_tool(name: str) -> str | None:
    exe = f"{name}.exe" if os.name == "nt" else name
    for cand in (
        os.path.join(os.environ.get("JAVA_HOME", ""), "bin", exe),
        rf"C:\colgram-tools\jdk-17.0.20.1+1\bin\{exe}" if os.name == "nt" else "",
    ):
        if cand and os.path.isfile(cand):
            return cand
    return shutil.which(name)


def _find_android_jar() -> str | None:
    homes = [
        os.environ.get("ANDROID_HOME"),
        os.environ.get("ANDROID_SDK_ROOT"),
        os.path.join(os.path.expanduser("~"), "Android", "Sdk"),
    ]
    if os.name == "nt":
        homes += [
            os.path.join(os.path.expanduser("~"), "AppData", "Local", "Android", "Sdk"),
            r"C:\android-sdk",
        ]
    for base in homes:
        if not base:
            continue
        for api in ("android-36", "android-35", "android-34", "android-33"):
            jar = os.path.join(base, "platforms", api, "android.jar")
            if os.path.isfile(jar):
                return jar
    return None


class Cg41ManifestReflectionContractsTest(unittest.TestCase):
    def test_01_manifest_regex_non_greedy_and_component_recovery(self) -> None:
        ap = _load_apply_patches()
        ap_src = _read_norm(SCRIPTS_DIR / "apply-patches.py")

        # None of the 4 manifest component regex sites may use greedy [^>]* before (?:/\s*>|>[\s\S]*?</
        self.assertNotRegex(
            ap_src,
            r'\[\^>\]\*\(\?:/\\s\*>\|>\[\\s\\S\]\*\?</',
            "Greedy [^>]* before (?:/\\s*>|>...) eats following manifest components",
        )
        self.assertNotIn(
            r'android:name="org\.colgram\.singbox\.ColgramVpnService"[^>]*(?:/>|>[\s\S]*?</service>)',
            ap_src,
        )
        self.assertGreaterEqual(ap_src.count("[^/>]*(?:/\\s*>|>["), 4)

        # Exact reproduction of 010-colgram-12.10.6-consolidated.patch self-closing dataSync service
        sample_manifest = """<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android" xmlns:tools="http://schemas.android.com/tools" package="org.colgram.messenger">
    <application android:label="Colgram">
        <service
            android:name="org.colgram.core.ColgramForegroundService"
            android:enabled="true"
            android:exported="false"
            android:foregroundServiceType="dataSync"
            android:stopWithTask="false" />
        <receiver
            android:name="org.colgram.core.ColgramBootReceiver"
            android:enabled="true"
            android:exported="true"
            android:directBootAware="false">
            <intent-filter android:priority="1000">
                <action android:name="android.intent.action.BOOT_COMPLETED" />
                <action android:name="android.intent.action.QUICKBOOT_POWERON" />
                <action android:name="com.htc.intent.action.QUICKBOOT_POWERON" />
                <action android:name="android.intent.action.MY_PACKAGE_REPLACED" />
            </intent-filter>
        </receiver>
        <service
            android:name="org.colgram.core.ColgramBootJobService"
            android:enabled="true"
            android:exported="false"
            android:permission="android.permission.BIND_JOB_SERVICE" />
        <service
            android:name="org.telegram.messenger.ColgramNotificationListenerService"
            android:exported="true"
            android:label="Colgram Антиспам"
            android:permission="android.permission.BIND_NOTIFICATION_LISTENER_SERVICE">
            <intent-filter>
                <action android:name="android.service.notification.NotificationListenerService" />
            </intent-filter>
        </service>
        <service android:name="org.telegram.messenger.GcmPushListenerService" android:exported="false" />
        <service android:name="org.colgram.test.KeepMeService" android:exported="false">
            <intent-filter><action android:name="test.KEEP" /></intent-filter>
        </service>
        <service android:name="com.google.firebase.messaging.FirebaseMessagingService" android:exported="false" />
        <service android:name="org.colgram.test.KeepAfterFcmService" android:exported="false">
            <intent-filter><action android:name="test.KEEP2" /></intent-filter>
        </service>
    </application>
</manifest>
"""
        legacy_fgs = re.compile(
            r'<service\s+android:name="org\.colgram\.core\.ColgramForegroundService"[^/>]*'
            r'android:foregroundServiceType="dataSync"[^/>]*(?:/\s*>|>[\s\S]*?</service>)'
        )
        upgraded, count = legacy_fgs.subn(
            '<service android:name="org.colgram.core.ColgramForegroundService" android:foregroundServiceType="specialUse" />',
            sample_manifest,
            count=1,
        )
        self.assertEqual(count, 1)
        self.assertIn("org.colgram.core.ColgramBootReceiver", upgraded)
        self.assertIn("org.colgram.core.ColgramBootJobService", upgraded)
        self.assertIn("org.telegram.messenger.ColgramNotificationListenerService", upgraded)
        ET.fromstring(upgraded)

        # Self-closing GcmPushListenerService and FirebaseMessagingService must NOT eat following <service>
        stripped = ap.strip_variant_manifest_privacy_leaks(upgraded)
        self.assertNotIn("GcmPushListenerService", stripped)
        self.assertIn("org.colgram.test.KeepMeService", stripped)
        cleaned = ap.remove_measurement_components(stripped)
        self.assertIn("org.colgram.test.KeepAfterFcmService", cleaned)
        ET.fromstring(cleaned)

        # Recovery guard restores BOTH missing ColgramBootReceiver and ColgramNotificationListenerService idempotently
        damaged = """<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="org.colgram.messenger">
    <application android:label="Colgram">
        <service android:name="org.colgram.core.ColgramForegroundService" android:foregroundServiceType="specialUse" />
    </application>
</manifest>
"""
        rec1, added1 = ap.ensure_colgram_manifest_components(damaged)
        self.assertEqual(set(added1), {"ColgramBootReceiver", "ColgramBootJobService", "ColgramNotificationListenerService"})
        for req in (
            'android:name="org.colgram.core.ColgramBootReceiver"',
            'android:name="android.intent.action.BOOT_COMPLETED"',
            'android:name="android.intent.action.QUICKBOOT_POWERON"',
            'android:name="com.htc.intent.action.QUICKBOOT_POWERON"',
            'android:name="android.intent.action.MY_PACKAGE_REPLACED"',
            'android:name="org.colgram.core.ColgramBootJobService"',
            'android:name="org.telegram.messenger.ColgramNotificationListenerService"',
            'android:name="android.service.notification.NotificationListenerService"',
        ):
            self.assertIn(req, rec1)
        self.assertNotIn("org.colgram.action.ENABLE_BYPASS", rec1)
        ET.fromstring(rec1)

        rec2, added2 = ap.ensure_colgram_manifest_components(rec1)
        self.assertEqual(added2, [])
        self.assertEqual(rec2, rec1)

    def test_02_proguard_dedup_and_hardened_keep_rules(self) -> None:
        import koliti_split_patches as ksp

        ap = _load_apply_patches()
        with tempfile.TemporaryDirectory() as tmp:
            repo = pathlib.Path(tmp)
            pg = repo / "TMessagesProj/proguard-rules.pro"
            pg.parent.mkdir(parents=True, exist_ok=True)
            pg.write_text(
                "-keep class org.telegram.messenger.* { *; }\n"
                "-keep class org.telegram.messenger.BuildVars { public static java.lang.String BUILD_VERSION_STRING; }\n",
                encoding="utf-8",
            )
            ksp._configure_proguard_rules(str(repo))
            ap.ensure_buildvars_proguard_keep(str(repo))
            once = pg.read_text(encoding="utf-8")
            self.assertEqual(once.count("BUILD_VERSION_STRING"), 1, "BuildVars keep rule must not be duplicated")
            self.assertNotIn(
                "-keep class org.telegram.messenger.BuildVars { public static java.lang.String BUILD_VERSION_STRING; }",
                once,
            )
            for rule in (
                "-keep class org.telegram.ui.Colgram** { *; }",
                "-keep class org.telegram.messenger.Colgram** { *; }",
                "-keep class org.telegram.ui.ActionBar.Theme$* { *; }",
                "-keep class org.telegram.ui.ChatActivity$* { *; }",
                "-keep class org.telegram.ui.LaunchActivity$* { *; }",
                "-keep class org.telegram.ui.DialogsActivity { *; }",
                "-keep class org.telegram.ui.ProxyListActivity { *; }",
            ):
                self.assertIn(rule, once, f"Missing upgraded ProGuard rule: {rule}")

            # Pass 2 idempotency
            ksp._configure_proguard_rules(str(repo))
            ap.ensure_buildvars_proguard_keep(str(repo))
            self.assertEqual(pg.read_text(encoding="utf-8"), once)

    def test_03_core_reflection_plugins_updater_config_contracts(self) -> None:
        # ColgramPythonEngine
        pye = _read_norm(CORE_DIR / "ColgramPythonEngine.java")
        self.assertIn('Class.forName("com.chaquo.python.Python$Platform")', pye)
        self.assertNotIn("com.chaquo.python.PythonPlatform", pye)
        self.assertIn("SELECT mid FROM messages_v2 WHERE uid = ? AND out = 1 AND mid > 0 ORDER BY mid DESC LIMIT ?", pye)
        self.assertIn('getMethod("getStorageQueue")', pye)
        self.assertIn("postToMain(() -> {", pye)

        # ColgramBotSync
        bs = _read_norm(CORE_DIR / "ColgramBotSync.java")
        self.assertIn('Class.forName("org.telegram.tgnet.TLRPC$Message")', bs)
        self.assertNotIn('getConstructor(int.class, messageClass,', bs)
        self.assertNotIn('mcClass.getField("dialogs")', bs)
        self.assertNotIn('mcClass.getField("allDialogs")', bs)
        self.assertIn('mcClass.getMethod("getDialogs", int.class).invoke(mc, 0)', bs)
        self.assertIn('mcClass.getDeclaredField("allDialogs")', bs)
        self.assertIn("allDialogsField.setAccessible(true);", bs)

        # ColgramCloudVault
        cv = _read_norm(CORE_DIR / "ColgramCloudVault.java")
        self.assertIn('Class.forName("org.telegram.messenger.AccountInstance")', cv)
        self.assertIn("resolvePrepareSendingDocumentsMethod(", cv)
        self.assertIn("p.length != 19", cv)
        self.assertNotIn('Class.forName("org.telegram.tgnet.TLRPC$ReplyMarkup")', cv)

        # ColgramPluginManager
        pm = _read_norm(CORE_DIR / "ColgramPluginManager.java")
        self.assertIn("public interface ReloadListener", pm)
        self.assertIn("public static void addReloadListener(", pm)
        self.assertIn("public final boolean hasOnMessageHook;", pm)
        self.assertIn("ON_MESSAGE_DEF_PATTERN", pm)
        self.assertIn("synchronized (RELOAD_LOCK)", pm)
        self.assertIn("p.isEnabled && p.hasOnMessageHook", pm)
        reload_idx = pm.index("List<PluginInfo> nextPlugins = new ArrayList<>();")
        reload_body = pm[reload_idx : reload_idx + 2600]
        self.assertLess(
            reload_body.index("scanDir(internalPluginsDir"),
            reload_body.index("loadedPlugins.clear();"),
            "Disk scan must run off-lock before atomic swap of loadedPlugins",
        )

        # ColgramUpdater
        upd = _read_norm(CORE_DIR / "ColgramUpdater.java")
        self.assertIn("cleanupStaleUpdateApksInternal(ctx, 0L, true);", upd)
        dl_idx = upd.index("public static void downloadAndInstall(\n            final Context context,\n            final String apkUrl,\n            final String versionName,\n            final String expectedSha256,\n            final String sha256Url,\n            final long expectedTotalBytes,")
        dl_body = upd[dl_idx : dl_idx + 1500]
        self.assertNotIn("cleanupStaleUpdateApks(", dl_body, "UI-thread downloadAndInstall must not run APK cleanup")
        self.assertIn("OTA_CHANNEL_CREATED", upd)
        self.assertIn("PROGRESS_NOTIFY_MIN_INTERVAL_MS = 250L", upd)
        self.assertIn("PROGRESS_NOTIFY_MIN_PCT_DELTA = 2", upd)
        self.assertIn("shouldDispatchProgressNotification(", upd)

        # ColgramConfig
        cfg = _read_norm(CORE_DIR / "ColgramConfig.java")
        self.assertNotIn("hygEd.commit();", cfg)
        self.assertNotIn("v3CloakEd.commit();", cfg)
        self.assertIn("hygEd.apply();", cfg)
        self.assertIn("v3CloakEd.apply();", cfg)

    def test_04_jvm_unit_verification_for_cloud_vault_updater_and_plugin_scanner(self) -> None:
        javac = _find_tool("javac")
        java = _find_tool("java")
        android_jar = _find_android_jar()
        if not (javac and java and android_jar):
            self.skipTest("javac/java/android.jar unavailable for JVM verification")

        driver_src = r"""
package org.colgram.core;

import java.lang.reflect.Method;
import java.util.ArrayList;

public class Cg41CoreJvmCheck {
    public static class FakeAccountInstance {}
    public static class FakeSendMessagesHelper {
        public static void prepareSendingDocuments(
                FakeAccountInstance ai, ArrayList<String> paths, ArrayList<String> origs,
                ArrayList<Object> uris, String caption, String mime, long dialogId,
                Object r1, Object r2, Object story, Object quote, Object edit,
                boolean notify, int scheduleDate, Object inputContent, Object chatArgs,
                long effectId, boolean invertMedia, long payStars) {}
        public static void prepareSendingDocuments(
                FakeAccountInstance ai, ArrayList<String> paths, ArrayList<String> origs,
                ArrayList<Object> uris, CharSequence caption, String mime, long dialogId,
                Object r1, Object r2, Object story, Object quote, Object edit,
                boolean notify, int scheduleDate, Object inputContent, Object chatArgs,
                long effectId, boolean invertMedia, long payStars) {}
    }

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
    }

    public static void main(String[] args) {
        // 1. ColgramCloudVault 19-param overload resolution prefers String caption
        Method m = ColgramCloudVault.resolvePrepareSendingDocumentsMethod(
                FakeSendMessagesHelper.class, FakeAccountInstance.class);
        check(m != null, "19-param prepareSendingDocuments must resolve");
        check(m.getParameterTypes().length == 19, "expected 19 params");
        check(m.getParameterTypes()[4] == String.class, "must prefer String overload");

        // 2. ColgramPluginManager on_message hook detection
        check(!ColgramPluginManager.detectOnMessageHook("def on_command(cmd, args):\n    return 'hi'\n"),
                "command-only plugin must not trigger on_message");
        check(!ColgramPluginManager.detectOnMessageHook("# def on_message(did, text):\npass\n"),
                "commented def on_message must not trigger on_message");
        check(ColgramPluginManager.detectOnMessageHook("def on_message(did, text):\n    return None\n"),
                "def on_message must be detected");
        check(ColgramPluginManager.detectOnMessageHook("async def on_message(did, text):\n    return None\n"),
                "async def on_message must be detected");

        // 3. ColgramUpdater progress notification throttling (>=250ms or >=2% delta)
        check(ColgramUpdater.shouldDispatchProgressNotification(1000L, 10, true, 0L, Integer.MIN_VALUE, false),
                "initial tick must dispatch");
        check(!ColgramUpdater.shouldDispatchProgressNotification(1100L, 11, true, 1000L, 10, true),
                "100ms & 1% delta must throttle");
        check(ColgramUpdater.shouldDispatchProgressNotification(1250L, 11, true, 1000L, 10, true),
                "250ms elapsed must dispatch");
        check(ColgramUpdater.shouldDispatchProgressNotification(1050L, 12, true, 1000L, 10, true),
                "2% delta must dispatch");
        check(ColgramUpdater.shouldDispatchProgressNotification(1010L, 100, true, 1000L, 99, true),
                "100% completion must always dispatch");
        check(ColgramUpdater.shouldDispatchProgressNotification(1010L, 10, false, 1000L, 10, true),
                "non-ongoing error/finish state must always dispatch");

        System.out.println("JVM_CG41_CORE_CONTRACTS_OK");
    }
}
"""
        with tempfile.TemporaryDirectory(prefix="cg41-jvm-") as tmp:
            driver = pathlib.Path(tmp) / "Cg41CoreJvmCheck.java"
            driver.write_text(driver_src, encoding="utf-8")
            owned_core_sources = [
                str(CORE_DIR / name)
                for name in (
                    "ColgramPythonEngine.java",
                    "ColgramBotSync.java",
                    "ColgramCloudVault.java",
                    "ColgramPluginManager.java",
                    "ColgramUpdater.java",
                    "ColgramConfig.java",
                )
            ]
            core_src_root = str(REPO_ROOT / "colgram-core" / "src" / "main" / "java")
            compile_proc = subprocess.run(
                [
                    javac,
                    "-encoding",
                    "UTF-8",
                    "-cp",
                    android_jar,
                    "-sourcepath",
                    core_src_root,
                    "-d",
                    tmp,
                    *owned_core_sources,
                    str(driver),
                ],
                capture_output=True,
                text=True,
                encoding="utf-8",
                errors="replace",
            )
            self.assertEqual(
                compile_proc.returncode,
                0,
                f"javac failed on colgram-core:\nSTDOUT:\n{compile_proc.stdout}\nSTDERR:\n{compile_proc.stderr}",
            )
            cp_sep = ";" if os.name == "nt" else ":"
            run_proc = subprocess.run(
                [java, "-cp", f"{tmp}{cp_sep}{android_jar}", "org.colgram.core.Cg41CoreJvmCheck"],
                capture_output=True,
                text=True,
                encoding="utf-8",
                errors="replace",
            )
            self.assertEqual(
                run_proc.returncode,
                0,
                f"JVM check failed:\nSTDOUT:\n{run_proc.stdout}\nSTDERR:\n{run_proc.stderr}",
            )
            self.assertIn("JVM_CG41_CORE_CONTRACTS_OK", run_proc.stdout)

    @unittest.skipUnless((TG_SRC / "TMessagesProj").is_dir(), "Telegram-Src required for isolated temp dry-run")
    def test_05_all_patchers_two_pass_idempotency_and_syntax_on_temp_telegram_src(self) -> None:
        import bypass_bg_patches
        import cg28_privacy_protocol_patches
        import cg34_msg_adblock_patches
        import cg36_chatload_patches
        import cg36_warp_ui_patches
        import koliti_split_patches
        from test_bypass_bg_contracts import TRACK_A_TELEGRAM_RELS

        ap = _load_apply_patches()
        rels = [
            "TMessagesProj/src/main/AndroidManifest.xml",
            "TMessagesProj/proguard-rules.pro",
            "TMessagesProj/src/main/java/org/telegram/messenger/ApplicationLoader.java",
            "TMessagesProj/src/main/java/org/telegram/messenger/ScreenReceiver.java",
            "TMessagesProj/src/main/java/org/telegram/messenger/MessagesController.java",
            "TMessagesProj/src/main/java/org/telegram/messenger/MessagesStorage.java",
            "TMessagesProj/src/main/java/org/telegram/messenger/video/VideoAds.java",
            "TMessagesProj/src/main/java/org/telegram/tgnet/ConnectionsManager.java",
            "TMessagesProj/src/main/java/org/telegram/ui/ChatActivity.java",
            "TMessagesProj/src/main/java/org/telegram/ui/Cells/ChatMessageCell.java",
            "TMessagesProj/src/main/java/org/telegram/ui/ProxyListActivity.java",
            "TMessagesProj/src/main/java/org/telegram/ui/web/BotWebViewContainer.java",
        ]
        all_rels = list(dict.fromkeys(list(rels) + list(TRACK_A_TELEGRAM_RELS)))
        with tempfile.TemporaryDirectory(prefix="cg41-patchers-") as tmp:
            work = pathlib.Path(tmp)
            for rel in all_rels:
                src = TG_SRC / rel
                dst = work / rel
                dst.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(src, dst)

            # Pass 1
            ap.PATCH_MISSES.clear()
            ap.inject_bypass_boot_and_manifest_hotfixes(str(work))
            koliti_split_patches._configure_proguard_rules(str(work))
            ap.ensure_buildvars_proguard_keep(str(work))
            cg36_chatload_patches.apply(str(work))
            cg36_warp_ui_patches.apply(str(work))
            cg34_msg_adblock_patches.apply(str(work))
            cg28_privacy_protocol_patches._patch_webview_and_bot_location(str(work), ap._patch_file_eol)
            bypass_bg_patches.apply(str(work), ap.patch_file, ap._patch_file_eol)
            # Only ignore misses for unrelated files (e.g. BotLocation/WebInstantView not copied)
            copied_names = {pathlib.Path(r).name for r in all_rels}
            relevant_misses = [m for m in ap.PATCH_MISSES if any(n in m for n in copied_names)]
            self.assertEqual(relevant_misses, [], f"Pass 1 misses on copied files: {relevant_misses}")

            snap1 = {rel: (work / rel).read_bytes() for rel in all_rels}

            # Pass 2 — must be 100% byte-identical no-op!
            ap.PATCH_MISSES.clear()
            ap.inject_bypass_boot_and_manifest_hotfixes(str(work))
            koliti_split_patches._configure_proguard_rules(str(work))
            ap.ensure_buildvars_proguard_keep(str(work))
            self.assertFalse(cg36_chatload_patches.apply(str(work)), "cg36_chatload_patches Pass 2 must be no-op")
            self.assertFalse(cg36_warp_ui_patches.apply(str(work)), "cg36_warp_ui_patches Pass 2 must be no-op")
            cg34_msg_adblock_patches.apply(str(work))
            cg28_privacy_protocol_patches._patch_webview_and_bot_location(str(work), ap._patch_file_eol)
            bypass_bg_patches.apply(str(work), ap.patch_file, ap._patch_file_eol)
            for rel in all_rels:
                self.assertEqual((work / rel).read_bytes(), snap1[rel], f"Pass 2 drifted on {rel}")
                raw = (work / rel).read_bytes()
                crlf = raw.count(b"\r\n")
                bare = raw.count(b"\n") - crlf
                self.assertTrue(crlf == 0 or bare == 0, f"Mixed EOL introduced in {rel}")

            # Semantic checks on patched outputs
            man = _read_norm(work / rels[0])
            self.assertIn('android:name="org.colgram.core.ColgramBootReceiver"', man)
            self.assertIn('android:name="org.telegram.messenger.ColgramNotificationListenerService"', man)
            ET.fromstring(man)

            al = _read_norm(work / rels[2])
            self.assertIn("colgramNetworkCallbackLock", al)
            self.assertIn("// colgram-cg41-sync-network-callback", al)
            self.assertIn("catch (Throwable colgramCbErr)", al)
            self.assertIn("// colgram-cg41-gate-start-push-until-inited", al)
            self.assertIn("// colgram-cg41-start-push-after-init", al)

            sr = _read_norm(work / rels[3])
            self.assertIn("// colgram-cg41-screen-receiver-null-guard", sr)
            self.assertIn("if (intent == null || intent.getAction() == null)", sr)
            self.assertIn("Intent.ACTION_SCREEN_OFF.equals(colgramAction)", sr)
            self.assertIn("Intent.ACTION_SCREEN_ON.equals(colgramAction)", sr)

            mc = _read_norm(work / rels[4])
            self.assertIn("// colgram-cg41-clear-saved-cooldown-thread", mc)
            self.assertIn("colgramClearServerQueryCooldown(long dialogId, long threadMessageId)", mc)
            self.assertIn("// colgram-cg41-reset-diff-backoff-on-connect", mc)
            self.assertIn("// colgram-cg41-no-5m-diff-stall-blackout", mc)
            self.assertIn("// colgram-cg41-resetdialogs-stagequeue-sync", mc)

            ca = _read_norm(work / rels[8])
            self.assertIn("// colgram-cg41-ninesec-runnable-field", ca)
            self.assertIn("// colgram-cg41-cancel-ninesec-runnable", ca)
            self.assertIn("// colgram-cg41-tracked-9s-runnable", ca)
            self.assertIn("// colgram-cg41-clear-retry-confirmed-empty", ca)
            self.assertIn("// colgram-cg41-ghost-mention-probe", ca)
            self.assertIn("colgramProbeGhostUnreadMention(", ca)

            pl = _read_norm(work / rels[10])
            self.assertIn("// COLGRAM_CG41_WARP_VERIFY_HELPER = 1", pl)
            self.assertIn("// COLGRAM_CG41_TELEMETRY_REFRESH = 1", pl)
            self.assertIn("((ColgramUiKit.LiveTelemetryCardView) holder.itemView).refreshTelemetry();", pl)
            self.assertIn("// COLGRAM_CG41_HERO_EXTERNAL_VPN = 1", pl)
            self.assertIn("ColgramProxyManager.hasExternalSystemVpn(getContext())", pl)
            self.assertIn("// COLGRAM_CG41_DESTROY_PROBE_CLEANUP = 1", pl)
            self.assertIn("// COLGRAM_CG41_RESTORE_BYPASS_ON_WARP_FAIL = 1", pl)

            bwv = _read_norm(work / rels[11])
            self.assertIn("// colgram-cg41-webview-mediastore-download", bwv)
            self.assertIn("MediaStore.Downloads.EXTERNAL_CONTENT_URI", bwv)
            self.assertIn("createErrorBulletin(", bwv)

            # Syntax check every patched Java file via colgram-check.py --syntax
            java_targets = [str(work / rel) for rel in rels if rel.endswith(".java")]
            proc = subprocess.run(
                [sys.executable, "-B", str(SCRIPTS_DIR / "colgram-check.py"), "--syntax", *java_targets],
                cwd=str(REPO_ROOT),
                capture_output=True,
                text=True,
            )
            self.assertEqual(
                proc.returncode,
                0,
                f"colgram-check.py --syntax failed:\nSTDOUT:\n{proc.stdout}\nSTDERR:\n{proc.stderr}",
            )

    def test_06_eol_purity_for_all_cg41_owned_files(self) -> None:
        if os.name == "nt":
            _assert_uniform_eol(self, SCRIPTS_DIR / "apply-patches.py", expect_crlf=True)
        for p in (
            SCRIPTS_DIR / "koliti_split_patches.py",
            SCRIPTS_DIR / "cg36_chatload_patches.py",
            SCRIPTS_DIR / "cg36_warp_ui_patches.py",
            SCRIPTS_DIR / "cg34_msg_adblock_patches.py",
            SCRIPTS_DIR / "cg28_privacy_protocol_patches.py",
            SCRIPTS_DIR / "bypass_bg_patches.py",
            CORE_DIR / "ColgramPythonEngine.java",
            CORE_DIR / "ColgramBotSync.java",
            CORE_DIR / "ColgramCloudVault.java",
            CORE_DIR / "ColgramPluginManager.java",
            CORE_DIR / "ColgramUpdater.java",
            CORE_DIR / "ColgramConfig.java",
            pathlib.Path(__file__).resolve(),
        ):
            _assert_uniform_eol(self, p, expect_crlf=False)


if __name__ == "__main__":
    unittest.main(verbosity=2)
