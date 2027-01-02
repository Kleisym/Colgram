"""Contract & 2-pass idempotency test suite for CG30 Observed Presence ("недавно" fix)
and Anti-Ping Phantom Mention fixes.

Verifies:
1. Core & template Java contracts + strict EOL purity:
   - ColgramObservedPresenceStore.java (LF): 30s async debounce preserved, recordObservedActivityIfNewer,
     formatRelativeMinutesOrDate, flushNow pendingPersistContext fallback.
   - ColgramSpamGuard.java (LF): PING_PHANTOM, REPLY_* constants, classifyGroupMention,
     isPhantomOrStealthPing, isBlankOrInvisibleMentionSlice, @channel/@канал/@чат mass tags,
     CG30 fast-skip & single-pass catalogue invariants preserved.
   - ColgramNativeColemailerBridge.java (CRLF): edit_date in cache/dedupe keys,
     TL_inputMessageEntityMentionName extraction, quote_entities stealth detection,
     resolveReplyToSelfState via MessagesStorage.colgramLookupReplyIsSelfState,
     non-destructive phantom/stealth stripping even for contacts/small groups,
     isFcmMessage() protection, CG27/CG30 locks preserved.
   - scripts/cg30_presence_antiping_patches.py (LF): modular export
     apply_cg30_presence_antiping_patches(repo_path, patch_file_eol=None).
2. 2-pass idempotency (0 misses, 0 pass-2 writes, identical SHA-256 & pure EOLs) on:
   - Live Telegram-Src working copy
   - Pristine f2908b14 + patches/010-colgram-12.10.6-consolidated.patch (both standalone AND
     layered on top of spam_storage_patches + cg24_sync_auth_patches).
"""
from __future__ import annotations

import hashlib
import os
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
SCRIPTS = ROOT / "scripts"
CORE = ROOT / "colgram-core" / "src" / "main" / "java" / "org" / "colgram" / "core"
TEMPLATES = SCRIPTS / "templates"
TG_SRC = ROOT / "Telegram-Src"
import json as _json
_NATIVE_PIN = _json.loads((ROOT / "config" / "telegram-native.json").read_text(encoding="utf-8"))
CONSOLIDATED_PATCH = ROOT / "patches" / f"010-colgram-{_NATIVE_PIN['telegram_version']}-consolidated.patch"
PINNED_COMMIT = _NATIVE_PIN["telegram_commit"]

if str(SCRIPTS) not in sys.path:
    sys.path.insert(0, str(SCRIPTS))

import cg24_sync_auth_patches
import cg30_presence_antiping_patches
import spam_storage_patches

PATCH_TARGETS = [
    "TMessagesProj/src/main/java/org/telegram/tgnet/ConnectionsManager.java",
    "TMessagesProj/src/main/java/org/telegram/messenger/LocaleController.java",
    "TMessagesProj/src/main/java/org/telegram/messenger/MessagesController.java",
    "TMessagesProj/src/main/java/org/telegram/messenger/MessagesStorage.java",
    "TMessagesProj/src/main/java/org/telegram/ui/Stories/StoriesController.java",
    "TMessagesProj/src/main/java/org/telegram/ui/LaunchActivity.java",
    "TMessagesProj/src/main/java/org/telegram/ui/ProfileActivity.java",
]


def _read(path: Path) -> str:
    return path.read_text(encoding="utf-8", errors="ignore").replace("\r\n", "\n")


