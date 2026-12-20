package org.telegram.ui;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;

import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import org.colgram.core.ColgramConfig;
import org.colgram.core.ColgramFileSafetyPolicy;
import org.colgram.core.ColgramShieldConfig;
import org.colgram.core.ColgramStorageCapEnforcer;
import org.colgram.core.ColgramStorageSandbox;
import org.colgram.core.ColgramUnlimitedMemory;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.ActionBarMenu;
import org.telegram.ui.ActionBar.ActionBarMenuItem;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.ActionBar.ThemeDescription;
import org.telegram.ui.Cells.HeaderCell;
import org.telegram.ui.Cells.ShadowSectionCell;
import org.telegram.ui.Cells.TextCheckCell;
import org.telegram.ui.Cells.TextSettingsCell;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

/**
 * ColgramFilesActivity — Unified "Бесконечное хранилище и файлы Colgram" browser.
 *
 * Combines:
 *  - Unlimited offline cache control (media/files/videos preserved forever inside the sandbox),
 *  - Instant jump to Telegram Cloud Saved Messages ("Избранное" infinite cloud vault),
 *  - Searchable, navigable local sandbox folder with safe FileProvider open/share/import/delete.
 */
public class ColgramFilesActivity extends BaseFragment {

    private static final int REQ_IMPORT = 10977;
    private static final int ID_SEARCH = 0;
    private static final int ID_ADD_FILE = 1;
    private static final int ID_NEW_FOLDER = 2;
    private static final int ID_REFRESH = 3;

    public interface PickListener {
        void onPicked(ArrayList<String> paths);
    }

    private static final class FileEntry {
        final File file;
        final String name;
        final boolean isDir;
        final long size;

        FileEntry(File file, String name, boolean isDir, long size) {
            this.file = file;
            this.name = name;
            this.isDir = isDir;
            this.size = size;
        }
    }

    private PickListener pickListener;

    public ColgramFilesActivity setPickListener(PickListener listener) {
        this.pickListener = listener;
        this.pickMode = listener != null;
        return this;
    }

    private boolean pickMode;
    private volatile boolean destroyed;
    private long lastTapMs;

    private RecyclerListView listView;
    private ListAdapter listAdapter;
    private final List<FileEntry> allEntries = new ArrayList<>();
    private final List<FileEntry> visibleEntries = new ArrayList<>();
    private File currentDir;
    private File sandboxRoot;
    private String searchQuery = "";
    private String dirStatsSummary = "подсчёт...";
    private volatile ColgramStorageCapEnforcer.VirtualStorageStats virtualStats =
            new ColgramStorageCapEnforcer.VirtualStorageStats();
    private volatile ColgramStorageCapEnforcer.DiskBreakdown diskBreakdown =
            new ColgramStorageCapEnforcer.DiskBreakdown();

    private static final ExecutorService IMPORT_EXECUTOR = Executors.newSingleThreadExecutor();
    private final ExecutorService bgExecutor = Executors.newSingleThreadExecutor();
    private final Map<String, Integer> folderChildCounts = new ConcurrentHashMap<>();
    private int heroRow = -1;
    private int controlsHeaderRow = -1;
    private int cloudDriveRow = -1;
    private int storageCapRow = -1;
    private int unlimitedCacheRow = -1;
    private int lazyShadowVaultRow = -1;
    private int malwareShieldRow = -1;
    private int compressCleanNowRow = -1;
    private int controlsShadowRow = -1;
    private int breakdownHeaderRow = -1;
    private int bdVideoRow = -1;
    private int bdPhotoRow = -1;
    private int bdDocsInboxRow = -1;
    private int bdVoiceAudioRow = -1;
    private int bdCacheStickersRow = -1;
    private int bdArchiveDbRow = -1;
    private int bdAiModelsRow = -1;
    private int breakdownShadowRow = -1;
    private int headerRow = -1;
    private int parentDirRow = -1;
    private int entriesStartRow = 0;
    private int emptyRow = -1;
    private int bottomShadowRow = -1;
    private int rowCount = 0;

    private final Comparator<FileEntry> nameComparator =
            (a, b) -> a.name.compareToIgnoreCase(b.name);

    @Override
    public boolean onFragmentCreate() {
        super.onFragmentCreate();
        destroyed = false;
        pickMode = pickListener != null;
        Activity act = getParentActivity();
        if (act != null) ColgramShieldConfig.init(act);
        sandboxRoot = ColgramStorageSandbox.getSandboxRootDir(act);
        currentDir = sandboxRoot;
        reload();
        return true;
    }

    @Override
    public void onFragmentDestroy() {
        destroyed = true;
        pickListener = null;
        pickMode = false;
        bgExecutor.shutdown();
        super.onFragmentDestroy();
    }

    private boolean safeBgExecute(Runnable task) {
        if (destroyed || bgExecutor.isShutdown()) {
            return false;
        }
        try {
            bgExecutor.execute(task);
            return true;
        } catch (RejectedExecutionException ignored) {
            return false;
        }
    }

    private boolean safeImportExecute(Runnable task) {
        if (destroyed || IMPORT_EXECUTOR.isShutdown()) {
            return false;
        }
        try {
            IMPORT_EXECUTOR.execute(task);
            return true;
        } catch (RejectedExecutionException ignored) {
            return false;
        }
    }

    @Override
    public boolean onBackPressed(boolean invoked) {
        if (currentDir != null && sandboxRoot != null && !sameDir(currentDir, sandboxRoot)) {
            if (invoked) {
                File parent = currentDir.getParentFile();
                currentDir = (parent != null && isInsideSandbox(parent)) ? parent : sandboxRoot;
                reload();
            }
            return false;
        }
        return super.onBackPressed(invoked);
    }

    private boolean sameDir(File a, File b) {
        if (a == null || b == null) return false;
        return a.getAbsolutePath().equals(b.getAbsolutePath());
    }

