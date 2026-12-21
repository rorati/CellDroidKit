package dev.celldroid.kit.module

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteStatement
import dev.celldroid.api.ModuleSqlDatabase
import dev.celldroid.api.ModuleSqlDatabaseService

/** Implementação de banco SQLite interno por módulo (WAL + transactional batch). */
internal class ModuleSqliteDatabaseServiceImpl(
    private val context: Context,
    private val moduleId: String,
) : ModuleSqlDatabaseService {
    override fun openDatabase(name: String): ModuleSqlDatabase {
        require(SAFE_DB_NAME_REGEX.matches(name)) { "Nome de banco inválido: $name" }
        val dbFile = context.getDatabasePath("cdk_${moduleId}_$name.db")
        dbFile.parentFile?.let { if (!it.exists()) it.mkdirs() }
        val db = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        runCatching { db.enableWriteAheadLogging() }
        runCatching { db.execSQL("PRAGMA synchronous = NORMAL") }
        runCatching { db.execSQL("PRAGMA foreign_keys = ON") }
        return ModuleSqliteDatabaseImpl(db)
    }

    companion object {
        private val SAFE_DB_NAME_REGEX = Regex("^[a-z0-9_-]{1,32}$")
    }
}

internal class ModuleSqliteDatabaseImpl(
    private val db: SQLiteDatabase,
) : ModuleSqlDatabase {

    override fun execSql(sql: String, bindArgs: List<Any?>) {
        if (bindArgs.isEmpty()) {
            db.execSQL(sql)
        } else {
            val stmt = db.compileStatement(sql)
            try {
                bindArgsToStatement(stmt, bindArgs)
                stmt.execute()
            } finally {
                stmt.close()
            }
        }
    }

    override fun executeBatch(sql: String, rows: List<List<Any?>>) {
        if (rows.isEmpty()) return
        val stmt = db.compileStatement(sql)
        try {
            for (row in rows) {
                stmt.clearBindings()
                bindArgsToStatement(stmt, row)
                stmt.execute()
            }
        } finally {
            stmt.close()
        }
    }

    override fun query(sql: String, bindArgs: List<Any?>): List<List<Any?>> {
        val args = bindArgs.map { arg ->
            when (arg) {
                null -> ""
                else -> arg.toString()
            }
        }.toTypedArray()
        return db.rawQuery(sql, args).use { cursor ->
            val colCount = cursor.columnCount
            val out = ArrayList<List<Any?>>(cursor.count.coerceAtLeast(0))
            while (cursor.moveToNext()) {
                val row = ArrayList<Any?>(colCount)
                for (i in 0 until colCount) {
                    val value: Any? = when (cursor.getType(i)) {
                        android.database.Cursor.FIELD_TYPE_NULL -> null
                        android.database.Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(i)
                        android.database.Cursor.FIELD_TYPE_FLOAT -> cursor.getDouble(i)
                        android.database.Cursor.FIELD_TYPE_BLOB -> cursor.getBlob(i)
                        else -> cursor.getString(i)
                    }
                    row += value
                }
                out += row
            }
            out
        }
    }

    override fun queryScalarLong(sql: String, bindArgs: List<Any?>): Long {
        val stmt = db.compileStatement(sql)
        return try {
            bindArgsToStatement(stmt, bindArgs)
            stmt.simpleQueryForLong()
        } finally {
            stmt.close()
        }
    }

    override fun <T> inTransaction(block: () -> T): T {
        db.beginTransactionNonExclusive()
        return try {
            val result = block()
            db.setTransactionSuccessful()
            result
        } finally {
            db.endTransaction()
        }
    }

    override fun close() {
        db.close()
    }

    private fun bindArgsToStatement(stmt: SQLiteStatement, bindArgs: List<Any?>) {
        for (i in bindArgs.indices) {
            val idx = i + 1
            when (val value = bindArgs[i]) {
                null -> stmt.bindNull(idx)
                is Long -> stmt.bindLong(idx, value)
                is Int -> stmt.bindLong(idx, value.toLong())
                is Short -> stmt.bindLong(idx, value.toLong())
                is Byte -> stmt.bindLong(idx, value.toLong())
                is Boolean -> stmt.bindLong(idx, if (value) 1L else 0L)
                is Double -> stmt.bindDouble(idx, value)
                is Float -> stmt.bindDouble(idx, value.toDouble())
                is ByteArray -> stmt.bindBlob(idx, value)
                else -> stmt.bindString(idx, value.toString())
            }
        }
    }
}
