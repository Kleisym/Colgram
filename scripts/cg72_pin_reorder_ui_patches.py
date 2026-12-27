# -*- coding: utf-8 -*-
"""CG72 Pinned-Chat Reorder Handle Redesign & Tactile Lift Patches.

Upgrades Colgram's existing DialogCell pinned reorder handle (which previously used
hardcoded pink/rose active colors, per-cell Paint allocations, a boxy 10dp rect, and
no RTL/LTR background fade ramp) to ColgramAeroStyler.drawPinnedReorderHandle():
- Frosted-glass rounded capsule pill (34x26dp, full capsule radius 13dp) with 2x3 grip dots
- Dynamic theme accent (Day / Night / Custom Accent / Cyber #FF3344) — zero hardcoded rose
- Zero per-cell Paint allocations (shared cached Paints inside ColgramAeroStyler)
- Symmetric LTR & RTL soft horizontal fade ramp behind the handle so badges never clash
- Smooth drag-progress morph (0 -> 1 over 140ms) + soft accent lift halo + rounded drag card
- Gentle CLOCK_TICK haptic feedback on pinned-chat swap

Strictly 2-pass idempotent and EOL-preserving.
"""
from __future__ import annotations

import os


def _read_norm(path: str) -> tuple[str, str]:
    with open(path, "r", encoding="utf-8", errors="ignore", newline="") as fh:
        raw = fh.read()
    eol = "\r\n" if "\r\n" in raw else "\n"
    return raw.replace("\r\n", "\n"), eol


def _eol_replace(path: str, old: str, new: str, label: str, eol_patch_fn=None, marker: str = "") -> bool:
    if not os.path.isfile(path):
        return False
    norm, eol = _read_norm(path)
    if (marker and marker in norm) or new.replace("\r\n", "\n") in norm:
        return False
    old_norm = old.replace("\r\n", "\n")
    if old_norm not in norm:
        if eol_patch_fn is not None:
            return bool(eol_patch_fn(path, old, new, label))
        raise RuntimeError(f"cg72_pin_reorder_ui_patches: missing anchor for {label} in {path}")
    if eol_patch_fn is not None:
        return bool(eol_patch_fn(path, old, new, label))
    updated = norm.replace(old_norm, new.replace("\r\n", "\n"), 1).replace("\n", eol)
    with open(path, "w", encoding="utf-8", newline="") as fh:
        fh.write(updated)
    return True


