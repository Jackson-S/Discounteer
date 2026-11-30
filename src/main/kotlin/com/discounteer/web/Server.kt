package com.discounteer.web

import com.discounteer.App
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.defaultForFilePath
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.compression.Compression
import io.ktor.server.plugins.compression.gzip
import io.ktor.server.plugins.compression.minimumSize
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.defaultheaders.DefaultHeaders
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.path
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.get
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap

class ApiError(val status: HttpStatusCode, message: String) : RuntimeException(message)

val apiJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = true
}

fun Application.discounteer(app: App) {
    val log = LoggerFactory.getLogger("http")
    install(ContentNegotiation) { json(apiJson) }
    install(Compression) { gzip { minimumSize(1024) } }
    install(DefaultHeaders) {
        header("X-Content-Type-Options", "nosniff")
        header("Referrer-Policy", "same-origin")
        header("X-Frame-Options", "SAMEORIGIN")
    }
    install(StatusPages) {
        exception<ApiError> { call, e -> call.respond(e.status, ErrorDto(e.message ?: "error")) }
        exception<BadRequestException> { call, e -> call.respond(HttpStatusCode.BadRequest, ErrorDto(e.rootCause()?.message ?: e.message ?: "bad request")) }
        exception<SerializationException> { call, e -> call.respond(HttpStatusCode.BadRequest, ErrorDto(e.message ?: "invalid JSON")) }
        exception<IllegalArgumentException> { call, e -> call.respond(HttpStatusCode.BadRequest, ErrorDto(e.message ?: "invalid request")) }
        exception<Throwable> { call, e ->
            log.error("Unhandled error on {}", call.request.path(), e)
            call.respond(HttpStatusCode.InternalServerError, ErrorDto("Internal error: ${e.message ?: e::class.simpleName}"))
        }
    }
    routing {
        route("/api") { api(app) }
        spa()
    }
}

private fun Throwable.rootCause(): Throwable? {
    var c: Throwable? = cause
    while (c?.cause != null && c.cause !== c) c = c.cause
    return c
}

/**
 * Serves the SvelteKit build from the classpath (web/...) with an index.html fallback for client routes.
 * Implemented by hand so it works identically on the JVM and in a native image.
 */
private fun io.ktor.server.routing.Route.spa() {
    val cache = ConcurrentHashMap<String, ByteArray>()
    val loader = Thread.currentThread().contextClassLoader ?: ClassLoader.getSystemClassLoader()
    fun load(path: String): ByteArray? = cache[path] ?: loader.getResourceAsStream("web/$path")?.use { it.readBytes() }?.also {
        if (it.size < 2 * 1024 * 1024) cache[path] = it
    }
    get("{path...}") {
        val path = call.request.path().trimStart('/')
        if (path.startsWith("api/")) throw ApiError(HttpStatusCode.NotFound, "Not found")
        if (path.contains("..")) throw ApiError(HttpStatusCode.BadRequest, "Bad path")
        val candidates = if (path.isEmpty()) listOf("index.html") else listOf(path, "$path.html", "$path/index.html")
        for (c in candidates) {
            val bytes = load(c) ?: continue
            if (c.startsWith("_app/immutable/")) call.response.header("Cache-Control", "public, max-age=31536000, immutable")
            else call.response.header("Cache-Control", "no-cache")
            val type = when {
                c.endsWith(".webmanifest") -> ContentType("application", "manifest+json")
                else -> ContentType.defaultForFilePath(c)
            }
            call.respondBytes(bytes, type)
            return@get
        }
        val index = load("index.html")
        if (index == null) {
            call.respondBytes("Discounteer API is running. The web UI was not bundled into this build (run `npm run build` in web/).".toByteArray(), ContentType.Text.Plain)
        } else {
            call.response.header("Cache-Control", "no-cache")
            call.respondBytes(index, ContentType.Text.Html)
        }
    }
}
