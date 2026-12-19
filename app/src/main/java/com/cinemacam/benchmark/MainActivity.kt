package com.cinemacam.benchmark

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val BgDark = Color(0xFF0D0F12)
private val CardDark = Color(0xFF161A20)
private val BorderDark = Color(0xFF282E38)
private val AccentAmber = Color(0xFFF59E0B)
private val BadgePassBg = Color(0xFF064E3B)
private val BadgePassFg = Color(0xFF34D399)
private val BadgeWarnBg = Color(0xFF78350F)
private val BadgeWarnFg = Color(0xFFFBBF24)
private val BadgeFailBg = Color(0xFF7F1D1D)
private val BadgeFailFg = Color(0xFFF87171)

private val CinemaDarkScheme = darkColorScheme(
    primary = AccentAmber,
    onPrimary = Color(0xFF111317),
    background = BgDark,
    onBackground = Color(0xFFE5E7EB),
    surface = CardDark,
    onSurface = Color(0xFFE5E7EB)
)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = CinemaDarkScheme) {
                Surface(modifier = Modifier.fillMaxSize(), color = BgDark) {
                    BenchmarkScreen(
                        onKeepScreenOn = { keepOn ->
                            if (keepOn) {
                                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                            } else {
                                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                            }
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun BenchmarkScreen(onKeepScreenOn: (Boolean) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var uiState by remember { mutableStateOf(BenchmarkUiState()) }

    fun appendLog(msg: String) {
        val stamp = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        scope.launch(Dispatchers.Main) {
            uiState = uiState.copy(logs = uiState.logs + "[$stamp] $msg")
        }
    }

    fun launchBenchmark(hasCameraPermission: Boolean) {
        if (uiState.isRunning) return
        onKeepScreenOn(true)
        uiState = BenchmarkUiState(
            isRunning = true,
            currentPhase = "Starting Suites 1-4...",
            logs = emptyList(),
            badges = BenchmarkUiState.defaultBadges(),
            fullReportMarkdown = "",
            statusBanner = null
        )
        scope.launch {
            val report = try {
                BenchmarkOrchestrator.runFullBenchmark(
                    context = context,
                    hasCameraPermission = hasCameraPermission,
                    onPhase = { phase ->
                        scope.launch(Dispatchers.Main) {
                            uiState = uiState.copy(currentPhase = phase)
                        }
                    },
                    onLog = { line -> appendLog(line) },
                    onBadgesUpdated = { updated ->
                        scope.launch(Dispatchers.Main) {
                            uiState = uiState.copy(badges = updated)
                        }
                    }
                )
            } catch (t: Throwable) {
                appendLog("Fatal orchestrator error: ${t::class.java.simpleName}: ${t.message}")
                "# CinemaCam Benchmark Error\n\nUnhandled exception: `${t::class.java.simpleName}: ${t.message}`"
            } finally {
                withContext(Dispatchers.Main) {
                    onKeepScreenOn(false)
                }
            }

            // Auto-save an internal backup copy in app external documents
            val autoSavedPath = withContext(Dispatchers.IO) {
                runCatching {
                    val dir = context.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS)
                        ?: context.filesDir
                    val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                    val f = File(dir, "cinemacam_bench_$stamp.md")
                    f.writeText(report, Charsets.UTF_8)
                    f.absolutePath
                }.getOrNull()
            }

            withContext(Dispatchers.Main) {
                uiState = uiState.copy(
                    isRunning = false,
                    currentPhase = "Complete",
                    fullReportMarkdown = report,
                    statusBanner = if (autoSavedPath != null) {
                        "Report ready (auto-saved: $autoSavedPath)"
                    } else {
                        "Report ready"
                    }
                )
            }
        }
    }

    val cameraPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) {
            appendLog("CAMERA permission denied; Suites 2 & 3 will be reported as WARN.")
        }
        launchBenchmark(hasCameraPermission = granted)
    }

    val saveDocumentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("text/markdown")
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val md = uiState.fullReportMarkdown
        scope.launch(Dispatchers.IO) {
            val resultMsg = try {
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(md.toByteArray(Charsets.UTF_8))
                }
                "Saved Markdown report to $uri"
            } catch (t: Throwable) {
                "Save failed: ${t::class.java.simpleName}: ${t.message}"
            }
            withContext(Dispatchers.Main) {
                uiState = uiState.copy(statusBanner = resultMsg)
            }
        }
    }

    val outerScroll = rememberScrollState()
    val logListState = rememberLazyListState()
    LaunchedEffect(uiState.logs.size) {
        if (uiState.logs.isNotEmpty()) {
            logListState.animateScrollToItem(uiState.logs.lastIndex)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(outerScroll)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Header
        Column {
            Text(
                text = "CINEMACAM BENCHMARK",
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 1.2.sp,
                color = Color.White
            )
            Text(
                text = "${Build.MANUFACTURER} ${Build.MODEL} • Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) • Rust + GLES 3.1",
                fontSize = 12.sp,
                color = Color(0xFF9CA3AF)
            )
        }

        // Primary Action Button
        Button(
            onClick = {
                val hasPerm = ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.CAMERA
                ) == PackageManager.PERMISSION_GRANTED
                if (hasPerm) {
                    launchBenchmark(hasCameraPermission = true)
                } else {
                    cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                }
            },
            enabled = !uiState.isRunning,
            modifier = Modifier
                .fillMaxWidth()
                .height(54.dp),
            shape = RoundedCornerShape(10.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = AccentAmber,
                contentColor = Color(0xFF111317),
                disabledContainerColor = Color(0xFF374151),
                disabledContentColor = Color(0xFF9CA3AF)
            )
        ) {
            if (uiState.isRunning) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp,
                    color = AccentAmber
                )
                Spacer(modifier = Modifier.width(10.dp))
                Text(uiState.currentPhase, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
            } else {
                Text("RUN FULL BENCHMARK", fontWeight = FontWeight.Bold, fontSize = 15.sp, letterSpacing = 0.8.sp)
            }
        }

        // Executive Summary Badges Card
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(CardDark, RoundedCornerShape(10.dp))
                .border(1.dp, BorderDark, RoundedCornerShape(10.dp))
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = "EXECUTIVE SUMMARY",
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 1.sp,
                color = Color(0xFF9CA3AF)
            )
            for (item in uiState.badges) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                        Text(item.title, fontSize = 13.sp, color = Color(0xFFE5E7EB), fontWeight = FontWeight.Medium)
                        if (item.note.isNotBlank()) {
                            Text(item.note, fontSize = 11.sp, color = Color(0xFF6B7280))
                        }
                    }
                    StatusBadgePill(item.status)
                }
            }
        }

        // Copy / Save Report Buttons
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            OutlinedButton(
                onClick = {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("CinemaCam Report", uiState.fullReportMarkdown))
                    uiState = uiState.copy(statusBanner = "Full Markdown report copied to clipboard (${uiState.fullReportMarkdown.length} chars)")
                },
                enabled = !uiState.isRunning && uiState.fullReportMarkdown.isNotEmpty(),
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(8.dp)
            ) {
                Text("COPY FULL REPORT", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            }

            OutlinedButton(
                onClick = {
                    val modelSafe = (Build.MODEL ?: "device").replace(Regex("[^A-Za-z0-9._-]"), "_")
                    val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                    saveDocumentLauncher.launch("cinemacam_${modelSafe}_$stamp.md")
                },
                enabled = !uiState.isRunning && uiState.fullReportMarkdown.isNotEmpty(),
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(8.dp)
            ) {
                Text("SAVE REPORT (.md)", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            }
        }

        if (uiState.statusBanner != null) {
            Text(
                text = uiState.statusBanner!!,
                fontSize = 12.sp,
                color = BadgePassFg,
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0xFF0F2922), RoundedCornerShape(8.dp))
                    .padding(horizontal = 10.dp, vertical = 8.dp)
            )
        }

        // Live Status Log Console
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color(0xFF090B0E), RoundedCornerShape(10.dp))
                .border(1.dp, BorderDark, RoundedCornerShape(10.dp))
                .padding(10.dp)
        ) {
            Text(
                text = "LIVE STATUS LOG (${uiState.logs.size})",
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 1.sp,
                color = Color(0xFF9CA3AF)
            )
            Spacer(modifier = Modifier.height(6.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(260.dp)
            ) {
                if (uiState.logs.isEmpty()) {
                    Text(
                        text = "Tap RUN FULL BENCHMARK to execute Suites 1 -> 4 sequentially.",
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace,
                        color = Color(0xFF6B7280)
                    )
                } else {
                    LazyColumn(
                        state = logListState,
                        modifier = Modifier.fillMaxSize(),
                        verticalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        items(uiState.logs) { line ->
                            Text(
                                text = line,
                                fontSize = 11.sp,
                                lineHeight = 15.sp,
                                fontFamily = FontFamily.Monospace,
                                color = Color(0xFFD1D5DB)
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StatusBadgePill(status: BadgeStatus) {
    val (bg, fg) = when (status) {
        BadgeStatus.PASS -> BadgePassBg to BadgePassFg
        BadgeStatus.WARN, BadgeStatus.UNTESTED -> BadgeWarnBg to BadgeWarnFg
        BadgeStatus.FAIL -> BadgeFailBg to BadgeFailFg
    }
    Box(
        modifier = Modifier
            .background(bg, RoundedCornerShape(6.dp))
            .padding(horizontal = 10.dp, vertical = 4.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = status.displayLabel,
            color = fg,
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 0.6.sp
        )
    }
}
