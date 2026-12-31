package ai.trusend.sdk.api

import ai.trusend.sdk.cut
import ai.trusend.sdk.encoded
import ai.trusend.sdk.home.AnswerFrame
import ai.trusend.sdk.home.Article
import ai.trusend.sdk.home.ArticlePage
import ai.trusend.sdk.home.HelpArticle
import ai.trusend.sdk.home.HelpCollection
import ai.trusend.sdk.loggedCode
import ai.trusend.sdk.objects
import ai.trusend.sdk.parseObject
import ai.trusend.sdk.text
import ai.trusend.sdk.triggers.Triggers
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSource
import org.json.JSONArray
import org.json.JSONObject

/** The version sent to the server, up to 64 characters. */
internal const val SDK_VERSION = "android-0.1.3"

/** REST refusal. HTTP codes are honest: the client tells final from "retry later". */
internal sealed class ApiException(message: String) : Exception(message, null, false, false) {
    /** 4xx except 429: retrying is useless. [reason] and [serverMessage] come from the response body. */
    data class Refused(val status: Int, val reason: String?, val serverMessage: String?) : ApiException("HTTP $status")

    /** 429. [retryAfter] is the seconds from the `Retry-After` header. */
    data class RateLimited(val retryAfter: Long?) : ApiException("rate limited")

    /** 5xx, network, unreadable response: retry after a pause. */
    data class Unavailable(val what: String) : ApiException(what)

    /**
     * The server disabled chat in this client (`client.supported: false`): version disabled or SDK not in the plan.
     * [reason] is passed as received; an unfamiliar reason is still a refusal.
     */
    data class Unsupported(val reason: String) : ApiException("unsupported")

    /** For the log: the status and the refusal code. The server's free text may echo what the visitor wrote. */
    val logged: String
        get() = when (this) {
            is Refused -> "HTTP $status, ${reason.loggedCode}"
            is RateLimited -> "rate limited"
            is Unavailable -> what
            is Unsupported -> "unsupported, ${reason.loggedCode}"
        }
}

/** Where a consent decision came from: the app's call or the chat's own banner. */
internal enum class ConsentSource { HOST_API, WIDGET_BANNER }

/**
 * The backend's public REST.
 *
 * @param origin `https://<app host>`: without it the organization's allowlist answers 403.
 * @param report see [ai.trusend.sdk.Log.report]. Any thread.
 */
