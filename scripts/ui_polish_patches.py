"""CG19/CG20 UI Polish Patches: Contrast Inks, ChatAttachAlert Tab Fix, Intro Morph, Cyber Keys, and Easter Egg Removal."""
from __future__ import annotations

import os
from typing import Callable, Optional, Sequence

PATCH_MISSES: list[str] = []
DEFAULT_EOL_PATCH_FN: Optional[Callable[[str, str, str, str], bool]] = None


def set_default_eol_patch_fn(fn: Optional[Callable[[str, str, str, str], bool]]) -> None:
    """Register fallback eol_patch_fn when apply(repo_path) is invoked with a single argument."""
    global DEFAULT_EOL_PATCH_FN
    DEFAULT_EOL_PATCH_FN = fn


def _record_miss(filepath: str, label: str) -> None:
    msg = f"ui_polish_patches: anchor missing for {label} in {filepath}"
    if msg not in PATCH_MISSES:
        PATCH_MISSES.append(msg)


def _read_norm(path: str) -> tuple[str, str]:
    with open(path, "r", encoding="utf-8", errors="ignore", newline="") as fh:
        raw = fh.read()
    eol = "\r\n" if "\r\n" in raw else "\n"
    return raw.replace("\r\n", "\n"), eol


def _write_if_changed(path: str, old_norm: str, new_norm: str, eol: str) -> bool:
    if new_norm == old_norm:
        return False
    out = new_norm.replace("\n", eol)
    with open(path, "w", encoding="utf-8", newline="") as fh:
        fh.write(out)
    return True


def _patch_eol_variants(
    filepath: str,
    anchors: Sequence[str],
    replacement: str,
    label: str,
    eol_patch_fn: Optional[Callable[[str, str, str, str], bool]] = None,
    marker: str = "",
) -> bool:
    """Apply an EOL-preserving, 2-pass idempotent, mtime-safe replacement."""
    if not os.path.isfile(filepath):
        return False
    norm, eol = _read_norm(filepath)
    repl_norm = replacement.replace("\r\n", "\n")
    if (marker and marker in norm) or (not marker and repl_norm and repl_norm in norm):
        return False
    eff_eol_fn = eol_patch_fn if eol_patch_fn is not None else DEFAULT_EOL_PATCH_FN
    for anchor in anchors:
        anchor_norm = anchor.replace("\r\n", "\n")
        if anchor_norm in norm:
            if eff_eol_fn is not None:
                return bool(eff_eol_fn(filepath, anchor, replacement, label))
            new_norm = norm.replace(anchor_norm, repl_norm, 1)
            return _write_if_changed(filepath, norm, new_norm, eol)
    _record_miss(filepath, label)
    if eff_eol_fn is not None and anchors:
        return bool(eff_eol_fn(filepath, anchors[0], replacement, label))
    return False


