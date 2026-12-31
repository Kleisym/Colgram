#!/usr/bin/env python3
"""Contract, 2-pass idempotency, EOL, symbol, and syntax tests for CG36 Polish B:
Send Telegram Premium Stickers for FREE in real Colgram chats.
"""

import hashlib
import pathlib
import shutil
import subprocess
import sys
import tempfile
import unittest

SCRIPTS = pathlib.Path(__file__).resolve().parent
REPO = SCRIPTS.parent
TG_SRC = REPO / "Telegram-Src"
CORE_FILE = REPO / "colgram-core" / "src" / "main" / "java" / "org" / "colgram" / "core" / "ColgramFreePremiumStickers.java"
PATCHER_FILE = SCRIPTS / "cg36_free_premium_stickers_patches.py"
CHAIN_FILE = SCRIPTS / "cg35_ui_theme_patches.py"
JVM_TEST_FILE = REPO / "tests" / "java" / "org" / "colgram" / "core" / "ColgramCg36FreePremStickersTest.java"
SELF_FILE = pathlib.Path(__file__).resolve()

if str(SCRIPTS) not in sys.path:
    sys.path.insert(0, str(SCRIPTS))

import cg36_free_premium_stickers_patches  # noqa: E402


TARGET_REL_FILES = (
    "TMessagesProj/src/main/java/org/telegram/ui/Components/EmojiView.java",
    "TMessagesProj/src/main/java/org/telegram/ui/ContentPreviewViewer.java",
    "TMessagesProj/src/main/java/org/telegram/ui/Components/StickersAlert.java",
    "TMessagesProj/src/main/java/org/telegram/ui/Cells/StickerEmojiCell.java",
    "TMessagesProj/src/main/java/org/telegram/ui/Cells/StickerCell.java",
    "TMessagesProj/src/main/java/org/telegram/ui/Adapters/MentionsAdapter.java",
    "TMessagesProj/src/main/java/org/telegram/messenger/SendMessagesHelper.java",
)


