package com.example.domain.model

object DrandiControlConfig {
  const val APP_ID = "3dc911de-2841-4e2f-babc-69f574f100ee"
  const val BASE_URL = "https://screenshot-perfect-replica-873.lovable.app"
  const val ENDPOINT = "$BASE_URL/api/public/android/$APP_ID"
  const val EVENTS_ENDPOINT = "$ENDPOINT/events"
  const val FOREGROUND_HEARTBEAT_INTERVAL_MS = 60_000L
  const val SSE_INITIAL_BACKOFF_MS = 1_500L
  const val SSE_MAX_BACKOFF_MS = 30_000L
  const val MIN_DEVICE_REF_LENGTH = 16
}

enum class DrandiDenialReason(val wireValue: String) {
  CHECKING("checking"),
  ALLOWED("allowed"),
  BLOCKED("blocked"),
  DISABLED("disabled"),
  INVALID_KEY("invalid_key"),
  INTEGRITY_REQUIRED("integrity_required"),
  UPDATE_REQUIRED("update_required"),
  NETWORK_ERROR("network_error");

  companion object {
    fun fromWire(raw: String?, allowed: Boolean): DrandiDenialReason {
      if (allowed) return ALLOWED
      return when (raw?.trim()?.lowercase()) {
        "allowed" -> BLOCKED
        "blocked" -> BLOCKED
        "disabled" -> DISABLED
        "invalid_key",
        "key_required",
        "requires_key" -> INVALID_KEY
        "integrity_required" -> INTEGRITY_REQUIRED
        "update_required" -> UPDATE_REQUIRED
        else -> NETWORK_ERROR
      }
    }
  }
}

data class DrandiUpdateInfo(
  val title: String,
  val description: String,
  val url: String?,
)

data class DrandiControlState(
  val isAllowed: Boolean = false,
  val reason: DrandiDenialReason = DrandiDenialReason.CHECKING,
  val adsEnabled: Boolean = false,
  val updateInfo: DrandiUpdateInfo? = null,
  val isSyncing: Boolean = false,
  val isKeySubmitting: Boolean = false,
  val keyErrorMessage: String? = null,
  val keySuccessMessage: String? = null,
  val isSseConnected: Boolean = false,
  val deviceId: String? = null,
  val deviceRefPreview: String = "",
  val hasDeviceToken: Boolean = false,
  val hasActivationKey: Boolean = false,
  val lastSyncEpochMs: Long = 0L,
)
