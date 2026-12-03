package com.example.data.control

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import com.example.data.preferences.SettingsDataStore
import com.example.domain.model.DrandiControlConfig
import com.example.domain.model.DrandiControlState
import com.example.domain.model.DrandiDenialReason
import com.example.domain.model.DrandiUpdateInfo
import java.net.URL
import kotlin.coroutines.resume
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import tn.drandi.control.DrandiControl

class DrandiControlManager(
  private val appContext: Context,
  private val settingsDataStore: SettingsDataStore,
  private val onStopAppServices: suspend () -> Unit,
) {
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val syncMutex = Mutex()
  private val connectivityManager =
    appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

  private val client =
    DrandiControl(
      baseUrl = DrandiControlConfig.BASE_URL,
      appId = DrandiControlConfig.APP_ID,
    )

  private val _state = MutableStateFlow(DrandiControlState())
  val state: StateFlow<DrandiControlState> = _state.asStateFlow()

  private val initialSyncDone = CompletableDeferred<Unit>()

  @Volatile private var started = false
  @Volatile private var isForegroundActive = true
  @Volatile private var cachedToken: String? = null
  @Volatile private var sseReconnectAttempt = 0
  @Volatile private var networkCallbackRegistered = false
  @Volatile private var lastSyncAttemptMonoMs = 0L

  private var heartbeatJob: Job? = null
  private var sseReconnectJob: Job? = null

  private val networkCallback =
    object : ConnectivityManager.NetworkCallback() {
      override fun onAvailable(network: Network) {
        if (isForegroundActive && !_state.value.isAllowed && _state.value.reason == DrandiDenialReason.NETWORK_ERROR) {
          sseReconnectAttempt = 0
          triggerSync(showLoading = false)
        } else if (isForegroundActive && _state.value.isAllowed && !_state.value.isSseConnected) {
          sseReconnectAttempt = 0
          triggerSync(showLoading = false)
        }
      }

      override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
        if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) && isForegroundActive) {
          val cur = _state.value
          if ((!cur.isAllowed && cur.reason == DrandiDenialReason.NETWORK_ERROR) || (cur.isAllowed && !cur.isSseConnected)) {
            triggerSync(showLoading = false)
          }
        }
      }

      override fun onLost(network: Network) {
        if (isForegroundActive && !hasValidatedInternet()) {
          scope.launch {
            applyFailClosed(
              reason = DrandiDenialReason.NETWORK_ERROR,
              adsEnabled = false,
              updateInfo = null,
            )
          }
        }
      }
    }

  fun start() {
    if (started) return
    started = true
    registerNetworkMonitor()
    scope.launch {
      try {
        val deviceRef = settingsDataStore.getOrCreateDrandiDeviceRef()
        val storedToken = settingsDataStore.getDrandiDeviceToken()
        val storedDeviceId = settingsDataStore.getDrandiDeviceId()
        val storedKey = settingsDataStore.getDrandiActivationKey()
        cachedToken = storedToken
        updateStateOnMain { cur ->
          cur.copy(
            deviceId = storedDeviceId,
            deviceRefPreview = formatDeviceRefPreview(deviceRef),
            hasDeviceToken = !storedToken.isNullOrBlank(),
            hasActivationKey = !storedKey.isNullOrBlank(),
          )
        }
        syncWithPostInternal(overrideKey = null, saveKeyOnAllow = false, showLoading = false)
      } finally {
        initialSyncDone.complete(Unit)
      }
      if (isForegroundActive) {
        startForegroundHeartbeatLoop()
      }
    }
  }

  suspend fun awaitInitialSync(timeoutMs: Long = 2_500L) {
    start()
    withTimeoutOrNull(timeoutMs) { initialSyncDone.await() }
  }

  fun setForegroundActive(active: Boolean) {
    isForegroundActive = active
    if (active) {
      sseReconnectAttempt = 0
      startForegroundHeartbeatLoop()
      val elapsedSinceLastSync = (System.nanoTime() / 1_000_000L) - lastSyncAttemptMonoMs
      if (elapsedSinceLastSync >= 2_500L) {
        triggerSync(showLoading = false)
      }
    } else {
      heartbeatJob?.cancel()
      heartbeatJob = null
      sseReconnectJob?.cancel()
      sseReconnectJob = null
      client.close()
      scope.launch {
        updateStateOnMain { it.copy(isSseConnected = false, isSyncing = false) }
      }
    }
  }

  fun triggerSync(showLoading: Boolean = false) {
    scope.launch {
      val token = cachedToken ?: settingsDataStore.getDrandiDeviceToken()
      if (token.isNullOrBlank()) {
        syncWithPostInternal(overrideKey = null, saveKeyOnAllow = false, showLoading = showLoading)
      } else {
        fetchPolicyInternal(token, startSse = true, showLoading = showLoading)
      }
    }
  }

  fun submitActivationKey(rawKey: String, clearSavedIfEmpty: Boolean = false) {
    val cleanKey = rawKey.trim()
    if (cleanKey.isEmpty() && !clearSavedIfEmpty) return
    scope.launch {
      updateStateOnMain {
        it.copy(
          isKeySubmitting = true,
          keyErrorMessage = null,
          keySuccessMessage = null,
        )
      }
      try {
        if (cleanKey.isEmpty() && clearSavedIfEmpty) {
          settingsDataStore.saveDrandiActivationKey(null)
          updateStateOnMain { it.copy(hasActivationKey = false) }
        }
        syncWithPostInternal(
          overrideKey = cleanKey,
          saveKeyOnAllow = cleanKey.isNotEmpty(),
          showLoading = false,
        )
      } finally {
        updateStateOnMain { it.copy(isKeySubmitting = false) }
      }
    }
  }

  fun clearActivationKey() {
    scope.launch {
      updateStateOnMain {
        it.copy(
          isKeySubmitting = true,
          keyErrorMessage = null,
          keySuccessMessage = null,
        )
      }
      try {
        settingsDataStore.saveDrandiActivationKey(null)
        updateStateOnMain { it.copy(hasActivationKey = false) }
        syncWithPostInternal(overrideKey = "", saveKeyOnAllow = false, showLoading = false)
      } finally {
        updateStateOnMain { it.copy(isKeySubmitting = false) }
      }
    }
  }

  private fun startForegroundHeartbeatLoop() {
    heartbeatJob?.cancel()
    heartbeatJob =
      scope.launch {
        while (isActive && isForegroundActive) {
          delay(DrandiControlConfig.FOREGROUND_HEARTBEAT_INTERVAL_MS)
          if (!isForegroundActive) break
          syncWithPostInternal(overrideKey = null, saveKeyOnAllow = false, showLoading = false)
        }
      }
  }

  private suspend fun syncWithPostInternal(
    overrideKey: String?,
    saveKeyOnAllow: Boolean,
    showLoading: Boolean,
  ) {
    var shouldStartSse = false
    syncMutex.withLock {
      lastSyncAttemptMonoMs = System.nanoTime() / 1_000_000L
      if (showLoading) {
        updateStateOnMain { it.copy(isSyncing = true) }
      }
      val deviceRef = settingsDataStore.getOrCreateDrandiDeviceRef()
      val storedToken = cachedToken ?: settingsDataStore.getDrandiDeviceToken()
      val activeKey = overrideKey ?: settingsDataStore.getDrandiActivationKey().orEmpty()
      val model = deviceModelName()

      val response = awaitPostVerify(deviceRef, model, activeKey, storedToken)
      if (response == null) {
        applyFailClosed(
          reason = DrandiDenialReason.NETWORK_ERROR,
          adsEnabled = false,
          updateInfo = null,
          keyErr = null,
        )
        scheduleSseReconnectLocked()
        return
      }

      val (httpCode, json) = response
      if (json == null) {
        applyFailClosed(
          reason = DrandiDenialReason.NETWORK_ERROR,
          adsEnabled = false,
          updateInfo = null,
          keyErr = null,
        )
        scheduleSseReconnectLocked()
        return
      }

      persistCredentialsIfPresent(json)
      val policy = parsePolicy(httpCode, json)

      if (policy.allowed) {
        if (saveKeyOnAllow && !overrideKey.isNullOrBlank()) {
          settingsDataStore.saveDrandiActivationKey(overrideKey)
        }
        applyAllowedState(
          adsEnabled = policy.adsEnabled,
          hasActivationKey = !settingsDataStore.getDrandiActivationKey().isNullOrBlank(),
          showKeySuccess = saveKeyOnAllow && !overrideKey.isNullOrBlank(),
        )
        shouldStartSse = true
      } else {
        if (policy.reason == DrandiDenialReason.INVALID_KEY && overrideKey == null && activeKey.isNotEmpty()) {
          settingsDataStore.saveDrandiActivationKey(null)
        }
        val keyErr =
          if (policy.reason == DrandiDenialReason.INVALID_KEY && saveKeyOnAllow) {
            policy.serverMessage ?: ""
          } else {
            null
          }
        applyFailClosed(
          reason = policy.reason,
          adsEnabled = policy.adsEnabled,
          updateInfo = policy.updateInfo,
          keyErr = keyErr,
        )
        shouldStartSse = !cachedToken.isNullOrBlank()
      }
    }

    if (shouldStartSse) {
      ensureSseListeningIfReady()
    }
  }

  private suspend fun fetchPolicyInternal(
    token: String,
    startSse: Boolean = true,
    showLoading: Boolean = false,
  ) {
    var shouldStartSse = false
    syncMutex.withLock {
      lastSyncAttemptMonoMs = System.nanoTime() / 1_000_000L
      if (showLoading) {
        updateStateOnMain { it.copy(isSyncing = true) }
      }
      val response = awaitGetPolicy(token)
      if (response == null) {
        applyFailClosed(
          reason = DrandiDenialReason.NETWORK_ERROR,
          adsEnabled = false,
          updateInfo = null,
        )
        return
      }

      val (httpCode, json) = response
      if (json == null) {
        applyFailClosed(
          reason = DrandiDenialReason.NETWORK_ERROR,
          adsEnabled = false,
          updateInfo = null,
        )
        return
      }

      persistCredentialsIfPresent(json)
      val policy = parsePolicy(httpCode, json)
      if (policy.allowed) {
        applyAllowedState(
          adsEnabled = policy.adsEnabled,
          hasActivationKey = !settingsDataStore.getDrandiActivationKey().isNullOrBlank(),
          showKeySuccess = false,
        )
        shouldStartSse = startSse
      } else {
        if (policy.reason == DrandiDenialReason.INVALID_KEY) {
          settingsDataStore.saveDrandiActivationKey(null)
        }
        applyFailClosed(
          reason = policy.reason,
          adsEnabled = policy.adsEnabled,
          updateInfo = policy.updateInfo,
        )
        shouldStartSse = startSse && !cachedToken.isNullOrBlank()
      }
    }

    if (shouldStartSse) {
      ensureSseListeningIfReady()
    }
  }

  private fun ensureSseListeningIfReady() {
    if (!isForegroundActive) return
    val token = cachedToken ?: return
    if (_state.value.isSseConnected) return

    sseReconnectJob?.cancel()
    sseReconnectJob = null

    client.listenStream(
      token = token,
      onOpen = {
        sseReconnectAttempt = 0
        scope.launch {
          updateStateOnMain { it.copy(isSseConnected = true) }
        }
      },
      onEventJson = { _, json ->
        sseReconnectAttempt = 0
        scope.launch {
          val policyJson =
            when {
              json.has("allowed") -> json
              json.optJSONObject("policy")?.has("allowed") == true -> json.optJSONObject("policy")
              else -> null
            }
          if (policyJson != null) {
            applyImmediateSsePolicy(policyJson)
          } else {
            val activeToken = cachedToken ?: settingsDataStore.getDrandiDeviceToken()
            if (!activeToken.isNullOrBlank()) {
              fetchPolicyInternal(activeToken, startSse = false, showLoading = false)
            } else {
              syncWithPostInternal(overrideKey = null, saveKeyOnAllow = false, showLoading = false)
            }
          }
        }
      },
      onRefreshSignal = {
        sseReconnectAttempt = 0
        triggerSync(showLoading = false)
      },
      onClosedOrFailed = { httpCode, _ ->
        scope.launch {
          updateStateOnMain { it.copy(isSseConnected = false) }
          if (!isForegroundActive) return@launch
          if (httpCode == 401) {
            cachedToken = null
            settingsDataStore.saveDrandiDeviceToken(null)
          }
          // Reconnect quietly with exponential backoff without flipping isSyncing on the UI
          scheduleSseReconnectLocked()
        }
      },
    )
  }

  private suspend fun applyImmediateSsePolicy(json: JSONObject) {
    syncMutex.withLock {
      persistCredentialsIfPresent(json)
      val policy = parsePolicy(httpCode = 200, json = json)
      if (policy.allowed) {
        applyAllowedState(
          adsEnabled = policy.adsEnabled,
          hasActivationKey = !settingsDataStore.getDrandiActivationKey().isNullOrBlank(),
          showKeySuccess = false,
        )
      } else {
        if (policy.reason == DrandiDenialReason.INVALID_KEY) {
          settingsDataStore.saveDrandiActivationKey(null)
        }
        applyFailClosed(
          reason = policy.reason,
          adsEnabled = policy.adsEnabled,
          updateInfo = policy.updateInfo,
        )
      }
    }
  }

  private fun scheduleSseReconnectLocked() {
    if (!isForegroundActive) return
    if (sseReconnectJob?.isActive == true) return
    val attempt = sseReconnectAttempt.coerceAtMost(5)
    val delayMs =
      (DrandiControlConfig.SSE_INITIAL_BACKOFF_MS shl attempt)
        .coerceAtMost(DrandiControlConfig.SSE_MAX_BACKOFF_MS)
    sseReconnectAttempt = (attempt + 1).coerceAtMost(5)

    sseReconnectJob =
      scope.launch {
        delay(delayMs)
        if (!isForegroundActive) return@launch
        val token = cachedToken ?: settingsDataStore.getDrandiDeviceToken()
        if (token.isNullOrBlank()) {
          syncWithPostInternal(overrideKey = null, saveKeyOnAllow = false, showLoading = false)
        } else {
          fetchPolicyInternal(token, startSse = false, showLoading = false)
          ensureSseListeningIfReady()
        }
      }
  }

  private suspend fun persistCredentialsIfPresent(json: JSONObject) {
    val returnedDeviceId =
      json.optString("device_id").ifBlank { json.optString("deviceId") }.trim()
    val returnedToken =
      json.optString("token").ifBlank { json.optString("device_token") }.trim()

    if (returnedDeviceId.isNotEmpty()) {
      settingsDataStore.saveDrandiDeviceId(returnedDeviceId)
    }
    if (returnedToken.isNotEmpty()) {
      cachedToken = returnedToken
      settingsDataStore.saveDrandiDeviceToken(returnedToken)
    }

    val currentDeviceId = returnedDeviceId.ifEmpty { settingsDataStore.getDrandiDeviceId().orEmpty() }
    val hasToken = !cachedToken.isNullOrBlank() || !settingsDataStore.getDrandiDeviceToken().isNullOrBlank()
    updateStateOnMain { cur ->
      cur.copy(
        deviceId = currentDeviceId.takeIf { it.isNotBlank() },
        hasDeviceToken = hasToken,
      )
    }
  }

  private suspend fun applyAllowedState(
    adsEnabled: Boolean,
    hasActivationKey: Boolean,
    showKeySuccess: Boolean,
  ) {
    val now = System.currentTimeMillis()
    updateStateOnMain { cur ->
      cur.copy(
        isAllowed = true,
        reason = DrandiDenialReason.ALLOWED,
        adsEnabled = adsEnabled,
        updateInfo = null,
        isSyncing = false,
        keyErrorMessage = null,
        keySuccessMessage = if (showKeySuccess) "" else cur.keySuccessMessage,
        hasActivationKey = hasActivationKey,
        lastSyncEpochMs = now,
      )
    }
  }

  private suspend fun applyFailClosed(
    reason: DrandiDenialReason,
    adsEnabled: Boolean,
    updateInfo: DrandiUpdateInfo?,
    keyErr: String? = null,
  ) {
    val hasKey = !settingsDataStore.getDrandiActivationKey().isNullOrBlank()
    val now = System.currentTimeMillis()
    updateStateOnMain { cur ->
      cur.copy(
        isAllowed = false,
        reason = reason,
        adsEnabled = adsEnabled,
        updateInfo = updateInfo,
        isSyncing = false,
        keyErrorMessage = keyErr,
        keySuccessMessage = null,
        hasActivationKey = hasKey,
        lastSyncEpochMs = now,
      )
    }
    withContext(Dispatchers.Main.immediate) {
      onStopAppServices()
    }
  }

  private suspend fun updateStateOnMain(transform: (DrandiControlState) -> DrandiControlState) {
    withContext(Dispatchers.Main.immediate) {
      _state.value = transform(_state.value)
    }
  }

  private suspend fun awaitPostVerify(
    deviceRef: String,
    model: String,
    key: String,
    token: String?,
  ): Pair<Int, JSONObject?>? =
    suspendCancellableCoroutine { cont ->
      client.verifyDetailed(
        deviceRef = deviceRef,
        model = model,
        key = key,
        token = token,
        onResponse = { code, json ->
          if (cont.isActive) cont.resume(code to json)
        },
        onFailure = {
          if (cont.isActive) cont.resume(null)
        },
      )
    }

  private suspend fun awaitGetPolicy(token: String): Pair<Int, JSONObject?>? =
    suspendCancellableCoroutine { cont ->
      client.fetchPolicy(
        token = token,
        onResponse = { code, json ->
          if (cont.isActive) cont.resume(code to json)
        },
        onFailure = {
          if (cont.isActive) cont.resume(null)
        },
      )
    }

  private fun registerNetworkMonitor() {
    if (networkCallbackRegistered) return
    networkCallbackRegistered = true
    runCatching {
      val request =
        NetworkRequest.Builder()
          .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
          .build()
      connectivityManager.registerNetworkCallback(request, networkCallback)
    }
  }

  private fun hasValidatedInternet(): Boolean {
    val active = connectivityManager.activeNetwork ?: return false
    val caps = connectivityManager.getNetworkCapabilities(active) ?: return false
    return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
  }

  private fun deviceModelName(): String {
    val manufacturer = Build.MANUFACTURER.orEmpty().trim()
    val model = Build.MODEL.orEmpty().trim()
    return when {
      model.isEmpty() -> manufacturer.ifEmpty { "Android" }
      manufacturer.isEmpty() || model.startsWith(manufacturer, ignoreCase = true) -> model
      else -> "$manufacturer $model"
    }
  }

  internal data class ParsedPolicy(
    val allowed: Boolean,
    val reason: DrandiDenialReason,
    val adsEnabled: Boolean,
    val updateInfo: DrandiUpdateInfo?,
    val serverMessage: String?,
  )

  companion object {
    internal fun parsePolicy(httpCode: Int, json: JSONObject): ParsedPolicy {
      val hasAllowedField = json.has("allowed")
      val allowed = hasAllowedField && json.optBoolean("allowed", false) && (httpCode in 200..299)
      val rawReason = json.optString("reason")
      val reason = DrandiDenialReason.fromWire(rawReason, allowed)
      val ads = if (allowed) json.optBoolean("ads", false) else false
      val updateObj = json.optJSONObject("update")
      val updateInfo =
        if (updateObj != null && !json.isNull("update")) {
          DrandiUpdateInfo(
            title = updateObj.optString("title").trim(),
            description = updateObj.optString("description").trim(),
            url = sanitizeHttpsUrl(updateObj.optString("url")),
          )
        } else {
          null
        }
      val msg = json.optString("message").ifBlank { json.optString("error") }.takeIf { it.isNotBlank() }
      return ParsedPolicy(
        allowed = allowed,
        reason = reason,
        adsEnabled = ads,
        updateInfo = updateInfo,
        serverMessage = msg,
      )
    }

    internal fun sanitizeHttpsUrl(raw: String?): String? {
      val trimmed = raw?.trim().orEmpty()
      if (trimmed.isEmpty()) return null
      return try {
        val u = URL(trimmed)
        if (u.protocol.equals("https", ignoreCase = true) && !u.host.isNullOrBlank()) trimmed else null
      } catch (_: Exception) {
        null
      }
    }

    internal fun formatDeviceRefPreview(deviceRef: String): String {
      val clean = deviceRef.trim()
      if (clean.length <= 12) return clean
      return "${clean.take(6)}…${clean.takeLast(6)}"
    }
  }
}
