package com.sergplayer.lite.ui

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.graphics.Typeface
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.sergplayer.lite.R

/**
 * First-run Terms of Use gate (parity with webOS `TermsGate.tsx` + `legal.ts`).
 * Shown strictly once until the user accepts (`TERMS_VERSION` persisted in dedicated prefs).
 * Uses `FocusTrapDialog` with non-escaping D-pad focus and `cancelable = false`.
 */
object TermsGateDialog {
    const val TERMS_VERSION = "2026-12-05"
    private const val PREFS_NAME = "serg_legal_prefs"
    private const val KEY_ACCEPTED_VERSION = "terms_accepted_version"

    fun isAccepted(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_ACCEPTED_VERSION, null) == TERMS_VERSION

    fun markAccepted(ctx: Context) {
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_ACCEPTED_VERSION, TERMS_VERSION)
            .apply()
    }

    fun show(
        activity: Activity,
        onAccept: () -> Unit,
        onExit: () -> Unit,
    ): Dialog {
        val t = ThemeEngine.tokens
        val dp = { v: Int -> FocusTrapDialog.dp(activity, v) }
        val paragraphs = listOf(
            R.string.terms_p1,
            R.string.terms_p2,
            R.string.terms_p3,
            R.string.terms_p4,
            R.string.terms_p5,
            R.string.terms_p6,
        )

        val dlg = FocusTrapDialog.showCustom(
            activity = activity,
            title = activity.getString(R.string.terms_title),
            widthDp = 640,
        ) { dialog, body ->
            val textCol = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                background = ThemeEngine.panelDrawable(activity, elevated = false)
                setPadding(dp(14), dp(10), dp(14), dp(6))
            }
            paragraphs.forEachIndexed { idx, resId ->
                textCol.addView(
                    TextView(activity).apply {
                        text = "${idx + 1}. ${activity.getString(resId)}"
                        setTextColor(t.text2)
                        typeface = ThemeEngine.typeface()
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                        setLineSpacing(dp(1).toFloat(), 1.02f)
                        setPadding(0, 0, 0, dp(5))
                    },
                )
            }
            body.addView(
                textCol,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(10)
                },
            )

            val fullBtn = FocusTrapDialog.makeButton(activity, activity.getString(R.string.terms_full)).apply {
                gravity = Gravity.CENTER
                setOnClickListener { showFullEulaDialog(activity) }
            }
            body.addView(
                fullBtn,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(12)
                },
            )

            val actionsRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
            }
            val exitBtn = FocusTrapDialog.makeButton(activity, activity.getString(R.string.terms_exit)).apply {
                gravity = Gravity.CENTER
                setOnClickListener {
                    dialog.dismiss()
                    onExit()
                }
            }
            val acceptBtn = FocusTrapDialog.makeButton(
                activity,
                activity.getString(R.string.terms_accept),
                primary = true,
            ).apply {
                gravity = Gravity.CENTER
                setOnClickListener {
                    markAccepted(activity)
                    dialog.dismiss()
                    onAccept()
                }
            }
            actionsRow.addView(
                exitBtn,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(10)
                },
            )
            actionsRow.addView(
                acceptBtn,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
            body.addView(
                actionsRow,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
            )

            // Default focus immediately lands on "Accept" (matching webOS `data-autofocus`)
            acceptBtn
        }

        dlg.setCancelable(false)
        dlg.setCanceledOnTouchOutside(false)
        return dlg
    }

    private fun showFullEulaDialog(activity: Activity) {
        val t = ThemeEngine.tokens
        val dp = { v: Int -> FocusTrapDialog.dp(activity, v) }
        val fullText = try {
            activity.assets.open("licenses/EULA.md").bufferedReader(Charsets.UTF_8).use { it.readText() }
        } catch (_: Throwable) {
            listOf(
                R.string.terms_p1,
                R.string.terms_p2,
                R.string.terms_p3,
                R.string.terms_p4,
                R.string.terms_p5,
                R.string.terms_p6,
            ).mapIndexed { i, id -> "${i + 1}. ${activity.getString(id)}" }.joinToString("\n\n")
        }

        FocusTrapDialog.showCustom(
            activity = activity,
            title = activity.getString(R.string.terms_full),
            widthDp = 660,
        ) { dlg, body ->
            val scroll = ScrollView(activity).apply {
                isVerticalScrollBarEnabled = true
                isFocusable = false
                background = ThemeEngine.panelDrawable(activity, elevated = false)
                setPadding(dp(12), dp(10), dp(12), dp(10))
                addView(
                    TextView(activity).apply {
                        text = fullText
                        setTextColor(t.text2)
                        typeface = Typeface.MONOSPACE
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                        setLineSpacing(dp(2).toFloat(), 1f)
                    },
                )
            }
            val maxH = (activity.resources.displayMetrics.heightPixels * 0.50f).toInt().coerceAtLeast(dp(240))
            body.addView(
                scroll,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, maxH).apply {
                    bottomMargin = dp(10)
                },
            )
            val closeBtn = FocusTrapDialog.makeButton(activity, activity.getString(R.string.common_close), primary = true).apply {
                gravity = Gravity.CENTER
                setOnClickListener { dlg.dismiss() }
            }
            body.addView(closeBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            closeBtn
        }
    }
}
