package com.example.problemdetector

import android.app.Activity
import android.app.ActivityManager
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.PowerManager
import android.os.StatFs
import android.provider.Settings
import android.view.Display
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import java.util.concurrent.TimeUnit

// ==========================================
// MECHANIC THEME PALETTE (OBD-II WORKSHOP)
// ==========================================
val MechBg = Color(0xFF0D1117)
val MechPanel = Color(0xFF161B22)
val MechBorder = Color(0xFF30363D)
val MechAmber = Color(0xFFFF9800)
val MechGreen = Color(0xFF00E676)
val MechRed = Color(0xFFFF3B30)
val MechCyan = Color(0xFF29B6F6)
val MechText = Color(0xFFE6EDF3)
val MechMuted = Color(0xFF8B949E)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    background = MechBg,
                    surface = MechPanel,
                    primary = MechAmber,
                    onPrimary = Color.Black,
                    onBackground = MechText,
                    onSurface = MechText
                )
            ) {
                Surface(modifier = Modifier.fillMaxSize(), color = MechBg) {
                    ProblemDetectorApp()
                }
            }
        }
    }
}

// ==========================================
// 1. DATA MODELS & NAVIGATION
// ==========================================
enum class Severity { HIGH, MEDIUM, LOW }
enum class MainTab { SCANNER, SCREEN_BAY, TELEMETRY }
enum class ActiveTest { NONE, TOUCH_GRID, DEAD_PIXEL, MULTI_TOUCH, BURN_IN, GRADIENT, REFRESH_RATE }

data class DeviceSnapshot(
    val batteryLevel: Int,
    val batteryTempC: Float,
    val batteryVoltageMv: Int,
    val batteryHealth: String,
    val isCharging: Boolean,
    val thermalStatus: String,
    val isThrottling: Boolean,
    val ramUsedPercent: Int,
    val ramTotalGb: Float,
    val isLowRam: Boolean,
    val freeStoragePercent: Int,
    val freeStorageGb: Float,
    val totalStorageGb: Float,
    val currentHz: Float,
    val maxHz: Float,
    val brightnessPercent: Int,
    val suspiciousApps: List<String>,
    val heavyApps24h: List<Pair<String, Long>>
)

data class Diagnosis(
    val dtcCode: String,
    val title: String,
    val confidence: Int,
    val severity: Severity,
    val evidence: List<String>,
    val fix: String
)

// ==========================================
// 2. SYSTEM DATA COLLECTOR
// ==========================================
fun collectDeviceData(context: Context): DeviceSnapshot {
    val bat = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
    val level = bat?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
    val tempC = (bat?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10f
    val voltageMv = bat?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0) ?: 0
    val status = bat?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
    val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
    val health = when (bat?.getIntExtra(BatteryManager.EXTRA_HEALTH, -1)) {
        BatteryManager.BATTERY_HEALTH_GOOD -> "GOOD"
        BatteryManager.BATTERY_HEALTH_OVERHEAT -> "OVERHEAT"
        BatteryManager.BATTERY_HEALTH_DEAD -> "DEAD"
        BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE -> "OVER-VOLT"
        else -> "UNKNOWN"
    }

    val (thermalStatus, isThrottling) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        when (pm.currentThermalStatus) {
            PowerManager.THERMAL_STATUS_NONE -> "NORMAL" to false
            PowerManager.THERMAL_STATUS_LIGHT -> "WARM" to false
            PowerManager.THERMAL_STATUS_MODERATE -> "HOT (THROTTLE)" to true
            PowerManager.THERMAL_STATUS_SEVERE -> "SEVERE THROTTLE" to true
            PowerManager.THERMAL_STATUS_CRITICAL -> "CRITICAL HEAT" to true
            else -> "UNKNOWN" to false
        }
    } else "N/A" to false

    val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
    val mem = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
    val ramUsedPercent = (((mem.totalMem - mem.availMem).toDouble() / mem.totalMem) * 100).toInt()
    val ramTotalGb = (mem.totalMem / (1024.0 * 1024.0 * 1024.0)).toFloat()

    val stat = StatFs(Environment.getDataDirectory().path)
    val freeStoragePercent = ((stat.availableBytes.toDouble() / stat.totalBytes) * 100).toInt()
    val freeStorageGb = (stat.availableBytes / (1024.0 * 1024.0 * 1024.0)).toFloat()
    val totalStorageGb = (stat.totalBytes / (1024.0 * 1024.0 * 1024.0)).toFloat()

    val dm = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
    val display = dm.getDisplay(Display.DEFAULT_DISPLAY)
    val currentHz = display?.refreshRate ?: 60f
    val maxHz = display?.supportedModes?.maxOfOrNull { it.refreshRate } ?: currentHz
    val rawBright = runCatching {
        Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS)
    }.getOrDefault(128)
    val brightnessPercent = ((rawBright / 255f) * 100).toInt().coerceIn(0, 100)

    val pm = context.packageManager
    val suspicious = mutableListOf<String>()
    for (pkg in pm.getInstalledPackages(PackageManager.GET_PERMISSIONS)) {
        val info = pkg.applicationInfo ?: continue
        if ((info.flags and ApplicationInfo.FLAG_SYSTEM) != 0) continue
        val installer = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { pm.getInstallSourceInfo(pkg.packageName).installingPackageName }.getOrNull()
        } else {
            @Suppress("DEPRECATION") pm.getInstallerPackageName(pkg.packageName)
        }
        val isSideloaded = installer != "com.android.vending" && installer != "com.google.android.packageinstaller"
        val perms = pkg.requestedPermissions?.toSet() ?: emptySet()
        val risky = perms.contains("android.permission.SYSTEM_ALERT_WINDOW") ||
            perms.contains("android.permission.BIND_ACCESSIBILITY_SERVICE")
        if (isSideloaded && risky) suspicious.add(info.loadLabel(pm).toString())
    }

    val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
    val now = System.currentTimeMillis()
    val stats = usm.queryUsageStats(UsageStatsManager.INTERVAL_DAILY, now - TimeUnit.HOURS.toMillis(24), now) ?: emptyList()
    val heavyApps = stats
        .filter { it.totalTimeInForeground >= TimeUnit.MINUTES.toMillis(120) }
        .sortedByDescending { it.totalTimeInForeground }
        .take(4)
        .map { it.packageName to TimeUnit.MILLISECONDS.toMinutes(it.totalTimeInForeground) }

    return DeviceSnapshot(
        level, tempC, voltageMv, health, isCharging,
        thermalStatus, isThrottling,
        ramUsedPercent, ramTotalGb, mem.lowMemory,
        freeStoragePercent, freeStorageGb, totalStorageGb,
        currentHz, maxHz, brightnessPercent,
        suspicious, heavyApps
    )
}