internal class PublicApi(
    private val client: Call.Factory, private val origin: String, private val baseUrl: String = PRODUCTION, private val report: (String) -> Unit = {},
) {
    /** Returns a token; its `sub` equals [visitorId]. */
    suspend fun anonToken(appId: String, visitorId: String): String {
        val body = JSONObject().put("appId", appId).put("visitorId", visitorId).put("sdkVersion", SDK_VERSION)
        return post("/public/sdk/anon-token", body).text("token")?.takeIf { it.isNotEmpty() }
            ?: throw ApiException.Unavailable("no token in the response")
    }

    /**
     * Moves the anonymous visitor's conversations to the signed-in one. The short session token from the response is not
     * used: the socket is opened with the app's token.
     */
    suspend fun mergeAnonymous(appId: String, token: String, anonToken: String) {
        post("/public/sdk/session", JSONObject().put("appId", appId).put("token", token).put("anonToken", anonToken))
    }

    /** Always with `sdkVersion`: by it the server may refuse this client. An unknown `appId` is 200 with `success: false`. */
    suspend fun config(appId: String): OrgConfig {
        val url = "$baseUrl/public/sdk/config".toHttpUrl().newBuilder()
            .addQueryParameter("appId", appId).addQueryParameter("sdkVersion", SDK_VERSION).build()
        val response = send(Request.Builder().url(url).build())
        // The `client` key is checked before `config`: a refusal has no `config`.
        val support = response.optJSONObject("client")
        if (support?.opt("supported") == false) throw ApiException.Unsupported(support.text("reason") ?: "")
        val config = response.optJSONObject("config")
        if (response.opt("success") == false || config == null) throw ApiException.Refused(200, null, response.text("message"))
        return OrgConfig(config)
    }

    /**
     * Records the decision in the evidence log. The response is ignored, no retry: a lost record does not affect
     * storing `visitorId`.
     */
    suspend fun recordConsent(appId: String, visitorId: String?, decision: String, source: ConsentSource, consent: OrgConfig.Consent, at: Long) {
        val time = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.ROOT).apply { timeZone = TimeZone.getTimeZone("UTC") }
        // An extra key makes the server refuse the whole record.
        val body = JSONObject().put("appId", appId).put("visitorId", visitorId ?: JSONObject.NULL)
            .put("decision", decision).put("source", source.name).put("consentTextHash", OrgConfig.consentHash(consent.text))
            .put("privacyPolicyUrl", consent.privacyPolicyUrl).put("timestamp", time.format(Date(at)))
        try {
            post("/public/sdk/consent", body)
        } catch (_: ApiException) {
        }
    }

    /**
     * Texts by message id in, translations by message id out: a text already in [language] is absent.
     *
     * @throws ApiException.Refused also with 200: translation is off for the organization.
     */
    suspend fun translate(appId: String, token: String, chatId: Long, language: String, texts: Map<Long, String>): Map<Long, String> {
        val body = JSONObject().put("appId", appId).put("targetLang", language).put("chatId", chatId)
            .put("items", JSONArray(texts.map { (id, text) -> JSONObject().put("id", id.toString()).put("text", text) }))
        val response = post("/public/sdk/translate", body, token)
        if (response.opt("success") == false) throw ApiException.Refused(200, response.text("reason"), response.text("message"))
        return response.objects("items").mapNotNull { item -> item.text("id")?.toLongOrNull()?.let { id -> item.text("text")?.let { id to it } } }.toMap()
    }

    suspend fun triggers(appId: String): Triggers = Triggers.from(get("sdk/triggers", appId))

    /** For the trigger's statistics. The response is ignored, no retry. */
    suspend fun triggerEvent(appId: String, triggerId: Long, sessionId: String, event: String, deviceType: String) {
        val body = JSONObject().put("appId", appId).put("triggerId", triggerId).put("sessionId", sessionId).put("eventType", event).put("deviceType", deviceType)
        try {
            post("/public/sdk/triggers/event", body)
        } catch (_: ApiException) {
        }
    }

    /**
     * Changes the push token of a known installation without a socket; `null` deletes the installation.
     *
     * The installation id in the body is the whole access: neither the visitor's token nor the app's origin goes along.
     */
    suspend fun deviceUpdate(appId: String, installationId: String, token: String?) {
        val body = JSONObject().put("appId", appId).put("installationId", installationId).put("token", token ?: JSONObject.NULL)
        send(Request.Builder().url("$baseUrl/public/sdk/device/update").post(body.encoded().toRequestBody(JSON)).build(), origin = null)
    }

    // region Help Center

    suspend fun collections(appId: String): List<HelpCollection> = get("knowledge/collections", appId).objects("collections").take(200).mapNotNull(HelpCollection::from)

    /** @throws ApiException.Refused also with 200: `INVALID_CURSOR` is an expired [cursor]. */
    suspend fun articles(appId: String, cursor: String?): ArticlePage = get("knowledge/articles", appId, "limit" to "20", "cursor" to cursor)
        .let { ArticlePage(it.objects("articles").mapNotNull(HelpArticle::from), it.text("nextCursor")?.takeIf(String::isNotEmpty)) }

    suspend fun search(appId: String, query: String): List<HelpArticle> =
        get("knowledge/search", appId, "query" to query.cut(255), "limit" to "20").objects("articles").mapNotNull(HelpArticle::from)

    /** @throws ApiException.Refused also with 200: there is no such article or it is not published. */
    suspend fun article(appId: String, slug: String): Article =
        get("knowledge/article", appId, "articleSlug" to slug).optJSONObject("article")?.let(Article::from) ?: throw ApiException.Unavailable("no article in the response")

    private suspend fun get(path: String, appId: String, vararg query: Pair<String, String?>): JSONObject {
        val url = "$baseUrl/public/$path".toHttpUrl().newBuilder().addQueryParameter("appId", appId)
        for ((name, value) in query) if (value != null) url.addQueryParameter(name, value)
        val response = send(Request.Builder().url(url.build()).build())
        if (response.opt("success") == false) throw ApiException.Refused(200, null, response.text("message"))
        return response
    }

    /** A view for the article's statistics. The response is ignored. */
    suspend fun articleViewed(appId: String, slug: String, visitorId: String) {
        try {
            post("/public/knowledge/article/view", JSONObject().put("appId", appId).put("articleSlug", slug).put("visitorId", visitorId))
        } catch (_: ApiException) {
        }
    }

    /** A repeated vote of the same visitor replaces the first one. */
    suspend fun rate(appId: String, slug: String, visitorId: String, isHelpful: Boolean, comment: String?) {
        val body = JSONObject().put("appId", appId).put("articleSlug", slug).put("helpful", isHelpful).put("visitorId", visitorId)
        if (comment != null) body.put("comment", comment.cut(4_000))
        post("/public/knowledge/article/feedback", body)
    }

    /**
     * An answer made of the published articles, frame by frame. A lost connection ends the flow without
     * [AnswerFrame.Done]; leaving the flow stops the generation.
     *
     * @throws ApiException.Refused the token was not accepted: nothing has been generated.
     */
    fun answer(appId: String, token: String, question: String, language: String): Flow<AnswerFrame> = callbackFlow {
        val body = JSONObject().put("appId", appId).put("query", question.cut(500)).put("locale", language)
        val request = Request.Builder().url("$baseUrl/public/knowledge/answer").header("Origin", origin).header("Accept", EVENTS).header("Authorization", "Bearer $token")
        val call = client.newCall(request.post(body.encoded().toRequestBody(JSON)).build())
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                close()
            }

            override fun onResponse(call: Call, response: Response) {
                val refusal = try {
                    response.use {
                        noteStatus(it, null)
                        when (it.code) {
                            200 -> frames(it.body.source()) { frame -> trySend(frame) }
                            401 -> return@use ApiException.Refused(401, null, null)
                            // The refusal is a frame too; the limit by address comes without a body.
                            else -> trySend(parseObject(start(it.body.source()))?.let(AnswerFrame::from) ?: AnswerFrame.Error("http_${it.code}", it.code == 429 || it.code >= 500))
                        }
                        null
                    }
                } catch (_: IOException) {
                    null
                }
                close(refusal)
            }
        })
        awaitClose { call.cancel() }
    }.buffer(Channel.UNLIMITED)

    /** A refusal is short: a longer body is not one. */
    private fun start(source: BufferedSource): String {
        source.request(MAX_REFUSAL)
        return source.buffer.readUtf8(minOf(source.buffer.size, MAX_REFUSAL))
    }

    private fun frames(source: BufferedSource, onFrame: (AnswerFrame) -> Unit) {
        while (true) {
            if (source.indexOf('\n'.code.toByte(), 0, MAX_BODY) < 0 && source.buffer.size >= MAX_BODY) return
            AnswerFrame.from(source.readUtf8Line() ?: return)?.let(onFrame)
        }
    }

    // endregion

    /** @param version changes with the picture, so a cached one is never stale. */
    fun avatarUrl(appId: String, userId: Long, version: Long): String = "$baseUrl/public/sdk/avatar/$userId".toHttpUrl().newBuilder()
        .addQueryParameter("appId", appId).addQueryParameter("v", version.toString()).build().toString()

    private suspend fun post(path: String, body: JSONObject, token: String? = null): JSONObject =
        send(Request.Builder().url("$baseUrl$path").apply { if (token != null) header("Authorization", "Bearer $token") }.post(body.encoded().toRequestBody(JSON)).build())

    private suspend fun send(request: Request, origin: String? = this.origin): JSONObject = suspendCancellableCoroutine { waiting ->
        val call = client.newCall(if (origin == null) request else request.newBuilder().header("Origin", origin).build())
        waiting.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = waiting.resumeWithException(unavailable(e))

            override fun onResponse(call: Call, response: Response) = waiting.resumeWith(
                runCatching {
                    try {
                        response.use(::read)
                    } catch (e: IOException) {
                        throw unavailable(e)
                    }
                },
            )
        })
    }

    private fun read(response: Response): JSONObject {
        val source = response.body.source()
        if (source.request(MAX_BODY + 1)) throw ApiException.Unavailable("response too large")
        // The edge's 429 comes without a body, so the body is optional.
        val json = parseObject(source.readUtf8()) ?: JSONObject()
        noteStatus(response, json.text("reason"))
        return when (response.code) {
            200 -> json
            429 -> throw ApiException.RateLimited(response.header("Retry-After")?.toLongOrNull()?.coerceIn(0, 86_400))
            in 400..499 -> throw ApiException.Refused(response.code, json.text("reason"), json.text("message"))
            else -> throw ApiException.Unavailable("HTTP ${response.code}")
        }
    }

    /**
     * Reports a server that failed or did not understand the SDK. Sign-in, access, an absent article and the rate limit are
     * ordinary answers. The path carries no ids; the query may, so it is left out.
     */
    private fun noteStatus(response: Response, reason: String?) {
        if (response.code < 400 || response.code in ORDINARY) return
        report("HTTP ${response.code} ${response.request.url.encodedPath}, ${reason.loggedCode}")
    }

    /** The class without the text: system error texts can contain addresses. */
    private fun unavailable(error: IOException) = ApiException.Unavailable(error.javaClass.simpleName)

    companion object {
        const val PRODUCTION = "https://api.trusend.ai"
        private const val MAX_BODY = 2L shl 20
        private const val MAX_REFUSAL = 4096L
        private val JSON = "application/json".toMediaType()
        private const val EVENTS = "text/event-stream"
        private val ORDINARY = setOf(401, 403, 404, 429)

        /** The SDK's own client: no cookies and no cache (OkHttp's defaults), a token never follows a redirect. */
        fun client(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS).writeTimeout(20, TimeUnit.SECONDS)
            .followRedirects(false).followSslRedirects(false)
            // The model may think for longer than an ordinary answer takes.
            .addInterceptor { chain -> (if (chain.request().header("Accept") == EVENTS) chain.withReadTimeout(60, TimeUnit.SECONDS) else chain).proceed(chain.request()) }
            .build()
    }
}
