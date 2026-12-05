package io.itch.amphora

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import app.amphora.plugin.PluginError
import app.amphora.plugin.PluginException
import java.util.concurrent.Executors

/**
 * Non-exported setup / account activity launched only via `PluginInfo.setupIntent`.
 *
 * Credentials stay strictly inside this APK's UID (`ItchSettings`): the host never sees the API
 * key, only the displayable `accountName` returned by the next `handshake()`.
 */
class ItchSetupActivity : Activity() {
    private val worker = Executors.newSingleThreadExecutor()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val settings = ItchSettings(this)
        val callerUid = intent.getIntExtra(EXTRA_CALLER_UID, -1)
        val pad = (16 * resources.displayMetrics.density).toInt()
        val gap = (8 * resources.displayMetrics.density).toInt()

        val callerView = TextView(this).apply {
            val pkg = if (callerUid >= 0) packageManager.getNameForUid(callerUid) ?: callerUid.toString() else "?"
            text = getString(R.string.setup_caller, pkg)
        }
        val statusView = TextView(this).apply {
            val acct = settings.accountName
            if (settings.isConfigured && acct != null) {
                text = getString(R.string.setup_signed_in, acct)
                visibility = View.VISIBLE
            } else {
                visibility = View.GONE
            }
        }
        val keyInput = EditText(this).apply {
            hint = getString(R.string.setup_api_key_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            setText(settings.apiKey.orEmpty())
        }
        val openKeysButton = Button(this).apply {
            text = getString(R.string.setup_open_keys)
            setOnClickListener {
                runCatching {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(ItchSettings.API_KEYS_WEB_URL)))
                }
            }
        }
        val baseUrlInput = EditText(this).apply {
            hint = getString(R.string.setup_base_url_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            val saved = settings.apiBaseUrl
            if (saved != ItchSettings.DEFAULT_API_BASE_URL) setText(saved)
        }
        val errorView = TextView(this).apply {
            setTextColor(0xFFB00020.toInt())
            visibility = View.GONE
        }
        val saveButton = Button(this).apply {
            text = getString(R.string.setup_save)
        }
        val signOutButton = Button(this).apply {
            text = getString(R.string.setup_sign_out)
            visibility = if (settings.isConfigured) View.VISIBLE else View.GONE
            setOnClickListener {
                settings.signOut()
                ItchPluginService.invalidateCatalogCache()
                setResult(RESULT_OK)
                finish()
            }
        }

        saveButton.setOnClickListener {
            val rawKey = keyInput.text.toString().trim()
            if (rawKey.isEmpty()) {
                errorView.text = getString(R.string.setup_key_required)
                errorView.visibility = View.VISIBLE
                return@setOnClickListener
            }
            val rawBase = baseUrlInput.text.toString().trim().ifEmpty { ItchSettings.DEFAULT_API_BASE_URL }
            saveButton.isEnabled = false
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
                        saveButton.isEnabled = true
                        saveButton.text = getString(R.string.setup_save)
                        errorView.text = msg
                        errorView.visibility = View.VISIBLE
                    }
                } catch (e: Exception) {
                    runOnUiThread {
                        saveButton.isEnabled = true
                        saveButton.text = getString(R.string.setup_save)
                        errorView.text = getString(R.string.setup_network_error, e.message ?: e.javaClass.simpleName)
                        errorView.visibility = View.VISIBLE
                    }
                }
            }
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            listOf(callerView, statusView, keyInput, openKeysButton, baseUrlInput, errorView, saveButton, signOutButton)
                .forEachIndexed { idx, view ->
                    val lp = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { if (idx > 0) topMargin = gap }
                    addView(view, lp)
                }
        }
        setContentView(ScrollView(this).apply { addView(container) })
    }

    override fun onDestroy() {
        super.onDestroy()
        worker.shutdownNow()
    }

    companion object {
        const val EXTRA_CALLER_UID = "io.itch.amphora.CALLER_UID"
    }
}
