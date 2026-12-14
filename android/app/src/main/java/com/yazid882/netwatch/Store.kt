package com.yazid882.netwatch

import android.content.ContentValues
import android.content.Context
import android.content.SharedPreferences
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONObject

/** User settings, mirrored 1:1 with the web UI settings object. */
data class NetWatchSettings(
    var intervalSec: Int = 30,
    var alertDisconnect: Boolean = true,
    var alertRecovery: Boolean = true,
    var alertLong: Boolean = false,
    var longThresholdMin: Int = 10,
    var dailySummary: Boolean = false,
    var weeklySummary: Boolean = false,
    var language: String = "en",
    var premium: Boolean = false
) {
    fun toJson(): JSONObject = JSONObject()
        .put("intervalSec", intervalSec)
        .put("alertDisconnect", alertDisconnect)
        .put("alertRecovery", alertRecovery)
        .put("alertLong", alertLong)
        .put("longThresholdMin", longThresholdMin)
        .put("dailySummary", dailySummary)
        .put("weeklySummary", weeklySummary)
        .put("language", language)
        .put("premium", premium)

    /** Merge a (possibly partial) settings object from the web UI. */
    fun mergeFrom(json: JSONObject) {
        if (json.has("intervalSec")) {
            intervalSec = json.optInt("intervalSec", intervalSec).coerceIn(15, 3600)
        }
        if (json.has("alertDisconnect")) alertDisconnect = json.optBoolean("alertDisconnect", alertDisconnect)
        if (json.has("alertRecovery")) alertRecovery = json.optBoolean("alertRecovery", alertRecovery)
        if (json.has("alertLong")) alertLong = json.optBoolean("alertLong", alertLong)
        if (json.has("longThresholdMin")) {
            longThresholdMin = json.optInt("longThresholdMin", longThresholdMin).coerceIn(1, 24 * 60)
        }
        if (json.has("dailySummary")) dailySummary = json.optBoolean("dailySummary", dailySummary)
        if (json.has("weeklySummary")) weeklySummary = json.optBoolean("weeklySummary", weeklySummary)
        if (json.has("language")) {
            val lang = json.optString("language", language)
            if (lang in SUPPORTED_LANGS) language = lang
        }
        if (json.has("premium")) premium = json.optBoolean("premium", premium)
    }

    fun saveTo(prefs: SharedPreferences) {
        prefs.edit()
            .putInt("intervalSec", intervalSec)
            .putBoolean("alertDisconnect", alertDisconnect)
            .putBoolean("alertRecovery", alertRecovery)
            .putBoolean("alertLong", alertLong)
            .putInt("longThresholdMin", longThresholdMin)
            .putBoolean("dailySummary", dailySummary)
            .putBoolean("weeklySummary", weeklySummary)
            .putString("language", language)
            .putBoolean("premium", premium)
            .apply()
    }

    companion object {
        val SUPPORTED_LANGS = setOf("en", "fr", "ar", "ary")

        fun loadFrom(prefs: SharedPreferences): NetWatchSettings = NetWatchSettings(
            intervalSec = prefs.getInt("intervalSec", 30),
            alertDisconnect = prefs.getBoolean("alertDisconnect", true),
            alertRecovery = prefs.getBoolean("alertRecovery", true),
            alertLong = prefs.getBoolean("alertLong", false),
            longThresholdMin = prefs.getInt("longThresholdMin", 10),
            dailySummary = prefs.getBoolean("dailySummary", false),
            weeklySummary = prefs.getBoolean("weeklySummary", false),
            language = prefs.getString("language", "en") ?: "en",
            premium = prefs.getBoolean("premium", false)
        )
    }
}

data class Outage(
    val id: Long,
    val startMs: Long,
    val endMs: Long?,
    val transport: String
) {
    val ongoing: Boolean get() = endMs == null

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("startMs", startMs)
        .put("endMs", endMs ?: JSONObject.NULL)
        .put("ongoing", ongoing)
        .put("transport", transport)
}

data class SpeedTestRecord(
    val id: Long,
    val atMs: Long,
    val downloadMbps: Double,
    val uploadMbps: Double,
    val pingMs: Double,
    val jitterMs: Double
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("atMs", atMs)
        .put("downloadMbps", downloadMbps)
        .put("uploadMbps", uploadMbps)
        .put("pingMs", pingMs)
        .put("jitterMs", jitterMs)
}

