"""CG20 Workstream B patches: FileProvider OTA paths, LaunchActivity OTA resume & error notice, DataSettingsActivity storage cap sync."""
from __future__ import annotations

import os


def _patch_eol_variants(eol_patch_fn, filepath: str, anchors: list[str], replacement: str, desc: str) -> None:
    """Apply an idempotent EOL-normalized patch matching whichever anchor state the target file holds."""
    if os.path.exists(filepath):
        with open(filepath, "r", encoding="utf-8", errors="ignore") as f:
            norm = f.read().replace("\r\n", "\n")
        if replacement.replace("\r\n", "\n").strip() in norm:
            eol_patch_fn(filepath, replacement, replacement, desc)
            return
        for anchor in anchors:
            if anchor.replace("\r\n", "\n") in norm:
                eol_patch_fn(filepath, anchor, replacement, desc)
                return
    eol_patch_fn(filepath, anchors[-1], replacement, desc)


def _patch_provider_paths_ota(eol_patch_fn, provider_paths: str) -> None:
    """Expose OTA APK storage roots in FileProvider provider_paths.xml cleanly and idempotently."""
    desc = "provider_paths.xml expose external-files-path, external-cache-path, and cache-path for OTA APK installs"
    ota_block = (
        '    <external-files-path name="ext_files" path="."/>\n'
        '    <external-cache-path name="ext_cache" path="."/>\n'
        '    <cache-path name="int_cache" path="."/>'
    )
    if os.path.isfile(provider_paths):
        with open(provider_paths, "r", encoding="utf-8", errors="ignore") as f:
            norm = f.read().replace("\r\n", "\n")
        if (
            'name="ext_files"' in norm
            and 'name="ext_cache"' in norm
            and 'name="int_cache"' in norm
        ):
            return
        ext_anchor = '    <root-path name="external_files" path="/storage/" />'
        if ext_anchor in norm:
            eol_patch_fn(provider_paths, ext_anchor, ext_anchor + "\n" + ota_block, desc)
            return
        koliti_close = '    <files-path name="koliti_media" path="/koliti_media/"/>\n</paths>'
        if koliti_close in norm:
            eol_patch_fn(
                provider_paths,
                koliti_close,
                '    <files-path name="koliti_media" path="/koliti_media/"/>\n' + ota_block + "\n</paths>",
                desc,
            )
            return
    eol_patch_fn(provider_paths, "</paths>", ota_block + "\n</paths>", desc)


