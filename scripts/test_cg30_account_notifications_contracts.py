#!/usr/bin/env python3
"""Contract & isolated 2-pass idempotency tests for CG30 Multi-Account Notifications."""
from __future__ import annotations

import hashlib
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
SCRIPTS = ROOT / "scripts"
TEMPLATES = SCRIPTS / "templates"
CORE = ROOT / "colgram-core" / "src" / "main" / "java" / "org" / "colgram" / "core"
TG_SRC = ROOT / "Telegram-Src"

if str(SCRIPTS) not in sys.path:
    sys.path.insert(0, str(SCRIPTS))

import cg24_notifications_patches  # noqa: E402
import cg30_account_notifications_patches  # noqa: E402


def _read(path: Path) -> str:
    return path.read_text(encoding="utf-8", errors="ignore").replace("\r\n", "\n")


def _sha256(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def _make_eol_patcher(misses: list[str], rewrites: list[str]):
    def _patch(filepath: str, target: str, replacement: str, description: str = "") -> bool:
        p = Path(filepath)
        if not p.is_file():
            misses.append(description or filepath)
            return False
        raw = p.read_bytes()
        crlf = b"\r\n" in raw
        norm = raw.decode("utf-8", errors="ignore").replace("\r\n", "\n")
        t_norm = target.replace("\r\n", "\n")
        r_norm = replacement.replace("\r\n", "\n")
        if r_norm and r_norm in norm:
            return True
        if t_norm not in norm:
            misses.append(description or filepath)
            return False
        updated = norm.replace(t_norm, r_norm, 1)
        if updated != norm:
            out = updated.replace("\n", "\r\n") if crlf else updated
            p.write_bytes(out.encode("utf-8"))
            rewrites.append(description or p.name)
        return True

    return _patch


def _extract_method(src: str, signature_prefix: str) -> str:
    idx = src.index(signature_prefix)
    brace_open = src.index("{", idx)
    depth = 0
    for pos in range(brace_open, len(src)):
        ch = src[pos]
        if ch == "{":
            depth += 1
        elif ch == "}":
            depth -= 1
            if depth == 0:
                return src[idx : pos + 1]
    raise AssertionError(f"Unclosed brace for {signature_prefix}")


class Cg30AccountNotificationsContractsTest(unittest.TestCase):
    def test_01_core_prefs_center_and_hook_handler_contracts(self):
        prefs_path = CORE / "ColgramNotificationPrefs.java"
        center_path = CORE / "ColgramNotificationCenter.java"
        hook_path = CORE / "ColgramHookHandler.java"

        for p in (prefs_path, center_path, hook_path):
            self.assertTrue(p.is_file(), f"Missing {p}")
            raw = p.read_bytes()
            crlf = raw.count(b"\r\n")
            bare_lf = raw.count(b"\n") - crlf
            self.assertTrue(crlf == 0 or bare_lf == 0, f"Mixed EOL in {p.name}")

        np = _read(prefs_path)
        for token in (
            'KEY_ALL_ACCOUNTS_NOTIFICATIONS = "all_accounts_notifications"',
            'KEY_MUTED_ACCOUNT_KEYS = "muted_account_keys"',
            "ColgramAccountVaultPolicy.stableAccountKey(",
            "public static boolean isAllAccountsNotificationsEnabled()",
            "public static void setAllAccountsNotificationsEnabled(boolean enabled)",
            "public static void syncAllAccountsFromLegacy(boolean legacyAllAccounts)",
            "public static boolean isAccountNotificationsEnabled(long userId, int slot)",
            "public static void setAccountNotificationsEnabled(long userId, int slot, boolean enabled)",
            "public static Set<String> getMutedAccountKeys()",
            "public static int getMutedAccountsCount()",
            "public static boolean isAccountAllowedToNotify(",
            "public static boolean shouldAllowAccountNotifications(",
            "public static String formatAccountsSummary()",
        ):
            self.assertIn(token, np, f"ColgramNotificationPrefs missing: {token}")

        reset_body = _extract_method(np, "public static void resetToDefaults()")
        self.assertNotIn("sp.edit().clear()", reset_body, "resetToDefaults must not wipe account mute keys")
        self.assertNotIn("KEY_ALL_ACCOUNTS_NOTIFICATIONS", reset_body)
        self.assertNotIn("KEY_MUTED_ACCOUNT_KEYS", reset_body)

        nc = _read(center_path)
        for token in (
            "POSTED_ACCOUNT_BY_NOTIF_ID",
            "static long resolveAccountUserId(int account)",
            "isCategoryAllowedForAccount(category, resolvedAccount)",
            "public static void cancelNotificationsForAccount(Context ctx, int account)",
            "nm.cancel(SUMMARY_NOTIFICATION_ID)",
        ):
            self.assertIn(token, nc, f"ColgramNotificationCenter missing: {token}")

        dispatch_body = _extract_method(nc, "private static void dispatchInternal(")
        self.assertLess(
            dispatch_body.index("isCategoryAllowedForAccount(category, resolvedAccount)"),
            dispatch_body.index("LAST_POST_MS_BY_CATEGORY.compute("),
            "Account policy gate must execute BEFORE throttle timestamp stamping",
        )

        hh = _read(hook_path)
        kw_body = _extract_method(hh, "private static void colgramKeywordAlerts(")
        self.assertIn("ColgramNotificationPrefs.shouldAllowAccountNotifications(", kw_body)
        self.assertLess(
            kw_body.index("ColgramNotificationPrefs.shouldAllowAccountNotifications("),
            kw_body.index("ColgramConfig.keywordAlertMatches("),
        )

    def test_02_notifications_activity_template_summary_and_crlf(self):
        path = TEMPLATES / "ColgramNotificationsActivity.java"
        self.assertTrue(path.is_file(), f"Missing {path}")
        raw = path.read_bytes()
        crlf = raw.count(b"\r\n")
        bare_lf = raw.count(b"\n") - crlf
        self.assertTrue(crlf == 0 or bare_lf == 0, "Mixed EOL in ColgramNotificationsActivity.java")
        if os.name == "nt":
            self.assertGreater(crlf, 0, "ColgramNotificationsActivity.java must use CRLF on Windows")
            self.assertEqual(0, bare_lf, "ColgramNotificationsActivity.java contains bare LF")

        src = _read(path)
        self.assertIn("ColgramNotificationPrefs.formatAccountsSummary()", src)
        self.assertIn("new NotificationsSettingsActivity()", src)

    def test_03_isolated_two_pass_idempotency_all_targets_current_and_pristine(self):
        if not (TG_SRC / "TMessagesProj").is_dir():
            self.skipTest("Telegram-Src checkout not present")

        rel_targets = [
            "TMessagesProj/src/main/java/org/telegram/messenger/NotificationsController.java",
            "TMessagesProj/src/main/java/org/telegram/ui/NotificationsSettingsActivity.java",
            "TMessagesProj/src/main/java/org/telegram/messenger/ApplicationLoader.java",
            "TMessagesProj/src/main/java/org/telegram/messenger/SharedConfig.java",
            "TMessagesProj/src/main/java/org/telegram/ui/LaunchActivity.java",
            "TMessagesProj/src/main/java/org/telegram/ui/ExternalActionActivity.java",
            "TMessagesProj/src/main/java/org/telegram/messenger/MessagesController.java",
            "TMessagesProj/src/main/java/org/telegram/messenger/PushListenerController.java",
            "TMessagesProj/src/main/java/org/telegram/ui/PopupNotificationActivity.java",
        ]

        scenarios: list[tuple[str, dict[str, bytes]]] = [
            ("current_tree", {rel: (TG_SRC / rel).read_bytes() for rel in rel_targets})
        ]
        try:
            pristine_map: dict[str, bytes] = {}
            for rel in rel_targets:
                pristine_map[rel] = subprocess.check_output(
                    ["git", "-C", str(TG_SRC), "show", f"HEAD:{rel}"]
                )
            scenarios.append(("pristine_head", pristine_map))
        except Exception:
            pass

        for label, file_map in scenarios:
            with self.subTest(scenario=label), tempfile.TemporaryDirectory() as tmp:
                repo = Path(tmp) / "Telegram-Src"
                copied: list[Path] = []
                for rel, data in file_map.items():
                    dst = repo / rel
                    dst.parent.mkdir(parents=True, exist_ok=True)
                    dst.write_bytes(data)
                    copied.append(dst)

                # Pass 1
                misses1: list[str] = []
                rewrites1: list[str] = []
                p1 = _make_eol_patcher(misses1, rewrites1)
                cg30_account_notifications_patches.apply_cg30_account_notifications_patches(str(repo), p1)
                self.assertEqual(misses1, [], f"{label} Pass 1 misses: {misses1}")
                if label == "pristine_head":
                    self.assertGreater(len(rewrites1), 0, f"{label} Pass 1 expected rewrites")

                # Verify all 9 patched files' contracts
                nc = _read(repo / rel_targets[0])
                for token in (
                    "public static boolean isAccountNotificationAllowed(int account)",
                    "public boolean isAccountNotificationAllowed()",
                    "public void suppressAccountNotificationsNow()",
                    "public static void syncAllAccountsNotificationsState()",
                    "if (!uc.isClientActivated()) {\n                    continue;\n                }\n                NotificationsController nc = getInstance(a);",
                    "if (UserConfig.getInstance(badgeAcc).isClientActivated()) {\n                getInstance(badgeAcc).updateBadge();\n            }",
                    "ColgramNotificationCenter.cancelNotificationsForAccount(",
                    "VoIPPreNotificationService.dismiss(ApplicationLoader.applicationContext, false);",
                    "PendingIntent.getService(ApplicationLoader.applicationContext, currentAccount, intent, PendingIntent.FLAG_MUTABLE);",
                    "if (!isAccountNotificationAllowed(a)) {",
                    "TLRPC.Chat chat = MessagesController.getInstance(a).getChat(-dialog.id);",
                    "if (!isFcm && isAccountNotificationAllowed()) {\n                        playInChatSound();",
                    "if (!popupArrayAdd.isEmpty() && isAccountNotificationAllowed() && !AndroidUtilities.needShowPasscode()",
                    "if (currentAccount == 0) {",
                ):
                    self.assertIn(token, nc, f"{label} NotificationsController missing: {token}")

                # Check uniform EOL preservation on NotificationsController
                raw_nc = (repo / rel_targets[0]).read_bytes()
                self.assertTrue(
                    raw_nc.count(b"\r\n") == 0 or (raw_nc.count(b"\n") - raw_nc.count(b"\r\n")) == 0,
                    f"{label} Mixed EOL in NotificationsController.java",
                )

                nsa = _read(repo / rel_targets[1])
                for token in (
                    "private int accountsStartRow;",
                    "private int accountsEndRow;",
                    "private void updateAccountRows()",
                    "NotificationCenter.getGlobalInstance().addObserver(this, NotificationCenter.activeAccountChanged);",
                    "NotificationCenter.getGlobalInstance().removeObserver(this, NotificationCenter.activeAccountChanged);",
                    "holder.itemView.setAlpha(1f);",
                    "holder.itemView.setAlpha(0.58f);",
                    "Со всех включённых аккаунтов",
                    "Только текущий выбранный аккаунт",
                    "Приостановлено («Все аккаунты» выкл)",
                    "Отключён вручную",
                    "Текущий аккаунт",
                    " · Бот",
                    "UserObject.getUserName(user)",
                    "UserObject.getPublicUsername(user)",
                    "NotificationsController.syncAllAccountsNotificationsState();",
                ):
                    self.assertIn(token, nsa, f"{label} NotificationsSettingsActivity missing: {token}")
                # Strict privacy: never render raw phone numbers
                self.assertNotIn("getClientPhone(", nsa, f"{label} NotificationsSettingsActivity must not display phone")
                self.assertNotIn("user.phone", nsa, f"{label} NotificationsSettingsActivity must not display user.phone")

                al = _read(repo / rel_targets[2])
                self.assertIn("org.colgram.core.ColgramNotificationPrefs.init(applicationContext != null ? applicationContext : this);", al)
                self.assertIn("if (!UserConfig.getInstance(0).isConfigLoaded()) {", al)

                sc = _read(repo / rel_targets[3])
                self.assertIn("org.colgram.core.ColgramNotificationPrefs.syncAllAccountsFromLegacy(showNotificationsForAllAccounts);", sc)

                la = _read(repo / rel_targets[4])
                self.assertIn("checkCurrentAccount();\n        NotificationsController.syncAllAccountsNotificationsState();", la)
                if label == "current_tree":
                    self.assertGreaterEqual(
                        la.count("NotificationsController.syncAllAccountsNotificationsState();"),
                        3,
                        "current_tree LaunchActivity must sync in switchToAccount + colgramEnsureActivatedAccount",
                    )

                ea = _read(repo / rel_targets[5])
                self.assertIn("org.telegram.messenger.NotificationsController.syncAllAccountsNotificationsState();", ea)

                mc = _read(repo / rel_targets[6])
                self.assertIn(
                    "UserConfig.selectedAccount = account;\n                    UserConfig.getInstance(0).saveConfig(false);\n                    NotificationsController.syncAllAccountsNotificationsState();",
                    mc,
                )
                self.assertIn("if (!NotificationsController.isAccountNotificationAllowed(currentAccount)) {", mc)

                plc = _read(repo / rel_targets[7])
                self.assertIn("if (NotificationsController.isAccountNotificationAllowed(account)) {\n                                    VoIPGroupNotification.request(", plc)

                pna = _read(repo / rel_targets[8])
                self.assertEqual(
                    pna.count("if (UserConfig.getInstance(a).isClientActivated() && NotificationsController.isAccountNotificationAllowed(a))"),
                    2,
                    f"{label} PopupNotificationActivity must filter both handleIntent and pushMessagesUpdated loops",
                )

                # Snapshot hashes & mtimes after Pass 1
                hashes_p1 = {p: _sha256(p) for p in copied}
                mtimes_p1 = {p: p.stat().st_mtime_ns for p in copied}

                # Pass 2 (strict 2-pass idempotency: 0 misses, 0 rewrites, 0 byte/mtime changes)
                misses2: list[str] = []
                rewrites2: list[str] = []
                p2 = _make_eol_patcher(misses2, rewrites2)
                cg30_account_notifications_patches.apply_cg30_account_notifications_patches(str(repo), p2)
                self.assertEqual(misses2, [], f"{label} Pass 2 misses: {misses2}")
                self.assertEqual(rewrites2, [], f"{label} Pass 2 rewrites: {rewrites2}")
                for p in copied:
                    self.assertEqual(_sha256(p), hashes_p1[p], f"{label} Pass 2 mutated {p.name}")
                    self.assertEqual(p.stat().st_mtime_ns, mtimes_p1[p], f"{label} Pass 2 touched mtime on {p.name}")

                # Cross-patcher idempotency check: re-running cg24_notifications_patches after cg30
                if label == "current_tree":
                    misses_cg24: list[str] = []
                    rewrites_cg24: list[str] = []
                    p_cg24 = _make_eol_patcher(misses_cg24, rewrites_cg24)
                    cg24_notifications_patches.apply(str(repo), p_cg24, p_cg24)
                    self.assertEqual(misses_cg24, [], f"cg24 after cg30 misses: {misses_cg24}")
                    self.assertEqual(rewrites_cg24, [], f"cg24 after cg30 rewrites: {rewrites_cg24}")


if __name__ == "__main__":
    unittest.main()
