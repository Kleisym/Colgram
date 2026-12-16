#!/usr/bin/env python3
"""
CG42 Engineer 3 — Authentic 1:1 Telegram Premium News Rebuild + Zero-Poison Feed Engine
Contract, Telegram-Src Symbol Integrity, EOL Hygiene, and Compiled JVM Unit Tests.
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
CONFIG_FILE = (
    REPO_ROOT
    / "colgram-core"
    / "src"
    / "main"
    / "java"
    / "org"
    / "colgram"
    / "core"
    / "ColgramNewsConfig.java"
)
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


class TestCg42NewsAuthenticContracts(unittest.TestCase):
    def test_01_eol_hygiene_module_boundary_and_syntax(self):
        self.assertTrue(NEWS_FILE.is_file(), f"missing {NEWS_FILE}")
        self.assertTrue(CONFIG_FILE.is_file(), f"missing {CONFIG_FILE}")

        news_raw = NEWS_FILE.read_bytes()
        news_crlf = news_raw.count(b"\r\n")
        news_bare_lf = news_raw.count(b"\n") - news_crlf
        self.assertFalse(news_crlf > 0 and news_bare_lf > 0, "Mixed EOL in ColgramNewsFeedActivity.java")
        if os.name == "nt":
            self.assertGreater(news_crlf, 0, "ColgramNewsFeedActivity.java must be pure CRLF on Windows")
            self.assertEqual(0, news_bare_lf, "ColgramNewsFeedActivity.java must have 0 bare LF on Windows")

        cfg_raw = CONFIG_FILE.read_bytes()
        self.assertEqual(0, cfg_raw.count(b"\r"), "ColgramNewsConfig.java must be pure LF")
        self.assertNotIn("import org.telegram.", cfg_raw.decode("utf-8"), "colgram-core must not import org.telegram.*")

        self_raw = pathlib.Path(__file__).read_bytes()
        self.assertEqual(0, self_raw.count(b"\r"), "test_cg42_news_authentic_contracts.py must be pure LF")

        proc = subprocess.run(
            [sys.executable, "-B", str(SCRIPTS_DIR / "colgram-check.py"), "--syntax", str(CONFIG_FILE), str(NEWS_FILE)],
            cwd=str(REPO_ROOT),
            capture_output=True,
            text=True,
        )
        self.assertEqual(proc.returncode, 0, f"syntax check failed:\n{proc.stdout}\n{proc.stderr}")

    def test_02_zero_poison_lifecycle_2query_sqlite_delta_paced_and_safe_open(self):
        src = NEWS_FILE.read_text(encoding="utf-8")

        # 1. Lifecycle isolation (newsVisible + dirtyOnResume + debounced onResume)
        on_pause = _extract_method(src, "public void onPause()")
        self.assertIn("newsVisible = false;", on_pause)
        self.assertIn("clearBatchWatchdog();", on_pause)
        self.assertIn("cancelAllActiveRequests();", on_pause)

        on_resume = _extract_method(src, "public void onResume()")
        self.assertIn("newsVisible = true;", on_resume)
        self.assertIn("RESUME_REFRESH_DEBOUNCE_MS", on_resume)
        self.assertIn("dirtyOnResume", on_resume)

        notif_fn = _extract_method(src, "public void didReceivedNotification(")
        self.assertIn("if (!newsVisible)", notif_fn)
        self.assertIn("dirtyOnResume = true;", notif_fn)
        self.assertIn("insertLiveMessagesIncrementally(", notif_fn)
        self.assertNotIn("if (did < 0 && hasChannelDialog(did)) {\r\n                    loadFromCacheAndMaybeRefresh(false);", notif_fn)

        # 2. Tier 1 fast 2-query SQLite (no LIMIT 160 channel drop, single batched messages_v2 query)
        self.assertIn("MAX_CACHED_CHANNELS = 120;", src)
        self.assertIn("SQLITE_BATCH_MSG_LIMIT = 450;", src)
        self.assertNotIn("ORDER BY d.date DESC LIMIT 160", src)
        self.assertIn("ORDER BY d.date DESC LIMIT 500", src)
        self.assertIn("SELECT m.uid, m.mid, m.date, m.data FROM messages_v2 AS m", src)
        self.assertIn("mc.putChats(discoveredChats, true);", src)

        # 3. Tier 2 delta-only paced <= 2 combined in-flight + shared flood-wait cooldown
        for sym in (
            "MAX_ACTIVE_FEED_RPCS = 2;",
            "RPC_PACE_DELAY_MS = 350L;",
            "MAX_NETWORK_CHANNELS = 6;",
            "NETWORK_LIMIT_PER_CHANNEL = 6;",
            "combinedFeedInFlight",
            "ColgramNewsConfig.shouldDeltaFetchChannel(",
            "ColgramNewsConfig.recordFloodWait(",
            "ColgramNewsConfig.isFloodWaitActive(",
            "recordSharedFloodWait(",
            "isSharedFloodWaitActive()",
        ):
            self.assertIn(sym, src, f"missing zero-flood sync symbol: {sym}")

        # 4. Bulletproof min=true / TL_channelForbidden & openChannelPost
        for sym in (
            "private static boolean isSafeFullChat(",
            "private static void stripUnsafeChatsInPlace(",
            "TLRPC.TL_channelForbidden",
            "ColgramNewsConfig.isSafeChannelForCacheOrOpen(",
            "ColgramNewsConfig.shouldReplaceCachedChat(",
            "TLRPC.TL_channels_getChannels",
            "mc.checkCanOpenChat(args, this, msgObj)",
            "DialogsActivity.highlightFoundQuote(new ChatActivity(args), msgObj)",
        ):
            self.assertIn(sym, src, f"missing safe chat / openChannelPost symbol: {sym}")

        open_fn = _extract_method(src, "private void openChannelPost(FeedPost post)")
        self.assertIn("cancelAllActiveRequests();", open_fn)
        self.assertIn("// colgram-cg46-news-instant-open", open_fn)
        self.assertIn("launchChannelChatActivity(post.chatId, post.msgId, post.primaryMessageObject, post);", open_fn)

        fallback_fn = _extract_method(src, "private void openChannelPostFromStorageFallback(FeedPost post)")
        self.assertIn("putChat(found, true);", fallback_fn)
        self.assertNotIn("ensureChatPersistedForOpen(found);", fallback_fn)

    def test_03_pixel_exact_liquid_glass_chrome_and_compact_row_geometry(self):
        src = NEWS_FILE.read_text(encoding="utf-8")

        # Real Liquid Glass factories & fade drawable
        for sym in (
            "BlurredBackgroundDrawableViewFactory",
            "BlurredBackgroundProviderImpl.topPanel(resourceProvider)",
            "BlurredBackgroundWithFadeDrawable",
            "ViewPositionWatcher",
            "slidersGlassBlurBg",
            "segmentedCapsuleBlurBg",
            "expandGlassBlurBg",
            "headerFadeDrawable",
        ):
            self.assertIn(sym, src, f"missing real Liquid Glass symbol: {sym}")

        # Clean Search pill (no searchGuideBtn inside searchBarContainer; no Koliti tip card in Sliders)
        create_fn = _extract_method(src, "public View createView(Context context)")
        self.assertNotIn("searchBarContainer.addView(searchGuideBtn", create_fn)
        cust_fn = _extract_method(src, "private void showCustomizationSheet(boolean focusChannelPicker)")
        self.assertNotIn("createKolitiTipBanner(", cust_fn)
        self.assertNotIn("Подсказка Колити", cust_fn)
        self.assertIn('searchGuideBtn.setTag(ColgramSpotlightOverlay.TAG_GUIDE_KEY, "guide_news_help");', cust_fn)

        # Split-arrowhead ExpandToggleIconView (no single continuous line slash)
        expand_draw = _extract_method(src, "private static final class ExpandToggleIconView")
        self.assertNotIn("canvas.drawLine(in1, in2, in2, in1, paint);", expand_draw)
        self.assertIn("canvas.drawLine(mid + gap, mid - gap, outer2, outer1, paint);", expand_draw)
        self.assertIn("canvas.drawLine(outer1, outer2, mid - gap, mid + gap, paint);", expand_draw)

        # 1:1 CompactPostRow geometry: 22dp avatar, 68dp (10dp radius) thumb, no crushing Join pill
        compact_cls = _extract_method(src, "private final class CompactPostRow extends FrameLayout")
        self.assertIn("avatarView.setRoundRadius(dp(11));", compact_cls)
        self.assertIn("22, 22, Gravity.CENTER_VERTICAL, 0, 0, 7, 0", compact_cls)
        self.assertIn("rightThumbView.setRoundRadius(dp(10));", compact_cls)
        self.assertIn("68, 68, Gravity.TOP, 12, 2, 0, 0", compact_cls)
        self.assertIn("channelTitleTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14.5f);", compact_cls)
        self.assertIn("subscribePillTv.setVisibility(View.GONE);", compact_cls)
        self.assertNotIn("subscribePillTv.setVisibility(View.VISIBLE);", compact_cls)

    def test_04_animated_emoji_rich_text_and_real_interactive_telegram_features(self):
        src = NEWS_FILE.read_text(encoding="utf-8")

        # Real AnimatedEmojiSpan + Entity-preserving compact preview + LinksTextView
        for sym in (
            "MessageObject.replaceAnimatedEmoji(",
            "ColgramNewsConfig.buildCompactPreviewWithMap(",
            "remapEntitiesForCompact(",
            "LinkSpanDrawable.LinksTextView",
            "bodyTv.setOnLinkPressListener(",
            "Browser.openUrl(",
            "openByUserName(",
        ):
            self.assertIn(sym, src, f"missing rich text / AnimatedEmojiSpan symbol: {sym}")

        # Compact tap -> direct openChannelPost; long-press -> native ItemOptions
        create_fn = _extract_method(src, "public View createView(Context context)")
        self.assertNotIn("showPostViewerSheet(post);", create_fn)
        self.assertIn("showPostItemOptions(post, view);", create_fn)
        self.assertIn("ItemOptions.makeOptions(this, anchorView)", src)

        # Real Expanded Card interactive features (Reactions, Comments, ShareAlert, PhotoViewer, Aspect Ratio, Inline Translate)
        for sym in (
            "AnimatedEmojiSpan.TextViewEmojis",
            "new AnimatedEmojiSpan(",
            "SendMessagesHelper.getInstance(currentAccount).sendReaction(",
            "ReactionsLayoutInBubble.VisibleReaction.fromTL(",
            "TLRPC.TL_messages_getDiscussionMessage",
            "TLRPC.TL_messages_discussionMessage",
            "chatActivity.setThreadMessages(",
            "ShareAlert.createShareAlert(",
            "PhotoViewer.getInstance()",
            "viewer.openPhoto(",
            "ColgramNewsConfig.computeExpandedMediaHeightDp(",
            "toggleInlinePostTranslation(",
            "TranslateAlert2.showAlert(",
            '"Переведено · Оригинал"',
        ):
            self.assertIn(sym, src, f"missing interactive TG feature symbol: {sym}")
        self.assertNotIn('emoji = "✦";', src, "custom emoji reactions must render via AnimatedEmojiSpan, not '✦'")

        # Discovery ("Для Вас"), Telegram Folders + Searchable Sliders, Global+Channel+Flood-checked Search
        for sym in (
            'req.query = "";',
            "forYouSearchNextRate",
            "mc.getChannelRecommendations(0L)",
            "NotificationCenter.channelRecommendationsLoaded",
            "MAX_RECOMMENDED_CHANNELS = 4;",
            "mc.getDialogFilters()",
            "includesDialog(",
            "isDialogMuted(",
            "ColgramNewsConfig.FOLDER_ARCHIVED",
            "ColgramNewsConfig.isChannelSelectedInAddedSheet(",
            "sheetChannelsRv",
            "TLRPC.TL_contacts_search",
            "cReq.broadcasts = true;",
            "SearchChannelsStripRow",
            "TLRPC.TL_channels_checkSearchPostsFlood",
            "TLRPC.SearchPostsFlood",
            "fl.query_is_free",
            "loadMoreRemoteSearchResults()",
            "ColgramNewsConfig.parsePaidSearchStars(",
            "ColgramNewsConfig.isPremiumRequiredError(",
        ):
            self.assertIn(sym, src, f"missing discovery/folders/search symbol: {sym}")

        # Fast Media (off-UI pre-decoded stripped thumb, dp(160) & dp(400), PaidMedia/cachedSize/webpage.doc/stickers)
        bind_media_fn = _extract_method(src, "private static void bindMediaToImageView(")
        self.assertNotIn("decodeStrippedThumb(", bind_media_fn, "bindMediaToImageView must NOT decode bitmap on UI thread")
        self.assertIn("item.cachedStrippedThumb", bind_media_fn)
        for sym in (
            "AndroidUtilities.dp(160)",
            "AndroidUtilities.dp(400)",
            "TLRPC.TL_messageMediaPaidMedia",
            "TLRPC.TL_messageExtendedMedia",
            "TLRPC.TL_messageExtendedMediaPreview",
            "TLRPC.TL_photoCachedSize",
            "wp.document",
            "MessageObject.isStickerDocument(",
        ):
            self.assertIn(sym, src, f"missing crisp fast media symbol: {sym}")

        # ML Kit LanguageDetector + Non-Premium Direct Local Translate + Adapter Index Bug Fix
        tr_vis_fn = _extract_method(src, "private void translateVisibleForeignPostsIfNeeded()")
        self.assertIn("adapter.getPostAtAdapterPosition(adapterPos)", tr_vis_fn)
        self.assertNotIn("visiblePosts.get(i)", tr_vis_fn)
        for sym in (
            "LanguageDetector.detectLanguage(",
            "ColgramNewsConfig.isDetectedLangForeign(",
            "TranslateAlert2.alternativeTranslate(",
            "if (!isPremium || isSharedFloodWaitActive())",
        ):
            self.assertIn(sym, src, f"missing ML Kit / non-Premium translate symbol: {sym}")

    @unittest.skipUnless((TG_SRC / "TMessagesProj").is_dir(), "Telegram-Src required for full symbol verification")
    def test_05_telegram_src_imports_tlrpc_drawables_and_theme_keys(self):
        src = NEWS_FILE.read_text(encoding="utf-8")
        java_root = TG_SRC / "TMessagesProj" / "src" / "main" / "java"

        # Verify every org.telegram.* import resolves to an actual class/file in Telegram-Src
        missing_imports: list[str] = []
        for imp in sorted(set(re.findall(r"^import\s+(org\.telegram\.[A-Za-z0-9_.]+);", src, re.MULTILINE))):
            if imp == "org.telegram.messenger.R":
                continue  # AAPT2 build-generated resource class (verified via R.drawable.* below)
            parts = imp.split(".")
            found = False
            for cut in range(len(parts), 2, -1):
                rel = pathlib.Path(*parts[:cut]).with_suffix(".java")
                if (java_root / rel).is_file():
                    found = True
                    break
            if not found:
                missing_imports.append(imp)
        self.assertEqual([], missing_imports, f"Unresolved org.telegram.* imports: {missing_imports}")

        tlrpc_src = (java_root / "org/telegram/tgnet/TLRPC.java").read_text("utf-8")
        tlrpc_syms = sorted(set(re.findall(r"TLRPC\.([A-Za-z0-9_]+)", src)))
        missing_tl = [t for t in tlrpc_syms if not re.search(rf"\bclass\s+{t}\b", tlrpc_src)]
        self.assertEqual([], missing_tl, f"Missing TLRPC classes: {missing_tl}")

        res_root = TG_SRC / "TMessagesProj" / "src" / "main" / "res"
        valid_drawables = {
            f.stem.split(".")[0]
            for f in res_root.rglob("*")
            if f.is_file() and f.parent.name.startswith("drawable")
        }
        missing_dr = [d for d in sorted(set(re.findall(r"R\.drawable\.([A-Za-z0-9_]+)", src))) if d not in valid_drawables]
        self.assertEqual([], missing_dr, f"Missing R.drawable.*: {missing_dr}")

        theme_src = (java_root / "org/telegram/ui/ActionBar/Theme.java").read_text("utf-8")
        missing_tk = [
            k for k in sorted(set(re.findall(r"Theme\.(key_[A-Za-z0-9_]+)", src)))
            if not re.search(rf"\bint\s+{k}\b", theme_src)
        ]
        self.assertEqual([], missing_tk, f"Missing Theme.key_*: {missing_tk}")

    def test_06_compiled_jvm_unit_tests_for_cg42_news_config_helpers(self):
        javac = _find_tool("javac")
        java = _find_tool("java")
        android_jar = _find_android_jar()
        if not (javac and java and android_jar):
            self.skipTest("javac/java/android.jar not available for JVM unit test")

        driver_src = r"""
