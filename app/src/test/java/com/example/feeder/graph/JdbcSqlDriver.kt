package com.example.feeder.graph

import java.io.File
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

    override fun prepare(sql: String): GraphStatement =
        JdbcGraphStatement(connection.prepareStatement(sql))

    override fun close() {
        connection.close()
    }

    companion object {
        fun inMemory(): JdbcSqlDriver =
            JdbcSqlDriver(DriverManager.getConnection("jdbc:sqlite::memory:"))

        fun file(file: File): JdbcSqlDriver =
            JdbcSqlDriver(DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}"))
    }
}

private class JdbcGraphStatement(private val statement: PreparedStatement) : GraphStatement {
    private var resultSet: ResultSet? = null
    private var executed = false
    private var hasRow = false

    override fun reset() {
        resultSet?.close()
        resultSet = null
        executed = false
        hasRow = false
    }

    override fun clearBindings() {
        statement.clearParameters()
    }

    override fun bindText(index: Int, value: String?) {
        if (value == null) statement.setNull(index, java.sql.Types.VARCHAR) else statement.setString(index, value)
    }

    override fun bindLong(index: Int, value: Long) {
        statement.setLong(index, value)
    }

    override fun bindDouble(index: Int, value: Double) {
        statement.setDouble(index, value)
    }

    override fun bindNull(index: Int) {
        statement.setNull(index, java.sql.Types.NULL)
    }

    override fun step(): Boolean {
        if (!executed) {
            executed = true
            if (statement.execute()) resultSet = statement.resultSet
        }
        val result = resultSet ?: return false
        hasRow = result.next()
        return hasRow
    }

    override fun isNull(column: Int): Boolean {
        val result = requireRow()
        result.getObject(column + 1)
        return result.wasNull()
    }

    override fun getText(column: Int): String = requireRow().getString(column + 1) ?: ""
    override fun getLong(column: Int): Long = requireRow().getLong(column + 1)
    override fun getDouble(column: Int): Double = requireRow().getDouble(column + 1)

    private fun requireRow(): ResultSet {
        check(hasRow) { "No current result row; call step() first" }
        return checkNotNull(resultSet) { "Statement did not produce a result set" }
    }

    override fun close() {
        try {
            resultSet?.close()
        } finally {
            resultSet = null
            hasRow = false
            statement.close()
        }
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
