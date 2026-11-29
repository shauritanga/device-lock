package com.devicelock.agent

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.devicelock.agent.databinding.ActivityLockBinding
import java.text.NumberFormat
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Full-screen lock shown to the customer when an installment is overdue.
 *
 * It runs in **lock-task (kiosk) mode**, so the customer cannot swipe it away,
 * open recents, or reach settings. We deliberately keep an "emergency call"
 * affordance and a clear payment instruction visible — locking should never
 * trap a customer with no way to call for help or to pay.
 *
 * The "Simulate payment" button stands in for the real flow, where the backend
 * receives a mobile-money confirmation and pushes an UNLOCK command.
 */
class LockScreenActivity : AppCompatActivity() {

    private lateinit var binding: ActivityLockBinding
    private lateinit var controller: DeviceLockController
    private lateinit var agent: AgentManager
    private val leaving = AtomicBoolean(false)
    private var remainingAmount: Double? = null
    private var remainingCurrency: String = "TZS"
    private val money = NumberFormat.getNumberInstance(Locale.US)

    private val poll = Handler(Looper.getMainLooper())
    private val networkWindowHandler = Handler(Looper.getMainLooper())
    private var networkWindowOpen = false
    private val pollRunnable = object : Runnable {
        override fun run() {
            if (agent.isEnrolled()) checkForRemoteUnlock()
            poll.postDelayed(this, POLL_INTERVAL_MS)
        }
    }
    private val closeNetworkWindowRunnable = Runnable {
        if (controller.isLocked()) {
            networkWindowOpen = false
            controller.bringLockScreenToFront()
        }
    }

    // Dismiss the lock screen as soon as *anything* unlocks the device — the
    // foreground poll here, or a background [CheckinWorker] running the UNLOCK.
    private val unlockReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            dismiss()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityLockBinding.inflate(layoutInflater)
        setContentView(binding.root)
        controller = DeviceLockController(this)
        agent = AgentManager(this)
        registerUnlockReceiver()

        // Unlock (or a HOME relaunch after unlock) must leave kiosk even if
        // this activity was paused — Aquos lock-task often calls onPause.
        if (intent.getBooleanExtra(DeviceLockController.EXTRA_DISMISS, false) ||
            !controller.isLocked()
        ) {
            dismiss()
            return
        }

        // Tell the watchdog the lock screen really appeared.
        controller.markLockScreenShown()

        // Enter kiosk mode so this screen owns the device.
        runCatching { startLockTask() }
            .onFailure { android.util.Log.w("DeviceLock", "startLockTask failed", it) }
        // Start polling here, not only in onResume — lock-task on Aquos can
        // pause the activity and would otherwise never pull UNLOCK.
        poll.postDelayed(pollRunnable, POLL_INTERVAL_MS)

        // Show the helpline as text as well as a button: if the dialer is
        // unavailable for any reason, the customer can still read the number and
        // call from another phone.
        binding.txtSupportNumber.text =
            getString(R.string.lock_support_number, BuildConfig.SUPPORT_PHONE)

        // Emergency services. Deliberately NOT the company helpline — someone in
        // real trouble must reach 112, not our call centre.
        binding.btnEmergency.setOnClickListener { dial(EMERGENCY_NUMBER) }

        // Company helpline for payment and account questions.
        binding.btnSupport.setOnClickListener { dial(BuildConfig.SUPPORT_PHONE) }

        // Wi‑Fi / mobile data — kiosk blocks the status bar, so this is how a
        // locked customer gets back online to pay or confirm a payment.
        binding.btnNetwork.setOnClickListener { openNetworkSettings() }

        binding.btnPayRemaining.visibility = View.GONE
        binding.btnPayOtherRemaining.visibility = View.GONE
        binding.btnPayNow.setOnClickListener { startPayNow(amount = null, requireOtherNumber = false) }
        binding.btnPayRemaining.setOnClickListener { confirmPayRemaining(requireOtherNumber = false) }
        binding.btnPayOtherNext.setOnClickListener { startPayNow(amount = null, requireOtherNumber = true) }
        binding.btnPayOtherRemaining.setOnClickListener { confirmPayRemaining(requireOtherNumber = true) }
        binding.btnPayOtherNumber.setOnClickListener { showPayOtherPanel(true) }
        binding.btnPayOtherCancel.setOnClickListener { showPayOtherPanel(false) }

