package ai.trusend.sdk

import ai.trusend.sdk.api.SDK_VERSION
import ai.trusend.sdk.sync.AppContext
import java.io.IOException
import java.util.UUID
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject

/**
 * SDK failures sent to TruSend. A small sender of our own and not Sentry's SDK: that one takes over the crash handling of
 * the whole app and gets in the way of the app's own Sentry.
 *
 * A report says what failed, in which SDK version, on which OS and device model, for which organization. It never says who
 * the visitor is or what they wrote. A lost connection is not a failure. Crashes are not caught.
 */
internal class ErrorReports(private val send: (String) -> Unit) {
    private var isAllowed: Boolean? = null
    private val seen = HashSet<String>()
    private val waiting = ArrayList<String>()

    fun add(failure: String) {
        val goes = synchronized(this) {
            if (isAllowed == false || seen.size >= LIMIT || !seen.add(failure)) return
            if (isAllowed == null) waiting += failure
            isAllowed == true
        }
        if (goes) send(failure)
    }

    /** @param answer `null`: not known yet, failures wait in memory. Nothing leaves the device before a `true`. */
    fun allow(answer: Boolean?) {
        val ready = synchronized(this) {
            isAllowed = answer
            if (answer == null) return
            waiting.toList().also { waiting.clear() }
        }
        if (answer == true) ready.forEach(send)
    }

    companion object {
        /** Per launch, and every failure once: a broken server must not turn each phone into a stream of reports. */
        const val LIMIT = 20

        /** The key only lets reports in, it reads nothing: like the one in the web widget, it is public. */
        private const val PROJECT = "https://o4511914851762176.ingest.de.sentry.io/api/4512696972607568/envelope/"
        private const val KEY = "113d3a6ce86c49ce479650bd101e23cb"

        /** No retry: a lost report changes nothing for the visitor. */
        fun over(client: Call.Factory, appId: String, device: AppContext, isDebuggable: Boolean) = ErrorReports { failure ->
            client.newCall(request(failure, appId, device, isDebuggable)).enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) = Unit
                override fun onResponse(call: Call, response: Response) = response.close()
            })
        }

        fun request(failure: String, appId: String, device: AppContext, isDebuggable: Boolean): Request {
            val id = UUID.randomUUID().toString().replace("-", "")
            val version = SDK_VERSION.removePrefix("android-")
            val event = JSONObject()
                // Not "java": for a platform of its own the server may write down the sender's IP address. The empty place stops
                // it from working out the visitor's city by that address.
                .put("event_id", id).put("platform", "other").put("level", "error").put("logger", "ai.trusend.sdk").put("message", failure)
                .put("release", "trusend-android@$version").put("environment", if (isDebuggable) "development" else "production")
                .put("tags", JSONObject().put("app_id", appId)).put("user", JSONObject().put("geo", JSONObject()))
                .put(
                    "contexts",
                    JSONObject().put("os", JSONObject().put("name", "Android").put("version", device.osVersion))
                        .put("device", JSONObject().put("model", device.deviceModel)),
                )
                .put("sdk", JSONObject().put("name", "trusend.android").put("version", version).put("settings", JSONObject().put("infer_ip", "never")))
            return Request.Builder().url(PROJECT)
                .header("X-Sentry-Auth", "Sentry sentry_version=7, sentry_client=trusend-android/$version, sentry_key=$KEY")
                .post("{\"event_id\":\"$id\"}\n{\"type\":\"event\"}\n$event".toRequestBody("application/x-sentry-envelope".toMediaType())).build()
        }
    }
}