_OLD_DIALOG_CELL_PILL = (
    "            if (drawReorder || reorderIconProgress != 0) {\n"
    "                float eased = CubicBezierInterpolator.EASE_OUT_QUINT.getInterpolation(Math.max(0f, Math.min(1f, reorderIconProgress)));\n"
    "                int iconW = Theme.dialogs_reorderDrawable != null ? Theme.dialogs_reorderDrawable.getIntrinsicWidth() : dp(20);\n"
    "                int iconH = Theme.dialogs_reorderDrawable != null ? Theme.dialogs_reorderDrawable.getIntrinsicHeight() : dp(20);\n"
    "                float cx = pinLeft + iconW / 2f;\n"
    "                float cy = pinTop + iconH / 2f;\n"
    "                float pillHalfW = dp(16);\n"
    "                float pillHalfH = dp(13.5f);\n"
    "                float maxRight = getMeasuredWidth() - dp(12);\n"
    "                if (!LocaleController.isRTL && cx + pillHalfW > maxRight) {\n"
    "                    cx = maxRight - pillHalfW;\n"
    "                } else if (LocaleController.isRTL && cx - pillHalfW < dp(12)) {\n"
    "                    cx = dp(12) + pillHalfW;\n"
    "                }\n"
    "                if (colgramReorderPillPaint == null) {\n"
    "                    colgramReorderPillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);\n"
    "                }\n"
    "                if (colgramReorderStrokePaint == null) {\n"
    "                    colgramReorderStrokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);\n"
    "                    colgramReorderStrokePaint.setStyle(Paint.Style.STROKE);\n"
    "                    colgramReorderStrokePaint.setStrokeWidth(Math.max(1f, AndroidUtilities.dpf2(0.9f)));\n"
    "                }\n"
    "                if (colgramReorderDotPaint == null) {\n"
    "                    colgramReorderDotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);\n"
    "                }\n"
    "                boolean dark = Theme.isCurrentThemeDark();\n"
    "                boolean cyber = dark && org.colgram.core.ColgramConfig.isCyberThemeEnabled();\n"
    "                int fillCol;\n"
    "                int strokeCol;\n"
    "                int dotCol;\n"
    "                if (colgramDragging) {\n"
    "                    fillCol = cyber ? 0xF038141E : (dark ? 0xF02B1C28 : 0xF5FCE7F3);\n"
    "                    strokeCol = cyber ? 0xDDFF4D5E : (dark ? 0xBBFB7185 : 0xAAE11D48);\n"
    "                    dotCol = dark ? 0xFFFFFFFF : 0xFFBE123C;\n"
    "                } else if (cyber) {\n"
    "                    fillCol = 0xEE221116;\n"
    "                    strokeCol = 0x70FF4D5E;\n"
    "                    dotCol = 0xFFFFDCE0;\n"
    "                } else if (dark) {\n"
    "                    fillCol = 0xEE1D2330;\n"
    "                    strokeCol = 0x3DFFFFFF;\n"
    "                    dotCol = 0xFFE2E8F0;\n"
    "                } else {\n"
    "                    fillCol = 0xF2EEF2F6;\n"
    "                    strokeCol = 0x260F172A;\n"
    "                    dotCol = 0xFF334155;\n"
    "                }\n"
    "                float scale = 0.80f + 0.20f * eased;\n"
    "                canvas.save();\n"
    "                canvas.scale(scale, scale, cx, cy);\n"
    "                colgramReorderPillPaint.setColor(fillCol);\n"
    "                colgramReorderPillPaint.setAlpha(Math.round(Color.alpha(fillCol) * eased));\n"
    "                colgramReorderStrokePaint.setColor(strokeCol);\n"
    "                colgramReorderStrokePaint.setAlpha(Math.round(Color.alpha(strokeCol) * eased));\n"
    "                rect.set(cx - pillHalfW, cy - pillHalfH, cx + pillHalfW, cy + pillHalfH);\n"
    "                canvas.drawRoundRect(rect, dp(10), dp(10), colgramReorderPillPaint);\n"
    "                canvas.drawRoundRect(rect, dp(10), dp(10), colgramReorderStrokePaint);\n"
    "\n"
    "                // Precision 6-dot tactile drag grip (2 cols x 3 rows)\n"
    "                colgramReorderDotPaint.setColor(dotCol);\n"
    "                colgramReorderDotPaint.setAlpha(Math.round(Color.alpha(dotCol) * eased));\n"
    "                float dotR = AndroidUtilities.dpf2(1.55f);\n"
    "                float dx = dp(3.4f);\n"
    "                float dy = dp(4.3f);\n"
    "                for (int row = -1; row <= 1; row++) {\n"
    "                    float py = cy + row * dy;\n"
    "                    canvas.drawCircle(cx - dx, py, dotR, colgramReorderDotPaint);\n"
    "                    canvas.drawCircle(cx + dx, py, dotR, colgramReorderDotPaint);\n"
    "                }\n"
    "                canvas.restore();\n"
    "            }"
)

_NEW_DIALOG_CELL_PILL = (
    "            if (drawReorder || reorderIconProgress != 0) {\n"
    "                // COLGRAM_CG72_PIN_REORDER_PILL = 1\n"
    "                org.telegram.ui.ColgramAeroStyler.drawPinnedReorderHandle(\n"
    "                        canvas,\n"
    "                        getMeasuredWidth(),\n"
    "                        pinLeft,\n"
    "                        pinTop,\n"
    "                        Theme.dialogs_reorderDrawable,\n"
    "                        reorderIconProgress,\n"
    "                        colgramReorderDragProgress,\n"
    "                        LocaleController.isRTL,\n"
    "                        Theme.getColor(Theme.key_windowBackgroundWhite, resourcesProvider),\n"
    "                        resourcesProvider\n"
    "                );\n"
    "            }"
)


