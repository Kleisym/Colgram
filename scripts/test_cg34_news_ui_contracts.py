#!/usr/bin/env python3
"""
CG34 News Feed ("Новости") native Telegram redesign contract tests.

Verifies:
1. Pure uniform EOL (CRLF on Windows matching CG24 NewsFeed policy) and fast javac syntax check.
2. Native Telegram Blur3 / Liquid Glass integration (getGlassSource, DownscaleScrollableNoiseSuppressor,
   BlurredBackgroundSourceRenderNode, ViewGroupPartRenderer, actionBar.setDrawBlurBackground,
   actionBar.setAdaptiveBackground).
3. Balanced per-channel SQLite query (no global WHERE uid IN single-channel starvation),
   round-robin network refresh, and endless scroll pagination.
4. Native Telegram post cards: grouped_id album collage, MessageObject.addEntitiesToText rich text,
   real BackupImageView media previews + stripped thumb placeholder, pooled reaction pills,
   comments/views/share footer actions, zero per-bind GradientDrawable allocations in FeedPostCard.bind,
   and stable adapter IDs.
5. Scroll-preserving horizontal RecyclerListView channel filter strip with mini-avatars (no 18-channel
   truncation and no chipsContainer.removeAllViews() scroll reset) + ActionBar search.
6. Preserved CG24/CG25 safety contracts (no forbidden tokens, no empty-channel network refresh spam).
"""
from __future__ import annotations

import os
import pathlib
import subprocess
import sys
import unittest

REPO_ROOT = pathlib.Path(__file__).resolve().parent.parent
SCRIPTS_DIR = REPO_ROOT / "scripts"
NEWS_FILE = SCRIPTS_DIR / "templates" / "ColgramNewsFeedActivity.java"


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


class TestCg34NewsUiContracts(unittest.TestCase):
    def test_01_eol_and_java_syntax(self):
        self.assertTrue(NEWS_FILE.is_file(), f"missing {NEWS_FILE}")
        raw = NEWS_FILE.read_bytes()
        crlf = raw.count(b"\r\n")
        lf_only = raw.count(b"\n") - crlf
        self.assertTrue(crlf == 0 or lf_only == 0, f"Mixed EOL in {NEWS_FILE.name}: crlf={crlf}, lf_only={lf_only}")
        if os.name == "nt":
            self.assertGreater(crlf, 0, f"{NEWS_FILE.name} must be pure CRLF on Windows")
            self.assertEqual(0, lf_only, f"{NEWS_FILE.name} must not contain bare LF")

        check_script = SCRIPTS_DIR / "colgram-check.py"
        if check_script.is_file():
            proc = subprocess.run(
                [sys.executable, "-B", str(check_script), "--syntax", str(NEWS_FILE)],
                cwd=str(REPO_ROOT),
                capture_output=True,
                text=True,
            )
            self.assertEqual(
                proc.returncode,
                0,
                f"colgram-check syntax failed:\nSTDOUT:\n{proc.stdout}\nSTDERR:\n{proc.stderr}",
            )

    def test_02_liquid_glass_blur3_and_actionbar_parity(self):
        src = NEWS_FILE.read_text(encoding="utf-8")
        for sym in (
            "public BlurredBackgroundSourceRenderNode getGlassSource()",
            "DownscaleScrollableNoiseSuppressor",
            "BlurredBackgroundSourceRenderNode",
            "ViewGroupPartRenderer",
            "SizeNotifierFrameLayout",
            "blur3_InvalidateBlur()",
            "actionBar.setDrawBlurBackground(rootContainer);",
            "actionBar.setAdaptiveBackground(listView);",
            "drawBlurRect(",
        ):
            self.assertIn(sym, src, f"missing native Liquid Glass symbol: {sym}")

    def test_03_balanced_query_album_grouping_and_pagination(self):
        src = NEWS_FILE.read_text(encoding="utf-8")
        # No global WHERE uid IN (...) single-channel starvation query
        self.assertNotIn("WHERE uid IN (", src, "global WHERE uid IN (...) query causes single-channel starvation")
        for sym in (
            "CACHED_PER_CHANNEL",
            "WHERE uid = ",
            "networkRoundRobinOffset",
            "loadOlderPageFromNetwork()",
            "groupedId",
            "mergeWith(FeedPost other)",
            "MAX_COLLAGE_ITEMS",
        ):
            self.assertIn(sym, src, f"missing balanced feed/album symbol: {sym}")

    def test_04_native_post_card_rich_text_media_and_zero_bind_alloc(self):
        src = NEWS_FILE.read_text(encoding="utf-8")
        for sym in (
            "MessageObject.addEntitiesToText(",
            "decodeStrippedThumb(",
            "ImageLoader.getStrippedPhotoBitmap(",
            "ImageLocation.getForPhoto(",
            "ImageLocation.getForDocument(",
            "MAX_REACTION_PILLS",
            "R.drawable.msg_discuss",
            "R.drawable.msg_views",
            "R.drawable.msg_forward",
            "R.drawable.ic_action_play",
            "adapter.setHasStableIds(true);",
            "expandedPostIds",
        ):
            self.assertIn(sym, src, f"missing Telegram post card symbol: {sym}")

        # Must not flatten newlines with replaceAll("\\s+", " ") or show raw bracket badges
        self.assertNotIn('replaceAll("\\\\s+", " ")', src, "must preserve paragraph line breaks")
        self.assertNotIn('bodyTv.setText("[" + post.mediaBadge + "]")', src, "must not render raw bracket media badges")

        # Zero per-bind GradientDrawable allocations inside FeedPostCard.bind
        bind_fn = _extract_method(src, "void bind(FeedPost post, TLRPC.Chat chat, ColgramAeroStyler.Palette pal, boolean expanded)")
        self.assertNotIn("new GradientDrawable()", bind_fn, "FeedPostCard.bind must reuse cached drawables (0 alloc per bind)")

    def test_05_scroll_preserving_channel_strip_search_and_safety(self):
        src = NEWS_FILE.read_text(encoding="utf-8")
        self.assertNotIn("chipsContainer.removeAllViews()", src, "must not rebuild/reset horizontal channel scroll on tap")
        self.assertNotIn("Math.min(18,", src, "must not truncate channel strip at 18 channels")
        for sym in (
            "class ChannelStripAdapter extends RecyclerListView.SelectionAdapter",
            "channelStripAdapter.setHasStableIds(true);",
            "ID_SEARCH",
            "R.drawable.msg_search",
            "if (!channels.isEmpty() && TextUtils.isEmpty(searchQuery))",
        ):
            self.assertIn(sym, src, f"missing channel strip / search / empty-tap safety symbol: {sym}")

        for forbidden in ("Toast.makeText", "AlertDialog.Builder", "ColgramAi", "ColgramKoliti", "Лента обновлена", "Feed refreshed"):
            self.assertNotIn(forbidden, src, f"forbidden token in ColgramNewsFeedActivity: {forbidden}")


if __name__ == "__main__":
    unittest.main(verbosity=2)
