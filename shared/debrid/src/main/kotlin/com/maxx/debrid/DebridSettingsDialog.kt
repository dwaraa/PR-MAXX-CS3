package com.maxx.debrid

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine

/**
 * Programmatic Android settings dialog invoked from CloudStream's Plugin Settings button (`openSettings`).
 * Uses no XML layout resources so every torrent extension bundles identically without R-class coupling.
 */
object DebridSettingsDialog {
    private fun runBg(block: suspend () -> Unit) {
        thread(isDaemon = true, name = "maxx-debrid-ui-worker") {
            block.startCoroutine(object : Continuation<Unit> {
                override val context: CoroutineContext = EmptyCoroutineContext
                override fun resumeWith(result: Result<Unit>) {}
            })
        }
    }

    fun show(activityContext: Context) {
        DebridConfigStore.init(activityContext)
        val initial = DebridConfigStore.load(activityContext)
        val mainHandler = Handler(Looper.getMainLooper())
        val dismissed = AtomicBoolean(false)
        val dp = activityContext.resources.displayMetrics.density
        fun px(v: Int): Int = (v * dp).toInt()

        fun onUi(action: () -> Unit) {
            if (!dismissed.get()) {
                mainHandler.post {
                    if (!dismissed.get()) action()
                }
            }
        }

        val root = LinearLayout(activityContext).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(18), px(14), px(18), px(10))
        }

        fun sectionHeader(title: String): TextView = TextView(activityContext).apply {
            text = title
            textSize = 16f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, px(10), 0, px(4))
        }

        fun smallLabel(textValue: String): TextView = TextView(activityContext).apply {
            text = textValue
            textSize = 12f
            setPadding(0, px(4), 0, px(2))
        }

        // --- TorBox Section ---
        root.addView(sectionHeader("TorBox Debrid (torbox.app)"))
        val torboxEnabledCb = CheckBox(activityContext).apply {
            text = "Enable TorBox debrid playback"
            isChecked = initial.torboxEnabled
        }
        val torboxCachedOnlyCb = CheckBox(activityContext).apply {
            text = "Resolve cached TorBox torrents only (faster)"
            isChecked = initial.torboxCachedOnly
        }
        val torboxKeyInput = EditText(activityContext).apply {
            hint = "TorBox API Key (from torbox.app/settings)"
            setText(initial.torboxApiKey)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            isSingleLine = true
        }
        val torboxStatusText = TextView(activityContext).apply {
            text = if (initial.torboxApiKey.isNotBlank()) "Key saved (tap Verify TorBox Key to test)" else "Not configured"
            textSize = 12f
        }
        val torboxTestBtn = Button(activityContext).apply {
            text = "Verify TorBox Key"
            setOnClickListener {
                val key = torboxKeyInput.text?.toString()?.trim().orEmpty()
                if (key.isBlank()) {
                    torboxStatusText.text = "Enter a TorBox API key first."
                    return@setOnClickListener
                }
                torboxStatusText.text = "Checking TorBox API..."
                runBg {
                    val res = DebridManager.getTorBoxClient().verifyToken(key)
                    onUi {
                        torboxStatusText.text = res.fold(
                            onSuccess = { info ->
                                torboxEnabledCb.isChecked = true
                                "Verified: $info"
                            },
                            onFailure = { err -> "Failed: ${err.message}" }
                        )
                    }
                }
            }
        }
        root.addView(torboxEnabledCb)
        root.addView(torboxCachedOnlyCb)
        root.addView(smallLabel("API Key:"))
        root.addView(torboxKeyInput)
        root.addView(torboxTestBtn)
        root.addView(torboxStatusText)

        // --- Seedr Section ---
        root.addView(sectionHeader("Seedr Debrid (seedr.cc)"))
        val seedrEnabledCb = CheckBox(activityContext).apply {
            text = "Enable Seedr debrid playback"
            isChecked = initial.seedrEnabled
        }
        val seedrEmailInput = EditText(activityContext).apply {
            hint = "Seedr Email (optional if using Pair Code)"
            setText(initial.seedrEmail)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
            isSingleLine = true
        }
        val seedrPassInput = EditText(activityContext).apply {
            hint = "Seedr Password"
            setText(initial.seedrPassword)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            isSingleLine = true
        }

        var workingAccessToken = initial.seedrAccessToken
        var workingRefreshToken = initial.seedrRefreshToken
        var workingDeviceCode = initial.seedrDeviceCode

        val seedrStatusText = TextView(activityContext).apply {
            text = when {
                workingAccessToken.isNotBlank() -> "Seedr connected (token saved)"
                initial.seedrEmail.isNotBlank() -> "Email saved (tap Test Login)"
                else -> "Not configured"
            }
            textSize = 12f
        }

        val seedrBtnRow = LinearLayout(activityContext).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val seedrLoginBtn = Button(activityContext).apply {
            text = "Test Login"
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                val em = seedrEmailInput.text?.toString()?.trim().orEmpty()
                val pw = seedrPassInput.text?.toString().orEmpty()
                seedrStatusText.text = "Testing Seedr account..."
                runBg {
                    val client = DebridManager.getSeedrClient()
                    val outcome = if (em.isNotBlank() && pw.isNotBlank()) {
                        val loginRes = client.loginWithPassword(em, pw)
                        loginRes.fold(
                            onSuccess = { tok ->
                                workingAccessToken = tok.accessToken
                                workingRefreshToken = tok.refreshToken
                                val tempCfg = initial.copy(
                                    seedrEnabled = true,
                                    seedrEmail = em,
                                    seedrPassword = pw,
                                    seedrAccessToken = tok.accessToken,
                                    seedrRefreshToken = tok.refreshToken
                                )
                                client.verifyAccount(tempCfg)
                            },
                            onFailure = { Result.failure(it) }
                        )
                    } else {
                        val tempCfg = initial.copy(
                            seedrAccessToken = workingAccessToken,
                            seedrRefreshToken = workingRefreshToken,
                            seedrDeviceCode = workingDeviceCode
                        )
                        client.verifyAccount(tempCfg)
                    }
                    onUi {
                        seedrStatusText.text = outcome.fold(
                            onSuccess = { info ->
                                seedrEnabledCb.isChecked = true
                                "Connected: $info"
                            },
                            onFailure = { err -> "Failed: ${err.message}" }
                        )
                    }
                }
            }
        }

        var pendingDeviceCode: String? = null
        val seedrPairBtn = Button(activityContext).apply {
            text = "Pair Code"
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                val codeToAuthorize = pendingDeviceCode
                if (codeToAuthorize == null) {
                    seedrStatusText.text = "Requesting Seedr device code..."
                    runBg {
                        val res = DebridManager.getSeedrClient().requestDeviceCode()
                        onUi {
                            res.fold(
                                onSuccess = { dc ->
                                    pendingDeviceCode = dc.deviceCode
                                    text = "Confirm Code"
                                    seedrStatusText.text =
                                        "Open ${dc.verificationUrl} and enter code: ${dc.userCode} (then tap Confirm Code)"
                                    runCatching {
                                        activityContext.startActivity(
                                            Intent(Intent.ACTION_VIEW, Uri.parse(dc.verificationUrl))
                                        )
                                    }
                                },
                                onFailure = { err -> seedrStatusText.text = "Code error: ${err.message}" }
                            )
                        }
                    }
                } else {
                    seedrStatusText.text = "Confirming authorization..."
                    runBg {
                        val res = DebridManager.getSeedrClient().authorizeDeviceCode(codeToAuthorize)
                        onUi {
                            res.fold(
                                onSuccess = { tok ->
                                    workingAccessToken = tok.accessToken
                                    workingRefreshToken = tok.refreshToken
                                    workingDeviceCode = codeToAuthorize
                                    pendingDeviceCode = null
                                    text = "Pair Code"
                                    seedrEnabledCb.isChecked = true
                                    seedrStatusText.text = "Paired! Remember to tap Save."
                                },
                                onFailure = { err ->
                                    seedrStatusText.text =
                                        "Waiting: ${err.message} (enter code on seedr.cc/devices then tap Confirm Code)"
                                }
                            )
                        }
                    }
                }
            }
        }
        seedrBtnRow.addView(seedrLoginBtn)
        seedrBtnRow.addView(seedrPairBtn)

        root.addView(seedrEnabledCb)
        root.addView(smallLabel("Email & Password (or use Pair Code for 2FA/Google login):"))
        root.addView(seedrEmailInput)
        root.addView(seedrPassInput)
        root.addView(seedrBtnRow)
        root.addView(seedrStatusText)

        // --- General Torrent Options ---
        root.addView(sectionHeader("General Torrent Options"))
        val keepRawCb = CheckBox(activityContext).apply {
            text = "Also show raw magnet / torrent links"
            isChecked = initial.keepRawTorrents
        }
        root.addView(keepRawCb)

        val scroll = ScrollView(activityContext).apply { addView(root) }

        AlertDialog.Builder(activityContext)
            .setTitle("Debrid Settings (Seedr & TorBox)")
            .setView(scroll)
            .setPositiveButton("Save") { _, _ ->
                val tbKey = torboxKeyInput.text?.toString()?.trim().orEmpty()
                val sEmail = seedrEmailInput.text?.toString()?.trim().orEmpty()
                val sPass = seedrPassInput.text?.toString().orEmpty()
                val updated = DebridConfigState(
                    torboxEnabled = torboxEnabledCb.isChecked || (tbKey.isNotBlank() && initial.torboxApiKey.isBlank()),
                    torboxApiKey = tbKey,
                    torboxCachedOnly = torboxCachedOnlyCb.isChecked,
                    seedrEnabled = seedrEnabledCb.isChecked || (
                        (workingAccessToken.isNotBlank() || (sEmail.isNotBlank() && sPass.isNotBlank())) &&
                            !initial.hasSeedr()
                        ),
                    seedrEmail = sEmail,
                    seedrPassword = sPass,
                    seedrAccessToken = workingAccessToken,
                    seedrRefreshToken = workingRefreshToken,
                    seedrDeviceCode = workingDeviceCode,
                    keepRawTorrents = keepRawCb.isChecked
                )
                DebridConfigStore.save(updated, activityContext)
                Toast.makeText(activityContext, "Debrid settings saved", Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton("Clear") { _, _ ->
                DebridConfigStore.save(DebridConfigState(), activityContext)
                Toast.makeText(activityContext, "Debrid settings cleared", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .setOnDismissListener { dismissed.set(true) }
            .show()
    }
}
