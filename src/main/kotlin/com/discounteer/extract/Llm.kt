package com.discounteer.extract

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

data class LlmConfig(
    val enabled: Boolean = false,
    val baseUrl: String = "",
    val model: String = "",
    val apiKey: String = "",
    val backfillDays: Int = 30,
    val timeoutSeconds: Int = 120,
    val maxChars: Int = 8000,
)

class LlmException(message: String, val status: Int? = null) : Exception(message)

/** Minimal OpenAI-compatible chat client (Ollama, LM Studio, llama.cpp server, vLLM, LocalAI...). */
class LlmClient(private val cfg: LlmConfig, private val http: HttpClient = defaultHttp) {
    private val base = cfg.baseUrl.trim().trimEnd('/')

    fun listModels(): List<String> {
        val res = send(HttpRequest.newBuilder(URI("$base/models")).timeout(Duration.ofSeconds(8)).GET())
        val json = Json.parseToJsonElement(res).jsonObject
        return json["data"]?.jsonArray?.mapNotNull { it.jsonObject["id"]?.jsonPrimitive?.contentOrNull } ?: emptyList()
    }

    fun chat(system: String, user: String, jsonMode: Boolean): String {
        val body = buildJsonObject {
            put("model", cfg.model)
            put("temperature", 0.1)
            put("stream", false)
            put("messages", buildJsonArray {
                add(buildJsonObject { put("role", "system"); put("content", system) })
                add(buildJsonObject { put("role", "user"); put("content", user) })
            })
            if (jsonMode) put("response_format", buildJsonObject { put("type", "json_object") })
        }
        val req = HttpRequest.newBuilder(URI("$base/chat/completions"))
            .timeout(Duration.ofSeconds(cfg.timeoutSeconds.toLong()))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
        val res = send(req)
        val json = Json.parseToJsonElement(res).jsonObject
        return json["choices"]?.jsonArray?.firstOrNull()?.jsonObject?.get("message")?.jsonObject?.get("content")?.jsonPrimitive?.contentOrNull
            ?: throw LlmException("LLM response had no message content")
    }

    private fun send(b: HttpRequest.Builder): String {
        if (cfg.apiKey.isNotBlank()) b.header("Authorization", "Bearer ${cfg.apiKey}")
        val res = try {
            http.send(b.build(), HttpResponse.BodyHandlers.ofString())
        } catch (e: Exception) {
            throw LlmException("LLM endpoint unreachable: ${e.message ?: e::class.simpleName}")
        }
        if (res.statusCode() !in 200..299) throw LlmException("LLM returned HTTP ${res.statusCode()}: ${res.body().take(300)}", res.statusCode())
        return res.body()
    }

    companion object {
        val defaultHttp: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()
    }
}

data class LlmResult(val isPromotional: Boolean, val isConfirmation: Boolean, val deals: List<DealCandidate>)

object LlmExtractor {
    val SYSTEM_PROMPT = """
        You extract deals from marketing emails that a person received because they subscribed to a mailing list.
        Find every concrete offer: coupon/promo codes, percentage or amount discounts, gift cards or store credit,
        free shipping, buy-one-get-one, free gifts, and private/early-access sales.
        Decide for each whether it is EXCLUSIVE to subscribers (codes sent by email, subscriber/member/VIP-only offers,
        welcome or birthday offers, early access, personalised or single-use codes) or a PUBLIC promotion anyone can get
        (sitewide sales with no code needed, prices as marked, general seasonal sales).
        Never invent codes, links or dates. Only use codes that appear verbatim in the email. For links use only the
        provided link ids. Interpret dates relative to the received date and timezone given.
        Reply with JSON only, no prose, matching exactly:
        {"is_promotional": bool, "is_subscription_confirmation": bool, "deals": [{
          "kind": "coupon|percent_off|amount_off|gift_card|free_shipping|bogo|freebie|sale|other",
          "title": "short headline e.g. 20% off sitewide", "description": "one sentence",
          "code": string|null, "percent_off": number|null, "amount_off": number|null, "currency": "ISO code"|null,
          "link_id": "L1"|null, "expires_at": "YYYY-MM-DDTHH:MM" local time|null,
          "is_exclusive": bool, "exclusivity_reason": "short reason", "confidence": 0.0-1.0 }]}
        If the email has no offers, return an empty deals array. Transactional emails (receipts, shipping) have no deals.
    """.trimIndent()

    data class Prompt(val user: String, val linkIds: Map<String, String>)

