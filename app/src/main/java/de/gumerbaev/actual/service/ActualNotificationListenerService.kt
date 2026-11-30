package de.gumerbaev.actual.service

import de.gumerbaev.actual.R

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import androidx.core.app.NotificationCompat
import de.gumerbaev.actual.data.AppPreferences
import de.gumerbaev.actual.model.ActualTransaction
import de.gumerbaev.actual.model.TransactionRecord
import de.gumerbaev.actual.network.ActualApiClient
import de.gumerbaev.actual.parser.NotificationParser
import de.gumerbaev.actual.receiver.NotificationActionReceiver
import de.gumerbaev.actual.ui.ConfirmTransactionActivity
import de.gumerbaev.actual.util.LocalNetworkHelper
import de.gumerbaev.actual.util.LocationHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

class ActualNotificationListenerService : NotificationListenerService() {

    private val serviceScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private lateinit var prefs: AppPreferences

    companion object {
        private const val TAG = "ActualNotifService"
        const val CHANNEL_TRANSACTIONS = "actual_budget_transactions"
        const val ACTION_TRANSACTION_PARSED = "de.gumerbaev.actual.ACTION_TRANSACTION_PARSED"

        private val notificationIdGenerator = AtomicInteger(1000)

        fun isNotificationServiceEnabled(context: Context): Boolean {
            val pkgName = context.packageName
            val flat = Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners")
            return flat != null && flat.contains(pkgName)
        }
    }

    override fun onCreate() {
        super.onCreate()
        prefs = AppPreferences(this)
        createNotificationChannel()
        Log.d(TAG, "ActualNotificationListenerService created")
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        requestRebind(ComponentName(this, ActualNotificationListenerService::class.java))
        Log.d(TAG, "ActualNotificationListenerService rebind requested")
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        super.onNotificationPosted(sbn)
        if (sbn == null) return

        val pkgName = sbn.packageName ?: return

        // Ignore our own notifications
        if (pkgName == packageName) return

        val extras = sbn.notification.extras ?: return
        val title = extras.getCharSequence("android.title")?.toString() ?: ""
        val text = extras.getCharSequence("android.text")?.toString() ?: ""
        val bigText = extras.getCharSequence("android.bigText")?.toString() ?: ""
        val subText = extras.getCharSequence("android.subText")?.toString() ?: ""

        val effectiveText = when {
            bigText.isNotBlank() -> bigText
            text.isNotBlank() -> text
            else -> subText
        }

        if (title.isBlank() && effectiveText.isBlank()) return

        Log.d(TAG, "Checking notification from $pkgName: Title='$title' Text='$effectiveText'")

        val rules = prefs.getRules()
        val parseResult = NotificationParser.parse(
            packageName = pkgName,
            title = title,
            text = effectiveText,
            rules = rules
        )

        if (parseResult.success && parseResult.transaction != null) {
            Log.d(TAG, "Successfully parsed transaction: ${parseResult.transaction}")
            val sbnKey = sbn.key
            serviceScope.launch {
                handleParsedTransaction(pkgName, parseResult.transaction, sbnKey)
            }
        }
    }

    private suspend fun handleParsedTransaction(
        sourcePackage: String,
        transaction: ActualTransaction,
        sbnKey: String? = null
    ) {
        var finalTransaction = transaction

        // Attach location if enabled and permitted
        if (prefs.attachLocation && LocationHelper.hasLocationPermission(this)) {
            val location = LocationHelper.getLastLocation(this)
            if (location != null) {
                finalTransaction = finalTransaction.copy(
                    latitude = location.latitude,
                    longitude = location.longitude
                )
            }
        }

        // Save record to history
        val record = TransactionRecord(
            sourcePackage = sourcePackage,
            transaction = finalTransaction,
            status = TransactionRecord.STATUS_PARSED
        )
        prefs.addHistoryRecord(record)

        // Notify local receivers (e.g. MainActivity if active)
        val broadcastIntent = Intent(ACTION_TRANSACTION_PARSED).apply {
            putExtra(NotificationActionReceiver.EXTRA_RECORD_ID, record.id)
            setPackage(packageName)
        }
        sendBroadcast(broadcastIntent)

        val notificationId = notificationIdGenerator.incrementAndGet()

        // If autoSend is enabled, bypass review and dispatch POST request directly
        if (prefs.autoSend) {
            if (prefs.dismissOriginalNotification && sbnKey != null) {
                try {
                    cancelNotification(sbnKey)
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to cancel notification $sbnKey: ${e.message}")
                }
            }
            sendTransactionDirectly(record, finalTransaction, notificationId, showStatus = prefs.dismissOriginalNotification)
            return
        }

        // 1. Show interactive confirmation notification
        showConfirmationNotification(record, finalTransaction, notificationId)

        // 2. If overlay permission is granted and autoPopup is enabled, launch popup dialog directly!
        if (prefs.autoPopup && Settings.canDrawOverlays(this)) {
            try {
                val dialogIntent = Intent(this, ConfirmTransactionActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                    putExtra(ConfirmTransactionActivity.EXTRA_TRANSACTION, finalTransaction)
                    putExtra(ConfirmTransactionActivity.EXTRA_RECORD_ID, record.id)
                    putExtra(ConfirmTransactionActivity.EXTRA_NOTIFICATION_ID, notificationId)
                }
                startActivity(dialogIntent)
            } catch (e: Exception) {
                Log.e(TAG, "Could not start overlay activity: ${e.message}")
            }
        }
    }

