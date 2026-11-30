package de.gumerbaev.actual.data

import android.content.Context
import de.gumerbaev.actual.R
import android.content.SharedPreferences
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import de.gumerbaev.actual.model.ParsingRule
import de.gumerbaev.actual.model.TransactionRecord
import androidx.core.content.edit
import de.gumerbaev.actual.model.ActualTransaction
import de.gumerbaev.actual.model.AppSettingsBackup

class AppPreferences(private val context: Context) {

    private val prefs: SharedPreferences = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val gson = Gson()

    companion object {
        private const val PREFS_NAME = "actual_app_prefs"
        private const val KEY_SERVER_URL = "server_url"
        private const val KEY_API_TOKEN = "api_token"
        private const val KEY_ATTACH_LOCATION = "attach_location"
        private const val KEY_AUTO_POPUP = "auto_popup"
        private const val KEY_AUTO_SEND = "auto_send"
        private const val KEY_CUSTOM_HEADERS = "custom_headers"
        private const val KEY_DISMISS_ORIGINAL_NOTIFICATION = "dismiss_original_notification"
        private const val KEY_PARSING_RULES = "parsing_rules"
        private const val KEY_TRANSACTION_HISTORY = "transaction_history"
        private const val KEY_LAST_BACKUP_TIMESTAMP = "last_backup_timestamp"
        private const val KEY_LAST_UPDATE_CHECK_TIMESTAMP = "last_update_check_timestamp"
        private const val KEY_AUTO_CHECK_UPDATES = "auto_check_updates"
        private const val KEY_LOCAL_NETWORK_PERMISSION_PROMPTED = "local_network_permission_prompted"
        const val MAX_HISTORY_SIZE = 100
    }

    var serverUrl: String
        get() = prefs.getString(KEY_SERVER_URL, "") ?: ""
        set(value) = prefs.edit { putString(KEY_SERVER_URL, value.trim()) }

    var apiToken: String
        get() = prefs.getString(KEY_API_TOKEN, "") ?: ""
        set(value) = prefs.edit { putString(KEY_API_TOKEN, value.trim()) }

    /** Custom HTTP headers, one "Name: Value" per line. */
    var customHeaders: String
        get() = prefs.getString(KEY_CUSTOM_HEADERS, "") ?: ""
        set(value) = prefs.edit { putString(KEY_CUSTOM_HEADERS, value.trim()) }

    var attachLocation: Boolean
        get() = prefs.getBoolean(KEY_ATTACH_LOCATION, false)
        set(value) = prefs.edit { putBoolean(KEY_ATTACH_LOCATION, value) }

    var autoPopup: Boolean
        get() = prefs.getBoolean(KEY_AUTO_POPUP, false)
        set(value) = prefs.edit { putBoolean(KEY_AUTO_POPUP, value) }

    var autoSend: Boolean
        get() = prefs.getBoolean(KEY_AUTO_SEND, false)
        set(value) = prefs.edit { putBoolean(KEY_AUTO_SEND, value) }

    var dismissOriginalNotification: Boolean
        get() = prefs.getBoolean(KEY_DISMISS_ORIGINAL_NOTIFICATION, false)
        set(value) = prefs.edit { putBoolean(KEY_DISMISS_ORIGINAL_NOTIFICATION, value) }

    var autoCheckUpdates: Boolean
        get() = prefs.getBoolean(KEY_AUTO_CHECK_UPDATES, true)
        set(value) = prefs.edit { putBoolean(KEY_AUTO_CHECK_UPDATES, value) }

    var localNetworkPermissionPrompted: Boolean
        get() = prefs.getBoolean(KEY_LOCAL_NETWORK_PERMISSION_PROMPTED, false)
        set(value) = prefs.edit { putBoolean(KEY_LOCAL_NETWORK_PERMISSION_PROMPTED, value) }

    private fun localizedDefaultRules(): List<ParsingRule> = ParsingRule.createDefaultRules(
        paymentRuleName = context.getString(R.string.default_rule_payment),
        depositRuleName = context.getString(R.string.default_rule_deposit)
    )