def _patch_login_activity(repo_path: str, eol_patch_fn=None) -> None:
    login_act = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "LoginActivity.java"
    )
    if not os.path.isfile(login_act):
        return

    # 1. PhoneNumberConfirmView.updateColors() — fix stock Telegram BLUE FAB & enforce contrast ink on accentPrimary
    _patch_eol_variants(
        login_act,
        [
            """        private void updateColors() {
            // colgram-cg19-phone-confirm-palette-v1
            ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve();
            fabButton.updateColors();
            fabTransform.setColor(0xFFFFFFFF);
            fabTransform.setBackgroundColor(pal.accentPrimary);
            fabButton.progressView.setProgressColor(0xFFFFFFFF);
            fabButton.setBackground(Theme.createSimpleSelectorCircleDrawable(AndroidUtilities.dp(56), pal.accentPrimary, pal.accentSecondary));
            android.graphics.drawable.GradientDrawable cardBg = new android.graphics.drawable.GradientDrawable();
            cardBg.setColor(pal.cardSurface);
            cardBg.setCornerRadius(AndroidUtilities.dp(16));
            cardBg.setStroke(Math.max(1, AndroidUtilities.dp(1)), pal.borderSubtle);
            popupLayout.setBackground(cardBg);
            confirmMessageView.setTextColor(pal.textSecondary);
            numberView.setTextColor(pal.textPrimary);
            editTextView.setTextColor(pal.textSecondary);
            editTextView.setBackground(Theme.createSimpleSelectorRoundRectDrawable(AndroidUtilities.dp(8), Color.TRANSPARENT, pal.accentSoft));
            confirmTextView.setTextColor(pal.accentPrimary);
            confirmTextView.setBackground(Theme.createSimpleSelectorRoundRectDrawable(AndroidUtilities.dp(8), Color.TRANSPARENT, pal.accentSoft));
        }""",
            """        private void updateColors() {
            fabTransform.setColor(Theme.getColor(Theme.key_chats_actionIcon));
            fabTransform.setBackgroundColor(Theme.getColor(Theme.key_chats_actionBackground));
            final int popupColor = Theme.getColor(Theme.key_dialogBackground);
            if (popupLayout.getBackground() == null) {
                popupLayout.setBackground(Theme.createRoundRectDrawable(AndroidUtilities.dp(12), popupColor));
            } else if (popupColor != popupLayoutColor) {
                Theme.setDrawableColor(popupLayout.getBackground(), popupColor);
                popupLayout.invalidate();
            }
            popupLayoutColor = popupColor;
            confirmMessageView.setTextColor(Theme.getColor(Theme.key_dialogTextGray2));
            numberView.setTextColor(Theme.getColor(Theme.key_dialogTextBlack));
            editTextView.setTextColor(Theme.getColor(Theme.key_changephoneinfo_image2));
            confirmTextView.setTextColor(Theme.getColor(Theme.key_changephoneinfo_image2));
            fabButton.updateColors();
        }""",
            """        private void updateColors() {
            fabTransform.setColor(Theme.getColor(Theme.key_chats_actionIcon));
            fabTransform.setBackgroundColor(Theme.getColor(Theme.key_chats_actionBackground));
            popupLayout.setBackground(Theme.createRoundRectDrawable(AndroidUtilities.dp(12), Theme.getColor(Theme.key_dialogBackground)));
            confirmMessageView.setTextColor(Theme.getColor(Theme.key_dialogTextGray2));
            numberView.setTextColor(Theme.getColor(Theme.key_dialogTextBlack));
            editTextView.setTextColor(Theme.getColor(Theme.key_changephoneinfo_image2));
            confirmTextView.setTextColor(Theme.getColor(Theme.key_changephoneinfo_image2));
            fabButton.updateColors();
        }""",
        ],
        """        private void updateColors() {
            // colgram-cg19-phone-confirm-palette-v1 colgram-cg20-contrast-v1
            ColgramAeroStyler.Palette pal = ColgramAeroStyler.Palette.resolve();
            fabButton.updateColors();
            fabTransform.setColor(pal.onAccentPrimary);
            fabTransform.setBackgroundColor(pal.accentPrimary);
            fabButton.progressView.setProgressColor(pal.onAccentPrimary);
            ThemeBind.clear(fabButton);
            fabButton.setBackground(Theme.createSimpleSelectorCircleDrawable(AndroidUtilities.dp(56), pal.accentPrimary, pal.accentSecondary));
            android.graphics.drawable.GradientDrawable cardBg = new android.graphics.drawable.GradientDrawable();
            cardBg.setColor(pal.cardSurface);
            cardBg.setCornerRadius(AndroidUtilities.dp(16));
            cardBg.setStroke(Math.max(1, AndroidUtilities.dp(1)), pal.borderSubtle);
            ThemeBind.clear(popupLayout);
            popupLayout.setBackground(cardBg);
            popupLayoutColor = pal.cardSurface;
            confirmMessageView.setTextColor(pal.textSecondary);
            numberView.setTextColor(pal.textPrimary);
            editTextView.setTextColor(pal.textSecondary);
            ThemeBind.clear(editTextView);
            editTextView.setBackground(Theme.createSimpleSelectorRoundRectDrawable(AndroidUtilities.dp(8), Color.TRANSPARENT, pal.accentSoft));
            confirmTextView.setTextColor(pal.accentPrimary);
            ThemeBind.clear(confirmTextView);
            confirmTextView.setBackground(Theme.createSimpleSelectorRoundRectDrawable(AndroidUtilities.dp(8), Color.TRANSPARENT, pal.accentSoft));
        }""",
        "LoginActivity.PhoneNumberConfirmView.updateColors Colgram palette & contrast ink",
        eol_patch_fn=eol_patch_fn,
        marker="fabTransform.setColor(pal.onAccentPrimary);",
    )

    # 2. PhoneNumberConfirmView.show()/dismiss() — 120Hz EASE_OUT_QUINT scale + sheetBgBottom blur canvas
    _patch_eol_variants(
        login_act,
        [
            """        private void show() {
            ValueAnimator anim = ValueAnimator.ofFloat(0, 1).setDuration(250);
            anim.addListener(new AnimatorListenerAdapter() {
                @Override
                public void onAnimationStart(Animator animation) {
                    fabContainer.setVisibility(GONE);

                    // TODO: Generify this code, currently it's a clone
                    float scaleFactor = 10;
                    int w = (int) (fragmentView.getMeasuredWidth() / scaleFactor);
                    int h = (int) (fragmentView.getMeasuredHeight() / scaleFactor);
                    Bitmap bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                    Canvas canvas = new Canvas(bitmap);
                    canvas.scale(1.0f / scaleFactor, 1.0f / scaleFactor);
                    canvas.drawColor(Theme.getColor(Theme.key_windowBackgroundWhite));
                    fragmentView.draw(canvas);
                    Utilities.stackBlurBitmap(bitmap, Math.max(8, Math.max(w, h) / 150));
                    blurredView.setBackground(new BitmapDrawable(getContext().getResources(), bitmap));
                    blurredView.setAlpha(0.0f);
                    blurredView.setVisibility(View.VISIBLE);

                    fragmentView.addView(PhoneNumberConfirmView.this);
                }

                @Override
                public void onAnimationEnd(Animator animation) {
                    if (AndroidUtilities.isAccessibilityTouchExplorationEnabled()) {
                        fabButton.requestFocus();
                    }
                }
            });
            anim.addUpdateListener(animation -> {
                float val = (float) animation.getAnimatedValue();
                fabTransform.setProgress(val);
                blurredView.setAlpha(val);
                dimmView.setAlpha(val);

                popupLayout.setAlpha(val);
                float scale = 0.5f + val * 0.5f;
                popupLayout.setScaleX(scale);
                popupLayout.setScaleY(scale);
            });
            anim.setInterpolator(CubicBezierInterpolator.DEFAULT);
            anim.start();
        }"""
        ],
        """        private void show() {
            // colgram-cg19-phone-confirm-anim-v1
            ValueAnimator anim = ValueAnimator.ofFloat(0, 1).setDuration(260);
            anim.addListener(new AnimatorListenerAdapter() {
                @Override
                public void onAnimationStart(Animator animation) {
                    fabContainer.setVisibility(GONE);

                    // TODO: Generify this code, currently it's a clone
                    float scaleFactor = 10;
                    int w = Math.max(1, (int) (fragmentView.getMeasuredWidth() / scaleFactor));
                    int h = Math.max(1, (int) (fragmentView.getMeasuredHeight() / scaleFactor));
                    Bitmap bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                    Canvas canvas = new Canvas(bitmap);
                    canvas.scale(1.0f / scaleFactor, 1.0f / scaleFactor);
                    canvas.drawColor(ColgramAeroStyler.Palette.resolve().sheetBgBottom);
                    fragmentView.draw(canvas);
                    Utilities.stackBlurBitmap(bitmap, Math.max(8, Math.max(w, h) / 150));
                    blurredView.setBackground(new BitmapDrawable(getContext().getResources(), bitmap));
                    blurredView.setAlpha(0.0f);
                    blurredView.setVisibility(View.VISIBLE);

                    fragmentView.addView(PhoneNumberConfirmView.this);
                }

                @Override
                public void onAnimationEnd(Animator animation) {
                    if (AndroidUtilities.isAccessibilityTouchExplorationEnabled()) {
                        fabButton.requestFocus();
                    }
                }
            });
            anim.addUpdateListener(animation -> {
                float val = (float) animation.getAnimatedValue();
                fabTransform.setProgress(val);
                blurredView.setAlpha(val);
                dimmView.setAlpha(val);

                popupLayout.setAlpha(val);
                float scale = 0.88f + val * 0.12f;
                popupLayout.setScaleX(scale);
                popupLayout.setScaleY(scale);
            });
            anim.setInterpolator(CubicBezierInterpolator.EASE_OUT_QUINT);
            anim.start();
        }""",
        "LoginActivity.PhoneNumberConfirmView.show crisp 120Hz animation",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg19-phone-confirm-anim-v1",
    )

    _patch_eol_variants(
        login_act,
        [
            """        private void dismiss() {
            if (dismissed) return;
            dismissed = true;

            callback.onDismiss(this);

            ValueAnimator anim = ValueAnimator.ofFloat(1, 0).setDuration(250);
            anim.addListener(new AnimatorListenerAdapter() {
                @Override
                public void onAnimationEnd(Animator animation) {
                    if (getParent() instanceof ViewGroup) {
                        ((ViewGroup) getParent()).removeView(PhoneNumberConfirmView.this);
                    }
                    fabContainer.setVisibility(VISIBLE);
                }
            });
            anim.addUpdateListener(animation -> {
                float val = (float) animation.getAnimatedValue();
                blurredView.setAlpha(val);
                dimmView.setAlpha(val);
                fabTransform.setProgress(val);
                popupLayout.setAlpha(val);

                float scale = 0.5f + val * 0.5f;
                popupLayout.setScaleX(scale);
                popupLayout.setScaleY(scale);
            });
            anim.setInterpolator(CubicBezierInterpolator.DEFAULT);
            anim.start();
        }"""
        ],
        """        private void dismiss() {
            // colgram-cg19-phone-confirm-dismiss-v1
            if (dismissed) return;
            dismissed = true;

            callback.onDismiss(this);

            ValueAnimator anim = ValueAnimator.ofFloat(1, 0).setDuration(200);
            anim.addListener(new AnimatorListenerAdapter() {
                @Override
                public void onAnimationEnd(Animator animation) {
                    if (getParent() instanceof ViewGroup) {
                        ((ViewGroup) getParent()).removeView(PhoneNumberConfirmView.this);
                    }
                    fabContainer.setVisibility(VISIBLE);
                }
            });
            anim.addUpdateListener(animation -> {
                float val = (float) animation.getAnimatedValue();
                blurredView.setAlpha(val);
                dimmView.setAlpha(val);
                fabTransform.setProgress(val);
                popupLayout.setAlpha(val);

                float scale = 0.88f + val * 0.12f;
                popupLayout.setScaleX(scale);
                popupLayout.setScaleY(scale);
            });
            anim.setInterpolator(CubicBezierInterpolator.EASE_OUT_QUINT);
            anim.start();
        }""",
        "LoginActivity.PhoneNumberConfirmView.dismiss crisp 120Hz animation",
        eol_patch_fn=eol_patch_fn,
        marker="// colgram-cg19-phone-confirm-dismiss-v1",
    )

    # 3. LoginActivity.onCustomTransitionAnimation() — fix Intro->Login morph & contrast ink
    _patch_eol_variants(
        login_act,
        [
            """            // colgram-cg19-intro-morph-palette-v1
            final ColgramAeroStyler.Palette colgramPal = ColgramAeroStyler.Palette.resolve();
            TransformableLoginButtonView transformButton = new TransformableLoginButtonView(fragmentView.getContext());
            transformButton.setButtonText(startMessagingButton.getPaint(), startMessagingButton.getText().toString());
            transformButton.setBackgroundColor(colgramPal.accentPrimary);
            transformButton.setColor(0xFFFFFFFF);""",
            """            TransformableLoginButtonView transformButton = new TransformableLoginButtonView(fragmentView.getContext());
            transformButton.setButtonText(startMessagingButton.getPaint(), startMessagingButton.getText().toString());""",
        ],
        """            // colgram-cg19-intro-morph-palette-v1 colgram-cg20-contrast-v1
            final ColgramAeroStyler.Palette colgramPal = ColgramAeroStyler.Palette.resolve();
            TransformableLoginButtonView transformButton = new TransformableLoginButtonView(fragmentView.getContext());
            transformButton.setButtonText(startMessagingButton.getPaint(), startMessagingButton.getText().toString());
            transformButton.setBackgroundColor(colgramPal.accentPrimary);
            transformButton.setColor(colgramPal.onAccentPrimary);""",
        "LoginActivity.onCustomTransitionAnimation transformButton contrast ink",
        eol_patch_fn=eol_patch_fn,
        marker="transformButton.setColor(colgramPal.onAccentPrimary);",
    )
    _patch_eol_variants(
        login_act,
        [
            """                    keyboardLinearLayout.setAlpha(1);
                    startMessagingButton.setVisibility(View.VISIBLE);
                    ThemeBind.backgroundColor(fragmentView, Theme.key_windowBackgroundWhite);
                    floatingButton.setButtonVisible(true, false);

                    FrameLayout frameLayout = (FrameLayout) fragmentView;
                    frameLayout.removeView(transformButton);

                    if (animationFinishCallback != null) {
                        AndroidUtilities.runOnUIThread(animationFinishCallback);
                        animationFinishCallback = null;
                    }
                    isAnimatingIntro = false;

                    callback.run();
                }
            });
            int bgColor = Theme.getColor(Theme.key_windowBackgroundWhite);""",
            """                    keyboardLinearLayout.setAlpha(1);
                    startMessagingButton.setVisibility(View.VISIBLE);
                    fragmentView.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));
                    floatingButton.setButtonVisible(true, false);

                    FrameLayout frameLayout = (FrameLayout) fragmentView;
                    frameLayout.removeView(transformButton);

                    if (animationFinishCallback != null) {
                        AndroidUtilities.runOnUIThread(animationFinishCallback);
                        animationFinishCallback = null;
                    }
                    isAnimatingIntro = false;

                    callback.run();
                }
            });
            int bgColor = Theme.getColor(Theme.key_windowBackgroundWhite);""",
        ],
        """                    keyboardLinearLayout.setAlpha(1);
                    startMessagingButton.setVisibility(View.VISIBLE);
                    ThemeBind.clear(fragmentView);
                    fragmentView.setBackgroundColor(colgramPal.sheetBgBottom);
                    floatingButton.setButtonVisible(true, false);

                    FrameLayout frameLayout = (FrameLayout) fragmentView;
                    frameLayout.removeView(transformButton);

                    if (animationFinishCallback != null) {
                        AndroidUtilities.runOnUIThread(animationFinishCallback);
                        animationFinishCallback = null;
                    }
                    isAnimatingIntro = false;

                    callback.run();
                }
            });
            int bgColor = colgramPal.sheetBgBottom;""",
        "LoginActivity.onCustomTransitionAnimation bgColor uses sheetBgBottom",
        eol_patch_fn=eol_patch_fn,
        marker="fragmentView.setBackgroundColor(colgramPal.sheetBgBottom);",
    )
    _patch_eol_variants(
        login_act,
        [
            """                transformButton.setTranslationX(fromX + (toX - fromX) * val);
                transformButton.setTranslationY(fromY + (toY - fromY) * val);
            });
            animator.setInterpolator(CubicBezierInterpolator.DEFAULT);"""
        ],
        """                transformButton.setTranslationX(fromX + (toX - fromX) * val);
                transformButton.setTranslationY(fromY + (toY - fromY) * val);
            });
            animator.setInterpolator(CubicBezierInterpolator.EASE_OUT_QUINT);""",
        "LoginActivity.onCustomTransitionAnimation EASE_OUT_QUINT",
        eol_patch_fn=eol_patch_fn,
    )

    # 4. LoginActivity.updateColors() — contrast ink on floatingButtonIcon & floatingButton.progressView
    _patch_eol_variants(
        login_act,
        [
            """        floatingButton.updateColors();
        floatingButtonIcon.setColor(0xFFFFFFFF);
        floatingButtonIcon.setBackgroundColor(pal.accentPrimary);
        floatingButton.progressView.setProgressColor(0xFFFFFFFF);
        floatingButton.setBackground(Theme.createSimpleSelectorCircleDrawable(dp(56), pal.accentPrimary, pal.accentSecondary));""",
            """        floatingButton.updateColors();
        floatingButtonIcon.setColor(0xFFFFFFFF);
        floatingButtonIcon.setBackgroundColor(pal.accentPrimary);
        floatingButton.setBackground(Theme.createSimpleSelectorCircleDrawable(dp(56), pal.accentPrimary, pal.accentSecondary));""",
        ],
        """        floatingButton.updateColors();
        floatingButtonIcon.setColor(pal.onAccentPrimary);
        floatingButtonIcon.setBackgroundColor(pal.accentPrimary);
        floatingButton.progressView.setProgressColor(pal.onAccentPrimary);
        floatingButton.setBackground(Theme.createSimpleSelectorCircleDrawable(dp(56), pal.accentPrimary, pal.accentSecondary));""",
        "LoginActivity.updateColors floatingButton contrast ink indicator",
        eol_patch_fn=eol_patch_fn,
        marker="floatingButton.progressView.setProgressColor(pal.onAccentPrimary);",
    )

    # 5. openFragmentButton & resetAccountButton — replace stock blue Theme keys with Colgram palette & contrast ink
    _patch_eol_variants(
        login_act,
        [
            """                ColgramAeroStyler.Palette colgramFragPal = ColgramAeroStyler.Palette.resolve();
                openFragmentButton.setBackground(Theme.createSimpleSelectorRoundRectDrawable(AndroidUtilities.dp(6), colgramFragPal.accentPrimary, colgramFragPal.accentSecondary));
                openFragmentButton.setOnClickListener(v -> {
                    try {
                        getContext().startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
                    } catch (Exception e) {
                        FileLog.e(e);
                    }
                });
                errorViewSwitcher.addView(openFragmentButton, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 52));

                openFragmentImageView = new RLottieImageView(context);
                openFragmentImageView.setAnimation(R.raw.fragment, 36, 36);
                openFragmentButton.addView(openFragmentImageView, LayoutHelper.createLinear(36, 36, Gravity.CENTER_VERTICAL, 0, 0, 2, 0));

                openFragmentButtonText = new TextView(context);
                openFragmentButtonText.setText(getString(R.string.OpenFragment));
                openFragmentButtonText.setTextColor(Color.WHITE);""",
            """                ThemeBind.selectorBackground(openFragmentButton, Theme.createSimpleSelectorRoundRectDrawable(AndroidUtilities.dp(6), Theme.getColor(Theme.key_changephoneinfo_image2), Theme.getColor(Theme.key_chats_actionPressedBackground)), ThemeBind.of(Theme.key_changephoneinfo_image2), ThemeBind.of(Theme.key_chats_actionPressedBackground));
                openFragmentButton.setOnClickListener(v -> {
                    try {
                        getContext().startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
                    } catch (Exception e) {
                        FileLog.e(e);
                    }
                });
                errorViewSwitcher.addView(openFragmentButton, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 52));

                openFragmentImageView = new RLottieImageView(context);
                openFragmentImageView.setAnimation(R.raw.fragment, 36, 36);
                openFragmentButton.addView(openFragmentImageView, LayoutHelper.createLinear(36, 36, Gravity.CENTER_VERTICAL, 0, 0, 2, 0));

                openFragmentButtonText = new TextView(context);
                openFragmentButtonText.setText(getString(R.string.OpenFragment));
                openFragmentButtonText.setTextColor(Color.WHITE);""",
            """                openFragmentButton.setBackground(Theme.createSimpleSelectorRoundRectDrawable(AndroidUtilities.dp(6), Theme.getColor(Theme.key_changephoneinfo_image2), Theme.getColor(Theme.key_chats_actionPressedBackground)));
                openFragmentButton.setOnClickListener(v -> {
                    try {
                        getContext().startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
                    } catch (Exception e) {
                        FileLog.e(e);
                    }
                });
                errorViewSwitcher.addView(openFragmentButton, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 52));

                openFragmentImageView = new RLottieImageView(context);
                openFragmentImageView.setAnimation(R.raw.fragment, 36, 36);
                openFragmentButton.addView(openFragmentImageView, LayoutHelper.createLinear(36, 36, Gravity.CENTER_VERTICAL, 0, 0, 2, 0));

                openFragmentButtonText = new TextView(context);
                openFragmentButtonText.setText(getString(R.string.OpenFragment));
                openFragmentButtonText.setTextColor(Color.WHITE);""",
        ],
        """                ColgramAeroStyler.Palette colgramFragPal = ColgramAeroStyler.Palette.resolve();
                ThemeBind.clear(openFragmentButton);
                openFragmentButton.setBackground(Theme.createSimpleSelectorRoundRectDrawable(AndroidUtilities.dp(6), colgramFragPal.accentPrimary, colgramFragPal.accentSecondary));
                openFragmentButton.setOnClickListener(v -> {
                    try {
                        getContext().startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
                    } catch (Exception e) {
                        FileLog.e(e);
                    }
                });
                errorViewSwitcher.addView(openFragmentButton, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 52));

                openFragmentImageView = new RLottieImageView(context);
                openFragmentImageView.setAnimation(R.raw.fragment, 36, 36);
                openFragmentButton.addView(openFragmentImageView, LayoutHelper.createLinear(36, 36, Gravity.CENTER_VERTICAL, 0, 0, 2, 0));

                openFragmentButtonText = new TextView(context);
                openFragmentButtonText.setText(getString(R.string.OpenFragment));
                openFragmentButtonText.setTextColor(colgramFragPal.onAccentPrimary);""",
        "LoginActivity openFragmentButton Colgram palette + contrast ink",
        eol_patch_fn=eol_patch_fn,
        marker="openFragmentButtonText.setTextColor(colgramFragPal.onAccentPrimary);",
    )
    _patch_eol_variants(
        login_act,
        [
            """            if (openFragmentButton != null) {
                ColgramAeroStyler.Palette colgramSmsPal = ColgramAeroStyler.Palette.resolve();
                openFragmentButton.setBackground(Theme.createSimpleSelectorRoundRectDrawable(AndroidUtilities.dp(6), colgramSmsPal.accentPrimary, colgramSmsPal.accentSecondary));
            }
            if (currentType != AUTH_TYPE_FRAGMENT_SMS) {
                problemText.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText4));
            }
            wrongCode.setTextColor(Theme.getColor(Theme.key_text_RedBold));""",
            """            if (currentType != AUTH_TYPE_FRAGMENT_SMS) {
                problemText.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText4));
            }
            wrongCode.setTextColor(Theme.getColor(Theme.key_text_RedBold));""",
        ],
        """            if (openFragmentButton != null) {
                ColgramAeroStyler.Palette colgramSmsPal = ColgramAeroStyler.Palette.resolve();
                openFragmentButton.setBackground(Theme.createSimpleSelectorRoundRectDrawable(AndroidUtilities.dp(6), colgramSmsPal.accentPrimary, colgramSmsPal.accentSecondary));
                if (openFragmentButtonText != null) {
                    openFragmentButtonText.setTextColor(colgramSmsPal.onAccentPrimary);
                }
            }
            if (currentType != AUTH_TYPE_FRAGMENT_SMS) {
                problemText.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText4));
            }
            wrongCode.setTextColor(Theme.getColor(Theme.key_text_RedBold));""",
        "LoginActivitySmsView.updateColors refresh openFragmentButton + contrast ink",
        eol_patch_fn=eol_patch_fn,
        marker="openFragmentButtonText.setTextColor(colgramSmsPal.onAccentPrimary);",
    )
    _patch_eol_variants(
        login_act,
        [
            """            resetAccountButton.setPadding(AndroidUtilities.dp(34), 0, AndroidUtilities.dp(34), 0);
            resetAccountButton.setTextColor(Color.WHITE);"""
        ],
        """            resetAccountButton.setPadding(AndroidUtilities.dp(34), 0, AndroidUtilities.dp(34), 0);
            resetAccountButton.setTextColor(ColgramAeroStyler.Palette.resolve().onAccentPrimary);""",
        "LoginActivity resetAccountButton initial contrast ink",
        eol_patch_fn=eol_patch_fn,
        marker="resetAccountButton.setTextColor(ColgramAeroStyler.Palette.resolve().onAccentPrimary);",
    )
    _patch_eol_variants(
        login_act,
        [
            """            ColgramAeroStyler.Palette colgramResetPal = ColgramAeroStyler.Palette.resolve();
            resetAccountButton.setBackground(Theme.createSimpleSelectorRoundRectDrawable(AndroidUtilities.dp(6), colgramResetPal.accentPrimary, colgramResetPal.accentSecondary));""",
            """            final int resetColor = Theme.getColor(Theme.key_changephoneinfo_image2), resetPressedColor = Theme.getColor(Theme.key_chats_actionPressedBackground);
            if (resetAccountButton.getBackground() == null) {
                resetAccountButton.setBackground(Theme.createSimpleSelectorRoundRectDrawable(AndroidUtilities.dp(6), resetColor, resetPressedColor));
            } else if (resetColor != resetAccountButtonColor || resetPressedColor != resetAccountButtonPressedColor) {
                Theme.setSelectorDrawableColor(resetAccountButton.getBackground(), resetColor, false);
                Theme.setSelectorDrawableColor(resetAccountButton.getBackground(), resetPressedColor, true);
            }
            resetAccountButtonColor = resetColor;
            resetAccountButtonPressedColor = resetPressedColor;""",
            """            resetAccountButton.setBackground(Theme.createSimpleSelectorRoundRectDrawable(AndroidUtilities.dp(6), Theme.getColor(Theme.key_changephoneinfo_image2), Theme.getColor(Theme.key_chats_actionPressedBackground)));""",
        ],
        """            ColgramAeroStyler.Palette colgramResetPal = ColgramAeroStyler.Palette.resolve();
            ThemeBind.clear(resetAccountButton);
            resetAccountButton.setBackground(Theme.createSimpleSelectorRoundRectDrawable(AndroidUtilities.dp(6), colgramResetPal.accentPrimary, colgramResetPal.accentSecondary));
            resetAccountButton.setTextColor(colgramResetPal.onAccentPrimary);
            resetAccountButtonColor = colgramResetPal.accentPrimary;
            resetAccountButtonPressedColor = colgramResetPal.accentSecondary;""",
        "LoginActivity resetAccountButton Colgram palette + contrast ink",
        eol_patch_fn=eol_patch_fn,
        marker="resetAccountButton.setTextColor(colgramResetPal.onAccentPrimary);",
    )