// ==========================================
// 3. DIAGNOSTIC RULE ENGINE (DTC CODES)
// ==========================================
fun analyzeDevice(s: DeviceSnapshot): List<Diagnosis> {
    val list = mutableListOf<Diagnosis>()

    var batScore = 0
    val batEv = mutableListOf<String>()
    if (s.batteryHealth != "GOOD" && s.batteryHealth != "UNKNOWN") {
        batScore += 55; batEv.add("Battery status flagged: ${s.batteryHealth}")
    }
    if (s.batteryTempC >= 41f) {
        batScore += 35; batEv.add("Elevated cell temp: ${s.batteryTempC}°C")
    }
    if (!s.isCharging && s.batteryVoltageMv in 1..3550 && s.batteryLevel > 25) {
        batScore += 30; batEv.add("Voltage drop under load (${s.batteryVoltageMv}mV at ${s.batteryLevel}%)")
    }
    if (batScore >= 35) {
        list.add(Diagnosis(
            "BAT-01", "Battery Stress / Wear", batScore.coerceAtMost(98),
            if (batScore >= 60) Severity.HIGH else Severity.MEDIUM, batEv,
            "Cool device, avoid gaming while charging, and inspect battery health if voltage sag repeats."
        ))
    }

    if (s.isThrottling) {
        list.add(Diagnosis(
            "THM-02", "CPU Thermal Throttling", 88, Severity.HIGH,
            listOf("Thermal state: ${s.thermalStatus}", "Processor clock speed is actively capped"),
            "Close heavy apps, remove thick case while charging, and reduce display brightness."
        ))
    }

    if (s.freeStoragePercent < 10 || s.freeStorageGb < 5f) {
        list.add(Diagnosis(
            "STO-03", "Critical Storage Bottleneck", 92, Severity.HIGH,
            listOf("Free space: ${s.freeStoragePercent}% (${"%.1f".format(s.freeStorageGb)} GB left)"),
            "Clear at least 10-15% storage to restore flash read/write speeds."
        ))
    }

    if (s.isLowRam || s.ramUsedPercent >= 88) {
        list.add(Diagnosis(
            "RAM-04", "High Memory Pressure", if (s.isLowRam) 90 else 78,
            if (s.isLowRam) Severity.HIGH else Severity.MEDIUM,
            listOf("RAM load: ${s.ramUsedPercent}%", if (s.isLowRam) "Android low-memory killer active" else "Frequent app reloads"),
            "Close unused background apps or reboot the phone."
        ))
    }

    if (s.maxHz >= 90f && s.currentHz <= 60.5f) {
        list.add(Diagnosis(
            "DSP-05", "Refresh Rate Capped at ${s.currentHz.toInt()}Hz", 82, Severity.MEDIUM,
            listOf("Panel supports ${s.maxHz.toInt()}Hz, currently locked at ${s.currentHz.toInt()}Hz"),
            "Disable Battery Saver or switch to High Refresh Rate in Display Settings."
        ))
    }

    if (s.brightnessPercent >= 90 && s.batteryTempC >= 39f) {
        list.add(Diagnosis(
            "DSP-06", "High Brightness & Burn-In Risk", 75, Severity.MEDIUM,
            listOf("Brightness: ${s.brightnessPercent}% at ${s.batteryTempC}°C"),
            "Enable Adaptive Brightness to protect the display panel and cut power draw."
        ))
    }

    if (s.suspiciousApps.isNotEmpty()) {
        list.add(Diagnosis(
            "SEC-07", "Suspicious Sideloaded App", 88, Severity.HIGH,
            listOf("Non-Store apps with Overlay/Accessibility: ${s.suspiciousApps.joinToString()}"),
            "Uninstall unrecognized APKs and revoke Accessibility / Draw Over Apps access."
        ))
    }

    if (s.heavyApps24h.isNotEmpty()) {
        list.add(Diagnosis(
            "APP-08", "Heavy App Drain (24h)", 75, Severity.MEDIUM,
            s.heavyApps24h.map { "${it.first}: ${it.second} mins active" },
            "Set battery mode to Restricted for heavy apps in Settings -> Apps."
        ))
    }

    if (list.isEmpty()) {
        list.add(Diagnosis(
            "SYS-OK", "All Systems Nominal", 95, Severity.LOW,
            listOf("Battery: ${s.batteryLevel}% (${s.batteryTempC}°C)", "RAM: ${s.ramUsedPercent}% | Free Storage: ${s.freeStoragePercent}%", "Display: ${s.currentHz.toInt()}Hz"),
            "No software faults detected. Open SCREEN BAY below to run physical display diagnostics."
        ))
    }

    return list.sortedByDescending { it.confidence }
}

