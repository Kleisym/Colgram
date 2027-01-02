package org.telegram.ui;

import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.LinearInterpolator;
import android.widget.FrameLayout;

import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import org.colgram.core.ColgramBuildFlags;
import org.colgram.core.ColgramConfig;
import org.colgram.core.ColgramHttp;
import org.colgram.core.ColgramUpdatePolicy;
import org.colgram.core.ColgramUpdater;
import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.BuildVars;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.messenger.browser.Browser;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.ActionBarMenuItem;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.ActionBar.ThemeDescription;
import org.telegram.ui.Cells.HeaderCell;
import org.telegram.ui.Cells.ShadowSectionCell;
import org.telegram.ui.Cells.TextCheckCell;
import org.telegram.ui.Cells.TextDetailSettingsCell;
import org.telegram.ui.Cells.TextSettingsCell;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

/**
 * ColgramVersionsActivity — real, working version switcher.
 *
 * The previous implementation was cosmetic: it listed hardcoded entries whose "download"
 * action opened a GitHub page, and the two archive rows both pointed at
 * telegram.org/dl/android/apk, so choosing any of them installed the same current build.
 *
 * What this version actually does:
 *
 *   1. "Colgram builds" — fetches the release list for this fork from the GitHub API and
 *      lists every published APK with its real version, size and date. Tapping one
 *      downloads that APK and hands it to the system package installer, so switching
 *      back and forth between Colgram builds genuinely works.
 *
 *   2. "Upstream Telegram versions" — lists the real DrKLO/Telegram release tags from the
 *      API. An upstream tag cannot be installed as-is (it is source without Colgram's
 *      patches), so choosing one records it as the pending build tag and opens the CI
 *      workflow that rebuilds Colgram on that tag. The tag is displayed so it is clear
 *      which codebase the resulting APK comes from.
 *
 * Downloads land in the app's external cache and are installed through a FileProvider,
 * never by writing to a shared public directory.
 */
public class ColgramVersionsActivity extends BaseFragment {

    private static final String TAG = "ColgramVersions";

    /** Upstream client, the base each Colgram build is patched from. */
    private static final String UPSTREAM_REPO = "DrKLO/Telegram";

    private static final int MENU_REFRESH = 1;
    private static final int MENU_GUIDE = 2;

    private static final int ACTION_NONE = 0;
    private static final int ACTION_TOGGLE_AUTO = 1;
    private static final int ACTION_CHECK_NOW = 2;
    private static final int ACTION_RETRY_RELEASES = 3;
    private static final int ACTION_RETRY_TAGS = 4;
    private static final int ACTION_EDIT_REPO = 5;
    private static final int ACTION_OPEN_ACTIVE_DOWNLOAD = 6;
    private static final int ACTION_DOWNLOAD_KOLITI = 7;

    private RecyclerListView listView;
    private ListAdapter listAdapter;
    private ActionBarMenuItem refreshMenuItem;
    private ObjectAnimator refreshSpinAnim;

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private volatile boolean destroyed = false;
    private boolean pendingRebuildRows = false;
    private boolean pendingNotifyAll = false;
    private boolean pendingNotifyPosted = false;
    private final Runnable flushPendingListUpdates = new Runnable() {
        @Override
        public void run() {
            pendingNotifyPosted = false;
            if (destroyed || isFinishing() || listAdapter == null) {
                pendingRebuildRows = false;
                pendingNotifyAll = false;
                return;
            }
            if (listView != null && (listView.isComputingLayout()
                    || listView.getScrollState() != RecyclerView.SCROLL_STATE_IDLE)) {
                if (listView.isComputingLayout()) {
                    schedulePendingListFlush();
                }
                return;
            }
            if (pendingRebuildRows) {
                pendingRebuildRows = false;
                pendingNotifyAll = false;
                rebuildRows();
            } else if (pendingNotifyAll) {
                pendingNotifyAll = false;
                listAdapter.notifyDataSetChanged();
            }
        }
    };

    private static final int FETCH_ATTEMPTS = 3;
    private static final long FETCH_RETRY_BASE_MS = 1200L;

    private static String getColgramRepo() {
        String repo = ColgramConfig.getUpdateRepo();
        return (repo == null || repo.trim().isEmpty()) ? ColgramConfig.DEFAULT_UPDATE_REPO : repo.trim();
    }

    private static class Row {
        // 0 = header, 1 = toggle, 2 = colgram apk, 3 = upstream tag, 4 = info/action
        final int type;
        final String title;
        final String subtitle;
        boolean checked;
        final int actionId;
        /** Direct APK URL for Colgram releases; null otherwise. */
        final String apkUrl;
        final String sha256;
        final String sha256Url;
        final long sizeBytes;
        /** Upstream tag for rebuild entries; null otherwise. */
        final String tag;
        /** Browser fallback / info link. */
        final String url;

        Row(int type, String title, String subtitle, String apkUrl, String tag, String url) {
            this(type, title, subtitle, false, ACTION_NONE, apkUrl, null, null, -1L, tag, url);
        }

        Row(int type, String title, String subtitle, boolean checked, int actionId,
            String apkUrl, String sha256, String sha256Url, String tag, String url) {
            this(type, title, subtitle, checked, actionId, apkUrl, sha256, sha256Url, -1L, tag, url);
        }

        Row(int type, String title, String subtitle, boolean checked, int actionId,
            String apkUrl, String sha256, String sha256Url, long sizeBytes, String tag, String url) {
            this.type = type;
            this.title = title;
            this.subtitle = subtitle;
            this.checked = checked;
            this.actionId = actionId;
            this.apkUrl = apkUrl;
            this.sha256 = sha256;
            this.sha256Url = sha256Url;
            this.sizeBytes = sizeBytes;
            this.tag = tag;
            this.url = url;
        }
    }

    private final List<Row> rows = new ArrayList<>();
    private boolean releasesLoading = true;
    private boolean releasesFailed = false;
    private boolean tagsLoading = true;
    private boolean tagsFailed = false;
    private String quickCheckStatus = null;