        // "I've paid" only asks the backend to re-check; it can NEVER unlock the
        // device locally. The device unlocks only when the backend confirms
        // payment and sends an UNLOCK command (delivered via FCM / check-in).
        binding.btnCheckPayment.setOnClickListener {
            AgentSync.requestImmediateSync(applicationContext)
            Toast.makeText(this, R.string.lock_check_payment_toast, Toast.LENGTH_SHORT)
                .show()
        }

        // Phones locked on an older build need Settings re-whitelisted once.
        controller.ensureLockTaskPackages()
        loadPayoffState()
    }

    private fun openNetworkSettings() {
        controller.ensureLockTaskPackages()
        for (intent in controller.networkSettingsIntents()) {
            val opened = runCatching {
                startActivity(intent)
                true
            }.getOrDefault(false)
            if (opened) {
                openTemporaryNetworkWindow()
                return
            }
        }
        // Last resort for odd OEMs: temporarily allow the Settings package so
        // the customer can still reach Wi-Fi. On modern Android this path
        // should not be needed because the Internet panel is whitelisted.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            controller.ensureLockTaskPackages()
            val opened = runCatching {
                startActivity(Intent(android.provider.Settings.ACTION_WIFI_SETTINGS))
                true
            }.getOrDefault(false)
            if (opened) {
                openTemporaryNetworkWindow()
                return
            }
        }
        Toast.makeText(this, R.string.lock_network_failed, Toast.LENGTH_LONG).show()
    }

    private fun openTemporaryNetworkWindow() {
        networkWindowOpen = true
        networkWindowHandler.removeCallbacks(closeNetworkWindowRunnable)
        networkWindowHandler.postDelayed(closeNetworkWindowRunnable, NETWORK_WINDOW_MS)
    }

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

    private fun loadPayoffState() {
        agent.fetchCustomerSummary { result ->
            result.onSuccess { outcome ->
                val loan = outcome.summary.loan
                if (loan == null || loan.remainingAmount <= 0.0) {
                    remainingAmount = null
                    binding.btnPayRemaining.visibility = View.GONE
                    binding.btnPayOtherRemaining.visibility = View.GONE
                    return@onSuccess
                }
                remainingAmount = loan.remainingAmount
                remainingCurrency = loan.currency
                val nextDue = outcome.summary.nextPayment?.let {
                    (it.amount - it.amountPaid).coerceAtLeast(0.0)
                } ?: 0.0
                val showRemaining = loan.remainingAmount > nextDue + 0.5
                val v = if (showRemaining) View.VISIBLE else View.GONE
                binding.btnPayRemaining.visibility = v
                binding.btnPayOtherRemaining.visibility = v
            }
        }
    }

    private fun confirmPayRemaining(requireOtherNumber: Boolean) {
        val amount = remainingAmount
        if (amount == null || amount <= 0.0) {
            Toast.makeText(this, R.string.pay_nothing_due, Toast.LENGTH_SHORT).show()
            return
        }
        val pretty = listOf(remainingCurrency, money.format(amount))
            .filter { it.isNotBlank() }
            .joinToString(" ")
        AlertDialog.Builder(this)
            .setTitle(R.string.pay_remaining_confirm_title)
            .setMessage(getString(R.string.pay_remaining_confirm_msg, pretty))
            .setPositiveButton(getString(R.string.pay_remaining_confirm_ok, pretty)) { _, _ ->
                startPayNow(amount, requireOtherNumber)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun startPayNow(amount: Double?, requireOtherNumber: Boolean) {
        val phone = if (requireOtherNumber) {
            val typed = binding.editPayPhone.text.toString().filter { it.isDigit() }
            if (!isValidTzMobile(typed)) {
                binding.editPayPhone.error = getString(R.string.lock_pay_other_invalid)
                return
            }
            typed
        } else {
            null
        }
        Toast.makeText(this, R.string.pay_now_starting, Toast.LENGTH_SHORT).show()
        agent.payNow(amount = amount, phoneNumber = phone) { result ->
            result
                .onSuccess {
                    Toast.makeText(this, R.string.pay_now_started, Toast.LENGTH_LONG).show()
                    AgentSync.requestImmediateSync(applicationContext)
                    showPayOtherPanel(false)
                    loadPayoffState()
                }
                .onFailure {
                    Toast.makeText(
                        this,
                        "${getString(R.string.pay_now_failed)}: ${it.message}",
                        Toast.LENGTH_LONG,
                    ).show()
                }
        }
    }

    private fun isValidTzMobile(d: String): Boolean = Msisdn.isValidTz(d)

    /**
     * Open the dialer with [number] pre-filled. We use ACTION_DIAL rather than
     * ACTION_CALL so no call is placed without the customer confirming, and so
     * the app needs no CALL_PHONE permission. The dialer package is whitelisted
     * for lock-task in [DeviceLockController.lock], which is what lets this work
     * while the kiosk is active.
     */
    private fun dial(number: String) {
        val intent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:$number"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { startActivity(intent) }.onFailure {
            Toast.makeText(
                this,
                getString(R.string.lock_call_failed, number),
                Toast.LENGTH_LONG,
            ).show()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(DeviceLockController.EXTRA_DISMISS, false) ||
            !controller.isLocked()
        ) {
            dismiss()
        }
    }

    override fun onResume() {
        super.onResume()
        if (!controller.isLocked()) {
            dismiss()
            return
        }
        networkWindowOpen = false
        networkWindowHandler.removeCallbacks(closeNetworkWindowRunnable)
        controller.markLockScreenShown()
        controller.ensureLockTaskPackages()
        // Coming back from Wi‑Fi settings: push a check-in so Unlock / "Lock
        // pending" can settle as soon as data is up.
        AgentSync.requestImmediateSync(applicationContext)
        poll.removeCallbacks(pollRunnable)
        poll.postDelayed(pollRunnable, POLL_INTERVAL_MS)
    }

    override fun onPause() {
        super.onPause()
        if (!leaving.get() && controller.isLocked() && !networkWindowOpen) {
            controller.bringLockScreenToFront()
        }
    }

    override fun onDestroy() {
        poll.removeCallbacks(pollRunnable)
        networkWindowHandler.removeCallbacks(closeNetworkWindowRunnable)
        runCatching { unregisterReceiver(unlockReceiver) }
        super.onDestroy()
    }

    private fun registerUnlockReceiver() {
        val filter = IntentFilter(DeviceLockController.ACTION_UNLOCKED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(unlockReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(unlockReceiver, filter)
        }
    }

    /**
     * While locked, keep checking in so a remote UNLOCK (e.g. staff clears the
     * arrears from the dashboard) releases the device without customer action.
     * The check-in runs [DeviceLockController.unlock] (which clears the lock
     * state); we then dismiss ourselves.
     */
    private fun checkForRemoteUnlock() {
        agent.checkinNow(currentlyLocked = true) {
            if (!controller.isLocked()) dismiss()
        }
    }

    // Block the back button while locked. Once the phone is unlocked, back leaves.
    @Deprecated("Intentionally swallow back while locked")
    override fun onBackPressed() {
        if (!controller.isLocked()) dismiss()
    }

    /**
     * Leave the lock screen and hand control back to the real launcher. Because
     * the lock screen can be the HOME activity, a bare finish() would race the
     * system re-resolving HOME; instead we leave kiosk mode and explicitly launch
     * HOME (the lock alias is already disabled by unlock, so this is the launcher)
     * before finishing.
     *
     * Runs at most once. If HOME still resolves to this app — which happens when
     * the preferred-home hand-off from a lock did not stick — launching it again
     * restarts this screen forever and Android reports the app as not responding.
     * Open the account screen instead.
     */
    private fun dismiss() {
        if (!leaving.compareAndSet(false, true)) return
        poll.removeCallbacks(pollRunnable)
        runCatching { stopLockTask() }
        runCatching { controller.clearLockTaskSession() }
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val resolved = runCatching {
            packageManager.resolveActivity(home, PackageManager.MATCH_DEFAULT_ONLY)
        }.getOrNull()
        val homeIsUs = resolved?.activityInfo?.packageName == packageName
        if (homeIsUs) {
            startActivity(
                Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            )
        } else {
            runCatching {
                startActivity(home.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        }
        finish()
    }

    companion object {
        private const val POLL_INTERVAL_MS = 5_000L
        private const val NETWORK_WINDOW_MS = 15_000L

        /** Tanzania / GSM standard emergency number. */
        private const val EMERGENCY_NUMBER = "112"
    }
}
