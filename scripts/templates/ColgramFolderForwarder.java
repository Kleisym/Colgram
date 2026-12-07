package org.telegram.ui;

import android.content.Context;
import android.text.TextUtils;

import org.colgram.core.ColgramForwardPacingPolicy;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.R;
import org.telegram.messenger.SendMessagesHelper;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.BaseFragment;

import java.util.ArrayList;
import java.util.Map;

/**
 * ColgramFolderForwarder — Shared paced sequential batch forwarder used by ShareAlert
 * and ChatActivity when forwarding to >3 chats (e.g. an entire Telegram folder).
 *
 * Uses ColgramForwardPacingPolicy anti-flood delays, skips individual unwritable chats
 * without aborting the batch, shows a non-blocking progress HUD with Cancel, and displays
 * a concise Russian summary upon completion.
 */
public final class ColgramFolderForwarder {

    private ColgramFolderForwarder() {}

    /** Cross-track contract signature used by ChatActivity & DialogsActivity callers. */
    public static boolean forwardWithPacing(BaseFragment parentFragment,
                                            int currentAccount,
                                            ArrayList<Long> dialogIds,
                                            ArrayList<MessageObject> messages,
                                            CharSequence caption,
                                            boolean hideSendersName,
                                            boolean hideCaptions,
                                            boolean silent,
                                            int scheduleDate,
                                            Runnable onComplete) {
        Context ctx = parentFragment != null && parentFragment.getParentActivity() != null
                ? parentFragment.getParentActivity()
                : ApplicationLoader.applicationContext;
        return forwardWithPacing(
                ctx, parentFragment, currentAccount, dialogIds, messages,
                caption, null, hideSendersName, hideCaptions, silent,
                scheduleDate, 0, -1, null, null, null, onComplete);
    }

