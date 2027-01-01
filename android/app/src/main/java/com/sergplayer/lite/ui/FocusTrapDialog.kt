package com.sergplayer.lite.ui

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.sergplayer.lite.R

/**
 * Reusable TV modal dialog strictly enforcing AGENTS.md non-escaping D-pad focus:
 *  - On open, focus is immediately placed on the first/primary control.
 *  - DPAD_UP/DOWN/LEFT/RIGHT cycle/clamp strictly inside the modal container.
 *  - Background views can never steal focus while the dialog is visible.
 *  - Styled dynamically from ThemeEngine (skin tokens, radius, typography).
 */
object FocusTrapDialog {

    data class Option(
        val value: String,
        val label: String,
        val subtitle: String = "",
        val badge: String = "",
        val chips: List<String> = emptyList(),
    )

    fun dp(ctx: Context, v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), ctx.resources.displayMetrics).toInt()

    fun makeButton(ctx: Context, text: String, primary: Boolean = false): Button = Button(ctx).apply {
        this.text = text
        isAllCaps = false
        val t = ThemeEngine.tokens
        setTextColor(t.text)
        typeface = ThemeEngine.typeface(bold = primary)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        background = ThemeEngine.buttonSelector(ctx, primary)
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
        setPadding(dp(ctx, 14), dp(ctx, 9), dp(ctx, 14), dp(ctx, 9))
        minHeight = 0
        minimumHeight = 0
        minWidth = 0
        minimumWidth = 0
        isFocusable = true
        isFocusableInTouchMode = false
        setOnFocusChangeListener { v, hasFocus ->
            (v as? TextView)?.setTextColor(ThemeEngine.focusedTextColor(hasFocus, v.isSelected))
        }
    }

    fun makeChipButton(ctx: Context, text: String, selected: Boolean = false): Button = Button(ctx).apply {
        this.text = text
        isAllCaps = false
        isSelected = selected
        val t = ThemeEngine.tokens
        setTextColor(ThemeEngine.focusedTextColor(false, selected))
        typeface = ThemeEngine.typeface(bold = selected)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        background = ThemeEngine.buttonSelector(ctx, primary = false)
        gravity = Gravity.CENTER
        setPadding(dp(ctx, 12), dp(ctx, 6), dp(ctx, 12), dp(ctx, 6))
        minHeight = 0
        minimumHeight = 0
        minWidth = 0
        minimumWidth = 0
        isFocusable = true
        isFocusableInTouchMode = false
        setOnFocusChangeListener { v, hasFocus ->
            (v as? TextView)?.setTextColor(ThemeEngine.focusedTextColor(hasFocus, v.isSelected))
        }
    }

    private fun focusView(v: View?): Boolean {
        if (v == null) return false
        return if (v.isInTouchMode) v.requestFocusFromTouch() else v.requestFocus()
    }

    private fun buildShell(activity: Activity, title: String, widthDp: Int = 520): Triple<Dialog, LinearLayout, LinearLayout> {
        val dialog = Dialog(activity)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.setCanceledOnTouchOutside(true)

        val t = ThemeEngine.tokens
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = ThemeEngine.dialogBgDrawable(activity)
            setPadding(dp(activity, 22), dp(activity, 18), dp(activity, 22), dp(activity, 18))
            descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        }
        val titleView = TextView(activity).apply {
            text = title
            setTextColor(t.text)
            typeface = ThemeEngine.typeface(bold = true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
            setPadding(0, 0, 0, dp(activity, 12))
        }
        root.addView(titleView)

        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        val scroll = ScrollView(activity).apply {
            isFocusable = false
            isVerticalScrollBarEnabled = true
            addView(body)
        }
        val maxH = (activity.resources.displayMetrics.heightPixels * 0.68f).toInt()
        root.addView(
            scroll,
            LinearLayout.LayoutParams(dp(activity, widthDp), ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        dialog.setContentView(root)
        dialog.window?.setLayout(dp(activity, widthDp + 44), ViewGroup.LayoutParams.WRAP_CONTENT)
        if (maxH > 0) {
            root.post {
                if (scroll.height > maxH) {
                    scroll.layoutParams = LinearLayout.LayoutParams(dp(activity, widthDp), maxH)
                }
            }
        }

        // Strict non-escaping 2D D-pad focus trap (preserves EditText cursor movement on LEFT/RIGHT)
        dialog.setOnKeyListener { _, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            if (keyCode == KeyEvent.KEYCODE_DPAD_UP || keyCode == KeyEvent.KEYCODE_DPAD_DOWN ||
                keyCode == KeyEvent.KEYCODE_DPAD_LEFT || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT
            ) {
                val cur = dialog.currentFocus
                // Allow moving text cursor inside EditText on LEFT/RIGHT
                if (cur is EditText && (keyCode == KeyEvent.KEYCODE_DPAD_LEFT || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT)) {
                    return@setOnKeyListener false
                }
                val focusables = collectFocusables(root)
                if (focusables.isEmpty()) return@setOnKeyListener true
                if (cur == null || !focusables.contains(cur)) {
                    focusView(focusables[0])
                    return@setOnKeyListener true
                }
                // Try spatial 2D focus search clamped strictly inside dialog root first
                val dir = when (keyCode) {
                    KeyEvent.KEYCODE_DPAD_UP -> View.FOCUS_UP
                    KeyEvent.KEYCODE_DPAD_DOWN -> View.FOCUS_DOWN
                    KeyEvent.KEYCODE_DPAD_LEFT -> View.FOCUS_LEFT
                    else -> View.FOCUS_RIGHT
                }
                val spatial = cur.focusSearch(dir)
                if (spatial != null && focusables.contains(spatial)) {
                    focusView(spatial)
                    return@setOnKeyListener true
                }
                // Fallback for UP/DOWN: step to previous/next row (distinct Y center) or clamp inside modal
                if (keyCode == KeyEvent.KEYCODE_DPAD_UP || keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
                    val idx = focusables.indexOf(cur)
                    val curLoc = IntArray(2); cur.getLocationInWindow(curLoc)
                    val curY = curLoc[1] + cur.height / 2
                    val step = if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN) 1 else -1
                    var i = idx + step
                    while (i in focusables.indices) {
                        val cand = focusables[i]
                        val loc = IntArray(2); cand.getLocationInWindow(loc)
                        val cy = loc[1] + cand.height / 2
                        if (kotlin.math.abs(cy - curY) > dp(activity, 12)) {
                            focusView(cand)
                            return@setOnKeyListener true
                        }
                        i += step
                    }
                    // Stay clamped inside dialog!
                    return@setOnKeyListener true
                }
                // LEFT/RIGHT: cycle within same horizontal row if available, else stay clamped inside dialog
                val curLoc = IntArray(2); cur.getLocationInWindow(curLoc)
                val curY = curLoc[1] + cur.height / 2
                val sameRow = focusables.filter {
                    val l = IntArray(2); it.getLocationInWindow(l)
                    kotlin.math.abs((l[1] + it.height / 2) - curY) <= dp(activity, 14)
                }
                if (sameRow.size > 1) {
                    val rIdx = sameRow.indexOf(cur)
                    val nextR = if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
                        (rIdx + 1).coerceAtMost(sameRow.lastIndex)
                    } else {
                        (rIdx - 1).coerceAtLeast(0)
                    }
                    focusView(sameRow[nextR])
                }
                return@setOnKeyListener true
            }
            false
        }
        return Triple(dialog, root, body)
    }

    fun collectFocusables(view: View): List<View> {
        val out = mutableListOf<View>()
        if (view.visibility != View.VISIBLE) return out
        if (view is ViewGroup && view.descendantFocusability != ViewGroup.FOCUS_BLOCK_DESCENDANTS) {
            for (i in 0 until view.childCount) {
                out.addAll(collectFocusables(view.getChildAt(i)))
            }
            if (out.isNotEmpty()) return out
        }
        if (view.isFocusable && view.isEnabled) {
            out.add(view)
        }
        return out
    }

    fun showSelect(
        activity: Activity,
        title: String,
        options: List<Option>,
        selectedValue: String? = null,
        onSelect: (Option) -> Unit,
    ): Dialog {
        val (dialog, _, body) = buildShell(activity, title)
        val t = ThemeEngine.tokens
        var initialFocus: View? = null
        val hasRichRows = options.any { it.badge.isNotEmpty() || it.subtitle.isNotEmpty() || it.chips.isNotEmpty() }
        for (opt in options) {
            val isSel = opt.value == selectedValue
            val rowView: View = if (hasRichRows) {
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = ThemeEngine.buttonSelector(activity, primary = false)
                    setPadding(dp(activity, 12), dp(activity, 9), dp(activity, 12), dp(activity, 9))
                    isFocusable = true
                    isFocusableInTouchMode = false
                    isSelected = isSel
                }
                val badgeView = if (opt.badge.isNotEmpty()) {
                    TextView(activity).apply {
                        text = opt.badge
                        setTextColor(t.text2)
                        typeface = ThemeEngine.typeface(bold = true)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                        gravity = Gravity.CENTER
                        minimumWidth = dp(activity, 30)
                        setPadding(dp(activity, 6), dp(activity, 3), dp(activity, 6), dp(activity, 3))
                        background = GradientDrawable().apply {
                            setColor(Color.argb(30, 255, 255, 255))
                            setStroke(dp(activity, 1).coerceAtLeast(1), Color.argb(55, 255, 255, 255))
                            cornerRadius = dp(activity, 5).toFloat()
                        }
                    }
                } else null
                badgeView?.let {
                    row.addView(it, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        marginEnd = dp(activity, 10)
                    })
                }
                val col = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
                val titleTv = TextView(activity).apply {
                    text = opt.label
                    setTextColor(ThemeEngine.focusedTextColor(false, isSel))
                    typeface = ThemeEngine.typeface(bold = true)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                }
                col.addView(titleTv)
                val chipViews = mutableListOf<TextView>()
                var subTv: TextView? = null
                if (opt.subtitle.isNotEmpty() || opt.chips.isNotEmpty()) {
                    val metaRow = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                    }
                    if (opt.subtitle.isNotEmpty()) {
                        subTv = TextView(activity).apply {
                            text = opt.subtitle
                            setTextColor(t.text3)
                            typeface = ThemeEngine.typeface()
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                        }
                        metaRow.addView(subTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            marginEnd = dp(activity, 6)
                        })
                    }
                    for (chipText in opt.chips) {
                        val chipTv = TextView(activity).apply {
                            text = chipText
                            setTextColor(t.text2)
                            typeface = ThemeEngine.typeface(bold = true)
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                            setPadding(dp(activity, 5), dp(activity, 1), dp(activity, 5), dp(activity, 1))
                            background = GradientDrawable().apply {
                                setColor(Color.argb(22, 255, 255, 255))
                                setStroke(dp(activity, 1).coerceAtLeast(1), Color.argb(65, 255, 255, 255))
                                cornerRadius = dp(activity, 4).toFloat()
                            }
                        }
                        chipViews.add(chipTv)
                        metaRow.addView(chipTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            marginEnd = dp(activity, 5)
                        })
                    }
                    col.addView(metaRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = dp(activity, 2)
                    })
                }
                row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                val checkTv = if (isSel) {
                    TextView(activity).apply {
                        text = "✓"
                        setTextColor(t.accent)
                        typeface = ThemeEngine.typeface(bold = true)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                        setPadding(dp(activity, 8), 0, 0, 0)
                    }
                } else null
                checkTv?.let { row.addView(it) }

                fun updateRowColors(hasFocus: Boolean) {
                    val fg = ThemeEngine.focusedTextColor(hasFocus, isSel)
                    titleTv.setTextColor(fg)
                    if (hasFocus) {
                        val subFg = Color.argb(200, Color.red(fg), Color.green(fg), Color.blue(fg))
                        subTv?.setTextColor(subFg)
                        badgeView?.setTextColor(fg)
                        badgeView?.background = GradientDrawable().apply {
                            setColor(Color.argb(24, Color.red(fg), Color.green(fg), Color.blue(fg)))
                            setStroke(dp(activity, 1).coerceAtLeast(1), Color.argb(70, Color.red(fg), Color.green(fg), Color.blue(fg)))
                            cornerRadius = dp(activity, 5).toFloat()
                        }
                        for (c in chipViews) {
                            c.setTextColor(fg)
                            c.background = GradientDrawable().apply {
                                setColor(Color.argb(20, Color.red(fg), Color.green(fg), Color.blue(fg)))
                                setStroke(dp(activity, 1).coerceAtLeast(1), Color.argb(70, Color.red(fg), Color.green(fg), Color.blue(fg)))
                                cornerRadius = dp(activity, 4).toFloat()
                            }
                        }
                        checkTv?.setTextColor(t.accent)
                    } else {
                        subTv?.setTextColor(t.text3)
                        badgeView?.setTextColor(t.text2)
                        badgeView?.background = GradientDrawable().apply {
                            setColor(Color.argb(30, 255, 255, 255))
                            setStroke(dp(activity, 1).coerceAtLeast(1), Color.argb(55, 255, 255, 255))
                            cornerRadius = dp(activity, 5).toFloat()
                        }
                        for (c in chipViews) {
                            c.setTextColor(t.text2)
                            c.background = GradientDrawable().apply {
                                setColor(Color.argb(22, 255, 255, 255))
                                setStroke(dp(activity, 1).coerceAtLeast(1), Color.argb(65, 255, 255, 255))
                                cornerRadius = dp(activity, 4).toFloat()
                            }
                        }
                        checkTv?.setTextColor(t.accent)
                    }
                }
                row.setOnFocusChangeListener { _, hasFocus -> updateRowColors(hasFocus) }
                row.setOnClickListener {
                    dialog.dismiss()
                    onSelect(opt)
                }
                row
            } else {
                makeButton(activity, if (isSel) "✓  ${opt.label}" else opt.label).apply {
                    isSelected = isSel
                    setTextColor(ThemeEngine.focusedTextColor(false, isSel))
                    setOnClickListener {
                        dialog.dismiss()
                        onSelect(opt)
                    }
                }
            }
            body.addView(rowView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(activity, 6)
            })
            if (initialFocus == null || isSel) {
                initialFocus = rowView
            }
        }
        val close = makeButton(activity, activity.getString(R.string.common_cancel)).apply {
            gravity = Gravity.CENTER
            setOnClickListener { dialog.dismiss() }
        }
        body.addView(close, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(activity, 6)
        })
        dialog.show()
        focusView(initialFocus ?: close)
        return dialog
    }

    fun showConfirm(
        activity: Activity,
        title: String,
        message: String,
        positiveLabel: String,
        negativeLabel: String,
        onPositive: () -> Unit,
        onNegative: (() -> Unit)? = null,
    ): Dialog {
        val (dialog, _, body) = buildShell(activity, title, 450)
        if (message.isNotEmpty()) {
            val msg = TextView(activity).apply {
                text = message
                setTextColor(ThemeEngine.tokens.text2)
                typeface = ThemeEngine.typeface()
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                setPadding(0, 0, 0, dp(activity, 14))
            }
            body.addView(msg)
        }
        val row = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        val pos = makeButton(activity, positiveLabel, primary = true).apply {
            gravity = Gravity.CENTER
            setOnClickListener {
                dialog.dismiss()
                onPositive()
            }
        }
        val neg = makeButton(activity, negativeLabel).apply {
            gravity = Gravity.CENTER
            setOnClickListener {
                dialog.dismiss()
                onNegative?.invoke()
            }
        }
        row.addView(pos, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = dp(activity, 10)
        })
        row.addView(neg, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        body.addView(row)
        dialog.show()
        focusView(pos)
        return dialog
    }

    fun showInput(
        activity: Activity,
        title: String,
        initialValue: String,
        hint: String = "",
        password: Boolean = false,
        multiline: Boolean = false,
        onSave: (String) -> Unit,
    ): Dialog {
        val (dialog, _, body) = buildShell(activity, title, 540)
        val t = ThemeEngine.tokens
        val edit = EditText(activity).apply {
            setText(initialValue)
            this.hint = hint
            setTextColor(t.text)
            setHintTextColor(t.text3)
            typeface = ThemeEngine.typeface()
            background = GradientDrawable().apply {
                setColor(t.bg0)
                setStroke(dp(activity, 1).coerceAtLeast(1), t.strokeStrong)
                cornerRadius = dp(activity, ThemeEngine.radiusDp("btn")).toFloat()
            }
            setPadding(dp(activity, 12), dp(activity, 10), dp(activity, 12), dp(activity, 10))
            inputType = when {
                password -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                multiline -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                else -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            }
            if (multiline) minLines = 4
            isFocusable = true
            isFocusableInTouchMode = true
        }
        body.addView(edit, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(activity, 12)
        })
        val row = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        val save = makeButton(activity, activity.getString(R.string.common_save), primary = true).apply {
            gravity = Gravity.CENTER
            setOnClickListener {
                val txt = edit.text?.toString() ?: ""
                dialog.dismiss()
                onSave(txt)
            }
        }
        val cancel = makeButton(activity, activity.getString(R.string.common_cancel)).apply {
            gravity = Gravity.CENTER
            setOnClickListener { dialog.dismiss() }
        }
        row.addView(save, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = dp(activity, 10)
        })
        row.addView(cancel, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        body.addView(row)
        dialog.show()
        focusView(edit)
        return dialog
    }

    fun showCustom(activity: Activity, title: String, widthDp: Int = 600, builder: (Dialog, LinearLayout) -> View?): Dialog {
        val (dialog, _, body) = buildShell(activity, title, widthDp)
        val initial = builder(dialog, body)
        dialog.show()
        focusView(initial ?: collectFocusables(body).firstOrNull())
        return dialog
    }

    class LiveListHandle(
        val dialog: Dialog,
        private val activity: Activity,
        private val summaryView: TextView,
        private val itemsBox: LinearLayout,
    ) {
        fun update(summary: String, lines: List<String>) {
            summaryView.text = summary
            itemsBox.removeAllViews()
            val t = ThemeEngine.tokens
            for (line in lines) {
                val tv = TextView(activity).apply {
                    text = line
                    setTextColor(t.text)
                    typeface = ThemeEngine.typeface()
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    setPadding(dp(activity, 8), dp(activity, 5), dp(activity, 8), dp(activity, 5))
                }
                itemsBox.addView(tv)
            }
        }
    }

    fun showLiveList(activity: Activity, title: String, initialSummary: String): LiveListHandle {
        val (dialog, _, body) = buildShell(activity, title, 560)
        val summary = TextView(activity).apply {
            text = initialSummary
            setTextColor(ThemeEngine.tokens.accent)
            typeface = ThemeEngine.typeface(bold = true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setPadding(0, 0, 0, dp(activity, 8))
        }
        val itemsBox = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val close = makeButton(activity, activity.getString(R.string.common_close)).apply {
            gravity = Gravity.CENTER
            setOnClickListener { dialog.dismiss() }
        }
        body.addView(summary)
        body.addView(itemsBox)
        body.addView(close, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(activity, 12)
        })
        dialog.show()
        focusView(close)
        return LiveListHandle(dialog, activity, summary, itemsBox)
    }

    fun showMessage(activity: Activity, title: String, message: String): Dialog {
        val (dialog, _, body) = buildShell(activity, title, 500)
        val tv = TextView(activity).apply {
            text = message
            setTextColor(ThemeEngine.tokens.text)
            typeface = ThemeEngine.typeface()
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setPadding(0, 0, 0, dp(activity, 14))
        }
        val ok = makeButton(activity, activity.getString(R.string.common_ok), primary = true).apply {
            gravity = Gravity.CENTER
            setOnClickListener { dialog.dismiss() }
        }
        body.addView(tv)
        body.addView(ok)
        dialog.show()
        focusView(ok)
        return dialog
    }
}