import org.colgram.core.ColgramNewsConfig;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

public class NewsCg42JvmTest {
    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
    }

    public static void main(String[] args) {
        // 1. Shared account-level flood-wait cooldown
        ColgramNewsConfig.clearFloodWait(0);
        check(!ColgramNewsConfig.isFloodWaitActive(0, 10_000L), "initially inactive");
        long until = ColgramNewsConfig.recordFloodWait(0, 10_000L, 45);
        check(until == 55_000L, "flood deadline 55s");
        check(ColgramNewsConfig.isFloodWaitActive(0, 54_999L), "active before deadline");
        check(!ColgramNewsConfig.isFloodWaitActive(0, 55_001L), "expired after deadline");
        check(!ColgramNewsConfig.isFloodWaitActive(1, 15_000L), "other account isolated");
        // Never shorten an active longer cooldown
        long kept = ColgramNewsConfig.recordFloodWait(0, 20_000L, 5);
        check(kept == 55_000L, "longer cooldown preserved");
        ColgramNewsConfig.clearFloodWait(0);

        // 2. Entity-offset-preserving compact preview mapping (incl. UTF-16 surrogate pairs)
        String raw = "  \uD83D\uDD25  DeepSeek\n\nV4\tAPI  ";
        ColgramNewsConfig.CompactPreviewMap m = ColgramNewsConfig.buildCompactPreviewWithMap(raw);
        check("\uD83D\uDD25 DeepSeek V4 API".equals(m.text), "compact text mismatch: " + m.text);
        int fireStart = raw.indexOf("\uD83D\uDD25");
        check(m.mapOffset(fireStart) == 0 && m.mapOffset(fireStart + 2) == 2,
                "surrogate custom emoji preserved 1:1");
        int v4Start = raw.indexOf("V4");
        int mappedV4S = m.mapOffset(v4Start);
        int mappedV4E = m.mapOffset(v4Start + 2);
        check("V4".equals(m.text.substring(mappedV4S, mappedV4E)),
                "V4 entity remapped accurately: " + m.text.substring(mappedV4S, mappedV4E));

        // 3. Delta-only sync predicate
        check(ColgramNewsConfig.shouldDeltaFetchChannel(0, 0, 0), "0 cached must fetch");
        check(ColgramNewsConfig.shouldDeltaFetchChannel(515, 500, 10), "newer top_message must fetch");
        check(!ColgramNewsConfig.shouldDeltaFetchChannel(500, 500, 10), "up-to-date channel must skip");
        check(!ColgramNewsConfig.shouldDeltaFetchChannel(490, 500, 10), "older top_message must skip");

        // 4. Safe full-chat guards (min=true / TL_channelForbidden / zero access_hash)
        check(ColgramNewsConfig.isSafeChannelForCacheOrOpen(false, false, false, true, 12345L), "full channel safe");
        check(!ColgramNewsConfig.isSafeChannelForCacheOrOpen(false, true, false, true, 12345L), "min channel rejected");
        check(!ColgramNewsConfig.isSafeChannelForCacheOrOpen(false, false, true, true, 12345L), "forbidden channel rejected");
        check(!ColgramNewsConfig.isSafeChannelForCacheOrOpen(false, false, false, true, 0L), "zero hash channel rejected");
        check(!ColgramNewsConfig.shouldReplaceCachedChat(false, false, false, 999L, true, false, 888L),
                "min chat must NEVER overwrite full cached chat");
        check(!ColgramNewsConfig.shouldReplaceCachedChat(false, false, false, 999L, false, true, 888L),
                "forbidden chat must NEVER overwrite full cached chat");
        check(ColgramNewsConfig.shouldReplaceCachedChat(false, true, false, 111L, false, false, 999L),
                "full chat must upgrade min cached chat");

        // 5. Fixed "Добавить все" checkmark state
        Set<Long> empty = Collections.emptySet();
        check(ColgramNewsConfig.isChannelSelectedInAddedSheet(-1001L, false, empty),
                "Select all (custom=false) must show checkmark on every channel");
        check(!ColgramNewsConfig.isChannelSelectedInAddedSheet(-1001L, true, empty),
                "Clear all (custom=true, empty) must show unchecked");
        Set<Long> picked = new HashSet<>(Arrays.asList(-1001L));
        check(ColgramNewsConfig.isChannelSelectedInAddedSheet(-1001L, true, picked), "picked checked");
        check(!ColgramNewsConfig.isChannelSelectedInAddedSheet(-1002L, true, picked), "unpicked unchecked");

        // 6. Aspect-ratio-aware Expanded media height [160..320]
        check(ColgramNewsConfig.computeExpandedMediaHeightDp(1000, 2000, 320) == 320, "tall portrait clamped to 320");
        check(ColgramNewsConfig.computeExpandedMediaHeightDp(1920, 600, 320) == 160, "ultra-wide clamped to 160");
        check(ColgramNewsConfig.computeExpandedMediaHeightDp(1200, 900, 320) == 240, "4:3 -> 240dp");
        check(ColgramNewsConfig.computeExpandedMediaHeightDp(0, 0, 320) == 210, "unknown dims fallback 210dp");

        // 7. ML Kit + heuristic foreign language detection
        check(!ColgramNewsConfig.isDetectedLangForeign("ru", "Mirage Stock Rocket 5000$ Blox Fruits", true),
                "ML Kit 'ru' must prevent false-positive on mixed RU+EN post");
        check(ColgramNewsConfig.isDetectedLangForeign("uk", "Привіт світ український пост", true),
                "ML Kit 'uk' must be flagged foreign for RU");
        check(ColgramNewsConfig.isDetectedLangForeign("de", "Guten Tag aus Berlin", true),
                "ML Kit 'de' must be flagged foreign for RU");
        check(ColgramNewsConfig.isDetectedLangForeign("und", "Hello world this is an English news post!", true),
                "ML Kit 'und' must fall back to heuristic");

        // 8. Paid search stars & premium required error parsers
        check(ColgramNewsConfig.parsePaidSearchStars("FLOOD_WAIT_3600_OR_STARS_10") == 10L, "stars=10");
        check(ColgramNewsConfig.parseFloodWaitSeconds("FLOOD_WAIT_120_OR_STARS_10") == 120, "wait=120");
        check(ColgramNewsConfig.parsePaidSearchStars("FLOOD_WAIT_45") == 0L, "plain flood wait -> 0 stars");
        check(ColgramNewsConfig.isPremiumRequiredError("PREMIUM_ACCOUNT_REQUIRED"), "premium required");
        check(!ColgramNewsConfig.isPremiumRequiredError("CHANNEL_PRIVATE"), "other error");

        System.out.println("JVM_CG42_NEWS_CONFIG_ALL_OK");
    }
}
"""
        with tempfile.TemporaryDirectory() as tmp:
            driver_path = pathlib.Path(tmp) / "NewsCg42JvmTest.java"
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
                [java, "-cp", f"{tmp}{cp_sep}{android_jar}", "NewsCg42JvmTest"],
                capture_output=True,
                text=True,
            )
            self.assertEqual(
                run_proc.returncode,
                0,
                f"JVM test failed:\nSTDOUT:\n{run_proc.stdout}\nSTDERR:\n{run_proc.stderr}",
            )
            self.assertIn("JVM_CG42_NEWS_CONFIG_ALL_OK", run_proc.stdout)


if __name__ == "__main__":
    unittest.main(verbosity=2)
