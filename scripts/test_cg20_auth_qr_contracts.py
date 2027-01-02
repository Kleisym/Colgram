"""CG20 Workstream C contract, mirror-parity, EOL, and 2-pass convergence tests."""
from __future__ import annotations

import importlib.util
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
SCRIPTS = ROOT / "scripts"
CORE = ROOT / "colgram-core" / "src" / "main" / "java" / "org" / "colgram" / "core"
TEMPLATES = SCRIPTS / "templates"
TG_SRC = ROOT / "Telegram-Src"
TG_CORE = TG_SRC / "colgram-core" / "src" / "main" / "java" / "org" / "colgram" / "core"
TG_UI = TG_SRC / "TMessagesProj" / "src" / "main" / "java" / "org" / "telegram" / "ui"

if str(SCRIPTS) not in sys.path:
    sys.path.insert(0, str(SCRIPTS))

import qr_login_patches  # noqa: E402
import signup_hardening_patches  # noqa: E402


CONN_REL = "TMessagesProj/src/main/java/org/telegram/tgnet/ConnectionsManager.java"
LOGIN_REL = "TMessagesProj/src/main/java/org/telegram/ui/LoginActivity.java"
PAY_REL = "TMessagesProj/src/main/java/org/telegram/ui/PaymentFormActivity.java"
RU_REL = "TMessagesProj/src/main/res/values-ru/strings.xml"


def _load_apply_patches():
    spec = importlib.util.spec_from_file_location("apply_patches_cg20_c", SCRIPTS / "apply-patches.py")
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


