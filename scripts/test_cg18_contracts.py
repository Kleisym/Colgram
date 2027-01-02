"""CG18 contract, mirror-parity, and 2-pass convergence tests across Workstreams A, B, and C."""
from __future__ import annotations

import importlib.util
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
SCRIPTS = ROOT / "scripts"
CORE = ROOT / "colgram-core" / "src" / "main" / "java" / "org" / "colgram" / "core"
SINGBOX = ROOT / "vendor" / "colgram-singbox" / "src" / "main" / "java" / "org" / "colgram" / "singbox"
TEMPLATES = SCRIPTS / "templates"
TG_SRC = ROOT / "Telegram-Src"
TG_CORE = TG_SRC / "colgram-core" / "src" / "main" / "java" / "org" / "colgram" / "core"
TG_SINGBOX = TG_SRC / "colgram-singbox" / "src" / "main" / "java" / "org" / "colgram" / "singbox"
TG_UI = TG_SRC / "TMessagesProj" / "src" / "main" / "java" / "org" / "telegram" / "ui"

if str(SCRIPTS) not in sys.path:
    sys.path.insert(0, str(SCRIPTS))

import bypass_bg_patches  # noqa: E402
import signup_hardening_patches  # noqa: E402


SIGNUP_RELS = (
    "TMessagesProj/src/main/java/org/telegram/ui/LoginActivity.java",
    "TMessagesProj/src/main/java/org/telegram/ui/PaymentFormActivity.java",
    "TMessagesProj/src/main/res/values-ru/strings.xml",
)


def _load_apply_patches():
    spec = importlib.util.spec_from_file_location("apply_patches_cg18", SCRIPTS / "apply-patches.py")
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