// ==========================================
// 4. MAIN APP SHELL (MECHANIC UI)
// ==========================================
@Composable
fun ProblemDetectorApp() {
    val context = LocalContext.current
    var currentTab by remember { mutableStateOf(MainTab.SCANNER) }
    var activeTest by remember { mutableStateOf(ActiveTest.NONE) }
    var snapshot by remember { mutableStateOf<DeviceSnapshot?>(null) }
    var results by remember { mutableStateOf<List<Diagnosis>>(emptyList()) }

    when (activeTest) {
        ActiveTest.TOUCH_GRID -> TouchGridTest { activeTest = ActiveTest.NONE }
        ActiveTest.DEAD_PIXEL -> DeadPixelTest { activeTest = ActiveTest.NONE }
        ActiveTest.MULTI_TOUCH -> MultiTouchGhostTest { activeTest = ActiveTest.NONE }
        ActiveTest.BURN_IN -> BurnInUniformityTest { activeTest = ActiveTest.NONE }
        ActiveTest.GRADIENT -> ColorGradientTest { activeTest = ActiveTest.NONE }
        ActiveTest.REFRESH_RATE -> RefreshRateMotionTest(
            reportedHz = snapshot?.currentHz ?: collectDeviceData(context).currentHz
        ) { activeTest = ActiveTest.NONE }
        ActiveTest.NONE -> {
            Column(modifier = Modifier.fillMaxSize().background(MechBg)) {
                MechanicHeader(snapshot)
                Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                    when (currentTab) {
                        MainTab.SCANNER -> ScannerTab(
                            snapshot = snapshot,
                            results = results,
                            onRunScan = {
                                val data = collectDeviceData(context)
                                snapshot = data
                                results = analyzeDevice(data)
                            },
                            onUsageAccess = {
                                context.startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
                            }
                        )
                        MainTab.SCREEN_BAY -> ScreenBayTab(onSelectTest = { activeTest = it })
                        MainTab.TELEMETRY -> TelemetryTab(
                            snapshot = snapshot,
                            onRefresh = { snapshot = collectDeviceData(context) }
                        )
                    }
                }
                MechanicBottomNav(currentTab = currentTab, onSelect = { currentTab = it })
            }
        }
    }
}

@Composable
fun MechanicHeader(snapshot: DeviceSnapshot?) {
    Surface(color = MechPanel, modifier = Modifier.fillMaxWidth()) {
        Column {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text(
                        "OBD-MOBILE // DIAGNOSTICS",
                        color = MechAmber,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace
                    )
                    Text(
                        "PROBLEM DETECTOR",
                        color = MechText,
                        fontSize = 20.sp,
                        fontWeight = FontWeight.ExtraBold,
                        letterSpacing = 1.sp
                    )
                }
                val statusColor = if (snapshot == null) MechMuted else MechGreen
                Box(
                    modifier = Modifier
                        .border(1.dp, statusColor, RoundedCornerShape(4.dp))
                        .padding(horizontal = 8.dp, vertical = 4.dp)
                ) {
                    Text(
                        if (snapshot == null) "STANDBY" else "LINKED",
                        color = statusColor,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace
                    )
                }
            }
            Box(Modifier.fillMaxWidth().height(2.dp).background(MechAmber))
        }
    }
}

