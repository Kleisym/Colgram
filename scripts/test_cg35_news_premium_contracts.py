#!/usr/bin/env python3
"""
CG35 Track 2 — 1-to-1 Telegram Premium "Новости" (ColgramNewsFeedActivity) &
ColgramNewsConfig contract + real compiled JVM unit tests.
"""
from __future__ import annotations

import os
import pathlib
import re
import shutil
import subprocess
import sys
import tempfile
import unittest

REPO_ROOT = pathlib.Path(__file__).resolve().parent.parent
SCRIPTS_DIR = REPO_ROOT / "scripts"
NEWS_FILE = SCRIPTS_DIR / "templates" / "ColgramNewsFeedActivity.java"
CONFIG_FILE = REPO_ROOT / "colgram-core" / "src" / "main" / "java" / "org" / "colgram" / "core" / "ColgramNewsConfig.java"
TG_SRC = REPO_ROOT / "Telegram-Src"


def _extract_method(src: str, signature_prefix: str) -> str:
    idx = src.index(signature_prefix)
    brace = src.index("{", idx)
    depth = 0
    for pos in range(brace, len(src)):
        ch = src[pos]
        if ch == "{":
            depth += 1
        elif ch == "}":
            depth -= 1
            if depth == 0:
                return src[idx : pos + 1]
    raise AssertionError(f"Unclosed brace for {signature_prefix}")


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
        for api in ("android-35", "android-34", "android-33"):
            jar = os.path.join(base, "platforms", api, "android.jar")
            if os.path.isfile(jar):
                return jar
    return None


