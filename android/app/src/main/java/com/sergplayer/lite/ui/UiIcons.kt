package com.sergplayer.lite.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.Rect
import android.text.TextPaint
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView

/**
 * Unified Lucide-style monochrome outline icon & uniform-height toolbar button helpers.
 * Uses ImageView.setColorFilter(PorterDuff.Mode.SRC_IN) for full API 21–35 compatibility.
 */
object UiIcons {
    const val HEIGHT_ROW1_DP = 36
    const val HEIGHT_ROW2_DP = 34
    const val ICON_TAG = "ui_icon"
    const val TRAIL_ICON_TAG = "ui_trail_icon"
    const val LABEL_TAG = "ui_label"

    fun makeIconView(ctx: Context, resId: Int, sizeDp: Int = 18, tint: Int = ThemeEngine.tokens.text): ImageView =
        ImageView(ctx).apply {
            setImageResource(resId)
            scaleType = ImageView.ScaleType.FIT_CENTER
            setColorFilter(tint, PorterDuff.Mode.SRC_IN)
            val px = FocusTrapDialog.dp(ctx, sizeDp)
            layoutParams = LinearLayout.LayoutParams(px, px)
        }

    fun tintIcon(iv: ImageView?, color: Int) {
        iv?.setColorFilter(color, PorterDuff.Mode.SRC_IN)
    }

