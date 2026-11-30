package com.discounteer

import com.discounteer.db.Db
import com.discounteer.db.Migrations
import com.discounteer.web.discounteer
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import org.slf4j.LoggerFactory

fun main() {
    val log = LoggerFactory.getLogger("discounteer")
    val config = Config.fromEnv()
    val pool = Db.pool(config.jdbcUrl, config.dbUser, config.dbPassword, config.dbPoolSize)
    val db = Db(pool)

    // The database container may still be starting; retry for up to a minute.
    var attempt = 0
    while (true) {
        try {
            Migrations.run(db); break
        } catch (e: Exception) {
            if (++attempt >= 30) throw e
            log.info("Waiting for database ({}): {}", attempt, e.message)
            Thread.sleep(2000)
        }
    }

    val app = App(config, db)
    val converted = app.emails.encryptLegacyContent()
    if (converted > 0) log.info("Encrypted the stored content of {} existing emails", converted)
    if (config.workersEnabled) app.startWorkers()

    val server = embeddedServer(CIO, port = config.port, host = config.host) { discounteer(app) }
    Runtime.getRuntime().addShutdownHook(Thread {
        app.stop()
        server.stop(1000, 5000)
        pool.close()
    })
    log.info("Discounteer listening on {}:{} (public URL {})", config.host, config.port, config.publicUrl)
    server.start(wait = true)
}
