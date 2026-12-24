package com.yangyx.iptools.data.network

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.TimeUnit

data class DeviceInfo(
    val hostname: String = "",
    val osHint: String = "未知类型设备"
)

object HostNameResolver {

    private val TITLE_REGEX = Regex("<title[^>]*>([^<]+)</title>", RegexOption.IGNORE_CASE)
    private val TTL_REGEX = Regex("ttl\\s*=\\s*(\\d+)", RegexOption.IGNORE_CASE)

    /**
     * Backward-compatible helper returning only the best resolved hostname.
     */
    suspend fun resolveHostName(ip: String, timeoutMs: Int = 400): String {
        return resolveDeviceInfo(ip = ip, timeoutMs = timeoutMs).hostname
    }

    /**
     * Resolves device hostname and classifies OS / device type using multiple concurrent probes:
     * 1. Reverse DNS lookup
     * 2. NetBIOS Node Status (UDP 137) - Windows / Samba
     * 3. mDNS reverse PTR query (UDP 5353 unicast) - macOS / iOS / Linux Avahi / printers / NAS
     * 4. HTTP GET <title> and Server header on open web ports
     * 5. SSH Banner grab (TCP 22)
     * 6. ICMP Ping TTL fingerprint (~64 Linux/Unix/Android, ~128 Windows, ~255 Network Gear)
     */
    suspend fun resolveDeviceInfo(
        ip: String,
        openPorts: List<Int> = emptyList(),
        banners: Map<Int, String> = emptyMap(),
        timeoutMs: Int = 450,
        isGateway: Boolean = false
    ): DeviceInfo = withContext(Dispatchers.IO) {
        val trimmedIp = ip.trim()
        if (trimmedIp.isBlank()) return@withContext DeviceInfo()

        val isIpv4 = !trimmedIp.contains(":") && trimmedIp.split(".").size == 4
        val effectiveTimeout = timeoutMs.coerceIn(250, 900)

        val candidateWebPorts = buildList {
            val preferred = listOf(80, 8080, 8000, 5000, 8081, 8888, 9000)
            openPorts.filter { it in preferred }.forEach { add(it) }
            if (isEmpty() && openPorts.isEmpty()) {
                add(80)
                add(8080)
            } else if (80 !in this && 80 in openPorts) {
                add(80)
            }
        }.distinct().take(2)

        val existingSshBanner = banners[22].orEmpty()

        val probes = coroutineScope {
            val dnsDeferred = async { queryReverseDns(trimmedIp) }
            val nbDeferred = async {
                if (isIpv4) queryNetBios(trimmedIp, effectiveTimeout) else NetBiosResult("", false)
            }
            val mdnsDeferred = async {
                if (isIpv4) queryMdnsPtr(trimmedIp, effectiveTimeout) else ""
            }
            val httpDeferred = async {
                if (isIpv4 && candidateWebPorts.isNotEmpty()) {
                    queryHttpFingerprint(trimmedIp, candidateWebPorts, effectiveTimeout)
                } else {
                    HttpFingerprint()
                }
            }
            val sshDeferred = async {
                if (existingSshBanner.startsWith("SSH-", ignoreCase = true)) {
                    existingSshBanner
                } else if (22 in openPorts) {
                    querySshBanner(trimmedIp, effectiveTimeout)
                } else {
                    ""
                }
            }
            val ttlDeferred = async {
                if (isIpv4) queryPingTtl(trimmedIp) else null
            }

            ProbeResults(
                reverseDns = dnsDeferred.await(),
                netBios = nbDeferred.await(),
                mdnsName = mdnsDeferred.await(),
                http = httpDeferred.await(),
                sshBanner = sshDeferred.await(),
                ttl = ttlDeferred.await()
            )
        }

        val hostname = pickBestHostname(probes, trimmedIp)
        val osHint = classifyDevice(
            ip = trimmedIp,
            openPorts = openPorts,
            banners = banners,
            probes = probes,
            isGateway = isGateway
        )

        DeviceInfo(hostname = hostname, osHint = osHint)
    }

    private data class NetBiosResult(val name: String, val responded: Boolean)

    private data class HttpFingerprint(val server: String = "", val title: String = "")

