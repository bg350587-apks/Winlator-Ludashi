package com.winlator.cmod.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.util.Log
import com.winlator.cmod.container.Container
import com.winlator.cmod.xenvironment.ImageFs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Automatic internet sharing for Samsung Galaxy S25+ (Wi-Fi, 5G, DeX Ethernet, Tailscale VPN,
 * Android Private DNS Automatic). Strictly read-only on Android network settings: never alters
 * Android DNS, VPN, or system network preferences.
 */
class NetworkShareManager(
    private val context: Context,
    private val imageFs: ImageFs,
    private val container: Container?
) {

    enum class TransportKind(val label: String) {
        WIFI("Wi-Fi"),
        CELLULAR_5G("5G"),
        ETHERNET("Ethernet"),
        OFFLINE("Offline")
    }

    data class NetworkStatus(
        val transport: TransportKind = TransportKind.OFFLINE,
        val connected: Boolean = false,
        val vpnActive: Boolean = false,
        val tailscaleActive: Boolean = false,
        val tailscaleIp: String? = null,
        val privateDnsActive: Boolean = false,
        val privateDnsHost: String? = null,
        val dnsServers: List<String> = emptyList(),
        val searchDomains: List<String> = emptyList(),
        val proxyAddress: String? = null,
        val localDnsForwarderActive: Boolean = false
    ) {
        val trayLabel: String
            get() = when {
                !connected -> "Offline"
                tailscaleActive -> "${transport.label} + Tailscale"
                vpnActive -> "${transport.label} + VPN"
                else -> transport.label
            }
    }

    data class NetworkTestResult(
        val dnsOk: Boolean,
        val dnsDetail: String,
        val httpsOk: Boolean,
        val httpsDetail: String,
        val vpnDetail: String,
        val latencyMs: Long
    ) {
        val allPassed: Boolean get() = dnsOk && httpsOk
    }

    companion object {
        private const val TAG = "NetworkShareManager"
        const val LOCAL_DNS_PORT = 5353
        private const val TAILSCALE_MAGIC_DNS = "100.100.100.100"
    }

    private val _status = MutableStateFlow(NetworkStatus())
    val status: StateFlow<NetworkStatus> = _status.asStateFlow()

    private val running = AtomicBoolean(false)
    private val dnsRunning = AtomicBoolean(false)
    private val executor: ExecutorService = Executors.newCachedThreadPool()
    private var dnsSocket: DatagramSocket? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        syncNow()
        registerNetworkCallback()
        startLocalDnsForwarder()
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        unregisterNetworkCallback()
        stopLocalDnsForwarder()
        executor.shutdownNow()
    }

    fun syncNow(): NetworkStatus {
        val cm = context.getSystemService(ConnectivityManager::class.java)
            ?: return _status.value

        val allNetworks = runCatching { cm.allNetworks }.getOrDefault(emptyArray())
        val activeNetwork = cm.activeNetwork
        val activeCaps = activeNetwork?.let { cm.getNetworkCapabilities(it) }

        var vpnActive = false
        var tailscaleActive = false
        var tailscaleIp: String? = null
        var transport = TransportKind.OFFLINE
        var privateDnsActive = false
        var privateDnsHost: String? = null
        var proxyAddress: String? = null
        val dnsList = LinkedHashSet<String>()
        val domainsList = LinkedHashSet<String>()

        // Inspect all active networks so we catch both underlying Wi-Fi/5G and Tailscale VPN
        val candidates = LinkedHashSet<Network>()
        if (activeNetwork != null) candidates.add(activeNetwork)
        candidates.addAll(allNetworks)

        for (net in candidates) {
            val caps = cm.getNetworkCapabilities(net) ?: continue
            val lp = cm.getLinkProperties(net) ?: continue

            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                vpnActive = true
                for (la in lp.linkAddresses) {
                    val host = la.address?.hostAddress ?: continue
                    if (isTailscaleAddress(host)) {
                        tailscaleActive = true
                        tailscaleIp = host
                    }
                }
                if (lp.domains?.contains("ts.net", ignoreCase = true) == true) {
                    tailscaleActive = true
                }
            } else {
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) {
                    transport = TransportKind.ETHERNET
                } else if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && transport == TransportKind.OFFLINE) {
                    transport = TransportKind.WIFI
                } else if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) && transport == TransportKind.OFFLINE) {
                    transport = TransportKind.CELLULAR_5G
                }
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && lp.isPrivateDnsActive) {
                privateDnsActive = true
                if (!lp.privateDnsServerName.isNullOrBlank()) {
                    privateDnsHost = lp.privateDnsServerName
                }
            }

            lp.domains?.split(",", " ", ";")?.forEach { d ->
                val clean = d.trim()
                if (clean.isNotEmpty()) domainsList.add(clean)
            }

            for (dns in lp.dnsServers) {
                val addr = dns.hostAddress ?: continue
                if (addr == TAILSCALE_MAGIC_DNS) tailscaleActive = true
                dnsList.add(addr)
            }

            if (proxyAddress == null && lp.httpProxy != null) {
                val hp = lp.httpProxy!!
                if (!hp.host.isNullOrBlank() && hp.port > 0) {
                    proxyAddress = "${hp.host}:${hp.port}"
                }
            }
        }

        val connected = transport != TransportKind.OFFLINE ||
            (activeCaps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true)

        if (tailscaleActive && !dnsList.contains(TAILSCALE_MAGIC_DNS)) {
            val reordered = LinkedHashSet<String>()
            reordered.add(TAILSCALE_MAGIC_DNS)
            reordered.addAll(dnsList)
            dnsList.clear()
            dnsList.addAll(reordered)
        }
        if (dnsList.isEmpty()) {
            dnsList.add("1.1.1.1")
            dnsList.add("8.8.8.8")
        }

        val updated = NetworkStatus(
            transport = transport,
            connected = connected,
            vpnActive = vpnActive,
            tailscaleActive = tailscaleActive,
            tailscaleIp = tailscaleIp,
            privateDnsActive = privateDnsActive,
            privateDnsHost = privateDnsHost,
            dnsServers = dnsList.toList(),
            searchDomains = domainsList.toList(),
            proxyAddress = proxyAddress,
            localDnsForwarderActive = dnsRunning.get()
        )
        _status.value = updated

        writeWineNetworkFiles(updated)
        return updated
    }

    /**
     * Returns the best primary DNS string for ANDROID_RESOLV_DNS.
     */
    fun primaryDnsForEnv(): String {
        val st = _status.value
        return st.dnsServers.firstOrNull { !it.contains(":") }
            ?: st.dnsServers.firstOrNull()
            ?: "1.1.1.1"
    }

    /**
     * One-tap diagnostic run from Quick Settings testing DNS, HTTPS, and Tailscale/VPN.
     */
    fun runNetworkTest(onResult: (NetworkTestResult) -> Unit) {
        executor.execute {
            val t0 = System.currentTimeMillis()
            val st = syncNow()

            // 1. DNS test via Android resolver (respects Private DNS & Tailscale MagicDNS)
            var dnsOk = false
            var dnsDetail = "Resolution failed"
            try {
                val addrs = InetAddress.getAllByName("cloudflare.com")
                if (addrs.isNotEmpty()) {
                    dnsOk = true
                    dnsDetail = "OK (${addrs[0].hostAddress})"
                }
            } catch (t: Throwable) {
                dnsDetail = "Failed: ${t.message}"
            }

            // 2. HTTPS connectivity test
            var httpsOk = false
            var httpsDetail = "HTTPS unreachable"
            try {
                val conn = (URL("https://www.google.com/generate_204").openConnection() as HttpURLConnection).apply {
                    connectTimeout = 4000
                    readTimeout = 4000
                    instanceFollowRedirects = false
                }
                val code = conn.responseCode
                conn.disconnect()
                httpsOk = code in 200..399
                httpsDetail = if (httpsOk) "OK (HTTP $code)" else "HTTP $code"
            } catch (t: Throwable) {
                httpsDetail = "Failed: ${t.message}"
            }

            // 3. VPN / Tailscale status
            val vpnDetail = when {
                st.tailscaleActive -> "Tailscale active (${st.tailscaleIp ?: "MagicDNS"})"
                st.vpnActive -> "VPN tunnel active"
                else -> "Direct (${st.transport.label})"
            }

            val elapsed = System.currentTimeMillis() - t0
            onResult(
                NetworkTestResult(
                    dnsOk = dnsOk,
                    dnsDetail = dnsDetail,
                    httpsOk = httpsOk,
                    httpsDetail = httpsDetail,
                    vpnDetail = vpnDetail,
                    latencyMs = elapsed
                )
            )
        }
    }

    private fun writeWineNetworkFiles(st: NetworkStatus) {
        try {
            val resolvContent = buildString {
                append("# Auto-generated by Winlator 11 NetworkShareManager\n")
                if (st.searchDomains.isNotEmpty()) {
                    append("search ").append(st.searchDomains.joinToString(" ")).append("\n")
                }
                for (dns in st.dnsServers) {
                    append("nameserver ").append(dns).append("\n")
                }
                append("options timeout:2 attempts:2\n")
            }

            val rootDir = imageFs.rootDir
            val etcResolv = File(rootDir, "etc/resolv.conf")
            val usrEtcResolv = File(rootDir, "usr/etc/resolv.conf")
            etcResolv.parentFile?.mkdirs()
            usrEtcResolv.parentFile?.mkdirs()
            FileUtils.writeString(etcResolv, resolvContent)
            FileUtils.writeString(usrEtcResolv, resolvContent)

            val hostsContent = buildString {
                append("127.0.0.1 localhost\n")
                append("::1 localhost ip6-localhost\n")
                if (!st.tailscaleIp.isNullOrBlank()) {
                    append("${st.tailscaleIp} s25-winlator11\n")
                }
            }
            val etcHosts = File(rootDir, "etc/hosts")
            val usrEtcHosts = File(rootDir, "usr/etc/hosts")
            FileUtils.writeString(etcHosts, hostsContent)
            FileUtils.writeString(usrEtcHosts, hostsContent)

            // Sync Android HTTP proxy into Wine registry Internet Settings
            if (container != null) {
                val userReg = File(container.rootDir, ".wine/user.reg")
                if (userReg.isFile) {
                    WineRegistryEditor(userReg).use { reg ->
                        val inetKey = "Software\\Microsoft\\Windows\\CurrentVersion\\Internet Settings"
                        if (!st.proxyAddress.isNullOrBlank()) {
                            reg.setDwordValue(inetKey, "ProxyEnable", 1)
                            reg.setStringValue(inetKey, "ProxyServer", st.proxyAddress)
                        } else {
                            reg.setDwordValue(inetKey, "ProxyEnable", 0)
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Unable to sync resolv.conf/proxy: ${t.message}")
        }
    }

    private fun registerNetworkCallback() {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                executor.execute { syncNow() }
            }

            override fun onLost(network: Network) {
                executor.execute { syncNow() }
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                executor.execute { syncNow() }
            }

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                executor.execute { syncNow() }
            }
        }
        networkCallback = cb
        val req = NetworkRequest.Builder()
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        runCatching { cm.registerNetworkCallback(req, cb) }
    }

    private fun unregisterNetworkCallback() {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return
        networkCallback?.let { runCatching { cm.unregisterNetworkCallback(it) } }
        networkCallback = null
    }

    /**
     * Lightweight local UDP DNS responder on 127.0.0.1:5353 delegating A/AAAA lookups to
     * Android's system InetAddress resolver (which natively honors Private DNS DoT and Tailscale).
     */
    private fun startLocalDnsForwarder() {
        if (!dnsRunning.compareAndSet(false, true)) return
        executor.execute {
            try {
                val sock = DatagramSocket(LOCAL_DNS_PORT, InetAddress.getByName("127.0.0.1"))
                dnsSocket = sock
                val rxBuf = ByteArray(512)
                while (dnsRunning.get() && !sock.isClosed) {
                    val pkt = DatagramPacket(rxBuf, rxBuf.size)
                    sock.receive(pkt)
                    val query = rxBuf.copyOf(pkt.length)
                    val replyAddr = pkt.address
                    val replyPort = pkt.port
                    executor.execute {
                        val resp = buildDnsResponse(query)
                        if (resp != null) {
                            runCatching {
                                sock.send(DatagramPacket(resp, resp.size, replyAddr, replyPort))
                            }
                        }
                    }
                }
            } catch (t: Throwable) {
                if (dnsRunning.get()) Log.w(TAG, "Local DNS forwarder stopped: ${t.message}")
            } finally {
                dnsRunning.set(false)
            }
        }
    }

    private fun stopLocalDnsForwarder() {
        dnsRunning.set(false)
        runCatching { dnsSocket?.close() }
        dnsSocket = null
    }

    private fun buildDnsResponse(query: ByteArray): ByteArray? {
        if (query.size < 12) return null
        // Parse QNAME starting at byte 12
        var pos = 12
        val hostParts = mutableListOf<String>()
        while (pos < query.size) {
            val len = query[pos].toInt() and 0xFF
            if (len == 0) {
                pos++
                break
            }
            if (pos + 1 + len > query.size) return null
            hostParts.add(String(query, pos + 1, len, StandardCharsets.US_ASCII))
            pos += 1 + len
        }
        if (pos + 4 > query.size || hostParts.isEmpty()) return null
        val qType = ((query[pos].toInt() and 0xFF) shl 8) or (query[pos + 1].toInt() and 0xFF)
        val qClass = ((query[pos + 2].toInt() and 0xFF) shl 8) or (query[pos + 3].toInt() and 0xFF)
        val questionEnd = pos + 4
        val host = hostParts.joinToString(".")

        val resolved: List<InetAddress> = try {
            InetAddress.getAllByName(host).filter { addr ->
                when (qType) {
                    1 -> addr is Inet4Address
                    28 -> addr is Inet6Address
                    else -> false
                }
            }
        } catch (_: Throwable) {
            emptyList()
        }

        val baos = ByteArrayOutputStream(256)
        val dos = DataOutputStream(baos)
        // Header: ID, Flags (QR=1, RD=1, RA=1, RCODE=0 or NXDOMAIN=3), QDCOUNT=1, ANCOUNT, NS=0, AR=0
        dos.write(query[0].toInt())
        dos.write(query[1].toInt())
        val rcode = if (resolved.isNotEmpty()) 0 else 3
        dos.writeShort(0x8180 or rcode)
        dos.writeShort(1)
        dos.writeShort(resolved.size)
        dos.writeShort(0)
        dos.writeShort(0)
        // Echo Question
        dos.write(query, 12, questionEnd - 12)
        // Answers
        for (addr in resolved) {
            val raw = addr.address
            dos.writeShort(0xC00C) // pointer to QNAME at offset 12
            dos.writeShort(qType)
            dos.writeShort(qClass)
            dos.writeInt(60) // 60s TTL
            dos.writeShort(raw.size)
            dos.write(raw)
        }
        dos.flush()
        return baos.toByteArray()
    }

    private fun isTailscaleAddress(ip: String): Boolean {
        if (!ip.startsWith("100.")) return false
        val secondOctet = ip.split(".").getOrNull(1)?.toIntOrNull() ?: return false
        return secondOctet in 64..127 // RFC 6598 CGNAT range used by Tailscale
    }
}