    private suspend fun sendTransactionDirectly(
        record: TransactionRecord,
        transaction: ActualTransaction,
        notificationId: Int,
        showStatus: Boolean
    ) {
        val serverUrl = prefs.serverUrl
        val apiToken = prefs.apiToken
        val customHeaders = prefs.customHeaders
        val rawResult = ActualApiClient.sendTransaction(serverUrl, apiToken, transaction, customHeaders)
        val result = LocalNetworkHelper.enrichErrorIfLocalNetworkBlocked(this, serverUrl, rawResult)
        val notificationManager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager

        if (result.success) {
            prefs.updateHistoryRecord(record.id, TransactionRecord.STATUS_SENT)
            if (showStatus) {
                val isDeposit = transaction.type == ActualTransaction.TYPE_DEPOSIT
                val amountFormatted = "%.2f".format(Locale.US, transaction.amount?.let { abs(it) } ?: 0.0)
                val amountDisplay = if (isDeposit) "+$amountFormatted" else "-$amountFormatted"

                val sentNotification = NotificationCompat.Builder(
                    this,
                    CHANNEL_TRANSACTIONS
                )
                    .setSmallIcon(android.R.drawable.stat_sys_upload_done)
                    .setContentTitle(transaction.payee)
                    .setContentText("$amountDisplay • ${transaction.account}")
                    .setAutoCancel(true)
                    .build()

                notificationManager.notify(notificationId, sentNotification)
            }
        } else {
            prefs.updateHistoryRecord(record.id, TransactionRecord.STATUS_FAILED)
            if (showStatus) {
                val errorNotification = NotificationCompat.Builder(
                    this,
                    CHANNEL_TRANSACTIONS
                )
                    .setSmallIcon(android.R.drawable.stat_notify_error)
                    .setContentTitle(getString(R.string.notif_send_failed_title))
                    .setContentText(result.error?.asString(this) ?: getString(R.string.unknown_error))
                    .setAutoCancel(true)
                    .build()

                notificationManager.notify(notificationId, errorNotification)
            }
        }

        // Broadcast to update history in MainActivity
        val broadcastIntent = Intent(ACTION_TRANSACTION_PARSED).apply {
            putExtra(NotificationActionReceiver.EXTRA_RECORD_ID, record.id)
            setPackage(packageName)
        }
        sendBroadcast(broadcastIntent)
    }

    private fun showConfirmationNotification(
        record: TransactionRecord,
        transaction: ActualTransaction,
        notificationId: Int
    ) {
        val notificationManager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager

        // Intent to open confirmation dialog popup
        val reviewIntent = Intent(this, ConfirmTransactionActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(ConfirmTransactionActivity.EXTRA_TRANSACTION, transaction)
            putExtra(ConfirmTransactionActivity.EXTRA_RECORD_ID, record.id)
            putExtra(ConfirmTransactionActivity.EXTRA_NOTIFICATION_ID, notificationId)
        }
        val reviewPendingIntent = PendingIntent.getActivity(
            this,
            notificationId,
            reviewIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        // Intent to 1-tap confirm and send
        val sendIntent = Intent(this, NotificationActionReceiver::class.java).apply {
            action = NotificationActionReceiver.ACTION_CONFIRM_SEND
            putExtra(NotificationActionReceiver.EXTRA_RECORD_ID, record.id)
            putExtra(NotificationActionReceiver.EXTRA_TRANSACTION, transaction)
            putExtra(NotificationActionReceiver.EXTRA_NOTIFICATION_ID, notificationId)
        }
        val sendPendingIntent = PendingIntent.getBroadcast(
            this,
            notificationId + 100000,
            sendIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        // Intent to discard
        val discardIntent = Intent(this, NotificationActionReceiver::class.java).apply {
            action = NotificationActionReceiver.ACTION_DISCARD
            putExtra(NotificationActionReceiver.EXTRA_RECORD_ID, record.id)
            putExtra(NotificationActionReceiver.EXTRA_NOTIFICATION_ID, notificationId)
        }
        val discardPendingIntent = PendingIntent.getBroadcast(
            this,
            notificationId + 200000,
            discardIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val isDeposit = transaction.type == ActualTransaction.TYPE_DEPOSIT
        val amountFormatted = "%.2f".format(Locale.US, transaction.amount?.let { abs(it) } ?: 0.0)
        val amountDisplay = if (isDeposit) "+$amountFormatted" else "-$amountFormatted"

        val notification = NotificationCompat.Builder(this, CHANNEL_TRANSACTIONS)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(getString(R.string.notif_review_title, transaction.payee, amountDisplay))
            .setContentText(getString(R.string.notif_review_text, transaction.account, transaction.date ?: getString(R.string.today)))
            .setStyle(
                NotificationCompat.BigTextStyle()
                    .bigText("Payee: ${transaction.payee}\nAmount: $amountDisplay\nAccount: ${transaction.account}\nType: ${transaction.type}\nDate: ${transaction.date ?: "Today"}")
            )
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_EVENT)
            .setAutoCancel(true)
            .setContentIntent(reviewPendingIntent)
            .setFullScreenIntent(reviewPendingIntent, false)
            .addAction(android.R.drawable.ic_menu_send, getString(R.string.send_to_actual), sendPendingIntent)
            .addAction(android.R.drawable.ic_menu_edit, getString(R.string.action_review_edit), reviewPendingIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, getString(R.string.discard), discardPendingIntent)
            .build()

        notificationManager.notify(notificationId, notification)
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_TRANSACTIONS,
            getString(R.string.channel_name),
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = getString(R.string.channel_desc)
            enableVibration(true)
        }
        val notificationManager = getSystemService(NotificationManager::class.java)
        notificationManager?.createNotificationChannel(channel)
    }
}