data class ProviderInfo(
    val name: String,
    val subscribedMbps: Double,
    val priceMonthly: Double?,
    val currency: String,
    val type: String
) {
    fun toJson(): JSONObject = JSONObject()
        .put("name", name)
        .put("subscribedMbps", subscribedMbps)
        .put("priceMonthly", priceMonthly ?: JSONObject.NULL)
        .put("currency", currency)
        .put("type", type)

    companion object {
        fun fromJson(json: JSONObject): ProviderInfo? {
            val name = json.optString("name", "").trim()
            val speed = json.optDouble("subscribedMbps", 0.0)
            if (name.isEmpty() || speed.isNaN() || speed <= 0) return null
            val price = if (json.has("priceMonthly") && !json.isNull("priceMonthly")) {
                json.optDouble("priceMonthly").takeIf { !it.isNaN() }
            } else null
            return ProviderInfo(
                name = name,
                subscribedMbps = speed,
                priceMonthly = price,
                currency = json.optString("currency", "MAD").ifBlank { "MAD" },
                type = json.optString("type", "fiber").ifBlank { "fiber" }
            )
        }
    }
}

/**
 * Local persistence (SQLiteOpenHelper, no AndroidX Room): outages,
 * speed_tests, provider (single row), meta (monitoringSince, lastCheck,
 * summary bookkeeping). All data stays on the device.
 */