    fun getRules(): List<ParsingRule> {
        val json = prefs.getString(KEY_PARSING_RULES, null)
        if (json.isNullOrBlank()) {
            val defaults = localizedDefaultRules()
            saveRules(defaults)
            return defaults
        }
        return try {
            val type = object : TypeToken<List<ParsingRule>>() {}.type
            gson.fromJson(json, type) ?: localizedDefaultRules()
        } catch (_: Exception) {
            localizedDefaultRules()
        }
    }

    fun saveRules(rules: List<ParsingRule>) {
        val json = gson.toJson(rules)
        prefs.edit { putString(KEY_PARSING_RULES, json) }
    }

    fun addRule(rule: ParsingRule) {
        val rules = getRules().toMutableList()
        rules.add(0, rule)
        saveRules(rules)
    }

    fun updateRule(rule: ParsingRule) {
        val rules = getRules().toMutableList()
        val index = rules.indexOfFirst { it.id == rule.id }
        if (index != -1) {
            rules[index] = rule
            saveRules(rules)
        }
    }

    fun deleteRule(ruleId: String) {
        val rules = getRules().toMutableList()
        rules.removeAll { it.id == ruleId }
        saveRules(rules)
    }

    fun getHistory(): List<TransactionRecord> {
        val json = prefs.getString(KEY_TRANSACTION_HISTORY, null) ?: return emptyList()
        return try {
            val type = object : TypeToken<List<TransactionRecord>>() {}.type
            gson.fromJson(json, type) ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun addHistoryRecord(record: TransactionRecord) {
        val history = getHistory().toMutableList()
        history.add(0, record)
        if (history.size > MAX_HISTORY_SIZE) {
            history.subList(MAX_HISTORY_SIZE, history.size).clear()
        }
        val json = gson.toJson(history)
        prefs.edit { putString(KEY_TRANSACTION_HISTORY, json) }
    }

    fun updateHistoryRecord(recordId: String, status: String, transaction: ActualTransaction? = null) {
        val history = getHistory().toMutableList()
        val index = history.indexOfFirst { it.id == recordId }
        if (index != -1) {
            val existing = history[index]
            existing.status = status
            if (transaction != null) {
                existing.transaction = transaction
            }
            val json = gson.toJson(history)
            prefs.edit { putString(KEY_TRANSACTION_HISTORY, json) }
        }
    }

    fun clearHistory() {
        prefs.edit { remove(KEY_TRANSACTION_HISTORY) }
    }

    var lastBackupTimestamp: Long
        get() = prefs.getLong(KEY_LAST_BACKUP_TIMESTAMP, 0L)
        set(value) = prefs.edit { putLong(KEY_LAST_BACKUP_TIMESTAMP, value) }

    var lastUpdateCheckTimestamp: Long
        get() = prefs.getLong(KEY_LAST_UPDATE_CHECK_TIMESTAMP, 0L)
        set(value) = prefs.edit { putLong(KEY_LAST_UPDATE_CHECK_TIMESTAMP, value) }

    fun restoreSettings(backup: AppSettingsBackup) {
        serverUrl = backup.serverUrl
        apiToken = backup.apiToken
        customHeaders = backup.customHeaders
        attachLocation = backup.attachLocation
        autoPopup = backup.autoPopup
        autoSend = backup.autoSend
        dismissOriginalNotification = backup.dismissOriginalNotification
        autoCheckUpdates = backup.autoCheckUpdates
        saveRules(backup.parsingRules)
    }

    fun restoreTransactions(records: List<TransactionRecord>, merge: Boolean) {
        val finalRecords = if (merge) {
            val existing = getHistory()
            val existingIds = existing.map { it.id }.toSet()
            val newUnique = records.filter { it.id !in existingIds }
            val combined = (existing + newUnique).sortedByDescending { it.timestamp }
            if (combined.size > MAX_HISTORY_SIZE) combined.take(MAX_HISTORY_SIZE) else combined
        } else {
            val sorted = records.sortedByDescending { it.timestamp }
            if (sorted.size > MAX_HISTORY_SIZE) sorted.take(MAX_HISTORY_SIZE) else sorted
        }
        val json = gson.toJson(finalRecords)
        prefs.edit { putString(KEY_TRANSACTION_HISTORY, json) }
    }
}
