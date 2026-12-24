package com.yangyx.iptools.data.network

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import com.yangyx.iptools.data.tools.RootUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

data class LanDeviceItem(
    val ip: String,
    val hostname: String = "",
    val model: String = "",
    val vendor: String = "",
    val mac: String = "",
    val isRandomizedMac: Boolean = false,
    val osHint: String = "未知类型设备",
    val sourceTag: String = "",
    val latencyMs: Long = 0,
    val isLocalDevice: Boolean = false,
    val isGateway: Boolean = false
)

data class LanDiscoveryProgress(
    val scannedIpsCount: Int,
    val totalIps: Int,
    val phaseLabel: String,
    val aliveHosts: List<LanDeviceItem>,
    val currentScanningIp: String = ""
)

/**
 * Dedicated LAN device discovery engine focused purely on finding online devices,
 * resolving human-readable device names, and classifying device/OS types.
 * Does NOT perform TCP port scanning.
 */
object LanDiscoveryEngine {

    private val TTL_REGEX = Regex("ttl\\s*=\\s*(\\d+)", RegexOption.IGNORE_CASE)
    private val RTT_REGEX = Regex("time[=<]\\s*([0-9.]+)\\s*ms", RegexOption.IGNORE_CASE)
    private val MAC_REGEX = Regex("([0-9a-fA-F]{2}(?::[0-9a-fA-F]{2}){5})")
    private val IP_REGEX = Regex("^(\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3})$")

    private val MDNS_SERVICES = listOf(
        "_services._dns-sd._udp.local",
        "_workstation._tcp.local",
        "_device-info._tcp.local",
        "_airplay._tcp.local",
        "_raop._tcp.local",
        "_companion-link._tcp.local",
        "_googlecast._tcp.local",
        "_ipp._tcp.local",
        "_printer._tcp.local",
        "_smb._tcp.local",
        "_http._tcp.local",
        "_ssh._tcp.local",
        "_hap._tcp.local",
        "_esphomelib._tcp.local"
    )

    private data class MdnsHostData(
        val names: MutableSet<String> = ConcurrentHashMap.newKeySet(),
        val models: MutableSet<String> = ConcurrentHashMap.newKeySet(),
        val services: MutableSet<String> = ConcurrentHashMap.newKeySet(),
        val txtHints: MutableSet<String> = ConcurrentHashMap.newKeySet()
    )

    private data class SsdpHostData(
        val locations: MutableSet<String> = ConcurrentHashMap.newKeySet(),
        val serverHeaders: MutableSet<String> = ConcurrentHashMap.newKeySet(),
        val friendlyName: String = "",
        val manufacturer: String = "",
        val modelName: String = "",
        val deviceType: String = ""
    )

    private data class PingResult(val alive: Boolean, val latencyMs: Long = 0, val ttl: Int? = null)

