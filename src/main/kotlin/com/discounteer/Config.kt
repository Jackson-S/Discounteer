package com.discounteer

import java.net.URI

data class Config(
    val host: String = "0.0.0.0",
    val port: Int = 8080,
    val publicUrl: String = "http://localhost:8080",
    val jdbcUrl: String,
    val dbUser: String?,
    val dbPassword: String?,
    val dbPoolSize: Int = 4,
    val appSecret: String,
    val cookieSecure: Boolean = false,
    val pollIntervalSeconds: Long = 300,
    val engagementEnabled: Boolean = true,
    val allowPrivateNetworkFetch: Boolean = false,
    val workersEnabled: Boolean = true,
    /** Default jev URL shown in Admin until one is saved. */
    val jevUrl: String = "http://host.docker.internal:8017",
) {
    companion object {
        fun fromEnv(env: Map<String, String> = System.getenv()): Config {
            val secret = env["APP_SECRET"]?.takeIf { it.isNotBlank() }
                ?: error("APP_SECRET must be set (at least 16 characters). It encrypts stored mailbox passwords.")
            require(secret.length >= 16) { "APP_SECRET must be at least 16 characters" }
            val rawDb = env["DATABASE_URL"] ?: "jdbc:postgresql://localhost:5432/discounteer"
            val (jdbc, urlUser, urlPass) = normaliseDatabaseUrl(rawDb)
            return Config(
                host = env["HOST"] ?: "0.0.0.0",
                port = env["PORT"]?.toIntOrNull() ?: 8080,
                publicUrl = (env["PUBLIC_URL"] ?: "http://localhost:8080").trimEnd('/'),
                jdbcUrl = jdbc,
                dbUser = env["DATABASE_USER"] ?: urlUser,
                dbPassword = env["DATABASE_PASSWORD"] ?: urlPass,
                dbPoolSize = env["DATABASE_POOL_SIZE"]?.toIntOrNull()?.coerceIn(2, 32) ?: 4,
                appSecret = secret,
                cookieSecure = env["COOKIE_SECURE"].toBool(false),
                pollIntervalSeconds = env["POLL_INTERVAL_SECONDS"]?.toLongOrNull()?.coerceAtLeast(30) ?: 300,
                engagementEnabled = env["ENGAGEMENT_ENABLED"].toBool(true),
                allowPrivateNetworkFetch = env["ALLOW_PRIVATE_NETWORK_FETCH"].toBool(false),
                workersEnabled = env["WORKERS_ENABLED"].toBool(true),
                jevUrl = env["JEV_URL"]?.takeIf { it.isNotBlank() } ?: "http://host.docker.internal:8017",
            )
        }

        /** Accepts either a JDBC URL or a postgres://user:pass@host:port/db URL. */
        fun normaliseDatabaseUrl(raw: String): Triple<String, String?, String?> {
            if (raw.startsWith("jdbc:")) return Triple(raw, null, null)
            val uri = URI(raw.replaceFirst("postgresql://", "postgres://"))
            require(uri.scheme == "postgres") { "Unsupported DATABASE_URL scheme: ${uri.scheme}" }
            val userInfo = uri.rawUserInfo?.split(":", limit = 2)
            val port = if (uri.port > 0) uri.port else 5432
            val query = uri.rawQuery?.let { "?$it" } ?: ""
            val jdbc = "jdbc:postgresql://${uri.host}:$port${uri.rawPath}$query"
            return Triple(
                jdbc,
                userInfo?.getOrNull(0)?.let { java.net.URLDecoder.decode(it, Charsets.UTF_8) },
                userInfo?.getOrNull(1)?.let { java.net.URLDecoder.decode(it, Charsets.UTF_8) },
            )
        }

        private fun String?.toBool(default: Boolean): Boolean = when (this?.trim()?.lowercase()) {
            null, "" -> default
            "1", "true", "yes", "on" -> true
            else -> false
        }
    }
}
