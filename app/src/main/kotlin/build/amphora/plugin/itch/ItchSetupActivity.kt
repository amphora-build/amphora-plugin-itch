package build.amphora.plugin.itch

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.text.method.PasswordTransformationMethod
import android.text.method.SingleLineTransformationMethod
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import build.amphora.plugin.PluginError
import build.amphora.plugin.PluginException
import java.util.concurrent.Executors

/**
 * Non-exported setup / account overlay launched only via `PluginInfo.setupIntent`.
 *
 * Styled directly on Amphora's dark architectural palette (graphite surfaces, 1dp hairlines,
 * fired-clay accent) using plain Android Views + `GradientDrawable` so the APK stays ~120 KB
 * with zero Compose or Material3 overhead. Credentials never leave this APK's UID.
 */
class ItchSetupActivity : Activity() {
    private val worker = Executors.newSingleThreadExecutor()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val settings = ItchSettings(this)
        val callerUid = intent.getIntExtra(EXTRA_CALLER_UID, -1)
        val isWide = resources.configuration.smallestScreenWidthDp >= 600

        val root = FrameLayout(this).apply {
            setBackgroundColor(COLOR_SCRIM)
            setOnClickListener {
                setResult(RESULT_CANCELED)
                finish()
            }
        }

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBox(COLOR_SURFACE, COLOR_HAIRLINE, radiusDp = 16)
            setPadding(dp(20), dp(20), dp(20), dp(20))
            isClickable = true
        }

        // Overline + Title + Close row
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(
            TextView(this).apply {
                text = getString(R.string.setup_overline)
                setTextColor(COLOR_ACCENT)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = Typeface.MONOSPACE
                letterSpacing = 0.08f
            },
        )
        titleCol.addView(
            TextView(this).apply {
                text = getString(R.string.setup_title)
                setTextColor(COLOR_TEXT)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setPadding(0, dp(2), 0, 0)
            },
        )
        headerRow.addView(titleCol)
        headerRow.addView(
            TextView(this).apply {
                text = "✕"
                setTextColor(COLOR_TEXT_MUTED)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                gravity = Gravity.CENTER
                background = roundedBox(COLOR_SURFACE_RAISED, COLOR_HAIRLINE, radiusDp = 8)
                layoutParams = LinearLayout.LayoutParams(dp(34), dp(34))
                setOnClickListener {
                    setResult(RESULT_CANCELED)
                    finish()
                }
            },
        )
        card.addView(headerRow)

        // Subtle caller transparency + signed-in badge
        val pkg = if (callerUid >= 0) packageManager.getNameForUid(callerUid) ?: callerUid.toString() else "?"
        val subtitleText = buildString {
            val acct = settings.accountName
            if (settings.isConfigured && acct != null) {
                append(getString(R.string.setup_signed_in, acct))
                append(" · ")
            }
            append(getString(R.string.setup_caller, pkg))
        }
        card.addView(
            TextView(this).apply {
                text = subtitleText
                setTextColor(COLOR_TEXT_MUTED)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(0, dp(6), 0, dp(16))
            },
        )

        // API Key field label + masked input with show/hide toggle
        var hasError = false
        var keyVisible = false
        val labelRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), 0, dp(2), dp(6))
        }
        labelRow.addView(
            TextView(this).apply {
                text = getString(R.string.setup_api_key_label)
                setTextColor(COLOR_TEXT_FAINT)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = Typeface.MONOSPACE
                letterSpacing = 0.08f
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            },
        )
        val toggleKeyView = TextView(this).apply {
            text = getString(R.string.setup_show)
            setTextColor(COLOR_ACCENT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        }
        labelRow.addView(toggleKeyView)
        card.addView(labelRow, fullWidthParams())

        val keyInput = EditText(this).apply {
            hint = getString(R.string.setup_api_key_hint)
            setText(settings.apiKey.orEmpty())
            setTextColor(COLOR_TEXT)
            setHintTextColor(COLOR_TEXT_FAINT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.MONOSPACE
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            maxLines = 1
            transformationMethod = PasswordTransformationMethod.getInstance()
            setPadding(dp(12), dp(11), dp(12), dp(11))
            background = roundedBox(COLOR_SURFACE_SUNKEN, COLOR_HAIRLINE_STRONG, radiusDp = 10)
            setOnFocusChangeListener { _, focused ->
                val stroke = when {
                    hasError -> COLOR_DANGER
                    focused -> COLOR_ACCENT_FOCUS
                    else -> COLOR_HAIRLINE_STRONG
                }
                background = roundedBox(COLOR_SURFACE_SUNKEN, stroke, radiusDp = 10)
            }
        }
        toggleKeyView.setOnClickListener {
            keyVisible = !keyVisible
            val pos = keyInput.selectionEnd
            keyInput.transformationMethod = if (keyVisible) {
                SingleLineTransformationMethod.getInstance()
            } else {
                PasswordTransformationMethod.getInstance()
            }
            keyInput.typeface = Typeface.MONOSPACE
            if (pos >= 0) keyInput.setSelection(pos)
            toggleKeyView.text = getString(if (keyVisible) R.string.setup_hide else R.string.setup_show)
        }
        card.addView(keyInput, fullWidthParams())

        // Helper link to itch.io API keys page
        card.addView(
            TextView(this).apply {
                text = getString(R.string.setup_open_keys)
                setTextColor(COLOR_ACCENT)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setPadding(dp(2), dp(10), dp(2), dp(4))
                setOnClickListener {
                    runCatching {
                        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(ItchSettings.API_KEYS_WEB_URL)))
                    }
                }
            },
        )

        // Error message
        val errorView = TextView(this).apply {
            setTextColor(COLOR_DANGER)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(dp(2), dp(6), dp(2), dp(2))
            visibility = View.GONE
        }
        card.addView(errorView)

        // Collapsible Advanced (custom API Base URL for loopback / self-hosted tests)
        val hasCustomBase = settings.apiBaseUrl != ItchSettings.DEFAULT_API_BASE_URL
        var advancedOpen = hasCustomBase
        val baseUrlInput = EditText(this).apply {
            hint = getString(R.string.setup_base_url_hint)
            if (hasCustomBase) setText(settings.apiBaseUrl)
            setTextColor(COLOR_TEXT)
            setHintTextColor(COLOR_TEXT_FAINT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.MONOSPACE
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine(true)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = roundedBox(COLOR_SURFACE_SUNKEN, COLOR_HAIRLINE_STRONG, radiusDp = 10)
            visibility = if (advancedOpen) View.VISIBLE else View.GONE
            setOnFocusChangeListener { _, focused ->
                background = roundedBox(
                    COLOR_SURFACE_SUNKEN,
                    if (focused) COLOR_ACCENT_FOCUS else COLOR_HAIRLINE_STRONG,
                    radiusDp = 10,
                )
            }
        }
        val advancedToggle = TextView(this).apply {
            text = getString(if (advancedOpen) R.string.setup_advanced_hide else R.string.setup_advanced_show)
            setTextColor(COLOR_TEXT_FAINT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(dp(2), dp(12), dp(2), dp(6))
            setOnClickListener {
                advancedOpen = !advancedOpen
                text = getString(if (advancedOpen) R.string.setup_advanced_hide else R.string.setup_advanced_show)
                baseUrlInput.visibility = if (advancedOpen) View.VISIBLE else View.GONE
            }
        }
        card.addView(advancedToggle)
        card.addView(baseUrlInput, fullWidthParams(topMarginDp = 4))

        // Hairline divider
        card.addView(
            View(this).apply { setBackgroundColor(COLOR_HAIRLINE) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply {
                topMargin = dp(18)
                bottomMargin = dp(14)
            },
        )

        // Bottom action bar: left Sign Out (ghost danger), right Cancel + Save & Verify (accent primary)
        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        if (settings.isConfigured) {
            actions.addView(
                actionButton(
                    label = getString(R.string.setup_sign_out),
                    fill = Color.TRANSPARENT,
                    stroke = COLOR_DANGER_SOFT,
                    textColor = COLOR_DANGER,
                ) {
                    settings.signOut()
                    ItchPluginService.invalidateCatalogCache()
                    setResult(RESULT_OK)
                    finish()
                },
            )
        }
        actions.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        val saveButton = actionButton(
            label = getString(R.string.setup_save),
            fill = COLOR_ACCENT,
            stroke = COLOR_ACCENT,
            textColor = COLOR_CANVAS,
            bold = true,
        ) {}
        actions.addView(saveButton)
        card.addView(actions, fullWidthParams())

        saveButton.setOnClickListener {
            val rawKey = keyInput.text.toString().trim()
            if (rawKey.isEmpty()) {
                hasError = true
                keyInput.background = roundedBox(COLOR_SURFACE_SUNKEN, COLOR_DANGER, radiusDp = 10)
                errorView.text = getString(R.string.setup_key_required)
                errorView.visibility = View.VISIBLE
                return@setOnClickListener
            }
            val rawBase = baseUrlInput.text.toString().trim().ifEmpty { ItchSettings.DEFAULT_API_BASE_URL }
            hasError = false
            keyInput.background = roundedBox(COLOR_SURFACE_SUNKEN, COLOR_HAIRLINE_STRONG, radiusDp = 10)
            saveButton.isEnabled = false
            saveButton.alpha = 0.65f
            saveButton.text = getString(R.string.setup_verifying)
            errorView.visibility = View.GONE

            worker.execute {
                try {
                    val user = ItchApiClient(
                        baseUrl = rawBase,
                        apiKey = rawKey,
                        authMessage = getString(R.string.setup_invalid_key),
                        networkMessage = getString(R.string.error_network),
                    ).fetchProfile()
                    settings.saveAccount(rawKey, user.label, rawBase)
                    ItchPluginService.invalidateCatalogCache()
                    runOnUiThread {
                        setResult(RESULT_OK)
                        finish()
                    }
                } catch (e: PluginException) {
                    val msg = if (e.error.code == PluginError.CODE_NEEDS_SETUP) {
                        getString(R.string.setup_invalid_key)
                    } else {
                        getString(R.string.setup_network_error, e.error.debugMessage ?: e.error.userMessage)
                    }
                    runOnUiThread {
                        hasError = true
                        keyInput.background = roundedBox(COLOR_SURFACE_SUNKEN, COLOR_DANGER, radiusDp = 10)
                        saveButton.isEnabled = true
                        saveButton.alpha = 1f
                        saveButton.text = getString(R.string.setup_save)
                        errorView.text = msg
                        errorView.visibility = View.VISIBLE
                    }
                } catch (e: Exception) {
                    runOnUiThread {
                        hasError = true
                        keyInput.background = roundedBox(COLOR_SURFACE_SUNKEN, COLOR_DANGER, radiusDp = 10)
                        saveButton.isEnabled = true
                        saveButton.alpha = 1f
                        saveButton.text = getString(R.string.setup_save)
                        errorView.text = getString(R.string.setup_network_error, e.message ?: e.javaClass.simpleName)
                        errorView.visibility = View.VISIBLE
                    }
                }
            }
        }

        val scroll = ScrollView(this).apply {
            isFillViewport = false
            addView(card)
        }
        val cardLp = FrameLayout.LayoutParams(
            if (isWide) dp(420) else ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            if (isWide) Gravity.CENTER else Gravity.BOTTOM,
        ).apply {
            val m = dp(16)
            setMargins(m, m, m, m)
        }
        root.addView(scroll, cardLp)
        setContentView(root)
        window.insetsController?.let { controller ->
            controller.hide(WindowInsets.Type.statusBars())
            controller.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        worker.shutdownNow()
    }

    private fun actionButton(
        label: String,
        fill: Int,
        stroke: Int,
        textColor: Int,
        bold: Boolean = false,
        onClick: () -> Unit,
    ): TextView = TextView(this).apply {
        text = label
        setTextColor(textColor)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        gravity = Gravity.CENTER
        background = roundedBox(fill, stroke, radiusDp = 10)
        setPadding(dp(16), dp(10), dp(16), dp(10))
        setOnClickListener { onClick() }
    }

    private fun roundedBox(fill: Int, stroke: Int, radiusDp: Int): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(radiusDp).toFloat()
        setColor(fill)
        setStroke(dp(1), stroke)
    }

    private fun fullWidthParams(topMarginDp: Int = 0): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            if (topMarginDp > 0) topMargin = dp(topMarginDp)
        }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        const val EXTRA_CALLER_UID = "build.amphora.plugin.itch.CALLER_UID"

        // Exact Amphora dark palette tokens (ui/.../theme/Color.kt)
        private const val COLOR_SCRIM = 0x990B0C0E.toInt()
        private const val COLOR_CANVAS = 0xFF0B0C0E.toInt()
        private const val COLOR_SURFACE = 0xFF131518.toInt()
        private const val COLOR_SURFACE_RAISED = 0xFF1B1E22.toInt()
        private const val COLOR_SURFACE_SUNKEN = 0xFF0E1012.toInt()
        private const val COLOR_HAIRLINE = 0x17FFFFFF
        private const val COLOR_HAIRLINE_STRONG = 0x26FFFFFF
        private const val COLOR_ACCENT = 0xFFF2784B.toInt()
        private const val COLOR_ACCENT_FOCUS = 0x73F2784B
        private const val COLOR_TEXT = 0xFFF0F2F5.toInt()
        private const val COLOR_TEXT_MUTED = 0xFF9AA1AC.toInt()
        private const val COLOR_TEXT_FAINT = 0xFF6B7280.toInt()
        private const val COLOR_DANGER = 0xFFF05D5E.toInt()
        private const val COLOR_DANGER_SOFT = 0x4DF05D5E
    }
}