@Composable
fun MechanicBottomNav(currentTab: MainTab, onSelect: (MainTab) -> Unit) {
    Surface(color = MechPanel, modifier = Modifier.fillMaxWidth()) {
        Column {
            Box(Modifier.fillMaxWidth().height(1.dp).background(MechBorder))
            Row(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                val tabs = listOf(
                    Triple(MainTab.SCANNER, "SCANNER", "[DTC]"),
                    Triple(MainTab.SCREEN_BAY, "SCREEN BAY", "[LCD]"),
                    Triple(MainTab.TELEMETRY, "TELEMETRY", "[SYS]")
                )
                tabs.forEach { (tab, label, badge) ->
                    val selected = currentTab == tab
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .clickable { onSelect(tab) }
                            .padding(vertical = 6.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(
                            badge,
                            color = if (selected) MechAmber else MechMuted,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            fontSize = 13.sp
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            label,
                            color = if (selected) MechText else MechMuted,
                            fontSize = 11.sp,
                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal
                        )
                    }
                }
            }
        }
    }
}

// ==========================================
// 5. TAB 1: OBD SCANNER & FAULT CODES
// ==========================================
@Composable
fun ScannerTab(
    snapshot: DeviceSnapshot?,
    results: List<Diagnosis>,
    onRunScan: () -> Unit,
    onUsageAccess: () -> Unit
) {
    val highCount = results.count { it.severity == Severity.HIGH }
    val medCount = results.count { it.severity == Severity.MEDIUM }
    val healthScore = if (snapshot == null) 0 else (100 - highCount * 25 - medCount * 10).coerceIn(10, 100)

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            // Health Gauge Panel
            Surface(
                color = MechPanel,
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(1.dp, MechBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Box(contentAlignment = Alignment.Center, modifier = Modifier.size(86.dp)) {
                        val gaugeColor = when {
                            snapshot == null -> MechMuted
                            healthScore >= 80 -> MechGreen
                            healthScore >= 50 -> MechAmber
                            else -> MechRed
                        }
                        Canvas(modifier = Modifier.fillMaxSize()) {
                            drawArc(
                                color = MechBorder,
                                startAngle = 140f,
                                sweepAngle = 260f,
                                useCenter = false,
                                style = Stroke(width = 12f, cap = StrokeCap.Round)
                            )
                            drawArc(
                                color = gaugeColor,
                                startAngle = 140f,
                                sweepAngle = 260f * (healthScore / 100f),
                                useCenter = false,
                                style = Stroke(width = 12f, cap = StrokeCap.Round)
                            )
                        }
                        Text(
                            if (snapshot == null) "--" else "$healthScore%",
                            color = MechText,
                            fontWeight = FontWeight.ExtraBold,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 18.sp
                        )
                    }

                    Spacer(Modifier.width(16.dp))

                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            if (snapshot == null) "READY FOR DIAGNOSTIC" else "SYSTEM HEALTH INDEX",
                            color = MechAmber,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            if (snapshot == null) "Tap RUN FULL SCAN to inspect battery, thermals, RAM, storage & apps."
                            else "Faults: $highCount Critical | $medCount Warning",
                            color = MechText,
                            fontSize = 13.sp
                        )
                        Spacer(Modifier.height(10.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = onRunScan,
                                colors = ButtonDefaults.buttonColors(containerColor = MechAmber, contentColor = Color.Black),
                                shape = RoundedCornerShape(6.dp),
                                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp)
                            ) {
                                Text("RUN FULL SCAN", fontWeight = FontWeight.ExtraBold, fontSize = 12.sp)
                            }
                            OutlinedButton(
                                onClick = onUsageAccess,
                                border = BorderStroke(1.dp, MechBorder),
                                shape = RoundedCornerShape(6.dp),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp)
                            ) {
                                Text("PERMS", color = MechText, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
                            }
                        }
                    }
                }
            }
        }

        if (results.isNotEmpty()) {
            item {
                Text(
                    "DIAGNOSTIC TROUBLE CODES (${results.size})",
                    color = MechMuted,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace
                )
            }
        }

        items(results) { d ->
            val badgeColor = when (d.severity) {
                Severity.HIGH -> MechRed
                Severity.MEDIUM -> MechAmber
                Severity.LOW -> MechGreen
            }
            Surface(
                color = MechPanel,
                shape = RoundedCornerShape(8.dp),
                border = BorderStroke(1.dp, badgeColor.copy(alpha = 0.6f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(14.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                            Box(
                                modifier = Modifier
                                    .background(badgeColor, RoundedCornerShape(4.dp))
                                    .padding(horizontal = 6.dp, vertical = 2.dp)
                            ) {
                                Text(
                                    d.dtcCode,
                                    color = Color.Black,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.ExtraBold,
                                    fontFamily = FontFamily.Monospace
                                )
                            }
                            Spacer(Modifier.width(8.dp))
                            Text(d.title, color = MechText, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                        }
                        Text(
                            "${d.confidence}%",
                            color = badgeColor,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 13.sp
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    d.evidence.forEach {
                        Text("› $it", color = MechMuted, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
                    }
                    Spacer(Modifier.height(8.dp))
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(MechBg, RoundedCornerShape(6.dp))
                            .padding(8.dp)
                    ) {
                        Text("FIX: ${d.fix}", color = MechText, fontSize = 12.sp)
                    }
                }
            }
        }
    }
}

// ==========================================
// 6. TAB 2: SCREEN DIAGNOSTIC BAY (6 TESTS)
// ==========================================
data class ScreenTestCard(val code: String, val name: String, val desc: String, val target: ActiveTest, val accent: Color)

@Composable
fun ScreenBayTab(onSelectTest: (ActiveTest) -> Unit) {
    val tests = listOf(
        ScreenTestCard("SCR-01", "Touch Dead-Zone Grid", "Drag finger across every cell to detect unresponsive touch areas.", ActiveTest.TOUCH_GRID, MechGreen),
        ScreenTestCard("SCR-02", "Dead Pixel & Sub-Pixel", "Cycle pure RGB, White, Black & Gray screens to spot stuck pixels.", ActiveTest.DEAD_PIXEL, MechCyan),
        ScreenTestCard("SCR-03", "Multi-Touch & Ghost Touch", "Test simultaneous fingers & check for phantom touches when hands-off.", ActiveTest.MULTI_TOUCH, MechAmber),
        ScreenTestCard("SCR-04", "AMOLED Burn-In & Uniformity", "5% dark gray, 50% gray & checkerboard to spot burn-in or green tint.", ActiveTest.BURN_IN, MechRed),
        ScreenTestCard("SCR-05", "Color Gradient & Banding", "Inspect smooth RGB and grayscale ramps for panel color banding.", ActiveTest.GRADIENT, MechCyan),
        ScreenTestCard("SCR-06", "Refresh Rate & Motion Stutter", "Live FPS meter + moving test bars to spot frame drops & ghosting.", ActiveTest.REFRESH_RATE, MechGreen)
    )

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            Text(
                "DISPLAY INSPECTION BAY // 6 HARDWARE TESTS",
                color = MechAmber,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace
            )
            Spacer(Modifier.height(4.dp))
            Text(
                "Select a test below. All tests launch in full-screen immersive mode.",
                color = MechMuted,
                fontSize = 12.sp
            )
        }

        items(tests) { test ->
            Surface(
                color = MechPanel,
                shape = RoundedCornerShape(8.dp),
                border = BorderStroke(1.dp, MechBorder),
                modifier = Modifier.fillMaxWidth().clickable { onSelectTest(test.target) }
            ) {
                Row(
                    modifier = Modifier.padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .width(4.dp)
                            .height(44.dp)
                            .background(test.accent, RoundedCornerShape(2.dp))
                    )
                    Spacer(Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            test.code,
                            color = test.accent,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace
                        )
                        Text(test.name, color = MechText, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                        Spacer(Modifier.height(2.dp))
                        Text(test.desc, color = MechMuted, fontSize = 12.sp)
                    }
                    Spacer(Modifier.width(8.dp))
                    Text("RUN ›", color = MechAmber, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                }
            }
        }
    }
}

