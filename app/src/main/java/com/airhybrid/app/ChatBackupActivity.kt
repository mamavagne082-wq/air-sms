package com.airhybrid.app

import android.accounts.AccountManager
import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.lifecycle.lifecycleScope
import com.airhybrid.app.core.AppStore
import com.airhybrid.app.core.DriveBackupManager
import com.airhybrid.app.core.DriveOpResult
import com.google.android.gms.auth.api.signin.GoogleSignIn
import com.google.android.gms.common.api.ApiException
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class ChatBackupActivity : AppCompatActivity() {

    private lateinit var store: AppStore
    private lateinit var tvAccountInfo: TextView
    private lateinit var tvLastBackup: TextView
    private lateinit var tvFreqValue: TextView
    private lateinit var pbProgress: ProgressBar
    private lateinit var btnBackUpNow: TextView
    private lateinit var switchWifiOnly: SwitchCompat

    private var pendingDriveAction: String = "backup" // "backup", "restore", or "link"
    private lateinit var driveConsentLauncher: ActivityResultLauncher<Intent>

    private val exportLocalLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
            if (uri == null) return@registerForActivityResult
            lifecycleScope.launch {
                val res = DriveBackupManager.exportLocalBackupToUri(this@ChatBackupActivity, store, uri)
                when (res) {
                    is DriveOpResult.Success -> {
                        renderSummary()
                        Toast.makeText(this@ChatBackupActivity, res.message, Toast.LENGTH_LONG).show()
                    }
                    is DriveOpResult.Failure ->
                        Toast.makeText(this@ChatBackupActivity, res.message, Toast.LENGTH_LONG).show()
                    else -> {}
                }
            }
        }

    private val importLocalLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri == null) return@registerForActivityResult
            lifecycleScope.launch {
                val res = DriveBackupManager.importLocalBackupFromUri(this@ChatBackupActivity, store, uri)
                when (res) {
                    is DriveOpResult.Success -> {
                        renderSummary()
                        Toast.makeText(this@ChatBackupActivity, res.message, Toast.LENGTH_LONG).show()
                    }
                    is DriveOpResult.Failure ->
                        Toast.makeText(this@ChatBackupActivity, res.message, Toast.LENGTH_LONG).show()
                    else -> {}
                }
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        driveConsentLauncher =
            registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
                val pickedEmail = res.data?.getStringExtra(AccountManager.KEY_ACCOUNT_NAME).orEmpty().trim()
                if (pickedEmail.contains("@")) {
                    store.driveAccountEmail = pickedEmail
                    renderSummary()
                }
                if (res.resultCode == Activity.RESULT_OK) {
                    if (pickedEmail.isEmpty()) {
                        runCatching {
                            val acct = GoogleSignIn.getSignedInAccountFromIntent(res.data).getResult(ApiException::class.java)
                            acct?.email?.takeIf { it.contains("@") }?.let { store.driveAccountEmail = it }
                        }
                    }
                    store.driveBackupConnected = true
                    renderSummary()
                    when (pendingDriveAction) {
                        "restore" -> runGoogleDriveRestore()
                        "backup" -> startBackupCoroutine()
                        else -> Toast.makeText(
                            this,
                            "Linked ${store.driveAccountEmail}. Tap Back Up Now to save chats.",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    return@registerForActivityResult
                }

                pbProgress.visibility = View.GONE
                btnBackUpNow.isEnabled = true

                val signInErrorMsg = try {
                    val task = res.data?.let { GoogleSignIn.getSignedInAccountFromIntent(it) }
                    task?.getResult(ApiException::class.java)
                    null
                } catch (e: ApiException) {
                    DriveBackupManager.describeSignInStatusCode(e.statusCode)
                } catch (_: Exception) {
                    null
                }

                val msg = signInErrorMsg
                    ?: "Google Drive authorization was cancelled. Try selecting your phone's Google Account or use Local Backup (.ambak)."
                AlertDialog.Builder(this)
                    .setTitle("Google Drive Authorization")
                    .setMessage(msg)
                    .setPositiveButton("Select Google Account") { _, _ ->
                        driveConsentLauncher.launch(
                            DriveBackupManager.createChooseGoogleAccountIntent(store.driveAccountEmail)
                        )
                    }
                    .setNeutralButton("Use Local .ambak") { _, _ ->
                        exportLocalLauncher.launch("am_air_sms_backup.ambak")
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        setContentView(R.layout.activity_chat_backup)
        store = AppStore.getInstance(this)

        tvAccountInfo = findViewById(R.id.tvBackupAccountInfo)
        tvLastBackup = findViewById(R.id.tvLastBackupSummary)
        tvFreqValue = findViewById(R.id.tvBackupFreqValue)
        pbProgress = findViewById(R.id.pbBackupProgress)
        btnBackUpNow = findViewById(R.id.btnBackUpNow)
        switchWifiOnly = findViewById(R.id.switchBackupWifiOnly)

        findViewById<View>(R.id.btnBackupBack).setOnClickListener { finish() }
        findViewById<View>(R.id.btnChangeDriveAccount).setOnClickListener {
            pendingDriveAction = "link"
            driveConsentLauncher.launch(
                DriveBackupManager.createChooseGoogleAccountIntent(store.driveAccountEmail)
            )
        }
        btnBackUpNow.setOnClickListener { runGoogleDriveBackup() }
        findViewById<View>(R.id.btnRestoreFromDrive).setOnClickListener { runGoogleDriveRestore() }
        findViewById<View>(R.id.rowBackupFrequency).setOnClickListener { showFrequencyDialog() }

        switchWifiOnly.isChecked = store.backupWifiOnly
        switchWifiOnly.setOnCheckedChangeListener { _, checked ->
            store.backupWifiOnly = checked
        }

        findViewById<View>(R.id.btnExportLocalAmbak).setOnClickListener {
            exportLocalLauncher.launch("am_air_sms_backup_${System.currentTimeMillis()}.ambak")
        }
        findViewById<View>(R.id.btnImportLocalAmbak).setOnClickListener {
            importLocalLauncher.launch(arrayOf("*/*"))
        }

        renderSummary()
    }

    private fun renderSummary() {
        val connected = store.driveBackupConnected || DriveBackupManager.hasDriveScope(this)
        val emailLabel = store.driveAccountEmail.ifBlank { store.userEmail }.ifBlank { "Google Account not linked" }
        tvAccountInfo.text = if (connected) "Google Account: $emailLabel (Connected)" else "Google Account: $emailLabel (Tap Back Up to connect)"

        val ts = store.lastBackupAtMs
        val sizeKb = (store.lastBackupSizeBytes / 1024L).coerceAtLeast(1L)
        tvLastBackup.text = if (ts > 0L) {
            val formatted = SimpleDateFormat("dd MMM yyyy, hh:mm a", Locale.getDefault()).format(Date(ts))
            "Last backup: $formatted • Size: $sizeKb KB"
        } else {
            "Last backup: Never"
        }

        tvFreqValue.text = when (store.autoBackupFrequency) {
            "daily" -> "Daily"
            "weekly" -> "Weekly"
            else -> "Only when I tap \"Back up\""
        }
    }

    private fun showFrequencyDialog() {
        val labels = arrayOf("Daily", "Weekly", "Only when I tap \"Back up\"")
        val keys = arrayOf("daily", "weekly", "manual")
        val cur = keys.indexOf(store.autoBackupFrequency).coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle("Back up to Google Drive")
            .setSingleChoiceItems(labels, cur) { dialog, idx ->
                store.autoBackupFrequency = keys[idx]
                renderSummary()
                dialog.dismiss()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun runGoogleDriveBackup() {
        if (store.backupWifiOnly && !DriveBackupManager.isWifiConnected(this)) {
            AlertDialog.Builder(this)
                .setTitle("Wi-Fi Only Backup Enabled")
                .setMessage("Connect to Wi-Fi or turn off \"Back up over Wi-Fi only\" to back up over mobile data.")
                .setPositiveButton("Back up anyway") { _, _ -> startBackupCoroutine() }
                .setNegativeButton(R.string.cancel, null)
                .show()
            return
        }
        startBackupCoroutine()
    }

    private fun startBackupCoroutine() {
        pbProgress.visibility = View.VISIBLE
        pbProgress.progress = 5
        btnBackUpNow.isEnabled = false
        pendingDriveAction = "backup"

        lifecycleScope.launch {
            val res = DriveBackupManager.backupToGoogleDrive(this@ChatBackupActivity, store) { pct ->
                pbProgress.progress = pct
            }
            pbProgress.visibility = View.GONE
            btnBackUpNow.isEnabled = true
            when (res) {
                is DriveOpResult.Success -> {
                    renderSummary()
                    Toast.makeText(this@ChatBackupActivity, res.message, Toast.LENGTH_LONG).show()
                }
                is DriveOpResult.NeedsConsent -> {
                    driveConsentLauncher.launch(res.consentIntent)
                }
                is DriveOpResult.Failure -> {
                    AlertDialog.Builder(this@ChatBackupActivity)
                        .setTitle("Google Drive Backup")
                        .setMessage(res.message)
                        .setPositiveButton("Select Google Account") { _, _ ->
                            pendingDriveAction = "backup"
                            driveConsentLauncher.launch(
                                DriveBackupManager.createChooseGoogleAccountIntent(store.driveAccountEmail)
                            )
                        }
                        .setNeutralButton("Use Local .ambak") { _, _ ->
                            exportLocalLauncher.launch("am_air_sms_backup.ambak")
                        }
                        .setNegativeButton("OK", null)
                        .show()
                }
            }
        }
    }

    private fun runGoogleDriveRestore() {
        pbProgress.visibility = View.VISIBLE
        pbProgress.progress = 25
        pendingDriveAction = "restore"
        lifecycleScope.launch {
            val res = DriveBackupManager.restoreFromGoogleDrive(this@ChatBackupActivity, store, allowConsentPrompt = true)
            pbProgress.visibility = View.GONE
            when (res) {
                is DriveOpResult.Success -> {
                    renderSummary()
                    Toast.makeText(this@ChatBackupActivity, res.message, Toast.LENGTH_LONG).show()
                }
                is DriveOpResult.NeedsConsent -> {
                    driveConsentLauncher.launch(res.consentIntent)
                }
                is DriveOpResult.Failure -> {
                    val msg = if (res.message == "NO_BACKUP_FOUND") {
                        "No encrypted backup found inside your Google Drive appDataFolder yet."
                    } else res.message
                    AlertDialog.Builder(this@ChatBackupActivity)
                        .setTitle("Google Drive Restore")
                        .setMessage(msg)
                        .setPositiveButton("Select Google Account") { _, _ ->
                            pendingDriveAction = "restore"
                            driveConsentLauncher.launch(
                                DriveBackupManager.createChooseGoogleAccountIntent(store.driveAccountEmail)
                            )
                        }
                        .setNeutralButton("Import .ambak") { _, _ ->
                            importLocalLauncher.launch(arrayOf("*/*"))
                        }
                        .setNegativeButton("OK", null)
                        .show()
                }
            }
        }
    }
}