def _sha256(path: pathlib.Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


class Cg36FreePremStickersContractsTest(unittest.TestCase):

    def test_01_owned_files_pure_lf_and_core_boundary(self):
        for p in (CORE_FILE, PATCHER_FILE, CHAIN_FILE, JVM_TEST_FILE, SELF_FILE):
            self.assertTrue(p.is_file(), f"Missing owned file: {p}")
            raw = p.read_bytes()
            self.assertNotIn(b"\r\n", raw, f"Expected pure LF (found CRLF) in {p.name}")
            self.assertIn(b"\n", raw, f"Expected non-empty LF file: {p.name}")

        core_src = CORE_FILE.read_text(encoding="utf-8")
        self.assertNotIn("org.telegram.", core_src, "colgram-core class must have zero org.telegram.* imports/refs")
        self.assertIn("private static volatile boolean enabled = true;", core_src)
        self.assertIn("public static boolean isEnabled(Context ctx)", core_src)
        self.assertIn("public static boolean shouldInterceptSend(", core_src)
        self.assertIn("public static int classifyStickerFormat(", core_src)

        chain_src = CHAIN_FILE.read_text(encoding="utf-8")
        self.assertIn("from cg36_free_premium_stickers_patches import apply as apply_cg36_free_premium_stickers_patches", chain_src)
        self.assertIn("apply_cg36_free_premium_stickers_patches(repo_path, eol_patch_fn=eol_patch_fn)", chain_src)

    def test_02_two_pass_idempotency_eol_and_javac_syntax_on_temp_copies(self):
        for rel in TARGET_REL_FILES:
            if not (TG_SRC / rel).is_file():
                self.skipTest(f"Missing Telegram-Src target: {rel}")

        with tempfile.TemporaryDirectory(prefix="cg36_free_prem_stickers_") as td:
            tmp_root = pathlib.Path(td)
            copied = []
            orig_eols = {}
            for rel in TARGET_REL_FILES:
                src = TG_SRC / rel
                dst = tmp_root / rel
                dst.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(src, dst)
                copied.append(dst)
                raw = src.read_bytes()
                orig_eols[rel] = (b"\r\n" in raw)

            smh_before = (
                tmp_root / "TMessagesProj/src/main/java/org/telegram/messenger/SendMessagesHelper.java"
            ).read_text(encoding="utf-8", errors="ignore")
            already_applied = (
                "COLGRAM_CG36_FREE_PREM_SEND_STICKER = 1" in smh_before
                and "COLGRAM_CG36_FREE_PREM_STICKER_PIPELINE_V2 = 1" in smh_before
                and "COLGRAM_CG36_FREE_PREM_STICKER_PIPELINE_V3 = 1" in smh_before
                and "COLGRAM_CG36_FREE_PREM_STICKER_PIPELINE_V4 = 1" in smh_before
            )

            # Pass 1: must apply cleanly (or no-op if Telegram-Src was already patched)
            changed_1 = cg36_free_premium_stickers_patches.apply(str(tmp_root))
            if already_applied:
                self.assertFalse(changed_1, "Pass 1 must be a no-op when markers already exist")
            else:
                self.assertTrue(changed_1, "Pass 1 must return True on unpatched temp copies")

            # Verify every single expected marker & pipeline contract
            emoji_src = (tmp_root / TARGET_REL_FILES[0]).read_text(encoding="utf-8", errors="ignore")
            self.assertIn("COLGRAM_CG36_FREE_PREM_STICKER_TAP = 1", emoji_src)
            self.assertIn("COLGRAM_CG36_FREE_PREM_STICKER_RECENTS = 1", emoji_src)
            self.assertIn("ColgramFreePremiumStickers.isEnabled(getContext())", emoji_src)

            cpv_src = (tmp_root / TARGET_REL_FILES[1]).read_text(encoding="utf-8", errors="ignore")
            self.assertIn("COLGRAM_CG36_FREE_PREM_PREVIEW_UNLOCK = 1", cpv_src)
            self.assertIn("ColgramFreePremiumStickers.isEnabled(", cpv_src)

            alert_src = (tmp_root / TARGET_REL_FILES[2]).read_text(encoding="utf-8", errors="ignore")
            self.assertIn("COLGRAM_CG36_FREE_PREM_STICKERS_ALERT_DELEGATE = 1", alert_src)
            self.assertIn("ContentPreviewViewer.getInstance().setDelegate(previewDelegate);", alert_src)

            ecell_src = (tmp_root / TARGET_REL_FILES[3]).read_text(encoding="utf-8", errors="ignore")
            self.assertIn("COLGRAM_CG36_FREE_PREM_CELL_UNLOCK = 1", ecell_src)
            self.assertIn("premiumIconView.setLocked(!colgramPremUnlocked);", ecell_src)

            scell_src = (tmp_root / TARGET_REL_FILES[4]).read_text(encoding="utf-8", errors="ignore")
            self.assertIn("COLGRAM_CG36_FREE_PREM_SUGGEST_CELL = 1", scell_src)
            self.assertIn("premiumIconView.setLocked(!colgramPremUnlocked);", scell_src)

            mentions_src = (tmp_root / TARGET_REL_FILES[5]).read_text(encoding="utf-8", errors="ignore")
            self.assertIn("COLGRAM_CG36_FREE_PREM_MENTIONS_SINGLE = 1", mentions_src)
            self.assertIn("COLGRAM_CG36_FREE_PREM_MENTIONS_BATCH = 1", mentions_src)

            smh_src = (tmp_root / TARGET_REL_FILES[6]).read_text(encoding="utf-8", errors="ignore")
            for required in (
                "COLGRAM_CG36_FREE_PREM_STICKER_PIPELINE = 1",
                "COLGRAM_CG36_FREE_PREM_STICKER_PIPELINE_V2 = 1",
                "COLGRAM_CG36_FREE_PREM_STICKER_PIPELINE_V3 = 1",
                "COLGRAM_CG36_FREE_PREM_STICKER_PIPELINE_V4 = 1",
                "COLGRAM_CG36_FREE_PREM_SEND_STICKER = 1",
                "COLGRAM_CG36_FREE_PREM_SEND_PARAMS_GUARD = 1",
                "ColgramFreePremiumStickers.shouldInterceptSend(",
                "ColgramFreePremiumStickers.shouldCacheUploadedFreeSticker(",
                "ColgramFreePremiumStickers.buildUploadStagingFileName(",
                "ColgramFreePremiumStickers.hasValidWebmHeader(",
                "colgramInFlightFreeStickers",
                "instanceof TLRPC.TL_document",
                "WebmEncoder.colgramEncodeLottieToWebm(",
                "WebmEncoder.colgramReencodeWebmToStickerBudget(",
                "TLRPC.TL_messages_uploadMedia",
                "TLRPC.TL_inputPeerSelf",
                "TLRPC.TL_inputMediaUploadedDocument",
                "colgramUploadedFreeStickers",
                "TLRPC.TL_inputStickerSetEmpty()",
                "TLRPC.TL_documentAttributeSticker",
                "TLRPC.TL_documentAttributeAnimated",
                "TLRPC.TL_documentAttributeImageSize",
                "TLRPC.TL_documentAttributeVideo",
                "RLottieNative.createFromFile(",
                "RLottieNative.createFromRawJson(",
                "ImageLoader.decompressGzip(",
                "FileLoader.getDirectory(FileLoader.MEDIA_DIR_CACHE)",
                "FileLoader.getInstance(currentAccount)",
                "NotificationCenter.fileLoaded",
                "NotificationCenter.fileLoadFailed",
                "NotificationCenter.fileUploaded",
                "NotificationCenter.fileUploadFailed",
                "freeParams.replyToStoryItem = storyItem;",
                "freeParams.replyQuote = quote;",
                "freeParams.effect_id = effectId;",
                "freeDoc.id = 0;",
                "freeDoc.access_hash = 0;",
            ):
                self.assertIn(required, smh_src, f"SendMessagesHelper.java missing {required}")

            # Verify EOL preservation on every patched target
            for rel in TARGET_REL_FILES:
                raw = (tmp_root / rel).read_bytes()
                has_crlf = b"\r\n" in raw
                has_bare_lf = raw.replace(b"\r\n", b"").count(b"\n") > 0
                if orig_eols[rel]:
                    self.assertTrue(has_crlf and not has_bare_lf, f"Mixed/broken CRLF in {rel}")
                else:
                    self.assertFalse(has_crlf, f"Unexpected CRLF introduced in LF file {rel}")

            hashes_after_p1 = {rel: _sha256(tmp_root / rel) for rel in TARGET_REL_FILES}

            # Pass 2: strictly idempotent (returns False, zero byte drift)
            changed_2 = cg36_free_premium_stickers_patches.apply(str(tmp_root))
            self.assertFalse(changed_2, "Pass 2 must be strictly idempotent (return False)")
            for rel in TARGET_REL_FILES:
                self.assertEqual(hashes_after_p1[rel], _sha256(tmp_root / rel), f"Byte drift on Pass 2 in {rel}")

            # Real javac syntax gate on all 7 patched temp files
            cmd = [sys.executable, "-B", str(SCRIPTS / "colgram-check.py"), "--syntax", *[str(p) for p in copied]]
            res = subprocess.run(cmd, cwd=str(REPO), capture_output=True, text=True, encoding="utf-8", errors="replace")
            self.assertEqual(
                0,
                res.returncode,
                f"colgram-check.py --syntax failed on patched temp copies:\n{res.stdout}\n{res.stderr}",
            )

    def test_03_telegram_src_referenced_symbols_verified(self):
        symbol_checks = [
            ("TMessagesProj/src/main/java/org/telegram/messenger/MessageObject.java", [
                "public static boolean isPremiumSticker(TLRPC.Document document)",
                "public static String findAnimatedEmojiEmoticon(TLRPC.Document document, String fallback)",
                "public static boolean isGifDocument(TLRPC.Document document)",
            ]),
            ("TMessagesProj/src/main/java/org/telegram/ui/Components/RLottieNative.java", [
                "public static RLottieNative createFromFile(String path)",
                "public static RLottieNative createFromRawJson(String json)",
                "public int getFrame(int frame, Bitmap bitmap, boolean clear)",
                "public int getFrameCount()",
                "public void recycle()",
            ]),
            ("TMessagesProj/src/main/java/org/telegram/messenger/FileLoader.java", [
                "public static final int PRIORITY_HIGH = 3;",
                "public static final int MEDIA_DIR_CACHE = 4;",
                "public static File getDirectory(int type)",
                "public File getPathToAttach(TLObject attach, boolean forceCache)",
                "public void loadFile(ImageLocation imageLocation, Object parentObject, String ext, int priority, int cacheType)",
                "public static String getAttachFileName(TLObject attach)",
            ]),
            ("TMessagesProj/src/main/java/org/telegram/messenger/ImageLoader.java", [
                "public static String decompressGzip(File file)",
                "public static TLRPC.PhotoSize scaleAndSaveImage(TLRPC.PhotoSize photoSize, Bitmap bitmap, Bitmap.CompressFormat compressFormat",
            ]),
            ("TMessagesProj/src/main/java/org/telegram/ui/ContentPreviewViewer.java", [
                "public void setDelegate(ContentPreviewViewerDelegate contentPreviewViewerDelegate)",
            ]),
            ("TMessagesProj/src/main/java/org/telegram/tgnet/TLRPC.java", [
                "public static class TL_documentAttributeVideo extends DocumentAttribute",
                "public double duration;",
                "public boolean nosound;",
                "public boolean supports_streaming;",
                "public static class TL_documentAttributeSticker extends DocumentAttribute",
                "public static class TL_inputStickerSetEmpty extends InputStickerSet",
            ]),
        ]
        for rel, snippets in symbol_checks:
            p = TG_SRC / rel
            if not p.is_file():
                self.skipTest(f"Missing Telegram-Src file: {rel}")
            text = p.read_text(encoding="utf-8", errors="ignore")
            for snip in snippets:
                self.assertIn(snip, text, f"Unverified Telegram-Src symbol in {rel}: {snip}")


if __name__ == "__main__":
    unittest.main()
