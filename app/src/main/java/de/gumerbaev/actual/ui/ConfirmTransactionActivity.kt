package de.gumerbaev.actual.ui

import android.Manifest
import android.app.NotificationManager
import android.content.Intent
import android.graphics.Rect
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsAnimationCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.datepicker.MaterialDatePicker
import de.gumerbaev.actual.R
import de.gumerbaev.actual.data.AppPreferences
import de.gumerbaev.actual.databinding.ActivityConfirmTransactionBinding
import de.gumerbaev.actual.model.ActualTransaction
import de.gumerbaev.actual.model.TransactionRecord
import de.gumerbaev.actual.network.ActualApiClient
import de.gumerbaev.actual.receiver.NotificationActionReceiver
import de.gumerbaev.actual.service.ActualNotificationListenerService
import de.gumerbaev.actual.util.LocalNetworkHelper
import de.gumerbaev.actual.util.LocationHelper
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs
import kotlin.time.Duration.Companion.milliseconds

class ConfirmTransactionActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_TRANSACTION = "extra_transaction"
        const val EXTRA_RECORD_ID = "extra_record_id"
        const val EXTRA_NOTIFICATION_ID = "extra_notification_id"
    }

    private lateinit var binding: ActivityConfirmTransactionBinding
    private lateinit var prefs: AppPreferences

    private var recordId: String? = null
    private var notificationId: Int = -1

    private var currentLatitude: Double? = null
    private var currentLongitude: Double? = null
    private var pendingTransactionToSend: ActualTransaction? = null

    private val requestLocalNetworkPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        val pending = pendingTransactionToSend
        pendingTransactionToSend = null
        if (pending != null && !isFinishing && !isDestroyed) {
            lifecycleScope.launch {
                executeSendTransaction(pending)
            }
        }
    }

    private val requestLocationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        val granted = permissions.values.any { it }
        if (granted) {
            fetchLocation()
        } else {
            Toast.makeText(this, getString(R.string.location_permission_denied), Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityConfirmTransactionBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupWindowInsets()

        prefs = AppPreferences(this)

        val transaction = intent.getSerializableExtra(EXTRA_TRANSACTION, ActualTransaction::class.java)
        recordId = intent.getStringExtra(EXTRA_RECORD_ID)
        notificationId = intent.getIntExtra(EXTRA_NOTIFICATION_ID, -1)

        if (transaction == null) {
            Toast.makeText(this, getString(R.string.no_transaction_data), Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        setupViews(transaction)
        setupListeners()
    }

    private fun setupWindowInsets() {
        WindowCompat.setDecorFitsSystemWindows(window, false)

        val defaultCardPaddingBottom = binding.layoutCardContent.paddingBottom

        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            applyInsets(insets, defaultCardPaddingBottom)
            insets
        }

        ViewCompat.setWindowInsetsAnimationCallback(
            binding.root,
            object : WindowInsetsAnimationCompat.Callback(DISPATCH_MODE_STOP) {
                override fun onProgress(
                    insets: WindowInsetsCompat,
                    runningAnimations: MutableList<WindowInsetsAnimationCompat>
                ): WindowInsetsCompat {
                    applyInsets(insets, defaultCardPaddingBottom)
                    return insets
                }

                override fun onEnd(animation: WindowInsetsAnimationCompat) {
                    super.onEnd(animation)
                    currentFocus?.let { focusedView ->
                        focusedView.post {
                            val rect = Rect(0, 0, focusedView.width, focusedView.height)
                            binding.scrollView.requestChildRectangleOnScreen(focusedView, rect, false)
                        }
                    }
                }
            }
        )
    }

    private fun applyInsets(insets: WindowInsetsCompat, defaultCardPaddingBottom: Int) {
        val imeInsets = insets.getInsets(WindowInsetsCompat.Type.ime())
        val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())

        val isImeVisible = imeInsets.bottom > 0
        val bottomPadding = if (isImeVisible) imeInsets.bottom else 0

        binding.root.setPadding(
            systemBars.left,
            systemBars.top,
            systemBars.right,
            bottomPadding
        )

        val cardBottomPadding = if (isImeVisible) {
            defaultCardPaddingBottom
        } else {
            maxOf(defaultCardPaddingBottom, systemBars.bottom)
        }
        binding.layoutCardContent.setPadding(
            binding.layoutCardContent.paddingLeft,
            binding.layoutCardContent.paddingTop,
            binding.layoutCardContent.paddingRight,
            cardBottomPadding
        )
    }

    private fun setupViews(tx: ActualTransaction) {
        val cornerRadius = resources.displayMetrics.density * 24f
        binding.cardContainer.shapeAppearanceModel = binding.cardContainer.shapeAppearanceModel
            .toBuilder()
            .setTopLeftCornerSize(cornerRadius)
            .setTopRightCornerSize(cornerRadius)
            .setBottomLeftCornerSize(0f)
            .setBottomRightCornerSize(0f)
            .build()

        binding.etPayee.setText(tx.payee)
        binding.etAmount.setText(tx.amount?.let { "%.2f".format(Locale.US, abs(it)) })
        binding.etAccount.setText(tx.account)
        binding.etDate.setText(tx.date ?: ActualTransaction.todayFormatted())
        binding.etNotes.setText(tx.notes)

        if (tx.type == ActualTransaction.TYPE_DEPOSIT) {
            binding.toggleTypeGroup.check(R.id.btnTypeDeposit)
        } else {
            binding.toggleTypeGroup.check(R.id.btnTypePayment)
        }

        currentLatitude = tx.latitude
        currentLongitude = tx.longitude
        updateLocationDisplay()
    }

    private fun setupListeners() {
        binding.root.setOnClickListener {
            dismissAndFinish()
        }

        binding.scrollView.setOnClickListener {
            dismissAndFinish()
        }

        binding.cardContainer.setOnClickListener {
            // Consume clicks inside the bottom sheet card to prevent dismissal
        }

        val focusChangeListener = View.OnFocusChangeListener { v, hasFocus ->
            if (hasFocus) {
                v.post {
                    val rect = Rect(0, 0, v.width, v.height)
                    binding.scrollView.requestChildRectangleOnScreen(v, rect, false)
                }
            }
        }
        binding.etPayee.onFocusChangeListener = focusChangeListener
        binding.etAmount.onFocusChangeListener = focusChangeListener
        binding.etAccount.onFocusChangeListener = focusChangeListener
        binding.etNotes.onFocusChangeListener = focusChangeListener

        binding.btnClose.setOnClickListener {
            dismissAndFinish()
        }

        binding.btnDiscard.setOnClickListener {
            recordId?.let { id ->
                prefs.updateHistoryRecord(id, TransactionRecord.STATUS_DISCARDED)
                notifyTransactionUpdated(id)
            }
            cancelNotification()
            Toast.makeText(this, getString(R.string.transaction_discarded), Toast.LENGTH_SHORT).show()
            finish()
        }

        binding.etDate.setOnClickListener {
            showDatePicker()
        }

        binding.layoutDate.setEndIconOnClickListener {
            showDatePicker()
        }

        binding.btnLocationAction.setOnClickListener {
            if (currentLatitude != null && currentLongitude != null) {
                // Clear location
                currentLatitude = null
                currentLongitude = null
                updateLocationDisplay()
            } else {
                // Attach location
                if (LocationHelper.hasLocationPermission(this)) {
                    fetchLocation()
                } else {
                    requestLocationPermissionLauncher.launch(
                        arrayOf(
                            Manifest.permission.ACCESS_FINE_LOCATION,
                            Manifest.permission.ACCESS_COARSE_LOCATION
                        )
                    )
                }
            }
        }

        binding.btnSend.setOnClickListener {
            sendTransaction()
        }
    }

    private fun fetchLocation() {
        binding.tvLocationCoords.text = getString(R.string.fetching_gps)
        lifecycleScope.launch {
            val loc = LocationHelper.getLastLocation(this@ConfirmTransactionActivity)
            if (loc != null) {
                currentLatitude = loc.latitude
                currentLongitude = loc.longitude
            } else {
                Toast.makeText(this@ConfirmTransactionActivity, getString(R.string.location_failed), Toast.LENGTH_SHORT).show()
            }
            updateLocationDisplay()
        }
    }

    private fun updateLocationDisplay() {
        val lat = currentLatitude
        val lng = currentLongitude
        if (lat != null && lng != null) {
            binding.tvLocationCoords.text = getString(
                R.string.location_coords,
                String.format(Locale.US, "%.4f", lat),
                String.format(Locale.US, "%.4f", lng)
            )
            binding.tvLocationCoords.setOnClickListener {
                LocationHelper.openInMaps(this, lat, lng)
            }
            binding.btnLocationAction.text = getString(R.string.clear)
        } else {
            binding.tvLocationCoords.text = getString(R.string.confirm_location_none)
            binding.tvLocationCoords.setOnClickListener(null)
            binding.tvLocationCoords.isClickable = false
            binding.btnLocationAction.text = getString(R.string.confirm_attach_gps)
        }
    }

    private fun showDatePicker() {
        val utc = TimeZone.getTimeZone("UTC")
        val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = utc }
        val currentText = binding.etDate.text?.toString()?.trim()
        val initialSelection = if (!currentText.isNullOrBlank()) {
            try {
                sdf.parse(currentText)?.time ?: MaterialDatePicker.todayInUtcMilliseconds()
            } catch (_: Exception) {
                MaterialDatePicker.todayInUtcMilliseconds()
            }
        } else {
            MaterialDatePicker.todayInUtcMilliseconds()
        }

        val picker = MaterialDatePicker.Builder.datePicker()
            .setTitleText(R.string.confirm_date)
            .setSelection(initialSelection)
            .build()

        picker.addOnPositiveButtonClickListener { selection ->
            binding.etDate.setText(sdf.format(Date(selection)))
        }
        picker.show(supportFragmentManager, "transaction_date_picker")
    }

    private fun sendTransaction() {
        val account = binding.etAccount.text?.toString()?.trim() ?: ""
        if (account.isBlank()) {
            binding.layoutAccount.error = getString(R.string.account_required)
            return
        }
        binding.layoutAccount.error = null

        val amountStr = binding.etAmount.text?.toString()?.trim() ?: ""
        val parsedAmount = amountStr.toDoubleOrNull()
        if (parsedAmount == null) {
            binding.layoutAmount.error = getString(R.string.amount_required)
            return
        }
        binding.layoutAmount.error = null

        val payee = binding.etPayee.text?.toString()?.trim().let {
            if (it.isNullOrBlank()) null else it
        }

        val isDeposit = binding.toggleTypeGroup.checkedButtonId == R.id.btnTypeDeposit
        val type = if (isDeposit) ActualTransaction.TYPE_DEPOSIT else ActualTransaction.TYPE_PAYMENT

        val date = binding.etDate.text?.toString()?.trim().let {
            if (it.isNullOrBlank()) ActualTransaction.todayFormatted() else it
        }

        val notes = binding.etNotes.text?.toString()?.trim().let {
            if (it.isNullOrBlank()) null else it
        }

        val finalTx = ActualTransaction(
            account = account,
            amount = parsedAmount,
            payee = payee,
            type = type,
            date = date,
            notes = notes,
            latitude = currentLatitude,
            longitude = currentLongitude
        )

        // UI Loading state
        binding.btnSend.isEnabled = false
        binding.btnDiscard.isEnabled = false
        binding.progressSending.visibility = View.VISIBLE
        binding.tvStatusMessage.visibility = View.GONE

        lifecycleScope.launch {
            val serverUrl = prefs.serverUrl
            if (LocalNetworkHelper.isPermissionRequired() &&
                !LocalNetworkHelper.hasLocalNetworkPermission(this@ConfirmTransactionActivity) &&
                !prefs.localNetworkPermissionPrompted &&
                LocalNetworkHelper.resolvesToLocalNetwork(serverUrl)
            ) {
                if (!isFinishing && !isDestroyed) {
                    prefs.localNetworkPermissionPrompted = true
                    pendingTransactionToSend = finalTx
                    requestLocalNetworkPermissionLauncher.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
                }
                return@launch
            }
            executeSendTransaction(finalTx)
        }
    }

    private suspend fun executeSendTransaction(finalTx: ActualTransaction) {
        val serverUrl = prefs.serverUrl
        val apiToken = prefs.apiToken
        val customHeaders = prefs.customHeaders
        val rawResult = ActualApiClient.sendTransaction(serverUrl, apiToken, finalTx, customHeaders)
        val result = LocalNetworkHelper.enrichErrorIfLocalNetworkBlocked(
            this@ConfirmTransactionActivity,
            serverUrl,
            rawResult
        )

        binding.progressSending.visibility = View.GONE
        binding.btnSend.isEnabled = true
        binding.btnDiscard.isEnabled = true

        if (result.success) {
            recordId?.let { id ->
                prefs.updateHistoryRecord(id, TransactionRecord.STATUS_SENT, finalTx)
                notifyTransactionUpdated(id)
            }
            cancelNotification()

            binding.tvStatusMessage.setBackgroundResource(R.drawable.bg_status_success)
            binding.tvStatusMessage.setTextColor(getColor(R.color.secondary))
            binding.tvStatusMessage.text = getString(R.string.sent_success_status)
            binding.tvStatusMessage.visibility = View.VISIBLE

            Toast.makeText(this@ConfirmTransactionActivity, getString(R.string.posted_success), Toast.LENGTH_SHORT).show()
            delay(800.milliseconds)
            finish()
        } else {
            recordId?.let { id ->
                prefs.updateHistoryRecord(id, TransactionRecord.STATUS_FAILED)
                notifyTransactionUpdated(id)
            }
            binding.tvStatusMessage.setBackgroundResource(R.drawable.bg_status_error)
            binding.tvStatusMessage.setTextColor(getColor(R.color.danger))
            binding.tvStatusMessage.text = getString(R.string.send_failed, result.error?.asString(this@ConfirmTransactionActivity).orEmpty())
            binding.tvStatusMessage.visibility = View.VISIBLE
        }
    }

    private fun notifyTransactionUpdated(id: String) {
        val updateIntent = Intent(ActualNotificationListenerService.ACTION_TRANSACTION_PARSED).apply {
            putExtra(NotificationActionReceiver.EXTRA_RECORD_ID, id)
            setPackage(packageName)
        }
        sendBroadcast(updateIntent)
    }

    private fun cancelNotification() {
        if (notificationId != -1) {
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(notificationId)
        }
    }

    private fun dismissAndFinish() {
        finish()
    }
}