    private data class ProbeResults(
        val reverseDns: String,
        val netBios: NetBiosResult,
        val mdnsName: String,
        val http: HttpFingerprint,
        val sshBanner: String,
        val ttl: Int?
    )

    private fun pickBestHostname(probes: ProbeResults, ip: String): String {
        val candidates = listOf(
            probes.mdnsName,
            probes.netBios.name,
            probes.reverseDns,
            sanitizeHttpTitleAsHostname(probes.http.title)
        )
        for (c in candidates) {
            val cleaned = c.trim().trimEnd('.')
            if (cleaned.isNotBlank() &&
                !cleaned.equals(ip, ignoreCase = true) &&
                !cleaned.equals("localhost", ignoreCase = true) &&
                !cleaned.equals("unknown", ignoreCase = true)
            ) {
                return cleaned
            }
        }
        return ""
    }

    private fun sanitizeHttpTitleAsHostname(rawTitle: String): String {
        val title = rawTitle.replace(Regex("\\s+"), " ").trim()
        if (title.isBlank() || title.length > 42) return ""
        val lower = title.lowercase()
        val ignoredTitles = listOf(
            "404", "403", "401", "500", "502", "503", "301", "302",
            "not found", "forbidden", "bad request", "error", "redirect",
            "index of", "welcome to nginx", "test page", "document moved",
            "object moved", "loading", "login", "登录"
        )
        if (ignoredTitles.any { lower == it || (lower.startsWith(it) && lower.length <= it.length + 12) }) {
            return ""
        }
        return title
    }

