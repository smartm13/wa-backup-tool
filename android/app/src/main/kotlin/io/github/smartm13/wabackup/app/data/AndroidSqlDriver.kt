package io.github.smartm13.wabackup.app.data

import android.database.Cursor
import android.database.sqlite.SQLiteCursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseCorruptException
import android.database.sqlite.SQLiteProgram
import io.github.smartm13.wabackup.engine.api.SqlConnection
import io.github.smartm13.wabackup.engine.api.SqlDriver
import io.github.smartm13.wabackup.engine.api.SqlRow
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * [SqlDriver] over the framework SQLite, for a database on shared storage.
 *
 * Shared storage is a FUSE mount without the shared memory that WAL needs, so this uses a rollback
 * journal. In that mode the framework keeps a single connection, which makes connection-level PRAGMAs
 * apply to every statement.
 *
 * A corrupt database is renamed to `<name>.corrupt_<timestamp>` together with its journal files, never
 * deleted as Android does by default. [onCorrupt] receives the renamed file. If that is not possible in
 * full, opening fails instead of starting a new database next to stale journals.
 */
class AndroidSqlDriver(
    private val file: File,
    private val onCorrupt: (File) -> Unit = {},
) : SqlDriver {
    /** Android calls the corruption handler while opening too, and then opens the file again. */
    @Volatile
    private var opened = false
    private val db: SQLiteDatabase = open().also { opened = true }

    override fun <T> withConnection(block: (SqlConnection) -> T): T = block(AndroidSqlConnection(usable()))

    override fun <T> transaction(block: (SqlConnection) -> T): T {
        val database = usable()
        check(!database.inTransaction()) { "Transactions cannot be nested" }
        // BEGIN IMMEDIATE: takes the write lock up front, so it cannot fail halfway with SQLITE_BUSY.
        database.beginTransactionNonExclusive()
        try {
            val result = block(AndroidSqlConnection(database))
            database.setTransactionSuccessful()
            return result
        } finally {
            // The corruption handler may have closed the database already.
            if (database.isOpen) database.endTransaction()
        }
    }

    override fun close() = db.close()

    private fun usable(): SQLiteDatabase {
        if (!db.isOpen) throw SQLiteDatabaseCorruptException("The job database is closed. Restart the app.")
        return db
    }

    private fun open(): SQLiteDatabase {
        file.parentFile?.mkdirs()
        // NO_LOCALIZED_COLLATORS keeps Android from adding its own table to a file shared with the CLI.
        val flags = SQLiteDatabase.CREATE_IF_NECESSARY or SQLiteDatabase.NO_LOCALIZED_COLLATORS
        val database = SQLiteDatabase.openDatabase(file.path, null, flags) { corrupt -> quarantine(corrupt) }
        try {
            database.disableWriteAheadLogging()
            database.setForeignKeyConstraintsEnabled(true)
            // PRAGMAs that return a row must go through rawQuery; execSQL rejects them.
            for (pragma in listOf("journal_mode=DELETE", "busy_timeout=30000")) {
                database.rawQuery("PRAGMA $pragma", null).use { it.moveToFirst() }
            }
            database.execSQL("PRAGMA synchronous=FULL")
            database.execSQL("PRAGMA foreign_keys=ON")
        } catch (t: Throwable) {
            database.close()
            throw t
        }
        return database
    }

    /** @throws IllegalStateException if any of the files is still in place afterwards. */
    private fun quarantine(database: SQLiteDatabase) {
        val target = synchronized(QUARANTINE_LOCK) {
            // Another thread was faster. What is at this path now may be a new, healthy database.
            if (opened && !database.isOpen) return
            try {
                database.close()
            } catch (_: RuntimeException) {
                // The files are renamed regardless.
            }
            moveAside()
        }
        onCorrupt(target)
    }

    /** Moves the database and its journals, or puts back what was moved and throws. */
    private fun moveAside(): File {
        val target = File(file.parentFile, "${file.name}.corrupt_${STAMP.format(LocalDateTime.now())}")
        val moved = ArrayList<Pair<Path, Path>>()
        // Journals first: left behind, SQLite would replay them into the replacement database.
        for (suffix in SIDECAR_SUFFIXES + "") {
            val from = File(file.path + suffix).toPath()
            val to = File(target.path + suffix).toPath()
            if (!Files.exists(from, LinkOption.NOFOLLOW_LINKS)) continue
            try {
                Files.move(from, to) // Unlike renameTo(), says why it failed and never overwrites.
                moved += from to to
            } catch (e: IOException) {
                throw quarantineFailed(from, moved, e)
            } catch (e: SecurityException) {
                throw quarantineFailed(from, moved, e)
            }
        }
        val left = (SIDECAR_SUFFIXES + "").map { File(file.path + it) }.filter { it.exists() }
        check(left.isEmpty()) {
            "The job database is damaged and ${left.joinToString { it.name }} came back after it was moved to " +
                "${target.name}. Close other programs that use it, then try again."
        }
        return target
    }

    private fun quarantineFailed(stuck: Path, moved: List<Pair<Path, Path>>, cause: Exception): IllegalStateException {
        val stranded = moved.asReversed().filter { (from, to) ->
            try {
                Files.move(to, from)
                false
            } catch (e: IOException) {
                cause.addSuppressed(e)
                true
            } catch (e: SecurityException) {
                cause.addSuppressed(e)
                true
            }
        }
        val rest = if (stranded.isEmpty()) {
            "All files are where they were."
        } else {
            "These were already renamed: ${stranded.joinToString { (_, to) -> to.fileName.toString() }}."
        }
        return IllegalStateException(
            "The job database is damaged, but ${stuck.fileName} could not be moved out of the way " +
                "(${cause.javaClass.simpleName}). No new database was started. $rest",
            cause,
        )
    }

    private companion object {
        /** Process-wide, because several drivers can have the same file open. */
        val QUARANTINE_LOCK = Any()
        val SIDECAR_SUFFIXES = listOf("-journal", "-wal", "-shm")
        val STAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("uuuuMMdd_HHmmss_SSS", Locale.ROOT)
    }
}

