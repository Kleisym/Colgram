# -*- coding: utf-8 -*-
"""Contract & 2-pass idempotency tests for CG13 Workstream C (Multi-Row Colored Inline Post Buttons)."""

import re
import shutil
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
CORE = ROOT / "colgram-core/src/main/java/org/colgram/core"
SCRIPTS = ROOT / "scripts"
TEMPLATES = SCRIPTS / "templates"
TG_SRC = ROOT / "Telegram-Src"
sys.path.insert(0, str(SCRIPTS))


def _eol_patch_fn(filepath: str, target: str, replacement: str, description: str = "") -> bool:
    p = Path(filepath)
    if not p.is_file():
        raise AssertionError(f"Missing target file for {description}: {filepath}")
    raw = p.read_bytes().decode("utf-8", errors="ignore")
    eol = "\r\n" if "\r\n" in raw else "\n"
    norm = raw.replace("\r\n", "\n")
    t_norm = target.replace("\r\n", "\n")
    r_norm = replacement.replace("\r\n", "\n")
    if r_norm in norm:
        return True
    if t_norm not in norm:
        raise AssertionError(f"Anchor not found for [{description}] in {filepath}")
    updated = norm.replace(t_norm, r_norm, 1).replace("\n", eol)
    p.write_bytes(updated.encode("utf-8"))
    return True


def _noop_patch_fn(*_args, **_kwargs):
    return True


def _strip_java_comments(src: str) -> str:
    no_block = re.sub(r"/\*.*?\*/", "", src, flags=re.S)
    return re.sub(r"//[^\n]*", "", no_block)


def _strip_python_comments_and_docstrings(src: str) -> str:
    no_doc = re.sub(r'""".*?"""', "", src, flags=re.S)
    return re.sub(r"#[^\n]*", "", no_doc)