    @Override
    public View createView(Context context) {
        actionBar.setBackButtonImage(R.drawable.ic_ab_back);
        actionBar.setAllowOverlayTitle(true);
        actionBar.setTitle("Версии и обновления");
        ColgramMenuChrome.styleActionBar(actionBar);
        org.telegram.ui.ActionBar.ActionBarMenu actionMenu = actionBar.createMenu();
        refreshMenuItem = actionMenu.addItem(MENU_REFRESH, R.drawable.msg_retry);
        refreshMenuItem.setTag(ColgramSpotlightOverlay.TAG_GUIDE_KEY, "guide_updates_refresh");
        refreshMenuItem.setContentDescription("Проверить обновления");
        refreshMenuItem.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override
            public void onViewAttachedToWindow(View v) {
                syncRefreshSpinAnim();
            }

            @Override
            public void onViewDetachedFromWindow(View v) {
                stopRefreshSpinAnim();
            }
        });
        actionMenu.addItem(MENU_GUIDE, R.drawable.msg_info).setContentDescription("Гайд Колити по версиям");
        actionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
            @Override
            public void onItemClick(int id) {
                if (id == -1) {
                    finishFragment();
                } else if (id == MENU_REFRESH) {
                    triggerManualCheck();
                } else if (id == MENU_GUIDE) {
                    ColgramGuideSheet.showGuide(ColgramVersionsActivity.this, ColgramGuideSheet.GUIDE_UPDATES);
                }
            }
        });

        fragmentView = new FrameLayout(context);
        FrameLayout frameLayout = (FrameLayout) fragmentView;
        frameLayout.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundGray));

        listView = new RecyclerListView(context);
        listView.setLayoutManager(new LinearLayoutManager(context, LinearLayoutManager.VERTICAL, false));
        listView.setVerticalScrollBarEnabled(false);
        ColgramMenuChrome.setupTelegramSectionsList(listView);
        listView.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override
            public void onScrollStateChanged(RecyclerView recyclerView, int newState) {
                if (newState == RecyclerView.SCROLL_STATE_IDLE
                        && (pendingRebuildRows || pendingNotifyAll)) {
                    schedulePendingListFlush();
                }
            }
        });
        frameLayout.addView(listView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

        listAdapter = new ListAdapter(context);
        listView.setAdapter(listAdapter);
        // One-shot ColgramMenuChrome.Motion.playSectionIconPop(listView) is already scheduled by setupTelegramSectionsList(listView).

        listView.setOnItemClickListener((view, position) -> {
            if (position < 0 || position >= rows.size()) return;
            Row row = rows.get(position);
            if (row.actionId == ACTION_TOGGLE_AUTO) {
                boolean next = !ColgramConfig.isAutoUpdateEnabled();
                ColgramConfig.setAutoUpdateEnabled(next);
                row.checked = next;
                if (view instanceof TextCheckCell) {
                    ((TextCheckCell) view).setChecked(next);
                }
            } else if (row.actionId == ACTION_CHECK_NOW) {
                triggerManualCheck();
            } else if (row.actionId == ACTION_RETRY_RELEASES) {
                releasesLoading = true;
                releasesFailed = false;
                rebuildRows();
                fetchReleases();
            } else if (row.actionId == ACTION_RETRY_TAGS) {
                tagsLoading = true;
                tagsFailed = false;
                rebuildRows();
                fetchUpstreamTags();
            } else if (row.actionId == ACTION_EDIT_REPO) {
                showEditRepoDialog();
            } else if (row.actionId == ACTION_OPEN_ACTIVE_DOWNLOAD) {
                reattachActiveDownloadSheet();
            } else if (row.actionId == ACTION_DOWNLOAD_KOLITI) {
                downloadLatestKolitiEdition();
            } else if (row.apkUrl != null) {
                confirmInstall(row);
            } else if (row.tag != null) {
                confirmTagBuild(row);
            } else if (row.url != null) {
                Activity act = getParentActivity();
                if (act != null && !act.isFinishing()) {
                    Browser.openUrl(act, row.url);
                }
            }
        });

        rebuildRows();
        fetchReleases();
        fetchUpstreamTags();

        return fragmentView;
    }

    @Override
    public void onResume() {
        super.onResume();
        syncRefreshSpinAnim();
    }

    @Override
    public void onPause() {
        stopRefreshSpinAnim();
        super.onPause();
    }

    @Override
    public void onFragmentDestroy() {
        destroyed = true;
        pendingRebuildRows = false;
        pendingNotifyAll = false;
        pendingNotifyPosted = false;
        if (listView != null) {
            listView.removeCallbacks(flushPendingListUpdates);
        }
        stopRefreshSpinAnim();
        ColgramUpdater.attachProgressListener(null);
        mainHandler.removeCallbacksAndMessages(null);
        executor.shutdownNow();
        super.onFragmentDestroy();
    }

    private void syncRefreshSpinAnim() {
        if (destroyed || refreshMenuItem == null) {
            stopRefreshSpinAnim();
            return;
        }
        View target = refreshMenuItem.getContentView() != null ? refreshMenuItem.getContentView() : refreshMenuItem;
        boolean spinning = (releasesLoading || tagsLoading)
                && target.isAttachedToWindow()
                && target.getVisibility() == View.VISIBLE
                && ColgramMenuChrome.Motion.isMotionAllowed(target.getContext());
        if (spinning) {
            if (refreshSpinAnim == null) {
                refreshSpinAnim = ObjectAnimator.ofFloat(target, View.ROTATION, 0f, 360f);
                refreshSpinAnim.setDuration(860L);
                refreshSpinAnim.setRepeatCount(ValueAnimator.INFINITE);
                refreshSpinAnim.setInterpolator(new LinearInterpolator());
                refreshSpinAnim.start();
            }
        } else {
            stopRefreshSpinAnim();
        }
    }

    private void stopRefreshSpinAnim() {
        if (refreshSpinAnim != null) {
            ObjectAnimator a = refreshSpinAnim;
            refreshSpinAnim = null;
            a.removeAllUpdateListeners();
            a.removeAllListeners();
            a.cancel();
        }
        if (refreshMenuItem != null) {
            View target = refreshMenuItem.getContentView() != null ? refreshMenuItem.getContentView() : refreshMenuItem;
            target.setRotation(0f);
        }
    }

    private boolean isListBusy() {
        return listView != null
                && (listView.isComputingLayout() || listView.getScrollState() != RecyclerView.SCROLL_STATE_IDLE);
    }

    private void schedulePendingListFlush() {
        if (destroyed || isFinishing() || listView == null || pendingNotifyPosted) {
            return;
        }
        pendingNotifyPosted = true;
        listView.post(flushPendingListUpdates);
    }

    private void safeNotifyDataSetChanged() {
        if (destroyed || isFinishing() || listAdapter == null) {
            return;
        }
        if (isListBusy()) {
            pendingNotifyAll = true;
            if (listView.isComputingLayout()) {
                schedulePendingListFlush();
            }
            return;
        }
        pendingNotifyAll = false;
        listAdapter.notifyDataSetChanged();
    }

    private boolean safeExecute(Runnable task) {
        if (destroyed || executor.isShutdown()) {
            return false;
        }
        try {
            executor.execute(task);
            return true;
        } catch (RejectedExecutionException ignored) {
            return false;
        }
    }

    // ---------------------------------------------------------------- row assembly

    private void rebuildRows() {
        if (destroyed || isFinishing()) {
            return;
        }
        if (isListBusy()) {
            pendingRebuildRows = true;
            if (listView.isComputingLayout()) {
                schedulePendingListFlush();
            }
            return;
        }
        String colgramRepo = getColgramRepo();
        rows.clear();

        rows.add(new Row(10, "hero", null, null, null, null));
        rows.add(new Row(11, "koliti_tip", null, null, null, null));
        ColgramUpdater.DownloadSnapshot activeDl = ColgramUpdater.getActiveDownloadSnapshot();
        if (ColgramUpdater.isDownloadActive() && activeDl != null && activeDl.active) {
            String dlSub = activeDl.secondaryText.isEmpty()
                    ? activeDl.primaryText
                    : (activeDl.primaryText + " · " + activeDl.secondaryText);
            rows.add(new Row(0, "Активная загрузка", null, null, null, null));
            rows.add(new Row(4, "Загрузка " + activeDl.version,
                    dlSub.isEmpty() ? "Нажмите, чтобы открыть прогресс загрузки" : dlSub,
                    false, ACTION_OPEN_ACTIVE_DOWNLOAD, null, null, null, null, null));
            rows.add(new Row(5, null, null, null, null, null));
        }
        rows.add(new Row(0, "Текущая сборка и автообновление", null, null, null, null));
        String flavorLabel = isKolitiFlavor() ? "Koliti AI" : "Основная";
        rows.add(new Row(4, "Colgram Client (" + flavorLabel + ")",
                "v" + BuildVars.BUILD_VERSION_STRING + " • Android " + Build.VERSION.RELEASE,
                false, ACTION_NONE, null, null, null, null, null));
        String latestUpstreamTag = findNewestUpstreamTag();
        if (latestUpstreamTag != null && ColgramUpdatePolicy.isUpstreamTelegramNewer(
                BuildVars.BUILD_VERSION_STRING, latestUpstreamTag)) {
            rows.add(new Row(3, "База Telegram (" + BuildVars.BUILD_VERSION_STRING + ")",
                    "Апстрим " + humanTag(latestUpstreamTag) + " уже вышел — попадёт в ближайший OTA-релиз Colgram",
                    null, latestUpstreamTag, null));
        } else {
            rows.add(new Row(4, "База Telegram (DrKLO/Telegram)",
                    latestUpstreamTag != null
                            ? "актуальна (" + humanTag(latestUpstreamTag) + ") • обновления приходят через OTA Colgram"
                            : "база v" + BuildVars.BUILD_VERSION_STRING + " • обновления базы выходят через OTA-релизы Colgram",
                    false, ACTION_CHECK_NOW, null, null, null, null, null));
        }
        rows.add(new Row(1, "Автопроверка обновлений", null,
                ColgramConfig.isAutoUpdateEnabled(), ACTION_TOGGLE_AUTO, null, null, null, null, null));
        rows.add(new Row(4, "Проверить обновления сейчас",
                quickCheckStatus != null ? quickCheckStatus : "Сверить с последним релизом " + colgramRepo,
                false, ACTION_CHECK_NOW, null, null, null, null, null));
        rows.add(new Row(4, "Репозиторий обновлений",
                colgramRepo,
                false, ACTION_EDIT_REPO, null, null, null, null, null));
        rows.add(new Row(5, null, null, null, null, null));

        rows.add(new Row(0, "Сборки Colgram (установить)", null, null, null, null));
        if (!isKolitiFlavor()) {
            rows.add(new Row(4, "Скачать Koliti AI (Qwen3.5-2B)",
                    "Полная сборка с офлайн ИИ Qwen3.5-2B + Vision (1.55 ГБ) · 4 потока + SHA-256",
                    false, ACTION_DOWNLOAD_KOLITI, null, null, null, null, null));
        }
        if (releasesLoading) {
            rows.add(new Row(4, "Загрузка списка...", "Получаем релизы из GitHub", null, null, null));
        } else if (releasesFailed) {
            rows.add(new Row(4, "Не удалось загрузить релизы", "Нажмите для повторной попытки",
                    false, ACTION_RETRY_RELEASES, null, null, null, null, null));
            rows.add(new Row(4, "Открыть релизы в браузере", "https://github.com/" + colgramRepo + "/releases",
                    null, null, "https://github.com/" + colgramRepo + "/releases"));
        } else if (releases.isEmpty()) {
            rows.add(new Row(4, "Релизов пока нет", "Нажмите, чтобы проверить снова",
                    false, ACTION_RETRY_RELEASES, null, null, null, null, null));
        } else {
            for (ReleaseInfo r : releases) {
                rows.add(new Row(2, r.title, r.subtitle, false, ACTION_NONE,
                        r.apkUrl, r.sha256, r.sha256Url, r.sizeBytes, r.tag, r.pageUrl));
            }
        }
        rows.add(new Row(5, null, null, null, null, null));

        rows.add(new Row(0, "Версии Telegram (пересборка)", null, null, null, null));
        if (tagsLoading) {
            rows.add(new Row(4, "Загрузка тегов...", "Получаем версии из апстрима", null, null, null));
        } else if (tagsFailed || upstreamTags.isEmpty()) {
            rows.add(new Row(4, "Не удалось загрузить теги", "Нажмите для повторной попытки",
                    false, ACTION_RETRY_TAGS, null, null, null, null, null));
            rows.add(new Row(4, "Открыть теги апстрима", UPSTREAM_REPO,
                    null, null, "https://github.com/" + UPSTREAM_REPO + "/tags"));
        } else {
            for (String tag : upstreamTags) {
                rows.add(new Row(3, humanTag(tag),
                        "Исходник: " + tag + " — Colgram будет пересобран на этой версии",
                        null, tag, null));
            }
        }
        rows.add(new Row(5, null, null, null, null, null));

        rows.add(new Row(0, "Прочее", null, null, null, null));
        rows.add(new Row(4, "Список сборок в CI", "Все сборки пайплайна Colgram",
                null, null, "https://github.com/" + colgramRepo + "/actions/workflows/build-colgram.yml"));
        rows.add(new Row(5, null, null, null, null, null));

        safeNotifyDataSetChanged();
        syncRefreshSpinAnim();
    }

    private String findNewestUpstreamTag() {
        String best = null;
        for (String tag : upstreamTags) {
            if (tag == null || tag.trim().isEmpty()) continue;
            if (org.colgram.core.ColgramUpdatePolicy.parseSemver(tag).length < 2) continue;
            if (best == null || org.colgram.core.ColgramUpdatePolicy.compareSemver(tag, best) > 0) {
                best = tag;
            }
        }
        return best;
    }

    private static String humanTag(String tag) {
        // release-11.4.2-5469 -> "Telegram 11.4.2 (5469)"
        String t = tag;
        if (t.startsWith("release-")) t = t.substring("release-".length());
        int dash = t.lastIndexOf('-');
        int underscore = t.lastIndexOf('_');
        int sep = Math.max(dash, underscore);
        if (sep > 0) {
            String ver = t.substring(0, sep);
            String build = t.substring(sep + 1);
            return "Telegram " + ver + " (" + build + ")";
        }
        return "Telegram " + t;
    }

    // ---------------------------------------------------------------- network

    private void downloadLatestKolitiEdition() {
        final Activity act = getParentActivity();
        if (act == null || act.isFinishing()) return;
        final String repo = ColgramConfig.getUpdateRepo();
        final String knownTag = !releases.isEmpty() ? releases.get(0).tag : null;
        if (knownTag != null && !knownTag.isEmpty()) {
            startKolitiEditionDownload(repo, knownTag);
            return;
        }
        ColgramUiKit.showNotice(this, R.drawable.msg_download, "Получаем последнюю версию Koliti AI…", false);
        safeExecute(() -> {
            String resolvedTag = null;
            try {
                String loc = ColgramHttp.resolveRedirectLocation(
                        "https://github.com/" + repo + "/releases/latest", 12_000, 12_000);
                String t = ColgramUpdatePolicy.extractTagFromReleaseLocation(loc);
                if (ColgramUpdatePolicy.isColgramAppReleaseTag(t)) {
                    resolvedTag = t;
                }
            } catch (Throwable ignored) {}
            final String finalTag = resolvedTag;
            mainHandler.post(() -> {
                if (destroyed || isFinishing()) return;
                if (finalTag == null || finalTag.isEmpty()) {
                    ColgramUiKit.showNotice(this, R.drawable.msg_info,
                            "Не удалось определить последний релиз. Нажмите «Проверить обновления сейчас».", true);
                    return;
                }
                startKolitiEditionDownload(repo, finalTag);
            });
        });
    }

    private void startKolitiEditionDownload(String repo, String tag) {
        String apkName = ColgramUpdatePolicy.expectedReleaseApkName(tag, true);
        String apkUrl = ColgramUpdatePolicy.buildGithubReleaseAssetUrl(repo, tag, apkName);
        if (apkUrl.isEmpty()) {
            ColgramUiKit.showNotice(this, R.drawable.msg_info, "Ссылка на сборку Koliti AI недоступна для " + tag, true);
            return;
        }
        String shaUrl = ColgramUpdatePolicy.buildGithubReleaseAssetUrl(repo, tag, apkName + ".sha256");
        Row kolitiRow = new Row(2, "Koliti AI " + tag + " (Qwen3.5-2B)",
                "Полная сборка с офлайн ИИ Qwen3.5-2B + Vision · 4 потока + SHA-256",
                false, ACTION_NONE, apkUrl, null, shaUrl, -1L, tag,
                "https://github.com/" + repo + "/releases/tag/" + tag);
        downloadAndInstall(kolitiRow);
    }

    private static boolean isKolitiFlavor() {
        return ColgramBuildFlags.KOLITI_ENABLED && ColgramUpdatePolicy.detectKolitiEdition();
    }

    private static class ReleaseInfo {
        final String tag;
        final String title;
        final String subtitle;
        final String apkUrl;
        final String sha256;
        final String sha256Url;
        final long sizeBytes;
        final String pageUrl;

        ReleaseInfo(String tag, String title, String subtitle, String apkUrl,
                    String sha256, String sha256Url, long sizeBytes, String pageUrl) {
            this.tag = tag;
            this.title = title;
            this.subtitle = subtitle;
            this.apkUrl = apkUrl;
            this.sha256 = sha256;
            this.sha256Url = sha256Url;
            this.sizeBytes = sizeBytes;
            this.pageUrl = pageUrl;
        }
    }

    private final List<ReleaseInfo> releases = new ArrayList<>();
    private final List<String> upstreamTags = new ArrayList<>();

    private void triggerManualCheck() {
        quickCheckStatus = "Проверяем обновления...";
        releasesLoading = true;
        releasesFailed = false;
        tagsLoading = true;
        tagsFailed = false;
        rebuildRows();
        fetchReleases(true);
        fetchUpstreamTags();
    }

    private void showEditRepoDialog() {
        Activity ctx = getParentActivity();
        if (ctx == null) return;
        ColgramUiKit.showInputSheet(
                ctx,
                resourceProvider,
                R.drawable.msg_link2,
                "GitHub-репозиторий обновлений",
                "Формат: owner/repo (по умолчанию " + ColgramConfig.DEFAULT_UPDATE_REPO + ")",
                "owner/repo (по умолчанию Kleisym/Colgram)",
                getColgramRepo(),
                android.text.InputType.TYPE_CLASS_TEXT,
                false,
                false,
                true,
                "Сохранить",
                raw -> {
                    ColgramConfig.setUpdateRepo(raw != null ? raw : "");
                    quickCheckStatus = null;
                    releasesLoading = true;
                    releasesFailed = false;
                    rebuildRows();
                    fetchReleases();
                },
                "Сбросить",
                ignored -> {
                    ColgramConfig.setUpdateRepo(ColgramConfig.DEFAULT_UPDATE_REPO);
                    quickCheckStatus = null;
                    releasesLoading = true;
                    releasesFailed = false;
                    rebuildRows();
                    fetchReleases();
                }
        );
    }

    private void fetchReleases() {
        fetchReleases(false);
    }

    private void fetchReleases(final boolean notifyManualCheck) {
        final String repo = getColgramRepo();
        if (!safeExecute(() -> {
            List<ReleaseInfo> found = new ArrayList<>();
            final boolean ok = withRetry("fetchReleases", () -> {
                found.clear();
                JSONArray arr = getJsonArray("https://api.github.com/repos/" + repo + "/releases?per_page=20");
                if (arr == null) return false;
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject rel = arr.optJSONObject(i);
                    if (rel == null) continue;
                    String tag = rel.optString("tag_name", "");
                    String name = rel.optString("name", "");
                    if (name.isEmpty()) name = tag;
                    String body = rel.optString("body", "");
                    boolean prerelease = rel.optBoolean("prerelease", false);
                    String published = rel.optString("published_at", "");
                    if (published.length() >= 10) published = published.substring(0, 10);

                    List<ColgramUpdatePolicy.ApkAsset> apkAssets = new ArrayList<>();
                    HashMap<String, String> shaByName = new HashMap<>();
                    HashMap<String, Long> sizeByUrl = new HashMap<>();
                    String shaSumsUrl = null;
                    JSONArray assets = rel.optJSONArray("assets");
                    if (assets != null) {
                        for (int a = 0; a < assets.length(); a++) {
                            JSONObject asset = assets.optJSONObject(a);
                            if (asset == null) continue;
                            String an = asset.optString("name", "");
                            String dl = asset.optString("browser_download_url", "");
                            if (dl.isEmpty()) continue;
                            String low = an.toLowerCase(Locale.US);
                            if (low.endsWith(".apk")) {
                                long sz = asset.optLong("size", -1L);
                                apkAssets.add(new ColgramUpdatePolicy.ApkAsset(an, dl, sz));
                                sizeByUrl.put(dl, sz);
                            } else if (low.endsWith(".sha256")) {
                                shaByName.put(low, dl);
                            } else if ("sha256sums.txt".equals(low)) {
                                shaSumsUrl = dl;
                            }
                        }
                    }
                    ColgramUpdatePolicy.ApkAsset bestApk = ColgramUpdatePolicy.pickBestApkAsset(
                            apkAssets, Build.SUPPORTED_ABIS, isKolitiFlavor());
                    if (bestApk == null || bestApk.downloadUrl.isEmpty()) continue;

                    String apkUrl = bestApk.downloadUrl;
                    Long szObj = sizeByUrl.get(apkUrl);
                    long size = szObj != null ? szObj : bestApk.sizeBytes;
                    String exactShaKey = (bestApk.name + ".sha256").toLowerCase(Locale.US);
                    String shaUrl = shaByName.containsKey(exactShaKey) ? shaByName.get(exactShaKey) : shaSumsUrl;
                    String shaFromBody = ColgramUpdatePolicy.extractSha256FromText(body, bestApk.name);
                    StringBuilder sub = new StringBuilder();
                    if (ColgramUpdatePolicy.isSameReleaseTag(tag, BuildVars.BUILD_VERSION_STRING)) {
                        sub.append("установлена • ");
                    } else if (ColgramUpdater.isNewerTag(tag, BuildVars.BUILD_VERSION_STRING)) {
                        sub.append("новее текущей • ");
                    }
                    if (prerelease) sub.append("pre-release • ");
                    if (size > 0) sub.append(formatSize(size)).append(" • ");
                    sub.append(published.isEmpty() ? tag : published);
                    if (ColgramUpdater.isValidSha256Hex(shaFromBody)) sub.append(" • SHA-256");

                    found.add(new ReleaseInfo(
                            tag,
                            name.isEmpty() ? tag : name,
                            sub.toString(),
                            apkUrl,
                            shaFromBody,
                            shaUrl,
                            size,
                            rel.optString("html_url", "")));
                }
                return true;
            });
            boolean success = ok;
            if (!success) {
                found.clear();
                success = fetchReleasesFromAtomFallback(repo, found);
            }
            if (!success) {
                found.clear();
                success = fetchLatestReleaseRedirectFallback(repo, found);
            }
            final List<ReleaseInfo> result = found;
            final boolean finalSuccess = success;
            mainHandler.post(() -> {
                if (destroyed) return;
                releases.clear();
                releases.addAll(result);
                releasesLoading = false;
                releasesFailed = !finalSuccess;
                if (notifyManualCheck) {
                    if (!finalSuccess) {
                        quickCheckStatus = "Ошибка проверки: сеть";
                    } else {
                        ReleaseInfo bestNewer = null;
                        for (ReleaseInfo r : releases) {
                            if (r == null || r.tag == null || r.tag.isEmpty()) continue;
                            if (!ColgramUpdater.isNewerTag(r.tag, BuildVars.BUILD_VERSION_STRING)) continue;
                            if (bestNewer == null || ColgramUpdatePolicy.compareReleaseTags(r.tag, bestNewer.tag) > 0) {
                                bestNewer = r;
                            }
                        }
                        if (bestNewer != null) {
                            quickCheckStatus = "Доступна версия " + bestNewer.tag;
                            rebuildRows();
                            String sizeBadge = bestNewer.sizeBytes > 0L ? (formatSize(bestNewer.sizeBytes) + " • ") : "";
                            confirmInstall(new Row(2, "Обновление " + bestNewer.tag,
                                    sizeBadge + "Новая сборка готова к установке", false, ACTION_NONE,
                                    bestNewer.apkUrl, bestNewer.sha256, bestNewer.sha256Url,
                                    bestNewer.sizeBytes, bestNewer.tag, bestNewer.pageUrl));
                            return;
                        }
                        quickCheckStatus = "Установлена актуальная версия";
                    }
                }
                rebuildRows();
            });
        })) {
            releasesLoading = false;
            if (notifyManualCheck) {
                quickCheckStatus = null;
            }
        }
    }

    private void fetchUpstreamTags() {
        if (!safeExecute(() -> {
            List<String> found = new ArrayList<>();
            java.util.LinkedHashSet<String> seen = new java.util.LinkedHashSet<>();

            // 1. Direct gradle.properties on master (zero GitHub API rate limit, detects 13.x even after Git tags stopped)
            try {
                String propsText = fetchTextResilient(
                        "https://raw.githubusercontent.com/" + UPSTREAM_REPO + "/master/gradle.properties");
                String headVer = ColgramUpdatePolicy.parseUpstreamVersionFromGradleProperties(propsText);
                if (headVer != null && !headVer.isEmpty() && seen.add(headVer)) {
                    found.add(headVer);
                }
            } catch (Throwable ignored) {}

            // 2. Recent commits ("update to 13.4.6 (7412)")
            try {
                JSONArray commits = getJsonArray("https://api.github.com/repos/" + UPSTREAM_REPO + "/commits?per_page=25");
                if (commits != null) {
                    for (int i = 0; i < commits.length(); i++) {
                        JSONObject item = commits.optJSONObject(i);
                        if (item == null) continue;
                        JSONObject commitObj = item.optJSONObject("commit");
                        String msg = commitObj != null ? commitObj.optString("message", "") : "";
                        String ver = ColgramUpdatePolicy.parseCommitUpdateVersion(msg);
                        if (ver != null && !ver.isEmpty() && seen.add(ver)) {
                            found.add(ver);
                        }
                    }
                }
            } catch (Throwable ignored) {}

            // 3. Git tags API + tags.atom fallback
            final List<String> tagList = new ArrayList<>();
            final boolean ok = withRetry("fetchUpstreamTags", () -> {
                tagList.clear();
                JSONArray arr = getJsonArray("https://api.github.com/repos/" + UPSTREAM_REPO + "/tags?per_page=40");
                if (arr == null) return false;
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject t = arr.optJSONObject(i);
                    if (t == null) continue;
                    String name = t.optString("name", "");
                    if (!name.isEmpty()) tagList.add(name);
                }
                return true;
            });
            boolean tagOk = ok;
            if (!tagOk) {
                tagList.clear();
                tagOk = fetchUpstreamTagsFromAtomFallback(tagList);
            }
            for (String tag : tagList) {
                if (seen.add(tag)) {
                    found.add(tag);
                }
            }
            final List<String> result = found;
            final boolean finalSuccess = !found.isEmpty() || tagOk;
            mainHandler.post(() -> {
                if (destroyed) return;
                upstreamTags.clear();
                upstreamTags.addAll(result);
                tagsLoading = false;
                tagsFailed = !finalSuccess;
                rebuildRows();
            });
        })) {
            tagsLoading = false;
        }
    }

    /**
     * A non-2xx HTTP answer, carrying its status code as DATA.
     *
     * withRetry() needs to know whether a failure is worth repeating. Deriving that from
     * the message text would drift the moment a message is reworded, and stashing the code
     * in a field only held because this screen happens to use a single-thread executor —
     * a constraint that silently breaks if the pool is ever widened. Throwing the code
     * removes both hazards.
     */
    private static final class HttpStatusException extends java.io.IOException {
        final int code;

        HttpStatusException(int code, String message) {
            super(message);
            this.code = code;
        }
    }

    /**
     * Fetch and parse a JSON array from the GitHub API.
     *
     * Two things this must get right, both learned the hard way:
     *
     *  1. `User-Agent` is MANDATORY. GitHub's API answers **403** to any request without one
     *     — verified directly: `curl -H "User-Agent:" .../tags` → 403, the same request with a
     *     UA → 200. A UA that names the app is the documented requirement, and a 403 here is
     *     indistinguishable from "repo unreachable" unless it is logged.
     *
     *  2. IPv4 is forced first. `api.telegram.org` publishes AAAA records and a device with no
     *     routable IPv6 will hang on them for the whole timeout; routing every outbound call
     *     through the same policy keeps this screen consistent with the Bot API path instead of
     *     re-learning the same lesson per call site.
     */
    private JSONArray getJsonArray(String urlStr) throws Exception {
        try {
            org.colgram.core.ColgramBotSync.applyIpv4Policy();
        } catch (Throwable ignored) {}

        // Primary path: ColgramHttp routes via RFC 1928 ATYP=3 SOCKS5 to local DPI bypass
        // (127.0.0.1:9876 -> DoH IPv4 + native ByeDPI SNI-split) or direct native desync without VPN.
        Throwable primaryErr = null;
        try {
            ColgramHttp.Response resp = ColgramHttp.get(urlStr);
            if (resp.code >= 200 && resp.code < 300 && resp.body != null) {
                String trimmed = resp.body.trim();
                if (trimmed.isEmpty()) {
                    return null;
                }
                if (trimmed.startsWith("[")) {
                    return new JSONArray(trimmed);
                }
                if (trimmed.startsWith("{")) {
                    JSONObject obj = new JSONObject(trimmed);
                    if (obj.has("message")) {
                        Log.w(TAG, "GitHub API: " + obj.optString("message"));
                    }
                    return null;
                }
            }
            primaryErr = new HttpStatusException(resp.code, "HTTP " + resp.code + " for " + urlStr);
        } catch (Throwable t) {
            primaryErr = t;
        }

        // Secondary fallback: Browser route connection (supports explicit WARP/SOCKS5/WebView proxy).
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) ColgramBrowserRoutes.openConnection(new URL(urlStr));
            conn.setConnectTimeout(12000);
            conn.setReadTimeout(12000);
            conn.setRequestProperty("Accept", "application/vnd.github+json");
            conn.setRequestProperty("User-Agent", org.colgram.core.ColgramPolymorphicStealth.pickBrowserUserAgent());
            int code = conn.getResponseCode();
            InputStream is = (code >= 200 && code < 300) ? conn.getInputStream() : conn.getErrorStream();
            if (is == null) {
                throw new HttpStatusException(code, "No body HTTP " + code);
            }
            BufferedReader r = new BufferedReader(new InputStreamReader(is, "UTF-8"));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null) sb.append(line);
            r.close();
            if (code < 200 || code >= 300) {
                Log.w(TAG, "getJsonArray fallback: HTTP " + code + " for " + urlStr);
                throw new HttpStatusException(code, "HTTP " + code + " for " + urlStr);
            }
            String body = sb.toString().trim();
            if (body.isEmpty()) {
                return null;
            }
            if (body.startsWith("{")) {
                JSONObject obj = new JSONObject(body);
                if (obj.has("message")) {
                    Log.w(TAG, "GitHub API: " + obj.optString("message"));
                }
                return null;
            }
            return new JSONArray(body);
        } catch (Throwable fallbackErr) {
            if (primaryErr instanceof Exception) throw (Exception) primaryErr;
            if (fallbackErr instanceof Exception) throw (Exception) fallbackErr;
            throw new java.io.IOException(fallbackErr);
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private String fetchTextResilient(String urlStr) {
        try {
            ColgramHttp.Response resp = ColgramHttp.get(urlStr);
            if (resp.code >= 200 && resp.code < 300 && resp.body != null && !resp.body.trim().isEmpty()) {
                return resp.body;
            }
        } catch (Throwable ignored) {}
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) ColgramBrowserRoutes.openConnection(new URL(urlStr));
            conn.setConnectTimeout(12000);
            conn.setReadTimeout(12000);
            conn.setRequestProperty("Accept", "application/atom+xml, application/xml, text/xml;q=0.9, */*;q=0.8");
            conn.setRequestProperty("User-Agent", org.colgram.core.ColgramPolymorphicStealth.pickBrowserUserAgent());
            int code = conn.getResponseCode();
            if (code >= 200 && code < 300) {
                try (BufferedReader r = new BufferedReader(new InputStreamReader(conn.getInputStream(), "UTF-8"))) {
                    StringBuilder sb = new StringBuilder();
                    String line;
                    while ((line = r.readLine()) != null) sb.append(line).append('\n');
                    return sb.toString();
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (conn != null) conn.disconnect();
        }
        return null;
    }

    private boolean fetchReleasesFromAtomFallback(String repo, List<ReleaseInfo> out) {
        String xml = fetchTextResilient("https://github.com/" + repo + "/releases.atom");
        if (xml == null || xml.isEmpty()) return false;
        List<ColgramUpdatePolicy.AtomReleaseEntry> entries = ColgramUpdatePolicy.parseGithubAtomEntries(xml);
        if (entries.isEmpty()) return false;
        boolean wantKoliti = isKolitiFlavor();
        for (ColgramUpdatePolicy.AtomReleaseEntry entry : entries) {
            if (!ColgramUpdatePolicy.isColgramAppReleaseTag(entry.tag)) continue;
            String apkName = ColgramUpdatePolicy.expectedReleaseApkName(entry.tag, wantKoliti);
            String apkUrl = ColgramUpdatePolicy.buildGithubReleaseAssetUrl(repo, entry.tag, apkName);
            if (apkUrl.isEmpty()) continue;
            String shaUrl = ColgramUpdatePolicy.buildGithubReleaseAssetUrl(repo, entry.tag, apkName + ".sha256");
            StringBuilder sub = new StringBuilder();
            if (ColgramUpdatePolicy.isSameReleaseTag(entry.tag, BuildVars.BUILD_VERSION_STRING)) {
                sub.append("установлена • ");
            } else if (ColgramUpdater.isNewerTag(entry.tag, BuildVars.BUILD_VERSION_STRING)) {
                sub.append("новее текущей • ");
            }
            sub.append(entry.updatedDate.isEmpty() ? entry.tag : entry.updatedDate);
            out.add(new ReleaseInfo(
                    entry.tag,
                    entry.title.isEmpty() ? entry.tag : entry.title,
                    sub.toString(),
                    apkUrl,
                    null,
                    shaUrl,
                    -1L,
                    entry.htmlUrl));
        }
        return !out.isEmpty();
    }

    private boolean fetchLatestReleaseRedirectFallback(String repo, List<ReleaseInfo> out) {
        try {
            String loc = ColgramHttp.resolveRedirectLocation(
                    "https://github.com/" + repo + "/releases/latest", 12_000, 12_000);
            String tag = ColgramUpdatePolicy.extractTagFromReleaseLocation(loc);
            if (!ColgramUpdatePolicy.isColgramAppReleaseTag(tag)) return false;
            String apkName = ColgramUpdatePolicy.expectedReleaseApkName(tag, isKolitiFlavor());
            String apkUrl = ColgramUpdatePolicy.buildGithubReleaseAssetUrl(repo, tag, apkName);
            if (apkUrl.isEmpty()) return false;
            long size = -1L;
            try {
                ColgramHttp.BinaryStreamProbe p = ColgramHttp.probeBinaryStream(apkUrl, 12_000, 12_000, false);
                if (p.httpCode >= 200 && p.httpCode < 300 && p.totalBytes > 0L) {
                    size = p.totalBytes;
                }
            } catch (Throwable ignored) {}
            String shaUrl = ColgramUpdatePolicy.buildGithubReleaseAssetUrl(repo, tag, apkName + ".sha256");
            StringBuilder sub = new StringBuilder();
            if (ColgramUpdatePolicy.isSameReleaseTag(tag, BuildVars.BUILD_VERSION_STRING)) {
                sub.append("установлена • ");
            } else if (ColgramUpdater.isNewerTag(tag, BuildVars.BUILD_VERSION_STRING)) {
                sub.append("новее текущей • ");
            }
            if (size > 0L) sub.append(formatSize(size)).append(" • ");
            sub.append(tag);
            out.add(new ReleaseInfo(
                    tag,
                    "Colgram " + tag,
                    sub.toString(),
                    apkUrl,
                    null,
                    shaUrl,
                    size,
                    "https://github.com/" + repo + "/releases/tag/" + tag));
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private boolean fetchUpstreamTagsFromAtomFallback(List<String> out) {
        String xml = fetchTextResilient("https://github.com/" + UPSTREAM_REPO + "/tags.atom");
        if (xml == null || xml.isEmpty()) return false;
        List<ColgramUpdatePolicy.AtomReleaseEntry> entries = ColgramUpdatePolicy.parseGithubAtomEntries(xml);
        for (ColgramUpdatePolicy.AtomReleaseEntry entry : entries) {
            if (!entry.tag.isEmpty()) {
                out.add(entry.tag);
            }
        }
        return !out.isEmpty();
    }

    /**
     * Run a fetch body with bounded retries and exponential backoff.
     *
     * Returns true if any attempt reported success. Retries are what stop one transient
     * network failure from latching a permanent error row on the screen.
     *
     * A hard client error short-circuits the loop: the server has already made a decision
     * and cannot be argued with. 408 (timeout) and 429 (rate limited) are excluded because
     * those ARE transient — retrying them is the whole point.
     */
    private boolean withRetry(String label, java.util.concurrent.Callable<Boolean> body) {
        for (int attempt = 1; attempt <= FETCH_ATTEMPTS; attempt++) {
            try {
                Boolean ok = body.call();
                if (Boolean.TRUE.equals(ok)) return true;
                Log.w(TAG, label + ": attempt " + attempt + "/" + FETCH_ATTEMPTS + " failed");
            } catch (HttpStatusException hse) {
                boolean permanent = hse.code >= 400 && hse.code < 500
                        && hse.code != 408 && hse.code != 429;
                Log.w(TAG, label + ": HTTP " + hse.code
                        + (permanent ? " is not retryable, giving up" : ", will retry"));
                if (permanent) return false;
            } catch (Throwable t) {
                Log.w(TAG, label + ": attempt " + attempt + "/" + FETCH_ATTEMPTS + " threw: "
                        + t.getMessage());
            }
            if (attempt < FETCH_ATTEMPTS) {
                try {
                    Thread.sleep(FETCH_RETRY_BASE_MS * attempt);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
        }
        return false;
    }

    private static String formatSize(long bytes) {
        if (bytes >= 1024L * 1024L) {
            return String.format(java.util.Locale.US, "%.1f МБ", bytes / (1024.0 * 1024.0));
        }
        return (bytes / 1024) + " КБ";
    }

    // ---------------------------------------------------------------- actions

    private void confirmInstall(Row row) {
        Activity act = getParentActivity();
        if (destroyed || isFinishing() || act == null || act.isFinishing() || act.isDestroyed() || getVisibleDialog() != null) return;
        String msg = row.title + "\n\n" + row.subtitle
                + "\n\nAPK будет скачан и установлен поверх текущего Colgram. Данные аккаунтов сохранятся.";
        if (row.url != null && !row.url.isEmpty()) {
            ColgramUiKit.showConfirmSheet(
                    act, resourceProvider, R.drawable.msg_download, "Установить сборку", msg,
                    "Скачать и установить", false, () -> downloadAndInstall(row),
                    "Открыть страницу", () -> {
                        Activity curAct = getParentActivity();
                        if (curAct != null && !curAct.isFinishing()) {
                            Browser.openUrl(curAct, row.url);
                        }
                    },
                    LocaleController.getString(R.string.Cancel), null
            );
        } else {
            ColgramUiKit.showConfirmSheet(
                    act, resourceProvider, R.drawable.msg_download, "Установить сборку", msg,
                    "Скачать и установить", false, () -> downloadAndInstall(row),
                    LocaleController.getString(R.string.Cancel), null
            );
        }
    }

    /**
     * Delegates OTA download to the unified {@link ColgramUpdater} 4-stream parallel Range worker
     * with a native live progress sheet showing exact MB/total, %, speed, ETA, Cancel, and Retry.
     */
    private void downloadAndInstall(Row row) {
        final Activity ctx = getParentActivity();
        if (ctx == null || row == null || row.apkUrl == null || row.apkUrl.isEmpty()) return;
        final String versionLabel = (row.tag != null && !row.tag.isEmpty()) ? row.tag : row.title;
        final String initPrimary = row.sizeBytes > 0L
                ? ColgramUpdatePolicy.formatSizeAndPercent(0L, row.sizeBytes)
                : "Подключение к серверу…";

        final ColgramUiKit.ProgressSheetHandle[] handleRef = new ColgramUiKit.ProgressSheetHandle[1];
        final Runnable[] retryRef = new Runnable[1];

        final ColgramUpdater.ExtendedDownloadProgressListener listener =
                new ColgramUpdater.ExtendedDownloadProgressListener() {
                    @Override
                    public void onDetailedProgress(int percent, long downloadedBytes, long totalBytes,
                                                   long bytesPerSec, int streams,
                                                   String primaryLine, String secondaryLine) {
                        ColgramUiKit.ProgressSheetHandle progress = handleRef[0];
                        if (!destroyed && progress != null && progress.isShowing()) {
                            progress.setDownloadProgress(percent, primaryLine, secondaryLine);
                        }
                    }

                    @Override
                    public void onProgress(int percent, long downloadedBytes, long totalBytes, String statusText) {
                        // Rendered via onDetailedProgress to keep UI smooth without double redraws.
                    }

                    @Override
                    public void onComplete(boolean success, File apkFile, String message) {
                        ColgramUiKit.ProgressSheetHandle progress = handleRef[0];
                        if (success || (message != null && message.contains("отменена"))) {
                            try {
                                if (progress != null) progress.dismiss();
                            } catch (Throwable ignored) {}
                            if (!destroyed) rebuildRows();
                            return;
                        }
                        if (!destroyed && progress != null && progress.isShowing()) {
                            progress.showErrorWithRetry(message, retryRef[0]);
                        } else if (!destroyed) {
                            ColgramUiKit.showNotice(ColgramVersionsActivity.this, R.drawable.msg_info,
                                    message == null || message.isEmpty() ? "Не удалось скачать обновление" : message,
                                    true);
                        }
                        if (!destroyed) rebuildRows();
                    }
                };

        retryRef[0] = () -> ColgramUpdater.downloadAndInstall(
                ctx.getApplicationContext(),
                row.apkUrl,
                versionLabel,
                row.sha256,
                row.sha256Url,
                row.sizeBytes,
                listener);

        handleRef[0] = ColgramUiKit.showOtaProgressSheet(
                ctx,
                resourceProvider,
                R.drawable.msg_download,
                "Загрузка " + versionLabel,
                initPrimary,
                "Подключение к каналу загрузки…",
                true,
                ColgramUpdater::cancelActiveDownload,
                retryRef[0]);
        retryRef[0].run();
        if (!destroyed) {
            rebuildRows();
        }
    }

    private void reattachActiveDownloadSheet() {
        final Activity ctx = getParentActivity();
        ColgramUpdater.DownloadSnapshot snap = ColgramUpdater.getActiveDownloadSnapshot();
        if (ctx == null || snap == null || !ColgramUpdater.isDownloadActive()) {
            rebuildRows();
            return;
        }
        final ColgramUiKit.ProgressSheetHandle[] handleRef = new ColgramUiKit.ProgressSheetHandle[1];
        final Runnable retryAction = () -> {
            if (snap.apkUrl != null && !snap.apkUrl.isEmpty()) {
                ColgramUiKit.startOtaDownloadWithSheet(
                        ctx, resourceProvider, snap.version, snap.apkUrl,
                        snap.expectedSha256, snap.sha256Url, snap.totalBytes);
            }
        };
        handleRef[0] = ColgramUiKit.showOtaProgressSheet(
                ctx,
                resourceProvider,
                R.drawable.msg_download,
                "Загрузка " + snap.version,
                snap.primaryText,
                snap.secondaryText,
                true,
                ColgramUpdater::cancelActiveDownload,
                retryAction);
        if (handleRef[0] != null) {
            handleRef[0].setDownloadProgress(snap.percent, snap.primaryText, snap.secondaryText);
        }
        ColgramUpdater.attachProgressListener(new ColgramUpdater.ExtendedDownloadProgressListener() {
            @Override
            public void onDetailedProgress(int percent, long downloadedBytes, long totalBytes,
                                           long bytesPerSec, int streams,
                                           String primaryLine, String secondaryLine) {
                ColgramUiKit.ProgressSheetHandle progress = handleRef[0];
                if (!destroyed && progress != null && progress.isShowing()) {
                    progress.setDownloadProgress(percent, primaryLine, secondaryLine);
                }
            }

            @Override
            public void onProgress(int percent, long downloadedBytes, long totalBytes, String statusText) {}

            @Override
            public void onComplete(boolean success, File apkFile, String message) {
                ColgramUiKit.ProgressSheetHandle progress = handleRef[0];
                if (success || (message != null && message.contains("отменена"))) {
                    if (progress != null) progress.dismiss();
                } else if (!destroyed && progress != null && progress.isShowing()) {
                    progress.showErrorWithRetry(message, retryAction);
                }
                if (!destroyed) rebuildRows();
            }
        });
    }

    /**
     * Explains honestly how Telegram base updates reach Colgram via signed OTA releases.
     */
    private void confirmTagBuild(Row row) {
        Activity act = getParentActivity();
        if (destroyed || isFinishing() || act == null || act.isFinishing() || act.isDestroyed() || getVisibleDialog() != null) return;
        String msg = "Выбранный тег " + row.tag + " — это исходный код официального Telegram.\n\n"
                + "Напрямую на телефоне пересобрать или установить его нельзя, так как требуются "
                + "патчи и подпись Colgram. Обновления базы Telegram поставляются в официальных "
                + "OTA-релизах Colgram (раздел «Сборки Colgram» выше).";
        ColgramUiKit.showConfirmSheet(
                act,
                resourceProvider,
                R.drawable.msg_download,
                row.title,
                msg,
                "Проверить релизы Colgram",
                false,
                this::triggerManualCheck,
                "Открыть GitHub Releases",
                () -> {
                    Activity curAct = getParentActivity();
                    if (curAct != null && !curAct.isFinishing()) {
                        Browser.openUrl(curAct, "https://github.com/" + getColgramRepo() + "/releases");
                    }
                },
                LocaleController.getString(R.string.Cancel),
                null
        );
    }

    // ---------------------------------------------------------------- adapter

    private class ListAdapter extends RecyclerListView.SelectionAdapter {
        private final Context mContext;

        public ListAdapter(Context context) {
            mContext = context;
        }

        @Override
        public int getItemCount() {
            return rows.size();
        }

        @Override
        public boolean isEnabled(RecyclerView.ViewHolder holder) {
            int pos = holder.getAdapterPosition();
            if (pos < 0 || pos >= rows.size()) return false;
            Row r = rows.get(pos);
            if (r.type == 0 || r.type == 5 || r.type == 10 || r.type == 11) return false;
            if (r.type == 4 && r.actionId == ACTION_NONE && r.url == null) return false;
            return true;
        }

        @Override
        public int getItemViewType(int position) {
            if (position < 0 || position >= rows.size()) return 0;
            Row row = rows.get(position);
            int type = row.type;
            if (type == 10) return 10;
            if (type == 11) return 11;
            if (type == 0) return 0;
            if (type == 1) return 1;
            if (type == 5) return 5;
            return 3;
        }

        @Override
        public RecyclerView.ViewHolder onCreateViewHolder(ViewGroup parent, int viewType) {
            View view;
            if (viewType == 10) {
                view = new ColgramMenuChrome.HeroBannerCell(mContext);
                view.setTag(RecyclerListView.TAG_NOT_SECTION);
            } else if (viewType == 11) {
                view = new ColgramUiKit.KolitiTipBannerCell(mContext, resourceProvider);
                view.setTag(RecyclerListView.TAG_NOT_SECTION);
            } else if (viewType == 0) {
                view = new HeaderCell(mContext);
            } else if (viewType == 1) {
                view = new TextCheckCell(mContext);
            } else if (viewType == 5) {
                view = new ShadowSectionCell(mContext);
            } else if (viewType == 3) {
                view = new TextDetailSettingsCell(mContext);
            } else {
                view = new TextSettingsCell(mContext);
            }
            return new RecyclerListView.Holder(view);
        }

        @Override
        public void onBindViewHolder(RecyclerView.ViewHolder holder, int position) {
            if (position < 0 || position >= rows.size()) return;
            Row row = rows.get(position);
            holder.itemView.setTag(ColgramSpotlightOverlay.TAG_GUIDE_KEY, null);
            if (row.title != null && row.title.startsWith("Colgram Client")) {
                holder.itemView.setTag(ColgramSpotlightOverlay.TAG_GUIDE_KEY, "guide_updates_flavor");
            } else if (row.type == 2 && (position == 0 || rows.get(position - 1).type != 2)) {
                holder.itemView.setTag(ColgramSpotlightOverlay.TAG_GUIDE_KEY, "guide_updates_list");
            } else if (row.type == 0 && row.title != null && row.title.startsWith("Сборки Colgram") && releases.isEmpty()) {
                holder.itemView.setTag(ColgramSpotlightOverlay.TAG_GUIDE_KEY, "guide_updates_list");
            } else if (row.actionId == ACTION_OPEN_ACTIVE_DOWNLOAD
                    || (row.actionId == ACTION_CHECK_NOW && row.title != null && row.title.startsWith("Проверить"))) {
                holder.itemView.setTag(ColgramSpotlightOverlay.TAG_GUIDE_KEY, "guide_updates_download");
            } else if (row.actionId == ACTION_TOGGLE_AUTO) {
                holder.itemView.setTag(ColgramSpotlightOverlay.TAG_GUIDE_KEY, "guide_updates_auto");
            }
            boolean divider = position + 1 < rows.size()
                    && rows.get(position + 1).type != 0 && rows.get(position + 1).type != 5;
            int vt = holder.getItemViewType();
            if (vt == 5) return;
            if (vt == 10) {
                ColgramMenuChrome.HeroBannerCell hero = (ColgramMenuChrome.HeroBannerCell) holder.itemView;
                String newestTag = findNewestUpstreamTag();
                boolean upstreamNewer = newestTag != null && org.colgram.core.ColgramUpdatePolicy.isUpstreamTelegramNewer(
                        BuildVars.BUILD_VERSION_STRING, newestTag);
                int accent = upstreamNewer ? ColgramMenuChrome.COLOR_AMBER : ColgramMenuChrome.COLOR_EMERALD;
                String pill = upstreamNewer ? "ОБНОВЛЕНИЕ" : "v" + BuildVars.BUILD_VERSION_STRING;
                String sub = releasesLoading || tagsLoading
                        ? "Синхронизация релизов Colgram и тегов DrKLO/Telegram…"
                        : (upstreamNewer
                                ? "Доступна новая база Telegram " + humanTag(newestTag) + " для пересборки Colgram"
                                : "Сборки с автопроверкой SHA-256 и прямой установкой APK");
                hero.bind(R.drawable.msg_download, accent,
                        "Версии Colgram",
                        sub,
                        pill,
                        "Релизы: " + releases.size(),
                        "Теги: " + upstreamTags.size(),
                        ColgramConfig.isAutoUpdateEnabled() ? "Авто: ВКЛ" : "Авто: ВЫКЛ");
                boolean heroLive = releasesLoading || tagsLoading || upstreamNewer || ColgramUpdater.isDownloadActive();
                hero.setLivePulse(heroLive, accent);
                ColgramMenuChrome.Motion.playHeroEntrance(hero);
            } else if (vt == 11) {
                ColgramUiKit.KolitiTipBannerCell tipCell = (ColgramUiKit.KolitiTipBannerCell) holder.itemView;
                String editionHint = isKolitiFlavor()
                        ? "У вас редакция Koliti AI (Qwen3.5-2B · NEXUS v40). Обновления качаются в 4 потока с проверкой SHA-256 без потери чатов."
                        : "У вас лёгкая «Основная» редакция без весов ИИ. Нажмите «Скачать Koliti AI (Qwen3.5-2B)» ниже, чтобы перейти на версию с офлайн ИИ напрямую из GitHub.";
                tipCell.bind(
                        "Подсказка Колити · Основная vs Koliti AI",
                        editionHint,
                        "Гайд",
                        ColgramMenuChrome.COLOR_EMERALD,
                        () -> ColgramGuideSheet.showGuide(ColgramVersionsActivity.this, ColgramGuideSheet.GUIDE_UPDATES));
            } else if (vt == 0) {
                HeaderCell hc = (HeaderCell) holder.itemView;
                hc.setText(row.title);
                ColgramMenuChrome.styleHeader(hc, 0xFF047857, 0xFF34D399);
            } else if (vt == 1) {
                TextCheckCell tc = (TextCheckCell) holder.itemView;
                ColgramMenuChrome.applyCheckIcon(tc, ColgramMenuChrome.COLOR_EMERALD, R.drawable.msg_retry);
                tc.setTextAndCheck(row.title, row.checked, divider);
            } else if (vt == 3) {
                TextDetailSettingsCell d = (TextDetailSettingsCell) holder.itemView;
                int iconRes = iconForRow(row);
                int iconColor = colorForRow(row);
                ColgramMenuChrome.applyDetailIcon(d, row.title, row.subtitle == null ? "" : row.subtitle, iconRes, iconColor, divider);
            } else {
                TextSettingsCell s = (TextSettingsCell) holder.itemView;
                ColgramMenuChrome.applySettingIcon(s, iconForRow(row), colorForRow(row));
                s.setTextAndValue(row.title, row.subtitle == null ? "" : row.subtitle, divider);
            }
        }

        private int iconForRow(Row row) {
            if (row.type == 2) return R.drawable.msg_download;
            if (row.type == 3) return R.drawable.msg_bots;
            if (row.actionId == ACTION_DOWNLOAD_KOLITI) return R.drawable.msg_download;
            if (row.actionId == ACTION_CHECK_NOW) return R.drawable.msg_retry;
            if (row.actionId == ACTION_EDIT_REPO) return R.drawable.msg_link;
            if (row.actionId == ACTION_RETRY_RELEASES || row.actionId == ACTION_RETRY_TAGS) return R.drawable.msg_retry;
            if (row.url != null) return R.drawable.msg_link;
            return R.drawable.msg_info;
        }

        private int colorForRow(Row row) {
            if (row.type == 2) return ColgramMenuChrome.COLOR_EMERALD;
            if (row.type == 3) return ColgramMenuChrome.COLOR_VIOLET;
            if (row.actionId == ACTION_DOWNLOAD_KOLITI) return ColgramMenuChrome.COLOR_EMERALD;
            if (row.actionId == ACTION_CHECK_NOW) return ColgramMenuChrome.COLOR_CYAN;
            if (row.actionId == ACTION_EDIT_REPO) return ColgramMenuChrome.COLOR_INDIGO;
            if (row.actionId == ACTION_RETRY_RELEASES || row.actionId == ACTION_RETRY_TAGS) return ColgramMenuChrome.COLOR_AMBER;
            if (row.url != null) return ColgramMenuChrome.COLOR_TEAL;
            return ColgramMenuChrome.COLOR_BLUE;
        }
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
                    } else if (ch instanceof ColgramUiKit.KolitiTipBannerCell) {
                        ((ColgramUiKit.KolitiTipBannerCell) ch).updateTheme();
                    }
                }
            }
            safeNotifyDataSetChanged();
        };
        list.add(new ThemeDescription(fragmentView, ThemeDescription.FLAG_BACKGROUND,
                null, null, null, null, Theme.key_windowBackgroundGray));
        list.add(new ThemeDescription(listView, ThemeDescription.FLAG_SELECTOR,
                null, null, null, null, Theme.key_listSelector));
        list.add(new ThemeDescription(listView, 0,
                new Class[]{HeaderCell.class}, new String[]{"textView"}, null, null, null, Theme.key_windowBackgroundWhiteBlueHeader));
        list.add(new ThemeDescription(listView, 0,
                new Class[]{TextCheckCell.class}, new String[]{"textView"}, null, null, null, Theme.key_windowBackgroundWhiteBlackText));
        list.add(new ThemeDescription(listView, 0,
                new Class[]{TextCheckCell.class}, new String[]{"checkBox"}, null, null, null, Theme.key_switchTrack));
        list.add(new ThemeDescription(listView, 0,
                new Class[]{TextCheckCell.class}, new String[]{"checkBox"}, null, null, null, Theme.key_switchTrackChecked));
        list.add(new ThemeDescription(listView, 0,
                new Class[]{TextSettingsCell.class}, new String[]{"textView"}, null, null, null, Theme.key_windowBackgroundWhiteBlackText));
        list.add(new ThemeDescription(listView, 0,
                new Class[]{TextSettingsCell.class}, new String[]{"valueTextView"}, null, null, null, Theme.key_windowBackgroundWhiteValueText));
        list.add(new ThemeDescription(listView, 0,
                new Class[]{TextDetailSettingsCell.class}, new String[]{"textView"}, null, null, null, Theme.key_windowBackgroundWhiteBlackText));
        list.add(new ThemeDescription(listView, 0,
                new Class[]{TextDetailSettingsCell.class}, new String[]{"valueTextView"}, null, null, null, Theme.key_windowBackgroundWhiteGrayText2));
        list.add(new ThemeDescription(listView, ThemeDescription.FLAG_TEXTCOLOR,
                new Class[]{View.class}, Theme.dividerPaint, null, null, Theme.key_divider));
        list.add(new ThemeDescription(listView, 0,
                new Class[]{ColgramMenuChrome.HeroBannerCell.class}, null, null, themeDelegate, Theme.key_windowBackgroundWhite));
        return list;
    }
}
