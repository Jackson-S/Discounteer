package com.discounteer.db

import org.slf4j.LoggerFactory

/**
 * Tiny forward-only migration runner. Migrations live on the classpath under db/migration
 * and are listed explicitly (classpath directory scanning does not work in a native image).
 */
object Migrations {
    private val log = LoggerFactory.getLogger(Migrations::class.java)

    val ALL = listOf("V1__init.sql", "V2__oauth.sql", "V3__custom_roundup.sql", "V4__jev.sql", "V5__encrypted_email_content.sql", "V6__ozbargain.sql")

    fun run(db: Db) {
        db.tx {
            execute("CREATE TABLE IF NOT EXISTS schema_migrations (version TEXT PRIMARY KEY, applied_at TIMESTAMPTZ NOT NULL DEFAULT now())")
            // Serialise concurrent starters.
            execute("SELECT pg_advisory_xact_lock(4242424242)")
            val applied = query("SELECT version FROM schema_migrations") { it.str("version") }.toSet()
            for (name in ALL) {
                if (name in applied) continue
                val sql = Migrations::class.java.classLoader.getResourceAsStream("db/migration/$name")
                    ?.use { it.readBytes().toString(Charsets.UTF_8) }
                    ?: error("Missing migration resource $name")
                log.info("Applying migration {}", name)
                execute(sql)
                update("INSERT INTO schema_migrations (version) VALUES (?)", name)
            }
        }
    }
}
