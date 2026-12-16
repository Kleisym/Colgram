#!/usr/bin/env python3
"""
CG36 Track 4 — Zero «Здесь ничего нет» on New Chats/Channels/News Jumps +
True 1-to-1 Telegram Premium "Новости" contract, patch-idempotency, symbol & JVM tests.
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
CHATLOAD_PATCH = SCRIPTS_DIR / "cg36_chatload_patches.py"
BOTTOM_BAR_PATCH = SCRIPTS_DIR / "bottom_bar_patches.py"
TG_SRC = REPO_ROOT / "Telegram-Src"

if str(SCRIPTS_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPTS_DIR))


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


class TestCg36NewsAndChatLoadContracts(unittest.TestCase):
    @unittest.skipUnless((TG_SRC / "TMessagesProj").is_dir(), "Telegram-Src required for patch dry-run")
    def test_01_chatload_patches_apply_idempotent_eol_and_syntax(self):
        import cg36_chatload_patches

        self.assertTrue(CHATLOAD_PATCH.is_file(), "missing cg36_chatload_patches.py")
        bb_src = BOTTOM_BAR_PATCH.read_text(encoding="utf-8")
        self.assertIn("from cg36_chatload_patches import apply as apply_cg36_chatload_patches", bb_src)
        self.assertIn("apply_cg36_chatload_patches(repo_path, eol_patch_fn=eol_patch_fn)", bb_src)

        rel_mc = pathlib.Path("TMessagesProj/src/main/java/org/telegram/messenger/MessagesController.java")
        rel_ca = pathlib.Path("TMessagesProj/src/main/java/org/telegram/ui/ChatActivity.java")

        with tempfile.TemporaryDirectory() as tmp:
            tmp_root = pathlib.Path(tmp)
            mc_dst = tmp_root / rel_mc
            ca_dst = tmp_root / rel_ca
            mc_dst.parent.mkdir(parents=True, exist_ok=True)
            ca_dst.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(TG_SRC / rel_mc, mc_dst)
            shutil.copy2(TG_SRC / rel_ca, ca_dst)

            mc_before = mc_dst.read_text(encoding="utf-8")
            ca_before = ca_dst.read_text(encoding="utf-8")
            already_applied = (
                "// colgram-cg36-clear-query-cooldown" in mc_before
                and "// colgram-cg41-clear-saved-cooldown-thread" in mc_before
                and "// colgram-cg41-reset-diff-backoff-on-connect" in mc_before
                and "// colgram-cg41-peer-dialogs-clear-thread" in mc_before
                and "// colgram-cg41-gethistory-clear-thread" in mc_before
                and "// colgram-cg41-no-5m-diff-stall-blackout" in mc_before
                and "// colgram-cg41-resetdialogs-stagequeue-sync" in mc_before
                and "// colgram-cg43-fast-unwedge-getdiff-12s" in mc_before
                and "// colgram-cg36-chatload-recovery-fields-v2" in ca_before
                and "// colgram-cg41-ninesec-runnable-field" in ca_before
                and "// colgram-cg41-cancel-ninesec-runnable" in ca_before
                and "// colgram-cg40-safe-empty-reload" in ca_before
                and "// colgram-cg40-no-premature-empty-9s-v4" in ca_before
                and "// colgram-cg41-tracked-9s-runnable" in ca_before
                and "// colgram-cg36-messagesdidload-empty-guard-v2" in ca_before
                and "// colgram-cg41-clear-retry-confirmed-empty" in ca_before
                and "// colgram-cg40-guard-show-progress-false" in ca_before
                and "// colgram-cg40-transient-load-retry-v2" in ca_before
                and "// colgram-cg41-transient-load-clear-thread" in ca_before
                and "// colgram-cg42-cache-around-field" in ca_before
                and "// colgram-cg42-force-reset-rotate-guid" in ca_before
                and "// colgram-cg42-ninesec-no-global-nuke" in ca_before
                and "// colgram-cg42-cache-around-empty-fallback" in ca_before
                and "// colgram-cg43-history-first-user-chat" in ca_before
                and "// colgram-cg43-ninesec-5s-zombie-probe" in ca_before
            )
            pass1 = cg36_chatload_patches.apply(str(tmp_root))
            pass2 = cg36_chatload_patches.apply(str(tmp_root))
            if already_applied:
                self.assertFalse(pass1, "Pass 1 must be an exact no-op when Telegram-Src is already CG36-patched")
            else:
                self.assertTrue(pass1, "Pass 1 must apply CG36 chat-load patches")
            self.assertFalse(pass2, "Pass 2 must be strictly idempotent (no further changes)")

            for patched in (mc_dst, ca_dst):
                raw = patched.read_bytes()
                crlf = raw.count(b"\r\n")
                bare = raw.count(b"\n") - crlf
                self.assertTrue(crlf == 0 or bare == 0, f"Mixed EOL in patched {patched.name}")

            mc_text = mc_dst.read_text(encoding="utf-8")
            for marker in (
                "// colgram-cg36-clear-query-cooldown",
                "public void colgramClearServerQueryCooldown(long dialogId)",
                "// colgram-cg36-clear-cooldown-on-connect",
                "// colgram-cg36-peer-dialogs-bind-and-clear",
                "bindRequestToGuid(colgramPeerDialogsReqId, classGuid)",
                "// colgram-cg36-gethistory-clear-cooldown",
                "// colgram-cg36-defer-query-cooldown",
                "// colgram-cg36-stamp-confirmed-empty",
            ):
                self.assertIn(marker, mc_text, f"missing MessagesController CG36 patch marker: {marker}")

            ca_text = ca_dst.read_text(encoding="utf-8")
            for marker in (
                "// colgram-cg36-chatload-recovery-fields",
                "colgramIsPermanentHistoryError(",
                "colgramScheduleEmptyChatHistoryReload(",
                "// colgram-cg36-no-premature-empty-9s",
                "// colgram-cg36-destroy-cancel-retry",
                "// colgram-cg36-messagesdidload-empty-guard",
                "colgramAroundFallbackTried",
                "// colgram-cg36-transient-load-retry",
                "// colgram-cg36-retry-on-connect",
                "colgramRetryHistoryOnConnect",
            ):
                self.assertIn(marker, ca_text, f"missing ChatActivity CG36 patch marker: {marker}")

            check_script = SCRIPTS_DIR / "colgram-check.py"
            if check_script.is_file():
                proc = subprocess.run(
                    [sys.executable, "-B", str(check_script), "--syntax", str(mc_dst), str(ca_dst)],
                    cwd=str(REPO_ROOT),
                    capture_output=True,
                    text=True,
                )
                self.assertEqual(
                    proc.returncode,
                    0,
                    f"patched MessagesController/ChatActivity syntax check failed:\n{proc.stdout}\n{proc.stderr}",
                )

    def test_02_news_premium_for_you_recommendations_and_subscribe(self):
        src = NEWS_FILE.read_text(encoding="utf-8")
        for sym in (
            "TLRPC.TL_channels_getChannelRecommendations",
            "TLRPC.messages_Chats",
            "TLRPC.TL_inputChannel",
            "fetchRecommendedChannelsAndPosts(",
            "fetchSeededRecommendations(",
            "fetchRecommendedPostsBatch(",
            "ColgramNewsConfig.interleaveForYouFeed(",
            "subscribeToRecommendedChannel(",
            "mc.addUserToChat(",
            "TLRPC.TL_channels_joinChannel",
            "promoteChannelToSubscribed(",
            '"Подписаться"',
            "subscribePillTv",
            "subscribeCardPillTv",
        ):
            self.assertIn(sym, src, f"missing Premium News recommendations/subscribe symbol: {sym}")

        compact_bind = _extract_method(
            src, "void bind(FeedPost post, @Nullable TLRPC.Chat chat, NewsColors nc, boolean showDivider)"
        )
        self.assertNotIn("new GradientDrawable()", compact_bind, "CompactPostRow.bind must remain zero-alloc")
        card_bind = _extract_method(
            src, "void bind(FeedPost post, TLRPC.Chat chat, ColgramAeroStyler.Palette pal, boolean expanded)"
        )
        self.assertNotIn("new GradientDrawable()", card_bind, "FeedPostCard.bind must remain zero-alloc")

    def test_03_news_added_tab_and_infinite_pagination(self):
        src = NEWS_FILE.read_text(encoding="utf-8")
        for sym in (
            "MAX_FEED_POSTS = 1000;",
            "ColgramNewsConfig.shouldIncludeInAddedTab(",
            "ColgramNewsConfig.isAddedFilterCustom(",
            "ColgramNewsConfig.setAddedFilterCustom(",
            "ColgramNewsConfig.selectPaginationBatchIndices(",
            "exhaustedDialogs",
            "paginationRoundRobinOffset",
            "oldestMsgIdByDialog",
            "loadOlderPageFromNetwork()",
        ):
            self.assertIn(sym, src, f"missing Added-tab / pagination symbol: {sym}")

    def test_04_news_remote_search_and_bulletproof_channel_open(self):
        src = NEWS_FILE.read_text(encoding="utf-8")
        for sym in (
            "SEARCH_DEBOUNCE_MS = 350L;",
            "scheduleRemoteSearch(",
            "executeRemoteSearch(",
            "cancelRemoteSearch()",
            "TLRPC.TL_messages_searchGlobal",
            "globalReq.broadcasts_only = true;",
            "TLRPC.TL_inputMessagesFilterEmpty",
            "TLRPC.TL_inputPeerEmpty",
            "TLRPC.TL_channels_searchPosts",
            "ColgramNewsConfig.shouldTriggerRemoteSearch(",
            "ColgramNewsConfig.shouldRunPublicPostSearch(",
            "ColgramNewsConfig.isHashtagQuery(",
            "resolveChatForOpen(",
            "ensureChatPersistedForOpen(",
            "mc.putChat(chat, false);",
            "MessagesStorage.getInstance(currentAccount).putUsersAndChats(",
            'args.putString("colgram_channel_username"',
            "openChannelPostFromStorageFallback(",
            "msg.dialog_id = ch.dialogId;",
            "saveCurrentScrollPosition()",
            "restoreSavedScrollPositionIfNeeded()",
        ):
            self.assertIn(sym, src, f"missing remote search / bulletproof channel open symbol: {sym}")

        on_destroy = _extract_method(src, "public void onFragmentDestroy()")
        self.assertIn("cancelRemoteSearch();", on_destroy)

        chat_act_file = TG_SRC / "TMessagesProj/src/main/java/org/telegram/ui/ChatActivity.java"
        if chat_act_file.is_file():
            ca_src = chat_act_file.read_text(encoding="utf-8", errors="ignore")
            self.assertIn("TLRPC.TL_contacts_resolveUsername", ca_src)
            self.assertIn("TLRPC.TL_contacts_resolvedPeer", ca_src)

    @unittest.skipUnless((TG_SRC / "TMessagesProj").is_dir(), "Telegram-Src required for symbol verification")
    def test_05_telegram_src_exact_symbol_and_field_verification(self):
        src = NEWS_FILE.read_text(encoding="utf-8")
        tlrpc_src = (TG_SRC / "TMessagesProj/src/main/java/org/telegram/tgnet/TLRPC.java").read_text("utf-8")
        mc_src = (TG_SRC / "TMessagesProj/src/main/java/org/telegram/messenger/MessagesController.java").read_text("utf-8")
        ms_src = (TG_SRC / "TMessagesProj/src/main/java/org/telegram/messenger/MessagesStorage.java").read_text("utf-8")

        tlrpc_syms = sorted(set(re.findall(r"TLRPC\.([A-Za-z0-9_]+)", src)))
        missing_tl = [t for t in tlrpc_syms if not re.search(rf"\bclass\s+{t}\b", tlrpc_src)]
        self.assertEqual([], missing_tl, f"Missing TLRPC classes: {missing_tl}")

        for cls_name, field_pat in (
            ("TL_channels_getChannelRecommendations", r"public InputChannel channel;"),
            ("TL_channels_joinChannel", r"public InputChannel channel;"),
            ("TL_messages_searchGlobal", r"public boolean broadcasts_only;"),
            ("TL_channels_searchPosts", r"public String hashtag;"),
            ("TL_channels_searchPosts", r"public String query;"),
            ("TL_contacts_resolveUsername", r"public String username;"),
            ("TL_contacts_resolvedPeer", r"public ArrayList<Chat> chats"),
        ):
            m = re.search(rf"class\s+{cls_name}\b[^\{{]*\{{", tlrpc_src)
            self.assertIsNotNone(m, f"Missing class {cls_name}")
            window = tlrpc_src[m.start() : m.start() + 900]
            self.assertRegex(window, field_pat, f"Field {field_pat} missing on {cls_name}")

        self.assertIn("public void addUserToChat(", mc_src)
        self.assertIn("public void putChat(final TLRPC.Chat chat, boolean fromCache)", mc_src)
        self.assertIn("public void putUsersAndChats(List<TLRPC.User> users, List<TLRPC.Chat> chats, boolean withTransaction, boolean useQueue)", ms_src)

    def test_06_compiled_jvm_tests_for_cg36_news_config_helpers(self):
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
import java.util.List;
import java.util.Set;

public class NewsCg36JvmTest {
    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
    }

    public static void main(String[] args) {
        // 1. shouldIncludeInAddedTab: default shows all subscribed non-hidden channels
        Set<Long> empty = Collections.emptySet();
        check(ColgramNewsConfig.shouldIncludeInAddedTab(-1001L, true, false, false, empty),
                "default Added tab must include subscribed channels");
        check(!ColgramNewsConfig.shouldIncludeInAddedTab(-1002L, false, false, false, empty),
                "default Added tab must exclude unsubscribed recommended channels");
        check(!ColgramNewsConfig.shouldIncludeInAddedTab(-1001L, true, true, false, empty),
                "Added tab must exclude hidden channels");

        Set<Long> custom = new HashSet<>(Arrays.asList(-1001L, -1003L));
        check(ColgramNewsConfig.shouldIncludeInAddedTab(-1001L, true, false, true, custom),
                "custom Added tab includes picked channel");
        check(!ColgramNewsConfig.shouldIncludeInAddedTab(-1002L, true, false, true, custom),
                "custom Added tab excludes unpicked channel");
        check(!ColgramNewsConfig.shouldIncludeInAddedTab(-1001L, true, false, true, empty),
                "explicitly cleared custom Added tab excludes channels");

        // 2. interleaveForYouFeed: weaves recommendations after top 2 subscribed posts, then every 3
        List<String> subs = Arrays.asList("S1", "S2", "S3", "S4", "S5", "S6");
        List<String> recs = Arrays.asList("R1", "R2");
        List<String> mixed = ColgramNewsConfig.interleaveForYouFeed(subs, recs, 20);
        check(Arrays.asList("S1", "S2", "R1", "S3", "S4", "S5", "R2", "S6").equals(mixed),
                "interleave order mismatch: " + mixed);

        // Brand-new user with 0 subscriptions still gets discovery recommendations!
        List<String> recOnly = ColgramNewsConfig.interleaveForYouFeed(Collections.emptyList(), recs, 20);
        check(Arrays.asList("R1", "R2").equals(recOnly), "rec-only fallback: " + recOnly);

        // Cap enforcement
        List<String> capped = ColgramNewsConfig.interleaveForYouFeed(subs, recs, 4);
        check(capped.size() == 4 && "R1".equals(capped.get(2)), "capped interleave: " + capped);

        // 3. Search normalization & remote triggers
        check("ai news".equals(ColgramNewsConfig.normalizeSearchQuery("  ai   news \t")), "normalize whitespace");
        check(!ColgramNewsConfig.shouldTriggerRemoteSearch("a"), "1-char should not trigger remote search");
        check(ColgramNewsConfig.shouldTriggerRemoteSearch("ai"), "2-char triggers remote search");
        check(ColgramNewsConfig.isHashtagQuery("#telegram"), "#telegram is hashtag");
        check(!ColgramNewsConfig.isHashtagQuery("#"), "lone # is not hashtag");
        check(ColgramNewsConfig.shouldRunPublicPostSearch("#tg"), "2-char hashtag runs public post search");
        check(!ColgramNewsConfig.shouldRunPublicPostSearch("ai"), "2-char plain text skips paid/noisy public search");
        check(ColgramNewsConfig.shouldRunPublicPostSearch("llm"), "3-char text runs public post search");

        // 4. Round-robin pagination batch selection skipping exhausted channels
        boolean[] mask = new boolean[]{false, true, false, true, true, true};
        List<Integer> b1 = ColgramNewsConfig.selectPaginationBatchIndices(6, 0, 3, mask);
        check(Arrays.asList(1, 3, 4).equals(b1), "batch 1 mismatch: " + b1);
        List<Integer> b2 = ColgramNewsConfig.selectPaginationBatchIndices(6, 5, 3, mask);
        check(Arrays.asList(5, 1, 3).equals(b2), "wrap-around batch 2 mismatch: " + b2);
        List<Integer> none = ColgramNewsConfig.selectPaginationBatchIndices(3, 0, 2, new boolean[]{false, false, false});
        check(none.isEmpty(), "all exhausted must return empty");

        System.out.println("JVM_CG36_NEWS_CONFIG_ALL_OK");
    }
}
"""
        with tempfile.TemporaryDirectory() as tmp:
            driver_path = pathlib.Path(tmp) / "NewsCg36JvmTest.java"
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
                [java, "-cp", f"{tmp}{cp_sep}{android_jar}", "NewsCg36JvmTest"],
                capture_output=True,
                text=True,
            )
            self.assertEqual(
                run_proc.returncode,
                0,
                f"JVM test failed:\nSTDOUT:\n{run_proc.stdout}\nSTDERR:\n{run_proc.stderr}",
            )
            self.assertIn("JVM_CG36_NEWS_CONFIG_ALL_OK", run_proc.stdout)


if __name__ == "__main__":
    unittest.main(verbosity=2)