class Cg18ContractsTest(unittest.TestCase):
    def test_mirror_parity_across_core_singbox_and_templates(self):
        if not TG_SRC.is_dir():
            self.skipTest("Telegram-Src not present")

        import koliti_split_patches
        koliti_mode_file = TG_SRC / ".colgram-koliti-mode"
        koliti_on = koliti_mode_file.is_file() and koliti_mode_file.read_text(encoding="utf-8").strip().lower() in ("1", "true")
        koliti_only_core = set(koliti_split_patches._KOLITI_CORE_CLASS_FILES)
        for src in sorted(CORE.glob("*.java")):
            if src.name == "ColgramBuildFlags.java":
                continue
            dst = TG_CORE / src.name
            if not koliti_on and not dst.is_file() and src.name in koliti_only_core:
                continue
            self.assertTrue(dst.is_file(), f"Missing core mirror: {dst}")
            self.assertEqual(src.read_bytes(), dst.read_bytes(), f"colgram-core mirror drift: {src.name}")

        for src in sorted(SINGBOX.glob("*.java")):
            dst = TG_SINGBOX / src.name
            self.assertTrue(dst.is_file(), f"Missing singbox mirror: {dst}")
            self.assertEqual(src.read_bytes(), dst.read_bytes(), f"colgram-singbox mirror drift: {src.name}")

        for name in (
            "ColgramBrowserRoutes.java",
            "ColgramLoginPayHelper.java",
            "ColgramSettingsActivity.java",
            "ColgramSubscriptionControls.java",
        ):
            src = TEMPLATES / name
            dst = TG_UI / name
            self.assertTrue(dst.is_file(), f"Missing template mirror: {dst}")
            self.assertEqual(src.read_bytes(), dst.read_bytes(), f"template mirror drift: {name}")

    def test_signup_hardening_2pass_convergence_and_contracts(self):
        if not TG_SRC.is_dir():
            self.skipTest("Telegram-Src not present")
        ap = _load_apply_patches()

        def assert_2pass(tmp_path: Path, label: str) -> None:
            eols_before = {rel: (b"\r\n" in (tmp_path / rel).read_bytes()) for rel in SIGNUP_RELS}
            ap.PATCH_MISSES.clear()
            signup_hardening_patches.apply(str(tmp_path), ap.patch_file, ap._patch_file_eol)
            self.assertEqual([], ap.PATCH_MISSES, f"{label} pass 1 misses: {ap.PATCH_MISSES}")
            snap1 = {rel: (tmp_path / rel).read_bytes() for rel in SIGNUP_RELS}

            ap.PATCH_MISSES.clear()
            signup_hardening_patches.apply(str(tmp_path), ap.patch_file, ap._patch_file_eol)
            self.assertEqual([], ap.PATCH_MISSES, f"{label} pass 2 misses: {ap.PATCH_MISSES}")
            snap2 = {rel: (tmp_path / rel).read_bytes() for rel in SIGNUP_RELS}

            for rel in SIGNUP_RELS:
                self.assertEqual(snap1[rel], snap2[rel], f"{label} pass 2 drifted on {rel}")
                txt = snap2[rel].decode("utf-8")
                has_crlf = "\r\n" in txt
                has_bare_lf = "\n" in txt.replace("\r\n", "")
                self.assertFalse(has_crlf and has_bare_lf, f"{label} mixed EOL on {rel}")
                self.assertEqual(eols_before[rel], has_crlf, f"{label} EOL flipped on {rel}")

            la = snap2[SIGNUP_RELS[0]].decode("utf-8").replace("\r\n", "\n")
            self.assertIn("settings.allow_missed_call = AndroidUtilities.isSimAvailable();", la)
            self.assertIn("settings.allow_app_hash = false;", la)
            self.assertIn("simcardAvailable = false; checkPermissions = false;", la)
            self.assertNotIn("private TLRPC.TL_auth_sentCode nextCodeAuth;", la)
            # In TG 13.4.6, LoginActivity keeps one guarded `if (response instanceof TLRPC.TL_auth_sentCode)`
            # branch alongside `else if (response instanceof TLRPC.TL_auth_sentCodePaymentRequired)`.
            self.assertEqual(
                la.count("(TLRPC.TL_auth_sentCode) response"),
                la.count("if (response instanceof TLRPC.TL_auth_sentCode)"),
            )
            self.assertNotIn("support_email_email", la)
            self.assertEqual(2, la.count("ColgramLoginPayHelper.onGoogleSignInApiException("))

            phone = la.split("public class PhoneView extends", 1)[1].split("private boolean numberFilled;", 1)[0]
            for anchor in (
                "return false; // COLGRAM_PHONE_SYSTEM_IME",
                "EditorInfo.IME_ACTION_DONE",
                "attempt != colgramPhoneAttempt",
                "colgramPhoneRequestId = 0;",
                "30_000",
                "cancelColgramPhoneRequest();",
            ):
                self.assertIn(anchor, phone, f"{label} missing PhoneView anchor {anchor}")
            self.assertNotIn("switchToNextProxy", phone)

            pfa = snap2[SIGNUP_RELS[1]].decode("utf-8").replace("\r\n", "\n")
            self.assertEqual(2, pfa.count("ColgramBrowserRoutes.applyToWebView(webView);"))
            self.assertEqual(2, pfa.count("ColgramBrowserRoutes.allowPaymentThirdPartyCookies(webView);"))

            tree = ET.parse(tmp_path / SIGNUP_RELS[2])
            keys = {el.attrib.get("name") for el in tree.getroot().findall("string")}
            for k in (
                "SMSFeeTitle", "SMSFee1Title", "SMSFee1Text", "SMSFee1TextCountry",
                "SMSFee2Title", "SMSFee2Text", "SMSFee3Title", "SMSFee3Text",
                "SMSFee3TextDays_one", "SMSFee3TextDays_other",
                "SMSFeePurchaseTitle", "SMSFeePurchaseText",
                "SMSFeePurchaseTextDays_one", "SMSFeePurchaseTextDays_other",
                "SMSFeeContact",
            ):
                self.assertIn(k, keys, f"{label} missing RU string {k}")

        with tempfile.TemporaryDirectory() as td1:
            p1 = Path(td1)
            for rel in SIGNUP_RELS:
                dst = p1 / rel
                dst.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(TG_SRC / rel, dst)
            assert_2pass(p1, "CURRENT_TG_SRC")

        with tempfile.TemporaryDirectory() as td2:
            p2 = Path(td2)
            subprocess.run(["git", "init", "-q"], cwd=p2, check=True)
            for rel in SIGNUP_RELS:
                raw = subprocess.check_output(["git", "-C", str(TG_SRC), "show", "HEAD:" + rel])
                dst = p2 / rel
                dst.parent.mkdir(parents=True, exist_ok=True)
                dst.write_bytes(raw)
            import json as _json
            _pinned_ver = _json.loads((ROOT / "config" / "telegram-native.json").read_text(encoding="utf-8"))["telegram_version"]
            patch_txt = (ROOT / f"patches/010-colgram-{_pinned_ver}-consolidated.patch").read_text(encoding="utf-8", errors="ignore")
            parts = []
            for rel in SIGNUP_RELS:
                marker = f"diff --git a/{rel} b/{rel}"
                idx = patch_txt.find(marker)
                self.assertNotEqual(-1, idx, rel)
                nxt = patch_txt.find("\ndiff --git ", idx + 1)
                parts.append(patch_txt[idx : nxt if nxt != -1 else len(patch_txt)])
            subprocess.run(
                ["git", "apply", "--whitespace=nowarn", "-"],
                input=("\n".join(parts) + "\n").encode("utf-8"),
                cwd=p2,
                check=True,
            )
            assert_2pass(p2, "CLEAN_010_CONSOLIDATED")

    def test_application_loader_bypass_bg_2pass_convergence(self):
        if not TG_SRC.is_dir():
            self.skipTest("Telegram-Src not present")
        ap = _load_apply_patches()
        from test_bypass_bg_contracts import TRACK_A_TELEGRAM_RELS

        with tempfile.TemporaryDirectory() as td:
            tmp = Path(td)
            for rel in TRACK_A_TELEGRAM_RELS:
                dst = tmp / rel
                dst.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(TG_SRC / rel, dst)

            ap.PATCH_MISSES.clear()
            bypass_bg_patches.apply(str(tmp), ap.patch_file, ap._patch_file_eol)
            self.assertEqual([], ap.PATCH_MISSES)
            al1 = (tmp / TRACK_A_TELEGRAM_RELS[1]).read_bytes()

            ap.PATCH_MISSES.clear()
            bypass_bg_patches.apply(str(tmp), ap.patch_file, ap._patch_file_eol)
            self.assertEqual([], ap.PATCH_MISSES)
            al2 = (tmp / TRACK_A_TELEGRAM_RELS[1]).read_bytes()
            self.assertEqual(al1, al2)

            al_txt = al2.decode("utf-8").replace("\r\n", "\n")
            caps_fn = al_txt.split("private int colgramCapsMask(", 1)[1].split("return mask;", 1)[0]
            self.assertNotIn("NET_CAPABILITY_NOT_METERED", caps_fn)
            self.assertIn("Build.VERSION.SDK_INT < Build.VERSION_CODES.N", al_txt)


if __name__ == "__main__":
    unittest.main()