// ==========================================
// 7. TAB 3: LIVE TELEMETRY READOUTS
// ==========================================
@Composable
fun TelemetryTab(snapshot: DeviceSnapshot?, onRefresh: () -> Unit) {
    LaunchedEffect(Unit) { if (snapshot == null) onRefresh() }

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "LIVE SENSOR TELEMETRY",
                    color = MechAmber,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace
                )
                OutlinedButton(
                    onClick = onRefresh,
                    border = BorderStroke(1.dp, MechAmber),
                    shape = RoundedCornerShape(6.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                ) {
                    Text("REFRESH", color = MechAmber, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                }
            }
        }

        snapshot?.let { s ->
            item {
                TelemetryMeterCard(
                    title = "BATTERY & POWER",
                    valueText = "${s.batteryLevel}% | ${s.batteryTempC}°C | ${s.batteryVoltageMv}mV",
                    subText = "Health: ${s.batteryHealth} • ${if (s.isCharging) "CHARGING" else "DISCHARGING"}",
                    progress = s.batteryLevel / 100f,
                    barColor = if (s.batteryTempC >= 41f) MechRed else MechGreen
                )
            }
            item {
                TelemetryMeterCard(
                    title = "MEMORY (RAM)",
                    valueText = "${s.ramUsedPercent}% USED (${"%.1f".format(s.ramTotalGb)} GB TOTAL)",
                    subText = if (s.isLowRam) "Status: LOW MEMORY WARNING" else "Status: NORMAL",
                    progress = s.ramUsedPercent / 100f,
                    barColor = if (s.ramUsedPercent >= 85) MechRed else MechCyan
                )
            }
            item {
                val usedStoragePercent = (100 - s.freeStoragePercent).coerceIn(0, 100)
                TelemetryMeterCard(
                    title = "INTERNAL STORAGE",
                    valueText = "${"%.1f".format(s.freeStorageGb)} GB FREE / ${"%.1f".format(s.totalStorageGb)} GB",
                    subText = "Used: $usedStoragePercent% • Free: ${s.freeStoragePercent}%",
                    progress = usedStoragePercent / 100f,
                    barColor = if (s.freeStoragePercent < 12) MechRed else MechAmber
                )
            }
            item {
                TelemetryMeterCard(
                    title = "DISPLAY & THERMALS",
                    valueText = "${s.currentHz.toInt()}Hz (MAX ${s.maxHz.toInt()}Hz) | BRIGHT: ${s.brightnessPercent}%",
                    subText = "Thermal State: ${s.thermalStatus}",
                    progress = s.brightnessPercent / 100f,
                    barColor = if (s.isThrottling) MechRed else MechGreen
                )
            }
        }
    }
}

