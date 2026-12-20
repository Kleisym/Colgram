package org.colgram.core;

import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * ColgramChatExport — built-in chat export (was plugins/chat_exporter.py).
 *
 * Writes the messages the client currently holds for a dialog into a self-contained HTML
 * file inside the Colgram sandbox (files/Colgram/exports/). It reads MessageObject cache,
 * so it exports what the app has loaded - the same content the chat screen shows - and it
 * never touches the network or the shared storage sandbox.
 *
 * Python used to do this by reading the same structures through Chaquopy; the Java version
 * is smaller, starts instantly and removes the plugin round-trip. Triggered by the
 * {@code .export} command in the chat input.
 */
public final class ColgramChatExport {

    private static final String TAG = "ColgramChatExport";
    private static final AtomicInteger EXPORT_SEQ = new AtomicInteger(1);

    private ColgramChatExport() {}

    /** @return the exported file, or null when nothing could be exported. */
    public static File exportDialog(long dialogId) {
        try {
            Class<?> ucClass = Class.forName("org.telegram.messenger.UserConfig");
            int acct = ucClass.getField("selectedAccount").getInt(null);
            return exportDialog(acct, dialogId);
        } catch (Throwable t) {
            Log.w(TAG, "export failed: " + t.getMessage());
            return null;
        }
    }

    /** @return the exported file for the explicit account, or null when nothing could be exported. */
    public static File exportDialog(int account, long dialogId) {
        try {
            int acct = account;
            Class<?> mcClass = Class.forName("org.telegram.messenger.MessagesController");
            Object mc = mcClass.getMethod("getInstance", int.class).invoke(null, acct);
            Object dialogMessage = mcClass.getField("dialogMessage").get(mc);
            Object list = dialogMessage.getClass().getMethod("get", long.class).invoke(dialogMessage, dialogId);
            if (!(list instanceof List)) return null;

            List<Object> messages;
            synchronized (list) {
                messages = new ArrayList<>((List<Object>) list);
            }
            if (messages.isEmpty()) return null;

            android.content.Context ctx = ColgramPythonEngine.appContext();
            ColgramDatabase colgramDb = ctx != null ? ColgramDatabase.getInstance(ctx) : null;
            String chatTitle = resolveDialogTitle(mcClass, mc, dialogId);
            String headerTitle = (chatTitle != null && !chatTitle.isEmpty())
                    ? (htmlEscape(chatTitle) + " (" + dialogId + ")")
                    : ("Экспорт диалога " + dialogId);

            StringBuilder html = new StringBuilder(16384);
            html.append("<!DOCTYPE html><html><head><meta charset=\"utf-8\">")
                    .append("<title>Colgram export ").append(dialogId).append("</title><style>")
                    .append("body{font-family:-apple-system,Segoe UI,Roboto,sans-serif;background:#0e1117;color:#e8eaed;max-width:720px;margin:0 auto;padding:24px}")
                    .append(".m{margin:8px 0;padding:10px 14px;border-radius:12px;background:#1b212c}")
                    .append(".out{background:#2b1d2a;margin-left:15%}")
                    .append(".del{border-left:3px solid #ef4444}")
                    .append(".meta{font-size:12px;color:#8b93a1;margin-bottom:4px}")
                    .append(".badge{display:inline-block;padding:1px 6px;border-radius:6px;background:#7f1d1d;color:#fecaca;font-size:11px;margin-left:6px}")
                    .append(".edits{margin-top:6px;padding-top:6px;border-top:1px solid #2d3544;font-size:12px;color:#9aa3b2}")
                    .append("</style></head><body><h2>").append(headerTitle).append("</h2>");

            int exported = 0;
            int dropped = 0;
            for (Object mo : messages) {
                if (mo == null) {
                    dropped++;
                    continue;
                }
                try {
                    CharSequence text = (CharSequence) mo.getClass().getField("messageText").get(mo);
                    Object owner = mo.getClass().getField("messageOwner").get(mo);
                    if (owner == null) {
                        dropped++;
                        continue;
                    }
                    int msgId = 0;
                    try {
                        msgId = owner.getClass().getField("id").getInt(owner);
                    } catch (Throwable ignored) {}
                    int date = owner.getClass().getField("date").getInt(owner);
                    boolean out = owner.getClass().getField("out").getBoolean(owner);
                    String author = out ? "Вы" : resolveSenderLabel(mcClass, mc, owner, dialogId, chatTitle);
                    boolean isDeleted = colgramDb != null && msgId != 0
                            && colgramDb.isMessageDeleted(acct, dialogId, msgId);
                    String safe = text == null ? "" : htmlEscape(text.toString());
                    html.append("<div class=\"m").append(out ? " out" : "").append(isDeleted ? " del" : "").append("\">")
                            .append("<div class=\"meta\">")
                            .append(htmlEscape(author)).append(" · ")
                            .append(new java.util.Date(date * 1000L));
                    if (isDeleted) {
                        html.append("<span class=\"badge\">Удалено</span>");
                    }
                    html.append("</div><div>").append(safe).append("</div>");
                    if (colgramDb != null && msgId != 0) {
                        List<ColgramDatabase.MessageEditEntry> edits = colgramDb.getEditHistory(acct, dialogId, msgId);
                        if (edits != null && !edits.isEmpty()) {
                            html.append("<div class=\"edits\">История правок:");
                            for (ColgramDatabase.MessageEditEntry ed : edits) {
                                if (ed == null) continue;
                                html.append("<div>• ").append(new java.util.Date(ed.timestamp))
                                        .append(": ").append(htmlEscape(ed.text == null ? "" : ed.text)).append("</div>");
                            }
                            html.append("</div>");
                        }
                    }
                    html.append("</div>");
                    exported++;
                } catch (Throwable err) {
                    dropped++;
                }
            }
            if (dropped > 0) {
                Log.w(TAG, "exportDialog(" + dialogId + ") skipped " + dropped + " unreadable message(s)");
            }
            html.append("</body></html>");

            if (ctx == null) return null;
            File baseRoot = ColgramStorageSandbox.getSandboxRootDir(ctx);
            if (baseRoot == null) {
                baseRoot = new File(ctx.getFilesDir(), "Colgram");
            }
            File dir = new File(baseRoot, "exports");
            ColgramStorageSandbox.ensureDirWithNoMedia(dir);

            File out = writeExportHtml(dir, dialogId, html.toString());
            Log.i(TAG, "exported " + exported + " messages of dialog " + dialogId + " to " + out);
            return out;
        } catch (Throwable t) {
            Log.w(TAG, "export failed: " + t.getMessage());
            return null;
        }
    }

