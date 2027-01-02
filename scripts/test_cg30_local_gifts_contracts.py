#!/usr/bin/env python3
"""
CG30 Local Profile Gifts & Collectible NFT Studio contract + 2-pass idempotency test suite.

Verifies:
1. Core store, helper, activity, and patcher contract tokens + hygiene (no forbidden imports,
   no Toast/AlertDialog in Studio UI, pure LF EOLs).
2. 2-pass idempotency (0 misses, 0 Pass-2 rewrites, SHA-256 & mtime invariance, EOL preservation,
   balanced braces) on BOTH:
   - Isolated copies of live Telegram-Src (upgrade from CG28 -> CG30 in-place)
   - Isolated copies of pristine f2908b14 + 010-colgram-12.10.6-consolidated.patch
3. Complete zero-RPC interception across StarGiftSheet, ProfileGiftsView, ProfileGiftsContainer,
   StarsController, and fixed SharedMediaLayout line 1634 Gifts tab visibility gate.
4. Syntax validation of all patched Java targets via scripts/colgram-check.py --syntax.
"""

import hashlib
import os
import pathlib
import shutil
import subprocess
import sys
import tempfile
import unittest

REPO = pathlib.Path(__file__).resolve().parent.parent
SCRIPTS = REPO / "scripts"
CORE = REPO / "colgram-core" / "src" / "main" / "java" / "org" / "colgram" / "core"
TEMPLATES = SCRIPTS / "templates"
TG_SRC = REPO / "Telegram-Src"
import json as _json
_NATIVE_PIN = _json.loads((REPO / "config" / "telegram-native.json").read_text(encoding="utf-8"))
CONSOLIDATED_PATCH = REPO / "patches" / f"010-colgram-{_NATIVE_PIN['telegram_version']}-consolidated.patch"
PINNED_COMMIT = _NATIVE_PIN["telegram_commit"]

if str(SCRIPTS) not in sys.path:
    sys.path.insert(0, str(SCRIPTS))

import cg28_local_profile_patches  # noqa: E402

TARGET_REL_PATHS = [
    "TMessagesProj/src/main/java/org/telegram/ui/Stars/ProfileGiftsView.java",
    "TMessagesProj/src/main/java/org/telegram/ui/Stars/StarsController.java",
    "TMessagesProj/src/main/java/org/telegram/ui/Gifts/ProfileGiftsContainer.java",
    "TMessagesProj/src/main/java/org/telegram/ui/Gifts/SelectGiftsBottomSheet.java",
    "TMessagesProj/src/main/java/org/telegram/ui/Gifts/GiftSheet.java",
    "TMessagesProj/src/main/java/org/telegram/ui/Stars/StarsIntroActivity.java",
    "TMessagesProj/src/main/java/org/telegram/ui/Stars/StarGiftSheet.java",
    "TMessagesProj/src/main/java/org/telegram/ui/ProfileActivity.java",
    "TMessagesProj/src/main/java/org/telegram/ui/Components/SharedMediaLayout.java",
    "TMessagesProj/src/main/java/org/telegram/messenger/UserObject.java",
    "TMessagesProj/src/main/java/org/telegram/messenger/DialogObject.java",
    "TMessagesProj/src/main/java/org/telegram/messenger/MessagesController.java",
    "TMessagesProj/src/main/java/org/telegram/ui/DialogsActivity.java",
    "TMessagesProj/src/main/java/org/telegram/ui/Cells/DialogCell.java",
    "TMessagesProj/src/main/java/org/telegram/ui/Components/ChatAvatarContainer.java",
    "TMessagesProj/src/main/java/org/telegram/ui/SelectAnimatedEmojiDialog.java",
]


def _read(path: pathlib.Path) -> str:
    return path.read_text(encoding="utf-8", errors="ignore").replace("\r\n", "\n")