@Composable
fun TelemetryMeterCard(title: String, valueText: String, subText: String, progress: Float, barColor: Color) {
    Surface(
        color = MechPanel,
        shape = RoundedCornerShape(8.dp),
        border = BorderStroke(1.dp, MechBorder),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Text(title, color = MechMuted, fontSize = 10.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
            Spacer(Modifier.height(4.dp))
            Text(valueText, color = MechText, fontSize = 14.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
            Spacer(Modifier.height(8.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(8.dp)
                    .clip(RoundedCornerShape(4.dp))
                    .background(MechBg)
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(progress.coerceIn(0.02f, 1f))
                        .fillMaxHeight()
                        .background(barColor)
                )
            }
            Spacer(Modifier.height(6.dp))
            Text(subText, color = MechMuted, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
        }
    }
}

// ==========================================
// 8. FULLSCREEN HARDWARE TESTS (6 TESTS)
// ==========================================
@Composable
fun ImmersiveMode() {
    val view = LocalView.current
    DisposableEffect(view) {
        val controller = (view.context as? Activity)?.window?.let { WindowCompat.getInsetsController(it, view) }
        controller?.apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
        onDispose { controller?.show(WindowInsetsCompat.Type.systemBars()) }
    }
}

// TEST 1: TOUCH DEAD-ZONE GRID
@Composable
fun TouchGridTest(onExit: () -> Unit) {
    ImmersiveMode()
    val cols = 7
    val rows = 14
    var touched by remember { mutableStateOf(setOf<Int>()) }
    val percent = (touched.size * 100) / (cols * rows)

    fun mark(pos: Offset, w: Float, h: Float) {
        if (w <= 0f || h <= 0f) return
        val idx = ((pos.y / h) * rows).toInt().coerceIn(0, rows - 1) * cols +
            ((pos.x / w) * cols).toInt().coerceIn(0, cols - 1)
        if (idx !in touched) touched = touched + idx
    }

    Box(Modifier.fillMaxSize().background(MechBg)) {
        Canvas(
            Modifier.fillMaxSize().pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    mark(down.position, size.width.toFloat(), size.height.toFloat())
                    do {
                        val event = awaitPointerEvent()
                        event.changes.forEach { c ->
                            c.historical.forEach { mark(it.position, size.width.toFloat(), size.height.toFloat()) }
                            mark(c.position, size.width.toFloat(), size.height.toFloat())
                        }
                    } while (event.changes.any { it.pressed })
                }
            }
        ) {
            val cw = size.width / cols
            val ch = size.height / rows
            for (r in 0 until rows) for (c in 0 until cols) {
                val topLeft = Offset(c * cw, r * ch)
                if (r * cols + c in touched) drawRect(MechGreen.copy(alpha = 0.7f), topLeft, Size(cw, ch))
                drawRect(MechBorder, topLeft, Size(cw, ch), style = Stroke(1.5f))
            }
        }
        TestFloatingBar(
            label = "GRID: $percent%",
            onReset = { touched = emptySet() },
            onExit = onExit,
            modifier = Modifier.align(Alignment.TopCenter)
        )
    }
}