    /**
     * Atomically writes an uncompressed {@code .html} export file regardless of size (no forced
     * {@code .html.gz} compression >= 256 KB so browsers and Android viewers open exports directly).
     */
    public static File writeExportHtml(File exportDir, long dialogId, String htmlContent) throws java.io.IOException {
        if (exportDir == null) {
            throw new IllegalArgumentException("exportDir must not be null");
        }
        if (!exportDir.exists() && !exportDir.mkdirs() && !exportDir.isDirectory()) {
            throw new java.io.IOException("cannot create export dir " + exportDir);
        }
        long tsMs = System.currentTimeMillis();
        int nonce = EXPORT_SEQ.getAndIncrement() & 0xFFFF;
        String stem = "chat_" + dialogId + "_" + tsMs + "_" + nonce;
        byte[] utf8 = (htmlContent == null ? "" : htmlContent).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        File out = new File(exportDir, stem + ".html");
        File tmp = new File(exportDir, stem + ".html.tmp");
        try {
            try (FileOutputStream fos = new FileOutputStream(tmp, false)) {
                fos.write(utf8);
                fos.flush();
                try {
                    fos.getFD().sync();
                } catch (Throwable ignored) {}
            }
            if (out.exists() && !out.delete()) {
                throw new java.io.IOException("cannot replace " + out.getName());
            }
            if (!tmp.renameTo(out)) {
                throw new java.io.IOException("cannot rename " + tmp.getName() + " to " + out.getName());
            }
            return out;
        } catch (Throwable ioErr) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            if (ioErr instanceof java.io.IOException) {
                throw (java.io.IOException) ioErr;
            }
            throw new java.io.IOException("failed to write export html", ioErr);
        }
    }

    private static String resolveDialogTitle(Class<?> mcClass, Object mc, long dialogId) {
        if (mcClass == null || mc == null || dialogId == 0L) return "";
        try {
            if (dialogId > 0L && !ColgramHookHandler.isEncryptedDialogId(dialogId)) {
                Object user = mcClass.getMethod("getUser", Long.class).invoke(mc, Long.valueOf(dialogId));
                return formatUserName(user);
            }
            if (dialogId < 0L) {
                Object chat = mcClass.getMethod("getChat", Long.class).invoke(mc, Long.valueOf(-dialogId));
                if (chat != null) {
                    Object title = chat.getClass().getField("title").get(chat);
                    if (title != null) return String.valueOf(title).trim();
                }
            }
        } catch (Throwable ignored) {}
        return "";
    }

    private static String resolveSenderLabel(Class<?> mcClass, Object mc, Object owner, long dialogId, String fallbackTitle) {
        try {
            Object fromId = owner.getClass().getField("from_id").get(owner);
            if (fromId != null) {
                long uid = fromId.getClass().getField("user_id").getLong(fromId);
                if (uid > 0L) {
                    Object user = mcClass.getMethod("getUser", Long.class).invoke(mc, Long.valueOf(uid));
                    String name = formatUserName(user);
                    if (!name.isEmpty()) return name;
                }
                long chId = fromId.getClass().getField("channel_id").getLong(fromId);
                if (chId > 0L) {
                    Object chat = mcClass.getMethod("getChat", Long.class).invoke(mc, Long.valueOf(chId));
                    if (chat != null) {
                        Object title = chat.getClass().getField("title").get(chat);
                        if (title != null && !String.valueOf(title).trim().isEmpty()) {
                            return String.valueOf(title).trim();
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
        if (fallbackTitle != null && !fallbackTitle.isEmpty()) {
            return fallbackTitle;
        }
        return "Собеседник";
    }

    private static String formatUserName(Object user) {
        if (user == null) return "";
        try {
            Object fn = user.getClass().getField("first_name").get(user);
            Object ln = user.getClass().getField("last_name").get(user);
            Object un = user.getClass().getField("username").get(user);
            StringBuilder sb = new StringBuilder();
            if (fn != null && !String.valueOf(fn).trim().isEmpty()) sb.append(String.valueOf(fn).trim());
            if (ln != null && !String.valueOf(ln).trim().isEmpty()) {
                if (sb.length() > 0) sb.append(' ');
                sb.append(String.valueOf(ln).trim());
            }
            if (sb.length() == 0 && un != null && !String.valueOf(un).trim().isEmpty()) {
                sb.append('@').append(String.valueOf(un).trim());
            }
            return sb.toString();
        } catch (Throwable ignored) {
            return "";
        }
    }

    /** Compresses older uncompressed .html exports in the directory into .html.gz to save 5-10x space. */
    public static int compressPreviousExports(File exportDir) {
        if (exportDir == null || !exportDir.isDirectory()) return 0;
        File[] files = exportDir.listFiles();
        if (files == null) return 0;
        int count = 0;
        long now = System.currentTimeMillis();
        for (File f : files) {
            if (f == null || !f.isFile()) continue;
            String name = f.getName();
            if (!name.endsWith(".html")) continue;
            // Compress any export >= 64 KB or older than 24h
            if (f.length() >= 64 * 1024L || (now - f.lastModified()) >= 24L * 3600_000L) {
                byte[] raw = ColgramStorageOptimizer.readGzipOrPlainBytes(f);
                if (raw != null && raw.length > 0) {
                    File gz = new File(exportDir, name + ".gz");
                    if (ColgramStorageOptimizer.writeGzipBytesAtomic(gz, raw)) {
                        //noinspection ResultOfMethodCallIgnored
                        f.delete();
                        count++;
                    }
                }
            }
        }
        return count;
    }

    private static String htmlEscape(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&#39;");
    }
}
