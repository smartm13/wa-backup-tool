package io.github.smartm13.wabackup.engine.core

import io.github.smartm13.wabackup.engine.api.SqlConnection
import io.github.smartm13.wabackup.engine.api.SqlDriver
import io.github.smartm13.wabackup.engine.api.SqlRow
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Types

/**
 * [SqlDriver] over sqlite-jdbc that reproduces two Android restrictions: query arguments are bound
 * as text, and a row larger than the 2 MB `CursorWindow` cannot be read.
 */
class JdbcSqlDriver(path: Path) : SqlDriver {
    private val connection: Connection = DriverManager.getConnection("jdbc:sqlite:$path")
    private val adapter = Adapter()

    init {
        try {
            connection.createStatement().use { st ->
                st.execute("PRAGMA busy_timeout=30000")
                st.execute("PRAGMA journal_mode=WAL")
                st.execute("PRAGMA foreign_keys=ON")
            }
        } catch (e: java.sql.SQLException) {
            connection.close() // not a database; nobody else could close it
            throw e
        }
    }

    @Synchronized
    override fun <T> withConnection(block: (SqlConnection) -> T): T = block(adapter)

    @Synchronized
    override fun <T> transaction(block: (SqlConnection) -> T): T {
        check(connection.autoCommit) { "Transactions are not nestable" }
        connection.autoCommit = false
        try {
            return block(adapter).also { connection.commit() }
        } catch (t: Throwable) {
            connection.rollback()
            throw t
        } finally {
            connection.autoCommit = true
        }
    }

    @Synchronized
    override fun close() = connection.close()

    private inner class Adapter : SqlConnection {
        override fun execute(sql: String, vararg args: Any?): Int = connection.prepareStatement(sql).use { st ->
            st.bind(args.asList())
            if (st.execute()) 0 else maxOf(0, st.updateCount)
        }

        override fun executeBatch(sql: String, rows: Sequence<List<Any?>>) {
            connection.prepareStatement(sql).use { st ->
                for (row in rows) {
                    st.bind(row)
                    st.addBatch()
                }
                st.executeBatch()
            }
        }

        override fun <T> query(sql: String, vararg args: Any?, mapper: (SqlRow) -> T): List<T> =
            connection.prepareStatement(sql).use { st ->
                st.bind(args.map { if (it is Number) it.toString() else it })
                st.executeQuery().use { rs ->
                    val row = Row(rs)
                    val result = ArrayList<T>()
                    while (rs.next()) {
                        row.checkFitsCursorWindow()
                        result += mapper(row)
                    }
                    result
                }
            }
    }

    private fun PreparedStatement.bind(args: List<Any?>) = args.forEachIndexed { i, arg ->
        when (arg) {
            null -> setNull(i + 1, Types.NULL)
            is String -> setString(i + 1, arg)
            is Int -> setInt(i + 1, arg)
            is Long -> setLong(i + 1, arg)
            is Double -> setDouble(i + 1, arg)
            is ByteArray -> setBytes(i + 1, arg)
            else -> throw IllegalArgumentException("Unsupported bind type ${arg.javaClass}")
        }
    }

    private class Row(private val rs: ResultSet) : SqlRow {
        fun checkFitsCursorWindow() {
            val bytes = (1..rs.metaData.columnCount).sumOf { rs.getBytes(it)?.size ?: 0 }
            check(bytes < CURSOR_WINDOW_BYTES) { "Row too big to fit into CursorWindow: $bytes bytes" }
        }

        override fun isNull(column: Int): Boolean = rs.getObject(column + 1) == null
        override fun getString(column: Int): String = rs.getString(column + 1)
        override fun getLong(column: Int): Long = rs.getLong(column + 1)
        override fun getInt(column: Int): Int = rs.getInt(column + 1)
        override fun getDouble(column: Int): Double = rs.getDouble(column + 1)
        override fun getBlob(column: Int): ByteArray = rs.getBytes(column + 1) ?: ByteArray(0)
        override fun columnIndex(name: String): Int = try {
            rs.findColumn(name) - 1
        } catch (e: java.sql.SQLException) {
            throw IllegalArgumentException("No such column: $name", e)
        }
    }

    private companion object {
        const val CURSOR_WINDOW_BYTES = 2 * 1024 * 1024
    }
}