    private boolean isInsideSandbox(File dir) {
        if (sandboxRoot == null || dir == null) return false;
        try {
            String r = sandboxRoot.getCanonicalPath();
            String p = dir.getCanonicalPath();
            return p.equals(r) || p.startsWith(r + File.separator);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void reload() {
        final File dir = currentDir;
        if (dir == null || destroyed) {
            allEntries.clear();
            applyFilter();
            return;
        }
        safeBgExecute(() -> {
            final List<FileEntry> scannedAll = new ArrayList<>();
            final List<File> dirSnapshot = new ArrayList<>();
            File[] children = dir.listFiles();
            if (children != null) {
                List<FileEntry> folders = new ArrayList<>();
                List<FileEntry> files = new ArrayList<>();
                for (File child : children) {
                    if (child == null) continue;
                    String childName = child.getName();
                    if (childName.startsWith(".colgram-write-probe")
                            || ".nomedia".equals(childName)) continue;
                    boolean isDir = child.isDirectory();
                    if (isDir) {
                        folders.add(new FileEntry(child, childName, true, 0L));
                        dirSnapshot.add(child);
                    } else {
                        files.add(new FileEntry(child, childName, false, child.length()));
                    }
                }
                Collections.sort(folders, nameComparator);
                Collections.sort(files, nameComparator);
                scannedAll.addAll(folders);
                scannedAll.addAll(files);
            }
            AndroidUtilities.runOnUIThread(() -> {
                if (destroyed || !sameDir(dir, currentDir)) return;
                allEntries.clear();
                allEntries.addAll(scannedAll);
                applyFilter();
            });
            long[] st = ColgramStorageSandbox.computeDirStats(dir);
            for (File sub : dirSnapshot) {
                String[] ch = sub.list();
                folderChildCounts.put(sub.getAbsolutePath(), ch == null ? 0 : ch.length);
            }
            Context appCtx = ApplicationLoader.applicationContext;
            final ColgramStorageCapEnforcer.StorageSnapshot snap = appCtx != null
                    ? ColgramStorageCapEnforcer.captureStorageSnapshot(appCtx)
                    : new ColgramStorageCapEnforcer.StorageSnapshot(
                            new ColgramStorageCapEnforcer.VirtualStorageStats(),
                            new ColgramStorageCapEnforcer.DiskBreakdown());
            final ColgramStorageCapEnforcer.VirtualStorageStats vs = snap.virtualStats;
            final ColgramStorageCapEnforcer.DiskBreakdown bd = snap.diskBreakdown;
            final String formatted = objects((int) st[0]) + " · " + AndroidUtilities.formatFileSize(st[1]);
            AndroidUtilities.runOnUIThread(() -> {
                if (destroyed || !sameDir(dir, currentDir)) return;
                boolean aiRowChanged = (bd.aiModelsBytes > 0L) != (bdAiModelsRow >= 0);
                virtualStats = vs;
                diskBreakdown = bd;
                dirStatsSummary = formatted;
                if (aiRowChanged) {
                    recalculateRows();
                    if (listAdapter != null) listAdapter.notifyDataSetChanged();
                    return;
                }
                if (listAdapter != null) {
                    if (heroRow >= 0) listAdapter.notifyItemChanged(heroRow);
                    if (storageCapRow >= 0) listAdapter.notifyItemChanged(storageCapRow);
                    if (breakdownHeaderRow >= 0 && bdArchiveDbRow >= 0) {
                        int count = (bdAiModelsRow >= 0 ? bdAiModelsRow : bdArchiveDbRow) - breakdownHeaderRow + 1;
                        listAdapter.notifyItemRangeChanged(breakdownHeaderRow, count);
                    }
                    if (headerRow >= 0) listAdapter.notifyItemChanged(headerRow);
                    if (!dirSnapshot.isEmpty() && !visibleEntries.isEmpty()) {
                        listAdapter.notifyItemRangeChanged(entriesStartRow, visibleEntries.size());
                    }
                }
            });
        });
    }

    private void applyFilter() {
        visibleEntries.clear();
        String q = searchQuery == null ? "" : searchQuery.trim().toLowerCase(Locale.ROOT);
        for (FileEntry entry : allEntries) {
            if (q.isEmpty() || entry.name.toLowerCase(Locale.ROOT).contains(q)) {
                visibleEntries.add(entry);
            }
        }
        recalculateRows();
        if (listAdapter != null) {
            listAdapter.notifyDataSetChanged();
        }
    }

    private void recalculateRows() {
        rowCount = 0;
        if (!pickMode) {
            heroRow = rowCount++;
            controlsHeaderRow = rowCount++;
            cloudDriveRow = rowCount++;
            storageCapRow = rowCount++;
            unlimitedCacheRow = rowCount++;
            lazyShadowVaultRow = rowCount++;
            malwareShieldRow = rowCount++;
            compressCleanNowRow = rowCount++;
            controlsShadowRow = rowCount++;
            breakdownHeaderRow = rowCount++;
            bdVideoRow = rowCount++;
            bdPhotoRow = rowCount++;
            bdDocsInboxRow = rowCount++;
            bdVoiceAudioRow = rowCount++;
            bdCacheStickersRow = rowCount++;
            bdArchiveDbRow = rowCount++;
            bdAiModelsRow = (diskBreakdown != null && diskBreakdown.aiModelsBytes > 0L) ? rowCount++ : -1;
            breakdownShadowRow = rowCount++;
        } else {
            heroRow = -1;
            controlsHeaderRow = -1;
            cloudDriveRow = -1;
            storageCapRow = -1;
            unlimitedCacheRow = -1;
            lazyShadowVaultRow = -1;
            malwareShieldRow = -1;
            compressCleanNowRow = -1;
            controlsShadowRow = -1;
            breakdownHeaderRow = -1;
            bdVideoRow = -1;
            bdPhotoRow = -1;
            bdDocsInboxRow = -1;
            bdVoiceAudioRow = -1;
            bdCacheStickersRow = -1;
            bdArchiveDbRow = -1;
            bdAiModelsRow = -1;
            breakdownShadowRow = -1;
        }
        headerRow = rowCount++;
        boolean inSubDir = currentDir != null && sandboxRoot != null && !sameDir(currentDir, sandboxRoot);
        parentDirRow = inSubDir ? rowCount++ : -1;
        entriesStartRow = rowCount;
        if (visibleEntries.isEmpty()) {
            emptyRow = rowCount++;
        } else {
            emptyRow = -1;
            rowCount += visibleEntries.size();
        }
        bottomShadowRow = rowCount++;
    }

    @Override
    public View createView(Context context) {
        actionBar.setBackButtonImage(R.drawable.ic_ab_back);
        actionBar.setAllowOverlayTitle(true);
        actionBar.setTitle(pickMode ? "Выбрать файл из хранилища" : "Облачный кэш и лимит хранилища");
        ColgramMenuChrome.styleActionBar(actionBar);
        actionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
            @Override
            public void onItemClick(int id) {
                if (id == -1) {
                    if (!onBackPressed(true)) {
                        return;
                    }
                    finishFragment();
                } else if (id == ID_ADD_FILE) {
                    pickFiles();
                } else if (id == ID_NEW_FOLDER) {
                    promptNewFolder();
                } else if (id == ID_REFRESH) {
                    reload();
                } else if (id == 901) {
                    ColgramGuideSheet.showGuide(ColgramFilesActivity.this, ColgramGuideSheet.GUIDE_BATTERY_BACKUP);
                }
            }
        });

        ActionBarMenu menu = actionBar.createMenu();
        ActionBarMenuItem searchItem = menu.addItem(ID_SEARCH, R.drawable.outline_header_search)
                .setIsSearchField(true)
                .setActionBarMenuItemSearchListener(new ActionBarMenuItem.ActionBarMenuItemSearchListener() {
                    @Override
                    public void onSearchExpand() {
                    }

                    @Override
                    public void onSearchCollapse() {
                        searchQuery = "";
                        applyFilter();
                    }

                    @Override
                    public void onTextChanged(EditText editText) {
                        searchQuery = editText.getText() == null ? "" : editText.getText().toString();
                        applyFilter();
                    }
                });
        searchItem.setSearchFieldHint("Поиск файлов и папок...");
        ActionBarMenuItem addMenu = menu.addItem(10, R.drawable.msg_add);
        addMenu.setContentDescription("Действия с файлами");
        addMenu.addSubItem(ID_ADD_FILE, R.drawable.msg_add, "Импортировать файлы");
        addMenu.addSubItem(ID_NEW_FOLDER, R.drawable.msg_addfolder, "Создать папку");
        addMenu.addSubItem(ID_REFRESH, R.drawable.msg_retry, "Обновить список");
        if (!pickMode) {
            menu.addItem(901, R.drawable.msg_info).setContentDescription("Интерактивный гайд");
        }

        fragmentView = new FrameLayout(context);
        FrameLayout frameLayout = (FrameLayout) fragmentView;
        frameLayout.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundGray, resourceProvider));

        listView = new RecyclerListView(context);
        listView.setLayoutManager(new LinearLayoutManager(context, LinearLayoutManager.VERTICAL, false));
        listView.setVerticalScrollBarEnabled(false);
        ColgramMenuChrome.setupTelegramSectionsList(listView);
        frameLayout.addView(listView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

        listAdapter = new ListAdapter(context);
        listView.setAdapter(listAdapter);

        listView.setOnItemClickListener((view, position) -> {
            if (destroyed) return;
            long now = android.os.SystemClock.uptimeMillis();
            if (now - lastTapMs < 280L) return;
            lastTapMs = now;
            if (position == heroRow || position == controlsHeaderRow
                    || position == controlsShadowRow || position == breakdownHeaderRow
                    || position == breakdownShadowRow || position == bottomShadowRow) {
                return;
            }
            if (position == headerRow) {
                showPath(currentDir == null ? "" : currentDir.getAbsolutePath());
                return;
            }
            if (position == emptyRow) {
                pickFiles();
                return;
            }
            if (position == cloudDriveRow) {
                openSavedMessagesCloud();
                return;
            }
            if (position == storageCapRow) {
                showStorageCapSelector();
                return;
            }
            if (position == unlimitedCacheRow) {
                boolean curOn = ColgramConfig.isUnlimitedMemoryEnabled() && !ColgramShieldConfig.isStorageCapEnabled();
                boolean next = !curOn;
                if (next) {
                    ColgramUnlimitedMemory.applyStorageCap(getParentActivity(), 0);
                } else {
                    int capMb = ColgramShieldConfig.getStorageHardCapMb() > 0
                            ? ColgramShieldConfig.getStorageHardCapMb()
                            : ColgramShieldConfig.DEFAULT_STORAGE_HARD_CAP_MB;
                    ColgramUnlimitedMemory.applyStorageCap(getParentActivity(), capMb);
                }
                CacheControlActivity.resetCalculatedTotalSIze();
                virtualStats.capBytes = ColgramShieldConfig.isStorageCapEnabled()
                        ? ColgramShieldConfig.getStorageHardCapBytes()
                        : 0L;
                if (listAdapter != null) {
                    if (heroRow >= 0) listAdapter.notifyItemChanged(heroRow);
                    if (storageCapRow >= 0) listAdapter.notifyItemChanged(storageCapRow);
                    listAdapter.notifyItemChanged(unlimitedCacheRow);
                }
                reload();
                ColgramUiKit.showHudBanner(
                        getParentActivity(),
                        next ? "Режим Безлимита включён" : "Лимит " + formatCapLabel(),
                        next ? "Локальный кэш без жёсткой квоты · Облако ∞" : "Сингулярный локальный кэш активен",
                        R.drawable.msg_clearcache,
                        ColgramMenuChrome.COLOR_EMERALD);
                return;
            }
            if (position == lazyShadowVaultRow) {
                boolean next = !ColgramShieldConfig.isLazyShadowVaultEnabled();
                ColgramShieldConfig.setLazyShadowVaultEnabled(next);
                if (view instanceof TextCheckCell) ((TextCheckCell) view).setChecked(next);
                return;
            }
            if (position == malwareShieldRow) {
                boolean next = !ColgramShieldConfig.isMalwareDownloadShieldEnabled();
                ColgramShieldConfig.setMalwareDownloadShieldEnabled(next);
                if (view instanceof TextCheckCell) ((TextCheckCell) view).setChecked(next);
                return;
            }
            if (position == compressCleanNowRow) {
                runManualOptimizeWithBanner();
                return;
            }
            if (position == bdVideoRow || position == bdPhotoRow || position == bdDocsInboxRow
                    || position == bdVoiceAudioRow || position == bdCacheStickersRow) {
                presentFragment(new CacheControlActivity());
                return;
            }
            if (position == bdArchiveDbRow || position == bdAiModelsRow) {
                ColgramUiKit.showNotice(this, R.drawable.msg_info,
                        position == bdAiModelsRow
                                ? "Офлайн-модели AI Koliti защищены от автоочистки"
                                : "Архив анти-удаления, превью и SQLite-базы защищены",
                        false);
                return;
            }
            if (position == parentDirRow) {
                onBackPressed(true);
                return;
            }
            int index = position - entriesStartRow;
            if (index < 0 || index >= visibleEntries.size()) return;
            FileEntry entry = visibleEntries.get(index);
            if (entry.isDir) {
                currentDir = entry.file;
                reload();
            } else {
                showFileActions(entry.file, index, position);
            }
        });

        return fragmentView;
    }

    private void showStorageCapSelector() {
        Activity act = getParentActivity();
        if (act == null) return;
        final String[] labels = new String[]{
                "256 МБ",
                "512 МБ (Рекомендуется)",
                "1 ГБ",
                "1,5 ГБ",
                "2 ГБ",
                "Без лимита"
        };
        final int[] capsMb = new int[]{256, 512, 1024, 1536, 2048, 0};
        int curCap = (!ColgramShieldConfig.isStorageCapEnabled() || ColgramConfig.isUnlimitedMemoryEnabled())
                ? 0 : ColgramShieldConfig.getStorageHardCapMb();
        int sel = 1;
        for (int i = 0; i < capsMb.length; i++) {
            if (capsMb[i] == curCap) {
                sel = i;
                break;
            }
        }
        ColgramUiKit.showChoiceSheet(
                act,
                resourceProvider,
                R.drawable.msg_clearcache,
                "Лимит кэша на телефоне",
                "Облако Telegram всегда бесконечно — на телефоне хранится только свежий кэш",
                labels,
                sel,
                which -> {
                    int chosen = capsMb[which];
                    ColgramUnlimitedMemory.applyStorageCap(act, chosen);
                    CacheControlActivity.resetCalculatedTotalSIze();
                    ColgramUiKit.showHudBanner(
                            act,
                            "Лимит: " + labels[which],
                            chosen > 0 ? "Локальный кэш ограничен · Облако ∞" : "Локальный лимит отключён",
                            R.drawable.msg_clearcache,
                            ColgramMenuChrome.COLOR_EMERALD);
                    reload();
                }
        );
    }

    private void runManualOptimizeWithBanner() {
        Activity act = getParentActivity();
        if (act == null || destroyed) return;
        final Context appCtx = act.getApplicationContext();
        ColgramUiKit.showHudBanner(
                appCtx,
                "Сжатие кэша...",
                "Удаляем временные файлы и лишний кэш, облачные медиа не затрагиваются",
                R.drawable.msg_clearcache,
                ColgramMenuChrome.COLOR_CYAN);
        safeBgExecute(() -> {
            ColgramStorageCapEnforcer.EnforcementReport rep =
                    ColgramStorageCapEnforcer.runSingularVacuumNow(appCtx);
            CacheControlActivity.resetCalculatedTotalSIze();
            final long deltaBytes = Math.max(0L, rep.bytesBefore - rep.bytesAfter);
            final long savedTotal = deltaBytes > 0L
                    ? deltaBytes
                    : (rep.phaseAReclaimedBytes
                    + rep.phaseBCompressedSavedBytes
                    + rep.phaseCEvictedBytes
                    + rep.logRotatedSavedBytes
                    + rep.shadowPreviewsEvictedBytes);
            AndroidUtilities.runOnUIThread(() -> {
                if (destroyed) return;
                ColgramUiKit.showHudBanner(
                        appCtx,
                        "Сингулярный кэш обновлён",
                        "Освобождено: " + ColgramStorageCapEnforcer.formatSize(savedTotal)
                                + " · На диске: " + ColgramStorageCapEnforcer.formatSize(rep.bytesAfter),
                        R.drawable.msg_clearcache,
                        ColgramMenuChrome.COLOR_EMERALD);
                reload();
            });
        });
    }

    private String formatCapLabel() {
        if (!ColgramShieldConfig.isStorageCapEnabled() || ColgramConfig.isUnlimitedMemoryEnabled()) {
            return "Безлимит";
        }
        int mb = ColgramShieldConfig.getStorageHardCapMb();
        if (mb >= 1024 && (mb % 1024) == 0) {
            return (mb / 1024) + " GB";
        }
        return mb + " MB";
    }

    private void openSavedMessagesCloud() {
        Activity act = getParentActivity();
        if (act == null) return;
        UserConfig uc = getUserConfig();
        if (uc == null || !uc.isClientActivated() || uc.getClientUserId() == 0L) {
            ColgramUiKit.showNotice(this, R.drawable.msg_info,
                    "Войдите в аккаунт для облачного хранилища в Избранном", true);
            return;
        }
        Bundle args = new Bundle();
        args.putLong("user_id", uc.getClientUserId());
        presentFragment(new ChatActivity(args));
    }

    private void promptNewFolder() {
        Activity act = getParentActivity();
        if (act == null || currentDir == null) return;
        ColgramUiKit.showInputSheet(
                act,
                resourceProvider,
                R.drawable.msg_folders,
                "Новая папка",
                "Создать директорию в текущем каталоге",
                "Название папки",
                null,
                android.text.InputType.TYPE_CLASS_TEXT,
                false,
                false,
                true,
                "Создать",
                rawInput -> {
                    String raw = rawInput == null ? "" : rawInput.trim();
                    final String name = org.colgram.core.ColgramFileSafetyPolicy.sanitizeFilename(
                            raw.replaceAll("[\\\\/:*?\"<>|]", "_"));
                    final File dir = currentDir;
                    if (name.isEmpty() || ".".equals(name) || "..".equals(name) || dir == null) return;
                    safeImportExecute(() -> {
                        File sub = new File(dir, name);
                        if (!isInsideSandbox(sub)) {
                            AndroidUtilities.runOnUIThread(() -> {
                                if (!destroyed) {
                                    ColgramUiKit.showNotice(this, R.drawable.msg_info, "Недопустимое имя папки", true);
                                }
                            });
                            return;
                        }
                        final boolean ok = sub.exists() || sub.mkdirs();
                        AndroidUtilities.runOnUIThread(() -> {
                            if (destroyed) return;
                            if (ok) {
                                reload();
                            } else {
                                ColgramUiKit.showNotice(this, R.drawable.msg_info, "Не удалось создать папку", true);
                            }
                        });
                    });
                },
                null,
                null
        );
    }

    private void showPath(String path) {
        if (getParentActivity() == null) return;
        ColgramUiKit.showInfoSheet(
                getParentActivity(),
                resourceProvider,
                R.drawable.msg_folders,
                "Путь хранилища Colgram",
                path,
                "Скопировать",
                () -> {
                    try {
                        Activity act = getParentActivity();
                        if (act != null) {
                            ClipboardManager cm = (ClipboardManager) act.getSystemService(Context.CLIPBOARD_SERVICE);
                            if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("path", path));
                            ColgramUiKit.showNotice(this, R.drawable.msg_copy, "Путь скопирован", false);
                        }
                    } catch (Throwable ignored) {}
                },
                LocaleController.getString(R.string.Cancel),
                null,
                true
        );
    }

    private void showFileActions(final File file, final int entryIndex, final int adapterPos) {
        Activity act = getParentActivity();
        if (act == null) return;
        if (pickMode) {
            final String path = file.getAbsolutePath();
            ArrayList<ColgramUiKit.ChoiceItem> items = new ArrayList<>(2);
            items.add(ColgramUiKit.ChoiceItem.of("Отправить в чат", "Передать через FileProvider", R.drawable.msg_send));
            items.add(ColgramUiKit.ChoiceItem.of("Скопировать путь", path, R.drawable.msg_copy));
            ColgramUiKit.showChoiceSheet(
                    act, resourceProvider, R.drawable.msg_view_file, file.getName(), null, items,
                    which -> {
                        if (which == 1) {
                            showPath(path);
                            return;
                        }
                        if (!file.exists() || !file.isFile()) {
                            ColgramUiKit.showNotice(this, R.drawable.msg_info, "Файл не найден", true);
                            return;
                        }
                        PickListener listener = pickListener;
                        pickListener = null;
                        pickMode = false;
                        ArrayList<String> paths = new ArrayList<>();
                        paths.add(path);
                        finishFragment();
                        if (listener != null) {
                            try {
                                listener.onPicked(paths);
                            } catch (Throwable ignored) {}
                        }
                    }
            );
        } else {
            ArrayList<ColgramUiKit.ChoiceItem> items = new ArrayList<>(5);
            items.add(ColgramUiKit.ChoiceItem.of("Открыть", null, R.drawable.msg_view_file));
            items.add(ColgramUiKit.ChoiceItem.of("Поделиться / В Избранное", null, R.drawable.msg_forward));
            items.add(ColgramUiKit.ChoiceItem.of("Переименовать", null, R.drawable.msg_edit));
            items.add(ColgramUiKit.ChoiceItem.destructive("Удалить", "Удалить безвозвратно", R.drawable.msg_delete));
            items.add(ColgramUiKit.ChoiceItem.of("Скопировать путь", null, R.drawable.msg_copy));
            ColgramUiKit.showChoiceSheet(
                    act, resourceProvider, R.drawable.msg_view_file, file.getName(), null, items,
                    which -> {
                        if (which == 0) {
                            openFile(file);
                        } else if (which == 1) {
                            shareFile(file);
                        } else if (which == 2) {
                            renameFile(file);
                        } else if (which == 3) {
                            deleteFile(file, entryIndex, adapterPos);
                        } else {
                            showPath(file.getAbsolutePath());
                        }
                    }
            );
        }
    }

    private void openFile(File file) {
        Activity act = getParentActivity();
        if (act == null || file == null) return;
        long capBytes = ColgramShieldConfig.isStorageCapEnabled()
                ? ColgramShieldConfig.getStorageHardCapBytes() : 0L;
        ColgramFileSafetyPolicy.SafetyAssessment safety = ColgramFileSafetyPolicy.assessForManualAction(
                file.getName(), mimeFor(file.getName()), file.length(), capBytes);
        Runnable doOpen = () -> {
            try {
                Uri uri = androidx.core.content.FileProvider.getUriForFile(
                        act, act.getPackageName() + ".provider", file);
                Intent intent = new Intent(Intent.ACTION_VIEW);
                intent.setDataAndType(uri, mimeFor(file.getName()));
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                act.startActivity(intent);
            } catch (Throwable t) {
                ColgramUiKit.showNotice(this, R.drawable.msg_info,
                        "Нет приложения, чем открыть этот файл", true);
            }
        };
        if (safety.manualWarningRequired) {
            ColgramUiKit.showMalwareWarningSheet(
                    act, resourceProvider, file.getName(), safety.detectedExtension,
                    file.length(), safety.threatReason, true, doOpen);
            return;
        }
        doOpen.run();
    }

    private void shareFile(File file) {
        if (getParentActivity() == null) return;
        try {
            Uri uri = androidx.core.content.FileProvider.getUriForFile(
                    getParentActivity(), getParentActivity().getPackageName() + ".provider", file);
            Intent intent = new Intent(Intent.ACTION_SEND);
            intent.setType(mimeFor(file.getName()));
            intent.putExtra(Intent.EXTRA_STREAM, uri);
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            getParentActivity().startActivity(Intent.createChooser(intent, "Отправить / сохранить файл"));
        } catch (Throwable t) {
            ColgramUiKit.showNotice(this, R.drawable.msg_info,
                    "Не удалось поделиться файлом", true);
        }
    }

    private void renameFile(File file) {
        Activity act = getParentActivity();
        if (act == null || file == null) return;
        ColgramUiKit.showInputSheet(
                act,
                resourceProvider,
                R.drawable.msg_edit,
                "Переименовать",
                null,
                "Новое имя файла",
                file.getName(),
                android.text.InputType.TYPE_CLASS_TEXT,
                false,
                false,
                true,
                "Сохранить",
                inputRaw -> {
                    String raw = inputRaw == null ? "" : inputRaw.trim();
                    final String next = org.colgram.core.ColgramFileSafetyPolicy.sanitizeFilename(
                            raw.replaceAll("[\\\\/:*?\"<>|]", "_"));
                    if (next.isEmpty() || ".".equals(next) || "..".equals(next)) return;
                    safeImportExecute(() -> {
                        File dest = new File(file.getParentFile(), next);
                        if (!isInsideSandbox(dest)) {
                            AndroidUtilities.runOnUIThread(() -> {
                                if (!destroyed) {
                                    ColgramUiKit.showNotice(this, R.drawable.msg_info, "Недопустимое имя файла", true);
                                }
                            });
                            return;
                        }
                        final boolean ok = !dest.exists() && file.renameTo(dest);
                        AndroidUtilities.runOnUIThread(() -> {
                            if (destroyed) return;
                            if (ok) {
                                reload();
                            } else {
                                ColgramUiKit.showNotice(this, R.drawable.msg_info, "Не удалось переименовать", true);
                            }
                        });
                    });
                },
                null,
                null
        );
    }

    private void deleteFile(File file, int entryIndex, int adapterPos) {
        if (file == null || destroyed) return;
        Activity act = getParentActivity();
        final Context appCtx = act != null ? act.getApplicationContext() : ApplicationLoader.applicationContext;
        final File dirForStats = currentDir;
        safeBgExecute(() -> {
            long fileSizeBefore = 0L;
            boolean deleted = false;
            try {
                fileSizeBefore = file.isFile() ? file.length() : 0L;
                deleted = file.delete();
            } catch (Throwable ignored) {}
            final boolean ok = deleted;
            if (ok) {
                org.colgram.core.ColgramStorageCapEnforcer.onFileDeleted(file, fileSizeBefore);
            }
            final String formattedStats;
            if (ok && dirForStats != null) {
                long[] st = ColgramStorageSandbox.computeDirStats(dirForStats);
                formattedStats = objects((int) st[0]) + " · " + AndroidUtilities.formatFileSize(st[1]);
            } else {
                formattedStats = null;
            }
            AndroidUtilities.runOnUIThread(() -> {
                if (destroyed) return;
                if (ok) {
                    for (int i = allEntries.size() - 1; i >= 0; i--) {
                        if (allEntries.get(i).file.equals(file)) allEntries.remove(i);
                    }
                    for (int i = visibleEntries.size() - 1; i >= 0; i--) {
                        if (visibleEntries.get(i).file.equals(file)) visibleEntries.remove(i);
                    }
                    recalculateRows();
                    if (formattedStats != null) {
                        dirStatsSummary = formattedStats;
                    }
                    if (listAdapter != null) {
                        listAdapter.notifyDataSetChanged();
                    }
                } else if (appCtx != null) {
                    ColgramUiKit.showNotice(this, R.drawable.msg_info,
                            "Не удалось удалить файл", true);
                }
            });
        });
    }

    private static String mimeFor(String name) {
        String lower = name.toLowerCase(Locale.US);
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png")
                || lower.endsWith(".webp") || lower.endsWith(".gif")) return "image/*";
        if (lower.endsWith(".mp4") || lower.endsWith(".mkv") || lower.endsWith(".webm")) return "video/*";
        if (lower.endsWith(".mp3") || lower.endsWith(".ogg") || lower.endsWith(".m4a")) return "audio/*";
        if (lower.endsWith(".pdf")) return "application/pdf";
        if (lower.endsWith(".zip")) return "application/zip";
        return "*/*";
    }

    private void pickFiles() {
        if (getParentActivity() == null) return;
        try {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("*/*");
            intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            getParentActivity().startActivityForResult(
                    Intent.createChooser(intent, "Выбрать файлы"), REQ_IMPORT);
        } catch (Throwable t) {
            ColgramUiKit.showNotice(this, R.drawable.msg_info,
                    "Не удалось открыть выбор файлов", true);
        }
    }

    @Override
    public void onActivityResultFragment(int requestCode, int resultCode, Intent data) {
        if (requestCode != REQ_IMPORT || resultCode != Activity.RESULT_OK || data == null) return;
        Activity act = getParentActivity();
        if (act == null) return;
        final List<Uri> uris = new ArrayList<>();
        ClipData clip = data.getClipData();
        if (clip != null) {
            for (int i = 0; i < clip.getItemCount(); i++) {
                ClipData.Item item = clip.getItemAt(i);
                Uri uri = item != null ? item.getUri() : null;
                if (uri != null) uris.add(uri);
            }
        }
        if (uris.isEmpty() && data.getData() != null) {
            uris.add(data.getData());
        }
        if (uris.isEmpty()) return;
        final File targetDir = currentDir != null ? currentDir : sandboxRoot;
        final Context appContext = act.getApplicationContext();
        if (targetDir == null) return;
        safeImportExecute(() -> {
            int copied = 0;
            for (Uri uri : uris) {
                if (copyInto(appContext, uri, targetDir)) copied++;
            }
            final int total = copied;
            AndroidUtilities.runOnUIThread(() -> {
                if (destroyed) return;
                reload();
                if (total > 0) {
                    ColgramUiKit.showNotice(this, R.drawable.msg_check_s,
                            "Скопировано в хранилище Colgram: " + total, false);
                } else {
                    ColgramUiKit.showNotice(this, R.drawable.msg_info,
                            "Не удалось скопировать выбранные файлы", true);
                }
            });
        });
    }

    private static boolean copyInto(Context context, Uri uri, File targetDir) {
        if (context == null || uri == null || targetDir == null) return false;
        InputStream in = null;
        android.content.res.AssetFileDescriptor afd = null;
        try {
            try {
                in = context.getContentResolver().openInputStream(uri);
            } catch (Throwable ignored) {
                in = null;
            }
            if (in == null) {
                try {
                    afd = context.getContentResolver().openTypedAssetFileDescriptor(uri, "*/*", null);
                    if (afd != null) {
                        in = afd.createInputStream();
                    }
                } catch (Throwable ignored) {
                    in = null;
                }
            }
            if (in == null) return false;
            long knownSize = -1L;
            try (android.database.Cursor sizeCursor = context.getContentResolver().query(uri,
                    new String[]{android.provider.OpenableColumns.SIZE}, null, null, null)) {
                if (sizeCursor != null && sizeCursor.moveToFirst()) {
                    int sIdx = sizeCursor.getColumnIndex(android.provider.OpenableColumns.SIZE);
                    if (sIdx >= 0 && !sizeCursor.isNull(sIdx)) {
                        knownSize = sizeCursor.getLong(sIdx);
                    }
                }
            } catch (Throwable ignored) {}
            try {
                android.os.StatFs fs = new android.os.StatFs(targetDir.getAbsolutePath());
                long avail = fs.getAvailableBytes();
                if (knownSize > 0L && avail > 0L && avail < knownSize + (64L * 1024L * 1024L)) {
                    return false;
                }
            } catch (Throwable ignored) {}
            String name = displayName(context, uri).replace('/', '_').replace('\\', '_').replace(':', '_');
            if (name.isEmpty()) name = "file-" + System.currentTimeMillis();
            File out = new File(targetDir, name);
            int suffix = 1;
            while (out.exists()) {
                out = new File(targetDir, suffix + "_" + name);
                suffix++;
            }
            File tmp = new File(targetDir, ".import_" + System.nanoTime() + ".cgtmp");
            boolean completed = false;
            try {
                try (FileOutputStream fos = new FileOutputStream(tmp)) {
                    byte[] buffer = new byte[512 * 1024];
                    int read;
                    while ((read = in.read(buffer)) > 0) {
                        fos.write(buffer, 0, read);
                    }
                    fos.flush();
                }
                if (!tmp.renameTo(out)) {
                    boolean outCreated = false;
                    try (java.io.FileInputStream fis = new java.io.FileInputStream(tmp);
                         FileOutputStream fos = new FileOutputStream(out)) {
                        outCreated = true;
                        byte[] buffer = new byte[512 * 1024];
                        int read;
                        while ((read = fis.read(buffer)) > 0) {
                            fos.write(buffer, 0, read);
                        }
                        fos.flush();
                    } catch (Throwable copyErr) {
                        if (outCreated && out.exists()) {
                            //noinspection ResultOfMethodCallIgnored
                            out.delete();
                        }
                        throw copyErr;
                    }
                    //noinspection ResultOfMethodCallIgnored
                    tmp.delete();
                }
                completed = true;
                return true;
            } finally {
                if (!completed && tmp.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    tmp.delete();
                }
            }
        } catch (Throwable t) {
            return false;
        } finally {
            try {
                if (in != null) in.close();
            } catch (Throwable ignored) {}
            try {
                if (afd != null) afd.close();
            } catch (Throwable ignored) {}
        }
    }

    private static String displayName(Context context, Uri uri) {
        try (android.database.Cursor cursor = context.getContentResolver().query(uri,
                new String[]{android.provider.OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int idx = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) {
                    String value = cursor.getString(idx);
                    if (value != null && !value.isEmpty()) return value;
                }
            }
        } catch (Throwable ignored) {}
        String last = uri.getLastPathSegment();
        return last != null && !last.isEmpty() ? last : "file-" + System.currentTimeMillis();
    }

    private class ListAdapter extends RecyclerListView.SelectionAdapter {
        private final Context mContext;

        ListAdapter(Context context) {
            mContext = context;
        }

        @Override
        public int getItemCount() {
            return rowCount;
        }

        @Override
        public boolean isEnabled(RecyclerView.ViewHolder holder) {
            int p = holder.getAdapterPosition();
            return p != heroRow && p != controlsHeaderRow && p != controlsShadowRow
                    && p != breakdownHeaderRow && p != breakdownShadowRow && p != bottomShadowRow;
        }

        @Override
        public int getItemViewType(int position) {
            if (position == heroRow) return 10;
            if (position == controlsShadowRow || position == breakdownShadowRow || position == bottomShadowRow) return 2;
            if (position == headerRow || position == controlsHeaderRow || position == breakdownHeaderRow) return 0;
            if (position == lazyShadowVaultRow || position == malwareShieldRow) return 3;
            return 1;
        }

        @Override
        public RecyclerView.ViewHolder onCreateViewHolder(ViewGroup parent, int viewType) {
            View view;
            if (viewType == 10) {
                view = new ColgramMenuChrome.HeroBannerCell(mContext);
                view.setTag(RecyclerListView.TAG_NOT_SECTION);
            } else if (viewType == 2) {
                view = new ShadowSectionCell(mContext, resourceProvider);
            } else if (viewType == 0) {
                view = new HeaderCell(mContext, resourceProvider);
            } else if (viewType == 3) {
                view = new TextCheckCell(mContext, resourceProvider);
            } else {
                view = new TextSettingsCell(mContext, resourceProvider);
            }
            return new RecyclerListView.Holder(view);
        }

        @Override
        public void onBindViewHolder(RecyclerView.ViewHolder holder, int position) {
            if (position == heroRow) {
                ColgramMenuChrome.HeroBannerCell hero = (ColgramMenuChrome.HeroBannerCell) holder.itemView;
                ColgramStorageCapEnforcer.VirtualStorageStats vs = virtualStats;
                boolean unlim = ColgramConfig.isUnlimitedMemoryEnabled() && !ColgramShieldConfig.isStorageCapEnabled();
                String phys = ColgramStorageCapEnforcer.formatSize(vs.physicalBytes);
                String capStr = vs.capBytes > 0L ? ColgramStorageCapEnforcer.formatSize(vs.capBytes) : "Без лимита";
                String savedStr = ColgramStorageCapEnforcer.formatSize(vs.savedByCompressionBytes + vs.dehydratedBytes);
                hero.bind(R.drawable.settings_folders,
                        unlim ? ColgramMenuChrome.COLOR_EMERALD : ColgramMenuChrome.COLOR_AMBER,
                        "Единое облачное хранилище",
                        "Локально: " + phys + " / " + capStr + " · Облако: ∞",
                        unlim ? "БЕЗЛИМИТ" : formatCapLabel(),
                        phys + " / " + capStr,
                        "Облако ∞",
                        "Сжато " + savedStr);
                return;
            }
            if (position == controlsShadowRow || position == breakdownShadowRow || position == bottomShadowRow) return;
            if (position == controlsHeaderRow) {
                HeaderCell cell = (HeaderCell) holder.itemView;
                cell.setText("Облачный кэш и лимит хранилища");
                ColgramMenuChrome.styleHeader(cell, ColgramMenuChrome.COLOR_TEAL, 0xFF2DD4BF);
                return;
            }
            if (position == breakdownHeaderRow) {
                HeaderCell cell = (HeaderCell) holder.itemView;
                ColgramStorageCapEnforcer.DiskBreakdown bd = diskBreakdown;
                cell.setText("Разбивка на диске · " + ColgramStorageCapEnforcer.formatSize(bd.totalAppFilesBytes));
                ColgramMenuChrome.styleHeader(cell, ColgramMenuChrome.COLOR_BLUE, 0xFF60A5FA);
                return;
            }
            if (position == headerRow) {
                HeaderCell cell = (HeaderCell) holder.itemView;
                String rel = (currentDir != null && sandboxRoot != null && !sameDir(currentDir, sandboxRoot))
                        ? currentDir.getName()
                        : "Файлы в песочнице";
                cell.setText(rel + " · " + dirStatsSummary);
                ColgramMenuChrome.styleHeader(cell, ColgramMenuChrome.COLOR_AMBER, 0xFFFBBF24);
                return;
            }
            if (position == lazyShadowVaultRow || position == malwareShieldRow) {
                TextCheckCell checkCell = (TextCheckCell) holder.itemView;
                if (position == lazyShadowVaultRow) {
                    ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_INDIGO, R.drawable.msg_photos);
                    checkCell.setTextAndCheck("Превью для режима анти-удаления",
                            ColgramShieldConfig.isLazyShadowVaultEnabled(), true);
                } else {
                    ColgramMenuChrome.applyCheckIcon(checkCell, ColgramMenuChrome.COLOR_CRIMSON, R.drawable.outline_shield_check);
                    checkCell.setColgramWrapTitle(true);
                    checkCell.setTextAndCheck("Щит автозагрузки (>15/50 MB, APK/EXE)",
                            ColgramShieldConfig.isMalwareDownloadShieldEnabled(), true);
                }
                return;
            }
            TextSettingsCell cell = (TextSettingsCell) holder.itemView;
            if (position == cloudDriveRow) {
                ColgramMenuChrome.applySettingIcon(cell, R.drawable.msg_archive, ColgramMenuChrome.COLOR_CYAN);
                cell.setTextAndValue("Облачное хранилище (Избранное)", "∞", true);
                return;
            }
            if (position == storageCapRow) {
                ColgramMenuChrome.applySettingIcon(cell, R.drawable.msg_clearcache, ColgramMenuChrome.COLOR_AMBER);
                ColgramStorageCapEnforcer.VirtualStorageStats vs = virtualStats;
                cell.setTextAndValue("Лимит кэша на телефоне",
                        ColgramStorageCapEnforcer.formatSize(vs.physicalBytes) + " / " + formatCapLabel(), true);
                return;
            }
            if (position == unlimitedCacheRow) {
                ColgramMenuChrome.applySettingIcon(cell, R.drawable.msg_folders, ColgramMenuChrome.COLOR_EMERALD);
                boolean on = ColgramConfig.isUnlimitedMemoryEnabled() && !ColgramShieldConfig.isStorageCapEnabled();
                cell.setTextAndValue("Безлимитный локальный кэш", on ? "Вкл" : "Квота", true);
                return;
            }
            if (position == compressCleanNowRow) {
                ColgramMenuChrome.applySettingIcon(cell, R.drawable.msg_clearcache, ColgramMenuChrome.COLOR_BLUE);
                cell.setTextAndValue("Сжать до сингулярного кэша", "Старт", false);
                return;
            }
            if (position == bdVideoRow) {
                ColgramMenuChrome.applySettingIcon(cell, R.drawable.msg_media, ColgramMenuChrome.COLOR_VIOLET);
                cell.setTextAndValue("Видео", ColgramStorageCapEnforcer.formatSize(diskBreakdown.videoBytes), true);
                return;
            }
            if (position == bdPhotoRow) {
                ColgramMenuChrome.applySettingIcon(cell, R.drawable.msg_photos, ColgramMenuChrome.COLOR_ROSE);
                cell.setTextAndValue("Фото", ColgramStorageCapEnforcer.formatSize(diskBreakdown.photoBytes), true);
                return;
            }
            if (position == bdDocsInboxRow) {
                ColgramMenuChrome.applySettingIcon(cell, R.drawable.msg_view_file, ColgramMenuChrome.COLOR_BLUE);
                cell.setTextAndValue("Документы и загрузки", ColgramStorageCapEnforcer.formatSize(diskBreakdown.documentsAndInboxBytes), true);
                return;
            }
            if (position == bdVoiceAudioRow) {
                ColgramMenuChrome.applySettingIcon(cell, R.drawable.msg_media, ColgramMenuChrome.COLOR_CYAN);
                cell.setTextAndValue("Голосовые и кружки", ColgramStorageCapEnforcer.formatSize(diskBreakdown.voiceAudioBytes), true);
                return;
            }
            if (position == bdCacheStickersRow) {
                ColgramMenuChrome.applySettingIcon(cell, R.drawable.msg_clearcache, ColgramMenuChrome.COLOR_AMBER);
                cell.setTextAndValue("Кэш, стикеры и истории", ColgramStorageCapEnforcer.formatSize(diskBreakdown.cacheStickersStoriesBytes), true);
                return;
            }
            if (position == bdArchiveDbRow) {
                ColgramMenuChrome.applySettingIcon(cell, R.drawable.msg_archive, ColgramMenuChrome.COLOR_INDIGO);
                cell.setTextAndValue("Архив, превью и БД", ColgramStorageCapEnforcer.formatSize(diskBreakdown.archiveVaultDbBytes), bdAiModelsRow >= 0);
                return;
            }
            if (position == bdAiModelsRow) {
                ColgramMenuChrome.applySettingIcon(cell, R.drawable.msg_folders, ColgramMenuChrome.COLOR_TEAL);
                cell.setTextAndValue("AI-модели (Koliti)", ColgramStorageCapEnforcer.formatSize(diskBreakdown.aiModelsBytes), false);
                return;
            }
            if (position == parentDirRow) {
                ColgramMenuChrome.applySettingIcon(cell, R.drawable.msg_folders, ColgramMenuChrome.COLOR_SLATE);
                cell.setTextAndValue(".. (Назад в папку выше)", "", !visibleEntries.isEmpty() || emptyRow >= 0);
                return;
            }
            if (position == emptyRow) {
                ColgramMenuChrome.applySettingIcon(cell, R.drawable.msg_add, ColgramMenuChrome.COLOR_BLUE);
                cell.setTextAndValue(
                        TextUtils.isEmpty(searchQuery) ? "Папка пока пуста" : "Ничего не найдено",
                        TextUtils.isEmpty(searchQuery) ? "Импортировать" : "Очистите поиск",
                        false);
                return;
            }
            int index = position - entriesStartRow;
            if (index < 0 || index >= visibleEntries.size()) return;
            FileEntry entry = visibleEntries.get(index);
            boolean divider = index < visibleEntries.size() - 1;
            if (entry.isDir) {
                Integer cached = folderChildCounts.get(entry.file.getAbsolutePath());
                String countLabel = cached == null ? "…" : objects(cached);
                ColgramMenuChrome.applySettingIcon(cell, R.drawable.msg_folders, ColgramMenuChrome.COLOR_AMBER);
                cell.setTextAndValue(entry.name, countLabel, divider);
            } else {
                String lower = entry.name.toLowerCase(Locale.US);
                int iconRes = R.drawable.msg_view_file;
                int iconCol = ColgramMenuChrome.COLOR_BLUE;
                if (lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png")
                        || lower.endsWith(".webp") || lower.endsWith(".gif")) {
                    iconRes = R.drawable.msg_photos;
                    iconCol = ColgramMenuChrome.COLOR_ROSE;
                } else if (lower.endsWith(".mp4") || lower.endsWith(".mkv") || lower.endsWith(".webm")) {
                    iconRes = R.drawable.msg_media;
                    iconCol = ColgramMenuChrome.COLOR_VIOLET;
                } else if (lower.endsWith(".mp3") || lower.endsWith(".ogg") || lower.endsWith(".m4a")) {
                    iconRes = R.drawable.msg_media;
                    iconCol = ColgramMenuChrome.COLOR_CYAN;
                } else if (lower.endsWith(".zip") || lower.endsWith(".rar") || lower.endsWith(".7z")) {
                    iconRes = R.drawable.msg_archive;
                    iconCol = ColgramMenuChrome.COLOR_AMBER;
                }
                ColgramMenuChrome.applySettingIcon(cell, iconRes, iconCol);
                cell.setTextAndValue(entry.name, AndroidUtilities.formatFileSize(entry.size), divider);
            }
        }
    }

    private static String objects(int n) {
        int mod10 = n % 10;
        int mod100 = n % 100;
        String word;
        if (mod10 == 1 && mod100 != 11) word = "объект";
        else if (mod10 >= 2 && mod10 <= 4 && (mod100 < 12 || mod100 > 14)) word = "объекта";
        else word = "объектов";
        return n + " " + word;
    }

    @Override
    public ArrayList<ThemeDescription> getThemeDescriptions() {
        ArrayList<ThemeDescription> list = new ArrayList<>();
        ThemeDescription.ThemeDescriptionDelegate themeDelegate = () -> {
            ColgramMenuChrome.styleActionBar(actionBar);
            if (listView != null) {
                for (int i = 0; i < listView.getChildCount(); i++) {
                    View ch = listView.getChildAt(i);
                    if (ch instanceof ColgramMenuChrome.HeroBannerCell) {
                        ((ColgramMenuChrome.HeroBannerCell) ch).updateTheme();
                    }
                }
            }
            if (listAdapter != null) {
                listAdapter.notifyDataSetChanged();
            }
        };
        list.add(new ThemeDescription(fragmentView, ThemeDescription.FLAG_BACKGROUND,
                null, null, null, null, Theme.key_windowBackgroundGray));
        list.add(new ThemeDescription(listView, ThemeDescription.FLAG_SELECTOR,
                null, null, null, null, Theme.key_listSelector));
        list.add(new ThemeDescription(listView, 0,
                new Class[]{HeaderCell.class}, new String[]{"textView"}, null, null, null, Theme.key_windowBackgroundWhiteBlueHeader));
        list.add(new ThemeDescription(listView, 0,
                new Class[]{TextSettingsCell.class}, new String[]{"textView"}, null, null, null, Theme.key_windowBackgroundWhiteBlackText));
        list.add(new ThemeDescription(listView, 0,
                new Class[]{TextSettingsCell.class}, new String[]{"valueTextView"}, null, null, null, Theme.key_windowBackgroundWhiteValueText));
        list.add(new ThemeDescription(listView, 0,
                new Class[]{TextCheckCell.class}, new String[]{"textView"}, null, null, null, Theme.key_windowBackgroundWhiteBlackText));
        list.add(new ThemeDescription(listView, 0,
                new Class[]{TextCheckCell.class}, new String[]{"valueTextView"}, null, null, null, Theme.key_windowBackgroundWhiteGrayText2));
        list.add(new ThemeDescription(listView, 0,
                new Class[]{TextCheckCell.class}, new String[]{"checkBox"}, null, null, null, Theme.key_switchTrack));
        list.add(new ThemeDescription(listView, 0,
                new Class[]{TextCheckCell.class}, new String[]{"checkBox"}, null, null, null, Theme.key_switchTrackChecked));
        list.add(new ThemeDescription(listView, ThemeDescription.FLAG_BACKGROUNDFILTER,
                new Class[]{ShadowSectionCell.class}, null, null, null, Theme.key_windowBackgroundGrayShadow));
        list.add(new ThemeDescription(listView, ThemeDescription.FLAG_TEXTCOLOR,
                new Class[]{View.class}, Theme.dividerPaint, null, null, Theme.key_divider));
        list.add(new ThemeDescription(listView, 0,
                new Class[]{ColgramMenuChrome.HeroBannerCell.class}, null, null, themeDelegate, Theme.key_windowBackgroundWhite));
        return list;
    }
}
