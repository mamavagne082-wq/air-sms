package com.airhybrid.app

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Color
import android.os.Bundle
import android.os.IBinder
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.airhybrid.app.core.AccountEnforcement
import com.airhybrid.app.core.AppStore
import com.airhybrid.app.core.DiscoverUser
import com.airhybrid.app.core.EnforcementAction
import com.airhybrid.app.core.FirebaseSyncManager
import com.airhybrid.app.core.ModerationReport
import com.airhybrid.app.core.StaffRole
import com.airhybrid.app.service.RelayService
import com.airhybrid.app.ui.VerifiedBadgeHelper
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Meta/Instagram-style 3-Tier RBAC Trust & Safety Dashboard (`OWNER -> ADMIN -> MODERATOR`).
 *
 * Strictly enforces:
 * - Only OWNER (@alaminislam3829 | ID: 0000000001 | OTP Gmail) sees `Manage Staff` tab and can
 *   appoint/remove ADMIN or MODERATOR roles via `amairsms/v1/admin/roles`.
 * - OWNER is immutable: NO Admin, Mod, or remote packet can ban/suspend/warn/demote OWNER.
 * - ADMIN can Warn / Suspend (24h/7d) / Ban / Unban normal USER accounts ONLY.
 * - MODERATOR can Warn / Suspend (24h/7d) normal USER accounts ONLY (never permanently Ban or Unban).
 * - Any target who is Staff displays `Protected Staff` to non-Owner viewers.
 */
class AdminDashboardActivity : AppCompatActivity() {

    private enum class DashTab { OVERVIEW, REPORTS, USERS, STAFF }

    private lateinit var store: AppStore
    private var relayService: RelayService? = null
    private var bound = false
    private var activeTab = DashTab.OVERVIEW
    private var showOpenReportsOnly = true
    private var userQuery = ""

    private lateinit var tvRoleBadge: TextView
    private lateinit var tabOverview: TextView
    private lateinit var tabReports: TextView
    private lateinit var tabUsers: TextView
    private lateinit var tabStaff: TextView

    private lateinit var panelOverview: View
    private lateinit var panelReports: View
    private lateinit var panelUsers: View
    private lateinit var panelStaff: View

    private lateinit var tvMetricTotalUsers: TextView
    private lateinit var tvMetricOnlineNow: TextView
    private lateinit var tvMetricOpenReports: TextView
    private lateinit var tvMetricBannedCount: TextView
    private lateinit var etOverviewQuickTarget: EditText
    private lateinit var btnOverviewMigrateUids: TextView
    private lateinit var containerOverviewLog: LinearLayout

    private lateinit var chipReportsOpen: TextView
    private lateinit var chipReportsAll: TextView
    private lateinit var containerReportsList: LinearLayout

    private lateinit var etUserSearch: EditText
    private lateinit var containerUsersList: LinearLayout

    private lateinit var etStaffTarget: EditText
    private lateinit var containerStaffRoster: LinearLayout