// TEST 2: DEAD PIXEL CYCLE
@Composable
fun DeadPixelTest(onExit: () -> Unit) {
    ImmersiveMode()
    val colors = listOf(Color.Red, Color.Green, Color.Blue, Color.White, Color.Black, Color(0xFF808080))
    var idx by remember { mutableIntStateOf(0) }
    var showHint by remember { mutableStateOf(true) }

    Box(
        Modifier.fillMaxSize().background(colors[idx]).pointerInput(Unit) {
            detectTapGestures(
                onTap = { showHint = false; idx = (idx + 1) % colors.size },
                onLongPress = { onExit() }
            )
        }
    ) {
        if (showHint) {
            Surface(
                color = Color.Black.copy(alpha = 0.75f),
                shape = RoundedCornerShape(8.dp),
                modifier = Modifier.align(Alignment.Center)
            ) {
                Text(
                    "TAP: Next Color  •  LONG-PRESS: Exit",
                    color = Color.White,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(14.dp)
                )
            }
        }
    }
}

// TEST 3: MULTI-TOUCH & GHOST TOUCH DETECTOR
@Composable
fun MultiTouchGhostTest(onExit: () -> Unit) {
    ImmersiveMode()
    val activePointers = remember { mutableStateMapOf<Long, Offset>() }
    var maxFingers by remember { mutableIntStateOf(0) }
    var totalTouches by remember { mutableIntStateOf(0) }
    val pointerColors = listOf(MechAmber, MechGreen, MechCyan, MechRed, Color(0xFFE040FB), Color.Yellow)

    Box(Modifier.fillMaxSize().background(MechBg)) {
        Canvas(
            Modifier.fillMaxSize().pointerInput(Unit) {
                awaitEachGesture {
                    do {
                        val event = awaitPointerEvent()
                        event.changes.forEach { change ->
                            if (change.pressed) {
                                if (!activePointers.containsKey(change.id.value)) totalTouches++
                                activePointers[change.id.value] = change.position
                            } else {
                                activePointers.remove(change.id.value)
                            }
                        }
                        if (activePointers.size > maxFingers) maxFingers = activePointers.size
                    } while (event.changes.any { it.pressed })
                    activePointers.clear()
                }
            }
        ) {
            var i = 0
            activePointers.forEach { (_, pos) ->
                val c = pointerColors[i % pointerColors.size]
                drawLine(c.copy(alpha = 0.4f), Offset(0f, pos.y), Offset(size.width, pos.y), strokeWidth = 2f)
                drawLine(c.copy(alpha = 0.4f), Offset(pos.x, 0f), Offset(pos.x, size.height), strokeWidth = 2f)
                drawCircle(c.copy(alpha = 0.25f), radius = 80f, center = pos)
                drawCircle(c, radius = 80f, center = pos, style = Stroke(4f))
                i++
            }
        }

        Column(
            modifier = Modifier.align(Alignment.Center),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                "ACTIVE: ${activePointers.size}  |  MAX: $maxFingers",
                color = MechText,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 18.sp
            )
            Spacer(Modifier.height(6.dp))
            Text(
                "Total Touch Events: $totalTouches",
                color = MechAmber,
                fontFamily = FontFamily.Monospace,
                fontSize = 13.sp
            )
            Spacer(Modifier.height(4.dp))
            Text(
                "Leave phone untouched to check for Ghost Touches",
                color = MechMuted,
                fontSize = 12.sp
            )
        }

        TestFloatingBar(
            label = "MULTI-TOUCH",
            onReset = { maxFingers = 0; totalTouches = 0 },
            onExit = onExit,
            modifier = Modifier.align(Alignment.TopCenter)
        )
    }
}