class TestCg35NewsPremiumContracts(unittest.TestCase):
    def test_01_eol_module_boundary_and_syntax(self):
        self.assertTrue(NEWS_FILE.is_file(), f"missing {NEWS_FILE}")
        self.assertTrue(CONFIG_FILE.is_file(), f"missing {CONFIG_FILE}")

        news_raw = NEWS_FILE.read_bytes()
        news_crlf = news_raw.count(b"\r\n")
        news_lf_only = news_raw.count(b"\n") - news_crlf
        self.assertTrue(news_crlf == 0 or news_lf_only == 0, "Mixed EOL in ColgramNewsFeedActivity.java")
        if os.name == "nt":
            self.assertGreater(news_crlf, 0, "ColgramNewsFeedActivity.java must be pure CRLF on Windows")
            self.assertEqual(0, news_lf_only, "ColgramNewsFeedActivity.java must not contain bare LF")

        cfg_raw = CONFIG_FILE.read_bytes()
        self.assertEqual(0, cfg_raw.count(b"\r\n"), "ColgramNewsConfig.java must be pure LF")
        cfg_src = cfg_raw.decode("utf-8")
        self.assertNotIn("import org.telegram.", cfg_src, "colgram-core class must not import org.telegram.*")

        check_script = SCRIPTS_DIR / "colgram-check.py"
        if check_script.is_file():
            proc = subprocess.run(
                [sys.executable, "-B", str(check_script), "--syntax", str(CONFIG_FILE), str(NEWS_FILE)],
                cwd=str(REPO_ROOT),
                capture_output=True,
                text=True,
            )
            self.assertEqual(proc.returncode, 0, f"syntax check failed:\n{proc.stdout}\n{proc.stderr}")

    def test_02_telegram_premium_1to1_ui_structure_and_zero_bind_alloc(self):
        src = NEWS_FILE.read_text(encoding="utf-8")
        for sym in (
            "class SlidersIconView extends View",
            "class ExpandToggleIconView extends View",
            "slidersGlassBtn",
            "segmentedCapsule",
            '"Для Вас"',
            '"Добавлены"',
            "expandGlassBtn",
            "toggleCompactMode()",
            "searchBarContainer",
            "searchEditText",
            "searchClearBtn",
            '"Поиск"',
            "class CompactPostRow extends FrameLayout",
            "class TranslatePromptBannerRow extends FrameLayout",
            '"Переводить публикации на других языках на Русский?"',
            '"Переводить"',
            '"Не сейчас"',
            "rightThumbWrap",
            "rightThumbView",
            "videoDurationBadge",
            "albumCountBadge",
            "ImageLocation.getForChat(chat, ImageLocation.TYPE_SMALL)",
            "ColgramNewsConfig.formatCompactRelativeDate(",
            "Emoji.replaceEmoji(",
            "DialogsActivity.MAIN_TABS_HEIGHT_WITH_MARGINS",
            "showCustomizationSheet(",
            "showPostViewerSheet(",
            "showPostQuickActionsSheet(",
            "openNewsGuide()",
            'ColgramGuideSheet.findGuide("news")',
        ):
            self.assertIn(sym, src, f"missing 1-to-1 Premium News UI symbol: {sym}")

        # Zero per-bind GradientDrawable allocations in all 3 main viewholders
        compact_bind = _extract_method(src, "void bind(FeedPost post, @Nullable TLRPC.Chat chat, NewsColors nc, boolean showDivider)")
        self.assertNotIn("new GradientDrawable()", compact_bind, "CompactPostRow.bind must not allocate GradientDrawable")

        banner_bind = _extract_method(src, "void bind(NewsColors nc)")
        self.assertNotIn("new GradientDrawable()", banner_bind, "TranslatePromptBannerRow.bind must not allocate GradientDrawable")

        card_bind = _extract_method(src, "void bind(FeedPost post, TLRPC.Chat chat, ColgramAeroStyler.Palette pal, boolean expanded)")
        self.assertNotIn("new GradientDrawable()", card_bind, "FeedPostCard.bind must not allocate GradientDrawable")

    def test_03_live_translation_and_premium_actions(self):
        src = NEWS_FILE.read_text(encoding="utf-8")
        for sym in (
            "TLRPC.TL_messages_translateText",
            "TLRPC.TL_messages_translateResult",
            "TLRPC.TL_textWithEntities",
            "ColgramLocalTranslator.translateAsync(",
            "onEnableAutoTranslateFromBanner()",
            "onDismissTranslateBanner()",
            "translateVisibleForeignPostsIfNeeded()",
            "translateSinglePost(",
            "toggleBookmark(",
            "toggleAddedChannel(",
            "hideChannelFromFeed(",
            "copyPostText(",
            "shareOrCopyPostLink(",
            'args.putLong("chat_id", chatId);',
            'args.putInt("message_id", msgId);',
            "ensureChatPersistedForOpen(",
            "presentFragment(new ChatActivity(args));",
        ):
            self.assertIn(sym, src, f"missing translation/action symbol: {sym}")

    def test_04_bulletproof_4layer_loading_and_reconnect_recovery(self):
        src = NEWS_FILE.read_text(encoding="utf-8")
        for sym in (
            "MAX_CONCURRENT_REQUESTS = 3;",
            "BATCH_WATCHDOG_MS = 18_000L;",
            "batchGeneration",
            "mc.dialogs_dict",
            "mc.loadDialogs(0, 0, 100, true);",
            "INNER JOIN chats AS c ON c.uid = -d.did",
            "mc.putChats(discoveredChats, true);",
            "mc.putChats(res.chats, false);",
            "ensureChannelPeerId(",
            "new MessageObject(account, msg, false, false)",
            "resolveChannelInputPeer(",
            "ConnectionsManager.RequestFlagFailOnServerErrors",
            "ConnectionsManager.RequestFlagDoNotWaitFloodWait",
            "ColgramNewsConfig.parseFloodWaitSeconds(",
            "floodWaitUntilMs",
            "flushPartialPostsToUi(",
            "NotificationCenter.didUpdateConnectionState",
            "NotificationCenter.messagesDidLoad",
            "ColgramNewsConfig.isConnectionReadyForSync(",
            "pendingRefreshOnConnect",
        ):
            self.assertIn(sym, src, f"missing bulletproof feed-loading symbol: {sym}")

        # Verify onResume triggers network refresh when empty/stale (previously passed false!)
        on_resume = _extract_method(src, "public void onResume()")
        self.assertIn("loadFromCacheAndMaybeRefresh(true);", on_resume)

        # Verify onFragmentDestroy cleans up all 4 observers + watchdog + active requests
        on_destroy = _extract_method(src, "public void onFragmentDestroy()")
        for cleanup in (
            "clearBatchWatchdog();",
            "cancelAllActiveRequests();",
            "removeObserver(this, NotificationCenter.dialogsNeedReload);",
            "removeObserver(this, NotificationCenter.didReceiveNewMessages);",
            "removeObserver(this, NotificationCenter.didUpdateConnectionState);",
            "removeObserver(this, NotificationCenter.messagesDidLoad);",
        ):
            self.assertIn(cleanup, on_destroy, f"missing cleanup in onFragmentDestroy: {cleanup}")

    @unittest.skipUnless((TG_SRC / "TMessagesProj").is_dir(), "Telegram-Src required for symbol verification")
    def test_05_zero_missing_telegram_src_symbols(self):
        src = NEWS_FILE.read_text(encoding="utf-8")

        res_root = TG_SRC / "TMessagesProj" / "src" / "main" / "res"
        res_names = {p.stem for p in res_root.rglob("*") if p.is_file()}
        drawables = sorted(set(re.findall(r"R\.drawable\.([A-Za-z0-9_]+)", src)))
        self.assertGreater(len(drawables), 10)
        missing_drawables = [d for d in drawables if d not in res_names]
        self.assertEqual([], missing_drawables, f"Missing R.drawable resources: {missing_drawables}")

        theme_src = (TG_SRC / "TMessagesProj/src/main/java/org/telegram/ui/ActionBar/Theme.java").read_text("utf-8")
        theme_keys = sorted(set(re.findall(r"Theme\.(key_[A-Za-z0-9_]+)", src)))
        self.assertGreater(len(theme_keys), 5)
        missing_keys = [k for k in theme_keys if not re.search(rf"\bint\s+{k}\b", theme_src)]
        self.assertEqual([], missing_keys, f"Missing Theme keys: {missing_keys}")

        tlrpc_src = (TG_SRC / "TMessagesProj/src/main/java/org/telegram/tgnet/TLRPC.java").read_text("utf-8")
        tlrpc_syms = sorted(set(re.findall(r"TLRPC\.([A-Za-z0-9_]+)", src)))
        self.assertGreater(len(tlrpc_syms), 15)
        missing_tl = [t for t in tlrpc_syms if not re.search(rf"\bclass\s+{t}\b", tlrpc_src)]
        self.assertEqual([], missing_tl, f"Missing TLRPC classes: {missing_tl}")

    def test_06_compiled_jvm_unit_tests_for_colgram_news_config(self):
        javac = _find_tool("javac")
        java = _find_tool("java")
        android_jar = _find_android_jar()
        if not (javac and java and android_jar):
            self.skipTest("javac/java/android.jar not available for JVM unit test")

        driver_src = r"""
import org.colgram.core.ColgramNewsConfig;
import java.util.Calendar;

public class NewsConfigJvmTest {
    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
    }

    public static void main(String[] args) {
        // 1. Foreign language detection (RU target vs EN target)
        check(ColgramNewsConfig.isForeignLanguageText(
                "Mirage Stock - Rocket 5.000$ - Spin 7.500$ - Bomb 80.000$ - Smoke 100.000$", true),
                "English post must be flagged foreign for RU");
        check(!ColgramNewsConfig.isForeignLanguageText(
                "DeepSeek бесплатно по API — 200 тысяч токенов в день в Vaaya дают API к DeepSeek V4", true),
                "Russian post with English brand names must NOT be flagged foreign for RU");
        check(!ColgramNewsConfig.isForeignLanguageText(
                "Смотри ссылку https://github.com/very/long/english/repository/path и @some_english_channel скоро!", true),
                "URLs and handles must be ignored during language detection");
        check(ColgramNewsConfig.isForeignLanguageText(
                "Новая версия Telegram вышла сегодня с огромным количеством улучшений и функций", false),
                "Russian post must be flagged foreign for EN");
        check(!ColgramNewsConfig.isForeignLanguageText("Hello world from Telegram Premium News!", false),
                "English post must NOT be flagged foreign for EN");
        check(!ColgramNewsConfig.isForeignLanguageText("🔥🎉 12345", true),
                "Emoji/digits must NOT be flagged foreign");

        // 2. Relative compact date formatting matching Telegram Premium screenshot
        long now = 1765676580L; // Dec 14, 2025 ~01:43 UTC
        check("только что".equals(ColgramNewsConfig.formatCompactRelativeDate((int)(now - 15), now, true)),
                "just now RU");
        check("now".equals(ColgramNewsConfig.formatCompactRelativeDate((int)(now - 15), now, false)),
                "just now EN");
        check("5 мин.".equals(ColgramNewsConfig.formatCompactRelativeDate((int)(now - 310), now, true)),
                "5 min RU");
        check("20 ч.".equals(ColgramNewsConfig.formatCompactRelativeDate((int)(now - 20 * 3600), now, true)),
                "20h RU");
        check("20h".equals(ColgramNewsConfig.formatCompactRelativeDate((int)(now - 20 * 3600), now, false)),
                "20h EN");
        check("вчера".equals(ColgramNewsConfig.formatCompactRelativeDate((int)(now - 30 * 3600), now, true)),
                "yesterday RU");
        check("yesterday".equals(ColgramNewsConfig.formatCompactRelativeDate((int)(now - 30 * 3600), now, false)),
                "yesterday EN");

        Calendar c = Calendar.getInstance();
        c.setTimeInMillis(now * 1000L);
        c.add(Calendar.DAY_OF_YEAR, -5);
        String older = ColgramNewsConfig.formatCompactRelativeDate((int)(c.getTimeInMillis() / 1000L), now, true);
        check(older.contains(" "), "older date should be 'D mon.' got: " + older);

        // 3. Flood-wait parser
        check(ColgramNewsConfig.parseFloodWaitSeconds("FLOOD_WAIT_37") == 37, "FLOOD_WAIT_37");
        check(ColgramNewsConfig.parseFloodWaitSeconds("FLOOD_WAIT_9999") == 300, "clamped max 300");
        check(ColgramNewsConfig.parseFloodWaitSeconds("CHANNEL_PRIVATE") == 0, "non-flood");
        check(ColgramNewsConfig.parseFloodWaitSeconds(null) == 0, "null flood");

        // 4. Compact preview builder preserves emoji and collapses excessive newlines cleanly
        String preview = ColgramNewsConfig.buildCompactPreviewText("  🎄 ПОЛНЫЙ ГАЙД\n\nШАГ 1.\tМир  ");
        check("🎄 ПОЛНЫЙ ГАЙД ШАГ 1. Мир".equals(preview), "preview mismatch: " + preview);

        // 5. Banner visibility & insertion index (after 3rd post, matching screenshot)
        check(ColgramNewsConfig.shouldShowTranslateBanner(true, false, false), "banner should show");
        check(!ColgramNewsConfig.shouldShowTranslateBanner(true, true, false), "hidden when auto-translate on");
        check(!ColgramNewsConfig.shouldShowTranslateBanner(true, false, true), "hidden when dismissed");
        check(!ColgramNewsConfig.shouldShowTranslateBanner(false, false, false), "hidden without foreign posts");
        check(ColgramNewsConfig.computeBannerInsertIndex(0) == -1, "empty feed no banner");
        check(ColgramNewsConfig.computeBannerInsertIndex(2) == 2, "2 posts -> idx 2");
        check(ColgramNewsConfig.computeBannerInsertIndex(10) == 3, "10 posts -> idx 3");

        // 6. Connection readiness & cache epoch
        check(ColgramNewsConfig.isConnectionReadyForSync(ColgramNewsConfig.CONNECTION_STATE_CONNECTED), "connected ready");
        check(ColgramNewsConfig.isConnectionReadyForSync(ColgramNewsConfig.CONNECTION_STATE_UPDATING), "updating ready");
        check(!ColgramNewsConfig.isConnectionReadyForSync(1), "connecting not ready");
        check(!ColgramNewsConfig.isConnectionReadyForSync(2), "waiting for net not ready");

        long e1 = ColgramNewsConfig.getCacheEpoch();
        long e2 = ColgramNewsConfig.bumpCacheEpoch();
        check(e2 == e1 + 1, "cache epoch bump");
        check("-100123:45".equals(ColgramNewsConfig.makePostBookmarkKey(-100123L, 45)), "bookmark key");

        System.out.println("JVM_NEWS_CONFIG_ALL_OK");
    }
}
"""
        with tempfile.TemporaryDirectory() as tmp:
            driver_path = pathlib.Path(tmp) / "NewsConfigJvmTest.java"
            driver_path.write_text(driver_src, encoding="utf-8")
            cp_sep = ";" if os.name == "nt" else ":"
            compile_proc = subprocess.run(
                [javac, "-encoding", "UTF-8", "-cp", android_jar, "-d", tmp, str(CONFIG_FILE), str(driver_path)],
                capture_output=True,
                text=True,
            )
            self.assertEqual(
                compile_proc.returncode,
                0,
                f"javac failed:\nSTDOUT:\n{compile_proc.stdout}\nSTDERR:\n{compile_proc.stderr}",
            )
            run_proc = subprocess.run(
                [java, "-cp", f"{tmp}{cp_sep}{android_jar}", "NewsConfigJvmTest"],
                capture_output=True,
                text=True,
            )
            self.assertEqual(
                run_proc.returncode,
                0,
                f"JVM test failed:\nSTDOUT:\n{run_proc.stdout}\nSTDERR:\n{run_proc.stderr}",
            )
            self.assertIn("JVM_NEWS_CONFIG_ALL_OK", run_proc.stdout)


if __name__ == "__main__":
    unittest.main(verbosity=2)
