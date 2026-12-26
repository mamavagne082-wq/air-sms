package com.airhybrid.app

import android.app.Activity
import android.os.Bundle
import android.view.View
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.lifecycle.lifecycleScope
import com.airhybrid.app.core.AppStore
import com.airhybrid.app.core.DriveBackupManager
import com.airhybrid.app.core.DriveOpResult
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

    private var pendingDriveAction: String = "backup" // "backup" or "restore"

    private val driveConsentLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
            if (res.resultCode == Activity.RESULT_OK) {
                store.driveBackupConnected = true
                if (pendingDriveAction == "restore") runGoogleDriveRestore() else runGoogleDriveBackup()
            } else {
                pbProgress.visibility = View.GONE
                btnBackUpNow.isEnabled = true
                Toast.makeText(this, "Google Drive permission skipped. You can use Local Backup (.ambak) anytime.", Toast.LENGTH_LONG).show()
            }
        }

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
        setContentView(R.layout.activity_chat_backup)
        store = AppStore.getInstance(this)

        tvAccountInfo = findViewById(R.id.tvBackupAccountInfo)
        tvLastBackup = findViewById(R.id.tvLastBackupSummary)
        tvFreqValue = findViewById(R.id.tvBackupFreqValue)
        pbProgress = findViewById(R.id.pbBackupProgress)
        btnBackUpNow = findViewById(R.id.btnBackUpNow)
        switchWifiOnly = findViewById(R.id.switchBackupWifiOnly)

        findViewById<View>(R.id.btnBackupBack).setOnClickListener { finish() }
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
        val emailLabel = store.userEmail.ifBlank { "Google Account not linked" }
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
                        .setPositiveButton("Use Local .ambak") { _, _ ->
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
                    Toast.makeText(this@ChatBackupActivity, msg, Toast.LENGTH_LONG).show()
                }
            }
        }
    }
}