    private fun classifyDevice(
        ip: String,
        openPorts: List<Int>,
        banners: Map<Int, String>,
        probes: ProbeResults,
        isGateway: Boolean
    ): String {
        val allSignals = buildString {
            append(probes.mdnsName).append(' ')
            append(probes.netBios.name).append(' ')
            append(probes.reverseDns).append(' ')
            append(probes.http.title).append(' ')
            append(probes.http.server).append(' ')
            append(probes.sshBanner).append(' ')
            banners.values.forEach { append(it).append(' ') }
        }.lowercase()

        val hasAny = { keywords: List<String> -> keywords.any { allSignals.contains(it) } }
        val ttl = probes.ttl
        val isWindowsTtl = ttl != null && ttl in 105..128
        val isNetworkTtl = ttl != null && ttl in 230..255
        val isUnixTtl = ttl != null && ttl in 45..64

        // 1. NAS / Storage
        if (hasAny(listOf("synology", "diskstation", "dsm", "qnap", "truenas", "freenas", "openmediavault", "unraid", "fnos", "飞牛", "群晖", "威联通", "绿联", "极空间", "ugreen", "zspace", "mycloud", "readynas")) ||
            ((5000 in openPorts || 5001 in openPorts) && hasAny(listOf("nginx", "nas", "storage", "dsm")))
        ) {
            return "NAS 存储设备"
        }

        // 2. Printers
        if (9100 in openPorts || 631 in openPorts || 515 in openPorts ||
            hasAny(listOf("printer", "laserjet", "officejet", "deskjet", "epson", "canon", "brother", "ricoh", "kyocera", "xerox", "pantum", "mfc-", "cups", "ipp"))
        ) {
            return "网络打印机"
        }

        // 3. IP Cameras / NVR / DVR
        if (554 in openPorts || 37777 in openPorts ||
            hasAny(listOf("hikvision", "dahua", "海康", "大华", "ipcam", "camera", "nvr", "dvr", "ezviz", "萤石", "xmeye", "webcam", "ipc"))
        ) {
            return "安防监控 / 摄像头"
        }

        // 4. Apple Devices (macOS / iOS / iPadOS)
        if (548 in openPorts || 62078 in openPorts || 5009 in openPorts ||
            hasAny(listOf("macbook", "imac", "mac-mini", "macmini", "mac-studio", "macpro", "iphone", "ipad", "ipod", "appletv", "apple-tv", "homepod", "darwin", "airplay"))
        ) {
            return "Apple 设备 (macOS/iOS)"
        }

        // 5. Network Equipment (Router / Switch / AP / Gateway / Modem)
        val routerKeywords = listOf(
            "router", "openwrt", "immortalwrt", "lede", "padavan", "ikuai", "爱快",
            "mikrotik", "routeros", "cisco", "huawei", "h3c", "ruijie", "锐捷",
            "tp-link", "tplink", "xiaomi", "miwifi", "asus", "netgear", "tenda",
            "d-link", "dlink", "mercusys", "水星", "unifi", "ubnt", "ubiquiti",
            "switch", "交换机", "光猫", "gateway", "网关", "路由器", "wireless",
            "dropbear", "busybox", "boa/", "boa", "mini_httpd", "luci", "rompager",
            "allegro", "zyxel", "pfsense", "opnsense", "fritz", "gl-inet", "gl.inet", "zxic"
        )
        if (hasAny(routerKeywords) || 23 in openPorts || 161 in openPorts || isNetworkTtl ||
            (isGateway && (53 in openPorts || 80 in openPorts || 443 in openPorts || 8080 in openPorts || 22 in openPorts))
        ) {
            return if (isGateway) "路由器 / 网关" else "网络设备 / 路由器"
        }

        // 6. Windows Hosts
        val windowsKeywords = listOf(
            "microsoft-iis", "iis", "httpapi", "windows", "openssh_for_windows",
            "desktop-", "laptop-", "win-", "workstation", "smb"
        )
        val hasLinuxHint = hasAny(listOf("ubuntu", "debian", "centos", "fedora", "redhat", "arch", "alpine", "raspbian", "samba", "linux", "freebsd", "esxi", "vmware", "proxmox"))
        if (3389 in openPorts || 135 in openPorts || 5985 in openPorts ||
            hasAny(windowsKeywords) || isWindowsTtl ||
            ((445 in openPorts || 139 in openPorts || probes.netBios.responded) && !hasLinuxHint)
        ) {
            return if (5985 in openPorts || hasAny(listOf("microsoft-iis", "windows server"))) {
                "Windows Server"
            } else {
                "Windows 主机"
            }
        }

        // 7. Android / Mobile
        if (5555 in openPorts ||
            hasAny(listOf("android", "pixel", "galaxy", "oneplus", "oppo", "vivo", "honor", "redmi", "mi-", "phone"))
        ) {
            return "Android 移动设备"
        }

        // 8. Linux / Unix / Servers
        val linuxKeywords = listOf(
            "ubuntu", "debian", "centos", "fedora", "redhat", "rhel", "arch", "alpine",
            "raspbian", "raspberry", "linux", "freebsd", "openssh", "nginx", "apache",
            "openresty", "caddy", "tomcat", "jetty", "gunicorn", "uvicorn", "docker",
            "kubernetes", "k8s", "proxmox", "pve", "esxi", "vmware", "ssh-2.0-"
        )
        val linuxPorts = listOf(22, 3306, 5432, 6379, 27017, 9200, 2049, 1433)
        if (hasAny(linuxKeywords) || openPorts.any { it in linuxPorts }) {
            return "Linux / 服务器"
        }

        // 9. Smart Home / IoT / Media
        if (hasAny(listOf("esp8266", "esp32", "espressif", "tuya", "miio", "yeelight", "aqara", "sonoff", "shelly", "chromecast", "googlecast", "roku", "xbox", "playstation", "ps4", "ps5", "nintendo", "smarttv", "smart-tv", "bravia", "webos", "tizen", "iot"))) {
            return "IoT / 智能设备"
        }

        // 10. TTL / IPv6 / Generic fallback
        return when {
            isUnixTtl -> "Linux / 移动或嵌入设备"
            ip.contains(":") -> "IPv6 网络设备"
            isGateway -> "路由器 / 网关"
            openPorts.any { it in listOf(80, 443, 8080, 8443) } -> "Web 服务 / 网络设备"
            else -> "未知类型设备"
        }
    }

    private fun queryReverseDns(ip: String): String {
        return try {
            val addr = InetAddress.getByName(ip)
            val canonical = addr.canonicalHostName
            if (!canonical.isNullOrBlank() && canonical != ip) {
                canonical
            } else {
                val host = addr.hostName
                if (!host.isNullOrBlank() && host != ip) host else ""
            }
        } catch (_: Exception) {
            ""
        }
    }