def _patch_theme_java(repo_path: str, eol_patch_fn=None) -> None:
    theme_java = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "ActionBar", "Theme.java"
    )
    if not os.path.isfile(theme_java):
        return

    _patch_eol_variants(
        theme_java,
        [
            """        // Accents
        if (key == key_windowBackgroundWhiteInputFieldActivated
                || key == key_dialogInputFieldActivated
                || key == key_chats_actionBackground
                || key == key_chats_actionPressedBackground
                || key == key_dialogFloatingButton
                || key == key_chat_messagePanelSend
                || key == key_switchTrackChecked
                || key == key_checkboxCheck
                || key == key_featuredStickers_addButton
                || key == key_featuredStickers_addButton2) {
            return COLGRAM_CYBER_ACCENT;
        }
        if (key == key_featuredStickers_addButtonPressed) {
            return COLGRAM_CYBER_ACCENT_DARK;
        }"""
        ],
        """        // Accents
        if (key == key_windowBackgroundWhiteInputFieldActivated
                || key == key_dialogInputFieldActivated
                || key == key_chats_actionBackground
                || key == key_dialogFloatingButton
                || key == key_chat_messagePanelSend
                || key == key_switchTrackChecked
                || key == key_checkboxCheck
                || key == key_featuredStickers_addButton
                || key == key_featuredStickers_addButton2) {
            return COLGRAM_CYBER_ACCENT;
        }
        if (key == key_featuredStickers_addButtonPressed
                || key == key_chats_actionPressedBackground) {
            return COLGRAM_CYBER_ACCENT_DARK;
        }""",
        "Theme.colgramCyberOverride actionPressedBackground dark crimson",
        eol_patch_fn=eol_patch_fn,
        marker="if (key == key_featuredStickers_addButtonPressed\n                || key == key_chats_actionPressedBackground)",
    )

    _patch_eol_variants(
        theme_java,
        [
            """                || key == key_windowBackgroundWhiteValueText
                || key == key_dialogTextLink
                || key == key_text_RedRegular
                || key == key_text_RedBold) {"""
        ],
        """                || key == key_windowBackgroundWhiteValueText
                || key == key_changephoneinfo_image2
                || key == key_dialogTextBlue
                || key == key_dialogTextBlue2
                || key == key_dialogTextBlue4
                || key == key_dialogTextLink
                || key == key_text_RedRegular
                || key == key_text_RedBold) {""",
        "Theme.colgramCyberOverride add changephoneinfo_image2 and dialogTextBlue keys",
        eol_patch_fn=eol_patch_fn,
        marker="|| key == key_changephoneinfo_image2",
    )


