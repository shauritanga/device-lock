package com.devicelock.agent

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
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
        binding.btnPayNow.setOnClickListener { payNowFromSummary(requireOtherNumber = false) }
        binding.btnPayRemaining.setOnClickListener { confirmPayRemaining(requireOtherNumber = false) }
        binding.btnPayOtherNext.setOnClickListener { payNowFromSummary(requireOtherNumber = true) }
        binding.btnPayOtherRemaining.setOnClickListener { confirmPayRemaining(requireOtherNumber = true) }
        binding.btnCallSupport.setOnClickListener { dialSupport() }
        // Optionally pay from another wallet (a relative's, a different SIM). The
        // payment still counts toward this device's loan. The alternate panel puts
        // the number field above the Pay buttons so the next step is obvious.
        binding.btnPayOtherNumber.setOnClickListener { showPayOtherPanel(true) }
        binding.btnPayOtherCancel.setOnClickListener { showPayOtherPanel(false) }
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
        if (controller.isLocked()) {
            startActivity(
                Intent(this, LockScreenActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            )
            finish()
            return
        }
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
        binding.txtReleasedNotice.visibility = if (released) View.VISIBLE else View.GONE

        // Staff diagnostics only — never on the customer Home screen.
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
                if (summary != null) binding.txtStatus.text = summary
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
            setPayActionsEnabled(false)
            setPayRemainingVisible(false)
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
            val nextDue = summary.nextPayment?.let {
                (it.amount - it.amountPaid).coerceAtLeast(0.0)
            } ?: 0.0
            binding.txtNextPayment.text = summary.nextPayment?.let {
                getString(
                    R.string.home_next_due,
                    formatMoney(nextDue, loan.currency),
                    formatApiDate(it.dueDate),
                )
            } ?: getString(R.string.home_all_paid)
            setPayActionsEnabled(loan.remainingAmount > 0.0)
            // Full payoff only when more than the next installment is owed.
            setPayRemainingVisible(loan.remainingAmount > nextDue + 0.5)
        }

        renderInstallments(summary.installments, loan?.currency ?: "")
        renderRecentPayments(summary.recentPayments, loan?.currency ?: "")
        renderProfile(summary)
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
        setPayActionsEnabled(false)
        setPayRemainingVisible(false)
        showPayOtherPanel(false)
        clearList(binding.listInstallments, binding.emptyInstallments, getString(R.string.payments_no_installments))
        clearList(binding.listRecentPayments, binding.emptyRecentPayments, getString(R.string.payments_no_recent))
        binding.listProfileCustomer.removeAllViews()
        binding.listProfileDevice.removeAllViews()
        addProfileField(binding.listProfileCustomer, getString(R.string.profile_name), getString(R.string.profile_unavailable))
        addProfileField(binding.listProfileDevice, getString(R.string.profile_model), getString(R.string.profile_unavailable))
    }

    private fun renderInstallments(items: List<BuyerInstallment>, currency: String) {
        val list = binding.listInstallments
        list.removeAllViews()
        if (items.isEmpty()) {
            list.visibility = View.GONE
            binding.emptyInstallments.visibility = View.VISIBLE
            return
        }
        binding.emptyInstallments.visibility = View.GONE
        list.visibility = View.VISIBLE
        items.forEach { item ->
            val title = if (item.sequence == 0) {
                getString(R.string.payments_deposit)
            } else {
                getString(R.string.payments_installment_n, item.sequence)
            }
            val subtitle = getString(
                R.string.payments_due_on,
                formatApiDate(item.dueDate),
                formatMoney(item.amount, currency),
            )
            addListRow(list, title, subtitle, friendlyStatus(item.status), statusStyle(item.status))
        }
    }

    private fun renderRecentPayments(items: List<BuyerPayment>, currency: String) {
        val list = binding.listRecentPayments
        list.removeAllViews()
        if (items.isEmpty()) {
            list.visibility = View.GONE
            binding.emptyRecentPayments.visibility = View.VISIBLE
            return
        }
        binding.emptyRecentPayments.visibility = View.GONE
        list.visibility = View.VISIBLE
        items.forEach { item ->
            addListRow(
                list,
                formatMoney(item.amount, currency),
                getString(
                    R.string.payments_received_on,
                    formatApiDate(item.receivedAt),
                    friendlyMethod(item.method),
                ),
                friendlyStatus(item.status),
                statusStyle(item.status),
            )
        }
    }

    private fun renderProfile(summary: BuyerSummary) {
        binding.listProfileCustomer.removeAllViews()
        binding.listProfileDevice.removeAllViews()
        val customer = summary.customer
        addProfileField(
            binding.listProfileCustomer,
            getString(R.string.profile_name),
            customer?.fullName?.takeIf { it.isNotBlank() } ?: getString(R.string.profile_unavailable),
        )
        addProfileField(
            binding.listProfileCustomer,
            getString(R.string.profile_mobile),
            customer?.phone?.takeIf { it.isNotBlank() } ?: getString(R.string.profile_unavailable),
        )
        customer?.nationalId?.takeIf { it.isNotBlank() }?.let {
            addProfileField(binding.listProfileCustomer, getString(R.string.profile_national_id), it)
        }
        customer?.address?.takeIf { it.isNotBlank() }?.let {
            addProfileField(binding.listProfileCustomer, getString(R.string.profile_address), it)
        }

        val model = listOfNotNull(summary.device.make, summary.device.model)
            .joinToString(" ")
            .ifBlank { getString(R.string.profile_unavailable) }
        addProfileField(binding.listProfileDevice, getString(R.string.profile_model), model)
        addProfileField(binding.listProfileDevice, getString(R.string.profile_imei), summary.device.imei)
        summary.device.serialNumber?.takeIf { it.isNotBlank() }?.let {
            addProfileField(binding.listProfileDevice, getString(R.string.profile_serial), it)
        }
        addProfileField(
            binding.listProfileDevice,
            getString(R.string.profile_account_status),
            friendlyDeviceStatus(summary.device.status),
        )
    }

    private fun clearList(list: LinearLayout, empty: TextView, emptyText: String) {
        list.removeAllViews()
        list.visibility = View.GONE
        empty.text = emptyText
        empty.visibility = View.VISIBLE
    }

    private fun addListRow(
        parent: LinearLayout,
        title: String,
        subtitle: String,
        status: String,
        style: Pair<Int, Int>,
    ) {
        val row = LayoutInflater.from(this).inflate(R.layout.item_list_row, parent, false)
        row.findViewById<TextView>(R.id.txtRowTitle).text = title
        row.findViewById<TextView>(R.id.txtRowSubtitle).text = subtitle
        val statusView = row.findViewById<TextView>(R.id.txtRowStatus)
        statusView.text = status
        statusView.setBackgroundResource(style.first)
        statusView.setTextColor(ContextCompat.getColor(this, style.second))
        parent.addView(row)
    }

    private fun addProfileField(parent: LinearLayout, label: String, value: String) {
        val row = LayoutInflater.from(this).inflate(R.layout.item_profile_field, parent, false)
        row.findViewById<TextView>(R.id.txtFieldLabel).text = label
        row.findViewById<TextView>(R.id.txtFieldValue).text = value
        parent.addView(row)
    }

    private fun statusStyle(status: String): Pair<Int, Int> = when (status.uppercase(Locale.US)) {
        "PAID", "CONFIRMED", "COMPLETED", "WAIVED" -> R.drawable.bg_status_paid to R.color.ok_700
        "OVERDUE", "FAILED", "LOCKED" -> R.drawable.bg_status_overdue to R.color.danger_700
        else -> R.drawable.bg_status_due to R.color.ink_700
    }

    private fun friendlyStatus(status: String): String = when (status.uppercase(Locale.US)) {
        "PAID" -> "Paid"
        "PENDING" -> "Due"
        "OVERDUE" -> "Overdue"
        "WAIVED" -> "Waived"
        "CONFIRMED" -> "Confirmed"
        "FAILED" -> "Failed"
        "COMPLETED" -> "Done"
        else -> status.replace('_', ' ').lowercase(Locale.US)
            .replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.US) else it.toString() }
    }

    private fun friendlyMethod(method: String): String = when (method.uppercase(Locale.US)) {
        "MPESA" -> "M-Pesa"
        "TIGOPESA" -> "Mixx by Yas"
        "AIRTELMONEY" -> "Airtel Money"
        "HALOPESA" -> "HaloPesa"
        "CASH" -> "Cash"
        "BANK" -> "Bank"
        "CARD" -> "Card"
        else -> method.replace('_', ' ')
    }

    private fun friendlyDeviceStatus(status: String): String = when (status.uppercase(Locale.US)) {
        "ACTIVE" -> "Active"
        "LOCKED" -> "Locked"
        "RELEASED" -> "Released"
        "PENDING_ENROLLMENT" -> "Setting up"
        "DEFAULTED" -> "Defaulted"
        else -> friendlyStatus(status)
    }

    private fun dialSupport() {
        val number = BuildConfig.SUPPORT_PHONE
        val intent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:$number"))
        runCatching { startActivity(intent) }
            .onFailure { toast(getString(R.string.lock_call_failed, number)) }
    }

    private fun formatMoney(amount: Double, currency: String): String =
        listOf(currency, money.format(amount)).filter { it.isNotBlank() }.joinToString(" ")

    private fun showPayOtherPanel(show: Boolean) {
        binding.panelPayRegistered.visibility = if (show) View.GONE else View.VISIBLE
        binding.panelPayOther.visibility = if (show) View.VISIBLE else View.GONE
        if (show) {
            binding.editPayPhone.requestFocus()
        } else {
            binding.editPayPhone.text.clear()
            binding.editPayPhone.error = null
        }
    }

    private fun setPayActionsEnabled(enabled: Boolean) {
        binding.btnPayNow.isEnabled = enabled
        binding.btnPayOtherNext.isEnabled = enabled
        binding.btnPayOtherNumber.isEnabled = enabled
    }

    private fun setPayRemainingVisible(visible: Boolean) {
        val v = if (visible) View.VISIBLE else View.GONE
        binding.btnPayRemaining.visibility = v
        binding.btnPayOtherRemaining.visibility = v
    }

    private fun payNowFromSummary(requireOtherNumber: Boolean) {
        val summary = latestSummary ?: return toast(getString(R.string.summary_failed))
        val loan = summary.loan ?: return toast(getString(R.string.pay_no_loan))
        val amount = summary.nextPayment?.let { (it.amount - it.amountPaid).coerceAtLeast(0.0) }
            ?: loan.remainingAmount
        if (amount <= 0.0) return toast(getString(R.string.pay_nothing_due))
        startPayNow(amount, requireOtherNumber)
    }

    private fun confirmPayRemaining(requireOtherNumber: Boolean) {
        val summary = latestSummary ?: return toast(getString(R.string.summary_failed))
        val loan = summary.loan ?: return toast(getString(R.string.pay_no_loan))
        val amount = loan.remainingAmount
        if (amount <= 0.0) return toast(getString(R.string.pay_nothing_due))
        val pretty = formatMoney(amount, loan.currency)
        AlertDialog.Builder(this)
            .setTitle(R.string.pay_remaining_confirm_title)
            .setMessage(getString(R.string.pay_remaining_confirm_msg, pretty))
            .setPositiveButton(getString(R.string.pay_remaining_confirm_ok, pretty)) { _, _ ->
                startPayNow(amount, requireOtherNumber)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun startPayNow(amount: Double, requireOtherNumber: Boolean) {
        val summary = latestSummary ?: return toast(getString(R.string.summary_failed))
        val phone = if (requireOtherNumber) {
            val typed = binding.editPayPhone.text.toString().filter { it.isDigit() }
            if (!Msisdn.isValidTz(typed)) {
                binding.editPayPhone.error = getString(R.string.lock_pay_other_invalid)
                return
            }
            typed
        } else {
            summary.customer?.phone
        }
        toast(getString(R.string.pay_now_starting))
        agent.payNow(amount, phone) { result ->
            result
                .onSuccess {
                    toast(getString(R.string.pay_now_started))
                    AgentSync.requestImmediateSync(applicationContext)
                    showPayOtherPanel(false)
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
