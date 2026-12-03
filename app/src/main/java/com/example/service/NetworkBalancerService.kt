package com.example.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.example.MainActivity
import com.example.R
import com.example.WiFiHubApplication
import com.example.domain.model.NetworkMetrics
import com.example.vpn.HubVpnService
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Always-on background foreground service that owns background lifecycle for ConnectionManager
 * auto-reconnection of saved Room profiles, and silently measures RSSI, link speed, latency,
 * packet loss, and jitter to apply fast DNS selection, keep-alives, and tunnel pacing.
 */
class NetworkBalancerService : Service() {

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private var loopJob: Job? = null
  private var lowLatencyLock: WifiManager.WifiLock? = null

  private val dnsCandidates = listOf("1.1.1.1", "94.140.14.14", "8.8.8.8")
  private val recentRtts = ArrayDeque<Long>(10)

  override fun onCreate() {
    super.onCreate()
    ensureChannel()
    val notification = buildNotification()
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
      startForeground(
        NOTIFICATION_ID,
        notification,
        ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
      )
    } else {
      startForeground(NOTIFICATION_ID, notification)
    }
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    val app = application as WiFiHubApplication
    if (app.container.connectionManager.activeNetwork.value == null) {
      stopSelf()
      return START_NOT_STICKY
    }
    if (loopJob == null) {
      loopJob = scope.launch { runOptimizationLoop() }
    }
    return START_NOT_STICKY
  }

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onDestroy() {
    releaseLowLatencyLock()
    loopJob?.cancel()
    scope.cancel()
    super.onDestroy()
  }

  private fun updateLowLatencyLock(wifiManager: WifiManager, shouldHold: Boolean) {
    try {
      if (shouldHold) {
        val lock =
          lowLatencyLock
            ?: wifiManager
              .createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "WiFiHub:LowLatency")
              .apply { setReferenceCounted(false) }
              .also { lowLatencyLock = it }
        if (!lock.isHeld) {
          lock.acquire()
        }
      } else {
        releaseLowLatencyLock()
      }
    } catch (_: Exception) {
    }
  }

  private fun releaseLowLatencyLock() {
    try {
      lowLatencyLock?.let { lock ->
        if (lock.isHeld) lock.release()
      }
    } catch (_: Exception) {
    }
    lowLatencyLock = null
  }

  private suspend fun runOptimizationLoop() {
    val app = application as WiFiHubApplication
    val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
    val connectivityManager =
      applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    val powerManager = applicationContext.getSystemService(Context.POWER_SERVICE) as PowerManager

    while (scope.isActive) {
      try {
        val activeNetwork = app.container.connectionManager.activeNetwork.value
        if (!wifiManager.isWifiEnabled || activeNetwork == null) {
          releaseLowLatencyLock()
          stopSelf()
          break
        }
        val caps = connectivityManager.getNetworkCapabilities(activeNetwork)
        val isWifiConnected =
          caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true

        if (isWifiConnected) {
          val isInteractive = powerManager.isInteractive
          updateLowLatencyLock(wifiManager, shouldHold = isInteractive)

          val wifiInfo = extractWifiInfo(caps, wifiManager)
          val rssi = wifiInfo?.rssi ?: -127
          val linkSpeed = wifiInfo?.linkSpeed ?: 0
          val freq = wifiInfo?.frequency ?: 0

          val (fastestDns, rttMs, lossPct) = probeFastestDns(activeNetwork)
          if (rttMs > 0L) {
            if (recentRtts.size >= 8) recentRtts.removeFirst()
            recentRtts.addLast(rttMs)
          }
          val jitterMs = computeJitter(recentRtts)

          app.container.settingsDataStore.setFastestDns(fastestDns)

          val metrics =
            NetworkMetrics(
              rssi = rssi,
              linkSpeedMbps = linkSpeed,
              frequencyMhz = freq,
              latencyMs = rttMs,
              jitterMs = jitterMs,
              packetLossPercent = lossPct,
              fastestDns = fastestDns,
            )
          HubVpnService.activeInstance?.updateMetrics(metrics)

          if (isInteractive) {
            sendKeepAlive(fastestDns, activeNetwork)
          }
        } else {
          releaseLowLatencyLock()
        }
      } catch (_: Exception) {
      }

      val sleepMs = if (powerManager.isInteractive) 8_000L else 20_000L
      delay(sleepMs)
    }
  }

  private fun extractWifiInfo(caps: NetworkCapabilities?, wifiManager: WifiManager): WifiInfo? {
    val transport = caps?.transportInfo as? WifiInfo
    if (transport != null) return transport
    @Suppress("DEPRECATION") return wifiManager.connectionInfo
  }

  private fun probeFastestDns(network: android.net.Network?): Triple<String, Long, Float> {
    var bestServer = "1.1.1.1"
    var bestRtt = Long.MAX_VALUE
    var attempts = 0
    var failures = 0

    val probeQuery =
      byteArrayOf(
        0x12,
        0x34,
        0x01,
        0x00,
        0x00,
        0x01,
        0x00,
        0x00,
        0x00,
        0x00,
        0x00,
        0x00,
        0x00,
        0x00,
        0x02,
        0x00,
        0x01,
      )

    for (dns in dnsCandidates) {
      attempts++
      var socket: DatagramSocket? = null
      try {
        socket = DatagramSocket()
        network?.let {
          try {
            it.bindSocket(socket)
          } catch (_: Exception) {
          }
        }
        socket.soTimeout = 500
        val startNs = System.nanoTime()
        val addr = InetAddress.getByName(dns)
        socket.send(DatagramPacket(probeQuery, probeQuery.size, addr, 53))
        val rx = ByteArray(512)
        socket.receive(DatagramPacket(rx, rx.size))
        val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
        if (elapsedMs < bestRtt) {
          bestRtt = elapsedMs
          bestServer = dns
        }
      } catch (_: Exception) {
        failures++
      } finally {
        try {
          socket?.close()
        } catch (_: Exception) {
        }
      }
    }

    val lossPct = if (attempts > 0) (failures * 100f / attempts) else 0f
    return Triple(bestServer, if (bestRtt == Long.MAX_VALUE) 0L else bestRtt, lossPct)
  }

  private fun computeJitter(rtts: ArrayDeque<Long>): Long {
    if (rtts.size < 2) return 0L
    var sumDiff = 0L
    for (i in 1 until rtts.size) {
      sumDiff += abs(rtts[i] - rtts[i - 1])
    }
    return sumDiff / (rtts.size - 1)
  }

  private fun sendKeepAlive(dnsIp: String, network: android.net.Network?) {
    var socket: DatagramSocket? = null
    try {
      socket = DatagramSocket()
      network?.let {
        try {
          it.bindSocket(socket)
        } catch (_: Exception) {
        }
      }
      socket.soTimeout = 400
      val addr = InetAddress.getByName(dnsIp)
      val packet = DatagramPacket(byteArrayOf(0), 1, addr, 53)
      socket.send(packet)
    } catch (_: Exception) {
    } finally {
      try {
        socket?.close()
      } catch (_: Exception) {
      }
    }
  }

  private fun ensureChannel() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      val manager = getSystemService(NotificationManager::class.java)
      val channel =
        NotificationChannel(
            CHANNEL_ID,
            getString(R.string.service_channel_name),
            NotificationManager.IMPORTANCE_MIN,
          )
          .apply { setShowBadge(false) }
      manager.createNotificationChannel(channel)
    }
  }

  private fun buildNotification(): Notification {
    val openIntent =
      PendingIntent.getActivity(
        this,
        0,
        Intent(this, MainActivity::class.java).apply {
          flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        },
        PendingIntent.FLAG_IMMUTABLE,
      )
    return NotificationCompat.Builder(this, CHANNEL_ID)
      .setSmallIcon(android.R.drawable.stat_notify_sync)
      .setContentTitle(getString(R.string.service_notification_title))
      .setContentText(getString(R.string.service_notification_text))
      .setOngoing(true)
      .setSilent(true)
      .setPriority(NotificationCompat.PRIORITY_MIN)
      .setContentIntent(openIntent)
      .build()
  }

  companion object {
    private const val CHANNEL_ID = "wifi_hub_balancer"
    private const val NOTIFICATION_ID = 1001

    fun ensureStarted(context: Context) {
      val intent = Intent(context, NetworkBalancerService::class.java)
      try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
          context.startForegroundService(intent)
        } else {
          context.startService(intent)
        }
      } catch (_: Exception) {
      }
    }

    fun stop(context: Context) {
      try {
        context.stopService(Intent(context, NetworkBalancerService::class.java))
      } catch (_: Exception) {
      }
    }
  }
}