def apply(repo_path: str, patch_file_fn, eol_patch_fn) -> None:
    """Apply FileProvider OTA paths, LaunchActivity resume/error notice, and DataSettingsActivity storage sync."""
    # 1. TMessagesProj/src/main/res/xml/provider_paths.xml
    provider_paths = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "res", "xml", "provider_paths.xml"
    )
    _patch_provider_paths_ota(eol_patch_fn, provider_paths)

    # 2. LaunchActivity.java:
    #    - onResume() resumes pending OTA APK installation once unknown-sources permission is granted
    #    - checkAppUpdate(force=true) onError() displays a clear user-visible notice via ColgramUiKit
    launch_act = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "LaunchActivity.java"
    )
    _skip_ota_resume = False
    if os.path.isfile(launch_act):
        with open(launch_act, "r", encoding="utf-8", errors="ignore") as _lf:
            _skip_ota_resume = "COLGRAM_CG86_ONRESUME_OTA_CHECK = 1" in _lf.read()
    if not _skip_ota_resume:
        _patch_eol_variants(
            eol_patch_fn,
            launch_act,
            [
                """        checkAppUpdate(false, null);
        checkPendingColgramOtaUpdate();""",
                """        checkAppUpdate(false, null);""",
            ],
            """        checkAppUpdate(false, null);
        checkPendingColgramOtaUpdate();
        org.colgram.core.ColgramUpdater.resumePendingInstallIfAllowed(this);""",
            "LaunchActivity.java resume pending OTA install after unknown-sources permission grant",
        )
    _patch_eol_variants(
        eol_patch_fn,
        launch_act,
        [
            """                    @Override
                    public void onError(String error) {
                        if (progress != null) progress.end();
                    }"""
        ],
        """                    @Override
                    public void onError(String error) {
                        if (progress != null) progress.end();
                        if (!isFinishing() && !isDestroyed()) {
                            String detail = (error != null && !error.trim().isEmpty()) ? error.trim() : "проверьте сеть или прокси";
                            ColgramUiKit.showNotice(LaunchActivity.this, R.drawable.msg_info,
                                    "Не удалось проверить обновления: " + detail, true);
                        }
                    }""",
        "LaunchActivity.java show visible notice when manual OTA update check fails",
    )
    _skip_two_arg_sha = False
    if os.path.isfile(launch_act):
        with open(launch_act, "r", encoding="utf-8", errors="ignore") as _lf:
            _skip_two_arg_sha = "COLGRAM_CG86_TWO_ARG_SHA = 1" in _lf.read()
    if not _skip_two_arg_sha:
        _patch_eol_variants(
            eol_patch_fn,
            launch_act,
            [
                """                        org.colgram.core.ColgramUpdater.PendingUpdate pending = org.colgram.core.ColgramUpdater.getPendingUpdate();
                        String expectedSha = (pending != null && pending.expectedSha256 != null)
                                ? pending.expectedSha256
                                : org.colgram.core.ColgramUpdater.extractSha256FromText(releaseNotes);
                        showColgramPendingUpdateDialog(new org.colgram.core.ColgramUpdater.PendingUpdate(
                                newVersion, releaseNotes, downloadUrl, expectedSha));"""
            ],
            """                        org.colgram.core.ColgramUpdater.PendingUpdate pending = org.colgram.core.ColgramUpdater.getPendingUpdate();
                        String expectedSha = (pending != null && pending.expectedSha256 != null)
                                ? pending.expectedSha256
                                : org.colgram.core.ColgramUpdater.extractSha256FromText(releaseNotes);
                        long expectedSize = pending != null ? pending.expectedSizeBytes : -1L;
                        String shaUrl = pending != null ? pending.sha256Url : null;
                        showColgramPendingUpdateDialog(new org.colgram.core.ColgramUpdater.PendingUpdate(
                                newVersion, releaseNotes, downloadUrl, expectedSha, expectedSize, shaUrl));""",
            "LaunchActivity.java preserve expectedSizeBytes and sha256Url on manual OTA dialog",
        )
    _patch_eol_variants(
        eol_patch_fn,
        launch_act,
        [
            """                    "Скачать и установить",
                    sheet -> {
                        if (isFinishing() || isDestroyed()) return true;
                        org.colgram.core.ColgramUpdater.downloadAndInstall(
                                this, pending.downloadUrl, pending.version, pending.expectedSha256);
                        return true;
                    },"""
        ],
        """                    "Скачать и установить",
                    sheet -> {
                        if (isFinishing() || isDestroyed()) return true;
                        ColgramUiKit.startOtaDownloadWithSheet(
                                this, rp, pending.version, pending.downloadUrl,
                                pending.expectedSha256, pending.sha256Url, pending.expectedSizeBytes);
                        return true;
                    },""",
        "LaunchActivity.java open live OTA download progress sheet with MB/speed/ETA and Cancel/Retry",
    )

    # 3. DataSettingsActivity.java:
    #    - Sync colgramShowMemoryDialog & colgramMemoryRow with ColgramStorageCapEnforcer singular mode
    data_settings = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "DataSettingsActivity.java"
    )
    _patch_eol_variants(
        eol_patch_fn,
        data_settings,
        [
            """    private void colgramShowMemoryDialog() {
        final boolean enabled = org.colgram.core.ColgramConfig.isUnlimitedMemoryEnabled();
        ColgramUiKit.showConfirmSheet(
                getParentActivity(),
                getResourceProvider(),
                R.drawable.msg_archive,
                "Безлимитная память",
                "Включено: кэш медиа не ограничивается 300 МБ, просмотренные "
                        + "фото, видео и тексты остаются доступными всегда и хранятся внутри "
                        + "приложения, а не в галерее.\\n\\nВыключено: возвращается стандартное "
                        + "поведение Telegram с очисткой кэша.",
                enabled ? "Выключить" : "Включить",
                false,
                () -> {
                    boolean next = !org.colgram.core.ColgramConfig.isUnlimitedMemoryEnabled();
                    org.colgram.core.ColgramConfig.setUnlimitedMemoryEnabled(next);
                    org.colgram.core.ColgramUnlimitedMemory.apply(getContext(), next);
                    updateRows(true);
                },
                "Отмена",
                null
        );
    }"""
        ],
        """    private void colgramShowMemoryDialog() {
        final boolean singularActive = org.colgram.core.ColgramStorageCapEnforcer.isSingularInfiniteModeEnabled();
        final boolean enabled = !singularActive;
        ColgramUiKit.showConfirmSheet(
                getParentActivity(),
                getResourceProvider(),
                R.drawable.msg_archive,
                "Безлимитная память",
                "Включено: локальный кэш не ограничивается лимитом 512 МБ, просмотренные "
                        + "фото, видео и тексты остаются на диске.\\n\\nВыключено: активен "
                        + "сингулярный лимит 512 МБ на телефоне, а вся история медиа доступна в облаке ∞.",
                enabled ? "Выключить безлимит (512 МБ)" : "Включить безлимит",
                false,
                () -> {
                    boolean nextSingular = !org.colgram.core.ColgramStorageCapEnforcer.isSingularInfiniteModeEnabled();
                    org.colgram.core.ColgramStorageCapEnforcer.setSingularInfiniteModeEnabled(getContext(), nextSingular);
                    updateRows(true);
                },
                "Отмена",
                null
        );
    }""",
        "DataSettingsActivity.java sync colgramShowMemoryDialog with ColgramStorageCapEnforcer singular mode",
    )
    _patch_eol_variants(
        eol_patch_fn,
        data_settings,
        [
            """                    if (position == colgramMemoryRow) {
                        textCell.setIcon(0);
                        textCell.setTextAndValue("Безлимитная память Colgram",
                                org.colgram.core.ColgramConfig.isUnlimitedMemoryEnabled()
                                        ? "включена" : "выключена", true);
                        break;
                    }""",
            """                    if (position == colgramMemoryRow) {
                        textCell.setIcon(0);
                        textCell.setCanDisable(false);
                        textCell.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
                        textCell.setTextAndValue("Безлимитная память Colgram",
                                org.colgram.core.ColgramConfig.isUnlimitedMemoryEnabled()
                                        ? "включена" : "выключена", true);
                        break;
                    }""",
        ],
        """                    if (position == colgramMemoryRow) {
                        textCell.setIcon(0);
                        boolean singularActive = org.colgram.core.ColgramStorageCapEnforcer.isSingularInfiniteModeEnabled();
                        textCell.setTextAndValue("Безлимитная память Colgram",
                                singularActive ? ("лимит • " + org.colgram.core.ColgramStorageCapEnforcer.formatSingularSettingsSubtitle(getContext())) : "безлимит (облако ∞)",
                                true);
                        break;
                    }""",
        "DataSettingsActivity.java sync colgramMemoryRow subtitle with ColgramStorageCapEnforcer singular mode",
    )
