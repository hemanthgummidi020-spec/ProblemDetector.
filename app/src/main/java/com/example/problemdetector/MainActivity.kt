@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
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
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import java.util.concurrent.TimeUnit

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    ProblemDetectorApp()
                }
            }
        }
    }
}

// ==========================================
// 1. DATA MODELS
// ==========================================
enum class Severity { HIGH, MEDIUM, LOW }
enum class Screen { DASHBOARD, TOUCH_TEST, PIXEL_TEST }

data class DeviceSnapshot(
    val batteryLevel: Int,
    val batteryTempC: Float,
    val batteryVoltageMv: Int,
    val batteryHealth: String,
    val isCharging: Boolean,
    val thermalStatus: String,
    val isThrottling: Boolean,
    val ramUsedPercent: Int,
    val isLowRam: Boolean,
    val freeStoragePercent: Int,
    val freeStorageGb: Float,
    val currentHz: Float,
    val maxHz: Float,
    val brightnessPercent: Int,
    val suspiciousApps: List<String>,
    val heavyApps24h: List<Pair<String, Long>>
)

data class Diagnosis(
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
    // Battery
    val bat = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
    val level = bat?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
    val tempC = (bat?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10f
    val voltageMv = bat?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0) ?: 0
    val status = bat?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
    val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
    val health = when (bat?.getIntExtra(BatteryManager.EXTRA_HEALTH, -1)) {
        BatteryManager.BATTERY_HEALTH_GOOD -> "Good"
        BatteryManager.BATTERY_HEALTH_OVERHEAT -> "Overheat"
        BatteryManager.BATTERY_HEALTH_DEAD -> "Dead"
        BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE -> "Over Voltage"
        else -> "Unknown"
    }

    // Thermal
    val (thermalStatus, isThrottling) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        when (pm.currentThermalStatus) {
            PowerManager.THERMAL_STATUS_NONE -> "Normal" to false
            PowerManager.THERMAL_STATUS_LIGHT -> "Warm" to false
            PowerManager.THERMAL_STATUS_MODERATE -> "Hot (Throttling)" to true
            PowerManager.THERMAL_STATUS_SEVERE -> "Severe Throttle" to true
            PowerManager.THERMAL_STATUS_CRITICAL -> "Critical Overheat" to true
            else -> "Unknown" to false
        }
    } else "N/A" to false

    // RAM
    val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
    val mem = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
    val ramUsedPercent = (((mem.totalMem - mem.availMem).toDouble() / mem.totalMem) * 100).toInt()

    // Storage
    val stat = StatFs(Environment.getDataDirectory().path)
    val freeStoragePercent = ((stat.availableBytes.toDouble() / stat.totalBytes) * 100).toInt()
    val freeStorageGb = (stat.availableBytes / (1024.0 * 1024.0 * 1024.0)).toFloat()

    // Display
    val dm = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
    val display = dm.getDisplay(Display.DEFAULT_DISPLAY)
    val currentHz = display?.refreshRate ?: 60f
    val maxHz = display?.supportedModes?.maxOfOrNull { it.refreshRate } ?: currentHz
    val rawBright = runCatching {
        Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS)
    }.getOrDefault(128)
    val brightnessPercent = ((rawBright / 255f) * 100).toInt().coerceIn(0, 100)

    // Suspicious Sideloaded Apps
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

    // 24h Foreground App Usage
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
        ramUsedPercent, mem.lowMemory,
        freeStoragePercent, freeStorageGb,
        currentHz, maxHz, brightnessPercent,
        suspicious, heavyApps
    )
}

