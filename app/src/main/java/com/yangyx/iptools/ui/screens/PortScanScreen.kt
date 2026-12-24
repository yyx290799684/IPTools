package com.yangyx.iptools.ui.screens

import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.yangyx.iptools.data.tools.PortScanEngine
import com.yangyx.iptools.ui.viewmodel.MainViewModel

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PortScanScreen(viewModel: MainViewModel) {
    val target by viewModel.portScanTarget.collectAsStateWithLifecycle()
    val portsText by viewModel.portScanPortsText.collectAsStateWithLifecycle()
    val concurrencyText by viewModel.portScanConcurrencyText.collectAsStateWithLifecycle()
    val timeoutText by viewModel.portScanTimeoutText.collectAsStateWithLifecycle()
    val progress by viewModel.portScanProgress.collectAsStateWithLifecycle()
    val isRunning by viewModel.isPortScanRunning.collectAsStateWithLifecycle()
    val networkOverview by viewModel.networkOverview.collectAsStateWithLifecycle()

    val parsedHostCount = remember(target) {
        if (target.isBlank()) 0 else PortScanEngine.parseTargetHosts(target).size
    }
    val lanCidr = remember(networkOverview.lanNetworkCidr, networkOverview.rawLanIpV4) {
        if (networkOverview.lanNetworkCidr.isNotBlank()) {
            networkOverview.lanNetworkCidr
        } else if (networkOverview.rawLanIpV4.isNotBlank() && networkOverview.rawLanIpV4.contains(".")) {
            networkOverview.rawLanIpV4.substringBeforeLast(".") + ".0/24"
        } else {
            ""
        }
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        item {
            Text(
                text = "端口扫描 (Port Scanner)",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold
            )
        }

        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    OutlinedTextField(
                        value = target,
                        onValueChange = { viewModel.portScanTarget.value = it },
                        label = { Text("目标 IP / 域名 / 网段 (如 192.168.1.0/24)") },
                        placeholder = { Text("支持单IP、域名、CIDR(10.0.2.0/24) 或范围(192.168.1.1-50)") },
                        supportingText = {
                            if (target.contains("/") || target.contains("-") || target.contains(",")) {
                                Text(
                                    text = if (parsedHostCount >= PortScanEngine.MAX_SUBNET_HOSTS) {
                                        "已解析 $parsedHostCount 个主机 (单次最多扫描 ${PortScanEngine.MAX_SUBNET_HOSTS} 个主机)"
                                    } else {
                                        "已解析网段/目标: $parsedHostCount 个主机"
                                    },
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true
                    )

                    if (lanCidr.isNotBlank()) {
                        Spacer(modifier = Modifier.height(6.dp))
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            AssistChip(
                                onClick = { viewModel.portScanTarget.value = lanCidr },
                                label = { Text("当前网段: $lanCidr") }
                            )
                            AssistChip(
                                onClick = { viewModel.portScanTarget.value = "127.0.0.1" },
                                label = { Text("本机 127.0.0.1") }
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(12.dp))

                    OutlinedTextField(
                        value = portsText,
                        onValueChange = { viewModel.portScanPortsText.value = it },
                        label = { Text("待扫描端口 (如 80,443 或 1-1024 或 1-65535)") },
                        placeholder = { Text("例如 21, 22, 80, 443, 8000-8080 或 1-65535") },
                        modifier = Modifier.fillMaxWidth()
                    )

                    Spacer(modifier = Modifier.height(8.dp))

                    Text(
                        text = "快速预设模板:",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    Spacer(modifier = Modifier.height(4.dp))

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        AssistChip(
                            onClick = { viewModel.portScanPortsText.value = "21, 22, 80, 443, 3306, 6379, 8080, 3389" },
                            label = { Text("常用端口") }
                        )
                        AssistChip(
                            onClick = { viewModel.portScanPortsText.value = "1-1024" },
                            label = { Text("1-1024 常用低位") }
                        )
                        AssistChip(
                            onClick = { viewModel.portScanPortsText.value = "80, 443, 8000-8090, 8443, 8888, 9000" },
                            label = { Text("Web服务端口") }
                        )
                        AssistChip(
                            onClick = { viewModel.portScanPortsText.value = "1-65535" },
                            label = { Text("全端口 1-65535") }
                        )
                    }

                    Spacer(modifier = Modifier.height(12.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        OutlinedTextField(
                            value = concurrencyText,
                            onValueChange = { viewModel.portScanConcurrencyText.value = it },
                            label = { Text("并发线程数") },
                            placeholder = { Text("100") },
                            modifier = Modifier.weight(1f),
                            singleLine = true
                        )

                        OutlinedTextField(
                            value = timeoutText,
                            onValueChange = { viewModel.portScanTimeoutText.value = it },
                            label = { Text("超时时间 (ms)") },
                            placeholder = { Text("400") },
                            modifier = Modifier.weight(1f),
                            singleLine = true
                        )
                    }

                    Spacer(modifier = Modifier.height(16.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Button(
                            onClick = { viewModel.startPortScan() },
                            enabled = !isRunning,
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(imageVector = Icons.Default.PlayArrow, contentDescription = null)
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(if (isRunning) "扫描中..." else "开始端口扫描")
                        }

                        if (isRunning) {
                            Button(
                                onClick = { viewModel.stopPortScan() },
                                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                            ) {
                                Icon(imageVector = Icons.Default.Stop, contentDescription = null)
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("停止")
                            }
                        }
                    }
                }
            }
        }

        if (isRunning || progress != null) {
            val prog = progress
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.2f))
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        val total = prog?.totalPorts ?: 0
                        val scanned = prog?.scannedCount ?: 0
                        val openCount = prog?.openPorts?.size ?: 0
                        val currentP = prog?.currentPort ?: 0
                        val currentH = prog?.currentHost ?: ""
                        val totalHosts = prog?.totalHosts ?: 1
                        val percent = if (total > 0) (scanned.toFloat() / total * 100).toInt() else 0

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = when {
                                    !isRunning -> "扫描完成"
                                    totalHosts > 1 && currentH.isNotBlank() -> "正在探测: $currentH:$currentP"
                                    else -> "正在探测: 端口 $currentP"
                                },
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.weight(1f)
                            )
                            Text(
                                text = "$percent%",
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.ExtraBold,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }

                        Spacer(modifier = Modifier.height(8.dp))

                        LinearProgressIndicator(
                            progress = { if (total > 0) scanned.toFloat() / total else 0f },
                            modifier = Modifier.fillMaxWidth()
                        )

                        Spacer(modifier = Modifier.height(8.dp))

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = if (totalHosts > 1) {
                                    "主机: ${prog?.scannedHosts ?: 0}/$totalHosts | 探测: $scanned/$total"
                                } else {
                                    "已扫描: $scanned / $total 端口"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                text = "开放端口: $openCount 个",
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                }
            }
        }

        progress?.let { prog ->
            if (prog.openPorts.isNotEmpty()) {
                item {
                    val context = LocalContext.current
                    val clipboardManager = LocalClipboardManager.current

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "开放端口扫描结果 (${prog.openPorts.size} 个)",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary
                        )
                        IconButton(
                            onClick = {
                                val logText = prog.openPorts.joinToString("\n") { p ->
                                    val hostLabel = p.host.ifBlank { target }
                                    "$hostLabel:${p.port} | Service: ${p.serviceName} | Banner: ${p.banner}"
                                }
                                clipboardManager.setText(AnnotatedString(logText))
                                Toast.makeText(context, "已复制端口扫描结果", Toast.LENGTH_SHORT).show()
                            }
                        ) {
                            Icon(
                                imageVector = Icons.Default.ContentCopy,
                                contentDescription = "复制端口扫描日志",
                                modifier = Modifier.size(18.dp),
                                tint = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                }
            }

            items(prog.openPorts) { p ->
                val resultHost = p.host.ifBlank { target }
                val isMultiHost = prog.totalHosts > 1
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { viewModel.selectIpForAction(resultHost, "Port ${p.port}") },
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = if (isMultiHost) {
                                    "$resultHost:${p.port} (${p.serviceName})"
                                } else {
                                    "Port ${p.port} (${p.serviceName})"
                                },
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.primary
                            )
                            if (p.banner.isNotBlank()) {
                                Text(
                                    text = "Banner: ${p.banner}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        Text(
                            text = "${p.responseTimeMs} ms [OPEN]",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }
        }
    }
}
