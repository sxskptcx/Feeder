package com.example.feeder.graph

import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.ResultSet

/** Host-JVM SqlDriver backed by org.xerial sqlite-jdbc (same SQL as BundledSQLiteDriver). */
class JdbcSqlDriver private constructor(private val connection: Connection) : GraphSqlDriver, AutoCloseable {

    override fun exec(sql: String) {
        connection.createStatement().use { it.execute(sql) }
    }

    override fun execute(sql: String, bind: (SqlBinder) -> Unit) {
        connection.prepareStatement(sql).use { statement ->
            bind(JdbcBinder(statement))
            statement.executeUpdate()
        }
    }

    override fun query(sql: String, bind: (SqlBinder) -> Unit, read: (SqlRow) -> Unit) {
        connection.prepareStatement(sql).use { statement ->
            bind(JdbcBinder(statement))
            statement.executeQuery().use { result ->
                val row = JdbcRow(result)
                while (result.next()) read(row)
            }
        }
    }

    override fun close() {
        connection.close()
    }

    companion object {
        fun inMemory(): JdbcSqlDriver =
            JdbcSqlDriver(DriverManager.getConnection("jdbc:sqlite::memory:"))
    }
}

private class JdbcBinder(private val statement: PreparedStatement) : SqlBinder {
    override fun text(index: Int, value: String?) {
        if (value == null) statement.setNull(index, java.sql.Types.VARCHAR) else statement.setString(index, value)
    }

    override fun long(index: Int, value: Long) {
        statement.setLong(index, value)
    }

    override fun double(index: Int, value: Double) {
        statement.setDouble(index, value)
    }

    override fun nullValue(index: Int) {
        statement.setNull(index, java.sql.Types.NULL)
    }
}

private class JdbcRow(private val result: ResultSet) : SqlRow {
    override fun isNull(column: Int): Boolean {
        result.getObject(column + 1)
        return result.wasNull()
    }

    override fun text(column: Int): String = result.getString(column + 1) ?: ""
    override fun long(column: Int): Long = result.getLong(column + 1)
    override fun double(column: Int): Double = result.getDouble(column + 1)
}
