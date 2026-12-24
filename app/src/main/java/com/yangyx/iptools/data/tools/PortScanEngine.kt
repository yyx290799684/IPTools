package com.yangyx.iptools.data.tools

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import java.net.InetSocketAddress
import java.net.Socket

data class ScannedPort(
    val port: Int,
    val serviceName: String,
    val isOpen: Boolean,
    val banner: String = "",
    val responseTimeMs: Long = 0,
    val host: String = ""
)

data class PortScanProgress(
    val scannedCount: Int,
    val totalPorts: Int,
    val openPorts: List<ScannedPort>,
    val currentPort: Int,
    val currentHost: String = "",
    val totalHosts: Int = 1,
    val scannedHosts: Int = 0
)

object PortScanEngine {

    const val MAX_SUBNET_HOSTS = 1024

    val COMMON_PORTS = mapOf(
        21 to "FTP",
        22 to "SSH",
        23 to "Telnet",
        25 to "SMTP",
        53 to "DNS",
        80 to "HTTP",
        110 to "POP3",
        143 to "IMAP",
        443 to "HTTPS",
        445 to "SMB/CIFS",
        1433 to "MSSQL",
        1521 to "Oracle",
        3306 to "MySQL",
        3389 to "RDP",
        5432 to "PostgreSQL",
        5900 to "VNC",
        6379 to "Redis",
        8080 to "HTTP-Proxy",
        8443 to "HTTPS-Alt",
        9000 to "FastCGI",
        9200 to "ElasticSearch",
        11211 to "Memcached",
        27017 to "MongoDB"
    )

    fun parsePortRange(portsInput: String): List<Int> {
        val ports = mutableSetOf<Int>()
        val tokens = portsInput.split(",", ";", " ", "\n").map { it.trim() }.filter { it.isNotBlank() }
        for (token in tokens) {
            if (token.contains("-")) {
                try {
                    val rangeParts = token.split("-")
                    val start = rangeParts[0].toInt().coerceIn(1, 65535)
                    val end = rangeParts[1].toInt().coerceIn(1, 65535)
                    val rangeStart = minOf(start, end)
                    val rangeEnd = maxOf(start, end)
                    for (p in rangeStart..rangeEnd) {
                        ports.add(p)
                    }
                } catch (_: Exception) {}
            } else {
                token.toIntOrNull()?.coerceIn(1, 65535)?.let { ports.add(it) }
            }
        }
        return if (ports.isNotEmpty()) ports.toList().sorted() else listOf(21, 22, 80, 443, 445, 1433, 3306, 3389, 6379, 8080)
    }

    private fun ipv4ToLong(ip: String): Long? {
        val parts = ip.split(".")
        if (parts.size != 4) return null
        var result = 0L
        for (p in parts) {
            val octet = p.toIntOrNull() ?: return null
            if (octet !in 0..255) return null
            result = (result shl 8) or octet.toLong()
        }
        return result
    }

    private fun longToIpv4(value: Long): String {
        return "${(value ushr 24) and 0xFF}.${(value ushr 16) and 0xFF}.${(value ushr 8) and 0xFF}.${value and 0xFF}"
    }

    /**
     * Parses single IP/domain, IPv6, CIDR (e.g. 192.168.1.0/24, 10.0.2.16/23, 192.168.1.5/32),
     * IPv4 ranges (e.g. 192.168.1.1-192.168.1.50 or 192.168.1.1-50), or comma/whitespace lists.
     */
    fun parseTargetHosts(input: String, maxHosts: Int = MAX_SUBNET_HOSTS): List<String> {
        val tokens = input.split(",", ";", " ", "\n").map { it.trim() }.filter { it.isNotBlank() }
        val result = linkedSetOf<String>()

        for (token in tokens) {
            if (result.size >= maxHosts) break

            if (token.contains(":") && !token.contains("/")) {
                // Plain IPv6 address
                result.add(token)
                continue
            }

            if (token.contains("/")) {
                val parts = token.split("/")
                if (parts.size == 2) {
                    val baseIpStr = parts[0].trim()
                    val prefix = parts[1].trim().toIntOrNull()
                    val baseIpLong = ipv4ToLong(baseIpStr)
                    if (baseIpLong != null && prefix != null && prefix in 1..32) {
                        when (prefix) {
                            32 -> result.add(longToIpv4(baseIpLong))
                            31 -> {
                                val mask = (0xFFFFFFFFL shl 1) and 0xFFFFFFFFL
                                val network = baseIpLong and mask
                                result.add(longToIpv4(network))
                                if (result.size < maxHosts) result.add(longToIpv4(network + 1))
                            }
                            else -> {
                                val hostBits = 32 - prefix
                                val mask = if (prefix == 0) 0L else (0xFFFFFFFFL shl hostBits) and 0xFFFFFFFFL
                                val network = baseIpLong and mask
                                val totalAddresses = 1L shl hostBits
                                val usableCount = (totalAddresses - 2L).coerceAtLeast(1L)
                                val remaining = (maxHosts - result.size).toLong()
                                val countToAdd = minOf(usableCount, remaining)
                                for (i in 1L..countToAdd) {
                                    result.add(longToIpv4(network + i))
                                }
                            }
                        }
                        continue
                    }
                }
            }

            if (token.contains("-") && !token.startsWith("-")) {
                val parts = token.split("-")
                if (parts.size == 2) {
                    val startStr = parts[0].trim()
                    val endStr = parts[1].trim()
                    val startLong = ipv4ToLong(startStr)
                    if (startLong != null) {
                        val endLong = if (endStr.contains(".")) {
                            ipv4ToLong(endStr)
                        } else {
                            val endLastOctet = endStr.toIntOrNull()
                            if (endLastOctet != null && endLastOctet in 0..255) {
                                (startLong and 0xFFFFFF00L) or endLastOctet.toLong()
                            } else null
                        }
                        if (endLong != null) {
                            val lo = minOf(startLong, endLong)
                            val hi = maxOf(startLong, endLong)
                            val remaining = (maxHosts - result.size).toLong()
                            val countToAdd = minOf(hi - lo + 1L, remaining)
                            for (i in 0L until countToAdd) {
                                result.add(longToIpv4(lo + i))
                            }
                            continue
                        }
                    }
                }
            }

            // Single IPv4 or domain name
            result.add(token)
        }

        return result.toList()
    }