def _strip_dialogs_easter_egg(repo_path: str, eol_patch_fn=None) -> None:
    dialogs = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "DialogsActivity.java"
    )
    if not os.path.isfile(dialogs):
        return
    norm, eol = _read_norm(dialogs)
    if "ColgramEasterEggs.handleDialogsTitleTap" not in norm:
        return
    target_with_next = """        actionBar.setTitleActionRunnable(() -> {
            if (ColgramEasterEggs.handleDialogsTitleTap(DialogsActivity.this, fragmentView)) {
                return;
            }
            if (initialDialogsType != DIALOGS_TYPE_WIDGET) {"""
    repl_with_next = """        actionBar.setTitleActionRunnable(() -> {
            if (initialDialogsType != DIALOGS_TYPE_WIDGET) {"""
    fallback_target = """        actionBar.setTitleActionRunnable(() -> {
            if (ColgramEasterEggs.handleDialogsTitleTap(DialogsActivity.this, fragmentView)) {
                return;
            }"""
    fallback_repl = "        actionBar.setTitleActionRunnable(() -> {"
    eff_eol_fn = eol_patch_fn if eol_patch_fn is not None else DEFAULT_EOL_PATCH_FN
    if target_with_next in norm:
        if eff_eol_fn is not None:
            eff_eol_fn(dialogs, target_with_next, repl_with_next, "DialogsActivity strip ColgramEasterEggs.handleDialogsTitleTap")
        else:
            _write_if_changed(dialogs, norm, norm.replace(target_with_next, repl_with_next, 1), eol)
        return
    if fallback_target in norm:
        _write_if_changed(dialogs, norm, norm.replace(fallback_target, fallback_repl, 1), eol)
        return
    _record_miss(dialogs, "DialogsActivity strip ColgramEasterEggs.handleDialogsTitleTap")