// ==========================================
// 3. DIAGNOSTIC RULE ENGINE
// ==========================================
fun analyzeDevice(s: DeviceSnapshot): List<Diagnosis> {
    val list = mutableListOf<Diagnosis>()

    // Battery Wear / Heat
    var batScore = 0
    val batEv = mutableListOf<String>()
    if (s.batteryHealth != "Good" && s.batteryHealth != "Unknown") {
        batScore += 55; batEv.add("Battery health reported as: ${s.batteryHealth}")
    }
    if (s.batteryTempC >= 41f) {
        batScore += 35; batEv.add("High battery temperature (${s.batteryTempC}°C)")
    }
    if (!s.isCharging && s.batteryVoltageMv in 1..3550 && s.batteryLevel > 25) {
        batScore += 30; batEv.add("Voltage sag (${s.batteryVoltageMv}mV at ${s.batteryLevel}%)")
    }
    if (batScore >= 35) {
        list.add(Diagnosis(
            "Battery Hardware Stress / Wear", batScore.coerceAtMost(98),
            if (batScore >= 60) Severity.HIGH else Severity.MEDIUM, batEv,
            "Cool the phone down, avoid heavy use while charging, and consider a battery replacement if voltage sag repeats."
        ))
    }

    // Lag: Overheating / CPU Throttle
    if (s.isThrottling) {
        list.add(Diagnosis(
            "Phone Lagging: Thermal Throttling", 88, Severity.HIGH,
            listOf("Thermal state: ${s.thermalStatus}", "CPU speed is reduced to prevent overheating"),
            "Close heavy apps, remove thick cases while charging, and lower screen brightness."
        ))
    }

    // Lag: Low Storage
    if (s.freeStoragePercent < 10 || s.freeStorageGb < 5f) {
        list.add(Diagnosis(
            "Phone Lagging: Critically Low Storage", 92, Severity.HIGH,
            listOf("Only ${s.freeStoragePercent}% (${"%.1f".format(s.freeStorageGb)} GB) free"),
            "Free up at least 10-15% storage by deleting old videos, downloads, and app caches."
        ))
    }

    // Lag: High RAM Pressure
    if (s.isLowRam || s.ramUsedPercent >= 88) {
        list.add(Diagnosis(
            "Phone Lagging: High RAM Pressure", if (s.isLowRam) 90 else 78,
            if (s.isLowRam) Severity.HIGH else Severity.MEDIUM,
            listOf("RAM used: ${s.ramUsedPercent}%", if (s.isLowRam) "System Low-Memory flag active" else "Background apps reloading frequently"),
            "Close unused background apps or restart the phone."
        ))
    }

    // Display: Refresh Rate Capped
    if (s.maxHz >= 90f && s.currentHz <= 60.5f) {
        list.add(Diagnosis(
            "Display Issue: Refresh Rate Capped at ${s.currentHz.toInt()}Hz", 82, Severity.MEDIUM,
            listOf("Supports ${s.maxHz.toInt()}Hz but running at ${s.currentHz.toInt()}Hz"),
            "Check Settings -> Display -> Refresh Rate or turn off Battery Saver."
        ))
    }

    // Display: Max Brightness + Heat
    if (s.brightnessPercent >= 90 && s.batteryTempC >= 39f) {
        list.add(Diagnosis(
            "Display Stress: High Brightness & Heat", 75, Severity.MEDIUM,
            listOf("Brightness at ${s.brightnessPercent}% while phone is ${s.batteryTempC}°C"),
            "Turn on Adaptive Brightness to reduce heat, drain, and AMOLED burn-in risk."
        ))
    }

    // Malware / Adware
    if (s.suspiciousApps.isNotEmpty()) {
        list.add(Diagnosis(
            "Suspicious Sideloaded App / Adware", 88, Severity.HIGH,
            listOf("Non-Play Store apps with Overlay/Accessibility access: ${s.suspiciousApps.joinToString()}"),
            "Uninstall unrecognized apps and revoke Accessibility / Draw Over Other Apps permissions."
        ))
    }

    // Heavy Third-Party Apps
    if (s.heavyApps24h.isNotEmpty()) {
        list.add(Diagnosis(
            "High Third-Party App Drain", 75, Severity.MEDIUM,
            s.heavyApps24h.map { "${it.first}: ${it.second} mins in last 24h" },
            "Restrict background battery usage for these apps in Settings -> Apps -> Battery."
        ))
    }

    if (list.isEmpty()) {
        list.add(Diagnosis(
            "No Major Faults Detected", 90, Severity.LOW,
            listOf("Battery: ${s.batteryLevel}% (${s.batteryTempC}°C)", "RAM: ${s.ramUsedPercent}% | Free Storage: ${s.freeStoragePercent}%", "Display: ${s.currentHz.toInt()}Hz"),
            "Your phone looks healthy. Use the Touch Grid and Dead Pixel buttons above to check physical screen health."
        ))
    }

    return list.sortedByDescending { it.confidence }
}

