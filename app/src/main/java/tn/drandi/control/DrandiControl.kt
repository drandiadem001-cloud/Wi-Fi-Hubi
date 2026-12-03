package tn.drandi.control

import java.io.IOException
import java.net.URL
import java.util.concurrent.TimeUnit
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.sse.EventSource
import okhttp3.sse.EventSourceListener
import okhttp3.sse.EventSources
import org.json.JSONObject

/**
 * Drandi-TN Control Center Android Client.
 * Require HTTPS. Store device tokens using Android Keystore-backed encrypted storage.
 */
class DrandiControl(private val baseUrl: String, private val appId: String) {

  init {
    val parsed = URL(baseUrl.trimEnd('/'))
    require(parsed.protocol.equals("https", ignoreCase = true) && !parsed.host.isNullOrBlank()) {
      "DrandiControl requires a valid HTTPS baseUrl"
    }
    require(appId.isNotBlank()) { "DrandiControl requires a non-blank appId" }
  }

  private val client =
    OkHttpClient.Builder()
      .connectTimeout(10, TimeUnit.SECONDS)
      .readTimeout(10, TimeUnit.SECONDS)
      .writeTimeout(10, TimeUnit.SECONDS)
      .build()

  private val sseClient =
    client.newBuilder()
      .readTimeout(0, TimeUnit.MILLISECONDS)
      .retryOnConnectionFailure(true)
      .build()

  private val sseFactory = EventSources.createFactory(sseClient)

  @Volatile private var events: EventSource? = null

  val endpoint: String
    get() = "${baseUrl.trimEnd('/')}/api/public/android/$appId"

  val eventsEndpoint: String
    get() = "$endpoint/events"

  fun verify(
    deviceRef: String,
    model: String,
    key: String,
    token: String?,
    onResult: (JSONObject) -> Unit,
    onDenied: () -> Unit,
  ) {
    verifyDetailed(
      deviceRef = deviceRef,
      model = model,
      key = key,
      token = token,
      onResponse = { code, json ->
        if (code in 200..299 && json != null) {
          onResult(json)
        } else {
          onDenied()
        }
      },
      onFailure = { onDenied() },
    )
  }

  fun verifyDetailed(
    deviceRef: String,
    model: String,
    key: String,
    token: String?,
    onResponse: (httpCode: Int, json: JSONObject?) -> Unit,
    onFailure: (Throwable?) -> Unit,
  ) {
    val payload =
      JSONObject()
        .put("device_ref", deviceRef)
        .put("model", model)
        .put("key", key)
    val builder =
      Request.Builder()
        .url(endpoint)
        .header("Accept", "application/json")
        .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
    val cleanToken = token?.trim()?.takeIf { it.isNotEmpty() }
    if (cleanToken != null) {
      builder.header("Authorization", "Bearer $cleanToken")
    }
    client.newCall(builder.build()).enqueue(
      object : Callback {
        override fun onFailure(call: Call, e: IOException) {
          onFailure(e)
        }

        override fun onResponse(call: Call, response: Response) {
          response.use { res ->
            val raw = runCatching { res.body?.string().orEmpty() }.getOrDefault("")
            val json = raw.takeIf { it.isNotBlank() }?.let { runCatching { JSONObject(it) }.getOrNull() }
            onResponse(res.code, json)
          }
        }
      }
    )
  }

  fun fetchPolicy(
    token: String,
    onResponse: (httpCode: Int, json: JSONObject?) -> Unit,
    onFailure: (Throwable?) -> Unit,
  ) {
    val cleanToken = token.trim()
    if (cleanToken.isEmpty()) {
      onFailure(IllegalStateException("Missing device token"))
      return
    }
    val request =
      Request.Builder()
        .url(endpoint)
        .header("Accept", "application/json")
        .header("Authorization", "Bearer $cleanToken")
        .get()
        .build()
    client.newCall(request).enqueue(
      object : Callback {
        override fun onFailure(call: Call, e: IOException) {
          onFailure(e)
        }

        override fun onResponse(call: Call, response: Response) {
          response.use { res ->
            val raw = runCatching { res.body?.string().orEmpty() }.getOrDefault("")
            val json = raw.takeIf { it.isNotBlank() }?.let { runCatching { JSONObject(it) }.getOrNull() }
            onResponse(res.code, json)
          }
        }
      }
    )
  }

  fun listen(
    token: String,
    onResult: (JSONObject) -> Unit,
    onDenied: () -> Unit,
  ) {
    listenStream(
      token = token,
      onOpen = {},
      onEventJson = { _, json -> onResult(json) },
      onRefreshSignal = {},
      onClosedOrFailed = { _, _ -> onDenied() },
    )
  }

  fun listenStream(
    token: String,
    onOpen: () -> Unit,
    onEventJson: (eventType: String?, json: JSONObject) -> Unit,
    onRefreshSignal: (eventType: String?) -> Unit,
    onClosedOrFailed: (httpCode: Int?, error: Throwable?) -> Unit,
  ): EventSource? {
    val cleanToken = token.trim()
    if (cleanToken.isEmpty()) return null
    events?.cancel()
    val request =
      Request.Builder()
        .url(eventsEndpoint)
        .header("Accept", "text/event-stream")
        .header("Cache-Control", "no-cache")
        .header("Authorization", "Bearer $cleanToken")
        .build()
    lateinit var created: EventSource
    created =
      sseFactory.newEventSource(
        request,
        object : EventSourceListener() {
          override fun onOpen(eventSource: EventSource, response: Response) {
            if (events === eventSource) {
              onOpen()
            }
          }

          override fun onEvent(
            eventSource: EventSource,
            id: String?,
            type: String?,
            data: String,
          ) {
            if (events !== eventSource) return
            val eventName = type?.trim()?.lowercase()
            if (eventName in IGNORED_EVENT_TYPES) return
            val trimmed = data.trim()
            if (trimmed.isEmpty() || trimmed.equals("ping", ignoreCase = true) || trimmed == ":") {
              return
            }
            val parsed = runCatching { JSONObject(trimmed) }.getOrNull()
            if (parsed != null) {
              onEventJson(eventName, parsed)
            } else {
              onRefreshSignal(eventName)
            }
          }

          override fun onFailure(
            eventSource: EventSource,
            t: Throwable?,
            response: Response?,
          ) {
            val code = response?.code
            response?.close()
            if (events === eventSource) {
              events = null
              onClosedOrFailed(code, t)
            }
          }

          override fun onClosed(eventSource: EventSource) {
            if (events === eventSource) {
              events = null
              onClosedOrFailed(null, null)
            }
          }
        },
      )
    events = created
    return created
  }

  fun close() {
    val current = events
    events = null
    current?.cancel()
  }

  companion object {
    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    private val IGNORED_EVENT_TYPES = setOf("ping", "keepalive", "keep-alive", "heartbeat")
  }
}