class Cg20AuthQrContractsTest(unittest.TestCase):
    def test_ws_c_mirrors_and_crlf_purity(self):
        if not (TG_SRC / "TMessagesProj").is_dir():
            self.skipTest("Telegram-Src not present")

        core_src = CORE / "ColgramQrAuthPolicy.java"
        core_dst = TG_CORE / "ColgramQrAuthPolicy.java"
        self.assertTrue(core_src.is_file())
        self.assertTrue(core_dst.is_file())
        self.assertEqual(core_src.read_bytes(), core_dst.read_bytes(), "ColgramQrAuthPolicy mirror drift")

        for tpl_name in ("ColgramQRLoginBottomSheet.java", "ColgramLoginPayHelper.java"):
            src = TEMPLATES / tpl_name
            dst = TG_UI / tpl_name
            self.assertTrue(src.is_file())
            self.assertTrue(dst.is_file())
            raw = src.read_bytes()
            self.assertEqual(raw, dst.read_bytes(), f"{tpl_name} mirror drift")
            crlf = raw.count(b"\r\n")
            bare_lf = raw.count(b"\n") - crlf
            self.assertFalse(crlf and bare_lf, f"{tpl_name} has mixed CRLF/LF")
            if os.name == "nt":
                self.assertGreater(crlf, 0, f"{tpl_name} must be CRLF-pure")
                self.assertEqual(0, bare_lf, f"{tpl_name} has bare LF bytes: {bare_lf}")

    def test_qr_sheet_l12_and_resilience_contracts(self):
        qr = (TEMPLATES / "ColgramQRLoginBottomSheet.java").read_text(encoding="utf-8")
        for forbidden in (
            "startAutoConfirm",
            "stopAutoConfirm",
            "autoConfirmRunnable",
            "autoConfirmAttempts",
            "Toast.makeText",
            "import android.widget.Toast;",
            "bottomSheet.show()",
            "new Thread(",
            "waitSec <= 5",
        ):
            self.assertNotIn(forbidden, qr, f"Forbidden symbol in ColgramQRLoginBottomSheet: {forbidden}")

        for required in (
            "MANUAL_CHECK_DEBOUNCE_MS = 3000L;",
            "scanInFlight",
            "exportInFlight",
            "migrating",
            "requestGeneration",
            "tokenExpiresServerSec",
            "tokenFetchedMonoMs",
            "tokenTtlMs",
            "onLoginTokenUpdate(",
            "activity.showDialog(bottomSheet",
            "sendTrackedRequest(",
            "cancelActiveRequests()",
            "bindRequestToGuid(",
            "instanceof TLRPC.TL_auth_authorization",
            "Utilities.globalQueue.postRunnable(",
            "Utilities.stageQueue.postRunnable(",
            "ColgramUiKit.showNotice(",
            "ColgramQrAuthPolicy.computeNextRefreshDelayMs(",
            "ColgramQrAuthPolicy.WATCHDOG_TIMEOUT_MS",
            "ColgramQrAuthPolicy.isExpiredTokenError(",
            "Действует ещё ",
            "Обновить QR",
            "Проверить сейчас",
            "NotificationCenter.didUpdateConnectionState",
            "NotificationCenter.proxySettingsChanged",
            "ConnectionsManager.ConnectionTypeGeneric, true",
            "req.except_ids = collectExceptIds()",
        ):
            self.assertIn(required, qr, f"Missing required symbol in ColgramQRLoginBottomSheet: {required}")

    def test_login_pay_helper_contracts(self):
        lph = (TEMPLATES / "ColgramLoginPayHelper.java").read_text(encoding="utf-8")
        self.assertNotIn("Toast.makeText", lph)
        self.assertNotIn("READ_PHONE_STATE", lph)
        self.assertNotIn("koliti", lph.lower())
        self.assertNotIn("colgramai", lph.lower())
        for required in (
            "isOfficialGoogleSignInSupported()",
            "ColgramQrAuthPolicy.isOfficialGoogleSignInPackage(",
            "ColgramQrAuthPolicy.shouldShowForeignEgressWarning(",
            "ColgramSessionHygiene.resetEgressForNetworkChange(",
            "ColgramConfig.setDpiBypassEnabled(true);",
            "ColgramProxyManager.ensureLocalBaseRoute(appCtx);",
            "boolean appliedLive = ConnectionsManager.colgramReloadDeviceIdentity()",
            "Перезапустить и применить",
            "switchToLocalDpiDirect(",
            "PINNED_L3_RELAY",
            "createPhoneEgressBanner(",
            "onGoogleSignInApiException(",
        ):
            self.assertIn(required, lph, f"Missing symbol in ColgramLoginPayHelper: {required}")

    def test_qr_login_patches_2pass_on_current_and_upstream_head(self):
        if not (TG_SRC / "TMessagesProj").is_dir():
            self.skipTest("Telegram-Src not present")
        ap = _load_apply_patches()

        def assert_2pass_conn(repo_dir: Path, label: str) -> None:
            cm_file = repo_dir / CONN_REL
            had_crlf = b"\r\n" in cm_file.read_bytes()
            ap.PATCH_MISSES.clear()
            qr_login_patches.apply(str(repo_dir), ap.patch_file, ap._patch_file_eol)
            self.assertEqual([], ap.PATCH_MISSES, f"{label} pass 1 misses: {ap.PATCH_MISSES}")
            snap1 = cm_file.read_bytes()

            ap.PATCH_MISSES.clear()
            qr_login_patches.apply(str(repo_dir), ap.patch_file, ap._patch_file_eol)
            self.assertEqual([], ap.PATCH_MISSES, f"{label} pass 2 misses: {ap.PATCH_MISSES}")
            snap2 = cm_file.read_bytes()
            self.assertEqual(snap1, snap2, f"{label} pass 2 drifted")
            self.assertEqual(had_crlf, b"\r\n" in snap2, f"{label} EOL flipped")
            txt = snap2.decode("utf-8").replace("\r\n", "\n")
            self.assertIn("TLRPC.TL_updateShort", txt)
            self.assertIn("TLRPC.TL_updates", txt)
            self.assertIn("TLRPC.TL_updatesCombined", txt)
            self.assertIn("colgramContainsLoginTokenUpdate(constructor, message)", txt)
            self.assertEqual(1, txt.count("org.telegram.ui.ColgramQRLoginBottomSheet.onLoginTokenUpdate(currentAccount);"))

        with tempfile.TemporaryDirectory() as td1:
            p1 = Path(td1)
            (p1 / CONN_REL).parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(TG_SRC / CONN_REL, p1 / CONN_REL)
            assert_2pass_conn(p1, "CURRENT_TG_SRC")

        with tempfile.TemporaryDirectory() as td2:
            p2 = Path(td2)
            (p2 / CONN_REL).parent.mkdir(parents=True, exist_ok=True)
            raw = subprocess.check_output(["git", "-C", str(TG_SRC), "show", "HEAD:" + CONN_REL])
            (p2 / CONN_REL).write_bytes(raw)
            assert_2pass_conn(p2, "UPSTREAM_HEAD_F2908B14")

    def test_signup_hardening_cg20_2pass_on_current_and_010(self):
        if not (TG_SRC / "TMessagesProj").is_dir():
            self.skipTest("Telegram-Src not present")
        ap = _load_apply_patches()
        rels = (LOGIN_REL, PAY_REL, RU_REL)

        def assert_2pass(tmp_path: Path, label: str) -> None:
            eols = {r: (b"\r\n" in (tmp_path / r).read_bytes()) for r in rels}
            ap.PATCH_MISSES.clear()
            signup_hardening_patches.apply(str(tmp_path), ap.patch_file, ap._patch_file_eol)
            self.assertEqual([], ap.PATCH_MISSES, f"{label} pass 1 misses: {ap.PATCH_MISSES}")
            s1 = {r: (tmp_path / r).read_bytes() for r in rels}

            ap.PATCH_MISSES.clear()
            signup_hardening_patches.apply(str(tmp_path), ap.patch_file, ap._patch_file_eol)
            self.assertEqual([], ap.PATCH_MISSES, f"{label} pass 2 misses: {ap.PATCH_MISSES}")
            s2 = {r: (tmp_path / r).read_bytes() for r in rels}

            for r in rels:
                self.assertEqual(s1[r], s2[r], f"{label} pass 2 drifted on {r}")
                self.assertEqual(eols[r], b"\r\n" in s2[r], f"{label} EOL flipped on {r}")

            la = s2[LOGIN_REL].decode("utf-8").replace("\r\n", "\n")
            self.assertIn("ColgramQrAuthPolicy.shouldAllowFirebaseSmsChallenge(", la)
            self.assertIn("simcardAvailable = false; checkPermissions = false;", la)
            self.assertIn("settings.allow_missed_call = AndroidUtilities.isSimAvailable();", la)
            self.assertIn("settings.allow_app_hash = false;", la)
            self.assertIn("ColgramLoginPayHelper.isOfficialGoogleSignInSupported()", la)
            self.assertIn("View.AUTOFILL_HINT_EMAIL_ADDRESS", la)
            self.assertIn("Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, Intent.CATEGORY_APP_EMAIL)", la)
            self.assertIn("Открыть почту", la)
            self.assertIn("colgramShouldHideProxyButton()", la)
            self.assertIn("radialProgressView.setVisibility(View.INVISIBLE);", la)
            self.assertIn("onAnimationCancel(Animator animation)", la)
            self.assertIn("if (request != BasePermissionsActivity.REQUEST_CODE_SIGN_IN_WITH_GOOGLE)", la)
            self.assertEqual(2, la.count("ColgramLoginPayHelper.onGoogleSignInApiException("))

        with tempfile.TemporaryDirectory() as td1:
            p1 = Path(td1)
            for r in rels:
                (p1 / r).parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(TG_SRC / r, p1 / r)
            assert_2pass(p1, "CURRENT_TG_SRC")

        with tempfile.TemporaryDirectory() as td2:
            p2 = Path(td2)
            subprocess.run(["git", "init", "-q"], cwd=p2, check=True)
            for r in rels:
                (p2 / r).parent.mkdir(parents=True, exist_ok=True)
                (p2 / r).write_bytes(subprocess.check_output(["git", "-C", str(TG_SRC), "show", "HEAD:" + r]))
            import json as _json
            _pinned_ver = _json.loads((ROOT / "config" / "telegram-native.json").read_text(encoding="utf-8"))["telegram_version"]
            patch_txt = (ROOT / f"patches/010-colgram-{_pinned_ver}-consolidated.patch").read_text(encoding="utf-8", errors="ignore")
            parts = []
            for r in rels:
                marker = f"diff --git a/{r} b/{r}"
                idx = patch_txt.find(marker)
                self.assertNotEqual(-1, idx, r)
                nxt = patch_txt.find("\ndiff --git ", idx + 1)
                parts.append(patch_txt[idx : nxt if nxt != -1 else len(patch_txt)])
            subprocess.run(["git", "apply", "--whitespace=nowarn", "-"], input=("\n".join(parts) + "\n").encode("utf-8"), cwd=p2, check=True)
            assert_2pass(p2, "CLEAN_010_CONSOLIDATED")


if __name__ == "__main__":
    unittest.main()
