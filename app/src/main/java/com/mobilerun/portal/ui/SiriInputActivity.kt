package com.mobilerun.portal.ui

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.mobilerun.portal.R
import com.mobilerun.portal.core.ControlGate
import com.mobilerun.portal.core.SiriLogic
import com.mobilerun.portal.core.SiriOverlayManager
import com.mobilerun.portal.core.VeilView
import com.mobilerun.portal.service.ReverseConnectionService
import java.util.UUID

/**
 * Fallback input path for the Siri overlay: a transparent Activity hosting
 * the same borderless input. The overlay morph is the default; this exists
 * in case overlay-window IME focus misbehaves on some HyperOS build
 * (enable via pref siri_input_activity, default off). Keyboard handling in
 * an Activity is the most reliable path Android offers.
 */
class SiriInputActivity : AppCompatActivity() {

    companion object {
        var showing = false
            private set
    }

    private fun guarded(block: () -> Unit) {
        runCatching(block).onFailure { disable() }
    }

    private fun disable() {
        runCatching {
            getSharedPreferences(SiriOverlayManager.PREFS, MODE_PRIVATE).edit()
                .putBoolean(SiriOverlayManager.PREF_ENABLED, false).apply()
        }
        runCatching { finish() }
    }

    override fun onResume() {
        super.onResume()
        showing = true
    }

    override fun onPause() {
        showing = false
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && ::edit.isInitialized) guarded {
            edit.requestFocus()
            getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                ?.showSoftInput(edit, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private lateinit var edit: EditText
    private lateinit var errorText: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        guarded { buildUi() }
    }

    private fun dp(v: Float): Int = (v * resources.displayMetrics.density).toInt()

    private fun buildUi() {
        val root = FrameLayout(this)
        val veil = VeilView(this) { disable() }.apply { chatBoost = 1f }
        root.addView(
            veil,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.TOP,
            ),
        )

        val header = TextView(this).apply {
            text = getString(
                if (ControlGate.snapshot().phase == ControlGate.Phase.STOPPED) {
                    R.string.siri_header_stopped
                } else {
                    R.string.siri_header_paused
                },
            )
            textSize = 13f
            setTextColor(0xFF92939F.toInt())
            includeFontPadding = false
        }
        val cont = TextView(this).apply {
            text = getString(R.string.siri_continue)
            textSize = 14f
            setTextColor(0xFFFFE3E8.toInt())
            setPadding(dp(12f), dp(10f), dp(4f), dp(10f))
            setOnClickListener {
                guarded {
                    ControlGate.resumeLocally()
                    finish()
                }
            }
        }
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(header, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(cont)
        }

        errorText = TextView(this).apply {
            textSize = 13f
            setTextColor(0xFFF18D96.toInt())
            visibility = android.view.View.GONE
        }

        edit = EditText(this).apply {
            background = null
            setTextColor(0xFFF5F5F7.toInt())
            setHintTextColor(0xFF92939F.toInt())
            hint = getString(R.string.siri_placeholder)
            textSize = 19f
            includeFontPadding = false
            setPadding(0, dp(8f), dp(8f), dp(8f))
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE
            filters = arrayOf(android.text.InputFilter.LengthFilter(4000))
            maxLines = 3
            imeOptions = EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                runCatching { setTextCursorDrawable(R.drawable.siri_cursor) }
            }
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND) { guarded { send() }; true } else false
            }
        }
        val sendBtn = TextView(this).apply {
            text = "↑"
            textSize = 17f
            gravity = Gravity.CENTER
            setTextColor(0xFF17171A.toInt())
            contentDescription = getString(R.string.siri_send)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xFFFFE3E8.toInt())
            }
            setOnClickListener { guarded { send() } }
        }
        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(edit, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(sendBtn, LinearLayout.LayoutParams(dp(40f), dp(40f)))
        }

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24f), dp(48f), dp(24f), dp(10f))
            setBackgroundColor(Color.TRANSPARENT)
            addView(headerRow)
            addView(errorText)
            addView(inputRow)
        }
        root.addView(
            box,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP,
            ),
        )
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL)
        window.setGravity(Gravity.TOP)
        setContentView(root)
        window.setLayout(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT)
        edit.requestFocus()
    }

    private fun send() {
        val text = edit.text?.toString()?.trim().orEmpty()
        if (text.isEmpty()) return
        val json = SiriLogic.userMessageJson(
            UUID.randomUUID().toString(), text, System.currentTimeMillis(),
        )
        val sent = runCatching {
            ReverseConnectionService.getInstance()?.sendText(json) == true
        }.getOrDefault(false)
        if (sent) {
            // Sending does not resume control; pause latch stays as-is.
            finish()
        } else {
            errorText.text = getString(R.string.siri_send_failed)
            errorText.visibility = android.view.View.VISIBLE
        }
    }
}