    private val dtFmt = SimpleDateFormat("dd MMM, hh:mm a", Locale.getDefault())

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val svc = (binder as? RelayService.LocalBinder)?.getService() ?: return
            relayService = svc
            bound = true
            if (store.isOwner) {
                svc.syncMasterStaffRosterIfOwner()
                lifecycleScope.launch {
                    val migRes = FirebaseSyncManager.migrateExistingUsersToSequentialIds(
                        this@AdminDashboardActivity,
                        store,
                        onlyIfNeeded = true
                    )
                    migRes.onSuccess { summary ->
                        if (summary.migratedCount > 0) {
                            Toast.makeText(
                                this@AdminDashboardActivity,
                                summary.summaryText(),
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                    refreshAllPanels()
                }
            }
        }
        override fun onServiceDisconnected(name: ComponentName?) {
            relayService = null
            bound = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = AppStore.getInstance(this)
        if (!store.hasStaffAccess) {
            finish()
            return
        }
        setContentView(R.layout.activity_admin_dashboard)

        tvRoleBadge = findViewById(R.id.tvAdminRoleBadge)
        tabOverview = findViewById(R.id.tabAdminOverview)
        tabReports = findViewById(R.id.tabAdminReports)
        tabUsers = findViewById(R.id.tabAdminUsers)
        tabStaff = findViewById(R.id.tabAdminStaff)

        panelOverview = findViewById(R.id.panelAdminOverview)
        panelReports = findViewById(R.id.panelAdminReports)
        panelUsers = findViewById(R.id.panelAdminUsers)
        panelStaff = findViewById(R.id.panelAdminStaff)

        tvMetricTotalUsers = findViewById(R.id.tvMetricTotalUsers)
        tvMetricOnlineNow = findViewById(R.id.tvMetricOnlineNow)
        tvMetricOpenReports = findViewById(R.id.tvMetricOpenReports)
        tvMetricBannedCount = findViewById(R.id.tvMetricBannedCount)
        etOverviewQuickTarget = findViewById(R.id.etOverviewQuickTarget)
        btnOverviewMigrateUids = findViewById(R.id.btnOverviewMigrateUids)
        containerOverviewLog = findViewById(R.id.containerOverviewLog)
        btnOverviewMigrateUids.setOnClickListener { triggerManualUidMigration() }

        chipReportsOpen = findViewById(R.id.chipReportsOpen)
        chipReportsAll = findViewById(R.id.chipReportsAll)
        containerReportsList = findViewById(R.id.containerReportsList)

        etUserSearch = findViewById(R.id.etAdminUserSearch)
        containerUsersList = findViewById(R.id.containerAdminUsersList)

        etStaffTarget = findViewById(R.id.etStaffTarget)
        containerStaffRoster = findViewById(R.id.containerStaffRoster)

        val prefill = intent.getStringExtra(EXTRA_FOCUS_QUERY).orEmpty()
        if (prefill.isNotEmpty()) {
            userQuery = prefill.trim().lowercase().removePrefix("@")
            etUserSearch.setText(prefill)
            activeTab = DashTab.USERS
        }

        findViewById<View>(R.id.btnAdminBack).setOnClickListener { finish() }
        tabOverview.setOnClickListener { selectTab(DashTab.OVERVIEW) }
        tabReports.setOnClickListener { selectTab(DashTab.REPORTS) }
        tabUsers.setOnClickListener { selectTab(DashTab.USERS) }
        tabStaff.setOnClickListener { if (store.isOwner) selectTab(DashTab.STAFF) }

        findViewById<View>(R.id.btnOverviewInspect).setOnClickListener {
            val q = etOverviewQuickTarget.text?.toString()?.trim().orEmpty()
            if (q.isNotEmpty()) {
                userQuery = q.lowercase().removePrefix("@")
                etUserSearch.setText(userQuery)
                selectTab(DashTab.USERS)
            }
        }

        chipReportsOpen.setOnClickListener {
            showOpenReportsOnly = true
            updateReportChips()
            renderReports()
        }
        chipReportsAll.setOnClickListener {
            showOpenReportsOnly = false
            updateReportChips()
            renderReports()
        }

        etUserSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                userQuery = s?.toString()?.trim()?.lowercase()?.removePrefix("@").orEmpty()
                renderUsers()
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        findViewById<View>(R.id.btnAdminDirectAction).setOnClickListener {
            val q = userQuery
            if (q.isBlank()) {
                Toast.makeText(this, "Enter a @username or User ID first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val uid = if (q.all { it.isDigit() }) AppStore.normalizeUidQuery(q).ifBlank { q } else ""
            val uname = if (uid.isEmpty()) q else ""
            showEnforcementPickerDialog(uname, uid, "")
        }

        findViewById<View>(R.id.btnMakeAdmin).setOnClickListener { assignRoleFromOwnerInput(StaffRole.ADMIN) }
        findViewById<View>(R.id.btnMakeMod).setOnClickListener { assignRoleFromOwnerInput(StaffRole.MODERATOR) }
        findViewById<View>(R.id.btnRemoveRole).setOnClickListener { assignRoleFromOwnerInput(StaffRole.USER) }

        updateRoleChrome()
        selectTab(activeTab)

        lifecycleScope.launch { store.discoverUsersFlow.collect { refreshAllPanels() } }
        lifecycleScope.launch { store.reportsFlow.collect { refreshAllPanels() } }
        lifecycleScope.launch { store.allEnforcementsFlow.collect { refreshAllPanels() } }
        lifecycleScope.launch { store.staffRosterFlow.collect { refreshAllPanels() } }
        lifecycleScope.launch { store.verifiedGrantsFlow.collect { refreshAllPanels() } }
    }

    override fun onStart() {
        super.onStart()
        bindService(Intent(this, RelayService::class.java), conn, Context.BIND_AUTO_CREATE)
    }

    override fun onStop() {
        super.onStop()
        if (bound) {
            unbindService(conn)
            bound = false
        }
    }

    private fun updateRoleChrome() {
        val role = store.myStaffRole()
        tvRoleBadge.text = role.badge
        tvRoleBadge.background.setTint(
            when (role) {
                StaffRole.OWNER -> Color.parseColor("#F59E0B")
                StaffRole.ADMIN -> Color.parseColor("#25D366")
                StaffRole.MODERATOR -> Color.parseColor("#3B82F6")
                StaffRole.USER -> Color.GRAY
            }
        )
        // Strict Owner-only visibility for Manage Staff tab & manual UID migration button
        tabStaff.visibility = if (store.isOwner) View.VISIBLE else View.GONE
        btnOverviewMigrateUids.visibility = if (store.isOwner) View.VISIBLE else View.GONE
    }

    private fun triggerManualUidMigration() {
        if (!store.isOwner) return
        lifecycleScope.launch {
            Toast.makeText(this@AdminDashboardActivity, "Scanning Firestore users…", Toast.LENGTH_SHORT).show()
            val res = FirebaseSyncManager.migrateExistingUsersToSequentialIds(
                this@AdminDashboardActivity,
                store,
                onlyIfNeeded = false
            )
            res.onSuccess { summary ->
                refreshAllPanels()
                Toast.makeText(
                    this@AdminDashboardActivity,
                    summary.summaryText(),
                    Toast.LENGTH_LONG
                ).show()
            }.onFailure { err ->
                Toast.makeText(
                    this@AdminDashboardActivity,
                    "Migration failed: ${err.message}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun selectTab(tab: DashTab) {
        if (tab == DashTab.STAFF && !store.isOwner) return
        activeTab = tab
        panelOverview.visibility = if (tab == DashTab.OVERVIEW) View.VISIBLE else View.GONE
        panelReports.visibility = if (tab == DashTab.REPORTS) View.VISIBLE else View.GONE
        panelUsers.visibility = if (tab == DashTab.USERS) View.VISIBLE else View.GONE
        panelStaff.visibility = if (tab == DashTab.STAFF && store.isOwner) View.VISIBLE else View.GONE

        listOf(
            tabOverview to DashTab.OVERVIEW,
            tabReports to DashTab.REPORTS,
            tabUsers to DashTab.USERS,
            tabStaff to DashTab.STAFF
        ).forEach { (tv, t) ->
            val sel = t == tab
            tv.setBackgroundResource(if (sel) R.drawable.bg_chip_active else R.drawable.bg_chip_inactive)
            tv.setTextColor(Color.parseColor(if (sel) "#0B141A" else "#8696A0"))
        }
        refreshAllPanels()
    }

    private fun updateReportChips() {
        chipReportsOpen.setBackgroundResource(if (showOpenReportsOnly) R.drawable.bg_chip_active else R.drawable.bg_chip_inactive)
        chipReportsOpen.setTextColor(Color.parseColor(if (showOpenReportsOnly) "#0B141A" else "#8696A0"))
        chipReportsAll.setBackgroundResource(if (!showOpenReportsOnly) R.drawable.bg_chip_active else R.drawable.bg_chip_inactive)
        chipReportsAll.setTextColor(Color.parseColor(if (!showOpenReportsOnly) "#0B141A" else "#8696A0"))
    }

    private fun refreshAllPanels() {
        if (!store.hasStaffAccess) {
            finish()
            return
        }
        updateRoleChrome()
        renderOverview()
        renderReports()
        renderUsers()
        if (store.isOwner) renderStaffRoster()
    }

    private fun renderOverview() {
        val now = System.currentTimeMillis()
        val users = store.getDiscoverUsers()
        val onlineNow = users.count { now - it.lastSeen <= 3 * 60_000L } + 1
        val reports = store.getModerationReports()
        val openReports = reports.count { it.status == "OPEN" }
        val activeBans = store.getAllEnforcements().count { it.isActiveRestriction(now) }

        tvMetricTotalUsers.text = (users.size + 1).toString()
        tvMetricOnlineNow.text = onlineNow.toString()
        tvMetricOpenReports.text = openReports.toString()
        tvMetricBannedCount.text = activeBans.toString()

        containerOverviewLog.removeAllViews()
        val logs = store.getAllEnforcements().take(12)
        if (logs.isEmpty()) {
            containerOverviewLog.addView(emptyHint("No moderation actions recorded yet."))
            return
        }
        logs.forEach { enf ->
            val card = makeCardLayout()
            val title = TextView(this).apply {
                text = "${enf.action.name} • @${enf.targetUsername.ifBlank { enf.targetUserId }} (${enf.statusLabel()})"
                setTextColor(Color.WHITE)
                textSize = 13f
                setTypeface(null, android.graphics.Typeface.BOLD)
            }
            val sub = TextView(this).apply {
                text = "By ${enf.actorRole.badge} @${enf.actorUsername} • ${enf.reason}\n${dtFmt.format(Date(enf.issuedAtMs))}"
                setTextColor(Color.parseColor("#94A3B8"))
                textSize = 11f
                setPadding(0, 6, 0, 0)
            }
            card.addView(title)
            card.addView(sub)
            containerOverviewLog.addView(card)
        }
    }

    private fun renderReports() {
        val all = store.getModerationReports()
        val shown = if (showOpenReportsOnly) all.filter { it.status == "OPEN" } else all
        containerReportsList.removeAllViews()
        if (shown.isEmpty()) {
            containerReportsList.addView(emptyHint(if (showOpenReportsOnly) "No open reports right now." else "No reports logged yet."))
            return
        }
        val myRole = store.myStaffRole()
        shown.forEach { rep ->
            val card = makeCardLayout()
            val header = TextView(this).apply {
                text = "🚩 ${rep.reason} • ${rep.source} • [${rep.status}]"
                setTextColor(Color.parseColor(if (rep.status == "OPEN") "#FBBF24" else "#94A3B8"))
                textSize = 13f
                setTypeface(null, android.graphics.Typeface.BOLD)
            }
            val reportedLabel = buildString {
                if (rep.reportedUsername.isNotBlank()) append("@${rep.reportedUsername}")
                if (rep.reportedUserId.isNotBlank()) append(" (ID: ${rep.reportedUserId})")
                if (isEmpty()) append("Anon (${rep.reportedAnonId.take(10)})")
            }
            val meta = TextView(this).apply {
                text = "Reported: $reportedLabel\nReporter: @${rep.reporterUsername} (ID: ${rep.reporterUserId}) • ${dtFmt.format(Date(rep.createdAtMs))}"
                setTextColor(Color.WHITE)
                textSize = 12f
                setPadding(0, 6, 0, 6)
            }
            card.addView(header)
            card.addView(meta)

            if (rep.evidenceLines.isNotEmpty()) {
                val evBox = TextView(this).apply {
                    text = "Evidence (Last ${rep.evidenceLines.size} msgs):\n" + rep.evidenceLines.joinToString("\n")
                    setTextColor(Color.parseColor("#CBD5E1"))
                    setBackgroundColor(Color.parseColor("#0B141A"))
                    setPadding(16, 12, 16, 12)
                    textSize = 11f
                }
                card.addView(evBox)
            }

            val targetRole = store.staffRoleFor(rep.reportedUserId, rep.reportedUsername, rep.reportedDeviceId)
            val canWarn = store.canActOn(myRole, targetRole, EnforcementAction.WARN)
            val canBan = store.canActOn(myRole, targetRole, EnforcementAction.BAN)

            val actionsRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, 12, 0, 0)
            }
            if (!canWarn) {
                actionsRow.addView(protectedBadgeView())
            } else {
                actionsRow.addView(actionPill("Dismiss", "#26333D", "#CBD5E1") {
                    relayService?.updateReportStatusByStaff(rep.id, "DISMISSED")
                })
                actionsRow.addView(actionPill("Warn", "#3B2F13", "#FBBF24") {
                    applyActionAndResolveReport(rep, EnforcementAction.WARN, "WARNED")
                })
                actionsRow.addView(actionPill("24h", "#3B2014", "#FB923C") {
                    applyActionAndResolveReport(rep, EnforcementAction.SUSPEND_24H, "SUSPENDED_24H")
                })
                actionsRow.addView(actionPill("7d", "#3B2014", "#F97316") {
                    applyActionAndResolveReport(rep, EnforcementAction.SUSPEND_7D, "SUSPENDED_7D")
                })
                if (canBan) {
                    actionsRow.addView(actionPill("Ban", "#451A22", "#F87171") {
                        applyActionAndResolveReport(rep, EnforcementAction.BAN, "BANNED")
                    })
                }
            }
            card.addView(actionsRow)
            containerReportsList.addView(card)
        }
    }

    private fun applyActionAndResolveReport(
        rep: ModerationReport,
        action: EnforcementAction,
        resolvedStatus: String
    ) {
        val svc = relayService ?: return
        val ok = svc.publishAdminBanOrWarn(
            targetUsername = rep.reportedUsername,
            targetUserId = rep.reportedUserId,
            targetDeviceId = rep.reportedDeviceId,
            action = action,
            reason = "${rep.reason} (${rep.source})"
        )
        if (ok || action == EnforcementAction.WARN || svc.onlineTransport.isConnected()) {
            svc.updateReportStatusByStaff(rep.id, resolvedStatus)
            Toast.makeText(this, "Action applied: ${action.name}", Toast.LENGTH_SHORT).show()
        } else {
            svc.updateReportStatusByStaff(rep.id, resolvedStatus)
            Toast.makeText(this, "Queued locally (connect internet to sync)", Toast.LENGTH_SHORT).show()
        }
    }

    private fun renderUsers() {
        val now = System.currentTimeMillis()
        val myRole = store.myStaffRole()
        val discovered = store.getDiscoverUsers().toMutableList()
        // Include self (Owner/Staff) & any externally enforced IDs
        val selfEntry = DiscoverUser(
            deviceId = store.deviceId,
            username = store.username,
            userId = store.userId,
            name = store.displayName,
            bio = store.aboutStatus,
            lastSeen = now,
            createdAt = store.accountCreatedAtMs
        )
        if (discovered.none { it.username.equals(selfEntry.username, true) }) {
            discovered.add(0, selfEntry)
        }
        store.getAllEnforcements().forEach { enf ->
            val u = enf.targetUsername.ifBlank { enf.targetUserId }
            if (u.isNotBlank() && discovered.none { it.username.equals(u, true) || it.userId == enf.targetUserId }) {
                discovered.add(
                    DiscoverUser(
                        deviceId = enf.targetDeviceId,
                        username = enf.targetUsername.ifBlank { u },
                        userId = enf.targetUserId,
                        name = "@${enf.targetUsername.ifBlank { u }}",
                        lastSeen = enf.issuedAtMs,
                        createdAt = enf.issuedAtMs
                    )
                )
            }
        }

        val filtered = if (userQuery.isBlank()) {
            discovered
        } else {
            val paddedQueryUid = AppStore.normalizeUidQuery(userQuery)
            discovered.filter {
                it.username.contains(userQuery, ignoreCase = true) ||
                    it.userId.contains(userQuery, ignoreCase = true) ||
                    (paddedQueryUid.isNotEmpty() && AppStore.normalizeUidQuery(it.userId) == paddedQueryUid) ||
                    it.name.contains(userQuery, ignoreCase = true)
            }
        }

        containerUsersList.removeAllViews()
        if (filtered.isEmpty()) {
            containerUsersList.addView(emptyHint("No matching users in directory. Tap 'Act ID' above to warn/suspend/ban directly by ID."))
            return
        }

        filtered.forEach { u ->
            val targetRole = store.staffRoleFor(u.userId, u.username, u.deviceId)
            val badgeRole = store.badgeRoleFor(u.userId, u.username, u.deviceId)
            val grant = store.getActiveVerifiedGrant(u.username, u.userId, u.deviceId)
            val enf = store.getLatestEnforcementForTarget(u.username, u.userId, u.deviceId)
            val isRestricted = enf?.isActiveRestriction(now) == true
            val isOnline = now - u.lastSeen <= 3 * 60_000L
            val reportCount = store.getReportCountForUser(u.username, u.userId)
            val strangerFlag = false

            val card = makeCardLayout()
            val roleTag = buildString {
                if (targetRole != StaffRole.USER) append("[${targetRole.badge}]")
                if (grant != null) {
                    if (isNotEmpty()) append(" ")
                    append("[VERIFIED:${grant.planCode}]")
                }
            }
            val title = TextView(this).apply {
                VerifiedBadgeHelper.bindNameWithBadge(this, u.displayTitle(), badgeRole, roleTag)
                setTextColor(Color.WHITE)
                textSize = 14f
                setTypeface(null, android.graphics.Typeface.BOLD)
            }
            val onlineStr = if (isOnline) "🟢 Online" else "Last seen ${dtFmt.format(Date(u.lastSeen))}"
            val statusStr = if (isRestricted) "🔴 ${enf!!.statusLabel(now)}" else "🟢 Active"
            val flagStr = if (strangerFlag) " • ⚑ Stranger Chat Flag" else ""
            val verifiedSub = if (grant != null) {
                if (grant.expiresAtMs == 0L) " • ✓ Verified (${grant.planCode})"
                else " • ✓ Verified (${grant.planCode}, exp ${SimpleDateFormat("dd MMM yy", Locale.getDefault()).format(Date(grant.expiresAtMs))})"
            } else ""
            val createdStr = SimpleDateFormat("dd MMM yyyy", Locale.getDefault()).format(Date(u.createdAt))
            val meta = TextView(this).apply {
                text = "@${u.username} • ID: ${u.userId.ifBlank { "Pending" }}\n" +
                    "$statusStr • $onlineStr$verifiedSub\n" +
                    "Reports: $reportCount • Created: $createdStr$flagStr"
                setTextColor(Color.parseColor("#94A3B8"))
                textSize = 12f
                setPadding(0, 6, 0, 8)
            }
            card.addView(title)
            card.addView(meta)

            val canWarn = store.canActOn(myRole, targetRole, EnforcementAction.WARN)
            val canBan = store.canActOn(myRole, targetRole, EnforcementAction.BAN)
            val canUnban = store.canActOn(myRole, targetRole, EnforcementAction.UNBAN)

            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            if (store.isOwner && targetRole == StaffRole.USER) {
                row.addView(actionPill("✓ Verify", "#132B45", "#60A5FA") {
                    showVerifiedPlanPickerDialog(u.username, u.userId, u.deviceId)
                })
            }
            if (!canWarn) {
                row.addView(protectedBadgeView())
            } else {
                row.addView(actionPill("Warn", "#3B2F13", "#FBBF24") {
                    promptReasonAndApply(u.username, u.userId, u.deviceId, EnforcementAction.WARN)
                })
                row.addView(actionPill("24h", "#3B2014", "#FB923C") {
                    promptReasonAndApply(u.username, u.userId, u.deviceId, EnforcementAction.SUSPEND_24H)
                })
                row.addView(actionPill("7d", "#3B2014", "#F97316") {
                    promptReasonAndApply(u.username, u.userId, u.deviceId, EnforcementAction.SUSPEND_7D)
                })
                if (canBan) {
                    row.addView(actionPill("Ban", "#451A22", "#F87171") {
                        promptReasonAndApply(u.username, u.userId, u.deviceId, EnforcementAction.BAN)
                    })
                }
                if (isRestricted && canUnban) {
                    row.addView(actionPill("Unban", "#103529", "#25D366") {
                        relayService?.publishAdminBanOrWarn(
                            u.username, u.userId, u.deviceId, EnforcementAction.UNBAN, "Unbanned by ${myRole.badge}"
                        )
                        Toast.makeText(this, "Unbanned @${u.username}", Toast.LENGTH_SHORT).show()
                    })
                }
            }
            card.addView(row)
            containerUsersList.addView(card)
        }
    }

    private fun renderStaffRoster() {
        containerStaffRoster.removeAllViews()
        // Always display immutable OWNER at top
        val ownerCard = makeCardLayout().apply {
            addView(TextView(this@AdminDashboardActivity).apply {
                text = "👑 @${AppStore.OWNER_USERNAME} • ID: ${AppStore.OWNER_USER_ID}  [OWNER • IMMUTABLE]"
                setTextColor(Color.parseColor("#FBBF24"))
                textSize = 13f
                setTypeface(null, android.graphics.Typeface.BOLD)
            })
        }
        containerStaffRoster.addView(ownerCard)

        val migrateBtn = actionPill("Migrate All User IDs (10-Digit)", "#103529", "#25D366") {
            triggerManualUidMigration()
        }
        containerStaffRoster.addView(migrateBtn)

        val roster = store.getStaffRoster().entries.sortedByDescending { it.value.rank }
        if (roster.isEmpty()) {
            containerStaffRoster.addView(emptyHint("No Admins or Moderators appointed yet."))
        } else {
            roster.forEach { (key, role) ->
                val card = makeCardLayout()
                val tv = TextView(this).apply {
                    text = "${if (role == StaffRole.ADMIN) "🛡" else "🔧"} $key  [${role.badge}]"
                    setTextColor(Color.WHITE)
                    textSize = 13f
                    setTypeface(null, android.graphics.Typeface.BOLD)
                }
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(0, 10, 0, 0)
                }
                val u = if (key.all { it.isDigit() }) "" else key
                val uid = if (key.all { it.isDigit() }) key else ""
                row.addView(actionPill("Set Admin", "#103529", "#25D366") {
                    relayService?.publishOwnerRoleUpdate(u, uid, "", StaffRole.ADMIN)
                })
                row.addView(actionPill("Set Mod", "#172A3D", "#60A5FA") {
                    relayService?.publishOwnerRoleUpdate(u, uid, "", StaffRole.MODERATOR)
                })
                row.addView(actionPill("Remove", "#451A22", "#FCA5A5") {
                    relayService?.publishOwnerRoleUpdate(u, uid, "", StaffRole.USER)
                })
                card.addView(tv)
                card.addView(row)
                containerStaffRoster.addView(card)
            }
        }

        // Paid Verified Badge Subscribers section (Owner-only management)
        val headerVerified = TextView(this).apply {
            text = "BLUE VERIFIED BADGE SUBSCRIPTIONS (1M • 1Y • LIFETIME • MANUAL)"
            setTextColor(Color.parseColor("#60A5FA"))
            textSize = 11f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setPadding(4, 24, 4, 10)
        }
        containerStaffRoster.addView(headerVerified)
        val btnGrantFromInput = actionPill("+ Grant Verified Plan from Input Box Above", "#132B45", "#60A5FA") {
            val raw = etStaffTarget.text?.toString()?.trim()?.lowercase()?.removePrefix("@").orEmpty()
            if (raw.isEmpty()) {
                Toast.makeText(this, "Enter a @username or User ID above", Toast.LENGTH_SHORT).show()
                return@actionPill
            }
            val paddedRaw = AppStore.normalizeUidQuery(raw)
            val matched = store.getDiscoverUsers().firstOrNull {
                it.username.equals(raw, true) ||
                    it.userId == raw ||
                    (paddedRaw.isNotEmpty() && AppStore.normalizeUidQuery(it.userId) == paddedRaw) ||
                    it.deviceId == raw
            }
            val u = matched?.username ?: if (raw.all { it.isDigit() }) "" else raw
            val uid = matched?.userId ?: if (raw.all { it.isDigit() }) paddedRaw.ifBlank { raw } else ""
            showVerifiedPlanPickerDialog(u, uid, matched?.deviceId.orEmpty())
        }
        containerStaffRoster.addView(btnGrantFromInput)

        val grants = store.getVerifiedGrants().values
            .distinctBy { it.targetKey }
            .sortedByDescending { it.grantedAtMs }
        if (grants.isEmpty()) {
            containerStaffRoster.addView(emptyHint("No active paid Verified Badges granted yet."))
        } else {
            val fmt = SimpleDateFormat("dd MMM yyyy", Locale.getDefault())
            grants.forEach { g ->
                val card = makeCardLayout()
                val expLabel = if (g.expiresAtMs == 0L) "Lifetime" else "Expires ${fmt.format(Date(g.expiresAtMs))}"
                card.addView(TextView(this).apply {
                    VerifiedBadgeHelper.bindNameWithBadge(
                        this,
                        "@${g.targetKey}",
                        StaffRole.ADMIN,
                        "[${g.planCode} • $expLabel]"
                    )
                    setTextColor(Color.WHITE)
                    textSize = 13f
                    setTypeface(null, android.graphics.Typeface.BOLD)
                })
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(0, 10, 0, 0)
                }
                val u = if (g.targetKey.all { it.isDigit() }) "" else g.targetKey
                val uid = if (g.targetKey.all { it.isDigit() }) g.targetKey else ""
                row.addView(actionPill("Change Plan", "#132B45", "#60A5FA") {
                    showVerifiedPlanPickerDialog(u, uid, "")
                })
                row.addView(actionPill("Revoke ✓", "#451A22", "#FCA5A5") {
                    relayService?.publishOwnerVerifiedGrant(u, uid, "", com.airhybrid.app.core.VerifiedPlan.MANUAL, customDays = 0)
                    Toast.makeText(this, "Verified badge revoked for @${g.targetKey}", Toast.LENGTH_SHORT).show()
                })
                card.addView(row)
                containerStaffRoster.addView(card)
            }
        }
    }

    private fun showVerifiedPlanPickerDialog(username: String, userId: String, deviceId: String) {
        if (!store.isOwner) return
        val labelTarget = username.ifBlank { userId }.ifBlank { "user" }
        val items = arrayOf(
            "✓ 1 Month Verified (30 days)",
            "✓ 1 Year Verified (365 days)",
            "✓ Lifetime Verified (Never expires)",
            "✓ Manual Custom Days…",
            "✕ Revoke Blue Verified Badge"
        )
        AlertDialog.Builder(this)
            .setTitle("Verified Badge Plan → @$labelTarget")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> {
                        relayService?.publishOwnerVerifiedGrant(
                            username, userId, deviceId, com.airhybrid.app.core.VerifiedPlan.ONE_MONTH
                        )
                        Toast.makeText(this, "Granted 1M Blue Verified to @$labelTarget", Toast.LENGTH_SHORT).show()
                    }
                    1 -> {
                        relayService?.publishOwnerVerifiedGrant(
                            username, userId, deviceId, com.airhybrid.app.core.VerifiedPlan.ONE_YEAR
                        )
                        Toast.makeText(this, "Granted 1Y Blue Verified to @$labelTarget", Toast.LENGTH_SHORT).show()
                    }
                    2 -> {
                        relayService?.publishOwnerVerifiedGrant(
                            username, userId, deviceId, com.airhybrid.app.core.VerifiedPlan.LIFETIME
                        )
                        Toast.makeText(this, "Granted Lifetime Blue Verified to @$labelTarget", Toast.LENGTH_SHORT).show()
                    }
                    3 -> {
                        val input = EditText(this).apply {
                            hint = "Duration in days (e.g. 90)"
                            inputType = android.text.InputType.TYPE_CLASS_NUMBER
                            setPadding(44, 24, 44, 12)
                        }
                        AlertDialog.Builder(this)
                            .setTitle("Custom Verified Duration")
                            .setView(input)
                            .setPositiveButton("Grant") { _, _ ->
                                val days = input.text?.toString()?.trim()?.toIntOrNull()?.coerceIn(1, 3650) ?: 30
                                relayService?.publishOwnerVerifiedGrant(
                                    username, userId, deviceId, com.airhybrid.app.core.VerifiedPlan.MANUAL, customDays = days
                                )
                                Toast.makeText(this, "Granted ${days}d Blue Verified to @$labelTarget", Toast.LENGTH_SHORT).show()
                            }
                            .setNegativeButton(R.string.cancel, null)
                            .show()
                    }
                    4 -> {
                        relayService?.publishOwnerVerifiedGrant(
                            username, userId, deviceId, com.airhybrid.app.core.VerifiedPlan.MANUAL, customDays = 0
                        )
                        Toast.makeText(this, "Revoked Verified badge for @$labelTarget", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun assignRoleFromOwnerInput(role: StaffRole) {
        if (!store.isOwner) return
        val raw = etStaffTarget.text?.toString()?.trim()?.lowercase()?.removePrefix("@").orEmpty()
        if (raw.isEmpty()) {
            Toast.makeText(this, "Enter a @username or User ID", Toast.LENGTH_SHORT).show()
            return
        }
        val paddedRaw = AppStore.normalizeUidQuery(raw)
        if (store.isOwnerAccountPublic(paddedRaw.ifBlank { raw }, raw)) {
            Toast.makeText(this, "OWNER account is permanent and cannot be modified", Toast.LENGTH_SHORT).show()
            return
        }
        val matched = store.getDiscoverUsers().firstOrNull {
            it.username.equals(raw, true) ||
                it.userId == raw ||
                (paddedRaw.isNotEmpty() && AppStore.normalizeUidQuery(it.userId) == paddedRaw) ||
                it.deviceId == raw
        }
        val targetU = matched?.username ?: if (raw.all { it.isDigit() }) "" else raw
        val targetUid = matched?.userId ?: if (raw.all { it.isDigit() }) paddedRaw.ifBlank { raw } else ""
        val targetDid = matched?.deviceId.orEmpty()
        val ok = relayService?.publishOwnerRoleUpdate(targetU, targetUid, targetDid, role) == true
        etStaffTarget.setText("")
        Toast.makeText(
            this,
            if (ok) "Role updated to ${role.badge} & synced via WSS" else "Role updated locally (connect internet to sync)",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun showEnforcementPickerDialog(username: String, userId: String, deviceId: String) {
        val myRole = store.myStaffRole()
        val targetRole = store.staffRoleFor(userId, username, deviceId)
        if (!store.canActOn(myRole, targetRole, EnforcementAction.WARN)) {
            Toast.makeText(this, "Protected Staff: you cannot act on ${targetRole.badge}", Toast.LENGTH_LONG).show()
            return
        }
        val actions = mutableListOf(
            "Send Official Warning" to EnforcementAction.WARN,
            "Suspend 24 Hours" to EnforcementAction.SUSPEND_24H,
            "Suspend 7 Days" to EnforcementAction.SUSPEND_7D
        )
        if (store.canActOn(myRole, targetRole, EnforcementAction.BAN)) {
            actions.add("Ban Permanently" to EnforcementAction.BAN)
            actions.add("Unban / Restore" to EnforcementAction.UNBAN)
        }
        AlertDialog.Builder(this)
            .setTitle("Moderate ${username.ifBlank { userId }}")
            .setItems(actions.map { it.first }.toTypedArray()) { _, i ->
                val act = actions[i].second
                if (act == EnforcementAction.UNBAN) {
                    relayService?.publishAdminBanOrWarn(username, userId, deviceId, act, "Restored by ${myRole.badge}")
                } else {
                    promptReasonAndApply(username, userId, deviceId, act)
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun promptReasonAndApply(
        username: String,
        userId: String,
        deviceId: String,
        action: EnforcementAction
    ) {
        val input = EditText(this).apply {
            hint = "Reason (e.g., Harassment, Spam, Policy violation)"
            setPadding(44, 24, 44, 12)
        }
        AlertDialog.Builder(this)
            .setTitle("${action.name} -> ${username.ifBlank { userId }}")
            .setView(input)
            .setPositiveButton("Confirm") { _, _ ->
                val reason = input.text?.toString()?.trim().orEmpty().ifBlank { "Community policy violation" }
                val ok = relayService?.publishAdminBanOrWarn(username, userId, deviceId, action, reason) == true
                Toast.makeText(
                    this,
                    if (ok) "${action.name} broadcast via WSS" else "Action saved/denied (check RBAC or internet)",
                    Toast.LENGTH_SHORT
                ).show()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun makeCardLayout(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundResource(R.drawable.bg_input_bar)
        backgroundTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#162026"))
        setPadding(24, 18, 24, 18)
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = 12 }
    }

    private fun protectedBadgeView(): TextView = TextView(this).apply {
        text = "🛡 Protected Staff"
        setTextColor(Color.parseColor("#FBBF24"))
        setBackgroundResource(R.drawable.bg_chip_active)
        backgroundTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#2B2111"))
        setPadding(22, 10, 22, 10)
        textSize = 12f
        setTypeface(null, android.graphics.Typeface.BOLD)
    }

    private fun actionPill(label: String, bgHex: String, textHex: String, onClick: () -> Unit): TextView =
        TextView(this).apply {
            text = label
            setTextColor(Color.parseColor(textHex))
            setBackgroundResource(R.drawable.bg_chip_active)
            backgroundTintList = android.content.res.ColorStateList.valueOf(Color.parseColor(bgHex))
            setPadding(20, 10, 20, 10)
            textSize = 12f
            setTypeface(null, android.graphics.Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = 10 }
            setOnClickListener { onClick() }
        }

    private fun emptyHint(msg: String): TextView = TextView(this).apply {
        text = msg
        setTextColor(Color.parseColor("#8696A0"))
        textSize = 13f
        setPadding(8, 20, 8, 20)
    }

    companion object {
        const val EXTRA_FOCUS_QUERY = "focus_query"

        fun start(context: Context, focusQuery: String = "") {
            val intent = Intent(context, AdminDashboardActivity::class.java).apply {
                if (focusQuery.isNotBlank()) putExtra(EXTRA_FOCUS_QUERY, focusQuery)
            }
            context.startActivity(intent)
        }
    }
}