    fun buildPrompt(input: EmailInput, content: ParsedContent, maxChars: Int): Prompt {
        val unsub = LinkClassifier.unsubscribeUrls(input.listUnsubscribe)
        val links = content.links
            .filter { LinkClassifier.classify(it.url, it.text, unsub).let { k -> k == LinkClassifier.Kind.CTA || k == LinkClassifier.Kind.CONTENT } }
            .distinctBy { it.url }
            .take(25)
        val ids = links.mapIndexed { i, l -> "L${i + 1}" to l.url }.toMap()
        val received = input.receivedAt.atZone(input.zone)
        val user = buildString {
            appendLine("Received: ${received.format(DateTimeFormatter.ofPattern("EEEE yyyy-MM-dd HH:mm"))} (${input.zone.id})")
            appendLine("From: ${input.fromName} <${input.fromAddress}>")
            appendLine("Subject: ${input.subject}")
            appendLine()
            appendLine("Links:")
            links.forEachIndexed { i, l -> appendLine("[L${i + 1}] ${l.text.take(80).ifBlank { "(image)" }}") }
            appendLine()
            appendLine("Body:")
            append(content.text.take(maxChars))
        }
        return Prompt(user, ids)
    }

    /** Parses model output defensively: strips <think> blocks and ``` fences, then reads the first JSON object. */
    fun parse(raw: String, prompt: Prompt, input: EmailInput, content: ParsedContent): LlmResult {
        val obj = extractJson(raw) ?: throw LlmException("LLM did not return JSON")
        val haystack = (input.subject + "\n" + content.text).uppercase()
        val deals = (obj["deals"] as? JsonArray).orEmpty().mapNotNull { el ->
            val d = el as? JsonObject ?: return@mapNotNull null
            val kind = DealKind.fromDb(d.str("kind") ?: "other")
            // Hallucination guard: a code must literally appear in the email.
            val code = d.str("code")?.trim()?.takeIf { it.length in 3..30 && haystack.contains(it.uppercase()) }
            val title = d.str("title")?.take(120)?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val expires = d.str("expires_at")?.let { parseDate(it, input.zone) }
                ?.takeIf { it.isAfter(input.receivedAt.minus(Duration.ofHours(1))) && it.isBefore(input.receivedAt.plus(Duration.ofDays(400))) }
            val exclusive = d.bool("is_exclusive") ?: false
            DealCandidate(
                kind = if (kind == DealKind.OTHER && code != null) DealKind.COUPON else kind,
                title = title,
                description = d.str("description")?.take(300) ?: "",
                code = code,
                percentOff = d.num("percent_off")?.takeIf { it > 0 && it <= 100 },
                amountOff = d.num("amount_off")?.takeIf { it > 0 && it < 100_000 },
                currency = d.str("currency")?.take(8),
                url = d.str("link_id")?.let { prompt.linkIds[it.trim().removePrefix("[").removeSuffix("]")] },
                expiresAt = expires,
                isExclusive = exclusive,
                exclusivityScore = if (exclusive) 75 else 15,
                exclusivityReason = d.str("exclusivity_reason")?.take(200) ?: "",
                confidence = (d.num("confidence") ?: 0.6).coerceIn(0.05, 0.99),
            )
        }.distinctBy { (it.code ?: "") + "|" + it.title.lowercase() }
        return LlmResult(
            isPromotional = (obj["is_promotional"] as? JsonPrimitive)?.booleanOrNull ?: deals.isNotEmpty(),
            isConfirmation = (obj["is_subscription_confirmation"] as? JsonPrimitive)?.booleanOrNull ?: false,
            deals = deals,
        )
    }

    fun extractJson(raw: String): JsonObject? {
        var s = raw.replace(Regex("(?s)<think>.*?</think>"), "").trim()
        s = s.replace(Regex("^```(?:json)?\\s*", RegexOption.IGNORE_CASE), "").replace(Regex("```\\s*$"), "").trim()
        val start = s.indexOf('{')
        if (start < 0) return null
        // Walk to the matching closing brace (respecting strings) so trailing prose is ignored.
        var depth = 0
        var inStr = false
        var esc = false
        for (i in start until s.length) {
            val c = s[i]
            if (inStr) {
                if (esc) esc = false else if (c == '\\') esc = true else if (c == '"') inStr = false
                continue
            }
            when (c) {
                '"' -> inStr = true
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return runCatching { Json.parseToJsonElement(s.substring(start, i + 1)).jsonObject }.getOrNull()
                }
            }
        }
        return null
    }

    private fun parseDate(s: String, zone: ZoneId): Instant? {
        val t = s.trim()
        return runCatching { OffsetDateTime.parse(t).toInstant() }.getOrNull()
            ?: runCatching { LocalDateTime.parse(t.removeSuffix("Z")).atZone(zone).toInstant() }.getOrNull()
            ?: runCatching { LocalDate.parse(t.take(10)).atTime(23, 59, 59).atZone(zone).toInstant() }.getOrNull()
    }

    private fun JsonObject.str(k: String): String? = (this[k] as? JsonPrimitive)?.takeUnless { it is JsonNull }?.contentOrNull?.takeIf { it.isNotBlank() && it != "null" }
    private fun JsonObject.num(k: String): Double? = (this[k] as? JsonPrimitive)?.let { it.doubleOrNull ?: it.contentOrNull?.replace(Regex("[^0-9.]"), "")?.toDoubleOrNull() }
    private fun JsonObject.bool(k: String): Boolean? = (this[k] as? JsonPrimitive)?.booleanOrNull
    private fun JsonArray?.orEmpty(): List<JsonElement> = this ?: emptyList()
}
