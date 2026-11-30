package de.gumerbaev.actual.receiver

import de.gumerbaev.actual.R

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.core.app.NotificationCompat
import de.gumerbaev.actual.data.AppPreferences
import de.gumerbaev.actual.model.ActualTransaction
import de.gumerbaev.actual.model.TransactionRecord
import de.gumerbaev.actual.network.ActualApiClient
import de.gumerbaev.actual.service.ActualNotificationListenerService
import de.gumerbaev.actual.util.LocalNetworkHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class NotificationActionReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION_CONFIRM_SEND = "de.gumerbaev.actual.ACTION_CONFIRM_SEND"
        const val ACTION_DISCARD = "de.gumerbaev.actual.ACTION_DISCARD"

        const val EXTRA_RECORD_ID = "extra_record_id"
        const val EXTRA_TRANSACTION = "extra_transaction"
        const val EXTRA_NOTIFICATION_ID = "extra_notification_id"
    }

    override fun onReceive(context: Context, intent: Intent) {
        val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val notificationId = intent.getIntExtra(EXTRA_NOTIFICATION_ID, -1)
        val recordId = intent.getStringExtra(EXTRA_RECORD_ID)
        val prefs = AppPreferences(context)

        when (intent.action) {
            ACTION_DISCARD -> {
                if (notificationId != -1) {
                    notificationManager.cancel(notificationId)
                }
                if (recordId != null) {
                    prefs.updateHistoryRecord(recordId, TransactionRecord.STATUS_DISCARDED)
                    notifyTransactionUpdated(context, recordId)
                }
                Toast.makeText(context, context.getString(R.string.transaction_discarded), Toast.LENGTH_SHORT).show()
            }

            ACTION_CONFIRM_SEND -> {
                val transaction = intent.getSerializableExtra(EXTRA_TRANSACTION, ActualTransaction::class.java) ?: return
                val pendingResult = goAsync()

                CoroutineScope(Dispatchers.IO).launch {
                    val serverUrl = prefs.serverUrl
                    val apiToken = prefs.apiToken
                    val customHeaders = prefs.customHeaders
                    val rawResult = ActualApiClient.sendTransaction(serverUrl, apiToken, transaction, customHeaders)
                    val result = LocalNetworkHelper.enrichErrorIfLocalNetworkBlocked(context, serverUrl, rawResult)

                    withContext(Dispatchers.Main) {
                        try {
                            if (result.success) {
                                if (recordId != null) {
                                    prefs.updateHistoryRecord(recordId, TransactionRecord.STATUS_SENT)
                                    notifyTransactionUpdated(context, recordId)
                                }
                                val sentNotification = NotificationCompat.Builder(
                                    context,
                                    ActualNotificationListenerService.CHANNEL_TRANSACTIONS
                                )
                                    .setSmallIcon(android.R.drawable.stat_sys_upload_done)
                                    .setContentTitle(context.getString(R.string.notif_sent_title))
                                    .setContentText(context.getString(R.string.notif_sent_text, transaction.payee, transaction.amount.toString(), transaction.account))
                                    .setAutoCancel(true)
                                    .setTimeoutAfter(4000)
                                    .build()

                                notificationManager.notify(notificationId, sentNotification)
                                Toast.makeText(context, context.getString(R.string.posted_success), Toast.LENGTH_SHORT).show()
                            } else {
                                if (recordId != null) {
                                    prefs.updateHistoryRecord(recordId, TransactionRecord.STATUS_FAILED)
                                    notifyTransactionUpdated(context, recordId)
                                }
                                val errorNotification = NotificationCompat.Builder(
                                    context,
                                    ActualNotificationListenerService.CHANNEL_TRANSACTIONS
                                )
                                    .setSmallIcon(android.R.drawable.stat_notify_error)
                                    .setContentTitle(context.getString(R.string.notif_send_failed_title))
                                    .setContentText(result.error?.asString(context) ?: context.getString(R.string.unknown_error))
                                    .setAutoCancel(true)
                                    .build()

                                notificationManager.notify(notificationId, errorNotification)
                                Toast.makeText(context, context.getString(R.string.send_failed, result.error?.asString(context).orEmpty()), Toast.LENGTH_LONG).show()
                            }
                        } finally {
                            pendingResult.finish()
                        }
                    }
                }
            }
        }
    }

    private fun notifyTransactionUpdated(context: Context, recordId: String) {
        val updateIntent = Intent(ActualNotificationListenerService.ACTION_TRANSACTION_PARSED).apply {
            putExtra(EXTRA_RECORD_ID, recordId)
            setPackage(context.packageName)
        }
        context.sendBroadcast(updateIntent)
    }
}