def _patch_chat_attach_alert(repo_path: str, eol_patch_fn=None) -> None:
    path = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "Components", "ChatAttachAlert.java"
    )
    if not os.path.isfile(path):
        return

    # 1. Declare COLGRAM_FILES_TAB_ID = 18 (14 is LAYOUT_TYPE_EMOJI; 10 collides with colorsLayout)
    _patch_eol_variants(
        path,
        [
            """    public static final int LAYOUT_TYPE_RICH = 16;"""
        ],
        """    public static final int LAYOUT_TYPE_RICH = 16;
    public static final int COLGRAM_FILES_TAB_ID = 18;""",
        "ChatAttachAlert declare COLGRAM_FILES_TAB_ID = 18",
        eol_patch_fn=eol_patch_fn,
        marker="public static final int COLGRAM_FILES_TAB_ID = 18;",
    )

    # 2. Switch click handler num == 10 -> COLGRAM_FILES_TAB_ID + open with highlight ID 18
    _patch_eol_variants(
        path,
        [
            """                } else if (num == 10) {
                    if (!documentsEnabled && checkCanRemoveRestrictionsByBoosts()) {
                        return;
                    }
                    openDocumentsLayout(true);
                    if (documentLayout != null && documentsEnabled) {
                        File colgramSandboxDir = org.colgram.core.ColgramStorageSandbox.getSandboxRootDir(getContext());
                        if (colgramSandboxDir != null) {
                            documentLayout.colgramOpenDirectory(colgramSandboxDir, "Папка Colgram");
                        }
                    }"""
        ],
        """                } else if (num == COLGRAM_FILES_TAB_ID) {
                    if (!documentsEnabled && checkCanRemoveRestrictionsByBoosts()) {
                        return;
                    }
                    openDocumentsLayout(false);
                    if (documentLayout != null) {
                        showLayout(documentLayout, COLGRAM_FILES_TAB_ID, true);
                        if (documentsEnabled) {
                            File colgramSandboxDir = org.colgram.core.ColgramStorageSandbox.getSandboxRootDir(getContext());
                            if (colgramSandboxDir != null) {
                                documentLayout.colgramOpenDirectory(colgramSandboxDir, "Папка Colgram");
                            }
                        }
                    }""",
        "ChatAttachAlert num == COLGRAM_FILES_TAB_ID handler",
        eol_patch_fn=eol_patch_fn,
        marker="} else if (num == COLGRAM_FILES_TAB_ID) {",
    )

    # 3. Fix showLayout active tab highlight when switching between Files (4) and Colgram Folder (18)
    _patch_eol_variants(
        path,
        [
            """        if (currentAttachLayout == layout) {
            currentAttachLayout.scrollToTop();
            return;
        }"""
        ],
        """        if (currentAttachLayout == layout && selectedId == newId) {
            currentAttachLayout.scrollToTop();
            return;
        }
        if (currentAttachLayout == layout) {
            selectedId = newId;
            animatorCurrentVisibleLayout.replace(newId, animated);
            int count = buttonsRecyclerView.getChildCount();
            for (int a = 0; a < count; a++) {
                View child = buttonsRecyclerView.getChildAt(a);
                if (child instanceof AttachButton) {
                    ((AttachButton) child).updateCheckedState(true);
                } else if (child instanceof AttachBotButton) {
                    ((AttachBotButton) child).updateCheckedState(true);
                }
            }
            if (actionBar != null && (newId == LAYOUT_TYPE_DOCUMENTS || newId == COLGRAM_FILES_TAB_ID)) {
                actionBar.setForcedMenuWidth(dp(84));
            }
            currentAttachLayout.scrollToTop();
            return;
        }""",
        "ChatAttachAlert.showLayout refresh active tab selection on shared documentLayout",
        eol_patch_fn=eol_patch_fn,
        marker="if (currentAttachLayout == layout && selectedId == newId) {",
    )

    # 4. Include COLGRAM_FILES_TAB_ID in actionBar menuWidth and gray sheet surface styling
    _patch_eol_variants(
        path,
        [
            """            } else if (newId == LAYOUT_TYPE_DOCUMENTS) {
                menuWidth = dp(84);"""
        ],
        """            } else if (newId == LAYOUT_TYPE_DOCUMENTS || newId == COLGRAM_FILES_TAB_ID) {
                menuWidth = dp(84);""",
        "ChatAttachAlert actionBar menuWidth for COLGRAM_FILES_TAB_ID",
        eol_patch_fn=eol_patch_fn,
        marker="else if (newId == LAYOUT_TYPE_DOCUMENTS || newId == COLGRAM_FILES_TAB_ID)",
    )
    _patch_eol_variants(
        path,
        [
            """            if (id == LAYOUT_TYPE_PHOTO || id == LAYOUT_TYPE_MUSIC || id == LAYOUT_TYPE_DOCUMENTS || id == LAYOUT_TYPE_CONTACTS || id == LAYOUT_TYPE_LOCATION || id == LAYOUT_TYPE_POLL || id == LAYOUT_TYPE_REPLIES || id == LAYOUT_TYPE_TODO) {"""
        ],
        """            if (id == LAYOUT_TYPE_PHOTO || id == LAYOUT_TYPE_MUSIC || id == LAYOUT_TYPE_DOCUMENTS || id == COLGRAM_FILES_TAB_ID || id == LAYOUT_TYPE_CONTACTS || id == LAYOUT_TYPE_LOCATION || id == LAYOUT_TYPE_POLL || id == LAYOUT_TYPE_REPLIES || id == LAYOUT_TYPE_TODO) {""",
        "ChatAttachAlert gray background styling for COLGRAM_FILES_TAB_ID",
        eol_patch_fn=eol_patch_fn,
        marker="id == LAYOUT_TYPE_DOCUMENTS || id == COLGRAM_FILES_TAB_ID",
    )

    # 5. Bind colgramFilesButton with COLGRAM_FILES_TAB_ID instead of colliding ID 10
    _patch_eol_variants(
        path,
        [
            """                    } else if (position == colgramFilesButton) {
                        attachButton.setTextAndIcon(10, "Папка Colgram", GlassTabView.TabAnimation.FILES);
                        attachButton.setTag(10);"""
        ],
        """                    } else if (position == colgramFilesButton) {
                        attachButton.setTextAndIcon(COLGRAM_FILES_TAB_ID, "Папка Colgram", GlassTabView.TabAnimation.FILES);
                        attachButton.setTag(COLGRAM_FILES_TAB_ID);""",
        "ChatAttachAlert bind colgramFilesButton with COLGRAM_FILES_TAB_ID",
        eol_patch_fn=eol_patch_fn,
        marker="attachButton.setTag(COLGRAM_FILES_TAB_ID);",
    )


