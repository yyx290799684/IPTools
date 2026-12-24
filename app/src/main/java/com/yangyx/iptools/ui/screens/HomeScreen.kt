package com.yangyx.iptools.ui.screens

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.CellTower
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.DevicesOther
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.LaptopMac
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Print
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Router
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Smartphone
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.SportsEsports
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material.icons.filled.Upload
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material.icons.filled.WifiTethering
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.yangyx.iptools.ui.viewmodel.MainViewModel
import com.yangyx.iptools.ui.viewmodel.SpeedSample
import com.yangyx.iptools.ui.viewmodel.SpeedTimeRange
import kotlin.math.ceil
import kotlin.math.log10
import kotlin.math.pow

@Composable
fun HomeScreen(viewModel: MainViewModel) {
    val overview by viewModel.networkOverview.collectAsStateWithLifecycle()
    val publicV4 by viewModel.publicIpV4.collectAsStateWithLifecycle()
    val publicV6 by viewModel.publicIpV6.collectAsStateWithLifecycle()
    val publicV4Info by viewModel.publicIpV4Details.collectAsStateWithLifecycle()
    val publicV6Info by viewModel.publicIpV6Details.collectAsStateWithLifecycle()
    val speed by viewModel.currentSpeed.collectAsStateWithLifecycle()
    val lanProgress by viewModel.lanScanProgress.collectAsStateWithLifecycle()
    val isLanScanning by viewModel.isLanScanning.collectAsStateWithLifecycle()

    var hasLocationPermission by remember { mutableStateOf(false) }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { perms ->
        hasLocationPermission = perms[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
                perms[Manifest.permission.ACCESS_COARSE_LOCATION] == true
        viewModel.refreshNetworkOverview()
    }

    LaunchedEffect(Unit) {
        val permissions = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            permissions.add(Manifest.permission.READ_PHONE_STATE)
        }
        permissionLauncher.launch(permissions.toTypedArray())
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // Refresh Header
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text(
                        text = "设备网络概览",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onBackground
                    )
                    Text(
                        text = "实时感知 LAN、WAN (IPv4/v6) & 信号指标",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                IconButton(onClick = {
                    viewModel.refreshNetworkOverview()
                    viewModel.fetchPublicIps()
                }) {
                    Icon(imageVector = Icons.Default.Refresh, contentDescription = "刷新")
                }
            }
        }

        // Real-time Traffic Speed Widget with Polished Line Chart
        item {
            val samples by viewModel.speedSamples.collectAsStateWithLifecycle()
            val timeRange by viewModel.selectedSpeedRange.collectAsStateWithLifecycle()
            val isDark = MaterialTheme.colorScheme.surface.luminance() < 0.5f

            val downloadColor = if (isDark) Color(0xFF34D399) else Color(0xFF059669)
            val uploadColor = if (isDark) Color(0xFFC084FC) else Color(0xFF7C3AED)

            val latestTs = samples.lastOrNull()?.timestampMs ?: System.currentTimeMillis()
            val cutoff = latestTs - (timeRange.seconds * 1000L)
            val visibleSamples = remember(samples, timeRange) {
                samples.filter { it.timestampMs >= cutoff }
            }
            val peakDl = remember(visibleSamples) { visibleSamples.maxOfOrNull { it.downloadBytesPerSec } ?: 0L }
            val peakUl = remember(visibleSamples) { visibleSamples.maxOfOrNull { it.uploadBytesPerSec } ?: 0L }

            Surface(
                shape = RoundedCornerShape(20.dp),
                color = if (isDark) {
                    MaterialTheme.colorScheme.surface
                } else {
                    MaterialTheme.colorScheme.surface
                },
                border = BorderStroke(
                    width = 1.dp,
                    color = MaterialTheme.colorScheme.primary.copy(alpha = if (isDark) 0.22f else 0.14f)
                ),
                tonalElevation = 3.dp,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier
                        .background(
                            brush = Brush.verticalGradient(
                                colors = listOf(
                                    MaterialTheme.colorScheme.primaryContainer.copy(alpha = if (isDark) 0.28f else 0.35f),
                                    Color.Transparent
                                )
                            )
                        )
                        .padding(16.dp)
                ) {
                    // Header Row: Icon Badge, Title & Time Range Filter
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)
                            ) {
                                Box(modifier = Modifier.padding(7.dp)) {
                                    Icon(
                                        imageVector = Icons.Default.Speed,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                            Spacer(modifier = Modifier.width(10.dp))
                            Column {
                                Text(
                                    text = "实时网速与流量",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    text = "实时监控上下行吞吐速率",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }

                        // Dropdown Range Selector
                        var dropdownExpanded by remember { mutableStateOf(false) }
                        Box {
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                                border = BorderStroke(
                                    width = 1.dp,
                                    color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f)
                                ),
                                modifier = Modifier.clickable { dropdownExpanded = true }
                            ) {
                                Row(
                                    modifier = Modifier.padding(start = 10.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = timeRange.label,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                    Icon(
                                        imageVector = Icons.Default.ArrowDropDown,
                                        contentDescription = "选择时间范围",
                                        modifier = Modifier.size(16.dp),
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                            DropdownMenu(
                                expanded = dropdownExpanded,
                                onDismissRequest = { dropdownExpanded = false }
                            ) {
                                SpeedTimeRange.values().forEach { range ->
                                    DropdownMenuItem(
                                        text = {
                                            Text(
                                                text = range.label,
                                                fontWeight = if (timeRange == range) FontWeight.Bold else FontWeight.Normal,
                                                color = if (timeRange == range) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                                            )
                                        },
                                        onClick = {
                                            viewModel.selectedSpeedRange.value = range
                                            dropdownExpanded = false
                                        }
                                    )
                                }
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(14.dp))

                    // Two Color-Coded Metric Pills
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        SpeedMetricCard(
                            modifier = Modifier.weight(1f),
                            icon = Icons.Default.Download,
                            label = "实时下载",
                            value = formatBytesRate(speed.downloadSpeedBytesPerSec),
                            peakText = "峰值 ${formatBytesRate(peakDl)}",
                            accentColor = downloadColor
                        )
                        SpeedMetricCard(
                            modifier = Modifier.weight(1f),
                            icon = Icons.Default.Upload,
                            label = "实时上传",
                            value = formatBytesRate(speed.uploadSpeedBytesPerSec),
                            peakText = "峰值 ${formatBytesRate(peakUl)}",
                            accentColor = uploadColor
                        )
                    }

                    Spacer(modifier = Modifier.height(14.dp))

                    // Smooth Gradient Line Chart Component
                    SpeedTrafficChart(
                        samples = visibleSamples,
                        timeRangeSec = timeRange.seconds,
                        downloadColor = downloadColor,
                        uploadColor = uploadColor,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(176.dp)
                    )
                }
            }
        }

        // IP Network Addresses (IPv4 & IPv6 Dual-Stack Support)
        item {
            Text(
                text = "网络 IP 地址 (Dual-Stack IPv4/IPv6)",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
        }

        // IPv4 Row
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                val lanV4Subtitle = buildString {
                    if (overview.lanSubnetMask.isNotBlank()) {
                        append("掩码: ${overview.lanSubnetMask}")
                    }
                    if (overview.lanGateway.isNotBlank()) {
                        if (isNotEmpty()) append(" • ")
                        append("网关: ${overview.lanGateway}")
                    }
                }

                IpCard(
                    modifier = Modifier.weight(1f),
                    title = "局域网 IPv4",
                    ip = overview.lanIpV4,
                    subtitle = lanV4Subtitle,
                    icon = Icons.Default.Router,
                    tag = if (overview.lanPrefixLength > 0) "/${overview.lanPrefixLength}" else "LAN",
                    onIpClick = { viewModel.selectIpForAction(overview.lanIpV4, "LAN IPv4") }
                )
                IpCard(
                    modifier = Modifier.weight(1f),
                    title = "公网 IPv4 (zxinc)",
                    ip = publicV4,
                    subtitle = publicV4Info?.displayLocation ?: "",
                    icon = Icons.Default.Public,
                    tag = "WAN v4",
                    onIpClick = { viewModel.selectIpForAction(publicV4, "Public IPv4") }
                )
            }
        }

        // IPv6 Row (Smart merge when local & public IPv6 are identical)
        item {
            val lanV6Valid = overview.rawLanIpV6.isNotBlank() && !overview.rawLanIpV6.contains("未配置") && !overview.rawLanIpV6.contains("未")
            val publicV6Valid = publicV6.isNotBlank() && !publicV6.contains("未配置") && !publicV6.contains("查询") && !publicV6.contains("无")

            val cleanLanV6 = overview.lanIpV6.substringBefore("/").trim()
            val cleanPubV6 = publicV6.substringBefore("/").trim()

            val isIpv6Identical = lanV6Valid && publicV6Valid && (
                cleanLanV6.equals(cleanPubV6, ignoreCase = true) ||
                cleanLanV6.take(16).equals(cleanPubV6.take(16), ignoreCase = true)
            )

            if (isIpv6Identical) {
                // Merged IPv6 Card
                val mergedIp = if (overview.lanIpV6.contains("/")) overview.lanIpV6 else publicV6
                IpCard(
                    modifier = Modifier.fillMaxWidth(),
                    title = "直通 IPv6 全球单播地址 (局网与公网一致)",
                    ip = mergedIp,
                    subtitle = (publicV6Info?.displayLocation?.takeIf { it.isNotBlank() } ?: "全球独立直连") + " • 本地网卡与外网公网直通",
                    icon = Icons.Default.Language,
                    tag = if (overview.lanPrefixLengthV6 > 0) "/${overview.lanPrefixLengthV6}" else "IPv6 GUA",
                    onIpClick = { viewModel.selectIpForAction(mergedIp, "IPv6 Global Address") }
                )
            } else if (lanV6Valid && publicV6Valid) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    IpCard(
                        modifier = Modifier.weight(1f),
                        title = "局域网 IPv6",
                        ip = overview.lanIpV6,
                        icon = Icons.Default.Language,
                        tag = if (overview.lanPrefixLengthV6 > 0) "/${overview.lanPrefixLengthV6}" else "LAN v6",
                        onIpClick = { viewModel.selectIpForAction(overview.lanIpV6, "LAN IPv6") }
                    )
                    IpCard(
                        modifier = Modifier.weight(1f),
                        title = "公网外网 IPv6",
                        ip = publicV6,
                        subtitle = publicV6Info?.displayLocation ?: "",
                        icon = Icons.Default.Public,
                        tag = "WAN v6",
                        onIpClick = { viewModel.selectIpForAction(publicV6, "Public IPv6") }
                    )
                }
            } else if (publicV6Valid) {
                IpCard(
                    modifier = Modifier.fillMaxWidth(),
                    title = "公网外网 IPv6 (zxinc)",
                    ip = publicV6,
                    subtitle = publicV6Info?.displayLocation ?: "",
                    icon = Icons.Default.Public,
                    tag = "WAN v6",
                    onIpClick = { viewModel.selectIpForAction(publicV6, "Public IPv6") }
                )
            } else if (lanV6Valid) {
                IpCard(
                    modifier = Modifier.fillMaxWidth(),
                    title = "局域网 IPv6",
                    ip = overview.lanIpV6,
                    icon = Icons.Default.Language,
                    tag = if (overview.lanPrefixLengthV6 > 0) "/${overview.lanPrefixLengthV6}" else "LAN v6",
                    onIpClick = { viewModel.selectIpForAction(overview.lanIpV6, "LAN IPv6") }
                )
            } else {
                IpCard(
                    modifier = Modifier.fillMaxWidth(),
                    title = "IPv6 地址",
                    ip = "未配置 / 无 IPv6 连接",
                    subtitle = "当前网络环境未分配公网或局域网 IPv6",
                    icon = Icons.Default.Language,
                    tag = "None",
                    onIpClick = {}
                )
            }
        }

        // Wireless Signal Strength Info (Wi-Fi & Cellular)
        item {
            Text(
                text = "无线与信号状态 (Signal Quality)",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
        }

        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    // Wi-Fi details
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Default.Wifi,
                            contentDescription = null,
                            tint = if (overview.isWifiActive) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Wi-Fi: ${overview.wifiSsid}",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = "BSSID: ${overview.wifiBssid} | ${overview.wifiFrequency} MHz | ${overview.wifiLinkSpeed} Mbps",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Column(horizontalAlignment = Alignment.End) {
                            Text(
                                text = "${overview.wifiRssi} dBm",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.primary
                            )
                            Text(
                                text = "信号等级 ${overview.wifiSignalLevel}/4",
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(12.dp))

                    // Cellular Signal details
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Default.CellTower,
                            contentDescription = null,
                            tint = if (overview.isCellularActive) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.outline
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "基站无线: ${overview.cellularOperator} (${overview.cellularNetworkType})",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = "网络类型: ${overview.cellularNetworkType} | 接口: ${overview.interfaceName}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Column(horizontalAlignment = Alignment.End) {
                            Text(
                                text = "${overview.cellularRssi} dBm",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.tertiary
                            )
                            Text(
                                text = "信号等级 ${overview.cellularSignalLevel}/4",
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }

                    if (!hasLocationPermission) {
                        Spacer(modifier = Modifier.height(8.dp))
                        OutlinedButton(
                            onClick = {
                                permissionLauncher.launch(
                                    arrayOf(
                                        Manifest.permission.ACCESS_FINE_LOCATION,
                                        Manifest.permission.ACCESS_COARSE_LOCATION
                                    )
                                )
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(imageVector = Icons.Default.Security, contentDescription = null)
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("授权位置权限以获取准确基站/Wi-Fi名称")
                        }
                    }
                }
            }
        }

        // Quick Subnet Devices Discovery
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "局域网在线设备",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Button(
                    onClick = { viewModel.scanLanSubnet() },
                    enabled = !isLanScanning
                ) {
                    Icon(imageVector = Icons.Default.WifiTethering, contentDescription = null)
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(if (isLanScanning) "扫描中..." else "扫描局域网")
                }
            }
        }

        lanProgress?.let { prog ->
            item {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = prog.phaseLabel,
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.weight(1f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "${prog.scannedIpsCount}/${prog.totalIps} (${prog.aliveHosts.size}台)",
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.Bold
                            )
                        }
                        Spacer(modifier = Modifier.height(6.dp))
                        LinearProgressIndicator(
                            progress = { if (prog.totalIps > 0) prog.scannedIpsCount.toFloat() / prog.totalIps else 0f },
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            }

            items(prog.aliveHosts, key = { it.ip }) { device ->
                val hintLower = device.osHint.lowercase()
                val deviceIcon = when {
                    device.isLocalDevice -> Icons.Default.Smartphone
                    hintLower.contains("路由器") || hintLower.contains("网关") || hintLower.contains("网络设备") -> Icons.Default.Router
                    hintLower.contains("nas") || hintLower.contains("存储") -> Icons.Default.Storage
                    hintLower.contains("打印机") -> Icons.Default.Print
                    hintLower.contains("监控") || hintLower.contains("摄像头") -> Icons.Default.Videocam
                    hintLower.contains("电视") || hintLower.contains("媒体") -> Icons.Default.Tv
                    hintLower.contains("游戏") || hintLower.contains("xbox") -> Icons.Default.SportsEsports
                    hintLower.contains("apple") || hintLower.contains("mac") -> Icons.Default.LaptopMac
                    hintLower.contains("ios") || hintLower.contains("android") || hintLower.contains("移动") -> Icons.Default.Smartphone
                    hintLower.contains("windows") || hintLower.contains("pc") -> Icons.Default.Computer
                    hintLower.contains("linux") || hintLower.contains("服务器") -> Icons.Default.Memory
                    else -> Icons.Default.DevicesOther
                }
                val badgeColor = when {
                    device.isLocalDevice -> MaterialTheme.colorScheme.primary
                    hintLower.contains("windows") || hintLower.contains("pc") -> Color(0xFF0078D4)
                    hintLower.contains("linux") || hintLower.contains("服务器") -> Color(0xFFE65100)
                    hintLower.contains("路由器") || hintLower.contains("网关") || hintLower.contains("网络设备") -> Color(0xFF00897B)
                    hintLower.contains("apple") || hintLower.contains("mac") || hintLower.contains("ios") -> Color(0xFF5E35B1)
                    hintLower.contains("nas") || hintLower.contains("存储") -> Color(0xFF1E88E5)
                    hintLower.contains("android") || hintLower.contains("移动") -> Color(0xFF2E7D32)
                    hintLower.contains("打印机") -> Color(0xFF6D4C41)
                    hintLower.contains("监控") || hintLower.contains("摄像头") -> Color(0xFFC62828)
                    hintLower.contains("电视") || hintLower.contains("媒体") -> Color(0xFF7B1FA2)
                    hintLower.contains("iot") || hintLower.contains("智能家居") -> Color(0xFF00838F)
                    else -> MaterialTheme.colorScheme.secondary
                }
                val displayName = when {
                    device.hostname.isNotBlank() -> device.hostname
                    device.vendor.isNotBlank() -> "${device.vendor} 设备"
                    else -> ""
                }
                val metaParts = buildList {
                    if (device.vendor.isNotBlank() && device.hostname.isNotBlank() &&
                        !device.hostname.contains(device.vendor, ignoreCase = true)
                    ) {
                        add(device.vendor)
                    }
                    if (device.mac.isNotBlank()) {
                        add(if (device.isRandomizedMac) "${device.mac} (随机)" else device.mac)
                    }
                    if (device.latencyMs > 0) {
                        add("${device.latencyMs}ms")
                    }
                }

                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { viewModel.selectIpForAction(device.ip, "Local Subnet") },
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = badgeColor.copy(alpha = 0.12f)
                        ) {
                            Box(modifier = Modifier.padding(8.dp)) {
                                Icon(
                                    imageVector = deviceIcon,
                                    contentDescription = device.osHint,
                                    tint = badgeColor,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    text = device.ip,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold
                                )
                                if (device.isLocalDevice) {
                                    Surface(
                                        shape = RoundedCornerShape(6.dp),
                                        color = MaterialTheme.colorScheme.primaryContainer
                                    ) {
                                        Text(
                                            text = "本机",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                                            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                                        )
                                    }
                                } else if (device.isGateway) {
                                    Surface(
                                        shape = RoundedCornerShape(6.dp),
                                        color = MaterialTheme.colorScheme.tertiaryContainer
                                    ) {
                                        Text(
                                            text = "网关",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onTertiaryContainer,
                                            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                                        )
                                    }
                                }
                                if (device.sourceTag.isNotBlank() && !device.isLocalDevice) {
                                    Text(
                                        text = device.sourceTag,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = if (displayName.isNotBlank()) displayName else "未广播设备名",
                                style = MaterialTheme.typography.bodySmall,
                                color = if (displayName.isNotBlank()) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Surface(
                                    shape = RoundedCornerShape(6.dp),
                                    color = badgeColor.copy(alpha = 0.12f)
                                ) {
                                    Text(
                                        text = device.osHint,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = badgeColor,
                                        fontWeight = FontWeight.Medium,
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                    )
                                }
                                if (metaParts.isNotEmpty()) {
                                    Text(
                                        text = metaParts.joinToString(" · "),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                        Icon(
                            imageVector = Icons.Default.ChevronRight,
                            contentDescription = "查看操作",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SpeedMetricCard(
    modifier: Modifier = Modifier,
    icon: ImageVector,
    label: String,
    value: String,
    peakText: String,
    accentColor: Color
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = accentColor.copy(alpha = 0.09f),
        border = BorderStroke(1.dp, accentColor.copy(alpha = 0.22f)),
        modifier = modifier
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Surface(
                shape = CircleShape,
                color = accentColor.copy(alpha = 0.16f)
            ) {
                Box(modifier = Modifier.padding(7.dp)) {
                    Icon(
                        imageVector = icon,
                        contentDescription = label,
                        tint = accentColor,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }
            Spacer(modifier = Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1
                )
                Text(
                    text = value,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.ExtraBold,
                    color = accentColor,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = peakText,
                    fontSize = 10.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun IpCard(
    modifier: Modifier = Modifier,
    title: String,
    ip: String,
    subtitle: String = "",
    icon: ImageVector,
    tag: String,
    onIpClick: () -> Unit
) {
    Card(
        modifier = modifier.clickable { onIpClick() },
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f))
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(imageVector = icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                Surface(
                    shape = MaterialTheme.shapes.extraSmall,
                    color = MaterialTheme.colorScheme.primaryContainer
                ) {
                    Text(
                        text = tag,
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                        color = MaterialTheme.colorScheme.onPrimaryContainer
                    )
                }
            }
            Spacer(modifier = Modifier.height(8.dp))
            Text(text = title, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(
                text = ip,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Bold,
                fontSize = 13.sp,
                color = MaterialTheme.colorScheme.onSurface
            )
            if (subtitle.isNotBlank()) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 2
                )
            }
        }
    }
}

private fun formatBytesRate(bytesPerSec: Long): String {
    val kb = bytesPerSec / 1024f
    return if (kb > 1024) {
        String.format("%.2f MB/s", kb / 1024f)
    } else {
        String.format("%.1f KB/s", kb)
    }
}

private fun formatBytesRateCompact(bytesPerSec: Float): String {
    return when {
        bytesPerSec <= 0f -> "0"
        bytesPerSec >= 1024f * 1024f -> {
            val mb = bytesPerSec / (1024f * 1024f)
            if (mb >= 10f) String.format("%.0f MB/s", mb) else String.format("%.1f MB/s", mb)
        }
        bytesPerSec >= 1024f -> {
            val kb = bytesPerSec / 1024f
            if (kb >= 100f) String.format("%.0f KB/s", kb) else String.format("%.0f KB/s", kb)
        }
        else -> String.format("%.0f B/s", bytesPerSec)
    }
}

/**
 * Computes a clean, human-readable upper Y-axis bound (e.g. 10KB/s, 50KB/s, 200KB/s, 1MB/s, 5MB/s).
 */
private fun niceCeilingBytes(rawMax: Long): Float {
    if (rawMax <= 1024L * 10L) return (1024L * 10L).toFloat()
    val exp = 10.0.pow(kotlin.math.floor(log10(rawMax.toDouble())))
    val fraction = rawMax / exp
    val niceFraction = when {
        fraction <= 1.0 -> 1.0
        fraction <= 2.0 -> 2.0
        fraction <= 2.5 -> 2.5
        fraction <= 5.0 -> 5.0
        else -> 10.0
    }
    val rawNice = niceFraction * exp
    return ceil(rawNice / 1024.0).toFloat() * 1024f
}

private fun buildSmoothSeriesPath(points: List<Offset>): Path {
    val path = Path()
    if (points.isEmpty()) return path
    path.moveTo(points.first().x, points.first().y)
    if (points.size == 1) return path
    for (i in 0 until points.size - 1) {
        val p0 = points[i]
        val p1 = points[i + 1]
        val controlX = (p0.x + p1.x) / 2f
        path.cubicTo(
            controlX, p0.y,
            controlX, p1.y,
            p1.x, p1.y
        )
    }
    return path
}

@Composable
fun SpeedTrafficChart(
    samples: List<SpeedSample>,
    timeRangeSec: Int,
    modifier: Modifier = Modifier,
    downloadColor: Color = Color(0xFF34D399),
    uploadColor: Color = Color(0xFFC084FC)
) {
    val isDark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    val gridColor = MaterialTheme.colorScheme.onSurface.copy(alpha = if (isDark) 0.10f else 0.08f)
    val baselineColor = MaterialTheme.colorScheme.onSurface.copy(alpha = if (isDark) 0.18f else 0.14f)
    val labelColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f)
    val dotCenterColor = MaterialTheme.colorScheme.surface

    val maxDl = samples.maxOfOrNull { it.downloadBytesPerSec } ?: 0L
    val maxUl = samples.maxOfOrNull { it.uploadBytesPerSec } ?: 0L
    val maxRate = remember(maxDl, maxUl) { niceCeilingBytes(maxOf(maxDl, maxUl)) }

    val startLabel = remember(timeRangeSec) {
        if (timeRangeSec >= 60) "-${timeRangeSec / 60}m" else "-${timeRangeSec}s"
    }
    val midLabel = remember(timeRangeSec) {
        val half = timeRangeSec / 2
        if (half >= 60) {
            val mins = half / 60
            val secs = half % 60
            if (secs == 0) "-${mins}m" else "-${mins}m${secs}s"
        } else {
            "-${half}s"
        }
    }

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = if (isDark) {
            Color(0xFF14131A).copy(alpha = 0.85f)
        } else {
            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f)
        },
        border = BorderStroke(
            width = 1.dp,
            color = MaterialTheme.colorScheme.outline.copy(alpha = if (isDark) 0.16f else 0.12f)
        ),
        modifier = modifier
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 12.dp, vertical = 10.dp)
        ) {
            // Top bar: Compact pill legend & scale indicator
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(downloadColor)
                        )
                        Spacer(modifier = Modifier.width(5.dp))
                        Text(
                            text = "下载",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(uploadColor)
                        )
                        Spacer(modifier = Modifier.width(5.dp))
                        Text(
                            text = "上传",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }

                Text(
                    text = "量程 ${formatBytesRateCompact(maxRate)}",
                    fontSize = 10.sp,
                    color = labelColor,
                    fontFamily = FontFamily.Monospace
                )
            }

            Spacer(modifier = Modifier.height(8.dp))

            // Main chart area: Y-axis labels + smooth dual-series Canvas
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
            ) {
                // Y-axis ticks
                Column(
                    modifier = Modifier
                        .fillMaxHeight()
                        .widthIn(min = 42.dp)
                        .padding(end = 8.dp),
                    verticalArrangement = Arrangement.SpaceBetween,
                    horizontalAlignment = Alignment.End
                ) {
                    Text(
                        text = formatBytesRateCompact(maxRate),
                        fontSize = 9.sp,
                        color = labelColor,
                        fontFamily = FontFamily.Monospace
                    )
                    Text(
                        text = formatBytesRateCompact(maxRate * 0.5f),
                        fontSize = 9.sp,
                        color = labelColor,
                        fontFamily = FontFamily.Monospace
                    )
                    Text(
                        text = "0",
                        fontSize = 9.sp,
                        color = labelColor,
                        fontFamily = FontFamily.Monospace
                    )
                }

                // Plot canvas
                Box(modifier = Modifier.weight(1f).fillMaxSize()) {
                    if (samples.size < 2) {
                        Box(
                            modifier = Modifier.fillMaxSize(),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = "正在采集实时网速曲线...",
                                style = MaterialTheme.typography.bodySmall,
                                color = labelColor
                            )
                        }
                    }

                    Canvas(modifier = Modifier.fillMaxSize()) {
                        val width = size.width
                        val height = size.height
                        val topPad = 4.dp.toPx()
                        val bottomPad = 3.dp.toPx()
                        val plotHeight = (height - topPad - bottomPad).coerceAtLeast(1f)

                        val dashEffect = PathEffect.dashPathEffect(floatArrayOf(8f, 8f), 0f)

                        // Dashed horizontal gridlines (100%, 50%)
                        listOf(0f, 0.5f).forEach { ratio ->
                            val y = topPad + plotHeight * ratio
                            drawLine(
                                color = gridColor,
                                start = Offset(0f, y),
                                end = Offset(width, y),
                                strokeWidth = 1.dp.toPx(),
                                pathEffect = dashEffect
                            )
                        }

                        // Subtle solid baseline (0%)
                        val baseY = topPad + plotHeight
                        drawLine(
                            color = baselineColor,
                            start = Offset(0f, baseY),
                            end = Offset(width, baseY),
                            strokeWidth = 1.dp.toPx()
                        )

                        if (samples.size >= 2) {
                            val endTime = samples.last().timestampMs
                            val startTime = endTime - (timeRangeSec * 1000L)
                            val timeSpan = (endTime - startTime).coerceAtLeast(1000L).toFloat()

                            fun toPoints(selector: (SpeedSample) -> Long): List<Offset> {
                                return samples.map { s ->
                                    val xRatio = ((s.timestampMs - startTime) / timeSpan).coerceIn(0f, 1f)
                                    val yRatio = (selector(s).toFloat() / maxRate).coerceIn(0f, 1f)
                                    Offset(
                                        x = xRatio * width,
                                        y = baseY - (yRatio * plotHeight)
                                    )
                                }
                            }

                            val dlPoints = toPoints { it.downloadBytesPerSec }
                            val ulPoints = toPoints { it.uploadBytesPerSec }

                            fun drawSeries(points: List<Offset>, color: Color, fillTopAlpha: Float) {
                                val linePath = buildSmoothSeriesPath(points)

                                // Gradient area fill beneath curve
                                val fillPath = Path().apply {
                                    addPath(linePath)
                                    lineTo(points.last().x, baseY)
                                    lineTo(points.first().x, baseY)
                                    close()
                                }
                                drawPath(
                                    path = fillPath,
                                    brush = Brush.verticalGradient(
                                        colors = listOf(
                                            color.copy(alpha = fillTopAlpha),
                                            color.copy(alpha = 0.02f)
                                        ),
                                        startY = topPad,
                                        endY = baseY
                                    )
                                )

                                // Smooth curve stroke
                                drawPath(
                                    path = linePath,
                                    color = color,
                                    style = Stroke(
                                        width = 2.2.dp.toPx(),
                                        cap = StrokeCap.Round,
                                        join = StrokeJoin.Round
                                    )
                                )

                                // Glowing live endpoint dot
                                val tip = points.last()
                                drawCircle(
                                    color = color.copy(alpha = 0.25f),
                                    radius = 6.dp.toPx(),
                                    center = tip
                                )
                                drawCircle(
                                    color = color,
                                    radius = 3.5.dp.toPx(),
                                    center = tip
                                )
                                drawCircle(
                                    color = dotCenterColor,
                                    radius = 1.6.dp.toPx(),
                                    center = tip
                                )
                            }

                            // Draw Upload first, Download on top so both stay crisp and readable
                            drawSeries(ulPoints, uploadColor, if (isDark) 0.28f else 0.18f)
                            drawSeries(dlPoints, downloadColor, if (isDark) 0.34f else 0.22f)
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(4.dp))

            // X-axis time markers aligned with chart area
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 50.dp),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(text = startLabel, fontSize = 9.sp, color = labelColor, fontFamily = FontFamily.Monospace)
                Text(text = midLabel, fontSize = 9.sp, color = labelColor, fontFamily = FontFamily.Monospace)
                Text(text = "现在", fontSize = 9.sp, color = labelColor, fontWeight = FontWeight.Medium)
            }
        }
    }
}