    fun scanPorts(
        host: String,
        portsToScan: List<Int>,
        timeoutMs: Int = 400,
        concurrency: Int = 50
    ): Flow<PortScanProgress> = flow {
        val hosts = parseTargetHosts(host)
        if (hosts.isEmpty() || portsToScan.isEmpty()) return@flow

        val totalHosts = hosts.size
        val portsPerHost = portsToScan.size
        val total = totalHosts * portsPerHost
        val openPortsList = mutableListOf<ScannedPort>()
        var scannedCount = 0

        // Emit initial status
        emit(
            PortScanProgress(
                scannedCount = 0,
                totalPorts = total,
                openPorts = emptyList(),
                currentPort = portsToScan.first(),
                currentHost = hosts.first(),
                totalHosts = totalHosts,
                scannedHosts = 0
            )
        )

        val batchSize = concurrency.coerceIn(10, 500)
        val emitInterval = if (total > 1000) (total / 200).coerceIn(10, 200) else 1

        // Build lazy sequence of (host, port) pairs so huge CIDR*port combinations don't blow memory
        val tasksIterator = iterator {
            for (h in hosts) {
                for (p in portsToScan) {
                    yield(h to p)
                }
            }
        }

        val batchBuffer = ArrayList<Pair<String, Int>>(batchSize)
        while (tasksIterator.hasNext()) {
            batchBuffer.clear()
            while (tasksIterator.hasNext() && batchBuffer.size < batchSize) {
                batchBuffer.add(tasksIterator.next())
            }

            coroutineScope {
                val deferreds = batchBuffer.map { (targetHost, port) ->
                    async(Dispatchers.IO) {
                        val startTime = System.currentTimeMillis()
                        var isOpen = false
                        var banner = ""
                        try {
                            val socket = Socket()
                            socket.connect(InetSocketAddress(targetHost, port), timeoutMs)
                            isOpen = true
                            try {
                                socket.soTimeout = 300
                                val reader = socket.getInputStream().bufferedReader()
                                if (reader.ready()) {
                                    banner = reader.readLine()?.take(100) ?: ""
                                }
                            } catch (_: Exception) {}
                            socket.close()
                        } catch (_: Exception) {
                            isOpen = false
                        }
                        val rtt = System.currentTimeMillis() - startTime
                        ScannedPort(
                            port = port,
                            serviceName = COMMON_PORTS[port] ?: "Custom",
                            isOpen = isOpen,
                            banner = banner,
                            responseTimeMs = rtt,
                            host = targetHost
                        )
                    }
                }
                val results = deferreds.awaitAll()
                var newlyOpened = false
                for (res in results) {
                    scannedCount++
                    if (res.isOpen) {
                        openPortsList.add(res)
                        newlyOpened = true
                    }
                }
                val lastRes = results.lastOrNull()
                if (newlyOpened || scannedCount % emitInterval == 0 || scannedCount == total) {
                    emit(
                        PortScanProgress(
                            scannedCount = scannedCount,
                            totalPorts = total,
                            openPorts = openPortsList.toList(),
                            currentPort = lastRes?.port ?: 0,
                            currentHost = lastRes?.host ?: "",
                            totalHosts = totalHosts,
                            scannedHosts = (scannedCount / portsPerHost).coerceAtMost(totalHosts)
                        )
                    )
                }
            }
        }
    }.flowOn(Dispatchers.IO)
}
