package com.discounteer.db

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import java.math.BigDecimal
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Statement
import java.sql.Types
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import javax.sql.DataSource

/** Minimal JDBC helper: no ORM, no reflection, friendly to GraalVM native image. */
class Db(val dataSource: DataSource) {

    fun <T> tx(block: Tx.() -> T): T {
        dataSource.connection.use { conn ->
            conn.autoCommit = false
            try {
                val result = Tx(conn).block()
                conn.commit()
                return result
            } catch (e: Throwable) {
                runCatching { conn.rollback() }
                throw e
            }
        }
    }

    fun <T> query(sql: String, vararg params: Any?, map: (Row) -> T): List<T> = tx { query(sql, *params, map = map) }
    fun <T> one(sql: String, vararg params: Any?, map: (Row) -> T): T? = tx { one(sql, *params, map = map) }
    fun update(sql: String, vararg params: Any?): Int = tx { update(sql, *params) }
    fun insert(sql: String, vararg params: Any?): Long = tx { insert(sql, *params) }

    companion object {
        fun pool(jdbcUrl: String, user: String?, password: String?, size: Int): HikariDataSource {
            val cfg = HikariConfig().apply {
                this.jdbcUrl = jdbcUrl
                user?.let { username = it }
                password?.let { this.password = it }
                maximumPoolSize = size
                minimumIdle = 1
                idleTimeout = 120_000
                maxLifetime = 1_800_000
                connectionTimeout = 15_000
                poolName = "discounteer"
                // Keep JDBC driver caches small to limit memory use.
                addDataSourceProperty("preparedStatementCacheQueries", "64")
                addDataSourceProperty("preparedStatementCacheSizeMiB", "1")
                addDataSourceProperty("ApplicationName", "discounteer")
            }
            return HikariDataSource(cfg)
        }
    }
}

class Tx(val conn: Connection) {
    fun <T> query(sql: String, vararg params: Any?, map: (Row) -> T): List<T> =
        conn.prepareStatement(sql).use { ps ->
            bind(ps, params)
            ps.executeQuery().use { rs ->
                val row = Row(rs)
                val out = ArrayList<T>()
                while (rs.next()) out.add(map(row))
                out
            }
        }

    fun <T> one(sql: String, vararg params: Any?, map: (Row) -> T): T? = query(sql, *params, map = map).firstOrNull()

    fun update(sql: String, vararg params: Any?): Int =
        conn.prepareStatement(sql).use { ps -> bind(ps, params); ps.executeUpdate() }

    /** Executes an INSERT ... RETURNING id and returns the id. */
    fun insert(sql: String, vararg params: Any?): Long =
        one(sql, *params) { it.long(1) } ?: error("insert returned no id")

    fun execute(sql: String) {
        conn.createStatement().use { st: Statement -> st.execute(sql) }
    }

    private fun bind(ps: PreparedStatement, params: Array<out Any?>) {
        params.forEachIndexed { i, p ->
            val idx = i + 1
            when (p) {
                null -> ps.setNull(idx, Types.NULL)
                is Instant -> ps.setObject(idx, OffsetDateTime.ofInstant(p, ZoneOffset.UTC))
                is ByteArray -> ps.setBytes(idx, p)
                is String -> ps.setString(idx, p)
                is Int -> ps.setInt(idx, p)
                is Long -> ps.setLong(idx, p)
                is Boolean -> ps.setBoolean(idx, p)
                is Double -> ps.setDouble(idx, p)
                is Float -> ps.setFloat(idx, p)
                is BigDecimal -> ps.setBigDecimal(idx, p)
                is LongArray -> ps.setArray(idx, conn.createArrayOf("bigint", p.toTypedArray()))
                is Enum<*> -> ps.setString(idx, p.name)
                else -> error("Unsupported SQL parameter type: ${p::class}")
            }
        }
    }
}

class Row(val rs: ResultSet) {
    fun long(col: String): Long = rs.getLong(col)
    fun long(idx: Int): Long = rs.getLong(idx)
    fun longOrNull(col: String): Long? = rs.getLong(col).takeUnless { rs.wasNull() }
    fun int(col: String): Int = rs.getInt(col)
    fun intOrNull(col: String): Int? = rs.getInt(col).takeUnless { rs.wasNull() }
    fun str(col: String): String = rs.getString(col) ?: ""
    fun strOrNull(col: String): String? = rs.getString(col)
    fun bool(col: String): Boolean = rs.getBoolean(col)
    fun double(col: String): Double = rs.getDouble(col)
    fun doubleOrNull(col: String): Double? = rs.getBigDecimal(col)?.toDouble()
    fun bytes(col: String): ByteArray? = rs.getBytes(col)
    fun instant(col: String): Instant = instantOrNull(col) ?: error("$col is null")
    fun instantOrNull(col: String): Instant? = rs.getObject(col, OffsetDateTime::class.java)?.toInstant()
}