def _patch_chat_attach_document_layout(repo_path: str, eol_patch_fn=None) -> None:
    path = os.path.join(
        repo_path, "TMessagesProj", "src", "main", "java", "org", "telegram", "ui", "Components", "ChatAttachAlertDocumentLayout.java"
    )
    if not os.path.isfile(path):
        return

    _patch_eol_variants(
        path,
        [
            """    public void colgramOpenDirectory(File dir, String title) {
        if (dir == null || !dir.isDirectory() || !dir.canRead()) {
            return;
        }
        HistoryEntry he = new HistoryEntry();"""
        ],
        """    public void colgramOpenDirectory(File dir, String title) {
        if (dir == null || !dir.isDirectory() || !dir.canRead()) {
            return;
        }
        if (currentDir != null) {
            try {
                if (dir.getCanonicalPath().equals(currentDir.getCanonicalPath())) {
                    return;
                }
            } catch (Throwable ignored) {
                if (dir.equals(currentDir)) {
                    return;
                }
            }
        }
        HistoryEntry he = new HistoryEntry();""",
        "ChatAttachAlertDocumentLayout guard duplicate colgramOpenDirectory push",
        eol_patch_fn=eol_patch_fn,
        marker="if (dir.getCanonicalPath().equals(currentDir.getCanonicalPath()))",
    )


def apply(repo_path: str, patch_file_fn=None, eol_patch_fn=None) -> None:
    """Apply CG19/CG20 UI polish & bugfix patches cleanly and 2-pass idempotently."""
    PATCH_MISSES.clear()
    eff_eol_fn = eol_patch_fn if eol_patch_fn is not None else DEFAULT_EOL_PATCH_FN
    _patch_login_activity(repo_path, eol_patch_fn=eff_eol_fn)
    _patch_theme_java(repo_path, eol_patch_fn=eff_eol_fn)
    _strip_dialogs_easter_egg(repo_path, eol_patch_fn=eff_eol_fn)
    _patch_chat_attach_alert(repo_path, eol_patch_fn=eff_eol_fn)
    _patch_chat_attach_document_layout(repo_path, eol_patch_fn=eff_eol_fn)
