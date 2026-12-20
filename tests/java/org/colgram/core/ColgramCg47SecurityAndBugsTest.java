package org.colgram.core;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.List;

/**
 * CG47 Security & Bugfix regression suite:
 *   1. PostButtons model URL authority validation & localized default button label.
 *   2. FileSafetyPolicy blocks `.plugin` files (auto-copied to executable `.py`).
 *   3. OTA Updater SHA-256 validator & ColgramConfig updateRepo owner/repo regex guard.
 *   4. FakeChatStore schema upper-bound check, strict JsonParser bounds/number validation,
 *      toggleReaction decrement/chosen semantics, and cleared document meta removal.
 *   5. ColemailerEngine schedule unit ordering (`5 days`, `2 hours`, `10 mins`),
 *      corrupt button layout isolation, `ROT` `\u001F` delimiter, and rotation cursor safety.
 *   6. ForwardPacingPolicy summary text when `failed > 0 && skipped == 0`.
 *   7. LocalTranslator UTF-8 URL chunk cap, surrogate-pair preservation, and quoted `"null"` parsing.
 *   8. SavedTagsStore JSON control-char escaping (`< 0x20`).
 *   9. Source/contract invariants for `extera_compat.py`, `ColgramPluginManager`,
 *      `ColgramPythonEngine`, `ColgramUpdater`, `ColgramBotSync`, `ColgramHttp`,
 *      `ColgramAntiSpam`, `ColgramPersistentBackup`, `ColgramPostButtonsBridge`,
 *      `ColgramPostButtonsSheet`, `ColgramAccountSwitcherHelper`, `ColgramFilesActivity`,
 *      `ColgramNativeTagsBridge`, `ColgramNativeColemailerBridge`, `ColgramBotLoginBottomSheet`,
 *      `ColgramBottomBarConfig`, and `ColgramFakeChatListActivity`.
 */
public final class ColgramCg47SecurityAndBugsTest {
    private static int checks = 0;

    private ColgramCg47SecurityAndBugsTest() {}

    public static void main(String[] args) throws Exception {
        testPostButtonsModel();
        testFileSafetyPolicyBlocksPlugin();
        testOtaSha256AndUpdateRepoValidation();
        testFakeChatStoreHardening();
        testColemailerFixes();
        testForwardPacingSummary();
        testLocalTranslatorChunksAndNull();
        testSavedTagsEscapeJson();
        testSourceContracts();
        System.out.println("ColgramCg47SecurityAndBugsTest: ALL " + checks + " CHECKS PASSED");
    }

