@file:Suppress("DEPRECATION")

package com.example

import com.example.data.repository.WiFiRepository
import com.example.data.wifi.ConnectResultMapper
import com.example.data.wifi.SpecifierRawEvent
import com.example.domain.model.ConnectResult
import com.example.domain.model.SecurityType
import com.example.domain.model.WiFiBand
import com.example.vpn.BlocklistRepository
import com.example.vpn.DnsFilter
import com.example.vpn.IpPacket
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WiFiHubCoreTest {

  @Test
  fun ipv4UdpRoundTripParsesCorrectly() {
    val srcIp = byteArrayOf(10, 10, 10, 2)
    val dstIp = byteArrayOf(1, 1, 1, 1)
    val payload = byteArrayOf(1, 2, 3, 4, 5)
    val packet = IpPacket.buildUdpPacket(srcIp, 54321, dstIp, 53, payload)

    val parsedIp = IpPacket.parseIpv4(packet, packet.size)
    assertNotNull(parsedIp)
    assertEquals(IpPacket.PROTOCOL_UDP, parsedIp!!.protocol)
    assertArrayEquals(srcIp, parsedIp.srcIp)
    assertArrayEquals(dstIp, parsedIp.dstIp)

    val parsedUdp = IpPacket.parseUdp(packet, parsedIp)
    assertNotNull(parsedUdp)
    assertEquals(54321, parsedUdp!!.srcPort)
    assertEquals(53, parsedUdp.dstPort)
    assertEquals(5, parsedUdp.payloadLength)
  }

  @Test
  fun ipv4TcpRoundTripParsesFlagsAndSeq() {
    val srcIp = byteArrayOf(1, 1, 1, 1)
    val dstIp = byteArrayOf(10, 10, 10, 2)
    val packet =
      IpPacket.buildTcpPacket(
        srcIp = srcIp,
        srcPort = 443,
        dstIp = dstIp,
        dstPort = 51234,
        seqNum = 1000L,
        ackNum = 2000L,
        flags = IpPacket.TCP_SYN or IpPacket.TCP_ACK,
      )

    val parsedIp = IpPacket.parseIpv4(packet, packet.size)!!
    val parsedTcp = IpPacket.parseTcp(packet, parsedIp)!!
    assertEquals(443, parsedTcp.srcPort)
    assertEquals(51234, parsedTcp.dstPort)
    assertEquals(1000L, parsedTcp.seqNum)
    assertEquals(2000L, parsedTcp.ackNum)
    assertEquals(IpPacket.TCP_SYN or IpPacket.TCP_ACK, parsedTcp.flags)
  }

  @Test
  fun dnsQuestionParserAndBlockedResponseWork() {
    val query =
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
        3,
        'a'.code.toByte(),
        'd'.code.toByte(),
        's'.code.toByte(),
        11,
        'd'.code.toByte(),
        'o'.code.toByte(),
        'u'.code.toByte(),
        'b'.code.toByte(),
        'l'.code.toByte(),
        'e'.code.toByte(),
        'c'.code.toByte(),
        'l'.code.toByte(),
        'i'.code.toByte(),
        'c'.code.toByte(),
        'k'.code.toByte(),
        3,
        'n'.code.toByte(),
        'e'.code.toByte(),
        't'.code.toByte(),
        0,
        0x00,
        0x01,
        0x00,
        0x01,
      )
    val filter =
      DnsFilter(
        blocklistRepository = BlocklistRepository(object : android.content.ContextWrapper(null) {}),
        protectSocket = { true },
      )
    val q = filter.parseQuestion(query)
    assertNotNull(q)
    assertEquals("ads.doubleclick.net", q!!.qname)
    assertEquals(1, q.qtype)

    val resp = filter.buildBlockedResponse(query, q)
    assertEquals(0x12.toByte(), resp[0])
    assertEquals(0x34.toByte(), resp[1])
    assertEquals(1, resp[7].toInt() and 0xFF)
    assertTrue(resp.takeLast(4).all { it == 0.toByte() })
  }

  @Test
  fun wifiBandAndSecurityParsingAreAccurate() {
    assertEquals(WiFiBand.BAND_2_4_GHZ, WiFiBand.fromFrequencyMhz(2437))
    assertEquals(WiFiBand.BAND_5_GHZ, WiFiBand.fromFrequencyMhz(5180))
    assertEquals(WiFiBand.BAND_6_GHZ, WiFiBand.fromFrequencyMhz(5955))

    assertEquals(SecurityType.WPA3, WiFiRepository.parseSecurity("[RSN-SAE-CCMP][ESS]"))
    assertEquals(SecurityType.WPA2_WPA3, WiFiRepository.parseSecurity("[RSN-PSK+SAE-CCMP][ESS]"))
    assertEquals(SecurityType.WPA2, WiFiRepository.parseSecurity("[WPA2-PSK-CCMP][ESS]"))
    assertEquals(SecurityType.WPA, WiFiRepository.parseSecurity("[WPA-PSK-TKIP][ESS]"))
    assertEquals(
      SecurityType.WPA_WPA2,
      WiFiRepository.parseSecurity("[WPA-PSK-TKIP+CCMP][WPA2-PSK-TKIP+CCMP][ESS]"),
    )
    assertEquals(SecurityType.OWE, WiFiRepository.parseSecurity("[OWE][ESS]"))
    assertEquals(SecurityType.WEP, WiFiRepository.parseSecurity("[WEP][ESS]"))
    assertEquals(SecurityType.ENTERPRISE, WiFiRepository.parseSecurity("[WPA2-EAP-CCMP][ESS]"))
    assertEquals(
      SecurityType.WPA3_ENTERPRISE,
      WiFiRepository.parseSecurity("[RSN-EAP-CCMP][SUITE_B_192][ESS]"),
    )
    assertEquals(SecurityType.OPEN, WiFiRepository.parseSecurity("[ESS]"))
    assertEquals(SecurityType.UNKNOWN, WiFiRepository.parseSecurity(""))

    assertEquals(3, WiFiRepository.rssiToLevel(-50))
    assertEquals(2, WiFiRepository.rssiToLevel(-62))
    assertEquals(1, WiFiRepository.rssiToLevel(-74))
    assertEquals(0, WiFiRepository.rssiToLevel(-85))
  }

  @Test
  fun connectResultMapperMapsFailuresAndCancellations() {
    assertEquals(ConnectResult.Failed, ConnectResultMapper.map(SpecifierRawEvent.Unavailable))
    assertEquals(ConnectResult.Failed, ConnectResultMapper.map(SpecifierRawEvent.LostDuringConnect))
    assertEquals(ConnectResult.Failed, ConnectResultMapper.map(SpecifierRawEvent.Timeout))
    assertEquals(ConnectResult.Cancelled, ConnectResultMapper.map(SpecifierRawEvent.ExplicitCancel))
    assertEquals(
      ConnectResult.Cancelled,
      ConnectResultMapper.mapThrowable(CancellationException("cancelled")),
    )
    assertEquals(ConnectResult.Failed, ConnectResultMapper.mapThrowable(IllegalStateException("err")))
  }

  @Test
  fun keystoreCryptoHelperFallbackEncryptsAndDecrypts() {
    val tempDir = java.nio.file.Files.createTempDirectory("wh_crypto_test").toFile()
    try {
      val fakeContext =
        object : android.content.ContextWrapper(null) {
          override fun getApplicationContext(): android.content.Context = this

          override fun getFilesDir(): java.io.File = tempDir
        }
      com.example.data.local.KeystoreCryptoHelper.init(fakeContext)
      val encrypted = com.example.data.local.KeystoreCryptoHelper.encrypt("MySecretPass123!")
      assertNotNull(encrypted)
      val decrypted = com.example.data.local.KeystoreCryptoHelper.decrypt(encrypted)
      assertEquals("MySecretPass123!", decrypted)
    } finally {
      tempDir.deleteRecursively()
    }
  }

  @Test
  fun blocklistNormalizerAndDohBypassWork() {
    val repo = BlocklistRepository(object : android.content.ContextWrapper(null) {})
    assertEquals("graph.facebook.com", repo.normalizeDomain("graph.facebook.com/tr"))
    assertEquals("doubleclick.net", repo.normalizeDomain("0.0.0.0 *.doubleclick.net:443"))
    assertEquals("ads.youtube.com", repo.normalizeDomain("https://ads.youtube.com/pagead?id=1"))

    val filter = DnsFilter(repo) { true }
    filter.adBlockingEnabled = true
    assertTrue(filter.isBlockedDomain("dns.google"))
    assertTrue(filter.isBlockedDomain("mozilla.cloudflare-dns.com"))
  }

  @Test
  fun tlsSniAndHttpHostExtractorsWork() {
    val httpPayload = "GET /ads HTTP/1.1\r\nHost: ads.doubleclick.net:80\r\n\r\n".toByteArray()
    assertEquals(
      "ads.doubleclick.net",
      com.example.vpn.TunnelForwarder.extractHttpHost(httpPayload),
    )

    // Minimal valid TLS ClientHello with SNI = pagead2.googlesyndication.com
    val hostBytes = "pagead2.googlesyndication.com".toByteArray(Charsets.US_ASCII)
    val sniListLen = 3 + hostBytes.size
    val extPayloadLen = 2 + sniListLen
    val extensionsLen = 4 + extPayloadLen
    val clientHelloBodyLen = 2 + 32 + 1 + 2 + 2 + 1 + 1 + 2 + extensionsLen
    val totalLen = 5 + 4 + clientHelloBodyLen
    val buf = ByteArray(totalLen)
    buf[0] = 0x16 // Handshake
    buf[1] = 0x03
    buf[2] = 0x01
    buf[3] = (((4 + clientHelloBodyLen) ushr 8) and 0xFF).toByte()
    buf[4] = ((4 + clientHelloBodyLen) and 0xFF).toByte()
    buf[5] = 0x01 // ClientHello
    var p = 9 + 2 + 32
    buf[p++] = 0 // Session ID len = 0
    buf[p++] = 0; buf[p++] = 2 // Cipher suites len = 2
    buf[p++] = 0x13; buf[p++] = 0x01
    buf[p++] = 1; buf[p++] = 0 // Compression methods len = 1
    buf[p++] = ((extensionsLen ushr 8) and 0xFF).toByte()
    buf[p++] = (extensionsLen and 0xFF).toByte()
    buf[p++] = 0; buf[p++] = 0 // server_name extension (0x0000)
    buf[p++] = ((extPayloadLen ushr 8) and 0xFF).toByte()
    buf[p++] = (extPayloadLen and 0xFF).toByte()
    buf[p++] = ((sniListLen ushr 8) and 0xFF).toByte()
    buf[p++] = (sniListLen and 0xFF).toByte()
    buf[p++] = 0 // host_name type
    buf[p++] = ((hostBytes.size ushr 8) and 0xFF).toByte()
    buf[p++] = (hostBytes.size and 0xFF).toByte()
    System.arraycopy(hostBytes, 0, buf, p, hostBytes.size)

    assertEquals(
      "pagead2.googlesyndication.com",
      com.example.vpn.TunnelForwarder.extractTlsSni(buf),
    )
  }

  @Test
  fun ipv6UdpAndTcpRstPacketsParseCleanly() {
    val srcIp = ByteArray(16).apply { this[0] = 0xFD.toByte(); this[15] = 2 }
    val dstIp = ByteArray(16).apply { this[0] = 0x20.toByte(); this[15] = 1 }
    val udpPkt = IpPacket.buildIpv6UdpPacket(srcIp, 53, dstIp, 51000, byteArrayOf(1, 2, 3))
    val parsedIp = IpPacket.parseIpv6(udpPkt, udpPkt.size)
    assertNotNull(parsedIp)
    val parsedUdp = IpPacket.parseIpv6Udp(udpPkt, parsedIp!!)
    assertNotNull(parsedUdp)
    assertEquals(53, parsedUdp!!.srcPort)
    assertEquals(51000, parsedUdp.dstPort)
    assertEquals(3, parsedUdp.payloadLength)

    val rstPkt = IpPacket.buildIpv6TcpRstPacket(dstIp, 443, srcIp, 52000, 10L, 20L)
    val parsedRstIp = IpPacket.parseIpv6(rstPkt, rstPkt.size)!!
    val parsedRstTcp = IpPacket.parseIpv6Tcp(rstPkt, parsedRstIp)!!
    assertEquals(443, parsedRstTcp.srcPort)
    assertEquals(52000, parsedRstTcp.dstPort)
    assertEquals(IpPacket.TCP_RST or IpPacket.TCP_ACK, parsedRstTcp.flags)
  }

  @Test
  fun tcpSynAckIncludesMssOptionAndProtectedDomainsStayAllowed() {
    val srcIp = byteArrayOf(1, 1, 1, 1)
    val dstIp = byteArrayOf(10, 10, 10, 2)
    val synAck = IpPacket.buildTcpSynAckPacket(srcIp, 443, dstIp, 51234, 100L, 200L, mss = 1460)
    val parsedIp = IpPacket.parseIpv4(synAck, synAck.size)!!
    val parsedTcp = IpPacket.parseTcp(synAck, parsedIp)!!
    assertEquals(24, parsedTcp.headerLen)
    assertEquals(IpPacket.TCP_SYN or IpPacket.TCP_ACK, parsedTcp.flags)
    assertEquals(0x02, synAck[40].toInt() and 0xFF)
    assertEquals(0x04, synAck[41].toInt() and 0xFF)
    assertEquals(1460, ((synAck[42].toInt() and 0xFF) shl 8) or (synAck[43].toInt() and 0xFF))

    val repo = BlocklistRepository(object : android.content.ContextWrapper(null) {})
    val filter = DnsFilter(repo) { true }
    filter.adBlockingEnabled = true
    assertFalse(filter.isBlockedDomain("connectivitycheck.gstatic.com"))
    assertFalse(filter.isBlockedDomain("rr1---sn-4g5e6nze.googlevideo.com"))
    assertFalse(filter.isBlockedDomain("youtubei.googleapis.com"))
  }

  @Test
  fun quicLongHeaderDetectionAndAlternatePortsWork() {
    val quicV1 = byteArrayOf(0xC0.toByte(), 0x00, 0x00, 0x00, 0x01, 0x08, 0x00)
    assertTrue(com.example.vpn.TunnelForwarder.isQuicPacket(quicV1, 0, quicV1.size))

    val nonQuic = byteArrayOf(0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07)
    assertFalse(com.example.vpn.TunnelForwarder.isQuicPacket(nonQuic, 0, nonQuic.size))

    val httpAlt = "GET /ad.js HTTP/1.1\r\nHost: ads.doubleclick.net:8080\r\n\r\n".toByteArray()
    assertEquals(
      "ads.doubleclick.net",
      com.example.vpn.TunnelForwarder.extractHostHeaderOrSni(httpAlt, 8080),
    )
  }

  @Test
  fun hotspotConfigValidationAndSecurityParsingWork() {
    assertEquals(
      com.example.domain.model.HotspotSecurityType.OPEN,
      com.example.domain.model.HotspotSecurityType.fromName("OPEN"),
    )
    assertEquals(
      com.example.domain.model.HotspotSecurityType.PASSWORD,
      com.example.domain.model.HotspotSecurityType.fromName("PASSWORD"),
    )
    assertEquals(
      com.example.domain.model.HotspotSecurityType.PASSWORD,
      com.example.domain.model.HotspotSecurityType.fromName("UNKNOWN"),
    )

    assertEquals(
      null,
      com.example.data.wifi.HotspotManager.validateConfig(
        ssid = "Wi-Fi Hub",
        securityType = com.example.domain.model.HotspotSecurityType.OPEN,
        password = "",
      ),
    )
    assertEquals(
      null,
      com.example.data.wifi.HotspotManager.validateConfig(
        ssid = "MyHotspot",
        securityType = com.example.domain.model.HotspotSecurityType.PASSWORD,
        password = "12345678",
      ),
    )
    assertEquals(
      com.example.domain.model.HotspotErrorType.SSID_REQUIRED,
      com.example.data.wifi.HotspotManager.validateConfig(
        ssid = "   ",
        securityType = com.example.domain.model.HotspotSecurityType.OPEN,
        password = "",
      ),
    )
    assertEquals(
      com.example.domain.model.HotspotErrorType.SSID_REQUIRED,
      com.example.data.wifi.HotspotManager.validateConfig(
        ssid = "A".repeat(33),
        securityType = com.example.domain.model.HotspotSecurityType.OPEN,
        password = "",
      ),
    )
    assertEquals(
      com.example.domain.model.HotspotErrorType.PASSWORD_TOO_SHORT,
      com.example.data.wifi.HotspotManager.validateConfig(
        ssid = "Wi-Fi Hub",
        securityType = com.example.domain.model.HotspotSecurityType.PASSWORD,
        password = "short",
      ),
    )
    assertEquals(
      com.example.domain.model.HotspotErrorType.PASSWORD_TOO_SHORT,
      com.example.data.wifi.HotspotManager.validateConfig(
        ssid = "Wi-Fi Hub",
        securityType = com.example.domain.model.HotspotSecurityType.PASSWORD,
        password = "P".repeat(64),
      ),
    )
    assertEquals(
      "DIRECT-WH-MyShare",
      com.example.data.wifi.HotspotManager.formatP2pNetworkName("MyShare"),
    )
    assertEquals(
      "DIRECT-AB-Custom",
      com.example.data.wifi.HotspotManager.formatP2pNetworkName("DIRECT-AB-Custom"),
    )
    assertTrue(
      com.example.data.wifi.HotspotManager.formatP2pNetworkName("A".repeat(40))
        .toByteArray(Charsets.UTF_8)
        .size <= 32
    )
  }

  @Test
  fun drandiControlConfigStateAndSecurityHelpersWorkCorrectly() {
    assertEquals(
      "3dc911de-2841-4e2f-babc-69f574f100ee",
      com.example.domain.model.DrandiControlConfig.APP_ID,
    )
    assertEquals(
      "https://screenshot-perfect-replica-873.lovable.app/api/public/android/3dc911de-2841-4e2f-babc-69f574f100ee",
      com.example.domain.model.DrandiControlConfig.ENDPOINT,
    )
    assertEquals(
      "https://screenshot-perfect-replica-873.lovable.app/api/public/android/3dc911de-2841-4e2f-babc-69f574f100ee/events",
      com.example.domain.model.DrandiControlConfig.EVENTS_ENDPOINT,
    )
    assertEquals(
      60_000L,
      com.example.domain.model.DrandiControlConfig.FOREGROUND_HEARTBEAT_INTERVAL_MS,
    )
    assertTrue(com.example.domain.model.DrandiControlConfig.MIN_DEVICE_REF_LENGTH >= 16)

    // Default UI state must be fail-closed
    val initialState = com.example.domain.model.DrandiControlState()
    assertFalse(initialState.isAllowed)
    assertEquals(
      com.example.domain.model.DrandiDenialReason.CHECKING,
      initialState.reason,
    )

    // DrandiControl client enforces HTTPS baseUrl
    val client =
      tn.drandi.control.DrandiControl(
        com.example.domain.model.DrandiControlConfig.BASE_URL,
        com.example.domain.model.DrandiControlConfig.APP_ID,
      )
    assertEquals(com.example.domain.model.DrandiControlConfig.ENDPOINT, client.endpoint)
    assertEquals(com.example.domain.model.DrandiControlConfig.EVENTS_ENDPOINT, client.eventsEndpoint)
    client.close()

    var rejectedHttp = false
    try {
      tn.drandi.control.DrandiControl("http://insecure.example.com", "app-1")
    } catch (_: IllegalArgumentException) {
      rejectedHttp = true
    }
    assertTrue(rejectedHttp)

    // Wire reason mapping fails closed when allowed=false
    assertEquals(
      com.example.domain.model.DrandiDenialReason.ALLOWED,
      com.example.domain.model.DrandiDenialReason.fromWire("allowed", allowed = true),
    )
    assertEquals(
      com.example.domain.model.DrandiDenialReason.BLOCKED,
      com.example.domain.model.DrandiDenialReason.fromWire("allowed", allowed = false),
    )
    assertEquals(
      com.example.domain.model.DrandiDenialReason.BLOCKED,
      com.example.domain.model.DrandiDenialReason.fromWire("blocked", allowed = false),
    )
    assertEquals(
      com.example.domain.model.DrandiDenialReason.DISABLED,
      com.example.domain.model.DrandiDenialReason.fromWire("disabled", allowed = false),
    )
    assertEquals(
      com.example.domain.model.DrandiDenialReason.INVALID_KEY,
      com.example.domain.model.DrandiDenialReason.fromWire("invalid_key", allowed = false),
    )
    assertEquals(
      com.example.domain.model.DrandiDenialReason.INTEGRITY_REQUIRED,
      com.example.domain.model.DrandiDenialReason.fromWire("integrity_required", allowed = false),
    )
    assertEquals(
      com.example.domain.model.DrandiDenialReason.UPDATE_REQUIRED,
      com.example.domain.model.DrandiDenialReason.fromWire("update_required", allowed = false),
    )
    assertEquals(
      com.example.domain.model.DrandiDenialReason.NETWORK_ERROR,
      com.example.domain.model.DrandiDenialReason.fromWire(null, allowed = false),
    )

    // Update URL sanitizer allows only HTTPS with non-blank host
    assertEquals(
      "https://example.com/update.apk",
      com.example.data.control.DrandiControlManager.sanitizeHttpsUrl("https://example.com/update.apk"),
    )
    assertEquals(
      null,
      com.example.data.control.DrandiControlManager.sanitizeHttpsUrl("http://example.com/update.apk"),
    )
    assertEquals(
      null,
      com.example.data.control.DrandiControlManager.sanitizeHttpsUrl("javascript:alert(1)"),
    )
    assertEquals(
      "abcdef…123456",
      com.example.data.control.DrandiControlManager.formatDeviceRefPreview("abcdef000000123456"),
    )
  }
}
