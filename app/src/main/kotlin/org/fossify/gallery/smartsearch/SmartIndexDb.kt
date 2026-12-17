@file:Suppress("MagicNumber", "TooGenericExceptionCaught")

package org.fossify.gallery.smartsearch

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Local index of image embeddings for smart search.
 * One row per photo, keyed by MediaStore ID. Vectors are stored as fp16
 * blobs (512 dims -> 1 KB/photo, ~40 MB for 40K photos).
 * Nothing ever leaves the device.
 */
class SmartIndexDb(context: Context) : SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {

    data class Entry(
        val mediaId: Long,
        val path: String,
        val dateModified: Long,
        val size: Long,
        val dateAdded: Long,
        val vector: FloatArray
    )

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS embeddings (" +
                "media_id INTEGER PRIMARY KEY, " +
                "path TEXT NOT NULL, " +
                "date_modified INTEGER NOT NULL, " +
                "size INTEGER NOT NULL, " +
                "date_added INTEGER NOT NULL, " +
                "dim INTEGER NOT NULL, " +
                "vec BLOB NOT NULL)"
        )
        db.execSQL("CREATE TABLE IF NOT EXISTS meta (key TEXT PRIMARY KEY, value TEXT)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Index is a cache: safest upgrade is to rebuild it.
        db.execSQL("DROP TABLE IF EXISTS embeddings")
        db.execSQL("DROP TABLE IF EXISTS meta")
        onCreate(db)
    }

    fun upsertAll(entries: List<Entry>) {
        if (entries.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (e in entries) {
                val values = ContentValues().apply {
                    put("media_id", e.mediaId)
                    put("path", e.path)
                    put("date_modified", e.dateModified)
                    put("size", e.size)
                    put("date_added", e.dateAdded)
                    put("dim", e.vector.size)
                    put("vec", encodeFp16(e.vector))
                }
                db.insertWithOnConflict("embeddings", null, values, SQLiteDatabase.CONFLICT_REPLACE)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** mediaId -> (dateModified, size), for skipping already-indexed photos. */
    fun indexedSignatures(): HashMap<Long, Pair<Long, Long>> {
        val result = HashMap<Long, Pair<Long, Long>>()
        try {
            readableDatabase.query(
                "embeddings", arrayOf("media_id", "date_modified", "size"),
                null, null, null, null, null
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    result[cursor.getLong(0)] = cursor.getLong(1) to cursor.getLong(2)
                }
            }
        } catch (e: Exception) {
            // corrupted/empty index -> treat as empty, it will be rebuilt
        }
        return result
    }

    fun count(): Int {
        return try {
            readableDatabase.rawQuery("SELECT COUNT(*) FROM embeddings", null).use { cursor ->
                if (cursor.moveToFirst()) cursor.getInt(0) else 0
            }
        } catch (e: Exception) {
            0
        }
    }

    fun loadAll(): ArrayList<Entry> {
        val result = ArrayList<Entry>()
        try {
            readableDatabase.query(
                "embeddings",
                arrayOf("media_id", "path", "date_modified", "size", "date_added", "dim", "vec"),
                null, null, null, null, "date_added DESC"
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val dim = cursor.getInt(5)
                    val blob = cursor.getBlob(6) ?: continue
                    result.add(
                        Entry(
                            mediaId = cursor.getLong(0),
                            path = cursor.getString(1) ?: continue,
                            dateModified = cursor.getLong(2),
                            size = cursor.getLong(3),
                            dateAdded = cursor.getLong(4),
                            vector = decodeFp16(blob, dim)
                        )
                    )
                }
            }
        } catch (e: Exception) {
            // return whatever was loaded
        }
        return result
    }

    fun deleteIds(ids: Collection<Long>) {
        if (ids.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (id in ids) {
                db.delete("embeddings", "media_id = ?", arrayOf(id.toString()))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun clear() {
        try {
            writableDatabase.delete("embeddings", null, null)
        } catch (e: Exception) {
            // ignore
        }
    }

    companion object {
        private const val DB_NAME = "smart_search_index.db"
        private const val DB_VERSION = 1

        fun encodeFp16(vector: FloatArray): ByteArray {
            val buffer = ByteBuffer.allocate(vector.size * 2).order(ByteOrder.LITTLE_ENDIAN)
            for (value in vector) {
                buffer.putShort(floatToHalf(value))
            }
            return buffer.array()
        }

        fun decodeFp16(blob: ByteArray, dim: Int): FloatArray {
            val buffer = ByteBuffer.wrap(blob).order(ByteOrder.LITTLE_ENDIAN)
            val count = minOf(dim, blob.size / 2)
            val result = FloatArray(count)
            for (i in 0 until count) {
                result[i] = halfToFloat(buffer.getShort(i * 2))
            }
            return result
        }

        private fun floatToHalf(value: Float): Short {
            val bits = java.lang.Float.floatToIntBits(value)
            val sign = (bits shr 16) and 0x8000
            var exponent = ((bits shr 23) and 0xFF) - 112
            var mantissa = bits and 0x7FFFFF
            if (exponent >= 31) {
                return (sign or 0x7C00).toShort()
            }
            if (exponent <= 0) {
                if (exponent < -10) return sign.toShort()
                mantissa = mantissa or 0x800000
                val shift = 14 - exponent
                var half = mantissa shr shift
                if ((mantissa shr (shift - 1)) and 1 == 1) half++
                return (sign or half).toShort()
            }
            if ((mantissa and 0x1000) != 0) {
                mantissa += 0x2000
                if ((mantissa and 0x800000) != 0) {
                    mantissa = 0
                    exponent++
                }
            }
            return (sign or (exponent shl 10) or (mantissa shr 13)).toShort()
        }

        private fun halfToFloat(half: Short): Float {
            val bits = half.toInt() and 0xFFFF
            val sign = (bits and 0x8000) shl 16
            val exponent = (bits shr 10) and 0x1F
            val mantissa = bits and 0x3FF
            val floatBits = when {
                exponent == 0 -> {
                    if (mantissa == 0) {
                        sign
                    } else {
                        var e = -14
                        var m = mantissa
                        while ((m and 0x400) == 0) {
                            m = m shl 1
                            e--
                        }
                        m = m and 0x3FF
                        sign or ((e + 127) shl 23) or (m shl 13)
                    }
                }
                exponent == 31 -> sign or 0x7F800000 or (mantissa shl 13)
                else -> sign or ((exponent + 112) shl 23) or (mantissa shl 13)
            }
            return java.lang.Float.intBitsToFloat(floatBits)
        }
    }
}