def apply(repo_path: str, eol_patch_fn=None) -> bool:
    changed = False
    ui_dir = os.path.join(repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "ui")
    dc_path = os.path.join(ui_dir, "Cells", "DialogCell.java")
    da_path = os.path.join(ui_dir, "DialogsActivity.java")

    if os.path.isfile(dc_path):
        changed |= _eol_replace(
            dc_path,
            "    private boolean colgramDragging;\n"
            "    private Paint colgramReorderPillPaint;\n"
            "    private Paint colgramReorderStrokePaint;\n"
            "    private Paint colgramReorderDotPaint;",
            "    // COLGRAM_CG72_PIN_REORDER_FIELDS = 1\n"
            "    private boolean colgramDragging;\n"
            "    private float colgramReorderDragProgress;",
            "DialogCell replace per-cell reorder Paints with dragProgress field (CG72)",
            eol_patch_fn=eol_patch_fn,
            marker="COLGRAM_CG72_PIN_REORDER_FIELDS = 1",
        )

        changed |= _eol_replace(
            dc_path,
            _OLD_DIALOG_CELL_PILL,
            _NEW_DIALOG_CELL_PILL,
            "DialogCell draw redesigned frosted-glass pinned reorder handle pill (CG72)",
            eol_patch_fn=eol_patch_fn,
            marker="COLGRAM_CG72_PIN_REORDER_PILL = 1",
        )

        changed |= _eol_replace(
            dc_path,
            "        if (drawReorder || reorderIconProgress != 0.0f) {\n"
            "            if (drawReorder) {\n"
            "                if (reorderIconProgress < 1.0f) {\n"
            "                    reorderIconProgress += 16f / 170.0f;\n"
            "                    if (reorderIconProgress > 1.0f) {\n"
            "                        reorderIconProgress = 1.0f;\n"
            "                    }\n"
            "                    needInvalidate = true;\n"
            "                }\n"
            "            } else {\n"
            "                if (reorderIconProgress > 0.0f) {\n"
            "                    reorderIconProgress -= 16f / 170.0f;\n"
            "                    if (reorderIconProgress < 0.0f) {\n"
            "                        reorderIconProgress = 0.0f;\n"
            "                    }\n"
            "                    needInvalidate = true;\n"
            "                }\n"
            "            }\n"
            "        }",
            "        if (drawReorder || reorderIconProgress != 0.0f || colgramDragging || colgramReorderDragProgress != 0.0f) {\n"
            "            // COLGRAM_CG72_PIN_REORDER_ANIM = 1\n"
            "            if (drawReorder) {\n"
            "                if (reorderIconProgress < 1.0f) {\n"
            "                    reorderIconProgress += 16f / 170.0f;\n"
            "                    if (reorderIconProgress > 1.0f) {\n"
            "                        reorderIconProgress = 1.0f;\n"
            "                    }\n"
            "                    needInvalidate = true;\n"
            "                }\n"
            "            } else {\n"
            "                if (reorderIconProgress > 0.0f) {\n"
            "                    reorderIconProgress -= 16f / 170.0f;\n"
            "                    if (reorderIconProgress < 0.0f) {\n"
            "                        reorderIconProgress = 0.0f;\n"
            "                    }\n"
            "                    needInvalidate = true;\n"
            "                }\n"
            "            }\n"
            "            if (colgramDragging) {\n"
            "                if (colgramReorderDragProgress < 1.0f) {\n"
            "                    colgramReorderDragProgress += 16f / 140.0f;\n"
            "                    if (colgramReorderDragProgress > 1.0f) {\n"
            "                        colgramReorderDragProgress = 1.0f;\n"
            "                    }\n"
            "                    needInvalidate = true;\n"
            "                }\n"
            "            } else if (colgramReorderDragProgress > 0.0f) {\n"
            "                colgramReorderDragProgress -= 16f / 140.0f;\n"
            "                if (colgramReorderDragProgress < 0.0f) {\n"
            "                    colgramReorderDragProgress = 0.0f;\n"
            "                }\n"
            "                needInvalidate = true;\n"
            "            }\n"
            "        }",
            "DialogCell animate colgramReorderDragProgress smoothly (CG72)",
            eol_patch_fn=eol_patch_fn,
            marker="COLGRAM_CG72_PIN_REORDER_ANIM = 1",
        )

    if os.path.isfile(da_path):
        changed |= _eol_replace(
            da_path,
            "                    movingView = (DialogCell) viewHolder.itemView;\n"
            "                    ThemeBind.backgroundColor(movingView, Theme.key_windowBackgroundWhite, DialogsActivity.this.getResourceProvider());\n"
            "                    movingView.setElevation(dp(4));",
            "                    // COLGRAM_CG72_PIN_REORDER_LIFT = 1\n"
            "                    movingView = (DialogCell) viewHolder.itemView;\n"
            "                    ThemeBind.clear(movingView);\n"
            "                    movingView.setBackground(org.telegram.ui.ColgramAeroStyler.buildPinnedDragRowBackground(DialogsActivity.this.getResourceProvider()));\n"
            "                    movingView.setElevation(dp(8));",
            "DialogsActivity pinned drag row rounded elevated card surface (CG72)",
            eol_patch_fn=eol_patch_fn,
            marker="COLGRAM_CG72_PIN_REORDER_LIFT = 1",
        )

        changed |= _eol_replace(
            da_path,
            "            parentPage.dialogsAdapter.moveDialogs(parentPage.listView, fromIndex, toIndex);",
            "            parentPage.dialogsAdapter.moveDialogs(parentPage.listView, fromIndex, toIndex);\n"
            "            // COLGRAM_CG72_PIN_REORDER_HAPTIC = 1\n"
            "            try { recyclerView.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK, android.view.HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING); } catch (Throwable ignored) {}",
            "DialogsActivity gentle CLOCK_TICK haptic on pinned chat swap (CG72)",
            eol_patch_fn=eol_patch_fn,
            marker="COLGRAM_CG72_PIN_REORDER_HAPTIC = 1",
        )

    # CG72: MessagesStorage DEFERRED_INDEXES migration guards (runs after spam_storage_patches.py).
    ms_path = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "messenger", "MessagesStorage.java"
    )
    if os.path.isfile(ms_path):
        ms_norm, _ = _read_norm(ms_path)
        if "isDatabaseMigrationInProgress()" in ms_norm and "deferredIndexGlobalBusy" in ms_norm:
            changed |= _eol_replace(
                ms_path,
                "    public void colgramCheckpointWalIfIdle(boolean screenOff) {\n"
                "        try {\n"
                "            if (database == null || walCacheFile == null || !walCacheFile.isFile()) {\n"
                "                return;\n"
                "            }",
                "    public void colgramCheckpointWalIfIdle(boolean screenOff) {\n"
                "        try {\n"
                "            // colgram-cg72-guard-wal-migration\n"
                "            if (isDatabaseMigrationInProgress() || deferredIndexGlobalBusy.get()) {\n"
                "                return;\n"
                "            }\n"
                "            if (database == null || walCacheFile == null || !walCacheFile.isFile()) {\n"
                "                return;\n"
                "            }",
                "MessagesStorage.java guard colgramCheckpointWalIfIdle against DEFERRED_INDEXES migration (CG72)",
                eol_patch_fn=eol_patch_fn,
                marker="colgram-cg72-guard-wal-migration",
            )
            changed |= _eol_replace(
                ms_path,
                '                database.executeFast("PRAGMA journal_size_limit = 0").stepThis().dispose();\n'
                '                database.executeFast("VACUUM").stepThis().dispose();\n'
                '                database.executeFast("PRAGMA journal_size_limit = 10485760").stepThis().dispose();\n'
                '                try {\n'
                '                    database.executeFast("PRAGMA wal_checkpoint(PASSIVE)").stepThis().dispose(); // colgram-cg68-wal-passive-only\n'
                '                } catch (Throwable ignored) {}',
                '                if (!isDatabaseMigrationInProgress() && !deferredIndexGlobalBusy.get()) { // colgram-cg72-guard-vacuum-migration\n'
                '                    database.executeFast("PRAGMA journal_size_limit = 0").stepThis().dispose();\n'
                '                    database.executeFast("VACUUM").stepThis().dispose();\n'
                '                    database.executeFast("PRAGMA journal_size_limit = 10485760").stepThis().dispose();\n'
                '                    try {\n'
                '                        database.executeFast("PRAGMA wal_checkpoint(PASSIVE)").stepThis().dispose(); // colgram-cg68-wal-passive-only\n'
                '                    } catch (Throwable ignored) {}\n'
                '                }',
                "MessagesStorage.java guard VACUUM/wal_checkpoint against DEFERRED_INDEXES migration (CG72)",
                eol_patch_fn=eol_patch_fn,
                marker="colgram-cg72-guard-vacuum-migration",
            )

    return changed
