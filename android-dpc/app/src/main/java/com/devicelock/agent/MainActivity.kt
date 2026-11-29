package com.devicelock.agent

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.devicelock.agent.databinding.ActivityMainBinding
import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

/**
 * Device screen. Its behaviour depends on state:
 *  - Not enrolled  -> one-time staff setup, gated behind a staff PIN. Enrolment
 *    is all a staff member can do; there are no lock/unlock controls here.
 *  - Enrolled      -> a read-only "managed" notice. Nothing on this screen lets
 *    the person holding the device change its lock state; only the backend can.
 *
 * While visible it also polls in the foreground for snappy command delivery;
 * background delivery continues via FCM + [CheckinWorker] when it isn't.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var controller: DeviceLockController
    private lateinit var agent: AgentManager
    private var latestSummary: BuyerSummary? = null
    private val money = NumberFormat.getNumberInstance(Locale.US)
    private val dateFormat = SimpleDateFormat("dd MMM yyyy", Locale.US)

    private val poll = Handler(Looper.getMainLooper())
    private val pollRunnable = object : Runnable {
        override fun run() {
            if (agent.isEnrolled()) checkinSilently()
            poll.postDelayed(this, POLL_INTERVAL_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        supportActionBar?.hide()

        controller = DeviceLockController(this)
        agent = AgentManager(this)
        // Best-effort FCM; must never crash the account screen if Firebase is missing.
        runCatching { AgentMessagingService.refreshToken(applicationContext) }

        binding.btnRefresh.setOnClickListener { refreshStatus() }
        binding.btnStaffUnlock.setOnClickListener { unlockStaff() }
        binding.btnEnroll.setOnClickListener { enroll() }
        binding.btnRelease.setOnClickListener { requestRelease() }
        binding.btnUninstall.setOnClickListener { uninstallSelf() }
        binding.btnDebugRelease.setOnClickListener { requestDebugRelease() }
        binding.btnNotifications.setOnClickListener { toast("No new notifications") }
        binding.btnPayNow.setOnClickListener { payNowFromSummary() }
        // Optionally pay from another wallet (a relative's, a different SIM). The
        // payment still counts toward this device's loan.
        binding.btnPayOtherNumber.setOnClickListener {
            val show = binding.editPayPhone.visibility != View.VISIBLE
            binding.editPayPhone.visibility = if (show) View.VISIBLE else View.GONE
            if (show) binding.editPayPhone.requestFocus() else binding.editPayPhone.text.clear()
        }
        binding.bottomNav.setOnItemSelectedListener {
            showPage(it.itemId)
            true
        }

        // Device-policy and WorkManager calls can stall the main thread after a
        // lock (the system service is busy). Doing them here is what makes the
        // app show "isn't responding" before the account screen can draw.
        thread(name = "policy", start = true) {
            val c = DeviceLockController(applicationContext)
            if (c.isDeviceOwner() && !AgentStore(applicationContext).dormant) {
                runCatching { c.applyManagedRestrictions() }
            }
            if (agent.isEnrolled()) {
                runCatching { AgentSync.schedulePeriodic(applicationContext) }
            }
        }

        refreshStatus()
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
        poll.postDelayed(pollRunnable, POLL_INTERVAL_MS)
    }

    override fun onPause() {
        super.onPause()
        poll.removeCallbacks(pollRunnable)
    }

    /** Reveal staff actions (enroll or release) only on the correct staff PIN. */
    private fun unlockStaff() {
        val pin = binding.inputPin.text.toString()
        if (pin == BuildConfig.STAFF_PIN) {
            binding.staffActions.visibility = View.VISIBLE
            refreshStatus()
        } else {
            toast(getString(R.string.staff_pin_wrong))
        }
    }

    /**
     * Ask the backend to release this device. Staff have NO local authority to
     * release: this only checks in and executes a RELEASE the server has already
     * authorized (loan fully paid, or an owner forced it from the dashboard).
     * If nothing is authorized, the device stays managed.
     */
    private fun requestRelease() {
        AlertDialog.Builder(this)
            .setTitle(R.string.release_confirm_title)
            .setMessage(R.string.release_confirm_msg)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                if (!agent.isEnrolled()) {
                    toast(getString(R.string.release_not_enrolled))
                    return@setPositiveButton
                }
                toast(getString(R.string.release_checking))
                agent.checkinNow(currentlyLocked = controller.isLocked()) { result ->
                    result
                        .onSuccess {
                            val released = it.executed.contains("RELEASE")
                            toast(
                                getString(
                                    if (released) R.string.release_done
                                    else R.string.release_not_authorized,
                                ),
                            )
                            refreshStatus()
                        }
                        .onFailure { toast(it.message ?: "Release check failed") }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /**
     * Debug-only recovery for local testing when the backend rows were deleted
     * before the managed phone was released. Never present in release builds.
     */
    private fun requestDebugRelease() {
        if (!BuildConfig.DEBUG) return
        AlertDialog.Builder(this)
            .setTitle(R.string.debug_release_title)
            .setMessage(R.string.debug_release_msg)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                controller.releaseDevice()
                agent.forgetEnrollment()
                toast(getString(R.string.release_done))
                refreshStatus()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** After release the app is an ordinary app: offer to remove it. */
    private fun uninstallSelf() {
        startActivity(Intent(Intent.ACTION_DELETE, Uri.parse("package:$packageName")))
    }

    private fun enroll() {
        val token = binding.inputEnrollToken.text.toString().trim()
        if (token.isEmpty()) {
            toast("Enter the enrollment token")
            return
        }
        enrollWithToken(token)
    }

    private fun enrollWithToken(token: String) {
        binding.btnEnroll.isEnabled = false
        agent.enroll(token) { result ->
            binding.btnEnroll.isEnabled = true
            result
                .onSuccess { toast(it); refreshStatus() }
                .onFailure { toast("Enroll failed: ${it.message}") }
        }
    }

    private fun checkinSilently() {
        agent.checkinNow(currentlyLocked = controller.isLocked()) { result ->
            result.onSuccess { if (it.executed.isNotEmpty()) toast(it.message) }
            refreshStatus()
        }
    }

    private fun refreshStatus() {
        val enrolled = agent.isEnrolled()
        val released = agent.isReleased()
        binding.btnUninstall.visibility = if (released) View.VISIBLE else View.GONE

        // Managed notice when enrolled; staff actions (once PIN-unlocked) switch
        // between enroll (pre-enrollment) and release (enrolled).
        binding.txtAgent.visibility = if (enrolled || released) View.VISIBLE else View.GONE
        if (enrolled) {
            binding.txtAgent.text = getString(R.string.managed_notice, agent.deviceId())
        }
        if (released) binding.txtAgent.text = getString(R.string.released_notice)
        binding.enrollGroup.visibility = if (enrolled) View.GONE else View.VISIBLE
        binding.btnRelease.visibility = if (enrolled) View.VISIBLE else View.GONE

        if (enrolled) {
            loadCustomerSummary()
        } else {
            renderNoSummary(getString(R.string.summary_not_enrolled))
        }

        // Policy reads talk to the system server. Keep them off this thread so a
        // slow reply cannot freeze the screen the customer is waiting on.
        thread(name = "device-status", start = true) {
            val summary = runCatching { controller.statusSummary() }.getOrNull()
            val owner = runCatching { controller.isDeviceOwner() }.getOrDefault(false)
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                if (summary != null) {
                    binding.txtStatus.text = summary
                    binding.txtLockStatus.text = summary
                }
                binding.txtHint.text = when {
                    released -> getString(R.string.released_notice)
                    owner -> getString(R.string.hint_ready)
                    else -> getString(R.string.hint_not_owner)
                }
                binding.btnDebugRelease.visibility =
                    if (BuildConfig.DEBUG && owner) View.VISIBLE else View.GONE
            }
        }
    }

    private fun showPage(itemId: Int) {
        binding.pageHome.visibility = if (itemId == R.id.nav_home) View.VISIBLE else View.GONE
        binding.pagePayments.visibility = if (itemId == R.id.nav_payments) View.VISIBLE else View.GONE
        binding.pageProfile.visibility = if (itemId == R.id.nav_profile) View.VISIBLE else View.GONE
        binding.pageSupport.visibility = if (itemId == R.id.nav_support) View.VISIBLE else View.GONE
    }

    private fun loadCustomerSummary() {
        binding.txtSummaryState.text = getString(R.string.summary_loading)
        agent.fetchCustomerSummary { result ->
            result
                .onSuccess { renderSummary(it) }
                .onFailure { renderNoSummary(it.message ?: getString(R.string.summary_failed)) }
        }
    }

    private fun renderSummary(outcome: AgentManager.SummaryOutcome) {
        val summary = outcome.summary
        latestSummary = summary
        val loan = summary.loan
        val customerName = summary.customer?.fullName?.takeIf { it.isNotBlank() } ?: "Customer"
        binding.txtGreeting.text = greeting()
        binding.txtAppBarName.text = customerName
        binding.txtAvatar.text = customerName.first().uppercaseChar().toString()
        binding.txtWelcome.text = "Hello, $customerName"
        binding.txtSummaryState.text = if (outcome.cached) {
            "Offline. Showing last update: ${formatDate(outcome.updatedAt)}"
        } else {
            "Updated: ${formatDate(outcome.updatedAt)}"
        }

        if (loan == null) {
            binding.txtRemaining.text = getString(R.string.home_no_loan)
            binding.txtPaid.text = getString(R.string.home_no_loan_detail)
            binding.progressPaid.progress = 0
            binding.txtNextPayment.text = getString(R.string.home_all_paid)
            binding.btnPayNow.isEnabled = false
        } else {
            binding.txtRemaining.text = formatMoney(loan.remainingAmount, loan.currency)
            binding.txtPaid.text = getString(
                R.string.home_paid_of,
                formatMoney(loan.paidAmount, loan.currency),
                formatMoney(loan.totalRepayable, loan.currency),
            )
            binding.progressPaid.progress = if (loan.totalRepayable <= 0.0) {
                0
            } else {
                ((loan.paidAmount / loan.totalRepayable) * 100).toInt().coerceIn(0, 100)
            }
            binding.txtNextPayment.text = summary.nextPayment?.let {
                getString(
                    R.string.home_next_due,
                    formatMoney(it.amount - it.amountPaid, loan.currency),
                    formatApiDate(it.dueDate),
                )
            } ?: getString(R.string.home_all_paid)
            binding.btnPayNow.isEnabled = loan.remainingAmount > 0.0
        }

        binding.txtInstallments.text = buildString {
            appendLine("Installments")
            if (summary.installments.isEmpty()) append("No installments found")
            summary.installments.forEach {
                appendLine(
                    "${if (it.sequence == 0) "Deposit" else "#${it.sequence}"}  ${formatApiDate(it.dueDate)}  ${formatMoney(it.amount, loan?.currency ?: "")}  ${it.status}",
                )
            }
        }
        binding.txtRecentPayments.text = buildString {
            appendLine("Recent payments")
            if (summary.recentPayments.isEmpty()) append("No payments yet")
            summary.recentPayments.forEach {
                appendLine(
                    "${formatApiDate(it.receivedAt)}  ${formatMoney(it.amount, loan?.currency ?: "")}  ${it.method}  ${it.status}",
                )
            }
        }
        binding.txtProfile.text = buildString {
            appendLine("Profile")
            appendLine("Name: ${summary.customer?.fullName ?: "Not available"}")
            appendLine("Phone: ${summary.customer?.phone ?: "Not available"}")
            summary.customer?.nationalId?.let { appendLine("National ID: $it") }
            summary.customer?.address?.let { appendLine("Address: $it") }
            appendLine()
            appendLine("Device")
            appendLine("Model: ${listOfNotNull(summary.device.make, summary.device.model).joinToString(" ").ifBlank { "Not available" }}")
            appendLine("IMEI/ID: ${summary.device.imei}")
            summary.device.serialNumber?.let { appendLine("Serial: $it") }
            appendLine("Status: ${summary.device.status}")
        }
    }

    private fun renderNoSummary(message: String) {
        latestSummary = null
        binding.txtSummaryState.text = message
        binding.txtGreeting.text = greeting()
        binding.txtAppBarName.text = "Customer"
        binding.txtAvatar.text = "C"
        binding.txtWelcome.text = ""
        binding.txtRemaining.text = "—"
        binding.txtPaid.text = message
        binding.progressPaid.progress = 0
        binding.txtNextPayment.text = "—"
        binding.btnPayNow.isEnabled = false
        binding.txtInstallments.text = "Installments\nNot available"
        binding.txtRecentPayments.text = "Recent payments\nNot available"
        binding.txtProfile.text = "Profile\nNot available"
    }

    private fun formatMoney(amount: Double, currency: String): String =
        listOf(currency, money.format(amount)).filter { it.isNotBlank() }.joinToString(" ")

    private fun payNowFromSummary() {
        val summary = latestSummary ?: return toast(getString(R.string.summary_failed))
        val loan = summary.loan ?: return toast("No active loan")
        val amount = summary.nextPayment?.let { (it.amount - it.amountPaid).coerceAtLeast(0.0) }
            ?: loan.remainingAmount
        if (amount <= 0.0) return toast("Nothing to pay")

        // Another number only when the customer chose to type one; otherwise the registered number.
        val other = binding.editPayPhone.visibility == View.VISIBLE
        val typed = if (other) binding.editPayPhone.text.toString().filter { it.isDigit() } else ""
        if (other && !Msisdn.isValidTz(typed)) {
            binding.editPayPhone.error = getString(R.string.lock_pay_other_invalid)
            return
        }
        toast(getString(R.string.pay_now_starting))
        agent.payNow(amount, typed.ifEmpty { summary.customer?.phone }) { result ->
            result
                .onSuccess {
                    toast(getString(R.string.pay_now_started))
                    AgentSync.requestImmediateSync(applicationContext)
                    loadCustomerSummary()
                }
                .onFailure { toast("${getString(R.string.pay_now_failed)}: ${it.message}") }
        }
    }

    private fun formatDate(ms: Long): String =
        if (ms <= 0L) "unknown" else SimpleDateFormat("dd MMM yyyy HH:mm", Locale.US).format(Date(ms))

    private fun greeting(): String {
        val hour = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
        return when (hour) {
            in 5..11 -> "Good morning"
            in 12..16 -> "Good afternoon"
            else -> "Good evening"
        }
    }

    private fun formatApiDate(value: String): String = runCatching {
        dateFormat.format(SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).parse(value)!!)
    }.getOrDefault(value.take(10))

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    companion object {
        private const val POLL_INTERVAL_MS = 10_000L
    }
}
