package com.example.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.example.MainActivity
import com.example.R
import com.example.WiFiHubApplication
import com.example.domain.model.NetworkMetrics
import java.net.Inet4Address
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class HubVpnService : VpnService() {

  private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private var tunInterface: ParcelFileDescriptor? = null
  private var forwarder: TunnelForwarder? = null
  private var dnsFilter: DnsFilter? = null
  private val trafficBalancer = TrafficBalancer()
  private var observationJob: Job? = null
  @Volatile private var isStopping = false

  override fun onCreate() {
    super.onCreate()
    activeInstance = this
    ensureNotificationChannel()
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    val app = application as WiFiHubApplication
    when (intent?.action) {
      ACTION_STOP -> {
        stopFromController()
        return START_NOT_STICKY
      }
      ACTION_ROTATE_IDENTITY -> {
        rotateIdentityFromController()
        return START_NOT_STICKY
      }
      ACTION_UPDATE_UNDERLYING -> {
        val network: Network? =
          if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(EXTRA_UNDERLYING_NETWORK, Network::class.java)
          } else {
            @Suppress("DEPRECATION") intent.getParcelableExtra(EXTRA_UNDERLYING_NETWORK)
          } ?: app.container.connectionManager.activeNetwork.value
        applyUnderlyingNetwork(network)
        return START_NOT_STICKY
      }
      else -> {
        isStopping = false
        if (VpnService.prepare(this) != null || !startForegroundCompat()) {
          stopFromController()
          return START_NOT_STICKY
        }
        val explicitNetwork: Network? =
          if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra(EXTRA_UNDERLYING_NETWORK, Network::class.java)
          } else {
            @Suppress("DEPRECATION") intent?.getParcelableExtra(EXTRA_UNDERLYING_NETWORK)
          }
        serviceScope.launch {
          app.container.blocklistRepository.ensureLoaded()
          val adBlockerOn = app.container.settingsDataStore.adBlockerEnabled.first()
          if (!adBlockerOn || isStopping) {
            stopFromController()
            return@launch
          }
          val octet = app.container.settingsDataStore.tunnelVirtualOctet.first()
          val fastestDns = app.container.settingsDataStore.fastestDns.first()
          val underlying = explicitNetwork ?: app.container.connectionManager.activeNetwork.value
          startTunnel(octet, underlying, adBlockerOn = true, fastestDns = fastestDns)
          observePreferences(app)
        }
        return START_NOT_STICKY
      }
    }
  }

  private fun startForegroundCompat(): Boolean {
    val notification = buildNotification()
    return try {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        startForeground(
          NOTIFICATION_ID,
          notification,
          ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED,
        )
      } else {
        startForeground(NOTIFICATION_ID, notification)
      }
      true
    } catch (_: Exception) {
      false
    }
  }

  private fun rotateIdentityFromController() {
    if (isStopping) return
    val app = application as WiFiHubApplication
    serviceScope.launch {
      if (!app.container.settingsDataStore.adBlockerEnabled.first() || isStopping) {
        stopFromController()
        return@launch
      }
      val octet = app.container.settingsDataStore.tunnelVirtualOctet.first()
      val fastestDns = app.container.settingsDataStore.fastestDns.first()
      val underlying = app.container.connectionManager.activeNetwork.value
      restartTunnelWithOctet(octet, underlying, adBlockerOn = true, fastestDns = fastestDns)
    }
  }

  @Synchronized
  private fun stopFromController() {
    isStopping = true
    observationJob?.cancel()
    observationJob = null
    stopTunnel()
    try {
      ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
    } catch (_: Exception) {
    }
    stopSelf()
  }

  override fun onRevoke() {
    val app = application as WiFiHubApplication
    serviceScope.launch {
      app.container.settingsDataStore.setVpnConsentRequested(false)
      app.container.settingsDataStore.setAdBlockerEnabled(false)
    }
    stopFromController()
    super.onRevoke()
  }

  override fun onDestroy() {
    if (activeInstance === this) {
      activeInstance = null
    }
    isStopping = true
    observationJob?.cancel()
    observationJob = null
    stopTunnel()
    try {
      ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
    } catch (_: Exception) {
    }
    serviceScope.cancel()
    super.onDestroy()
  }

  fun updateMetrics(metrics: NetworkMetrics) {
    trafficBalancer.updateMetrics(metrics)
    dnsFilter?.upstreamDns = metrics.fastestDns
  }

  private fun observePreferences(app: WiFiHubApplication) {
    if (observationJob != null) return
    observationJob =
      serviceScope.launch {
        launch {
          app.container.settingsDataStore.adBlockerEnabled.collect { adBlockerOn ->
            dnsFilter?.adBlockingEnabled = adBlockerOn
            if (!adBlockerOn) {
              stopFromController()
            }
          }
        }
        launch {
          app.container.settingsDataStore.fastestDns.collect { dns ->
            dnsFilter?.upstreamDns = dns
          }
        }
        launch {
          app.container.connectionManager.activeNetwork.collect { net ->
            if (tunInterface != null && !isStopping) {
              applyUnderlyingNetwork(net)
            }
          }
        }
      }
  }

  private fun applyUnderlyingNetwork(network: Network?) {
    setUnderlyingNetworks(network?.let { arrayOf(it) })
    dnsFilter?.dhcpDnsServers = extractDhcpDns(network)
  }

  private fun extractDhcpDns(network: Network?): List<String> {
    if (network == null) return emptyList()
    return try {
      val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
      val lp = cm.getLinkProperties(network) ?: return emptyList()
      lp.dnsServers.filterIsInstance<Inet4Address>().mapNotNull { it.hostAddress }.distinct()
    } catch (_: Exception) {
      emptyList()
    }
  }

  @Synchronized
  private fun startTunnel(
    virtualOctet: Int,
    underlyingNetwork: Network?,
    adBlockerOn: Boolean,
    fastestDns: String,
  ) {
    if (isStopping) return
    if (tunInterface != null) {
      applyUnderlyingNetwork(underlyingNetwork)
      return
    }
    val app = application as WiFiHubApplication
    val localDns =
      DnsFilter(app.container.blocklistRepository) { sock -> protectAndBind(sock) }
    localDns.adBlockingEnabled = adBlockerOn
    localDns.upstreamDns = fastestDns
    localDns.dhcpDnsServers = extractDhcpDns(underlyingNetwork)
    dnsFilter = localDns

    val safeOctet = virtualOctet.coerceIn(10, 240)
    val builder =
      Builder()
        .setSession("Wi-Fi Hub")
        .setMtu(1500)
        .addAddress("10.10.$safeOctet.2", 32)
        .addRoute("0.0.0.0", 0)
        .addAddress("fd00:10:10::$safeOctet", 128)
        .addRoute("::", 0)
        .addDnsServer("10.10.$safeOctet.1")

    try {
      builder.addDisallowedApplication(packageName)
    } catch (_: Exception) {
    }

    if (underlyingNetwork != null) {
      builder.setUnderlyingNetworks(arrayOf(underlyingNetwork))
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
      builder.setMetered(false)
    }

    val pfd = builder.establish() ?: return
    tunInterface = pfd
    val tunnel = TunnelForwarder(this, localDns, trafficBalancer)
    forwarder = tunnel
    tunnel.start(pfd.fileDescriptor)
  }

  private fun protectAndBind(socket: java.net.DatagramSocket): Boolean {
    if (!protect(socket)) return false
    val app = application as WiFiHubApplication
    app.container.connectionManager.activeNetwork.value?.let { net ->
      try {
        net.bindSocket(socket)
      } catch (_: Exception) {
      }
    }
    return true
  }

  @Synchronized
  private fun restartTunnelWithOctet(
    newOctet: Int,
    underlyingNetwork: Network?,
    adBlockerOn: Boolean,
    fastestDns: String,
  ) {
    if (isStopping) return
    forwarder?.resetSessions()
    stopTunnel()
    startTunnel(newOctet, underlyingNetwork, adBlockerOn, fastestDns)
  }

  @Synchronized
  private fun stopTunnel() {
    forwarder?.stop()
    forwarder = null
    try {
      tunInterface?.close()
    } catch (_: Exception) {
    }
    tunInterface = null
  }

  private fun ensureNotificationChannel() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      val manager = getSystemService(NotificationManager::class.java)
      val channel =
        NotificationChannel(
            CHANNEL_ID,
            getString(R.string.vpn_channel_name),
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
      .setSmallIcon(android.R.drawable.stat_sys_warning)
      .setContentTitle(getString(R.string.service_notification_title))
      .setContentText(getString(R.string.vpn_notification_text))
      .setOngoing(true)
      .setSilent(true)
      .setPriority(NotificationCompat.PRIORITY_MIN)
      .setContentIntent(openIntent)
      .build()
  }

  companion object {
    private const val CHANNEL_ID = "wifi_hub_vpn"
    private const val NOTIFICATION_ID = 2002

    const val ACTION_START = "com.example.vpn.ACTION_START"
    const val ACTION_STOP = "com.example.vpn.ACTION_STOP"
    const val ACTION_ROTATE_IDENTITY = "com.example.vpn.ACTION_ROTATE_IDENTITY"
    const val ACTION_UPDATE_UNDERLYING = "com.example.vpn.ACTION_UPDATE_UNDERLYING"
    const val EXTRA_UNDERLYING_NETWORK = "extra_underlying_network"

    @Volatile var activeInstance: HubVpnService? = null

    fun start(context: Context, underlyingNetwork: Network? = null) {
      val intent =
        Intent(context, HubVpnService::class.java).apply {
          action = ACTION_START
          putExtra(EXTRA_UNDERLYING_NETWORK, underlyingNetwork)
        }
      try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
          context.startForegroundService(intent)
        } else {
          context.startService(intent)
        }
      } catch (_: Exception) {
      }
    }

    fun updateUnderlyingNetwork(context: Context, network: Network?) {
      val instance = activeInstance
      if (instance != null && !instance.isStopping) {
        instance.applyUnderlyingNetwork(network)
      }
    }

    fun stop(context: Context) {
      val instance = activeInstance
      if (instance != null) {
        instance.stopFromController()
      }
      try {
        context.stopService(Intent(context, HubVpnService::class.java))
      } catch (_: Exception) {
      }
    }

    fun rotateIdentity(context: Context) {
      activeInstance?.rotateIdentityFromController()
    }
  }
}