    fun discoverLanDevices(
        context: Context,
        subnetCidr: String,
        localIp: String = "",
        gatewayIp: String = ""
    ): Flow<LanDiscoveryProgress> = channelFlow {
        val targetIps = expandIpv4Cidr(subnetCidr, maxHosts = 512)
        if (targetIps.isEmpty()) return@channelFlow

        val totalIps = targetIps.size
        val cleanLocalIp = localIp.substringBefore("/").trim()
        val cleanGatewayIp = gatewayIp.trim()

        val mdnsMap = ConcurrentHashMap<String, MdnsHostData>()
        val ssdpMap = ConcurrentHashMap<String, SsdpHostData>()
        val pingMap = ConcurrentHashMap<String, PingResult>()

        send(
            LanDiscoveryProgress(
                scannedIpsCount = 0,
                totalIps = totalIps,
                phaseLabel = "正在通过 mDNS / UPnP / ICMP 探测局域网设备...",
                aliveHosts = emptyList(),
                currentScanningIp = subnetCidr
            )
        )

        val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val multicastLock = try {
            wifiManager?.createMulticastLock("iptools_lan_discovery")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {
            null
        }

        try {
            val scannedCounter = AtomicInteger(0)
            val semaphore = Semaphore(48)

            coroutineScope {
                val mdnsJob = async(Dispatchers.IO) {
                    runMdnsBrowse(mdnsMap, listenDurationMs = 2200L)
                }
                val ssdpJob = async(Dispatchers.IO) {
                    runSsdpDiscovery(ssdpMap, listenDurationMs = 2000L)
                }
                val pingJob = async(Dispatchers.IO) {
                    targetIps.map { ip ->
                        async(Dispatchers.IO) {
                            semaphore.withPermit {
                                val res = if (ip == cleanLocalIp) {
                                    PingResult(alive = true, latencyMs = 0, ttl = 64)
                                } else {
                                    pingHostFast(ip)
                                }
                                if (res.alive) {
                                    pingMap[ip] = res
                                }
                                val done = scannedCounter.incrementAndGet()
                                if (done % 18 == 0 || done == totalIps) {
                                    val interimIps = (pingMap.keys + mdnsMap.keys + ssdpMap.keys).toSortedSet(ipv4Comparator())
                                    val interimItems = interimIps.map { foundIp ->
                                        buildInterimItem(foundIp, cleanLocalIp, cleanGatewayIp, pingMap[foundIp], mdnsMap[foundIp], ssdpMap[foundIp])
                                    }
                                    send(
                                        LanDiscoveryProgress(
                                            scannedIpsCount = done,
                                            totalIps = totalIps,
                                            phaseLabel = "正在发现设备 ($done/$totalIps)...",
                                            aliveHosts = sortDevices(interimItems),
                                            currentScanningIp = ip
                                        )
                                    )
                                }
                            }
                        }
                    }.awaitAll()
                }

                mdnsJob.await()
                ssdpJob.await()
                pingJob.await()
            }

            // Read neighbor table (ARP / ip neigh) right after sweep when cache is warmest
            val neighborMacs = readNeighborMacTable()

            // Collect all alive IPs from ping + mDNS + SSDP + ARP table + local/gateway
            val validSubnetSet = targetIps.toSet()
            val allAliveIps = mutableSetOf<String>()
            allAliveIps.addAll(pingMap.keys)
            allAliveIps.addAll(mdnsMap.keys.filter { it in validSubnetSet || isSameLanPrefix(it, cleanLocalIp) })
            allAliveIps.addAll(ssdpMap.keys.filter { it in validSubnetSet || isSameLanPrefix(it, cleanLocalIp) })
            allAliveIps.addAll(neighborMacs.keys.filter { it in validSubnetSet })
            if (cleanLocalIp.isNotBlank() && isValidIpv4(cleanLocalIp)) allAliveIps.add(cleanLocalIp)
            if (cleanGatewayIp.isNotBlank() && isValidIpv4(cleanGatewayIp)) allAliveIps.add(cleanGatewayIp)

            send(
                LanDiscoveryProgress(
                    scannedIpsCount = totalIps,
                    totalIps = totalIps,
                    phaseLabel = "已发现 ${allAliveIps.size} 台设备，正在获取设备名与类型...",
                    aliveHosts = sortDevices(
                        allAliveIps.map { ip ->
                            buildInterimItem(ip, cleanLocalIp, cleanGatewayIp, pingMap[ip], mdnsMap[ip], ssdpMap[ip])
                        }
                    ),
                    currentScanningIp = "解析设备信息"
                )
            )

            // Fetch UPnP XML descriptors for SSDP responders
            val enrichedSsdp = coroutineScope {
                ssdpMap.entries.map { (ip, raw) ->
                    async(Dispatchers.IO) {
                        ip to enrichSsdpXml(raw)
                    }
                }.awaitAll().toMap()
            }

            // Enrich every discovered host concurrently (NO TCP port scanning)
            val enrichSem = Semaphore(12)
            val finalDevices = coroutineScope {
                allAliveIps.map { ip ->
                    async(Dispatchers.IO) {
                        enrichSem.withPermit {
                            resolveSingleDevice(
                                ip = ip,
                                cleanLocalIp = cleanLocalIp,
                                cleanGatewayIp = cleanGatewayIp,
                                ping = pingMap[ip],
                                mdns = mdnsMap[ip],
                                ssdp = enrichedSsdp[ip],
                                mac = neighborMacs[ip].orEmpty()
                            )
                        }
                    }
                }.awaitAll()
            }

            send(
                LanDiscoveryProgress(
                    scannedIpsCount = totalIps,
                    totalIps = totalIps,
                    phaseLabel = "扫描完成，共发现 ${finalDevices.size} 台在线设备",
                    aliveHosts = sortDevices(finalDevices),
                    currentScanningIp = "扫描完成"
                )
            )
        } finally {
            try {
                if (multicastLock?.isHeld == true) {
                    multicastLock.release()
                }
            } catch (_: Exception) {}
        }
    }.flowOn(Dispatchers.IO)

    private fun buildInterimItem(
        ip: String,
        localIp: String,
        gatewayIp: String,
        ping: PingResult?,
        mdns: MdnsHostData?,
        ssdp: SsdpHostData?
    ): LanDeviceItem {
        val isLocal = ip == localIp
        val isGw = gatewayIp.isNotBlank() && ip == gatewayIp
        val quickName = when {
            isLocal -> listOf(Build.MANUFACTURER, Build.MODEL).filter { it.isNotBlank() }.joinToString(" ")
            !mdns?.names.isNullOrEmpty() -> mdns!!.names.firstOrNull().orEmpty()
            !ssdp?.friendlyName.isNullOrBlank() -> ssdp!!.friendlyName
            else -> ""
        }
        val quickOs = when {
            isLocal -> "本机 (Android)"
            isGw -> "路由器 / 网关"
            else -> "正在识别..."
        }
        return LanDeviceItem(
            ip = ip,
            hostname = quickName,
            osHint = quickOs,
            latencyMs = ping?.latencyMs ?: 0,
            isLocalDevice = isLocal,
            isGateway = isGw
        )
    }

    private fun resolveSingleDevice(
        ip: String,
        cleanLocalIp: String,
        cleanGatewayIp: String,
        ping: PingResult?,
        mdns: MdnsHostData?,
        ssdp: SsdpHostData?,
        mac: String
    ): LanDeviceItem {
        val isLocal = ip == cleanLocalIp
        val isGateway = cleanGatewayIp.isNotBlank() && ip == cleanGatewayIp

        val isRandMac = isLocallyAdministeredMac(mac)
        val ouiVendor = if (mac.isNotBlank()) lookupMacVendor(mac) else ""
        val vendor = ouiVendor.ifBlank { ssdp?.manufacturer.orEmpty() }

        if (isLocal) {
            val selfName = buildString {
                val m = Build.MANUFACTURER.orEmpty().trim()
                val model = Build.MODEL.orEmpty().trim()
                if (model.startsWith(m, ignoreCase = true)) {
                    append(model)
                } else {
                    if (m.isNotBlank()) append(m).append(' ')
                    append(model)
                }
            }.trim().ifBlank { "Android 设备" }
            return LanDeviceItem(
                ip = ip,
                hostname = selfName,
                model = Build.MODEL.orEmpty(),
                vendor = Build.MANUFACTURER.orEmpty(),
                mac = mac,
                isRandomizedMac = isRandMac,
                osHint = "本机 (Android)",
                sourceTag = "本机",
                latencyMs = 0,
                isLocalDevice = true,
                isGateway = false
            )
        }

        // Pure name discovery probes (no TCP port scanning!)
        val netbios = queryNetBios(ip, 350)
        val unicastMdns = if (mdns?.names.isNullOrEmpty()) queryUnicastMdnsPtr(ip, 350) else ""
        val rDns = queryReverseDns(ip)

        // Pick best human-readable device name + source tag
        val nameChoice = pickBestName(
            ip = ip,
            ssdpName = ssdp?.friendlyName.orEmpty(),
            mdnsNames = mdns?.names?.toList().orEmpty(),
            unicastMdnsName = unicastMdns,
            netBiosName = netbios.first,
            reverseDnsName = rDns,
            ssdpModel = ssdp?.modelName.orEmpty(),
            mdnsModel = mdns?.models?.firstOrNull().orEmpty()
        )

        val model = ssdp?.modelName.orEmpty().ifBlank { mdns?.models?.firstOrNull().orEmpty() }

        val osHint = classifyDevice(
            ip = ip,
            hostname = nameChoice.first,
            model = model,
            vendor = vendor,
            isRandomizedMac = isRandMac,
            isGateway = isGateway,
            ttl = ping?.ttl,
            mdns = mdns,
            ssdp = ssdp,
            netBiosResponded = netbios.second
        )

        val sourceTag = when {
            nameChoice.second.isNotBlank() -> nameChoice.second
            vendor.isNotBlank() -> "MAC厂商"
            ping?.ttl != null -> "TTL=${ping.ttl}"
            else -> ""
        }

        return LanDeviceItem(
            ip = ip,
            hostname = nameChoice.first,
            model = model,
            vendor = vendor,
            mac = mac,
            isRandomizedMac = isRandMac,
            osHint = osHint,
            sourceTag = sourceTag,
            latencyMs = ping?.latencyMs ?: 0,
            isLocalDevice = false,
            isGateway = isGateway
        )
    }

    private fun pickBestName(
        ip: String,
        ssdpName: String,
        mdnsNames: List<String>,
        unicastMdnsName: String,
        netBiosName: String,
        reverseDnsName: String,
        ssdpModel: String,
        mdnsModel: String
    ): Pair<String, String> {
        val candidates = buildList {
            if (ssdpName.isNotBlank()) add(ssdpName to "UPnP")
            mdnsNames.sortedByDescending { it.length }.forEach { add(it to "mDNS") }
            if (unicastMdnsName.isNotBlank()) add(unicastMdnsName to "mDNS")
            if (netBiosName.isNotBlank()) add(netBiosName to "NetBIOS")
            if (reverseDnsName.isNotBlank()) add(reverseDnsName to "rDNS")
            if (ssdpModel.isNotBlank()) add(ssdpModel to "UPnP")
            if (mdnsModel.isNotBlank()) add(mdnsModel to "mDNS")
        }

        for ((raw, source) in candidates) {
            val cleaned = raw.trim().trimEnd('.').removeSuffix(".local").trim()
            if (cleaned.isNotBlank() &&
                !cleaned.equals(ip, ignoreCase = true) &&
                !cleaned.equals("localhost", ignoreCase = true) &&
                !cleaned.equals("unknown", ignoreCase = true)
            ) {
                return cleaned to source
            }
        }
        return "" to ""
    }

    private fun classifyDevice(
        ip: String,
        hostname: String,
        model: String,
        vendor: String,
        isRandomizedMac: Boolean,
        isGateway: Boolean,
        ttl: Int?,
        mdns: MdnsHostData?,
        ssdp: SsdpHostData?,
        netBiosResponded: Boolean
    ): String {
        val signals = buildString {
            append(hostname).append(' ')
            append(model).append(' ')
            append(vendor).append(' ')
            mdns?.names?.forEach { append(it).append(' ') }
            mdns?.models?.forEach { append(it).append(' ') }
            mdns?.services?.forEach { append(it).append(' ') }
            mdns?.txtHints?.forEach { append(it).append(' ') }
            ssdp?.friendlyName?.let { append(it).append(' ') }
            ssdp?.manufacturer?.let { append(it).append(' ') }
            ssdp?.modelName?.let { append(it).append(' ') }
            ssdp?.deviceType?.let { append(it).append(' ') }
            ssdp?.serverHeaders?.forEach { append(it).append(' ') }
        }.lowercase()

        val hasAny: (List<String>) -> Boolean = { list -> list.any { signals.contains(it) } }
        val isWindowsTtl = ttl != null && ttl in 105..128
        val isNetworkTtl = ttl != null && ttl in 230..255
        val isUnixTtl = ttl != null && ttl in 45..64

        // 1. Gateway / Router
        if (isGateway) return "路由器 / 网关"

        // 2. NAS / Storage
        if (hasAny(listOf("synology", "diskstation", "dsm", "qnap", "truenas", "freenas", "unraid", "openmediavault", "fnos", "飞牛", "群晖", "威联通", "绿联", "极空间", "ugreen", "zspace", "mycloud", "readynas", "nas"))) {
            return "NAS 存储设备"
        }

        // 3. Printers
        if (hasAny(listOf("_ipp._tcp", "_printer._tcp", "printer", "laserjet", "officejet", "deskjet", "epson", "canon", "brother", "ricoh", "kyocera", "xerox", "pantum", "mfc-", "打印机"))) {
            return "网络打印机"
        }

        // 4. Cameras / NVR
        if (hasAny(listOf("hikvision", "dahua", "海康", "大华", "ipcam", "camera", "nvr", "dvr", "ezviz", "萤石", "xmeye", "webcam", "摄像头", "监控"))) {
            return "安防监控 / 摄像头"
        }

        // 5. Smart TV / Streaming / Media
        if (hasAny(listOf("_googlecast._tcp", "chromecast", "smarttv", "smart tv", "bravia", "sony", "webos", "tizen", "roku", "fire tv", "appletv", "apple tv", "电视", "盒子", "投影", "projector", "dlna", "mediarenderer"))) {
            return "智能电视 / 媒体设备"
        }

        // 6. Network equipment (non-gateway router/switch/AP/modem)
        if (isNetworkTtl || hasAny(listOf("openwrt", "immortalwrt", "lede", "padavan", "ikuai", "爱快", "mikrotik", "routeros", "cisco", "h3c", "ruijie", "锐捷", "tp-link", "tplink", "mercury", "水星", "tenda", "netgear", "d-link", "dlink", "unifi", "ubiquiti", "ubnt", "zyxel", "internetgatewaydevice", "router", "路由器", "交换机", "光猫", "ap-", "mesh"))) {
            return "网络设备 / 路由器"
        }

        // 7. Apple devices (macOS / iOS / iPadOS)
        if (hasAny(listOf("macbook", "imac", "mac-mini", "macmini", "mac-studio", "macpro", "iphone", "ipad", "ipod", "homepod", "darwin", "_companion-link._tcp", "_airplay._tcp", "_raop._tcp", "apple"))) {
            return when {
                hasAny(listOf("iphone", "ipad", "ipod")) -> "Apple 设备 (iOS/iPadOS)"
                hasAny(listOf("macbook", "imac", "mac-mini", "macmini", "mac-studio", "macpro", "mac")) -> "Apple 设备 (macOS)"
                else -> "Apple 设备"
            }
        }

        // 8. Windows hosts
        val hasLinuxStrongHint = hasAny(listOf("ubuntu", "debian", "centos", "fedora", "redhat", "arch", "alpine", "raspbian", "samba", "freebsd", "proxmox", "vmware", "esxi"))
        if (isWindowsTtl ||
            hasAny(listOf("windows", "desktop-", "laptop-", "win-", "workstation", "microsoft", "xbox")) ||
            (netBiosResponded && !hasLinuxStrongHint)
        ) {
            return if (hasAny(listOf("xbox"))) "游戏主机 (Xbox)" else "Windows 主机"
        }

        // 9. Smart Home / IoT
        if (hasAny(listOf("_hap._tcp", "_esphomelib._tcp", "espressif", "esp8266", "esp32", "tuya", "涂鸦", "miio", "yeelight", "aqara", "sonoff", "shelly", "broadlink", "lumi", "mijia", "米家", "homekit", "iot", "plug", "lamp", "light", "bulb", "switch", "sensor", "音箱", "小爱", "天猫精灵", "小度", "homeassistant"))) {
            return "IoT / 智能家居"
        }

        // 10. Android / Mobile Phones
        if (hasAny(listOf("android", "pixel", "galaxy", "samsung", "oneplus", "oppo", "vivo", "honor", "荣耀", "redmi", "xiaomi", "小米", "huawei", "华为", "meizu", "realme", "iqoo", "nothing"))) {
            return "Android 移动设备"
        }

        // 11. Linux / Server / VM
        if (hasAny(listOf("_ssh._tcp", "ubuntu", "debian", "centos", "fedora", "redhat", "alpine", "raspbian", "raspberry", "linux", "freebsd", "proxmox", "pve", "esxi", "vmware", "virtualbox", "qemu", "docker", "kubernetes"))) {
            return "Linux / 服务器"
        }

        // 12. PC Vendors (Dell/Lenovo/HP/Intel/ASUS/Gigabyte/MSI/Acer)
        if (hasAny(listOf("intel", "dell", "lenovo", "hewlett", "hp inc", "asustek", "gigabyte", "micro-star", "msi", "acer"))) {
            return if (isUnixTtl) "PC 主机 (Linux/macOS)" else "PC 主机 / 电脑"
        }

        // 13. Randomized MAC without mDNS/UPnP/NetBIOS (very typical of iOS/Android phones!)
        if (isRandomizedMac && isUnixTtl) {
            return "移动设备 (随机MAC)"
        }

        // 14. TTL fallback
        return when {
            isUnixTtl -> "Linux / 移动或嵌入设备"
            ip.contains(":") -> "IPv6 网络设备"
            else -> "未知类型设备"
        }
    }

    // =========================================================================
    // Multicast mDNS Discovery (224.0.0.251:5353)
    // =========================================================================

    private fun runMdnsBrowse(results: MutableMap<String, MdnsHostData>, listenDurationMs: Long) {
        var socket: MulticastSocket? = null
        try {
            val group = InetAddress.getByName("224.0.0.251")
            var boundTo5353 = true
            socket = try {
                MulticastSocket(5353).apply {
                    reuseAddress = true
                    soTimeout = 300
                    timeToLive = 255
                }
            } catch (_: Exception) {
                boundTo5353 = false
                MulticastSocket().apply {
                    reuseAddress = true
                    soTimeout = 300
                    timeToLive = 255
                }
            }
            // Join group on active IPv4 Wi-Fi/Ethernet interface if available
            try {
                val nif = findActiveMulticastInterface()
                if (nif != null) {
                    socket.networkInterface = nif
                }
            } catch (_: Exception) {}
            if (boundTo5353) {
                try {
                    socket.joinGroup(group)
                } catch (_: Exception) {}
            }

            // Send PTR queries for common DNS-SD service types (set QU bit when using ephemeral port)
            val qClass = if (boundTo5353) 0x0001 else 0x8001
            for (svc in MDNS_SERVICES) {
                try {
                    val query = buildDnsQuery(svc, qType = 12, qClass = qClass)
                    socket.send(DatagramPacket(query, query.size, group, 5353))
                } catch (_: Exception) {}
            }

            val buf = ByteArray(4096)
            val deadline = System.currentTimeMillis() + listenDurationMs
            var secondWaveSent = false

            while (System.currentTimeMillis() < deadline) {
                if (!secondWaveSent && deadline - System.currentTimeMillis() < listenDurationMs / 2) {
                    secondWaveSent = true
                    listOf("_airplay._tcp.local", "_googlecast._tcp.local", "_smb._tcp.local", "_ipp._tcp.local", "_workstation._tcp.local").forEach { svc ->
                        try {
                            val q = buildDnsQuery(svc, qType = 12, qClass = qClass)
                            socket.send(DatagramPacket(q, q.size, group, 5353))
                        } catch (_: Exception) {}
                    }
                }
                try {
                    val packet = DatagramPacket(buf, buf.size)
                    socket.receive(packet)
                    val senderIp = packet.address?.hostAddress?.substringBefore("%").orEmpty()
                    if (isValidIpv4(senderIp)) {
                        parseMdnsPacket(buf, packet.length, senderIp, results)
                    }
                } catch (_: SocketTimeoutException) {
                    // Continue until deadline
                } catch (_: Exception) {
                    break
                }
            }

            if (boundTo5353) {
                try { socket.leaveGroup(group) } catch (_: Exception) {}
            }
        } catch (_: Exception) {
        } finally {
            try { socket?.close() } catch (_: Exception) {}
        }
    }

    private fun parseMdnsPacket(
        buf: ByteArray,
        len: Int,
        senderIp: String,
        results: MutableMap<String, MdnsHostData>
    ) {
        if (len < 12) return
        val flags = readUInt16(buf, 2)
        val isResponse = (flags and 0x8000) != 0
        if (!isResponse) return

        val qdCount = readUInt16(buf, 4)
        val anCount = readUInt16(buf, 6)
        val nsCount = readUInt16(buf, 8)
        val arCount = readUInt16(buf, 10)
        val totalRecords = anCount + nsCount + arCount
        if (totalRecords <= 0) return

        var pos = 12
        for (i in 0 until qdCount) {
            val next = skipDnsName(buf, len, pos) ?: return
            pos = next + 4
            if (pos > len) return
        }

        val hostData = results.getOrPut(senderIp) { MdnsHostData() }
        val discoveredHostnames = mutableListOf<String>()
        val discoveredA = mutableListOf<Pair<String, String>>() // hostname -> ip

        for (i in 0 until totalRecords) {
            val rrName = decodeDnsName(buf, len, pos)
            val afterName = skipDnsName(buf, len, pos) ?: break
            if (afterName + 10 > len) break
            val rType = readUInt16(buf, afterName)
            val rdLen = readUInt16(buf, afterName + 8)
            val rDataPos = afterName + 10
            if (rDataPos + rdLen > len) break

            when (rType) {
                12 -> { // PTR
                    val target = decodeDnsName(buf, len, rDataPos)
                    val rrLower = rrName.lowercase()
                    if (rrLower.contains("_tcp.local") || rrLower.contains("_udp.local")) {
                        if (!rrLower.startsWith("_services.")) {
                            hostData.services.add(rrLower.substringBefore(".local"))
                            extractFriendlyFromInstance(target)?.let { hostData.names.add(it) }
                        }
                    } else if (rrLower.endsWith("in-addr.arpa")) {
                        target.removeSuffix(".").removeSuffix(".local").takeIf { it.isNotBlank() }?.let {
                            hostData.names.add(it)
                        }
                    }
                }
                33 -> { // SRV (priority:2, weight:2, port:2, target:name)
                    if (rdLen >= 7) {
                        val srvTarget = decodeDnsName(buf, len, rDataPos + 6)
                        val clean = srvTarget.removeSuffix(".").removeSuffix(".local").trim()
                        if (clean.isNotBlank()) {
                            discoveredHostnames.add(clean)
                            hostData.names.add(clean)
                        }
                    }
                }
                16 -> { // TXT
                    val txtEntries = parseTxtRecord(buf, rDataPos, rdLen)
                    for (entry in txtEntries) {
                        val key = entry.substringBefore("=").lowercase()
                        val value = entry.substringAfter("=", "").trim()
                        if (value.isBlank()) continue
                        when (key) {
                            "fn", "n", "name", "displayname" -> hostData.names.add(value)
                            "md", "model", "am", "ty" -> {
                                hostData.models.add(value)
                                hostData.txtHints.add(value)
                            }
                            "os", "rpmd", "vendor", "mfg", "manufacturer" -> hostData.txtHints.add(value)
                        }
                    }
                }
                1 -> { // A record (IPv4)
                    if (rdLen == 4) {
                        val ipv4 = "${buf[rDataPos].toInt() and 0xFF}.${buf[rDataPos + 1].toInt() and 0xFF}.${buf[rDataPos + 2].toInt() and 0xFF}.${buf[rDataPos + 3].toInt() and 0xFF}"
                        val clean = rrName.removeSuffix(".").removeSuffix(".local").trim()
                        if (clean.isNotBlank() && isValidIpv4(ipv4)) {
                            discoveredA.add(clean to ipv4)
                        }
                    }
                }
            }
            pos = rDataPos + rdLen
        }

        for ((name, ip) in discoveredA) {
            val targetHost = results.getOrPut(ip) { MdnsHostData() }
            if (name.isNotBlank()) targetHost.names.add(name)
        }
    }

    private fun extractFriendlyFromInstance(target: String): String? {
        if (target.isBlank()) return null
        val beforeService = target.substringBefore("._").trim()
        if (beforeService.isBlank() || beforeService.startsWith("_")) return null
        // Strip RAOP prefix like "A1B2C3D4E5F6@客厅音响"
        val cleaned = if (beforeService.contains("@")) {
            beforeService.substringAfter("@").trim()
        } else {
            beforeService
        }
        // Strip workstation suffix like "MY-PC [aa:bb:cc:dd:ee:ff]"
        val noBracket = cleaned.substringBefore(" [").trim()
        return noBracket.takeIf { it.length in 2..64 }
    }

    private fun parseTxtRecord(buf: ByteArray, start: Int, rdLen: Int): List<String> {
        val out = mutableListOf<String>()
        var pos = start
        val end = start + rdLen
        while (pos < end) {
            val itemLen = buf[pos].toInt() and 0xFF
            pos++
            if (itemLen == 0 || pos + itemLen > end) break
            out.add(String(buf, pos, itemLen, Charsets.UTF_8))
            pos += itemLen
        }
        return out
    }

    private fun buildDnsQuery(name: String, qType: Int, qClass: Int = 0x0001): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x00, 0x00, 0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00))
        for (label in name.trimEnd('.').split('.')) {
            val bytes = label.toByteArray(Charsets.UTF_8)
            out.write(bytes.size)
            out.write(bytes)
        }
        out.write(0x00)
        out.write(byteArrayOf(((qType shr 8) and 0xFF).toByte(), (qType and 0xFF).toByte()))
        out.write(byteArrayOf(((qClass shr 8) and 0xFF).toByte(), (qClass and 0xFF).toByte()))
        return out.toByteArray()
    }

    // =========================================================================
    // SSDP / UPnP Discovery (239.255.255.250:1900)
    // =========================================================================

    private fun runSsdpDiscovery(results: MutableMap<String, SsdpHostData>, listenDurationMs: Long) {
        var socket: DatagramSocket? = null
        try {
            socket = DatagramSocket().apply {
                reuseAddress = true
                broadcast = true
                soTimeout = 300
            }
            val group = InetAddress.getByName("239.255.255.250")
            val searchTargets = listOf("ssdp:all", "upnp:rootdevice")
            for (st in searchTargets) {
                val msg = buildString {
                    append("M-SEARCH * HTTP/1.1\r\n")
                    append("HOST: 239.255.255.250:1900\r\n")
                    append("MAN: \"ssdp:discover\"\r\n")
                    append("MX: 2\r\n")
                    append("ST: $st\r\n\r\n")
                }.toByteArray(Charsets.US_ASCII)
                try {
                    socket.send(DatagramPacket(msg, msg.size, group, 1900))
                } catch (_: Exception) {}
            }

            val buf = ByteArray(2048)
            val deadline = System.currentTimeMillis() + listenDurationMs
            while (System.currentTimeMillis() < deadline) {
                try {
                    val packet = DatagramPacket(buf, buf.size)
                    socket.receive(packet)
                    val senderIp = packet.address?.hostAddress?.substringBefore("%").orEmpty()
                    if (!isValidIpv4(senderIp)) continue

                    val text = String(buf, 0, packet.length, Charsets.UTF_8)
                    val data = results.getOrPut(senderIp) { SsdpHostData() }
                    for (line in text.lines()) {
                        val idx = line.indexOf(':')
                        if (idx <= 0) continue
                        val k = line.substring(0, idx).trim().lowercase()
                        val v = line.substring(idx + 1).trim()
                        if (v.isBlank()) continue
                        when (k) {
                            "location" -> if (v.startsWith("http://", ignoreCase = true)) data.locations.add(v)
                            "server" -> data.serverHeaders.add(v)
                        }
                    }
                } catch (_: SocketTimeoutException) {
                } catch (_: Exception) {
                    break
                }
            }
        } catch (_: Exception) {
        } finally {
            try { socket?.close() } catch (_: Exception) {}
        }
    }

    private fun enrichSsdpXml(raw: SsdpHostData): SsdpHostData {
        var friendlyName = raw.friendlyName
        var manufacturer = raw.manufacturer
        var modelName = raw.modelName
        var deviceType = raw.deviceType

        for (location in raw.locations.take(2)) {
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(location).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 700
                    readTimeout = 700
                    requestMethod = "GET"
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", "IPTools/1.6 UPnP/1.0")
                }
                if (conn.responseCode in 200..299) {
                    val bytes = ByteArray(16384)
                    val input = conn.inputStream
                    val baos = ByteArrayOutputStream()
                    var total = 0
                    while (total < 16384) {
                        val n = input.read(bytes, 0, minOf(bytes.size, 16384 - total))
                        if (n <= 0) break
                        baos.write(bytes, 0, n)
                        total += n
                    }
                    val xml = baos.toString("UTF-8")
                    if (friendlyName.isBlank()) friendlyName = extractXmlTag(xml, "friendlyName")
                    if (manufacturer.isBlank()) manufacturer = extractXmlTag(xml, "manufacturer")
                    if (modelName.isBlank()) modelName = extractXmlTag(xml, "modelName")
                    if (deviceType.isBlank()) deviceType = extractXmlTag(xml, "deviceType")
                }
            } catch (_: Exception) {
            } finally {
                try { conn?.disconnect() } catch (_: Exception) {}
            }
            if (friendlyName.isNotBlank() && manufacturer.isNotBlank()) break
        }
        return raw.copy(
            friendlyName = friendlyName,
            manufacturer = manufacturer,
            modelName = modelName,
            deviceType = deviceType
        )
    }

    private fun extractXmlTag(xml: String, tag: String): String {
        val regex = Regex("<$tag[^>]*>([^<]+)</$tag>", RegexOption.IGNORE_CASE)
        return regex.find(xml)?.groupValues?.getOrNull(1)
            ?.replace("&amp;", "&")
            ?.replace("&lt;", "<")
            ?.replace("&gt;", ">")
            ?.replace("&quot;", "\"")
            ?.replace("&#39;", "'")
            ?.trim()
            .orEmpty()
    }

    // =========================================================================
    // Pure Name Probes (NetBIOS UDP 137, Unicast mDNS PTR UDP 5353, rDNS)
    // =========================================================================

    private fun queryReverseDns(ip: String): String {
        return try {
            val addr = InetAddress.getByName(ip)
            val canonical = addr.canonicalHostName
            if (!canonical.isNullOrBlank() && canonical != ip) canonical
            else addr.hostName?.takeIf { it.isNotBlank() && it != ip }.orEmpty()
        } catch (_: Exception) {
            ""
        }
    }

    private fun queryNetBios(ip: String, timeoutMs: Int): Pair<String, Boolean> {
        var socket: DatagramSocket? = null
        try {
            val queryHeader = byteArrayOf(
                0x80.toByte(), 0x94.toByte(), 0x00, 0x00, 0x00, 0x01, 0x00, 0x00,
                0x00, 0x00, 0x00, 0x00, 0x20, 0x43, 0x4b, 0x41,
                0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41,
                0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41,
                0x41, 0x41, 0x00, 0x00, 0x21, 0x00, 0x01
            )
            socket = DatagramSocket()
            socket.soTimeout = timeoutMs
            socket.send(DatagramPacket(queryHeader, queryHeader.size, InetAddress.getByName(ip), 137))

            val recvBuf = ByteArray(1024)
            val recvPacket = DatagramPacket(recvBuf, recvBuf.size)
            socket.receive(recvPacket)

            val len = recvPacket.length
            if (len > 57) {
                val numNames = recvBuf[56].toInt() and 0xFF
                var offset = 57
                var fallback = ""
                for (i in 0 until numNames) {
                    if (offset + 18 <= len) {
                        val name = String(recvBuf.copyOfRange(offset, offset + 15), Charsets.US_ASCII).trim()
                        val type = recvBuf[offset + 15].toInt() and 0xFF
                        val flags = ((recvBuf[offset + 16].toInt() and 0xFF) shl 8) or (recvBuf[offset + 17].toInt() and 0xFF)
                        val isGroup = (flags and 0x8000) != 0
                        if (!isGroup && name.isNotBlank()) {
                            if (type == 0x00) return name to true
                            if (fallback.isBlank()) fallback = name
                        }
                    }
                    offset += 18
                }
                return fallback to true
            }
        } catch (_: Exception) {
        } finally {
            try { socket?.close() } catch (_: Exception) {}
        }
        return "" to false
    }

    private fun queryUnicastMdnsPtr(ip: String, timeoutMs: Int): String {
        val parts = ip.split(".")
        if (parts.size != 4) return ""
        val arpa = (parts.reversed() + listOf("in-addr", "arpa")).joinToString(".")
        var socket: DatagramSocket? = null
        try {
            val query = buildDnsQuery(arpa, qType = 12)
            socket = DatagramSocket()
            socket.soTimeout = timeoutMs
            socket.send(DatagramPacket(query, query.size, InetAddress.getByName(ip), 5353))

            val buf = ByteArray(1024)
            val resp = DatagramPacket(buf, buf.size)
            socket.receive(resp)

            val len = resp.length
            if (len < 12) return ""
            val qdCount = readUInt16(buf, 4)
            val anCount = readUInt16(buf, 6)
            if (anCount <= 0) return ""

            var pos = 12
            for (i in 0 until qdCount) {
                pos = (skipDnsName(buf, len, pos) ?: return "") + 4
                if (pos > len) return ""
            }
            for (i in 0 until anCount) {
                val afterName = skipDnsName(buf, len, pos) ?: return ""
                if (afterName + 10 > len) return ""
                val rType = readUInt16(buf, afterName)
                val rdLen = readUInt16(buf, afterName + 8)
                val rDataPos = afterName + 10
                if (rDataPos + rdLen > len) return ""
                if (rType == 12) {
                    val decoded = decodeDnsName(buf, len, rDataPos)
                    if (decoded.isNotBlank()) return decoded.removeSuffix(".").removeSuffix(".local")
                }
                pos = rDataPos + rdLen
            }
        } catch (_: Exception) {
        } finally {
            try { socket?.close() } catch (_: Exception) {}
        }
        return ""
    }

    // =========================================================================
    // ICMP Ping Discovery (no TCP port scan)
    // =========================================================================

    private fun pingHostFast(ip: String): PingResult {
        var proc: Process? = null
        try {
            val start = System.currentTimeMillis()
            proc = ProcessBuilder("ping", "-c", "1", "-W", "1", ip)
                .redirectErrorStream(true)
                .start()
            val output = proc.inputStream.bufferedReader().readText()
            val finished = proc.waitFor(1200, TimeUnit.MILLISECONDS)
            val exitCode = if (finished) proc.exitValue() else -1
            if (exitCode == 0 || output.contains("ttl=", ignoreCase = true)) {
                val ttl = TTL_REGEX.find(output)?.groupValues?.getOrNull(1)?.toIntOrNull()
                val rtt = RTT_REGEX.find(output)?.groupValues?.getOrNull(1)?.toDoubleOrNull()?.toLong()
                    ?: (System.currentTimeMillis() - start).coerceAtLeast(1)
                return PingResult(alive = true, latencyMs = rtt, ttl = ttl)
            }
        } catch (_: Exception) {
            // Fallback to Java reachability check
            return try {
                val start = System.currentTimeMillis()
                val ok = InetAddress.getByName(ip).isReachable(350)
                if (ok) PingResult(alive = true, latencyMs = (System.currentTimeMillis() - start).coerceAtLeast(1), ttl = null)
                else PingResult(false)
            } catch (_: Exception) {
                PingResult(false)
            }
        } finally {
            try { proc?.destroy() } catch (_: Exception) {}
        }
        return PingResult(false)
    }

    // =========================================================================
    // ARP / Neighbor Table & OUI Vendor Database
    // =========================================================================

    private fun readNeighborMacTable(): Map<String, String> {
        val result = mutableMapOf<String, String>()

        // 1. /proc/net/arp (works on Android < 10 or permissive ROMs)
        try {
            val arpFile = File("/proc/net/arp")
            if (arpFile.exists() && arpFile.canRead()) {
                arpFile.readLines().drop(1).forEach { line ->
                    val cols = line.trim().split(Regex("\\s+"))
                    if (cols.size >= 4) {
                        val ip = cols[0]
                        val mac = cols[3].uppercase()
                        if (isValidIpv4(ip) && isValidMac(mac)) result[ip] = mac
                    }
                }
            }
        } catch (_: Exception) {}

        // 2. ip neigh show (normal process)
        parseIpNeighOutput(runCommandText(listOf("ip", "neigh", "show")), result)

        // 3. ip neigh show via Root if available and still sparse
        if (result.size <= 1 && RootUtils.isRootAvailable()) {
            val suPath = RootUtils.findSuBinaryPath()
            parseIpNeighOutput(runCommandText(listOf(suPath, "-c", "ip neigh show")), result)
        }

        return result
    }

    private fun parseIpNeighOutput(output: String, out: MutableMap<String, String>) {
        if (output.isBlank()) return
        for (line in output.lines()) {
            if (line.contains("FAILED", ignoreCase = true) || line.contains("INCOMPLETE", ignoreCase = true)) continue
            val cols = line.trim().split(Regex("\\s+"))
            val ip = cols.firstOrNull().orEmpty()
            val mac = MAC_REGEX.find(line)?.groupValues?.getOrNull(1)?.uppercase().orEmpty()
            if (isValidIpv4(ip) && isValidMac(mac)) {
                out[ip] = mac
            }
        }
    }

    private fun runCommandText(cmd: List<String>): String {
        var proc: Process? = null
        return try {
            proc = ProcessBuilder(cmd).redirectErrorStream(true).start()
            val text = proc.inputStream.bufferedReader().readText()
            proc.waitFor(1000, TimeUnit.MILLISECONDS)
            text
        } catch (_: Exception) {
            ""
        } finally {
            try { proc?.destroy() } catch (_: Exception) {}
        }
    }

    private fun isValidMac(mac: String): Boolean {
        return mac.matches(Regex("^([0-9A-F]{2}:){5}[0-9A-F]{2}$")) && mac != "00:00:00:00:00:00"
    }

    private fun isLocallyAdministeredMac(mac: String): Boolean {
        if (mac.length < 2) return false
        val firstByte = mac.substring(0, 2).toIntOrNull(16) ?: return false
        return (firstByte and 0x02) != 0
    }

    private fun lookupMacVendor(mac: String): String {
        val parts = mac.uppercase().split(":")
        if (parts.size < 3) return ""
        val prefix = "${parts[0]}:${parts[1]}:${parts[2]}"
        return OUI_VENDORS[prefix].orEmpty()
    }

    // Compact high-coverage OUI vendor prefixes for home/office LAN devices
    private val OUI_VENDORS: Map<String, String> = mapOf(
        // Apple
        "00:03:93" to "Apple", "00:17:F2" to "Apple", "00:1C:B3" to "Apple", "00:25:00" to "Apple",
        "14:10:9F" to "Apple", "18:AF:61" to "Apple", "28:CF:DA" to "Apple", "34:15:9E" to "Apple",
        "3C:15:C2" to "Apple", "40:6C:8F" to "Apple", "5C:59:48" to "Apple", "60:03:08" to "Apple",
        "68:5B:35" to "Apple", "70:56:81" to "Apple", "78:CA:39" to "Apple", "80:E6:50" to "Apple",
        "84:FC:FE" to "Apple", "88:66:5A" to "Apple", "90:72:40" to "Apple", "98:01:A7" to "Apple",
        "A4:5E:60" to "Apple", "AC:BC:32" to "Apple", "B8:17:C2" to "Apple", "BC:52:B7" to "Apple",
        "C8:69:CD" to "Apple", "D0:03:4B" to "Apple", "D4:9A:20" to "Apple", "DC:A9:04" to "Apple",
        "E0:AC:CB" to "Apple", "F0:18:98" to "Apple", "F4:5C:89" to "Apple", "F8:FF:C2" to "Apple",
        // Xiaomi / Redmi
        "04:CF:8C" to "Xiaomi", "0C:1D:AF" to "Xiaomi", "14:F6:5A" to "Xiaomi", "18:59:36" to "Xiaomi",
        "28:6C:07" to "Xiaomi", "34:80:B3" to "Xiaomi", "34:CE:00" to "Xiaomi", "44:23:7C" to "Xiaomi",
        "50:64:2B" to "Xiaomi", "58:44:98" to "Xiaomi", "64:09:80" to "Xiaomi", "64:CC:2E" to "Xiaomi",
        "74:23:44" to "Xiaomi", "78:11:DC" to "Xiaomi", "7C:49:EB" to "Xiaomi", "8C:BE:BE" to "Xiaomi",
        "9C:99:A0" to "Xiaomi", "A4:50:46" to "Xiaomi", "AC:C1:EE" to "Xiaomi", "B0:E2:35" to "Xiaomi",
        "C4:0B:CB" to "Xiaomi", "D4:97:0B" to "Xiaomi", "EC:41:18" to "Xiaomi", "F0:B4:29" to "Xiaomi",
        "F8:A4:5F" to "Xiaomi",
        // Huawei / Honor
        "00:18:82" to "Huawei", "00:25:9E" to "Huawei", "00:46:4B" to "Huawei", "04:C0:6F" to "Huawei",
        "08:19:A6" to "Huawei", "10:1B:54" to "Huawei", "14:B9:68" to "Huawei", "20:F3:A3" to "Huawei",
        "28:3C:E4" to "Huawei", "34:6B:D3" to "Huawei", "48:46:FB" to "Huawei", "54:25:EA" to "Huawei",
        "60:DE:44" to "Huawei", "70:7B:E8" to "Huawei", "80:B6:86" to "Huawei", "88:28:B3" to "Huawei",
        "9C:28:EF" to "Huawei", "AC:E2:15" to "Huawei", "C8:D1:5E" to "Huawei", "D4:6A:A8" to "Huawei",
        "E0:24:7F" to "Huawei", "F4:C7:14" to "Huawei",
        // TP-Link / Mercury / Tenda
        "00:19:E0" to "TP-Link", "0C:80:63" to "TP-Link", "10:FE:ED" to "TP-Link", "14:CC:20" to "TP-Link",
        "18:A6:F7" to "TP-Link", "20:DC:E6" to "TP-Link", "30:B5:C2" to "TP-Link", "50:C7:BF" to "TP-Link",
        "60:E3:27" to "TP-Link", "74:DA:88" to "TP-Link", "84:16:F9" to "TP-Link", "90:F6:52" to "TP-Link",
        "A4:2B:B0" to "TP-Link", "B0:4E:26" to "TP-Link", "C0:25:E9" to "TP-Link", "D8:07:B6" to "TP-Link",
        "EC:08:6B" to "TP-Link", "F4:F2:6D" to "TP-Link", "04:95:E6" to "Tenda", "C8:3A:35" to "Tenda",
        "D8:32:14" to "Tenda",
        // Other Network Gear
        "00:18:0A" to "Cisco Meraki", "00:1A:A1" to "Cisco", "00:26:0B" to "Cisco",
        "00:0F:E2" to "H3C", "38:AD:8E" to "H3C", "00:1A:A9" to "Ruijie", "00:D0:F8" to "Ruijie",
        "18:E8:29" to "Ubiquiti", "24:A4:3C" to "Ubiquiti", "78:8A:20" to "Ubiquiti", "F0:9F:C2" to "Ubiquiti",
        "4C:5E:0C" to "MikroTik", "64:D1:54" to "MikroTik", "CC:2D:E0" to "MikroTik", "D4:CA:6D" to "MikroTik",
        "04:D4:C4" to "ASUS", "08:60:6E" to "ASUS", "10:BF:48" to "ASUS", "1C:87:2C" to "ASUS",
        "2C:FD:A1" to "ASUS", "38:D5:47" to "ASUS", "50:46:5D" to "ASUS", "AC:9E:17" to "ASUS",
        "00:1B:2F" to "Netgear", "28:C6:8E" to "Netgear", "A0:40:A0" to "Netgear", "C0:3F:0E" to "Netgear",
        "00:17:9A" to "D-Link", "14:D6:4D" to "D-Link", "28:10:7B" to "D-Link",
        // NAS
        "00:11:32" to "Synology", "90:09:D0" to "Synology", "00:08:9B" to "QNAP", "24:5E:BE" to "QNAP",
        // IoT (Espressif / Tuya / Aqara / Broadlink)
        "18:FE:34" to "Espressif", "24:0A:C4" to "Espressif", "24:62:AB" to "Espressif", "30:AE:A4" to "Espressif",
        "3C:71:BF" to "Espressif", "48:3F:DA" to "Espressif", "5C:CF:7F" to "Espressif", "84:0D:8E" to "Espressif",
        "A0:20:A6" to "Espressif", "AC:67:B2" to "Espressif", "BC:DD:C2" to "Espressif", "C4:4F:33" to "Espressif",
        "CC:50:E3" to "Espressif", "DC:4F:22" to "Espressif", "EC:FA:BC" to "Espressif",
        "10:D5:61" to "Tuya", "50:8A:06" to "Tuya", "68:57:2D" to "Tuya", "70:89:76" to "Tuya", "D8:1F:12" to "Tuya",
        "54:EF:44" to "Aqara", "04:CF:8C" to "Xiaomi",
        // Cameras
        "28:57:BE" to "Hikvision", "44:19:B6" to "Hikvision", "54:C4:15" to "Hikvision", "C0:56:E3" to "Hikvision",
        "3C:EF:8C" to "Dahua", "A0:BD:1D" to "Dahua", "E0:50:8B" to "Dahua",
        // Printers
        "00:1B:78" to "HP", "30:E1:71" to "HP", "3C:D9:2B" to "HP", "64:51:06" to "HP",
        "00:1E:8F" to "Canon", "18:0C:AC" to "Canon", "00:00:48" to "Epson", "00:26:AB" to "Epson",
        "00:1B:A9" to "Brother", "30:05:5C" to "Brother",
        // PC / VM / SBC
        "00:1B:21" to "Intel", "34:13:E8" to "Intel", "48:51:B7" to "Intel", "80:86:F2" to "Intel",
        "A4:4C:C8" to "Intel", "DC:53:60" to "Intel", "00:E0:4C" to "Realtek", "54:04:A6" to "ASUS",
        "B8:27:EB" to "Raspberry Pi", "DC:A6:32" to "Raspberry Pi", "E4:5F:01" to "Raspberry Pi",
        "00:0C:29" to "VMware", "00:50:56" to "VMware", "08:00:27" to "VirtualBox", "52:54:00" to "QEMU/KVM",
        "00:15:5D" to "Microsoft Hyper-V", "00:50:F2" to "Microsoft", "28:18:78" to "Microsoft",
        "00:14:22" to "Dell", "D4:BE:D9" to "Dell", "00:21:CC" to "Lenovo", "F0:DE:F1" to "Lenovo",
        // Phones / TVs
        "00:12:FB" to "Samsung", "34:23:BA" to "Samsung", "50:32:75" to "Samsung", "A0:82:1F" to "Samsung",
        "BC:44:86" to "Samsung", "00:1A:11" to "Google", "3C:5A:B4" to "Google", "54:60:09" to "Google",
        "F4:F5:D8" to "Google", "00:1D:BA" to "Sony", "70:9E:29" to "Sony", "00:E0:91" to "LG", "10:F9:6F" to "LG"
    )

    // =========================================================================
    // DNS & IP Helpers
    // =========================================================================

    private fun readUInt16(buf: ByteArray, offset: Int): Int {
        return ((buf[offset].toInt() and 0xFF) shl 8) or (buf[offset + 1].toInt() and 0xFF)
    }

    private fun skipDnsName(buf: ByteArray, len: Int, start: Int): Int? {
        var pos = start
        var steps = 0
        while (pos < len && steps < 64) {
            val l = buf[pos].toInt() and 0xFF
            if (l == 0) return pos + 1
            if ((l and 0xC0) == 0xC0) return pos + 2
            pos += 1 + l
            steps++
        }
        return null
    }

    private fun decodeDnsName(buf: ByteArray, len: Int, start: Int): String {
        val sb = StringBuilder()
        var pos = start
        var jumps = 0
        val visited = mutableSetOf<Int>()
        while (pos < len && jumps < 16) {
            if (!visited.add(pos)) break
            val l = buf[pos].toInt() and 0xFF
            if (l == 0) break
            if ((l and 0xC0) == 0xC0) {
                if (pos + 1 >= len) break
                val ptr = ((l and 0x3F) shl 8) or (buf[pos + 1].toInt() and 0xFF)
                pos = ptr
                jumps++
                continue
            }
            if (pos + 1 + l > len) break
            if (sb.isNotEmpty()) sb.append('.')
            sb.append(String(buf, pos + 1, l, Charsets.UTF_8))
            pos += 1 + l
        }
        return sb.toString()
    }

    private fun findActiveMulticastInterface(): NetworkInterface? {
        return try {
            NetworkInterface.getNetworkInterfaces()?.toList()?.firstOrNull { nif ->
                nif.isUp && !nif.isLoopback && nif.supportsMulticast() &&
                    nif.inetAddresses.toList().any { !it.isLoopbackAddress && it.hostAddress?.contains(":") == false }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun expandIpv4Cidr(cidr: String, maxHosts: Int = 512): List<String> {
        val clean = cidr.trim()
        val ipPart = clean.substringBefore("/").trim()
        val prefix = clean.substringAfter("/", "24").toIntOrNull()?.coerceIn(16, 30) ?: 24
        val ipInt = ipv4ToInt(ipPart) ?: return emptyList()

        val mask = if (prefix == 0) 0 else (-1 shl (32 - prefix))
        val network = ipInt and mask
        val broadcast = network or mask.inv()
        val firstHost = network + 1
        val lastHost = broadcast - 1
        if (lastHost < firstHost) return listOf(intToIpv4(ipInt))

        val out = mutableListOf<String>()
        var cur = firstHost
        while (cur <= lastHost && out.size < maxHosts) {
            out.add(intToIpv4(cur))
            cur++
        }
        return out
    }

    private fun ipv4ToInt(ip: String): Int? {
        val parts = ip.split(".")
        if (parts.size != 4) return null
        var res = 0
        for (p in parts) {
            val v = p.toIntOrNull() ?: return null
            if (v !in 0..255) return null
            res = (res shl 8) or v
        }
        return res
    }

    private fun intToIpv4(v: Int): String {
        return "${(v ushr 24) and 0xFF}.${(v ushr 16) and 0xFF}.${(v ushr 8) and 0xFF}.${v and 0xFF}"
    }

    private fun isValidIpv4(ip: String): Boolean {
        if (!IP_REGEX.matches(ip)) return false
        return ip.split(".").all { it.toIntOrNull() in 0..255 }
    }

    private fun isSameLanPrefix(ip: String, localIp: String): Boolean {
        if (!isValidIpv4(ip) || !isValidIpv4(localIp)) return false
        return ip.substringBeforeLast(".") == localIp.substringBeforeLast(".")
    }

    private fun ipv4Comparator(): Comparator<String> = compareBy(
        { ipv4ToInt(it)?.toLong()?.and(0xFFFFFFFFL) ?: Long.MAX_VALUE },
        { it }
    )

    private fun sortDevices(list: List<LanDeviceItem>): List<LanDeviceItem> {
        return list.sortedWith(
            compareByDescending<LanDeviceItem> { it.isLocalDevice }
                .thenByDescending { it.isGateway }
                .thenBy { ipv4ToInt(it.ip)?.toLong()?.and(0xFFFFFFFFL) ?: Long.MAX_VALUE }
        )
    }
}