    /**
     * Sends NetBIOS Node Status Request packet to UDP 137.
     * Distinguishes unique computer name (group bit == 0) from workgroup name.
     */
    private fun queryNetBios(ip: String, timeoutMs: Int): NetBiosResult {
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
            val address = InetAddress.getByName(ip)
            val packet = DatagramPacket(queryHeader, queryHeader.size, address, 137)
            socket.send(packet)

            val recvBuf = ByteArray(1024)
            val recvPacket = DatagramPacket(recvBuf, recvBuf.size)
            socket.receive(recvPacket)

            val len = recvPacket.length
            if (len > 57) {
                val numNames = recvBuf[56].toInt() and 0xFF
                var offset = 57
                var fallbackName = ""
                for (i in 0 until numNames) {
                    if (offset + 18 <= len) {
                        val nameBytes = recvBuf.copyOfRange(offset, offset + 15)
                        val type = recvBuf[offset + 15].toInt() and 0xFF
                        val flags = ((recvBuf[offset + 16].toInt() and 0xFF) shl 8) or (recvBuf[offset + 17].toInt() and 0xFF)
                        val isGroup = (flags and 0x8000) != 0
                        val nameStr = String(nameBytes, Charsets.US_ASCII).trim()
                        if (!isGroup && nameStr.isNotBlank()) {
                            if (type == 0x00) {
                                return NetBiosResult(nameStr, true)
                            }
                            if (fallbackName.isBlank()) {
                                fallbackName = nameStr
                            }
                        }
                    }
                    offset += 18
                }
                return NetBiosResult(fallbackName, true)
            }
        } catch (_: Exception) {
        } finally {
            try { socket?.close() } catch (_: Exception) {}
        }
        return NetBiosResult("", false)
    }

    /**
     * Sends a unicast mDNS PTR query to device's UDP 5353 port for <reversed-ip>.in-addr.arpa.
     * Works well for macOS, iOS, Linux (Avahi), NAS, printers, smart TVs, etc.
     */
    private fun queryMdnsPtr(ip: String, timeoutMs: Int): String {
        val parts = ip.split(".")
        if (parts.size != 4) return ""
        val reversedLabels = parts.reversed() + listOf("in-addr", "arpa")

        var socket: DatagramSocket? = null
        try {
            val out = ByteArrayOutputStream()
            // Transaction ID = 0x0000, Flags = 0x0000, QDCOUNT = 1, AN/NS/AR = 0
            out.write(byteArrayOf(0x00, 0x00, 0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00))
            for (label in reversedLabels) {
                val b = label.toByteArray(Charsets.US_ASCII)
                out.write(b.size)
                out.write(b)
            }
            out.write(0x00) // End of QNAME
            out.write(byteArrayOf(0x00, 0x0C)) // QTYPE = PTR (12)
            out.write(byteArrayOf(0x00, 0x01)) // QCLASS = IN (1)
            val query = out.toByteArray()

            socket = DatagramSocket()
            socket.soTimeout = timeoutMs
            val address = InetAddress.getByName(ip)
            socket.send(DatagramPacket(query, query.size, address, 5353))

            val buf = ByteArray(1024)
            val resp = DatagramPacket(buf, buf.size)
            socket.receive(resp)

            val len = resp.length
            if (len < 12) return ""
            val qdCount = readUInt16(buf, 4)
            val anCount = readUInt16(buf, 6)
            if (anCount <= 0) return ""

            var pos = 12
            // Skip questions
            for (i in 0 until qdCount) {
                val afterName = skipDnsName(buf, len, pos) ?: return ""
                pos = afterName + 4 // QTYPE + QCLASS
                if (pos > len) return ""
            }

            // Read answer records for PTR (type 12)
            for (i in 0 until anCount) {
                val afterName = skipDnsName(buf, len, pos) ?: return ""
                if (afterName + 10 > len) return ""
                val rType = readUInt16(buf, afterName)
                val rdLen = readUInt16(buf, afterName + 8)
                val rDataPos = afterName + 10
                if (rDataPos + rdLen > len) return ""
                if (rType == 12) {
                    val decoded = decodeDnsName(buf, len, rDataPos)
                    if (decoded.isNotBlank()) {
                        return decoded.removeSuffix(".").removeSuffix(".local")
                    }
                }
                pos = rDataPos + rdLen
            }
        } catch (_: Exception) {
        } finally {
            try { socket?.close() } catch (_: Exception) {}
        }
        return ""
    }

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

    /**
     * Fetches HTTP headers (Server) and HTML <title> from open web ports.
     */
    private fun queryHttpFingerprint(ip: String, ports: List<Int>, timeoutMs: Int): HttpFingerprint {
        var bestServer = ""
        var bestTitle = ""

        for (port in ports) {
            var socket: Socket? = null
            try {
                socket = Socket()
                socket.connect(InetSocketAddress(ip, port), timeoutMs)
                socket.soTimeout = timeoutMs
                val out = socket.getOutputStream()
                val req = "GET / HTTP/1.0\r\nHost: $ip\r\nUser-Agent: IPTools/1.6\r\nConnection: close\r\n\r\n"
                out.write(req.toByteArray(Charsets.US_ASCII))
                out.flush()

                val input = socket.getInputStream()
                val baos = ByteArrayOutputStream()
                val chunk = ByteArray(1024)
                var totalRead = 0
                while (totalRead < 8192) {
                    val n = try {
                        input.read(chunk)
                    } catch (_: Exception) {
                        -1
                    }
                    if (n <= 0) break
                    baos.write(chunk, 0, n)
                    totalRead += n
                    val currentText = baos.toString("UTF-8")
                    if (currentText.contains("</title>", ignoreCase = true) ||
                        currentText.contains("</head>", ignoreCase = true)
                    ) {
                        break
                    }
                }

                val response = baos.toString("UTF-8")
                if (response.isNotBlank()) {
                    val headerBlock = response.substringBefore("\r\n\r\n").substringBefore("\n\n")
                    val serverLine = headerBlock.lines()
                        .firstOrNull { it.startsWith("Server:", ignoreCase = true) }
                        ?.substringAfter(":")
                        ?.trim()
                        .orEmpty()
                    if (serverLine.isNotBlank() && bestServer.isBlank()) {
                        bestServer = serverLine
                    }

                    val titleMatch = TITLE_REGEX.find(response)
                    val title = titleMatch?.groupValues?.getOrNull(1)
                        ?.replace("&amp;", "&")
                        ?.replace("&nbsp;", " ")
                        ?.replace("&lt;", "<")
                        ?.replace("&gt;", ">")
                        ?.replace("&#39;", "'")
                        ?.replace("&quot;", "\"")
                        ?.replace(Regex("\\s+"), " ")
                        ?.trim()
                        .orEmpty()
                    if (title.isNotBlank() && bestTitle.isBlank()) {
                        bestTitle = title
                    }
                }
            } catch (_: Exception) {
            } finally {
                try { socket?.close() } catch (_: Exception) {}
            }

            if (bestTitle.isNotBlank() && bestServer.isNotBlank()) break
        }
        return HttpFingerprint(server = bestServer, title = bestTitle)
    }

    private fun querySshBanner(ip: String, timeoutMs: Int): String {
        var socket: Socket? = null
        return try {
            socket = Socket()
            socket.connect(InetSocketAddress(ip, 22), timeoutMs)
            socket.soTimeout = timeoutMs
            val line = socket.getInputStream().bufferedReader().readLine()?.trim().orEmpty()
            if (line.startsWith("SSH-", ignoreCase = true)) line else ""
        } catch (_: Exception) {
            ""
        } finally {
            try { socket?.close() } catch (_: Exception) {}
        }
    }

    /**
     * Runs a single fast ICMP ping and parses TTL for OS fingerprinting.
     */
    private fun queryPingTtl(ip: String): Int? {
        var proc: Process? = null
        return try {
            proc = ProcessBuilder("ping", "-c", "1", "-W", "1", ip)
                .redirectErrorStream(true)
                .start()
            val output = proc.inputStream.bufferedReader().readText()
            proc.waitFor(1200, TimeUnit.MILLISECONDS)
            val match = TTL_REGEX.find(output)
            match?.groupValues?.getOrNull(1)?.toIntOrNull()
        } catch (_: Exception) {
            null
        } finally {
            try { proc?.destroy() } catch (_: Exception) {}
        }
    }
}