def _sha256(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def _assert_uniform_eol(tc: unittest.TestCase, path: Path, expect_crlf: bool | None = None) -> None:
    raw = path.read_bytes()
    crlf = raw.count(b"\r\n")
    lf_only = raw.count(b"\n") - crlf
    tc.assertTrue(crlf == 0 or lf_only == 0, f"Mixed EOL in {path}: crlf={crlf} lf_only={lf_only}")
    if expect_crlf is True and os.name == "nt":
        tc.assertGreater(crlf, 0, f"{path} must use CRLF on Windows")
        tc.assertEqual(0, lf_only, f"{path} must not contain bare LF on Windows")
    elif expect_crlf is False:
        tc.assertEqual(0, crlf, f"{path} must use LF")


def _make_strict_eol_patcher(misses: list[str], writes: list[str]):
    def _patch(filepath: str, target: str, replacement: str, description: str = "") -> bool:
        if not os.path.isfile(filepath):
            misses.append(f"MISSING:{description}")
            return False
        with open(filepath, "r", encoding="utf-8", errors="ignore", newline="") as fh:
            raw = fh.read()
        eol = "\r\n" if "\r\n" in raw else "\n"
        norm = raw.replace("\r\n", "\n")
        old_n = target.replace("\r\n", "\n")
        new_n = replacement.replace("\r\n", "\n")
        if new_n == old_n or new_n in norm:
            return False
        if old_n not in norm:
            misses.append(f"{description} ({os.path.basename(filepath)})")
            return False
        updated = norm.replace(old_n, new_n, 1)
        out = updated.replace("\n", eol)
        with open(filepath, "w", encoding="utf-8", newline="") as fh:
            fh.write(out)
        writes.append(f"{description} ({os.path.basename(filepath)})")
        return True

    return _patch


def _make_noop_patch_file():
    def _pf(filepath, search_pattern, replacement, description=""):
        return False

    return _pf


class Cg30PresenceAntiPingContractsTest(unittest.TestCase):
    def test_core_template_and_script_contracts_and_eols(self):
        # 1. ColgramObservedPresenceStore.java (LF)
        obs_path = CORE / "ColgramObservedPresenceStore.java"
        _assert_uniform_eol(self, obs_path, expect_crlf=False)
        obs = _read(obs_path)
        for sym in (
            "PERSIST_DEBOUNCE_MS = 30_000L",
            "RELATIVE_MINUTES_WINDOW_SEC = 3600",
            "recordObservedActivityIfNewer(",
            "formatRelativeMinutesOrDate(",
            "formatObservedSuffix(",
            "Context targetCtx = ctx != null ? ctx : pendingPersistContext;",
        ):
            self.assertIn(sym, obs, sym)
        rec_body = obs.split("public static void recordObservedActivity(", 1)[1].split(
            "private static void runBackgroundPersist(", 1
        )[0]
        self.assertNotIn("encodeLocked()", rec_body)
        self.assertNotIn("writeSnapshotSafe(", rec_body)

        # 2. ColgramSpamGuard.java (LF)
        sg_path = CORE / "ColgramSpamGuard.java"
        _assert_uniform_eol(self, sg_path, expect_crlf=False)
        sg = _read(sg_path)
        for sym in (
            'PING_PHANTOM = "phantom"',
            "REPLY_NONE = 0",
            "REPLY_TO_SELF = 1",
            "REPLY_TO_OTHER = -1",
            "REPLY_UNCACHED_SAME_CHAT = 2",
            "isBlankOrInvisibleMentionSlice(",
            "hasVisibleSelfUsername(",
            "classifyGroupMention(",
            "isPhantomOrStealthPing(",
            "foldExtendedHomoglyphs(",
            "TG_BUSINESS_DM_LINK_RE",
            "tg_business_dm_link(+25)",
            "TINY_NON_PING_FAST_SKIP_LEN = 15",
            "recordSenderBurstVerdict(",
            "shouldCollapseAsSpamPing(",
            "else if (ent.targetUrl.isEmpty())",
        ):
            self.assertIn(sym, sg, sym)
        self.assertNotIn("normalizeText(line)", sg)

        # 3. ColgramNativeColemailerBridge.java (CRLF)
        br_path = TEMPLATES / "ColgramNativeColemailerBridge.java"
        _assert_uniform_eol(self, br_path, expect_crlf=True)
        br = _read(br_path)
        for sym in (
            "TL_inputMessageEntityMentionName",
            "hasStealthQuoteMention(",
            "resolveReplyToSelfState(",
            "colgramLookupReplyIsSelfState(",
            "ColgramSpamGuard.classifyGroupMention(",
            "ColgramSpamGuard.isPhantomOrStealthPing(",
            '":" + msg.edit_date',
            "shouldSuppressNotificationInternal(",
            "messageObject.isFcmMessage()",
            "SPAM_REPORT_CACHE_MAX = 512",
            "SPAM_REPORT_CACHE_TTL_MS = 120_000L",
            "SHADOW_LIVE_WINDOW_SEC = 120",
            "shouldCollapseAsSpamPing(",
        ):
            self.assertIn(sym, br, sym)
        intercept = br.split("public static boolean interceptIncomingSpamPing(", 1)[1].split(
            "private static void captureShadowMessageFromTL(", 1
        )[0]
        for lock in (
            "if (msg.post) return false;",
            "ChatObject.isChannelAndNotMegaGroup(chat)",
            "if (!isPing) return false;",
            "86400",
        ):
            self.assertIn(lock, intercept, lock)

        # 4. Patch script pure LF + export signature
        ps_path = SCRIPTS / "cg30_presence_antiping_patches.py"
        _assert_uniform_eol(self, ps_path, expect_crlf=False)
        self.assertTrue(callable(cg30_presence_antiping_patches.apply_cg30_presence_antiping_patches))

    def _assert_patched_tree_invariants(self, staged_root: Path) -> None:
        cm = _read(staged_root / PATCH_TARGETS[0])
        self.assertIn("public static int colgramPeekCurrentTime(int account)", cm)
        self.assertIn("ConnectionsManager cm = Instance[account];", cm)

        lc = _read(staged_root / PATCH_TARGETS[1])
        for sym in (
            "ColgramConfig.isObservedLastSeenEnabled()",
            "ColgramObservedPresenceStore.isHiddenStatus(user.status.expires)",
            "user.status instanceof TLRPC.TL_userStatusRecently",
            "user.status instanceof TLRPC.TL_userStatusHidden",
            "ColgramObservedPresenceStore.formatRelativeMinutesOrDate(",
            "ColgramObservedPresenceStore.formatObservedSuffix(",
            "ConnectionsManager.colgramPeekCurrentTime(currentAccount)",
            "int colgramEffectiveOfflineSec = user.status.expires;",
        ):
            self.assertIn(sym, lc, f"LocaleController missing {sym}")

        mc = _read(staged_root / PATCH_TARGETS[2])
        for sym in (
            "colgramRecordObservedFromMessages(",
            "colgramRecordObservedFromReactions(",
            "colgramRecordObservedFromMessages(messagesRes.messages)",
            "colgramRecordObservedFromMessages(dialogsRes.messages)",
            "colgramRecordObservedFromMessages(res.new_messages)",
            "colgramRecordObservedFromReactions(update.reactions)",
            "Integer colgramPrivSec = onlinePrivacy.remove(uid);",
            "oldUser.status instanceof TLRPC.TL_userStatusOnline",
            "onlinePrivacy.containsKey(update.user_id)",
            "!UserObject.isService(user.id)",
            "return org.telegram.tgnet.ConnectionsManager.colgramPeekCurrentTime(currentAccount);",
        ):
            self.assertIn(sym, mc, f"MessagesController missing {sym}")
        self.assertTrue(
            "ColgramNativeColemailerBridge.preFilterIncomingMessagesWithChatsAndUsers(" in mc
            or "ColgramNativeColemailerBridge.preFilterIncomingMessagesWithChats(" in mc
            or "ColgramNativeColemailerBridge.preFilterIncomingMessages(" in mc,
            "MessagesController missing preFilterIncomingMessages* call",
        )
        self.assertTrue(
            "ColgramNativeColemailerBridge.preFilterIncomingMessagesWithChatsAndUsers(" in mc
            or "ColgramNativeColemailerBridge.preFilterIncomingMessagesWithChats(" in mc
            or "ColgramNativeColemailerBridge.preFilterIncomingMessageObjects(" in mc,
            "MessagesController missing preFilterIncomingMessagesWithChats / preFilterIncomingMessageObjects call",
        )
        # Regression lock (CG31): putUser & colgramSafeCurrentTimeSec MUST NOT call
        # getConnectionsManager().getCurrentTime() (triggers LocaleController <->
        # MessagesController <-> ConnectionsManager StackOverflowError on cold start).
        safe_time_fn = mc.split("private int colgramSafeCurrentTimeSec()", 1)[1].split("}", 1)[0]
        self.assertNotIn("getConnectionsManager()", safe_time_fn)
        put_user_body = mc.split("updateEmojiStatusUntilUpdate(user.id, user.emoji_status);", 1)[1].split(
            "public void putUsers(", 1
        )[0]
        self.assertNotIn("if (!user.bot && !user.support && !user.self && user.id > 0) {\n            int colgramPutNow", put_user_body)

        ms = _read(staged_root / PATCH_TARGETS[3])
        for sym in (
            "public int colgramLookupReplyIsSelfState(long dialogId, int msgId)",
            "SELECT out FROM messages_v2 WHERE uid = %d AND mid = %d LIMIT 1",
            "if (!message.out && message.mentioned)",
            "ColgramNativeColemailerBridge.interceptIncomingSpamPing(currentAccount, message);",
        ):
            self.assertIn(sym, ms, f"MessagesStorage missing {sym}")

        sc = _read(staged_root / PATCH_TARGETS[4])
        self.assertIn("updateStory.story instanceof TL_stories.TL_storyItem", sc)
        self.assertIn("int colgramStoryNow = org.telegram.tgnet.ConnectionsManager.colgramPeekCurrentTime(currentAccount);", sc)
        self.assertIn("int colgramViewNow = org.telegram.tgnet.ConnectionsManager.colgramPeekCurrentTime(currentAccount);", sc)
        self.assertIn("view.user_id, view.date, colgramViewNow", sc)
        self.assertNotIn("int colgramStoryNow = org.telegram.tgnet.ConnectionsManager.getInstance(", sc)
        self.assertNotIn("int colgramViewNow = org.telegram.tgnet.ConnectionsManager.getInstance(", sc)

        la = _read(staged_root / PATCH_TARGETS[5])
        self.assertIn("ColgramObservedPresenceStore.flushNow(ApplicationLoader.applicationContext);", la)

        pa = _read(staged_root / PATCH_TARGETS[6])
        self.assertIn("boolean colgramHasObservedLastSeen = user != null", pa)

    def _filter_cg65_superseded_misses(self, staged_root: Path, misses: list[str]) -> list[str]:
        mc_path = staged_root / PATCH_TARGETS[2]
        if not mc_path.is_file():
            return misses
        mc_txt = _read(mc_path)
        superseded = {
            "MessagesController.getChannelDifference seed observed presence & pre-filter mentions before UI dispatch (CG30) (MessagesController.java)": "COLGRAM_CG65_ANTIPING_CHDIFF_CHATS = 1",
            "MessagesController.getDifference seed observed presence & pre-filter mentions before UI dispatch (CG30) (MessagesController.java)": "COLGRAM_CG65_ANTIPING_DIFF_CHATS_CALL = 1",
            "MessagesController.processUpdateArray pre-filter edited messages for phantom/stealth mentions (CG30) (MessagesController.java)": "COLGRAM_CG65_ANTIPING_EDITING_CHATS = 1",
        }
        return [m for m in misses if not (m in superseded and superseded[m] in mc_txt)]

    def _run_two_pass_check(self, staged_root: Path, label: str, require_writes_p1: bool = True) -> None:
        misses1: list[str] = []
        writes1: list[str] = []
        cg30_presence_antiping_patches.apply_cg30_presence_antiping_patches(
            str(staged_root), patch_file_eol=_make_strict_eol_patcher(misses1, writes1)
        )
        misses1 = self._filter_cg65_superseded_misses(staged_root, misses1)
        self.assertEqual([], misses1, f"{label} Pass-1 misses: {misses1}")
        if require_writes_p1:
            self.assertGreater(len(writes1), 0, f"{label} Pass-1 should write at least one hunk")

        self._assert_patched_tree_invariants(staged_root)

        hashes_after_p1 = {rel: _sha256(staged_root / rel) for rel in PATCH_TARGETS}
        for rel in PATCH_TARGETS:
            _assert_uniform_eol(self, staged_root / rel)

        misses2: list[str] = []
        writes2: list[str] = []
        cg30_presence_antiping_patches.apply_cg30_presence_antiping_patches(
            str(staged_root), patch_file_eol=_make_strict_eol_patcher(misses2, writes2)
        )
        misses2 = self._filter_cg65_superseded_misses(staged_root, misses2)
        self.assertEqual([], misses2, f"{label} Pass-2 misses: {misses2}")
        self.assertEqual([], writes2, f"{label} Pass-2 must not rewrite anything: {writes2}")
        for rel in PATCH_TARGETS:
            self.assertEqual(hashes_after_p1[rel], _sha256(staged_root / rel), f"{label} SHA mismatch on {rel}")
            _assert_uniform_eol(self, staged_root / rel)

    def test_two_pass_idempotency_on_live_telegram_src(self):
        if not (TG_SRC / "TMessagesProj").is_dir():
            self.skipTest("Telegram-Src not available")
        with tempfile.TemporaryDirectory(prefix="cg30_pres_live_") as tmp:
            stage = Path(tmp)
            for rel in PATCH_TARGETS:
                src = TG_SRC / rel
                dst = stage / rel
                dst.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(src, dst)
            self._run_two_pass_check(stage, "live Telegram-Src", require_writes_p1=False)

    def _stage_pristine_f2908b14_plus_010(self, stage: Path) -> bool:
        if not TG_SRC.is_dir() or not CONSOLIDATED_PATCH.is_file():
            return False
        # Verify f2908b14 commit exists in Telegram-Src git repo
        chk = subprocess.run(
            ["git", "-C", str(TG_SRC), "cat-file", "-e", f"{PINNED_COMMIT}^{{commit}}"],
            capture_output=True,
            text=True,
        )
        if chk.returncode != 0:
            return False
        for rel in PATCH_TARGETS:
            show = subprocess.run(
                ["git", "-C", str(TG_SRC), "show", f"{PINNED_COMMIT}:{rel}"],
                capture_output=True,
            )
            if show.returncode != 0:
                return False
            dst = stage / rel
            dst.parent.mkdir(parents=True, exist_ok=True)
            dst.write_bytes(show.stdout)
        subprocess.run(["git", "-C", str(stage), "init", "-q"], check=True)
        # Apply only the consolidated patch hunks touching our staged files
        include_args = [f"--include={rel}" for rel in PATCH_TARGETS]
        ap = subprocess.run(
            ["git", "-C", str(stage), "apply", "--ignore-whitespace", "--whitespace=nowarn", *include_args, str(CONSOLIDATED_PATCH)],
            capture_output=True,
            text=True,
            errors="replace",
        )
        if ap.returncode != 0:
            raise AssertionError(f"git apply 010 failed on pristine stage: {ap.stderr}")
        return True

    def test_two_pass_idempotency_on_pristine_standalone_and_layered(self):
        # Mode A: pristine f2908b14 + 010 standalone
        with tempfile.TemporaryDirectory(prefix="cg30_pres_pristine_a_") as tmp_a:
            stage_a = Path(tmp_a)
            if not self._stage_pristine_f2908b14_plus_010(stage_a):
                self.skipTest("pristine f2908b14 + 010 not available")
            self._run_two_pass_check(stage_a, "pristine f2908b14+010 standalone")

        # Mode B: pristine f2908b14 + 010 + spam_storage_patches + cg24_sync_auth_patches -> cg30_presence_antiping_patches
        with tempfile.TemporaryDirectory(prefix="cg30_pres_pristine_b_") as tmp_b:
            stage_b = Path(tmp_b)
            self.assertTrue(self._stage_pristine_f2908b14_plus_010(stage_b))
            pre_misses: list[str] = []
            pre_writes: list[str] = []
            pre_eol = _make_strict_eol_patcher(pre_misses, pre_writes)
            spam_storage_patches.apply(str(stage_b), _make_noop_patch_file(), pre_eol)
            cg24_sync_auth_patches.apply(str(stage_b), _make_noop_patch_file(), pre_eol)
            self._run_two_pass_check(stage_b, "pristine f2908b14+010+spam+cg24 layered")


if __name__ == "__main__":
    unittest.main()