private class AndroidSqlConnection(private val db: SQLiteDatabase) : SqlConnection {

    override fun execute(sql: String, vararg args: Any?): Int {
        when (sql.trimStart().takeWhile { it.isLetter() }.uppercase(Locale.ROOT)) {
            "PRAGMA" -> {
                query(sql, *args) { }
                return 0
            }
            // changes() still reports the previous statement after DDL, so do not return it.
            "CREATE", "DROP", "ALTER" -> {
                db.execSQL(sql)
                return 0
            }
        }
        return db.compileStatement(sql).use { statement ->
            statement.bindAll(args.asList())
            statement.executeUpdateDelete()
        }
    }

    override fun executeBatch(sql: String, rows: Sequence<List<Any?>>) {
        db.compileStatement(sql).use { statement ->
            for (row in rows) {
                statement.clearBindings()
                statement.bindAll(row)
                statement.executeUpdateDelete()
            }
        }
    }

    override fun <T> query(sql: String, vararg args: Any?, mapper: (SqlRow) -> T): List<T> {
        // A cursor factory can bind real types; rawQuery alone would turn every argument into text.
        val factory = SQLiteDatabase.CursorFactory { _, driver, editTable, query ->
            query.bindAll(args.asList())
            SQLiteCursor(driver, editTable, query)
        }
        return db.rawQueryWithFactory(factory, sql, null, "").use { cursor ->
            val row = CursorRow(cursor)
            buildList { while (cursor.moveToNext()) add(mapper(row)) }
        }
    }

    private fun SQLiteProgram.bindAll(args: List<Any?>) {
        args.forEachIndexed { i, value ->
            val index = i + 1
            when (value) {
                null -> bindNull(index)
                is String -> bindString(index, value)
                is Long -> bindLong(index, value)
                is Int -> bindLong(index, value.toLong())
                is Double -> bindDouble(index, value)
                is ByteArray -> bindBlob(index, value)
                else -> throw IllegalArgumentException("Cannot bind ${value.javaClass.name} at index $index")
            }
        }
    }
}

private class CursorRow(private val cursor: Cursor) : SqlRow {
    override fun isNull(column: Int): Boolean = cursor.isNull(column)
    override fun getString(column: Int): String = cursor.getString(column).orEmpty()
    override fun getLong(column: Int): Long = cursor.getLong(column)
    override fun getInt(column: Int): Int = cursor.getInt(column)
    override fun getDouble(column: Int): Double = cursor.getDouble(column)

    override fun getBlob(column: Int): ByteArray = when (cursor.getType(column)) {
        Cursor.FIELD_TYPE_NULL -> ByteArray(0)
        // Cursor.getBlob() on a text value includes a trailing NUL byte.
        Cursor.FIELD_TYPE_STRING -> cursor.getString(column).toByteArray(Charsets.UTF_8)
        else -> cursor.getBlob(column)
    }

    override fun columnIndex(name: String): Int = cursor.getColumnIndexOrThrow(name)
}