class NetWatchDb(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE outages (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                "start_ms INTEGER NOT NULL, " +
                "end_ms INTEGER, " +
                "transport TEXT NOT NULL DEFAULT 'unknown')"
        )
        db.execSQL(
            "CREATE TABLE speed_tests (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                "at_ms INTEGER NOT NULL, " +
                "download_mbps REAL NOT NULL, " +
                "upload_mbps REAL NOT NULL, " +
                "ping_ms REAL NOT NULL, " +
                "jitter_ms REAL NOT NULL)"
        )
        db.execSQL(
            "CREATE TABLE provider (" +
                "id INTEGER PRIMARY KEY CHECK (id = 1), " +
                "name TEXT NOT NULL, " +
                "subscribed_mbps REAL NOT NULL, " +
                "price_monthly REAL, " +
                "currency TEXT NOT NULL DEFAULT 'MAD', " +
                "type TEXT NOT NULL DEFAULT 'fiber')"
        )
        db.execSQL(
            "CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT NOT NULL)"
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // v1: nothing to migrate yet.
    }

    // ---- outages ----------------------------------------------------------

    @Synchronized
    fun insertOutage(startMs: Long, transport: String): Long {
        val values = ContentValues().apply {
            put("start_ms", startMs)
            putNull("end_ms")
            put("transport", transport)
        }
        return writableDatabase.insert("outages", null, values)
    }

    @Synchronized
    fun closeOutage(id: Long, endMs: Long) {
        val values = ContentValues().apply { put("end_ms", endMs) }
        writableDatabase.update("outages", values, "id = ? AND end_ms IS NULL",
            arrayOf(id.toString()))
    }

    @Synchronized
    fun openOutage(): Outage? {
        readableDatabase.query(
            "outages", arrayOf("id", "start_ms", "end_ms", "transport"),
            "end_ms IS NULL", null, null, null, "start_ms DESC", "1"
        ).use { c ->
            return if (c.moveToFirst()) rowToOutage(c) else null
        }
    }

    /** Outages overlapping [fromMs, toMs], newest first. */
    @Synchronized
    fun outagesInRange(fromMs: Long, toMs: Long): List<Outage> {
        val result = mutableListOf<Outage>()
        readableDatabase.query(
            "outages", arrayOf("id", "start_ms", "end_ms", "transport"),
            "start_ms <= ? AND (end_ms IS NULL OR end_ms >= ?)",
            arrayOf(toMs.toString(), fromMs.toString()),
            null, null, "start_ms DESC"
        ).use { c ->
            while (c.moveToNext()) result.add(rowToOutage(c))
        }
        return result
    }

    @Synchronized
    fun allOutages(): List<Outage> {
        val result = mutableListOf<Outage>()
        readableDatabase.query(
            "outages", arrayOf("id", "start_ms", "end_ms", "transport"),
            null, null, null, null, "start_ms DESC"
        ).use { c ->
            while (c.moveToNext()) result.add(rowToOutage(c))
        }
        return result
    }

    private fun rowToOutage(c: android.database.Cursor): Outage = Outage(
        id = c.getLong(0),
        startMs = c.getLong(1),
        endMs = if (c.isNull(2)) null else c.getLong(2),
        transport = c.getString(3) ?: "unknown"
    )

    @Synchronized
    fun deleteOutage(id: Long) {
        writableDatabase.delete("outages", "id = ?", arrayOf(id.toString()))
    }

    @Synchronized
    fun clearOutages() {
        writableDatabase.delete("outages", null, null)
    }

    // ---- speed tests ------------------------------------------------------

    @Synchronized
    fun insertSpeedTest(atMs: Long, download: Double, upload: Double,
                        ping: Double, jitter: Double): Long {
        val values = ContentValues().apply {
            put("at_ms", atMs)
            put("download_mbps", download)
            put("upload_mbps", upload)
            put("ping_ms", ping)
            put("jitter_ms", jitter)
        }
        return writableDatabase.insert("speed_tests", null, values)
    }

    @Synchronized
    fun speedTests(limit: Int = 500): List<SpeedTestRecord> {
        val result = mutableListOf<SpeedTestRecord>()
        readableDatabase.query(
            "speed_tests",
            arrayOf("id", "at_ms", "download_mbps", "upload_mbps", "ping_ms", "jitter_ms"),
            null, null, null, null, "at_ms DESC", limit.toString()
        ).use { c ->
            while (c.moveToNext()) {
                result.add(
                    SpeedTestRecord(
                        id = c.getLong(0), atMs = c.getLong(1),
                        downloadMbps = c.getDouble(2), uploadMbps = c.getDouble(3),
                        pingMs = c.getDouble(4), jitterMs = c.getDouble(5)
                    )
                )
            }
        }
        return result
    }

    @Synchronized
    fun deleteSpeedTest(id: Long) {
        writableDatabase.delete("speed_tests", "id = ?", arrayOf(id.toString()))
    }

    @Synchronized
    fun clearSpeedTests() {
        writableDatabase.delete("speed_tests", null, null)
    }

    // ---- provider ---------------------------------------------------------

    @Synchronized
    fun provider(): ProviderInfo? {
        readableDatabase.query(
            "provider",
            arrayOf("name", "subscribed_mbps", "price_monthly", "currency", "type"),
            "id = 1", null, null, null, null, "1"
        ).use { c ->
            if (!c.moveToFirst()) return null
            return ProviderInfo(
                name = c.getString(0) ?: "",
                subscribedMbps = c.getDouble(1),
                priceMonthly = if (c.isNull(2)) null else c.getDouble(2),
                currency = c.getString(3) ?: "MAD",
                type = c.getString(4) ?: "fiber"
            )
        }
    }

    @Synchronized
    fun saveProvider(provider: ProviderInfo) {
        val values = ContentValues().apply {
            put("id", 1)
            put("name", provider.name)
            put("subscribed_mbps", provider.subscribedMbps)
            if (provider.priceMonthly != null) put("price_monthly", provider.priceMonthly)
            else putNull("price_monthly")
            put("currency", provider.currency)
            put("type", provider.type)
        }
        writableDatabase.insertWithOnConflict(
            "provider", null, values, SQLiteDatabase.CONFLICT_REPLACE
        )
    }

    @Synchronized
    fun deleteProvider() {
        writableDatabase.delete("provider", "id = 1", null)
    }

    // ---- meta -------------------------------------------------------------

    @Synchronized
    fun metaLong(key: String): Long? {
        readableDatabase.query(
            "meta", arrayOf("value"), "key = ?", arrayOf(key),
            null, null, null, "1"
        ).use { c ->
            if (!c.moveToFirst()) return null
            return c.getString(0)?.toLongOrNull()
        }
    }

    @Synchronized
    fun setMetaLong(key: String, value: Long) {
        val values = ContentValues().apply {
            put("key", key)
            put("value", value.toString())
        }
        writableDatabase.insertWithOnConflict(
            "meta", null, values, SQLiteDatabase.CONFLICT_REPLACE
        )
    }

    companion object {
        private const val DB_NAME = "netwatch.db"
        private const val DB_VERSION = 1
        const val META_MONITORING_SINCE = "monitoringSince"
        const val META_LAST_CHECK = "lastCheckAt"
        const val META_LAST_DAILY_SUMMARY = "lastDailySummaryAt"
        const val META_LAST_WEEKLY_SUMMARY = "lastWeeklySummaryAt"
    }
}
