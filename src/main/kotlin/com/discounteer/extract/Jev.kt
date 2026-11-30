package com.discounteer.extract

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

data class JevConfig(
    val enabled: Boolean = false,
    val baseUrl: String = "http://host.docker.internal:8017",
    val model: String = "jev-latest",
    val apiKey: String = "",
    val backfillDays: Int = 30,
    val threshold: Double = 0.5,
)

class JevException(message: String, val status: Int? = null, val unreachable: Boolean = false) : Exception(message)

/**
 * Client for jev (github.com/feder-cr/jev), a CPU-only decision model. POST /v1/systemone takes one text
 * ("state") and several named yes/no questions ("noul") and returns P(yes) for each.
 */
class JevClient(private val cfg: JevConfig, private val http: HttpClient = default) {
    private val base = cfg.baseUrl.trim().trimEnd('/')

    fun healthy(): Boolean = try {
        val b = HttpRequest.newBuilder(URI("$base/health")).timeout(Duration.ofSeconds(5)).GET()
        http.send(b.build(), HttpResponse.BodyHandlers.discarding()).statusCode() in 200..299
    } catch (e: Exception) {
        false
    }

    /** Asks yes/no [questions] (key -> instruction) about [state]; returns key -> P(yes). */
    fun yesNo(state: String, questions: Map<String, String>): Map<String, Double> {
        val body = buildJsonObject {
            put("model", cfg.model)
            put("state", state)
            put("questions", buildJsonObject {
                questions.forEach { (k, q) -> put(k, buildJsonObject { put("type", "noul"); put("instructions", q) }) }
            })
        }
        val b = HttpRequest.newBuilder(URI("$base/v1/systemone"))
            .timeout(Duration.ofSeconds(30))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
        if (cfg.apiKey.isNotBlank()) b.header("Authorization", "Bearer ${cfg.apiKey}")
        val res = try {
            http.send(b.build(), HttpResponse.BodyHandlers.ofString())
        } catch (e: Exception) {
            throw JevException("jev unreachable: ${e.message ?: e::class.simpleName}", unreachable = true)
        }
        if (res.statusCode() !in 200..299) throw JevException("jev returned HTTP ${res.statusCode()}: ${res.body().take(200)}", res.statusCode())
        val answers = runCatching { Json.parseToJsonElement(res.body()).jsonObject["answers"]?.jsonObject }.getOrNull()
            ?: throw JevException("jev returned no answers")
        return answers.mapNotNull { (k, v) ->
            val o = v as? JsonObject ?: return@mapNotNull null
            val p = o["noul"]?.jsonPrimitive?.let { it.doubleOrNull ?: it.contentOrNull?.toDoubleOrNull() } ?: return@mapNotNull null
            k to p.coerceIn(0.0, 1.0)
        }.toMap()
    }

    companion object {
        val default: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4)).build()

        /** The two questions asked for each deal; keys are "<dealId>_x" and "<dealId>_r". */
        fun questionsFor(dealId: Long, title: String, code: String?): Map<String, String> {
            val offer = "\"" + title.take(120) + "\"" + (code?.let { " (code $it)" } ?: "")
            return mapOf(
                "${dealId}_x" to "Is the offer $offer only available to people who receive this email or are on this mailing list, rather than a public sale anyone can get?",
                "${dealId}_r" to "Does this email give the reader the offer $offer as something they can actually redeem or use?",
            )
        }
    }
}