class PostButtonsContractsTests(unittest.TestCase):
    def test_pure_jvm_core_classes_have_no_org_json_or_android_deps(self):
        for name in ("ColgramPostButtonsModel.java", "ColgramBotApiPayload.java"):
            src = _strip_java_comments((CORE / name).read_text(encoding="utf-8"))
            self.assertNotIn("org.json", src, f"{name} must NOT depend on org.json")
            self.assertNotIn("android.", src, f"{name} must NOT depend on android.*")
            self.assertNotIn("java.util.Base64", src, f"{name} must stay Android API 24 compatible")

    def test_security_and_koliti_split_contracts(self):
        client = _strip_java_comments((CORE / "ColgramBotApiClient.java").read_text(encoding="utf-8"))
        for forbidden in ("viaConfiguredRelay", "pickRelayProxy", "getVerifiedPool", "getReachableRelays"):
            self.assertNotIn(forbidden, client, f"BotApiClient must never route tokens via {forbidden}")
        for required in (
            "ColgramDpiBypass.isBound()",
            "ColgramProxyManager.getCurrentActiveProxy()",
            "ColgramEndpoints.frontProxy()",
            "ColgramDohResolver.resolveOrNull(",
            "ColgramPinnedConnection.create(",
            "ColgramConfig.isMaxAnonymityEnabled()",
            "ColgramConfig.isStrictProxySecurityEnabled()",
            "setInstanceFollowRedirects(false)",
            "setChunkedStreamingMode(",
            "redactBotToken(",
        ):
            self.assertIn(required, client)

        store = _strip_java_comments((CORE / "ColgramPostButtonsStore.java").read_text(encoding="utf-8"))
        self.assertIn("AndroidKeyStore", store)
        self.assertIn("ColgramCryptoVault.encryptWithAad", store)
        self.assertIn("colgram_post_bot_vault_key", store)
        self.assertNotIn("java.util.Base64", store)

        bridge = _strip_java_comments((TEMPLATES / "ColgramPostButtonsBridge.java").read_text(encoding="utf-8"))
        self.assertIn("style.flags |= TLObject.FLAG_3;", bridge)
        self.assertIn("btn.flags |= TLObject.FLAG_10;", bridge)
        self.assertIn("TL_replyInlineMarkup", bridge)
        self.assertIn("TL_keyboard.TL_keyboardInlineButtonRow", bridge)
        self.assertIn("TL_keyboard.TL_keyboardInlineButton", bridge)
        self.assertIn("TL_messages_editMessage", bridge)
        self.assertIn("ColgramBotChatIdPolicy.resolveChatIds", bridge)
        for koliti_sym in ("ColgramAi", "ColgramKoliti", "ColgramNativeLlama"):
            self.assertNotIn(koliti_sym, bridge)

        sheet = _strip_java_comments((TEMPLATES / "ColgramPostButtonsSheet.java").read_text(encoding="utf-8"))
        self.assertIn("if (ColgramBuildFlags.KOLITI_ENABLED)", sheet)
        self.assertIn("ColgramGlobalOrbController.pushModalSuppression()", sheet)
        self.assertIn("ColgramGlobalOrbController.popModalSuppression()", sheet)
        self.assertIn("ColgramAeroStyler.Palette", sheet)
        self.assertIn("ColgramThemePolicy.contrastInkOn", sheet)
        self.assertNotIn("Toast.makeText(", sheet)
        for koliti_sym in ("ColgramAiActivity", "ColgramAiSheet", "ColgramAiOrbView", "ColgramAiEngine", "ColgramKoliti"):
            self.assertNotIn(koliti_sym, sheet)

    def test_patcher_scopes_only_three_files_never_chat_attach_alert(self):
        patcher_src = _strip_python_comments_and_docstrings((SCRIPTS / "post_buttons_patches.py").read_text(encoding="utf-8"))
        self.assertNotIn("ChatAttachAlert", patcher_src)
        self.assertIn("SendMessagesHelper.java", patcher_src)
        self.assertIn("ChatActivityEnterView.java", patcher_src)
        self.assertIn("ChatActivity.java", patcher_src)

    def test_two_pass_idempotency_on_temp_copy_of_real_telegram_src(self):
        if not TG_SRC.is_dir():
            self.skipTest("Telegram-Src not present")
        import post_buttons_patches as pbp

        rel_targets = (
            "TMessagesProj/src/main/java/org/telegram/messenger/SendMessagesHelper.java",
            "TMessagesProj/src/main/java/org/telegram/ui/Components/ChatActivityEnterView.java",
            "TMessagesProj/src/main/java/org/telegram/ui/ChatActivity.java",
        )
        with tempfile.TemporaryDirectory(prefix="colgram-pb-test-") as tmp:
            tmp_repo = Path(tmp) / "Telegram-Src"
            orig_eols = {}
            for rel in rel_targets:
                src = TG_SRC / rel
                dst = tmp_repo / rel
                dst.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(src, dst)
                raw = src.read_bytes()
                orig_eols[rel] = ("\r\n" in raw.decode("utf-8", errors="ignore"))

            # Pass 1
            pbp.apply(str(tmp_repo), _noop_patch_fn, _eol_patch_fn)
            pass1 = {rel: (tmp_repo / rel).read_bytes() for rel in rel_targets}

            smh = pass1[rel_targets[0]].decode("utf-8")
            self.assertEqual(smh.count("reqSend.flags |= 4;"), 2)
            self.assertIn("request.flags |= 4;", smh)
            self.assertIn("getUserConfig().getCurrentUser().bot", smh)
            self.assertIn("params != null ? params.get(\"bot\") : null", smh)
            self.assertIn("consumeBotPendingMediaMarkup(currentAccount, peer)", smh)

            enter = pass1[rel_targets[1]].decode("utf-8")
            self.assertIn("colgramPostButtonsBadge", enter)
            self.assertIn("colgramUpdatePostButtonsBadge()", enter)
            self.assertIn("colgramSendTextWithPendingButtons(", enter)
            self.assertIn("takeDraftMarkupForBot(currentAccount, dialog_id)", enter)
            self.assertIn("R.drawable.msg_mini_customize", enter)

            chat = pass1[rel_targets[2]].decode("utf-8")
            self.assertIn("COLGRAM_REQ_PICK_POST_MEDIA = 9744;", chat)
            self.assertIn("colgram_post_buttons = 195;", chat)
            self.assertIn("ColgramPostButtonsSheet.detachForChat(this);", chat)
            self.assertIn("options.add(9992);", chat)
            self.assertIn("if (option == 9992)", chat)
            self.assertIn("ColgramPostButtonsSheet.handleActivityResult(", chat)

            # Pass 2 must be byte-for-byte identical (strict 2-pass idempotency)
            pbp.apply(str(tmp_repo), _noop_patch_fn, _eol_patch_fn)
            pass2 = {rel: (tmp_repo / rel).read_bytes() for rel in rel_targets}
            for rel in rel_targets:
                self.assertEqual(pass1[rel], pass2[rel], f"Pass 2 mutated {rel}")
                text2 = pass2[rel].decode("utf-8")
                if orig_eols[rel]:
                    self.assertNotIn("\n", text2.replace("\r\n", ""), f"Bare LF introduced in CRLF file {rel}")
                else:
                    self.assertNotIn("\r\n", text2, f"CRLF introduced in LF file {rel}")


if __name__ == "__main__":
    unittest.main()
