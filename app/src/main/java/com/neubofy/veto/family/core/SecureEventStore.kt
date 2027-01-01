/*
 * SQLCipher 加密本地安全事件库（Zetetic sqlcipher-android 4.7.0，BSD-style 许可）。
 *
 * 承载：离线安全事件、定位历史、证据元数据、待发指令、同步任务状态。
 * 口令方案：随机 32 字节库密钥 -> KeystoreBox（Android Keystore AES-GCM）包裹后存入 DP prefs，
 *          绝不把明文口令写进 SharedPreferences / 文件 / 日志。
 *
 * 设计边界：仅本机加密落盘，不参与家庭同步协议；协议红线（Ed25519 FCMD1 信封）不受影响。
 */
package com.neubofy.veto.family.core

import android.content.Context
import android.util.Log
import com.neubofy.veto.family.crypto.CryptoBox
import net.zetetic.database.sqlcipher.SQLiteDatabase
import org.json.JSONObject
import java.io.File

object SecureEventStore {
    private const val TAG = "SecureEventStore"
    private const val DB_NAME = "family_secure_events.db"
    private const val KEY_WRAPPED_DB_KEY = "secure_db_key_wrapped_v1"
    private const val SCHEMA_VERSION = 1

    @Volatile
    private var db: SQLiteDatabase? = null

    @Synchronized
    fun get(ctx: Context): SQLiteDatabase? {
        db?.let { if (it.isOpen) return it }
        return try {
            val app = ctx.applicationContext
            System.loadLibrary("sqlcipher")
            val opened = SQLiteDatabase.openOrCreateDatabase(
                File(app.filesDir, DB_NAME),
                passphrase(app),
                null as SQLiteDatabase.CursorFactory?,
                null
            )
            migrate(opened)
            db = opened
            opened
        } catch (e: Throwable) {
            // 加密库不可用时绝不降级为明文 SQLite：只记录并返回 null，调用方跳过落库
            Log.w(TAG, "secure store unavailable: ${e.message}")
            null
        }
    }

    /** 库密钥：随机生成后由 Keystore 包裹存 DP；换机/清数据即失效，不做跨设备恢复。 */
    private fun passphrase(ctx: Context): ByteArray {
        val store = FamilyStore.get(ctx)
        val prefs = store.dpPrefs()
        val wrapped = prefs.getString(KEY_WRAPPED_DB_KEY, null)
        if (!wrapped.isNullOrBlank()) {
            return runCatching { KeystoreBox.decryptB64(wrapped) }.getOrElse { ByteArray(0) }
                .takeIf { it.size == 32 } ?: rotateKey(ctx, prefs)
        }
        return rotateKey(ctx, prefs)
    }

    private fun rotateKey(ctx: Context, prefs: android.content.SharedPreferences): ByteArray {
        val fresh = CryptoBox.unb64(CryptoBox.generateMediaKeyB64())
        prefs.edit().putString(KEY_WRAPPED_DB_KEY, KeystoreBox.encryptB64(fresh)).commit()
        return fresh
    }

    private fun migrate(d: SQLiteDatabase) {
        if (d.version >= SCHEMA_VERSION) return
        d.beginTransaction()
        try {
            d.execSQL(
                "CREATE TABLE IF NOT EXISTS events(" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT, ts INTEGER NOT NULL, kind TEXT NOT NULL, " +
                    "summary TEXT, target TEXT, actor TEXT)"
            )
            d.execSQL("CREATE INDEX IF NOT EXISTS idx_events_ts ON events(ts)")
            d.execSQL(
                "CREATE TABLE IF NOT EXISTS locations(" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT, ts INTEGER NOT NULL, lat REAL, lon REAL, " +
                    "accuracy REAL, source TEXT)"
            )
            d.execSQL("CREATE INDEX IF NOT EXISTS idx_locations_ts ON locations(ts)")
            d.execSQL(
                "CREATE TABLE IF NOT EXISTS evidence_meta(" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT, ts INTEGER NOT NULL, path TEXT, " +
                    "sha256 TEXT, size INTEGER, reason TEXT)"
            )
            d.execSQL(
                "CREATE TABLE IF NOT EXISTS sync_state(k TEXT PRIMARY KEY, v TEXT, ts INTEGER)"
            )
            d.version = SCHEMA_VERSION
            d.setTransactionSuccessful()
        } catch (e: Throwable) {
            Log.w(TAG, "migrate failed: ${e.message}")
        } finally {
            runCatching { d.endTransaction() }
        }
    }

    fun recordEvent(ctx: Context, kind: String, summary: String, target: String = "", actor: String = "") {
        val d = get(ctx) ?: return
        runCatching {
            d.execSQL(
                "INSERT INTO events(ts,kind,summary,target,actor) VALUES(?,?,?,?,?)",
                arrayOf<Any>(System.currentTimeMillis(), kind, summary.take(500), target, actor)
            )
        }
    }

    fun recordLocation(ctx: Context, lat: Double, lon: Double, accuracy: Float, source: String) {
        val d = get(ctx) ?: return
        runCatching {
            d.execSQL(
                "INSERT INTO locations(ts,lat,lon,accuracy,source) VALUES(?,?,?,?,?)",
                arrayOf<Any>(System.currentTimeMillis(), lat, lon, accuracy.toDouble(), source)
            )
        }
    }

    fun recordEvidence(ctx: Context, path: String, sha256: String, size: Long, reason: String) {
        val d = get(ctx) ?: return
        runCatching {
            d.execSQL(
                "INSERT INTO evidence_meta(ts,path,sha256,size,reason) VALUES(?,?,?,?,?)",
                arrayOf<Any>(System.currentTimeMillis(), path, sha256, size, reason)
            )
        }
    }

    fun putSyncState(ctx: Context, key: String, value: String) {
        val d = get(ctx) ?: return
        runCatching {
            d.execSQL(
                "INSERT OR REPLACE INTO sync_state(k,v,ts) VALUES(?,?,?)",
                arrayOf<Any>(key, value, System.currentTimeMillis())
            )
        }
    }

    fun getSyncState(ctx: Context, key: String): String? {
        val d = get(ctx) ?: return null
        return runCatching {
            d.rawQuery("SELECT v FROM sync_state WHERE k=?", arrayOf(key)).use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull()
    }

    fun recentEvents(ctx: Context, limit: Int = 100): List<String> {
        val d = get(ctx) ?: return emptyList()
        val out = ArrayList<String>()
        runCatching {
            d.rawQuery("SELECT ts,kind,summary,target FROM events ORDER BY ts DESC LIMIT ?", arrayOf(limit.toString())).use { c ->
                while (c.moveToNext()) {
                    out.add(
                        JSONObject()
                            .put("ts", c.getLong(0))
                            .put("kind", c.getString(1) ?: "")
                            .put("summary", c.getString(2) ?: "")
                            .put("target", c.getString(3) ?: "")
                            .toString()
                    )
                }
            }
        }
        return out
    }

    fun close() {
        synchronized(this) {
            runCatching { db?.close() }
            db = null
        }
    }
}