    /** Full overload supporting ShareAlert topics, paid-stars prices, entities, and mono-forum peers. */
    public static boolean forwardWithPacing(Context context,
                                            BaseFragment parentFragment,
                                            int currentAccount,
                                            ArrayList<Long> dialogIds,
                                            ArrayList<MessageObject> messages,
                                            CharSequence caption,
                                            ArrayList<TLRPC.MessageEntity> captionEntities,
                                            boolean hideSendersName,
                                            boolean hideCaptions,
                                            boolean silent,
                                            int scheduleDate,
                                            int scheduleRepeatPeriod,
                                            int videoTimestamp,
                                            Map<Long, Long> prices,
                                            Map<Long, MessageObject> replyTopMsgs,
                                            Map<Long, Long> monoForumPeers,
                                            Runnable onComplete) {
        if (dialogIds == null || dialogIds.isEmpty() || messages == null || messages.isEmpty()) {
            return false;
        }
        final int safeAccount = (currentAccount >= 0 && currentAccount < UserConfig.MAX_ACCOUNT_COUNT)
                ? currentAccount : UserConfig.selectedAccount;
        final ArrayList<Long> targets = new ArrayList<>(dialogIds);
        final ArrayList<MessageObject> msgsCopy = new ArrayList<>(messages);
        final String captionStr = caption != null ? caption.toString() : "";
        final boolean hasCaption = !TextUtils.isEmpty(captionStr);
        final boolean notify = !silent;
        final ColgramForwardPacingPolicy.BatchTracker tracker =
                new ColgramForwardPacingPolicy.BatchTracker(targets.size());

        final Context hudCtx = context != null ? context : ApplicationLoader.applicationContext;
        final ColgramUiKit.ProgressHudHandle hud = targets.size() > ColgramForwardPacingPolicy.IMMEDIATE_MAX_CHATS
                ? ColgramUiKit.showProgressHud(
                        hudCtx,
                        R.drawable.msg_forward,
                        tracker.formatProgressText(),
                        "Защита от FLOOD_WAIT",
                        tracker::cancel)
                : null;

        final Runnable[] stepRef = new Runnable[1];
        final int[] indexRef = new int[]{0};

        stepRef[0] = () -> {
            if (tracker.isCancelled() || indexRef[0] >= targets.size()) {
                finishBatch(hud, parentFragment, hudCtx, tracker, onComplete);
                return;
            }
            final int idx = indexRef[0]++;
            final long did = targets.get(idx);
            try {
                MessagesController mc = MessagesController.getInstance(safeAccount);
                SendMessagesHelper smh = SendMessagesHelper.getInstance(safeAccount);
                if (mc == null || smh == null || !ColgramForwardFolderSheet.isDialogWritableForForward(mc, did, msgsCopy)) {
                    tracker.recordSkipped();
                } else {
                    long payStars = 0L;
                    if (prices != null) {
                        Long p = prices.get(did);
                        if (p != null && p > 0L) payStars = p;
                    }
                    MessageObject replyTop = replyTopMsgs != null ? replyTopMsgs.get(did) : null;
                    long monoPeer = 0L;
                    if (monoForumPeers != null) {
                        Long mp = monoForumPeers.get(did);
                        if (mp != null) monoPeer = mp;
                    }
                    if (hasCaption) {
                        SendMessagesHelper.SendMessageParams params = SendMessagesHelper.SendMessageParams.of(
                                captionStr, did, replyTop, replyTop, null, true,
                                captionEntities, null, null, notify, scheduleDate, scheduleRepeatPeriod, null, false);
                        params.payStars = payStars;
                        params.monoForumPeer = monoPeer;
                        smh.sendMessage(params);
                    }
                    int result = smh.sendMessage(
                            msgsCopy, did, hideSendersName, hideCaptions, notify,
                            scheduleDate, scheduleRepeatPeriod, replyTop, videoTimestamp,
                            payStars, monoPeer, null);
                    if (result == 0) {
                        tracker.recordSent();
                    } else {
                        tracker.recordSkipped();
                    }
                }
            } catch (Throwable t) {
                FileLog.e(t);
                int floodSec = ColgramForwardPacingPolicy.parseFloodWaitSeconds(t.getMessage());
                if (floodSec > 0) {
                    long backoffMs = tracker.recordFloodWait(floodSec);
                    tracker.recordFailed();
                    if (hud != null) {
                        hud.update(tracker.getProcessed(), tracker.getTotal(),
                                tracker.formatProgressText() + " (пауза " + floodSec + "с)");
                    }
                    AndroidUtilities.runOnUIThread(stepRef[0], backoffMs);
                    return;
                }
                tracker.recordFailed();
            }

            if (hud != null) {
                hud.update(tracker.getProcessed(), tracker.getTotal(), tracker.formatProgressText());
            }

            if (tracker.isCancelled() || indexRef[0] >= targets.size()) {
                finishBatch(hud, parentFragment, hudCtx, tracker, onComplete);
            } else {
                long delayMs = tracker.nextDelayMs(indexRef[0]);
                if (delayMs <= 0L) {
                    AndroidUtilities.runOnUIThread(stepRef[0]);
                } else {
                    AndroidUtilities.runOnUIThread(stepRef[0], delayMs);
                }
            }
        };

        AndroidUtilities.runOnUIThread(stepRef[0]);
        return true;
    }

    private static void finishBatch(ColgramUiKit.ProgressHudHandle hud,
                                    BaseFragment parentFragment,
                                    Context hudCtx,
                                    ColgramForwardPacingPolicy.BatchTracker tracker,
                                    Runnable onComplete) {
        String summary = tracker.formatSummaryText();
        if (hud != null) {
            if (tracker.isCancelled()) {
                hud.fail("Пересылка отменена", summary);
            } else {
                hud.complete("Готово", summary);
            }
        } else if (parentFragment != null) {
            ColgramUiKit.showNotice(parentFragment, R.drawable.msg_forward, summary, false);
        } else if (hudCtx != null) {
            ColgramUiKit.showNotice(hudCtx, R.drawable.msg_forward, summary, false);
        }
        if (onComplete != null) {
            try {
                onComplete.run();
            } catch (Throwable ignored) {}
        }
    }
}