// ==========================================
// 4. UI SCREENS
// ==========================================
@Composable
fun ProblemDetectorApp() {
    var screen by remember { mutableStateOf(Screen.DASHBOARD) }

    when (screen) {
        Screen.TOUCH_TEST -> TouchGridTest(onExit = { screen = Screen.DASHBOARD })
        Screen.PIXEL_TEST -> DeadPixelTest(onExit = { screen = Screen.DASHBOARD })
        Screen.DASHBOARD -> DashboardScreen(
            onOpenTouchTest = { screen = Screen.TOUCH_TEST },
            onOpenPixelTest = { screen = Screen.PIXEL_TEST }
        )
    }
}

@Composable
fun DashboardScreen(onOpenTouchTest: () -> Unit, onOpenPixelTest: () -> Unit) {
    val context = LocalContext.current
    var snapshot by remember { mutableStateOf<DeviceSnapshot?>(null) }
    var results by remember { mutableStateOf<List<Diagnosis>>(emptyList()) }

    Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        Text("Mobile Problem Detector", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(10.dp))

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = {
                    val data = collectDeviceData(context)
                    snapshot = data
                    results = analyzeDevice(data)
                },
                modifier = Modifier.weight(1f)
            ) { Text("Run Full Scan") }

            OutlinedButton(onClick = {
                context.startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
            }) { Text("Usage Access") }
        }

        Spacer(Modifier.height(8.dp))

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = onOpenTouchTest, modifier = Modifier.weight(1f)) { Text("Touch Grid Test") }
            OutlinedButton(onClick = onOpenPixelTest, modifier = Modifier.weight(1f)) { Text("Dead Pixel Test") }
        }

        snapshot?.let { s ->
            Spacer(Modifier.height(10.dp))
            Text(
                "Bat: ${s.batteryLevel}% (${s.batteryTempC}°C) | RAM: ${s.ramUsedPercent}% | Free: ${s.freeStoragePercent}% | ${s.currentHz.toInt()}Hz",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.secondary
            )
        }

        Spacer(Modifier.height(12.dp))

        LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            items(results) { d ->
                val color = when (d.severity) {
                    Severity.HIGH -> Color(0xFFD32F2F)
                    Severity.MEDIUM -> Color(0xFFF57C00)
                    Severity.LOW -> Color(0xFF388E3C)
                }
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(d.title, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                            Text("${d.confidence}%", color = color, fontWeight = FontWeight.Bold)
                        }
                        Spacer(Modifier.height(6.dp))
                        d.evidence.forEach { Text("• $it", style = MaterialTheme.typography.bodySmall) }
                        Spacer(Modifier.height(6.dp))
                        Text("Fix: ${d.fix}", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
                    }
                }
            }
        }
    }
}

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

    Box(Modifier.fillMaxSize().background(Color(0xFF121212))) {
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
                if (r * cols + c in touched) drawRect(Color(0xFF2E7D32), topLeft, Size(cw, ch))
                drawRect(Color(0xFF424242), topLeft, Size(cw, ch), style = Stroke(1.5f))
            }
        }
        Surface(
            Modifier.align(Alignment.TopCenter).padding(top = 24.dp),
            color = Color.Black.copy(alpha = 0.75f), shape = MaterialTheme.shapes.medium
        ) {
            Row(Modifier.padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Touched: $percent%", color = Color.White, fontWeight = FontWeight.Bold)
                TextButton(onClick = { touched = emptySet() }) { Text("Reset", color = Color(0xFFFFB74D)) }
                TextButton(onClick = onExit) { Text("Exit", color = Color(0xFFE57373)) }
            }
        }
    }
}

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
            Text(
                "Tap to switch color • Long-press to exit",
                color = Color.White, fontWeight = FontWeight.Bold,
                modifier = Modifier.align(Alignment.Center)
            )
        }
    }
}
