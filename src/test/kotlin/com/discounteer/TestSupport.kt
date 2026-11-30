package com.discounteer

import com.discounteer.db.Db
import com.discounteer.db.Migrations
import com.discounteer.repo.MailAccount
import com.discounteer.repo.Security
import com.discounteer.repo.User
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Integration specs need a throwaway PostgreSQL database:
 *   DISCOUNTEER_TEST_DATABASE_URL=jdbc:postgresql://localhost:5432/discounteer_test?user=postgres&password=postgres
 * Each spec wipes the public schema first. Without the variable, DB-backed specs register no tests.
 */
/** Enables DB-backed specs only when a test database is configured. */
class DatabaseAvailable : io.kotest.core.annotation.Condition {
    override fun evaluate(kclass: kotlin.reflect.KClass<out io.kotest.core.spec.Spec>): Boolean = TestDb.available
}

object TestDb {
    val url: String? = System.getenv("DISCOUNTEER_TEST_DATABASE_URL")?.takeIf { it.isNotBlank() }
    val available get() = url != null

    private val pool by lazy { Db.pool(url!!, null, null, 4) }

    fun fresh(): Db {
        val db = Db(pool)
        db.tx { execute("DROP SCHEMA public CASCADE; CREATE SCHEMA public;") }
        Migrations.run(db)
        return db
    }

    fun config(overrides: Config.() -> Config = { this }) = Config(
        jdbcUrl = url ?: "jdbc:postgresql://unused/x", dbUser = null, dbPassword = null, appSecret = "test-secret-0123456789",
        publicUrl = "https://discounteer.test", allowPrivateNetworkFetch = true, workersEnabled = false,
    ).overrides()

    fun app(db: Db, cfg: Config = config()) = App(cfg, db)

    fun user(app: App, email: String = "me@example.com", tz: String = "Australia/Sydney"): User =
        app.users.create(email, com.discounteer.security.Passwords.hash("password-123"), "Me", isAdmin = true, timezone = tz)

    fun account(app: App, user: User, imapPort: Int = 3143, smtpPort: Int? = 3025, username: String = "burner@test.local", password: String = "pw"): MailAccount {
        val id = app.accounts.create(
            MailAccount(
                id = 0, userId = user.id, label = "Burner", imapHost = "127.0.0.1", imapPort = imapPort, imapSecurity = Security.NONE,
                imapUsername = username, imapPasswordEnc = app.secrets.encrypt(password), inboxFolder = "INBOX", spamFolder = null,
                smtpHost = smtpPort?.let { "127.0.0.1" }, smtpPort = smtpPort, smtpSecurity = smtpPort?.let { Security.NONE },
                smtpUsername = null, smtpPasswordEnc = null, smtpFrom = username, enabled = true, initialSyncDays = 30,
                lastPolledAt = null, lastError = null,
            ),
        )
        return app.accounts.byId(id)!!
    }
}

/** Tiny HTTP server for engagement and LLM tests. Handlers get the exchange and return (status, headers, body). */
class FakeHttp(routes: Map<String, (HttpExchange) -> Triple<Int, Map<String, String>, String>>) : AutoCloseable {
    val hits = ConcurrentLinkedQueue<String>()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { ex ->
            hits += ex.requestURI.toString()
            val handler = routes.entries.firstOrNull { ex.requestURI.path == it.key } ?.value
            val (status, headers, body) = handler?.invoke(ex) ?: Triple(404, emptyMap(), "nope")
            headers.forEach { (k, v) -> ex.responseHeaders.add(k, v) }
            val bytes = body.toByteArray()
            ex.sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
            if (bytes.isNotEmpty()) ex.responseBody.use { it.write(bytes) }
            ex.close()
        }
        start()
    }
    val base = "http://127.0.0.1:${server.address.port}"
    override fun close() = server.stop(0)
}