def _sha256(path: pathlib.Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def _make_recording_eol_patcher(misses: list, writes: list):
    def _patch_file_eol(filepath, target, replacement, description=""):
        label = description or os.path.basename(filepath)
        if not os.path.exists(filepath):
            misses.append(label)
            return False
        with open(filepath, "r", encoding="utf-8", errors="ignore", newline="") as f:
            raw = f.read()
        file_eol = "\r\n" if "\r\n" in raw else "\n"
        content = raw.replace("\r\n", "\n")
        target_norm = target.replace("\r\n", "\n")
        repl_norm = replacement.replace("\r\n", "\n")
        if repl_norm and repl_norm in content:
            return True
        if target_norm in content:
            new_content = content.replace(target_norm, repl_norm, 1)
            with open(filepath, "w", encoding="utf-8", newline="") as f:
                f.write(new_content.replace("\n", file_eol))
            writes.append(label)
            return True
        misses.append(label)
        return False

    return _patch_file_eol


def _check_balanced_braces(path: pathlib.Path) -> tuple[int, int]:
    """Quick Java-aware brace balance check (ignores strings, chars, line/block comments)."""
    s = path.read_text(encoding="utf-8", errors="ignore")
    depth = 0
    paren = 0
    i = 0
    n = len(s)
    while i < n:
        c = s[i]
        if c == "/" and i + 1 < n and s[i + 1] == "/":
            nl = s.find("\n", i + 2)
            i = n if nl < 0 else nl + 1
        elif c == "/" and i + 1 < n and s[i + 1] == "*":
            end = s.find("*/", i + 2)
            i = n if end < 0 else end + 2
        elif c == '"' or c == "'":
            q = c
            i += 1
            while i < n:
                if s[i] == "\\":
                    i += 2
                elif s[i] == q:
                    i += 1
                    break
                else:
                    i += 1
        else:
            if c == "{":
                depth += 1
            elif c == "}":
                depth -= 1
            elif c == "(":
                paren += 1
            elif c == ")":
                paren -= 1
            i += 1
    return depth, paren


class Cg30LocalGiftsContractsTest(unittest.TestCase):

    def test_01_store_helper_activity_and_patcher_contracts(self):
        lps = _read(CORE / "ColgramLocalProfileStore.java")
        for sym in (
            'PREFS_NAME = "colgram_local_profile"',
            "getCosmeticsReadOnly(int account)",
            "getGiftByIdReadOnly(int account, long localId)",
            "getWornThemeGiftReadOnly(int account)",
            "setWearAsTheme(int account, long localId, boolean wear)",
            "toggleWearAsTheme(int account, long localId)",
            "toggleHidden(int account, long localId)",
            "duplicateGift(int account, long localId)",
            "clearGifts(int account)",
            "COLLECTIBLE_SHOWCASE_PRESETS",
            "public long starsCost",
            "public int backdropRarityPermille",
            "public int patternRarityPermille",
            "public boolean wearAsTheme",
            "public boolean hiddenOnProfile",
            "exportAccountJson(",
            "importAccountJson(",
        ):
            self.assertIn(sym, lps, f"Missing symbol in ColgramLocalProfileStore: {sym}")
        self.assertNotIn("import org.telegram.", lps)
        self.assertNotIn("import org.json.", lps)
        self.assertNotIn("java.util.Base64", lps)

        lph = _read(TEMPLATES / "ColgramLocalProfileHelper.java")
        for sym in (
            "isLocalGift(",
            "isLocalSlug(",
            "colgram_local_",
            'LOCAL_PREVIEW_SLUG = LOCAL_SLUG_PREFIX + "0"',
            "isLocalDraftPreview(",
            "buildDraftPreviewStarGift(",
            "recycleOfflineDrawable(",
            "recycleOfflineDrawableFromBackupImageView(",
            "Math.max(0L, localId)",
            "long safe = localId > 0L ? localId : 0L;",
            "mergeIntoGiftsList(",
            "getCosmeticsReadOnly(",
            "isLocalGiftWorn(",
            "toggleLocalGiftWear(",
            "toggleLocalGiftHidden(",
            "getLocalGiftBackdropColor(",
            "getLocalGiftVisualKey(",
            "getLocalGiftSenderUserId(",
            "findInstalledStickerOrEmojiDoc(",
            "buildRarity(String kind, int permille)",
        ):
            self.assertIn(sym, lph, f"Missing symbol in ColgramLocalProfileHelper: {sym}")

        lpa = _read(TEMPLATES / "ColgramLocalProfileActivity.java")
        for sym in (
            "class ColgramLocalProfileActivity extends BaseFragment",
            "Локально · видите только вы",
            "Каталог подарков Telegram (Живой)",
            "Коллекционные NFT-подарки (Конструктор)",
            "Любой стикер / премиум-эмодзи как подарок",
            "showLiveTelegramCatalogSheet(",
            "collectInstalledStickerAndEmojiPacks(",
            "showGiftItemActionsSheet(",
            "buildDraftPreviewStarGift(currentAccount, draft)",
            "bindOfflineGiftDrawable(",
            "recycleOfflineDrawablesInTree(",
            "if (spec.isUnique) {",
            "Оформить шапку",
            "clearGifts(",
        ):
            self.assertIn(sym, lpa, f"Missing symbol in ColgramLocalProfileActivity: {sym}")
        self.assertNotIn("Toast.makeText", lpa)
        self.assertNotIn("AlertDialog.Builder", lpa)
        self.assertNotIn("thumbImage.setImageDrawable(ColgramLocalProfileHelper.createOfflineGiftDrawable", lpa)

        lpp = _read(SCRIPTS / "cg28_local_profile_patches.py")
        for sym in (
            "colgramOfflineDrawable",
            "setColgramAllowNonPremium",
            "isLocalGift",
            "isLocalDraftPreview",
            "colgramVisualKey",
            "toggleLocalGiftWear",
            "isLocalGiftWorn",
            "toggleLocalGiftHidden",
            "colgram-local-toggle-show-enabled",
            "colgramFilteredAdd",
            "colgramFilteredRemove",
            "colgramLocalPinned",
            "SelectGiftsBottomSheet.java",
            "g.colgramOfflineDrawable.setCallback(null);",
            "g.colgramOfflineDrawable.recycle(false);",
        ):
            self.assertIn(sym, lpp, f"Missing symbol in cg28_local_profile_patches.py: {sym}")

        # Pure uniform EOL check on all 6 exclusive files
        for p in (
            CORE / "ColgramLocalProfileStore.java",
            TEMPLATES / "ColgramLocalProfileHelper.java",
            TEMPLATES / "ColgramLocalProfileActivity.java",
            SCRIPTS / "cg28_local_profile_patches.py",
            SCRIPTS / "test_cg30_local_gifts_contracts.py",
            REPO / "tests" / "java" / "org" / "colgram" / "core" / "ColgramCg30LocalGiftsTest.java",
        ):
            raw = p.read_bytes()
            crlf = raw.count(b"\r\n")
            lf_only = raw.count(b"\n") - crlf
            self.assertEqual(crlf, 0, f"Unexpected CRLF in {p.name}: crlf={crlf} lf_only={lf_only}")
            self.assertGreater(lf_only, 0, f"Empty file: {p.name}")

    def _run_two_pass_verification(self, work_root: pathlib.Path, mode_name: str, check_syntax: bool = True):
        # Record original EOL style of every target file
        orig_eols = {}
        for rel in TARGET_REL_PATHS:
            p = work_root / rel
            self.assertTrue(p.is_file(), f"[{mode_name}] missing target {rel}")
            raw = p.read_bytes()
            orig_eols[rel] = b"\r\n" in raw

        # Pass 1
        misses1, writes1 = [], []
        patcher1 = _make_recording_eol_patcher(misses1, writes1)
        cg28_local_profile_patches.apply(str(work_root), patcher1, patcher1)
        self.assertEqual(misses1, [], f"[{mode_name}] Pass 1 unexpected misses: {misses1}")

        # Snapshot SHA-256 & mtime after Pass 1
        hashes1 = {rel: _sha256(work_root / rel) for rel in TARGET_REL_PATHS}
        mtimes1 = {rel: (work_root / rel).stat().st_mtime_ns for rel in TARGET_REL_PATHS}

        # Pass 2 (must be strictly 0 misses, 0 rewrites, identical SHA-256 & mtime)
        misses2, writes2 = [], []
        patcher2 = _make_recording_eol_patcher(misses2, writes2)
        cg28_local_profile_patches.apply(str(work_root), patcher2, patcher2)
        self.assertEqual(misses2, [], f"[{mode_name}] Pass 2 unexpected misses: {misses2}")
        self.assertEqual(writes2, [], f"[{mode_name}] Pass 2 rewrote files: {writes2}")

        for rel in TARGET_REL_PATHS:
            p = work_root / rel
            self.assertEqual(_sha256(p), hashes1[rel], f"[{mode_name}] Pass 2 hash changed for {rel}")
            self.assertEqual(p.stat().st_mtime_ns, mtimes1[rel], f"[{mode_name}] Pass 2 mtime changed for {rel}")
            raw = p.read_bytes()
            crlf = raw.count(b"\r\n")
            lf_only = raw.count(b"\n") - crlf
            if orig_eols[rel]:
                self.assertGreater(crlf, 0, f"[{mode_name}] CRLF lost on {rel}")
                self.assertEqual(lf_only, 0, f"[{mode_name}] mixed EOL on {rel}")
            else:
                self.assertEqual(crlf, 0, f"[{mode_name}] unexpected CRLF introduced on {rel}")
            brace_d, paren_d = _check_balanced_braces(p)
            self.assertEqual(brace_d, 0, f"[{mode_name}] unbalanced braces ({brace_d}) in {rel}")
            self.assertEqual(paren_d, 0, f"[{mode_name}] unbalanced parens ({paren_d}) in {rel}")

        # Verify critical CG30 behavioral tokens in patched targets
        pgv = _read(work_root / "TMessagesProj/src/main/java/org/telegram/ui/Stars/ProfileGiftsView.java")
        for tok in (
            "public final String colgramVisualKey;",
            "public Gift(TL_stars.StarGift gift, int bgColor)",
            "getLocalGiftBackdropColor(currentAccount, savedGift.gift)",
            "if (oldGifts.get(j).equals(g)) {",
            "if (gifts.get(j).equals(g)) {",
            "g.colgramOfflineDrawable.setCallback(null);",
            "g.colgramOfflineDrawable.recycle(false);",
            "openLocalGiftSheetBySlug(getContext(), currentAccount, dialogId, gift.slug",
        ):
            self.assertIn(tok, pgv, f"[{mode_name}] ProfileGiftsView missing {tok}")

        sc = _read(work_root / "TMessagesProj/src/main/java/org/telegram/ui/Stars/StarsController.java")
        for tok in (
            "final ArrayList<TL_stars.SavedStarGift> colgramLocalPinned = new ArrayList<>();",
            "colgramFilteredAdd",
            "colgramFilteredRemove",
        ):
            self.assertIn(tok, sc, f"[{mode_name}] StarsController missing {tok}")

        sgbs = _read(work_root / "TMessagesProj/src/main/java/org/telegram/ui/Gifts/SelectGiftsBottomSheet.java")
        for tok in (
            "if (org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(g))\n                    continue;",
            "if (org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(g)) return;",
            "if (!selectedGifts.isEmpty()) {\n                whenSelected.run(selectedGifts);",
        ):
            self.assertIn(tok, sgbs, f"[{mode_name}] SelectGiftsBottomSheet missing {tok}")

        gs = _read(work_root / "TMessagesProj/src/main/java/org/telegram/ui/Gifts/GiftSheet.java")
        self.assertIn(
            "org.telegram.ui.ColgramLocalProfileHelper.recycleOfflineDrawableFromBackupImageView(imageView);",
            gs,
            f"[{mode_name}] GiftSheet missing offline RLottie recycle on rebind",
        )

        sml = _read(work_root / "TMessagesProj/src/main/java/org/telegram/ui/Components/SharedMediaLayout.java")
        self.assertIn(
            "} else if (userInfo != null && userInfo.stargifts_count > 0 || chatInfo != null && chatInfo.stargifts_count > 0 || org.telegram.ui.ColgramLocalProfileHelper.hasLocalGifts",
            sml,
            f"[{mode_name}] SharedMediaLayout line 1634 default Gifts tab gate NOT patched!",
        )

        sgs = _read(work_root / "TMessagesProj/src/main/java/org/telegram/ui/Stars/StarGiftSheet.java")
        for tok in (
            "toggleLocalGiftWear(currentAccount, gift)",
            "isLocalGiftWorn(currentAccount, gift)",
            "toggleLocalGiftHidden(currentAccount, savedStarGift)",
            "getLocalGiftSenderUserId(currentAccount, savedStarGift)",
            "colgram-local-toggle-show-enabled",
            "if (localId <= 0L) {\n                getBulletinFactory().createSimpleBulletin(R.raw.chats_infotip, org.telegram.ui.ColgramLocalProfileHelper.LOCAL_PREVIEW_TAG).show();\n                return;\n            }",
            "if (org.telegram.ui.ColgramLocalProfileHelper.isLocalDraftPreview(gift)) {\n                return;\n            }",
            "if (org.telegram.ui.ColgramLocalProfileHelper.isLocalDraftPreview(savedStarGift)) {\n                return;\n            }",
            "} else if (org.telegram.ui.ColgramLocalProfileHelper.isLocalDraftPreview(savedStarGift)) {\n            afterTableTextView.setVisibility(View.GONE);",
            "Подарок существует только на вашем устройстве",
            "Продажа на маркете недоступна для локального подарка",
            "Передача недоступна — подарок виден только вам",
            "Конвертация в звёзды недоступна для локального подарка",
            "showHint(LocaleController.formatString(R.string.Gift2RarityHint",
            "if (gift == null || gift.crafted || org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(gift)) return false;",
            "topView.setInWallet(!colgramIsLocal && withActions && walletCollectible == null && sitsInBuiltInWallet(gift));",
            "topView.setGift(gift, withActions && !colgramIsDraftPreview && isMineWithActions(currentAccount, owner_id), withActions && !colgramIsLocal && isMineWithActions(currentAccount, host_id), !colgramIsDraftPreview && isWorn(currentAccount, getUniqueGift()), !colgramIsLocal && getLink() != null, rolling);",
        ):
            self.assertIn(tok, sgs, f"[{mode_name}] StarGiftSheet missing {tok}")

        pgc = _read(work_root / "TMessagesProj/src/main/java/org/telegram/ui/Gifts/ProfileGiftsContainer.java")
        self.assertIn("toggleLocalGiftWear(currentAccount, savedStarGift.gift)", pgc)
        self.assertIn("toggleLocalGiftHidden(currentAccount, savedStarGift)", pgc)
        self.assertIn("duplicateGift(currentAccount, localId)", pgc)
        self.assertIn("if (g.pinned_to_top && !org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(g))", pgc)
        self.assertIn("!org.telegram.ui.ColgramLocalProfileHelper.isLocalGift(pinned.get(i)) && pinned.get(i).gift.id == selectedGift", pgc)
        self.assertIn("if (localId <= 0L) {\n                        return true;\n                    }", pgc)

        pa = _read(work_root / "TMessagesProj/src/main/java/org/telegram/ui/ProfileActivity.java")
        self.assertIn("sharedMediaLayout.updateTabs(true);\n                    updateSelectedMediaTabText();", pa)

        if check_syntax:
            patched_paths = [str(work_root / rel) for rel in TARGET_REL_PATHS]
            res = subprocess.run(
                [sys.executable, "-B", str(SCRIPTS / "colgram-check.py"), "--syntax", *patched_paths],
                cwd=str(REPO),
                capture_output=True,
                text=True,
            )
            self.assertEqual(
                res.returncode,
                0,
                f"[{mode_name}] colgram-check --syntax failed:\nSTDOUT:\n{res.stdout}\nSTDERR:\n{res.stderr}",
            )

    def test_02_live_telegram_src_upgrade_and_two_pass_idempotency(self):
        if not (TG_SRC / "TMessagesProj").is_dir():
            self.skipTest("Telegram-Src not present")
        with tempfile.TemporaryDirectory(prefix="cg30_gifts_live_") as tmp:
            root = pathlib.Path(tmp)
            for rel in TARGET_REL_PATHS:
                src = TG_SRC / rel
                dst = root / rel
                dst.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(src, dst)
            self._run_two_pass_verification(root, "live_telegram_src", check_syntax=True)

    def test_03_pristine_f2908b14_plus_010_and_two_pass_idempotency(self):
        if not (TG_SRC / ".git").exists() or not CONSOLIDATED_PATCH.is_file():
            self.skipTest("Telegram-Src git repo or 010 consolidated patch not present")
        with tempfile.TemporaryDirectory(prefix="cg30_gifts_pristine_") as tmp:
            root = pathlib.Path(tmp)
            subprocess.run(["git", "init", "-q"], cwd=str(root), check=True)
            for rel in TARGET_REL_PATHS:
                res = subprocess.run(
                    ["git", "-C", str(TG_SRC), "show", f"{PINNED_COMMIT}:{rel}"],
                    capture_output=True,
                )
                self.assertEqual(res.returncode, 0, f"git show f2908b14:{rel} failed")
                dst = root / rel
                dst.parent.mkdir(parents=True, exist_ok=True)
                dst.write_bytes(res.stdout)

            # Apply 010-colgram-12.10.6-consolidated.patch scoped to our 15 pristine targets
            cmd = ["git", "apply", "--ignore-whitespace"]
            for rel in TARGET_REL_PATHS:
                cmd.append(f"--include={rel}")
            cmd.append(str(CONSOLIDATED_PATCH))
            ap_res = subprocess.run(cmd, cwd=str(root), capture_output=True, text=True)
            self.assertEqual(ap_res.returncode, 0, f"git apply 010 failed: {ap_res.stderr}")

            # SelectAnimatedEmojiDialog receives ui_premium saved-tags patch before cg28 in apply-patches.py
            se = root / "TMessagesProj/src/main/java/org/telegram/ui/SelectAnimatedEmojiDialog.java"
            se_raw = se.read_bytes()
            se_txt = se_raw.decode("utf-8", errors="ignore").replace("\r\n", "\n")
            if "protected boolean allowEmojisForNonPremium()" not in se_txt:
                live_se = (TG_SRC / "TMessagesProj/src/main/java/org/telegram/ui/SelectAnimatedEmojiDialog.java").read_bytes()
                live_eol = b"\r\n" if b"\r\n" in live_se else b"\n"
                live_txt = live_se.decode("utf-8", errors="ignore").replace("\r\n", "\n")
                live_txt = live_txt.replace(
                    "    public boolean colgramAllowNonPremium;\n"
                    "    public SelectAnimatedEmojiDialog setColgramAllowNonPremium(boolean allow) {\n"
                    "        this.colgramAllowNonPremium = allow;\n"
                    "        return this;\n"
                    "    }\n",
                    "",
                )
                live_txt = live_txt.replace(
                    "return colgramAllowNonPremium || (type == TYPE_TAGS && org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled());",
                    "return type == TYPE_TAGS && org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled();",
                )
                live_txt = live_txt.replace(
                    "boolean colgramTagsFree = colgramAllowNonPremium || (type == TYPE_TAGS && org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled());",
                    "boolean colgramTagsFree = type == TYPE_TAGS && org.colgram.core.ColgramPremiumConfig.isSavedTagsEnabled();",
                )
                se.write_bytes(live_txt.replace("\n", live_eol.decode()).encode("utf-8"))

            self._run_two_pass_verification(root, "pristine_f2908b14_plus_010", check_syntax=True)


if __name__ == "__main__":
    unittest.main()
