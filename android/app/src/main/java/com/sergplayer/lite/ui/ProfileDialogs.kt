package com.sergplayer.lite.ui

import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.sergplayer.lite.CoreBridge
import com.sergplayer.lite.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/**
 * TV-safe family profile switcher, profile editor (name/color/kids/PIN),
 * and Wi-Fi QR transfer dialog built strictly on [FocusTrapDialog] so D-pad focus
 * never escapes modals.
 */
object ProfileDialogs {

    val PROFILE_COLORS = listOf(
        "#3b82f6",
        "#10b981",
        "#f59e0b",
        "#ef4444",
        "#8b5cf6",
        "#ec4899",
        "#06b6d4",
        "#84cc16",
    )

    data class ProfileSummary(
        val id: String,
        val name: String,
        val color: String,
        val kids: Boolean,
        val pin: String,
    ) {
        val hasPin: Boolean get() = pin.isNotEmpty()
    }

    fun parseColorSafe(hex: String, fallback: Int): Int = try {
        Color.parseColor(hex.trim().ifBlank { "#3b82f6" })
    } catch (_: Throwable) {
        fallback
    }

    fun parseProfilesResponse(resp: JSONObject): Pair<String, List<ProfileSummary>> {
        val data = CoreBridge.optDataObject(resp)
        val activeId = data.optString("activeId", "default")
        val arr = data.optJSONArray("profiles") ?: JSONArray()
        val list = ArrayList<ProfileSummary>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id", "").trim()
            if (id.isEmpty()) continue
            list.add(
                ProfileSummary(
                    id = id,
                    name = o.optString("name", id).ifBlank { id },
                    color = o.optString("color", "#3b82f6").ifBlank { "#3b82f6" },
                    kids = o.optBoolean("kids", false),
                    pin = if (o.isNull("pin")) "" else o.optString("pin", "").trim(),
                )
            )
        }
        return activeId to list
    }

    fun makeAvatarCircle(activity: Activity, name: String, colorHex: String, sizeDp: Int = 34): TextView {
        val sizePx = FocusTrapDialog.dp(activity, sizeDp)
        val letter = name.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "P"
        return TextView(activity).apply {
            text = letter
            setTextColor(Color.WHITE)
            typeface = ThemeEngine.typeface(bold = true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, (sizeDp * 0.44f).coerceIn(10f, 20f))
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(parseColorSafe(colorHex, ThemeEngine.tokens.accent))
            }
            layoutParams = LinearLayout.LayoutParams(sizePx, sizePx)
        }
    }

    private fun makeSmallBadge(activity: Activity, label: String, bgColor: Int): TextView = TextView(activity).apply {
        text = label
        setTextColor(Color.WHITE)
        typeface = ThemeEngine.typeface(bold = true)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
        background = GradientDrawable().apply {
            setColor(bgColor)
            cornerRadius = FocusTrapDialog.dp(activity, 5).toFloat()
        }
        setPadding(FocusTrapDialog.dp(activity, 7), FocusTrapDialog.dp(activity, 2), FocusTrapDialog.dp(activity, 7), FocusTrapDialog.dp(activity, 2))
    }

    fun showPinPrompt(
        activity: Activity,
        profile: ProfileSummary,
        onVerified: () -> Unit,
    ) {
        val t = ThemeEngine.tokens
        FocusTrapDialog.showCustom(
            activity,
            activity.getString(R.string.profiles_pin_prompt_title, profile.name),
            widthDp = 420,
        ) { dlg, body ->
            val input = EditText(activity).apply {
                hint = activity.getString(R.string.profiles_pin_hint)
                inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
                setTextColor(t.text)
                setHintTextColor(t.text3)
                typeface = ThemeEngine.typeface(bold = true)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
                gravity = Gravity.CENTER
                background = ThemeEngine.buttonSelector(activity, primary = false)
                setPadding(FocusTrapDialog.dp(activity, 14), FocusTrapDialog.dp(activity, 10), FocusTrapDialog.dp(activity, 14), FocusTrapDialog.dp(activity, 10))
                isSingleLine = true
                isFocusable = true
                isFocusableInTouchMode = true
            }
            val errTv = TextView(activity).apply {
                setTextColor(t.danger)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                gravity = Gravity.CENTER
                visibility = View.GONE
            }
            val btnRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
            val okBtn = FocusTrapDialog.makeButton(activity, activity.getString(R.string.common_ok), primary = true).apply {
                gravity = Gravity.CENTER
                setOnClickListener {
                    val entered = input.text?.toString()?.trim().orEmpty()
                    if (entered == profile.pin) {
                        dlg.dismiss()
                        onVerified()
                    } else {
                        errTv.text = activity.getString(R.string.profiles_pin_wrong)
                        errTv.visibility = View.VISIBLE
                        input.setText("")
                        input.requestFocus()
                    }
                }
            }
            val cancelBtn = FocusTrapDialog.makeButton(activity, activity.getString(R.string.common_cancel)).apply {
                gravity = Gravity.CENTER
                setOnClickListener { dlg.dismiss() }
            }
            btnRow.addView(cancelBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = FocusTrapDialog.dp(activity, 8)
            })
            btnRow.addView(okBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            body.addView(input, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = FocusTrapDialog.dp(activity, 8)
            })
            body.addView(errTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = FocusTrapDialog.dp(activity, 8)
            })
            body.addView(btnRow)
            input
        }
    }

    fun showProfileEditor(
        activity: Activity,
        scope: CoroutineScope,
        existing: ProfileSummary?,
        canDelete: Boolean,
        onSaved: () -> Unit,
    ) {
        val t = ThemeEngine.tokens
        var selectedColor = existing?.color ?: PROFILE_COLORS.first()
        var isKids = existing?.kids ?: false
        var clearPinRequested = false

        val title = activity.getString(if (existing == null) R.string.profiles_new_title else R.string.profiles_edit_title)
        FocusTrapDialog.showCustom(activity, title, widthDp = 500) { dlg, body ->
            val nameLbl = TextView(activity).apply {
                text = activity.getString(R.string.profiles_name_label)
                setTextColor(t.text2)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            }
            val nameInput = EditText(activity).apply {
                setText(existing?.name.orEmpty())
                hint = activity.getString(R.string.profiles_name_hint)
                setTextColor(t.text)
                setHintTextColor(t.text3)
                typeface = ThemeEngine.typeface()
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                background = ThemeEngine.buttonSelector(activity, primary = false)
                setPadding(FocusTrapDialog.dp(activity, 12), FocusTrapDialog.dp(activity, 9), FocusTrapDialog.dp(activity, 12), FocusTrapDialog.dp(activity, 9))
                isSingleLine = true
                isFocusable = true
                isFocusableInTouchMode = true
            }

            val colorLbl = TextView(activity).apply {
                text = activity.getString(R.string.profiles_color_label)
                setTextColor(t.text2)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            }
            val colorRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val swatchViews = mutableListOf<Pair<String, View>>()
            fun refreshSwatches() {
                for ((hex, v) in swatchViews) {
                    val sel = hex.equals(selectedColor, ignoreCase = true)
                    v.background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(parseColorSafe(hex, t.accent))
                        if (sel) setStroke(FocusTrapDialog.dp(activity, 3), Color.WHITE)
                    }
                    v.alpha = if (sel) 1f else 0.72f
                }
            }
            for (hex in PROFILE_COLORS) {
                val sz = FocusTrapDialog.dp(activity, 34)
                val sw = View(activity).apply {
                    isFocusable = true
                    isFocusableInTouchMode = false
                    setOnFocusChangeListener { v, has ->
                        v.scaleX = if (has) 1.18f else 1f
                        v.scaleY = if (has) 1.18f else 1f
                        v.alpha = if (has || hex.equals(selectedColor, ignoreCase = true)) 1f else 0.72f
                    }
                    setOnClickListener {
                        selectedColor = hex
                        refreshSwatches()
                    }
                }
                swatchViews.add(hex to sw)
                colorRow.addView(sw, LinearLayout.LayoutParams(sz, sz).apply {
                    marginEnd = FocusTrapDialog.dp(activity, 8)
                })
            }
            refreshSwatches()

            val kidsBtn = FocusTrapDialog.makeButton(activity, "").apply {
                fun updateLabel() {
                    val mark = if (isKids) "✓  " else "    "
                    val state = activity.getString(if (isKids) R.string.common_on else R.string.common_off)
                    text = "$mark${activity.getString(R.string.profiles_kids_toggle)}: $state"
                }
                updateLabel()
                setOnClickListener {
                    isKids = !isKids
                    updateLabel()
                }
            }

            val pinLbl = TextView(activity).apply {
                text = activity.getString(R.string.profiles_pin_label) +
                    if (existing?.hasPin == true) " (${activity.getString(R.string.profiles_pin_set)})" else ""
                setTextColor(t.text2)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            }
            val pinInput = EditText(activity).apply {
                hint = activity.getString(R.string.profiles_pin_hint)
                inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
                setTextColor(t.text)
                setHintTextColor(t.text3)
                typeface = ThemeEngine.typeface()
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                background = ThemeEngine.buttonSelector(activity, primary = false)
                setPadding(FocusTrapDialog.dp(activity, 12), FocusTrapDialog.dp(activity, 9), FocusTrapDialog.dp(activity, 12), FocusTrapDialog.dp(activity, 9))
                isSingleLine = true
                isFocusable = true
                isFocusableInTouchMode = true
            }
            val clearPinBtn = if (existing?.hasPin == true) {
                FocusTrapDialog.makeChipButton(activity, activity.getString(R.string.profiles_pin_clear)).apply {
                    setOnClickListener {
                        clearPinRequested = true
                        pinInput.setText("")
                        pinLbl.text = activity.getString(R.string.profiles_pin_label)
                        alpha = 0.5f
                        isEnabled = false
                    }
                }
            } else null

            val saveBtn = FocusTrapDialog.makeButton(activity, activity.getString(R.string.common_save), primary = true).apply {
                gravity = Gravity.CENTER
                setOnClickListener {
                    val cleanName = nameInput.text?.toString()?.trim().orEmpty()
                    if (cleanName.isEmpty()) {
                        nameInput.requestFocus()
                        return@setOnClickListener
                    }
                    val pinText = pinInput.text?.toString()?.trim().orEmpty()
                    scope.launch {
                        if (existing == null) {
                            val payload = JSONObject()
                                .put("name", cleanName)
                                .put("color", selectedColor)
                                .put("kids", isKids)
                            if (pinText.isNotEmpty()) payload.put("pin", pinText)
                            CoreBridge.call("profiles.create", payload)
                        } else {
                            val payload = JSONObject()
                                .put("id", existing.id)
                                .put("name", cleanName)
                                .put("color", selectedColor)
                                .put("kids", isKids)
                            if (clearPinRequested) {
                                payload.put("pin", "")
                            } else if (pinText.isNotEmpty()) {
                                payload.put("pin", pinText)
                            }
                            CoreBridge.call("profiles.update", payload)
                        }
                        dlg.dismiss()
                        onSaved()
                    }
                }
            }
            val cancelBtn = FocusTrapDialog.makeButton(activity, activity.getString(R.string.common_cancel)).apply {
                gravity = Gravity.CENTER
                setOnClickListener { dlg.dismiss() }
            }

            body.addView(nameLbl, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = FocusTrapDialog.dp(activity, 4) })
            body.addView(nameInput, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = FocusTrapDialog.dp(activity, 10) })
            body.addView(colorLbl, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = FocusTrapDialog.dp(activity, 6) })
            body.addView(colorRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = FocusTrapDialog.dp(activity, 10) })
            body.addView(kidsBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = FocusTrapDialog.dp(activity, 10) })
            body.addView(pinLbl, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = FocusTrapDialog.dp(activity, 4) })
            body.addView(pinInput, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = FocusTrapDialog.dp(activity, 6) })
            clearPinBtn?.let {
                body.addView(it, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = FocusTrapDialog.dp(activity, 10) })
            }

            if (existing != null && canDelete) {
                val deleteBtn = FocusTrapDialog.makeButton(activity, activity.getString(R.string.common_delete)).apply {
                    gravity = Gravity.CENTER
                    setOnClickListener {
                        FocusTrapDialog.showConfirm(
                            activity = activity,
                            title = activity.getString(R.string.common_delete),
                            message = activity.getString(R.string.profiles_delete_confirm, existing.name),
                            positiveLabel = activity.getString(R.string.common_delete),
                            negativeLabel = activity.getString(R.string.common_cancel),
                            onPositive = {
                                scope.launch {
                                    CoreBridge.call("profiles.delete", JSONObject().put("id", existing.id))
                                    dlg.dismiss()
                                    onSaved()
                                }
                            },
                        )
                    }
                }
                body.addView(deleteBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = FocusTrapDialog.dp(activity, 8) })
            }

            val btnRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
            btnRow.addView(cancelBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = FocusTrapDialog.dp(activity, 8)
            })
            btnRow.addView(saveBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            body.addView(btnRow)

            nameInput
        }
    }

    fun showProfileSwitcher(
        activity: Activity,
        scope: CoroutineScope,
        initialManage: Boolean = false,
        onChanged: () -> Unit,
    ) {
        scope.launch {
            val resp = CoreBridge.call("profiles.list")
            val (activeId, profiles) = parseProfilesResponse(resp)
            if (profiles.isEmpty()) return@launch
            var manageMode = initialManage
            val title = activity.getString(if (manageMode) R.string.profiles_manage_title else R.string.profiles_switch_title)
            val t = ThemeEngine.tokens

            FocusTrapDialog.showCustom(activity, title, widthDp = 500) { dlg, body ->
                var firstFocus: View? = null
                val listHost = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }

                fun buildRows(): View? {
                    listHost.removeAllViews()
                    var focusTarget: View? = null
                    for (p in profiles) {
                        val isActive = p.id == activeId
                        val row = LinearLayout(activity).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            background = ThemeEngine.buttonSelector(activity, primary = isActive && !manageMode)
                            setPadding(FocusTrapDialog.dp(activity, 12), FocusTrapDialog.dp(activity, 9), FocusTrapDialog.dp(activity, 12), FocusTrapDialog.dp(activity, 9))
                            isFocusable = true
                            isFocusableInTouchMode = false
                            setOnClickListener {
                                if (manageMode) {
                                    val openEditor = {
                                        dlg.dismiss()
                                        showProfileEditor(activity, scope, p, canDelete = profiles.size > 1) {
                                            onChanged()
                                            showProfileSwitcher(activity, scope, initialManage = true, onChanged = onChanged)
                                        }
                                    }
                                    if (p.hasPin) {
                                        showPinPrompt(activity, p) { openEditor() }
                                    } else {
                                        openEditor()
                                    }
                                } else {
                                    val doSwitch = {
                                        scope.launch {
                                            CoreBridge.call("profiles.switch", JSONObject().put("id", p.id))
                                            Toast.makeText(
                                                activity,
                                                activity.getString(R.string.profiles_switched, p.name),
                                                Toast.LENGTH_SHORT,
                                            ).show()
                                            dlg.dismiss()
                                            onChanged()
                                        }
                                    }
                                    if (p.hasPin && !isActive) {
                                        showPinPrompt(activity, p) { doSwitch() }
                                    } else {
                                        doSwitch()
                                    }
                                }
                            }
                        }
                        val avatar = makeAvatarCircle(activity, p.name, p.color, 34)
                        val nameTv = TextView(activity).apply {
                            text = p.name
                            setTextColor(t.text)
                            typeface = ThemeEngine.typeface(bold = isActive)
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                            maxLines = 1
                            ellipsize = TextUtils.TruncateAt.END
                        }
                        row.addView(avatar)
                        row.addView(nameTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                            marginStart = FocusTrapDialog.dp(activity, 12)
                            marginEnd = FocusTrapDialog.dp(activity, 8)
                        })
                        if (p.kids) {
                            row.addView(makeSmallBadge(activity, activity.getString(R.string.profiles_kids_badge), parseColorSafe("#10b981", t.accent)).apply {
                                (layoutParams as? LinearLayout.LayoutParams)?.marginEnd = FocusTrapDialog.dp(activity, 6)
                            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                                marginEnd = FocusTrapDialog.dp(activity, 6)
                            })
                        }
                        if (p.hasPin) {
                            row.addView(makeSmallBadge(activity, activity.getString(R.string.profiles_pin_protected), Color.parseColor("#475569")), LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                                marginEnd = FocusTrapDialog.dp(activity, 6)
                            })
                        }
                        if (isActive) {
                            row.addView(TextView(activity).apply {
                                text = "✓"
                                setTextColor(t.accent)
                                typeface = ThemeEngine.typeface(bold = true)
                                setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
                            })
                        }
                        listHost.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            bottomMargin = FocusTrapDialog.dp(activity, 7)
                        })
                        if (focusTarget == null || (isActive && !manageMode)) {
                            focusTarget = row
                        }
                    }
                    return focusTarget
                }

                firstFocus = buildRows()
                body.addView(listHost)

                val footerRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
                if (manageMode) {
                    val addBtn = FocusTrapDialog.makeButton(activity, activity.getString(R.string.profiles_add_btn), primary = true).apply {
                        gravity = Gravity.CENTER
                        setOnClickListener {
                            dlg.dismiss()
                            showProfileEditor(activity, scope, null, canDelete = false) {
                                onChanged()
                                showProfileSwitcher(activity, scope, initialManage = true, onChanged = onChanged)
                            }
                        }
                    }
                    firstFocus = addBtn
                    footerRow.addView(addBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = FocusTrapDialog.dp(activity, 8)
                    })
                } else {
                    val manageBtn = FocusTrapDialog.makeButton(activity, activity.getString(R.string.profiles_manage_btn)).apply {
                        gravity = Gravity.CENTER
                        setOnClickListener {
                            dlg.dismiss()
                            showProfileSwitcher(activity, scope, initialManage = true, onChanged = onChanged)
                        }
                    }
                    footerRow.addView(manageBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = FocusTrapDialog.dp(activity, 8)
                    })
                }
                val closeBtn = FocusTrapDialog.makeButton(activity, activity.getString(R.string.common_close)).apply {
                    gravity = Gravity.CENTER
                    setOnClickListener { dlg.dismiss() }
                }
                footerRow.addView(closeBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                body.addView(footerRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = FocusTrapDialog.dp(activity, 6)
                })
                firstFocus ?: closeBtn
            }
        }
    }

    fun showPhoneProfilesQrDialog(
        activity: Activity,
        scope: CoroutineScope,
        onImported: () -> Unit,
    ) {
        scope.launch {
            val startResp = CoreBridge.call("phone.start")
            if (!startResp.optBoolean("ok")) {
                FocusTrapDialog.showMessage(activity, activity.getString(R.string.common_error), startResp.optString("error", activity.getString(R.string.common_error)))
                return@launch
            }
            val startData = CoreBridge.optDataObject(startResp)
            val baseUrl = startData.optString("url", "").trim()
            if (baseUrl.isEmpty()) {
                FocusTrapDialog.showMessage(activity, activity.getString(R.string.common_error), activity.getString(R.string.common_error))
                return@launch
            }
            val token = startData.optString("token", "").ifBlank {
                val qIdx = baseUrl.indexOf("t=")
                if (qIdx >= 0) baseUrl.substring(qIdx + 2).substringBefore('&') else ""
            }
            val originUrl = baseUrl.substringBefore('?').trimEnd('/')
            val qrUrl = if (baseUrl.contains("#")) baseUrl else "$baseUrl#profiles"
            val exportUrl = if (token.isNotEmpty()) "$originUrl/api/profiles-export.zip?t=$token" else "$originUrl/api/profiles-export.zip"

            val initStatus = CoreBridge.optDataObject(CoreBridge.call("phone.status"))
            var baselineImports = initStatus.optLong("importCount", 0L)

            val t = ThemeEngine.tokens
            val pollHandler = Handler(Looper.getMainLooper())
            var activeDialog: Dialog? = null
            var statusTvRef: TextView? = null
            var pollStopped = false

            val pollRunnable = object : Runnable {
                override fun run() {
                    if (pollStopped || activeDialog?.isShowing != true) return
                    val self = this
                    scope.launch {
                        val st = CoreBridge.optDataObject(CoreBridge.call("phone.status"))
                        val count = st.optLong("importCount", 0L)
                        if (count > baselineImports) {
                            baselineImports = count
                            statusTvRef?.text = activity.getString(R.string.sync_qr_imported)
                            statusTvRef?.setTextColor(Color.parseColor("#34d399"))
                            Toast.makeText(activity, activity.getString(R.string.sync_qr_imported), Toast.LENGTH_LONG).show()
                            onImported()
                        }
                        if (!pollStopped && activeDialog?.isShowing == true) {
                            pollHandler.postDelayed(self, 1500L)
                        }
                    }
                }
            }

            val dlg = FocusTrapDialog.showCustom(activity, activity.getString(R.string.sync_qr_title), widthDp = 560) { d, body ->
                activeDialog = d
                val leadTv = TextView(activity).apply {
                    text = activity.getString(R.string.sync_qr_lead)
                    setTextColor(t.text)
                    typeface = ThemeEngine.typeface(bold = true)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                    gravity = Gravity.CENTER
                }
                body.addView(leadTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = FocusTrapDialog.dp(activity, 12)
                })

                val qrBmp = QrCodeBitmap.generate(qrUrl, FocusTrapDialog.dp(activity, 200))
                if (qrBmp != null) {
                    val qrWrap = LinearLayout(activity).apply {
                        gravity = Gravity.CENTER
                        background = GradientDrawable().apply {
                            setColor(Color.WHITE)
                            cornerRadius = FocusTrapDialog.dp(activity, 10).toFloat()
                        }
                        setPadding(FocusTrapDialog.dp(activity, 8), FocusTrapDialog.dp(activity, 8), FocusTrapDialog.dp(activity, 8), FocusTrapDialog.dp(activity, 8))
                        addView(ImageView(activity).apply {
                            setImageBitmap(qrBmp)
                            scaleType = ImageView.ScaleType.FIT_CENTER
                        }, LinearLayout.LayoutParams(FocusTrapDialog.dp(activity, 196), FocusTrapDialog.dp(activity, 196)))
                    }
                    body.addView(qrWrap, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        gravity = Gravity.CENTER_HORIZONTAL
                        bottomMargin = FocusTrapDialog.dp(activity, 10)
                    })
                }

                val urlTv = TextView(activity).apply {
                    text = qrUrl
                    setTextColor(t.accent)
                    typeface = ThemeEngine.typeface(bold = true)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    gravity = Gravity.CENTER
                }
                val dlTv = TextView(activity).apply {
                    text = activity.getString(R.string.sync_qr_download_hint, exportUrl)
                    setTextColor(t.text3)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    gravity = Gravity.CENTER
                }
                val statusTv = TextView(activity).apply {
                    text = activity.getString(R.string.sync_qr_waiting)
                    setTextColor(t.text2)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                    gravity = Gravity.CENTER
                }
                statusTvRef = statusTv

                body.addView(urlTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = FocusTrapDialog.dp(activity, 6)
                })
                body.addView(dlTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = FocusTrapDialog.dp(activity, 8)
                })
                body.addView(statusTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = FocusTrapDialog.dp(activity, 12)
                })

                val closeBtn = FocusTrapDialog.makeButton(activity, activity.getString(R.string.common_close), primary = true).apply {
                    gravity = Gravity.CENTER
                    setOnClickListener { d.dismiss() }
                }
                body.addView(closeBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                closeBtn
            }
            dlg.setOnDismissListener {
                pollStopped = true
                pollHandler.removeCallbacks(pollRunnable)
            }
            pollHandler.postDelayed(pollRunnable, 1500L)
        }
    }
}
