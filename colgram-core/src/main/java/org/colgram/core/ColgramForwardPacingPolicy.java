package org.colgram.core;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * ColgramForwardPacingPolicy — Pure-Java anti-flood pacing schedule and progress tracker
 * for forwarding messages to an entire Telegram folder (multiple target chats).
 *
 * Schedule:
 * - <= 3 chats : 0 ms (immediate)
 * - 4..10 chats: 220 ms between chats
 * - 11..25 chats: 350 ms between chats
 * - > 25 chats : 500 ms between chats
 * - > 50 chats : safety warning recommended before dispatch
 */
public final class ColgramForwardPacingPolicy {

    public static final int IMMEDIATE_MAX_CHATS = 3;
    public static final int SMALL_BATCH_MAX_CHATS = 10;
    public static final int MEDIUM_BATCH_MAX_CHATS = 25;
    public static final int SAFETY_WARNING_THRESHOLD = 50;

    public static final long DELAY_IMMEDIATE_MS = 0L;
    public static final long DELAY_SMALL_BATCH_MS = 220L;
    public static final long DELAY_MEDIUM_BATCH_MS = 350L;
    public static final long DELAY_LARGE_BATCH_MS = 500L;
    public static final long MAX_FLOOD_BACKOFF_MS = 600_000L;

    private static final Pattern FLOOD_WAIT_PATTERN =
            Pattern.compile("FLOOD_WAIT_(\\d+)", Pattern.CASE_INSENSITIVE);

    private ColgramForwardPacingPolicy() {}

    /** Returns true when forwarding should run through the paced sequential queue instead of an unpaced burst. */
    public static boolean shouldUsePacedForward(int totalChats) {
        return totalChats > IMMEDIATE_MAX_CHATS;
    }

    /** Returns true when target count exceeds the safe threshold and warrants a user heads-up. */
    public static boolean shouldWarnLargeBatch(int totalChats) {
        return totalChats > SAFETY_WARNING_THRESHOLD;
    }

    /** Base inter-chat pacing delay in milliseconds for a batch of {@code totalChats}. */
    public static long computeDelayMs(int totalChats) {
        if (totalChats <= IMMEDIATE_MAX_CHATS) {
            return DELAY_IMMEDIATE_MS;
        }
        if (totalChats <= SMALL_BATCH_MAX_CHATS) {
            return DELAY_SMALL_BATCH_MS;
        }
        if (totalChats <= MEDIUM_BATCH_MAX_CHATS) {
            return DELAY_MEDIUM_BATCH_MS;
        }
        return DELAY_LARGE_BATCH_MS;
    }

    /** Delay before dispatching item {@code index} (0-based). The first item sends immediately. */
    public static long computeDelayMsForIndex(int index, int totalChats) {
        if (index <= 0) {
            return 0L;
        }
        return computeDelayMs(totalChats);
    }

    /** Extracts the wait duration in seconds from Telegram's FLOOD_WAIT_X error string, or 0 if absent. */
    public static int parseFloodWaitSeconds(String errorText) {
        if (errorText == null || errorText.isEmpty()) {
            return 0;
        }
        Matcher m = FLOOD_WAIT_PATTERN.matcher(errorText);
        if (!m.find()) {
            return 0;
        }
        try {
            int sec = Integer.parseInt(m.group(1));
            return Math.max(0, sec);
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    /** Computes safe backoff in milliseconds after a FLOOD_WAIT_X response. */
    public static long computeFloodBackoffMs(int floodWaitSeconds, int consecutiveFloods) {
        long base = (Math.max(1, floodWaitSeconds) + 1L) * 1000L;
        long extra = Math.min(Math.max(0, consecutiveFloods), 6) * 500L;
        return Math.min(MAX_FLOOD_BACKOFF_MS, base + extra);
    }

    /** Tracks live progress, outcomes, cancellation, and adaptive flood backoff for one folder forward batch. */
    public static final class BatchTracker {
        private final int total;
        private int sent;
        private int skipped;
        private int failed;
        private int consecutiveFloodWaits;
        private long adaptiveExtraDelayMs;
        private volatile boolean cancelled;

        public BatchTracker(int total) {
            this.total = Math.max(0, total);
        }

        public int getTotal() {
            return total;
        }

        public int getSent() {
            return sent;
        }

        public int getSkipped() {
            return skipped;
        }

        public int getFailed() {
            return failed;
        }

        public int getProcessed() {
            return sent + skipped + failed;
        }

        public int getRemaining() {
            return Math.max(0, total - getProcessed());
        }

        public int getConsecutiveFloodWaits() {
            return consecutiveFloodWaits;
        }

        public boolean isCancelled() {
            return cancelled;
        }

        public void cancel() {
            this.cancelled = true;
        }

        public void recordSent() {
            sent++;
            consecutiveFloodWaits = 0;
        }

        public void recordSkipped() {
            skipped++;
        }

        public void recordFailed() {
            failed++;
        }

        /** Records a FLOOD_WAIT_X hit, bumps adaptive pacing, and returns backoff delay in ms. */
        public long recordFloodWait(int floodWaitSeconds) {
            consecutiveFloodWaits++;
            adaptiveExtraDelayMs = Math.min(2000L, adaptiveExtraDelayMs + 250L);
            return computeFloodBackoffMs(floodWaitSeconds, consecutiveFloodWaits);
        }

        /** Next inter-chat delay combining base schedule and adaptive flood backoff. */
        public long nextDelayMs(int nextIndex) {
            if (nextIndex <= 0) {
                return 0L;
            }
            return computeDelayMs(total) + adaptiveExtraDelayMs;
        }

        public String formatProgressText() {
            int done = Math.min(total, getProcessed());
            return String.format(Locale.US, "Пересылка в папку: %d / %d", done, total);
        }

        public String formatSummaryText() {
            if (cancelled) {
                if (skipped > 0 || failed > 0) {
                    return String.format(Locale.US,
                            "Пересылка отменена: отправлено %d из %d, пропущено: %d",
                            sent, total, skipped + failed);
                }
                return String.format(Locale.US, "Пересылка отменена: отправлено %d из %d", sent, total);
            }
            int nonSent = skipped + failed;
            if (nonSent == 0) {
                return "Переслано в " + sent + " " + pluralChatsAccusative(sent);
            }
            if (failed > 0 && skipped > 0) {
                return String.format(Locale.US,
                        "Переслано: %d, пропущено: %d, ошибок: %d", sent, skipped, failed);
            }
            if (failed > 0) {
                return String.format(Locale.US, "Переслано: %d, ошибок: %d", sent, failed);
            }
            return String.format(Locale.US, "Переслано: %d, пропущено: %d", sent, nonSent);
        }

        private static String pluralChatsAccusative(int n) {
            int mod100 = Math.abs(n) % 100;
            int mod10 = Math.abs(n) % 10;
            if (mod100 >= 11 && mod100 <= 14) return "чатов";
            if (mod10 == 1) return "чат";
            if (mod10 >= 2 && mod10 <= 4) return "чата";
            return "чатов";
        }
    }
}