// TEST 4: AMOLED BURN-IN & UNIFORMITY TEST
@Composable
fun BurnInUniformityTest(onExit: () -> Unit) {
    ImmersiveMode()
    var mode by remember { mutableIntStateOf(0) }
    val modeNames = listOf("5% DARK GRAY (OLED TINT)", "25% GRAY UNIFORMITY", "50% GRAY BURN-IN", "HIGH-CONTRAST CHECKER")

    Box(
        modifier = Modifier.fillMaxSize().pointerInput(Unit) {
            detectTapGestures(
                onTap = { mode = (mode + 1) % modeNames.size },
                onLongPress = { onExit() }
            )
        }
    ) {
        when (mode) {
            0 -> Box(Modifier.fillMaxSize().background(Color(0xFF0D0D0D)))
            1 -> Box(Modifier.fillMaxSize().background(Color(0xFF404040)))
            2 -> Box(Modifier.fillMaxSize().background(Color(0xFF808080)))
            else -> Canvas(Modifier.fillMaxSize()) {
                val cell = 60f
                val cols = (size.width / cell).toInt() + 1
                val rows = (size.height / cell).toInt() + 1
                for (r in 0 until rows) for (c in 0 until cols) {
                    val color = if ((r + c) % 2 == 0) Color.White else Color.Black
                    drawRect(color, Offset(c * cell, r * cell), Size(cell, cell))
                }
            }
        }

        Surface(
            color = Color.Black.copy(alpha = 0.7f),
            shape = RoundedCornerShape(6.dp),
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 28.dp)
        ) {
            Text(
                "${modeNames[mode]}  •  TAP: Next | HOLD: Exit",
                color = MechAmber,
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
            )
        }
    }
}

// TEST 5: COLOR GRADIENT & BANDING TEST
@Composable
fun ColorGradientTest(onExit: () -> Unit) {
    ImmersiveMode()
    Column(
        modifier = Modifier
            .fillMaxSize()
            .pointerInput(Unit) { detectTapGestures(onLongPress = { onExit() }) }
    ) {
        val bands = listOf(
            listOf(Color.Black, Color.White),
            listOf(Color.Black, Color.Red),
            listOf(Color.Black, Color.Green),
            listOf(Color.Black, Color.Blue),
            listOf(Color.Red, Color.Yellow, Color.Green, Color.Cyan, Color.Blue, Color.Magenta)
        )
        bands.forEach { colors ->
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .background(Brush.horizontalGradient(colors))
            )
        }
    }
    Box(Modifier.fillMaxSize()) {
        TestFloatingBar(
            label = "BANDING CHECK (SMOOTH = GOOD)",
            onReset = null,
            onExit = onExit,
            modifier = Modifier.align(Alignment.TopCenter)
        )
    }
}

// TEST 6: REFRESH RATE & MOTION STUTTER TEST
@Composable
fun RefreshRateMotionTest(reportedHz: Float, onExit: () -> Unit) {
    ImmersiveMode()
    var fps by remember { mutableIntStateOf(0) }
    var progress by remember { mutableFloatStateOf(0f) }

    LaunchedEffect(Unit) {
        var frameCount = 0
        var lastSecond = System.nanoTime()
        var lastFrame = lastSecond
        while (true) {
            withFrameNanos { now ->
                val dt = (now - lastFrame) / 1_000_000_000f
                lastFrame = now
                progress = (progress + dt * 0.65f) % 1f
                frameCount++
                if (now - lastSecond >= 1_000_000_000L) {
                    fps = frameCount
                    frameCount = 0
                    lastSecond = now
                }
            }
        }
    }

    Box(Modifier.fillMaxSize().background(MechBg)) {
        Canvas(Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height
            val barW = 90f
            val x1 = (progress * (w + barW)) - barW
            val x2 = (((progress * 2f) % 1f) * (w + barW)) - barW

            // Reference lanes
            drawRect(MechPanel, Offset(0f, h * 0.30f), Size(w, 120f))
            drawRect(MechPanel, Offset(0f, h * 0.55f), Size(w, 120f))

            // Moving test blocks
            drawRect(MechGreen, Offset(x1, h * 0.30f), Size(barW, 120f))
            drawRect(MechAmber, Offset(x2, h * 0.55f), Size(barW, 120f))
        }

        Column(
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 40.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                "MEASURED: $fps FPS  |  PANEL: ${reportedHz.toInt()} Hz",
                color = if (fps >= reportedHz.toInt() - 5) MechGreen else MechRed,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.ExtraBold,
                fontSize = 16.sp
            )
            Spacer(Modifier.height(4.dp))
            Text(
                "Watch the bars for micro-stutters or motion blur",
                color = MechMuted,
                fontSize = 12.sp
            )
        }

        TestFloatingBar(
            label = "MOTION / HZ TEST",
            onReset = null,
            onExit = onExit,
            modifier = Modifier.align(Alignment.TopCenter)
        )
    }
}

@Composable
fun TestFloatingBar(
    label: String,
    onReset: (() -> Unit)?,
    onExit: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier.padding(top = 24.dp),
        color = Color.Black.copy(alpha = 0.8f),
        shape = RoundedCornerShape(8.dp),
        border = BorderStroke(1.dp, MechBorder)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(label, color = MechText, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 12.sp)
            if (onReset != null) {
                TextButton(onClick = onReset) { Text("RESET", color = MechAmber, fontSize = 12.sp) }
            }
            TextButton(onClick = onExit) { Text("EXIT", color = MechRed, fontSize = 12.sp) }
        }
    }
}