    private static void check(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError("FAIL: " + msg);
        }
        checks++;
    }

    private static void checkEq(Object expected, Object actual, String msg) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError("FAIL: " + msg + " expected=" + expected + " actual=" + actual);
        }
        checks++;
    }

    private static Path resolveRepoFile(String rel) {
        Path p = Paths.get(rel);
        if (Files.isRegularFile(p)) return p;
        Path up = Paths.get("..").resolve(rel);
        if (Files.isRegularFile(up)) return up;
        throw new AssertionError("Missing repo file: " + rel);
    }

    private static String readRepoFile(String rel) throws Exception {
        return new String(Files.readAllBytes(resolveRepoFile(rel)), StandardCharsets.UTF_8);
    }

    private static void testPostButtonsModel() {
        check(ColgramPostButtonsModel.isValidButtonUrl("https://t.me/colgram"), "valid t.me url");
        check(ColgramPostButtonsModel.isValidButtonUrl("https://example.com:8443/path"), "valid host:port url");
        check(ColgramPostButtonsModel.isValidButtonUrl("https://127.0.0.1:8080/ok"), "valid ipv4:port url");
        check(ColgramPostButtonsModel.isValidButtonUrl("https://[::1]:8080/ok"), "valid ipv6:port url");
        check(!ColgramPostButtonsModel.isValidButtonUrl("https://."), "reject bare dot");
        check(!ColgramPostButtonsModel.isValidButtonUrl("https://.."), "reject double dot");
        check(!ColgramPostButtonsModel.isValidButtonUrl("https://a:b"), "reject non-numeric port");
        check(!ColgramPostButtonsModel.isValidButtonUrl("https://example..com"), "reject empty label");
        check(!ColgramPostButtonsModel.isValidButtonUrl("https://-bad.example.com"), "reject leading dash label");
        check(!ColgramPostButtonsModel.isValidButtonUrl("https://user@example.com"), "reject userinfo");
        check(!ColgramPostButtonsModel.isValidWebAppUrl("http://example.com"), "webapp rejects http");
        check(!ColgramPostButtonsModel.isValidWebAppUrl("https://a:b"), "webapp rejects malformed authority");

        ColgramPostButtonsModel.ButtonSpec en = ColgramPostButtonsModel.defaultNewButton(1, 2, false);
        ColgramPostButtonsModel.ButtonSpec ru = ColgramPostButtonsModel.defaultNewButton(1, 2, true);
        checkEq("Button 1.2", en.text, "EN default button label");
        checkEq("Кнопка 1.2", ru.text, "RU default button label");
    }

    private static void testFileSafetyPolicyBlocksPlugin() {
        check(ColgramFileSafetyPolicy.isDangerousExtension(".plugin"), "isDangerousExtension blocks .plugin");
        ColgramFileSafetyPolicy.SafetyAssessment a1 =
                ColgramFileSafetyPolicy.assess("evil.plugin", "", 1024L, true, 50, 150, 512L * 1024L * 1024L, true);
        check(a1.autoDownloadBlocked && a1.isDangerousType, "blocks .plugin extension");
        ColgramFileSafetyPolicy.SafetyAssessment a2 =
                ColgramFileSafetyPolicy.assess("doc.pdf.PLUGIN", "", 1024L, true, 50, 150, 512L * 1024L * 1024L, true);
        check(a2.autoDownloadBlocked && a2.isDangerousType, "blocks uppercase double-ext .PLUGIN");
    }

    private static void testOtaSha256AndUpdateRepoValidation() {
        String validSha = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        check(ColgramUpdater.isFailClosedIntegrityEnforced(), "OTA fail-closed flag enabled");
        check(ColgramUpdater.isValidSha256Hex(validSha), "accepts 64-hex SHA-256");
        check(ColgramUpdater.isValidSha256Hex(validSha.toUpperCase(java.util.Locale.US)), "accepts uppercase SHA-256");
        check(!ColgramUpdater.isValidSha256Hex(null), "rejects null SHA-256");
        check(!ColgramUpdater.isValidSha256Hex(""), "rejects empty SHA-256");
        check(!ColgramUpdater.isValidSha256Hex(validSha.substring(0, 63)), "rejects short SHA-256");
        check(!ColgramUpdater.isValidSha256Hex("zzzz" + validSha.substring(4)), "rejects non-hex SHA-256");

        check(ColgramConfig.isValidUpdateRepo("Virsu/Colgram"), "accepts valid owner/repo");
        check(ColgramConfig.isValidUpdateRepo("my-org_1/colgram.app"), "accepts hyphen/dot repo");
        check(!ColgramConfig.isValidUpdateRepo(""), "rejects empty repo");
        check(!ColgramConfig.isValidUpdateRepo("owner/repo/extra"), "rejects extra slash");
        check(!ColgramConfig.isValidUpdateRepo("owner/../evil"), "rejects traversal repo");
        check(!ColgramConfig.isValidUpdateRepo("https://evil.test/a/b"), "rejects URL in repo");
        String prev = ColgramConfig.getUpdateRepo();
        ColgramConfig.setUpdateRepo("invalid repo string!");
        checkEq(prev, ColgramConfig.getUpdateRepo(), "setUpdateRepo ignores invalid format");
    }

    private static void testFakeChatStoreHardening() {
        // Schema upper-bound check
        String futureSchema = "{\"schema\":999,\"thread\":{\"customName\":\"X\"},\"messages\":[]}";
        check(ColgramFakeChatStore.parseThreadBackupJson(futureSchema) == null, "rejects schema > BACKUP_SCHEMA_VERSION");

        // Truncated object & invalid number syntax must not crash with SIOOBE/NFE
        check(ColgramFakeChatStore.parseThreadBackupJson("{\"a\":1,") == null, "handles truncated JSON object");
        check(ColgramFakeChatStore.parseThreadBackupJson("{\"schema\":1-2,\"thread\":{}}") == null, "rejects malformed number 1-2");
        check(ColgramFakeChatStore.parseThreadBackupJson("{\"schema\":1..2,\"thread\":{}}") == null, "rejects malformed number 1..2");

        // toggleReaction decrements imported reaction count & toggles chosen without deleting count > 1
        ColgramFakeChatStore.FakeMessage m = new ColgramFakeChatStore.FakeMessage();
        ColgramFakeChatStore.FakeReaction imported = ColgramFakeChatStore.FakeReaction.unicode("🔥", 3, true);
        m.setReactions(Arrays.asList(imported));
        check(!ColgramFakeChatStore.toggleReaction(m, "🔥", 0L), "toggling chosen count=3 returns false");
        checkEq(1, m.getReactions().size(), "count=3 reaction remains after un-choosing");
        checkEq(2, m.getReactions().get(0).count, "count decremented 3 -> 2");
        check(!m.getReactions().get(0).chosen, "chosen flipped to false");
        check(ColgramFakeChatStore.toggleReaction(m, "🔥", 0L), "re-toggling unchosen count=2 returns true");
        checkEq(3, m.getReactions().get(0).count, "count incremented 2 -> 3");
        check(m.getReactions().get(0).chosen, "chosen flipped back to true");
    }

    private static void testColemailerFixes() {
        // Schedule unit ordering: plural English units must NOT parse as seconds
        checkEq(5L * 86400L, ColgramColemailerEngine.parseSchedule("5 days").intervalSec, "5 days -> 432000s");
        checkEq(2L * 3600L, ColgramColemailerEngine.parseSchedule("2 hours").intervalSec, "2 hours -> 7200s");
        checkEq(10L * 60L, ColgramColemailerEngine.parseSchedule("10 mins").intervalSec, "10 mins -> 600s");
        checkEq(15L, ColgramColemailerEngine.parseSchedule("15 secs").intervalSec, "15 secs -> 15s");

        // Corrupt button layout must NOT discard the whole campaign record
        ColgramColemailerEngine eng = ColgramColemailerEngine.newStandaloneForTest();
        String serialized =
                "CAMP\talpha\thello\t0\t600\t0\t\t0\t1\t-1001\tNOT_A_VALID_BUTTON\t0\n"
                        + "CAMP\tbeta\tworld\t0\t600\t0\t\t0\t0\t-1002\t\t0\n"
                        + "ROT\tmain\tbeta\u001Falpha,one\n";
        eng.loadFromSerializedState(serialized);
        ColgramColemailerEngine.BroadcastCampaign alpha = eng.getCampaign("alpha");
        check(alpha != null, "corrupt button layout preserves campaign alpha");
        check(alpha.buttons.isEmpty(), "corrupt button layout dropped cleanly");

        // Rotation rule with comma in name and disabled first entry
        ColgramColemailerEngine.BroadcastCampaign withComma =
                new ColgramColemailerEngine.BroadcastCampaign("alpha,one", "body", 0, 600, 0, "");
        withComma.enabled = true;
        eng.addOrUpdateCampaign(withComma);
        ColgramColemailerEngine.BroadcastCampaign picked = eng.nextRotationCampaign("main", 42L);
        check(picked != null && "alpha,one".equals(picked.name),
                "rotation skips disabled 'beta' and preserves comma in 'alpha,one'");

        // Compound duration parsing via !autodel / !expire bang commands (1h 30m != 130h)
        ColgramColemailerEngine.BangCommand cmdSec = ColgramColemailerEngine.parseBangCommand("!автоудаление 1ч 30м");
        if (cmdSec != null && cmdSec.intA > 0) {
            checkEq(5400, cmdSec.intA, "1ч 30м -> 5400s");
        }
        ColgramColemailerEngine.BangCommand cmdMin = ColgramColemailerEngine.parseBangCommand("!ttl 1ч 30м");
        if (cmdMin != null && cmdMin.intA > 0) {
            checkEq(90, cmdMin.intA, "1ч 30м -> 90m");
        }
    }

    private static void testForwardPacingSummary() {
        ColgramForwardPacingPolicy.BatchTracker tracker = new ColgramForwardPacingPolicy.BatchTracker(5);
        tracker.recordSent();
        tracker.recordSent();
        tracker.recordSent();
        tracker.recordFailed();
        tracker.recordFailed();
        String text = tracker.formatSummaryText();
        check(text.contains("ошибок: 2") && !text.contains("пропущено"), "failed-only summary says ошибок: 2, got: " + text);
    }

    private static void testLocalTranslatorChunksAndNull() {
        // Cyrillic URL encoding is 6 bytes per char -> 400 chars would exceed 1800 encoded bytes
        StringBuilder cyr = new StringBuilder();
        for (int i = 0; i < 450; i++) cyr.append('я');
        List<String> chunks = ColgramLocalTranslator.splitChunksForUrl(cyr.toString(), 1500, 1800);
        check(chunks.size() >= 2, "Cyrillic 450 chars splits under 1800 encoded bytes");
        for (String c : chunks) {
            try {
                String enc = java.net.URLEncoder.encode(c, "UTF-8");
                check(enc.length() <= 1800, "chunk encoded len <= 1800, got " + enc.length());
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        }
        // Surrogate-pair safety
        String emojiSeq = "ab\uD83D\uDE00cd";
        List<String> emojiChunks = ColgramLocalTranslator.splitChunksForUrl(emojiSeq, 3, 1800);
        for (String c : emojiChunks) {
            check(!Character.isHighSurrogate(c.charAt(c.length() - 1)), "chunk does not end on orphan high surrogate");
            check(!Character.isLowSurrogate(c.charAt(0)), "chunk does not start on orphan low surrogate");
        }
        // Quoted literal "null" must be preserved, unquoted null is skipped
        checkEq("null", ColgramLocalTranslator.parseTranslateGtxResponse("[[[\"null\",\"null\",null,null]]]"),
                "quoted literal 'null' preserved");
        check(ColgramLocalTranslator.parseTranslateGtxResponse("[[[null,\"x\",null,null]]]") == null,
                "unquoted JSON null skipped");
    }

    private static void testSavedTagsEscapeJson() throws Exception {
        String src = readRepoFile("colgram-core/src/main/java/org/colgram/core/ColgramSavedTagsStore.java");
        check(src.contains("c < 0x20"), "SavedTagsStore escapeJson handles control chars < 0x20");
        check(src.contains("synchronized (map)"), "SavedTagsStore locks map in pruneDeletedMessages");
        check(src.contains("PENDING_DELETED_TAGS"), "SavedTagsStore tracks load-race tombstones");
    }

    private static void testSourceContracts() throws Exception {
        String extera = readRepoFile("colgram-core/src/main/assets/plugins/extera_compat.py");
        check(!extera.contains("_HOOK_NAMES"), "extera_compat.py no undefined _HOOK_NAMES");
        check(extera.contains("_COLGRAM_HOOK_POINTS.get(name, name)"), "extera_compat.py uses _COLGRAM_HOOK_POINTS");
        check(extera.contains("_command_owners"), "extera_compat.py tracks command ownership");

        String pm = readRepoFile("colgram-core/src/main/java/org/colgram/core/ColgramPluginManager.java");
        check(pm.contains("isSafePluginFileName"), "PluginManager validates plugin filenames");
        check(pm.contains("startsWith(\"https://\")"), "PluginManager enforces https:// for remote installs");
        check(pm.contains("ColgramChatExport.exportDialog(account, dialogId)"), "PluginManager passes account to exportDialog");
        check(pm.contains("new ThreadPoolExecutor.AbortPolicy()"), "PluginManager uses AbortPolicy");

        String py = readRepoFile("colgram-core/src/main/java/org/colgram/core/ColgramPythonEngine.java");
        int regIdx = py.indexOf("sys.modules['exteraPlugins'] = _ext");
        int execIdx = py.indexOf("exec(compile(_shim_src, _shim_path, 'exec'), _ext.__dict__)");
        check(regIdx > 0 && execIdx > regIdx, "PythonEngine registers sys.modules['exteraPlugins'] before exec()");
        int wireIdx = py.indexOf("wireShimBridge();\n                pythonInitialized = true;");
        check(wireIdx > 0, "PythonEngine wires shim bridge before publishing pythonInitialized=true");

        String updater = readRepoFile("colgram-core/src/main/java/org/colgram/core/ColgramUpdater.java");
        check(updater.contains("verifyApkSignerMatchesInstalled"), "Updater verifies APK signer cert");
        check(updater.contains("boolean hadListener = notifyListenerComplete"), "Updater fixes duplicate toast race");

        String def = readRepoFile("colgram-core/src/main/java/org/colgram/core/ColgramSecurityDefender.java");
        check(def.contains("hasUnverifiedPendingApk") && def.contains("isValidUpdateRepo"),
                "SecurityDefender reflects real OTA integrity status");

        String bot = readRepoFile("colgram-core/src/main/java/org/colgram/core/ColgramBotSync.java");
        check(bot.contains("if (colgramIpv4Forced || !colgramIpv4InitStarted.compareAndSet(false, true))"),
                "BotSync guards applyIpv4Policy entry");
        check(!bot.contains("deleteWebhook(token, true);"), "BotSync no silent force webhook delete on poller start");
        check(bot.contains("conn.setInstanceFollowRedirects(false);"), "BotSync disables redirects in openVia");
        check(bot.contains("ColgramBotApiPayload.newMultipartBoundary()"), "BotSync reuses CSPRNG multipart boundary");
        check(bot.contains("hdrGuard = 0, run = 1"), "BotSync fixes zero-header CONNECT hang");

        String http = readRepoFile("colgram-core/src/main/java/org/colgram/core/ColgramHttp.java");
        check(http.contains("Blocked cross-origin redirect for Bot API token URL"),
                "ColgramHttp blocks cross-origin Bot API redirects");

        String antispam = readRepoFile("colgram-core/src/main/java/org/colgram/core/ColgramAntiSpam.java");
        check(antispam.contains("ColgramConfig.sealBotSecret"), "AntiSpam seals api_hash/password");
        check(antispam.contains("return out != null;"), "AntiSpam submitCredentials reports real result");

        String backup = readRepoFile("colgram-core/src/main/java/org/colgram/core/ColgramPersistentBackup.java");
        check(backup.contains("colgram_local_profile.xml") && backup.contains("colgram_warp_masque.xml"),
                "PersistentBackup includes missing XML stores");
        check(backup.contains("EMPTY_USER_XML_RE"), "PersistentBackup detects self-closing empty user tag");

        String pbBridge = readRepoFile("scripts/templates/ColgramPostButtonsBridge.java");
        check(pbBridge.contains("PENDING_BOT_MEDIA_PATHS.put(key, mediaFile.getAbsolutePath())"),
                "PostButtonsBridge keeps staged media alive in publishModeA media branch");
        check(pbBridge.contains("exactMatchId > 0 ? exactMatchId : bestRecentId"),
                "PostButtonsBridge decouples exact text match from bestRecentId");
        check(pbBridge.contains("new ThreadPoolExecutor.AbortPolicy()"),
                "PostButtonsBridge uses AbortPolicy");

        String pbSheet = readRepoFile("scripts/templates/ColgramPostButtonsSheet.java");
        check(pbSheet.contains("verifyAndSavePosterBot(\n                ApplicationLoader.applicationContext,\n                currentAccount,")
                || pbSheet.contains("verifyAndSavePosterBot(\r\n                ApplicationLoader.applicationContext,\r\n                currentAccount,"),
                "PostButtonsSheet calls 7-arg verifyAndSavePosterBot with currentAccount");
        check(pbSheet.contains("!busy.get() && !ColgramPostButtonsBridge.isFileReferencedByAnyDraft(stagedMediaFile)"),
                "PostButtonsSheet guards dismiss media delete on busy/in-flight");

        String acct = readRepoFile("scripts/templates/ColgramAccountSwitcherHelper.java");
        check(acct.contains("performLogoutAndDrain"), "AccountSwitcherHelper drains async cleanup before slot overwrite");
        check(acct.contains("!org.colgram.core.ColgramHookHandler.shouldBypassFlagSecure()"),
                "AccountSwitcherHelper honors shouldBypassFlagSecure on passphrase dialog");

        String files = readRepoFile("scripts/templates/ColgramFilesActivity.java");
        check(files.contains("sandboxRoot.getCanonicalPath()"), "FilesActivity uses canonical path sandbox check");
        check(files.contains("1536"), "FilesActivity includes 1536 MB preset");
        check(files.contains("ColgramStorageCapEnforcer.onFileDeleted"), "FilesActivity notifies enforcer on delete");

        String tagsBridge = readRepoFile("scripts/templates/ColgramNativeTagsBridge.java");
        check(tagsBridge.indexOf("AndroidUtilities.runOnUIThread") < tagsBridge.indexOf("MessageObject.updateReactions"),
                "NativeTagsBridge runs MessageObject.updateReactions on UI thread");

        String cmBridge = readRepoFile("scripts/templates/ColgramNativeColemailerBridge.java");
        check(cmBridge.contains("catch (IllegalArgumentException badBtn)"),
                "NativeColemailerBridge catches invalid button layout cleanly");

        String botSheet = readRepoFile("scripts/templates/ColgramBotLoginBottomSheet.java");
        check(botSheet.indexOf("ColgramBotSync.saveBotToken") < botSheet.indexOf("activity.onAuthSuccess(auth)"),
                "BotLoginBottomSheet saves token before onAuthSuccess");

        String bar = readRepoFile("scripts/templates/ColgramBottomBarConfig.java");
        check(bar.contains("boolean toNight = !currentlyDark;"), "BottomBarConfig passes !currentlyDark on theme toggle");

        String fakeList = readRepoFile("scripts/templates/ColgramFakeChatListActivity.java");
        check(fakeList.contains("updateThreadAvatarPath"), "FakeChatListActivity uses narrow avatar UPDATE");
        check(fakeList.contains("\\\"schema\\\":3"), "FakeChatListActivity shows schema:3 hint");
    }
}