    /**
     * Uniform-height button with optional leading & trailing outline icons + text label.
     */
    fun makeToolbarButton(
        ctx: Context,
        label: String,
        iconRes: Int? = null,
        trailingIconRes: Int? = null,
        heightDp: Int = HEIGHT_ROW2_DP,
        selected: Boolean = false,
        primary: Boolean = false,
        iconSizeDp: Int = 16,
        padHdp: Int = 10,
        textSizeSp: Float = 12.5f,
    ): LinearLayout {
        val h = FocusTrapDialog.dp(ctx, heightDp)
        val padH = FocusTrapDialog.dp(ctx, padHdp)
        val gap = FocusTrapDialog.dp(ctx, 5)
        val fg = ThemeEngine.focusedTextColor(false, selected)

        val btn = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            isBaselineAligned = false
            gravity = Gravity.CENTER
            background = ThemeEngine.buttonSelector(ctx, primary = primary)
            isSelected = selected
            isFocusable = true
            isFocusableInTouchMode = false
            minimumHeight = h
            setPadding(padH, 0, padH, 0)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, h)
        }

        if (iconRes != null) {
            val iv = makeIconView(ctx, iconRes, iconSizeDp, fg).apply { tag = ICON_TAG }
            val lp = LinearLayout.LayoutParams(FocusTrapDialog.dp(ctx, iconSizeDp), FocusTrapDialog.dp(ctx, iconSizeDp))
            if (label.isNotEmpty() || trailingIconRes != null) lp.marginEnd = gap
            btn.addView(iv, lp)
        }

        if (label.isNotEmpty()) {
            val tv = TextView(ctx).apply {
                tag = LABEL_TAG
                text = label
                setTextColor(fg)
                typeface = ThemeEngine.typeface(bold = selected || primary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, textSizeSp)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                includeFontPadding = false
            }
            btn.addView(tv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }

        if (trailingIconRes != null) {
            val tvIcon = makeIconView(ctx, trailingIconRes, 14, fg).apply { tag = TRAIL_ICON_TAG }
            val lp = LinearLayout.LayoutParams(FocusTrapDialog.dp(ctx, 14), FocusTrapDialog.dp(ctx, 14))
            if (label.isNotEmpty() || iconRes != null) lp.marginStart = FocusTrapDialog.dp(ctx, 4)
            btn.addView(tvIcon, lp)
        }

        btn.setOnFocusChangeListener { v, hasFocus ->
            val col = ThemeEngine.focusedTextColor(hasFocus, v.isSelected)
            applyButtonTint(v, col)
        }
        return btn
    }

    /**
     * Uniform icon-only button returning a FrameLayout for toolbar / player nav bars.
     */
    fun makeIconOnlyButton(
        ctx: Context,
        iconRes: Int,
        widthDp: Int = HEIGHT_ROW2_DP,
        heightDp: Int = HEIGHT_ROW2_DP,
        iconSizeDp: Int = 18,
        selected: Boolean = false,
        primary: Boolean = false,
        contentDesc: String = "",
        iconTintOverride: Int? = null,
    ): FrameLayout {
        val w = FocusTrapDialog.dp(ctx, widthDp)
        val h = FocusTrapDialog.dp(ctx, heightDp)
        val iconPx = FocusTrapDialog.dp(ctx, iconSizeDp)
        val fg = iconTintOverride ?: ThemeEngine.focusedTextColor(false, selected)
        return FrameLayout(ctx).apply {
            background = ThemeEngine.buttonSelector(ctx, primary = primary)
            isSelected = selected
            isFocusable = true
            isFocusableInTouchMode = false
            minimumWidth = w
            minimumHeight = h
            if (contentDesc.isNotEmpty()) contentDescription = contentDesc
            layoutParams = LinearLayout.LayoutParams(w, h)
            val iv = makeIconView(ctx, iconRes, iconSizeDp, fg).apply { tag = ICON_TAG }
            addView(iv, FrameLayout.LayoutParams(iconPx, iconPx, Gravity.CENTER))
            setOnFocusChangeListener { v, hasFocus ->
                val col = if (iconTintOverride != null && !hasFocus) iconTintOverride
                else ThemeEngine.focusedTextColor(hasFocus, v.isSelected)
                tintIcon(v.findViewWithTag(ICON_TAG), col)
            }
        }
    }

    fun applyButtonTint(container: View, color: Int) {
        container.findViewWithTag<TextView>(LABEL_TAG)?.setTextColor(color)
        tintIcon(container.findViewWithTag(ICON_TAG), color)
        tintIcon(container.findViewWithTag(TRAIL_ICON_TAG), color)
    }

    fun setButtonIcon(container: View, iconRes: Int, tintOverride: Int? = null) {
        val iv = container.findViewWithTag<ImageView>(ICON_TAG) ?: return
        iv.setImageResource(iconRes)
        val col = tintOverride ?: ThemeEngine.focusedTextColor(container.hasFocus(), container.isSelected)
        iv.setColorFilter(col, PorterDuff.Mode.SRC_IN)
    }

    fun setButtonTrailingIcon(container: View, iconRes: Int) {
        val iv = container.findViewWithTag<ImageView>(TRAIL_ICON_TAG) ?: return
        iv.setImageResource(iconRes)
        val col = ThemeEngine.focusedTextColor(container.hasFocus(), container.isSelected)
        iv.setColorFilter(col, PorterDuff.Mode.SRC_IN)
    }

    fun setButtonLabel(container: View, text: String) {
        container.findViewWithTag<TextView>(LABEL_TAG)?.text = text
    }

    fun setButtonLabelAndIcon(container: View, text: String, iconRes: Int) {
        setButtonLabel(container, text)
        setButtonIcon(container, iconRes)
    }

    fun makeOutlinedBackButton(
        ctx: Context,
        label: String,
        textSizeSp: Float = 12.5f,
    ): View = OutlinedBackButtonView(ctx, label, textSizeSp)

    private class OutlinedBackButtonView(
        ctx: Context,
        private val label: String,
        @Suppress("UNUSED_PARAMETER")
        private val textSizeSp: Float,
    ) : View(ctx) {
        private val dm = ctx.resources.displayMetrics
        private fun dpF(v: Float): Float = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, dm)

        private val arrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val arrowPath = Path()

        init {
            isFocusable = true
            isFocusableInTouchMode = false
            isClickable = true
            contentDescription = label
            background = null
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val desiredW = dpF(38f).toInt()
            val desiredH = dpF(24f).toInt()
            setMeasuredDimension(
                resolveSize(desiredW, widthMeasureSpec),
                resolveSize(desiredH, heightMeasureSpec),
            )
        }

        override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: Rect?) {
            super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val t = ThemeEngine.tokens
            val focused = isFocused
            val cy = height / 2f
            val tipX = dpF(3f)
            val endX = width - dpF(3f)
            val headW = dpF(7.5f)
            val headHalfH = dpF(5.5f)
            val shaftHalfH = dpF(1.4f)

            arrowPath.reset()
            arrowPath.moveTo(tipX, cy)
            arrowPath.lineTo(tipX + headW, cy - headHalfH)
            arrowPath.lineTo(tipX + headW, cy - shaftHalfH)
            arrowPath.lineTo(endX, cy - shaftHalfH)
            arrowPath.lineTo(endX, cy + shaftHalfH)
            arrowPath.lineTo(tipX + headW, cy + shaftHalfH)
            arrowPath.lineTo(tipX + headW, cy + headHalfH)
            arrowPath.close()

            arrowPaint.color = if (focused) t.accent else Color.WHITE
            if (focused) {
                arrowPaint.setShadowLayer(dpF(4f), 0f, 0f, t.accent)
            } else {
                arrowPaint.clearShadowLayer()
            }
            canvas.drawPath(arrowPath, arrowPaint)
        }
    }

    /**
     * Strictly uniform-size button for BOTH poster/tile scale (`−` / `+`) and text scale (`A−` / `A+`),
     * guaranteeing identical width and height across toolbars.
     */
    fun makeScaleStepButton(
        ctx: Context,
        label: String? = null,
        iconRes: Int? = null,
        widthDp: Int = 40,
        heightDp: Int = HEIGHT_ROW2_DP,
        textSizeSp: Float = 12f,
        iconSizeDp: Int = 15,
        contentDesc: String = label.orEmpty(),
    ): FrameLayout {
        val w = FocusTrapDialog.dp(ctx, widthDp)
        val h = FocusTrapDialog.dp(ctx, heightDp)
        val fg = ThemeEngine.focusedTextColor(false, false)
        return FrameLayout(ctx).apply {
            background = ThemeEngine.buttonSelector(ctx, primary = false)
            isFocusable = true
            isFocusableInTouchMode = false
            minimumWidth = w
            minimumHeight = h
            if (contentDesc.isNotEmpty()) contentDescription = contentDesc
            layoutParams = LinearLayout.LayoutParams(w, h)
            if (iconRes != null) {
                val iconPx = FocusTrapDialog.dp(ctx, iconSizeDp)
                val iv = makeIconView(ctx, iconRes, iconSizeDp, fg).apply { tag = ICON_TAG }
                addView(iv, FrameLayout.LayoutParams(iconPx, iconPx, Gravity.CENTER))
            } else if (!label.isNullOrEmpty()) {
                val tv = TextView(ctx).apply {
                    tag = LABEL_TAG
                    text = label
                    setTextColor(fg)
                    typeface = ThemeEngine.typeface(bold = true)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, textSizeSp)
                    gravity = Gravity.CENTER
                    includeFontPadding = false
                    maxLines = 1
                }
                addView(tv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER))
            }
            setOnFocusChangeListener { v, hasFocus ->
                applyButtonTint(v, ThemeEngine.focusedTextColor(hasFocus, v.isSelected))
            }
        }
    }

    /**
     * Reliable RecyclerView item focus helper that waits for attachment and child layout
     * so initial tab/catalog focus ALWAYS lands on content cards rather than menu/toolbar buttons.
     */
    fun focusRecyclerItemWhenReady(
        rv: RecyclerView,
        targetIndex: Int,
        onFocused: (() -> Unit)? = null,
    ) {
        var notified = false
        fun finishFocus() {
            if (!notified) {
                notified = true
                onFocused?.invoke()
            }
        }
        fun tryFocus(): Boolean {
            if (!rv.isAttachedToWindow) return false
            val count = rv.adapter?.itemCount ?: 0
            if (count <= 0) {
                finishFocus()
                return true
            }
            val idx = targetIndex.coerceIn(0, count - 1)
            val holder = rv.findViewHolderForAdapterPosition(idx)
            if (holder != null) {
                holder.itemView.requestFocus()
                finishFocus()
                return true
            }
            val firstChild = rv.getChildAt(0)
            if (firstChild != null) {
                firstChild.requestFocus()
                finishFocus()
                return true
            }
            return false
        }

        val count = rv.adapter?.itemCount ?: 0
        if (count > 0) {
            rv.scrollToPosition(targetIndex.coerceIn(0, count - 1))
        }
        if (tryFocus()) return

        val listener = object : android.view.ViewTreeObserver.OnGlobalLayoutListener {
            private var attempts = 0
            override fun onGlobalLayout() {
                attempts++
                if (tryFocus() || attempts >= 10 || !rv.isAttachedToWindow) {
                    if (rv.viewTreeObserver.isAlive) {
                        rv.viewTreeObserver.removeOnGlobalLayoutListener(this)
                    }
                    if (attempts >= 10) finishFocus()
                }
            }
        }
        rv.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                if (!tryFocus() && v.viewTreeObserver.isAlive) {
                    v.viewTreeObserver.addOnGlobalLayoutListener(listener)
                }
                v.post { tryFocus() }
                v.postDelayed({
                    if (!tryFocus()) finishFocus()
                }, 140L)
                v.removeOnAttachStateChangeListener(this)
            }

            override fun onViewDetachedFromWindow(v: View) {
                if (v.viewTreeObserver.isAlive) {
                    v.viewTreeObserver.removeOnGlobalLayoutListener(listener)
                }
            }
        })
        if (rv.isAttachedToWindow) {
            if (rv.viewTreeObserver.isAlive) {
                rv.viewTreeObserver.addOnGlobalLayoutListener(listener)
            }
            rv.post { tryFocus() }
            rv.postDelayed({
                if (!tryFocus()) finishFocus()
            }, 140L)
        }
    }

    /**
     * Requests focus on a target view as soon as it is attached and laid out.
     */
    fun focusViewWhenReady(target: View) {
        if (target.isAttachedToWindow && target.width > 0) {
            target.requestFocus()
            return
        }
        target.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                v.post { v.requestFocus() }
                v.removeOnAttachStateChangeListener(this)
            }

            override fun onViewDetachedFromWindow(v: View) {}
        })
        target.post { target.requestFocus() }
    }
}
