package com.nighty3098.pcmon

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

// ─────────────────────────── MODELS ───────────────────────────

data class ContainerInfo(val server: String, val port: String, val status: String) {
    val isRunning: Boolean get() = status.equals("running", ignoreCase = true)
}

data class Stats(
    val cpu: Double,
    val ramUsed: Double, val ramTotal: Double,
    val swapUsed: Double, val swapTotal: Double,
    val diskPercent: Double, val diskFree: Double,
    val globalIp: String, val localIp: String,
    val down: Double, val up: Double,
    val load1: Double, val load5: Double, val load15: Double,
    val containers: List<ContainerInfo>,
) {
    val ramPct: Double get() = if (ramTotal > 0) ramUsed / ramTotal * 100 else 0.0
    val swapPct: Double get() = if (swapTotal > 0) swapUsed / swapTotal * 100 else 0.0
}

data class Settings(val host: String, val port: String, val themeId: String, val intervalSec: Int)

data class DashState(
    val stats: Stats? = null,
    val history: List<Stats> = emptyList(),
    val loading: Boolean = false,
    val error: String? = null,
    val updatedAt: Long = 0L,
)

// ─────────────────────────── NETWORK ───────────────────────────

object StatsRepo {
    fun fetch(host: String, port: String): Result<Stats> = runCatching {
        val conn = (URL("http://$host:$port/stats").openConnection() as HttpURLConnection).apply {
            connectTimeout = 4000
            readTimeout = 12000
            requestMethod = "GET"
            setRequestProperty("Accept", "application/json")
        }
        try {
            if (conn.responseCode != 200) error("HTTP ${conn.responseCode}")
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val j = JSONObject(body)
            val net = j.optString("network_usage")
            fun num(re: String) = Regex(re).find(net)?.groupValues?.get(1)?.toDoubleOrNull() ?: 0.0

            val la = j.optJSONArray("load_avg")
            fun load(i: Int) = la?.optDouble(i, 0.0) ?: 0.0

            val dockArr = j.optJSONArray("docker") ?: JSONArray()
            val containers = mutableListOf<ContainerInfo>()
            for (i in 0 until dockArr.length()) {
                val c = dockArr.optJSONObject(i) ?: continue
                containers += ContainerInfo(
                    server = c.optString("server", "—"),
                    port = c.optString("port", "—"),
                    status = c.optString("status", "—"),
                )
            }

            Stats(
                cpu = j.optDouble("cpu", 0.0),
                ramUsed = j.optDouble("ram_usage_gb", 0.0),
                ramTotal = j.optDouble("ram_total_gb", 0.0),
                swapUsed = j.optDouble("swap_usage_gb", 0.0),
                swapTotal = j.optDouble("swap_total_gb", 0.0),
                diskPercent = j.optDouble("disk_percentage", 0.0),
                diskFree = j.optDouble("disk_free_gb", 0.0),
                globalIp = j.optString("global_ip", "—"),
                localIp = j.optString("local_ip", "—"),
                down = num("""Download:\s*([\d.]+)"""),
                up = num("""Upload:\s*([\d.]+)"""),
                load1 = load(0), load5 = load(1), load15 = load(2),
                containers = containers,
            )
        } finally {
            conn.disconnect()
        }
    }
}

// ─────────────────────────── VIEWMODEL ───────────────────────────

class StatsViewModel(app: Application) : AndroidViewModel(app) {
    private val prefs = app.getSharedPreferences("pcmon", Context.MODE_PRIVATE)

    var settings by mutableStateOf(
        Settings(
            host = prefs.getString("host", "192.168.31.84") ?: "192.168.31.84",
            port = prefs.getString("port", "7800") ?: "7800",
            themeId = prefs.getString("theme", "adaptive") ?: "adaptive",
            intervalSec = prefs.getInt("interval", 3),
        )
    )
        private set

    var ui by mutableStateOf(DashState())
        private set

    private var pollJob: Job? = null

    init { startPolling() }

    fun refresh() = startPolling()

    fun applyServer(host: String, port: String) {
        settings = settings.copy(host = host, port = port)
        prefs.edit().putString("host", host).putString("port", port).apply()
        ui = DashState()
        startPolling()
    }

    fun applyTheme(id: String) {
        settings = settings.copy(themeId = id)
        prefs.edit().putString("theme", id).apply()
    }

    fun applyInterval(sec: Int) {
        settings = settings.copy(intervalSec = sec)
        prefs.edit().putInt("interval", sec).apply()
        startPolling()
    }

    private fun startPolling() {
        pollJob?.cancel()
        pollJob = viewModelScope.launch {
            while (isActive) {
                fetchOnce()
                delay(settings.intervalSec * 1000L)
            }
        }
    }

    private suspend fun fetchOnce() {
        ui = ui.copy(loading = true)
        val res = withContext(Dispatchers.IO) { StatsRepo.fetch(settings.host, settings.port) }
        ui = res.fold(
            onSuccess = { s ->
                ui.copy(
                    loading = false, error = null, stats = s,
                    history = (ui.history + s).takeLast(32),
                    updatedAt = System.currentTimeMillis(),
                )
            },
            onFailure = { e -> ui.copy(loading = false, error = friendly(e)) },
        )
    }

    private fun friendly(e: Throwable): String = when (e) {
        is java.net.UnknownHostException -> "Host not found — check the IP address"
        is java.net.SocketTimeoutException -> "Timeout — server is not responding"
        is java.net.ConnectException -> "Connection refused — check IP, port and that the server is running"
        is org.json.JSONException -> "Unexpected server response (not JSON)"
        else -> e.message ?: "Unknown error"
    }
}

// ─────────────────────────── THEMES ───────────────────────────

data class Palette(
    val id: String, val name: String, val isDark: Boolean,
    val bg: Color, val card: Color, val track: Color,
    val text: Color, val sub: Color,
    val accent: Color, val accent2: Color,
    val good: Color, val warn: Color, val high: Color, val bad: Color,
)

val LinuxThemes = listOf(
    Palette("dracula", "Dracula", true,
        Color(0xFF282A36), Color(0xFF343746), Color(0xFF44475A), Color(0xFFF8F8F2), Color(0xFF8B93B8),
        Color(0xFFBD93F9), Color(0xFF8BE9FD), Color(0xFF50FA7B), Color(0xFFF1FA8C), Color(0xFFFFB86C), Color(0xFFFF5555)),
    Palette("nord", "Nord", true,
        Color(0xFF2E3440), Color(0xFF3B4252), Color(0xFF434C5E), Color(0xFFECEFF4), Color(0xFF8F9BB0),
        Color(0xFF88C0D0), Color(0xFF81A1C1), Color(0xFFA3BE8C), Color(0xFFEBCB8B), Color(0xFFD08770), Color(0xFFBF616A)),
    Palette("gruvbox", "Gruvbox", true,
        Color(0xFF282828), Color(0xFF3C3836), Color(0xFF504945), Color(0xFFEBDBB2), Color(0xFFA89984),
        Color(0xFFFABD2F), Color(0xFF83A598), Color(0xFFB8BB26), Color(0xFFFABD2F), Color(0xFFFE8019), Color(0xFFFB4934)),
    Palette("solarized", "Solarized Dark", true,
        Color(0xFF002B36), Color(0xFF073642), Color(0xFF0A4B5C), Color(0xFF93A1A1), Color(0xFF7C8F8F),
        Color(0xFF268BD2), Color(0xFF2AA198), Color(0xFF859900), Color(0xFFB58900), Color(0xFFCB4B16), Color(0xFFDC322F)),
    Palette("catppuccin", "Catppuccin Mocha", true,
        Color(0xFF1E1E2E), Color(0xFF313244), Color(0xFF45475A), Color(0xFFCDD6F4), Color(0xFFA6ADC8),
        Color(0xFFCBA6F7), Color(0xFF89B4FA), Color(0xFFA6E3A1), Color(0xFFF9E2AF), Color(0xFFFAB387), Color(0xFFF38BA8)),
    Palette("monokai", "Monokai", true,
        Color(0xFF272822), Color(0xFF3E3D32), Color(0xFF49483E), Color(0xFFF8F8F2), Color(0xFF9C977F),
        Color(0xFFA6E22E), Color(0xFF66D9EF), Color(0xFFA6E22E), Color(0xFFE6DB74), Color(0xFFFD971F), Color(0xFFF92672)),
    Palette("onedark", "One Dark", true,
        Color(0xFF282C34), Color(0xFF2C313A), Color(0xFF3E4451), Color(0xFFABB2BF), Color(0xFF828997),
        Color(0xFF61AFEF), Color(0xFFC678DD), Color(0xFF98C379), Color(0xFFE5C07B), Color(0xFFD19A66), Color(0xFFE06C75)),
    Palette("tokyonight", "Tokyo Night", true,
        Color(0xFF1A1B26), Color(0xFF24283B), Color(0xFF3B4261), Color(0xFFC0CAF5), Color(0xFF8089B3),
        Color(0xFF7AA2F7), Color(0xFFBB9AF7), Color(0xFF9ECE6A), Color(0xFFE0AF68), Color(0xFFFF9E64), Color(0xFFF7768E)),
    Palette("rosepine", "Rosé Pine", true,
        Color(0xFF191724), Color(0xFF1F1D2E), Color(0xFF26233A), Color(0xFFE0DEF4), Color(0xFF908CAA),
        Color(0xFFC4A7E7), Color(0xFF9CCFD8), Color(0xFF31748F), Color(0xFFF6C177), Color(0xFFEBBCBA), Color(0xFFEB6F92)),
    Palette("everforest", "Everforest", true,
        Color(0xFF2D353B), Color(0xFF343F44), Color(0xFF3D484D), Color(0xFFD3C6AA), Color(0xFF9DA9A0),
        Color(0xFFA7C080), Color(0xFF7FBBB3), Color(0xFFA7C080), Color(0xFFDBBC7F), Color(0xFFE69875), Color(0xFFE67E80)),
)

val LocalPalette = staticCompositionLocalOf { LinuxThemes[7] }

private fun paletteFromScheme(cs: ColorScheme, dark: Boolean) = Palette(
    "adaptive", "Adaptive", dark,
    bg = cs.background, card = cs.surfaceContainerHigh, track = cs.surfaceContainerHighest,
    text = cs.onBackground, sub = cs.onSurfaceVariant,
    accent = cs.primary, accent2 = cs.tertiary,
    good = if (dark) Color(0xFF81C784) else Color(0xFF2E7D32),
    warn = if (dark) Color(0xFFFFD54F) else Color(0xFFF9A825),
    high = if (dark) Color(0xFFFFB74D) else Color(0xFFEF6C00),
    bad = cs.error,
)

private fun schemeFor(p: Palette): ColorScheme = darkColorScheme(
    primary = p.accent, onPrimary = p.bg,
    secondary = p.accent2, onSecondary = p.bg,
    tertiary = p.accent2, onTertiary = p.bg,
    background = p.bg, onBackground = p.text,
    surface = p.bg, onSurface = p.text,
    surfaceVariant = p.card, onSurfaceVariant = p.sub,
    surfaceContainer = p.card, surfaceContainerHigh = p.card, surfaceContainerHighest = p.track,
    error = p.bad, onError = p.bg,
    outline = p.sub.copy(alpha = 0.5f), outlineVariant = p.track,
)

@Composable
fun PcMonTheme(themeId: String, content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val ctx = LocalContext.current
    val target: Palette
    val scheme: ColorScheme
    if (themeId == "adaptive") {
        scheme = when {
            Build.VERSION.SDK_INT >= 31 -> if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
            dark -> darkColorScheme()
            else -> lightColorScheme()
        }
        target = paletteFromScheme(scheme, dark)
    } else {
        target = LinuxThemes.firstOrNull { it.id == themeId } ?: LinuxThemes[0]
        scheme = schemeFor(target)
    }
    val p = animatedPalette(target)

    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as Activity).window
            WindowInsetsControllerCompat(window, view).isAppearanceLightStatusBars = !p.isDark
            WindowInsetsControllerCompat(window, view).isAppearanceLightNavigationBars = !p.isDark
        }
    }
    CompositionLocalProvider(LocalPalette provides p) {
        MaterialTheme(colorScheme = scheme, content = content)
    }
}

@Composable
private fun animatedPalette(t: Palette): Palette {
    val bg by animateColorAsState(t.bg, tween(450), label = "bg")
    val card by animateColorAsState(t.card, tween(450), label = "card")
    val track by animateColorAsState(t.track, tween(450), label = "track")
    val text by animateColorAsState(t.text, tween(450), label = "text")
    val sub by animateColorAsState(t.sub, tween(450), label = "sub")
    val accent by animateColorAsState(t.accent, tween(450), label = "accent")
    val accent2 by animateColorAsState(t.accent2, tween(450), label = "accent2")
    val good by animateColorAsState(t.good, tween(450), label = "good")
    val warn by animateColorAsState(t.warn, tween(450), label = "warn")
    val high by animateColorAsState(t.high, tween(450), label = "high")
    val bad by animateColorAsState(t.bad, tween(450), label = "bad")
    return t.copy(bg = bg, card = card, track = track, text = text, sub = sub,
        accent = accent, accent2 = accent2, good = good, warn = warn, high = high, bad = bad)
}

// ─────────────────────────── ACTIVITY / NAVIGATION ───────────────────────────

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) // экран не гаснет
        setContent {
            val vm: StatsViewModel = viewModel()
            PcMonTheme(vm.settings.themeId) {
                PcMonApp(vm)
            }
        }
    }
}

enum class Screen { Home, Settings }

@Composable
fun PcMonApp(vm: StatsViewModel) {
    val p = LocalPalette.current
    var screen by rememberSaveable { mutableStateOf(Screen.Home) }
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current

    BackHandler(screen == Screen.Settings) { screen = Screen.Home }

    Scaffold(
        containerColor = p.bg,
        snackbarHost = {
            SnackbarHost(snackbar) { data ->
                Snackbar(snackbarData = data, containerColor = p.track, contentColor = p.text, shape = RoundedCornerShape(14.dp))
            }
        },
    ) { padding ->
        AnimatedContent(
            targetState = screen,
            modifier = Modifier.fillMaxSize().padding(padding),
            transitionSpec = {
                if (targetState == Screen.Settings)
                    (slideInHorizontally(tween(320)) { it / 3 } + fadeIn(tween(320))) togetherWith
                            (slideOutHorizontally(tween(320)) { -it / 4 } + fadeOut(tween(200)))
                else
                    (slideInHorizontally(tween(320)) { -it / 4 } + fadeIn(tween(320))) togetherWith
                            (slideOutHorizontally(tween(320)) { it / 3 } + fadeOut(tween(200)))
            },
            label = "nav",
        ) { sc ->
            when (sc) {
                Screen.Home -> DashboardScreen(
                    vm = vm,
                    onSettings = { screen = Screen.Settings },
                    onCopy = { ip ->
                        clipboard.setText(AnnotatedString(ip))
                        scope.launch { snackbar.showSnackbar("Copied: $ip") }
                    },
                )
                Screen.Settings -> SettingsScreen(
                    vm = vm,
                    onBack = { screen = Screen.Home },
                    onSaved = {
                        screen = Screen.Home
                        scope.launch { snackbar.showSnackbar("Saved — connecting…") }
                    },
                )
            }
        }
    }
}

// ─────────────────────────── DASHBOARD (всё на экране, без скролла) ───────────────────────────

@Composable
fun DashboardScreen(vm: StatsViewModel, onSettings: () -> Unit, onCopy: (String) -> Unit) {
    val p = LocalPalette.current
    val ui = vm.ui
    val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE

    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Header(ui, onRefresh = { vm.refresh() }, onSettings = onSettings)
        Spacer(Modifier.height(8.dp))

        val s = ui.stats
        if (s == null) {
            Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                if (ui.error != null)
                    ErrorBlock(ui.error!!, vm.settings, onRetry = { vm.refresh() }, onSettings = onSettings)
                else LoadingBlock()
            }
        } else if (isLandscape) {
            Row(Modifier.fillMaxWidth().weight(1f)) {
                Column(Modifier.weight(1f).fillMaxHeight()) {
                    Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                        GaugeSection(s)
                    }
                    Spacer(Modifier.height(6.dp))
                    LoadAverageRow(s)
                    Spacer(Modifier.height(4.dp))
                    StatusLine(ui, s)
                }
                Spacer(Modifier.width(16.dp))
                CardsColumn(Modifier.weight(1f).fillMaxHeight(), s, ui, onCopy)
            }
            Spacer(Modifier.height(6.dp))
        } else {
            Box(Modifier.fillMaxWidth().weight(0.85f), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    GaugeSection(s)
                    Spacer(Modifier.height(2.dp))
                    LoadAverageRow(s)
                    Spacer(Modifier.height(2.dp))
                    StatusLine(ui, s)
                }
            }
            Spacer(Modifier.height(8.dp))
            CardsColumn(Modifier.fillMaxWidth().weight(1.25f), s, ui, onCopy)
            Spacer(Modifier.height(6.dp))
        }
    }
}

/** Load Average 1 / 5 / 15 min */
@Composable
private fun LoadAverageRow(s: Stats) {
    val p = LocalPalette.current
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("load", fontSize = 11.sp, color = p.sub)
        LoadChip("1m", s.load1, p)
        LoadChip("5m", s.load5, p)
        LoadChip("15m", s.load15, p)
    }
}

@Composable
private fun LoadChip(label: String, value: Double, p: Palette) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, fontSize = 10.sp, color = p.sub)
        Spacer(Modifier.width(3.dp))
        Text(fmt(value, 2), fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = p.text)
    }
}

@Composable
private fun StatusLine(ui: DashState, s: Stats) {
    val p = LocalPalette.current
    AnimatedContent(targetState = ui.error != null, label = "statusLine") { hasErr ->
        if (hasErr) ErrorBanner(ui.error ?: "")
        else Text(
            statusMessage(s), fontSize = 12.sp, lineHeight = 17.sp, color = p.sub,
            textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
        )
    }
}

@Composable
private fun Footer(vm: StatsViewModel, ui: DashState) {
    val p = LocalPalette.current
    Text(
        "http://${vm.settings.host}:${vm.settings.port} · updated ${time(ui.updatedAt)}",
        fontSize = 10.sp, color = p.sub, textAlign = TextAlign.Center,
        maxLines = 1, overflow = TextOverflow.Ellipsis,
        modifier = Modifier.fillMaxWidth(),
    )
}

/** Колонка карточек: Memory/Swap, Disk/Network, Containers. Растягивается на всю высоту. */
@Composable
private fun CardsColumn(modifier: Modifier, s: Stats, ui: DashState, onCopy: (String) -> Unit) {
    val p = LocalPalette.current
    Column(modifier) {
        if (ui.error != null) {
            ErrorBanner(ui.error!!)
            Spacer(Modifier.height(8.dp))
        }
        Row(Modifier.fillMaxWidth().weight(1f)) {
            DashboardCard(Modifier.weight(1f).fillMaxHeight(), 1, "Memory", p.accent, Icons.Rounded.Memory,
                ui.history.map { it.ramPct.toFloat() }, 100f,
                sub = "of ${fmt(s.ramTotal, 0)} GB · ${fmt(s.ramPct, 0)}%") {
                ValueRow(s.ramUsed, 1, "GB")
            }
            Spacer(Modifier.width(10.dp))
            DashboardCard(Modifier.weight(1f).fillMaxHeight(), 2, "Swap", p.accent2, Icons.Rounded.SwapHoriz,
                ui.history.map { it.swapPct.toFloat() }, 100f,
                sub = "of ${fmt(s.swapTotal, 1)} GB") {
                ValueRow(s.swapUsed, 1, "GB")
            }
        }
        Spacer(Modifier.height(10.dp))
        Row(Modifier.fillMaxWidth().weight(1f)) {
            DashboardCard(Modifier.weight(1f).fillMaxHeight(), 3, "Disk", p.high, Icons.Rounded.Storage,
                ui.history.map { it.diskPercent.toFloat() }, 100f,
                sub = "${fmt(s.diskFree, 0)} GB free") {
                ValueRow(s.diskPercent, 0, "%")
            }
            Spacer(Modifier.width(10.dp))
            DashboardCard(Modifier.weight(1f).fillMaxHeight(), 4, "Network", p.good, Icons.Rounded.SwapVert,
                ui.history.map { it.down.toFloat() }, null,
                sub = "↑ ${fmt(s.up, 2)} Mb/s") {
                Row(verticalAlignment = Alignment.Bottom) {
                    Icon(Icons.Rounded.ArrowDownward, null, Modifier.padding(bottom = 3.dp).size(15.dp), tint = p.good)
                    Spacer(Modifier.width(2.dp))
                    AnimatedNumber(s.down, 2, 22.sp, FontWeight.Bold, p.text)
                    Spacer(Modifier.width(3.dp))
                    Text("Mb/s", fontSize = 11.sp, color = p.sub, modifier = Modifier.padding(bottom = 2.dp))
                }
            }
        }
        Spacer(Modifier.height(10.dp))
        // Containers — занимает остаток высоты
        AnimatedCard(5, Modifier.fillMaxWidth().weight(1.1f)) { ContainersCard(s.containers) }
    }
}

@Composable
fun Header(ui: DashState, onRefresh: () -> Unit, onSettings: () -> Unit) {
    val p = LocalPalette.current
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("PC MON", fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = p.accent, letterSpacing = 3.sp)
            Text("Server monitor", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = p.text, maxLines = 1)
        }
        StatusDot(ui)
        Spacer(Modifier.width(10.dp))
        CircleButton(onRefresh) {
            val tr = rememberInfiniteTransition(label = "rot")
            val a by tr.animateFloat(0f, 360f, infiniteRepeatable(tween(1000, easing = LinearEasing), RepeatMode.Restart), label = "a")
            Icon(Icons.Rounded.Refresh, "Refresh",
                Modifier.size(19.dp).graphicsLayer { rotationZ = if (ui.loading) a else 0f }, tint = p.text)
        }
        Spacer(Modifier.width(8.dp))
        CircleButton(onSettings) { Icon(Icons.Rounded.Settings, "Settings", Modifier.size(19.dp), tint = p.text) }
    }
}

@Composable
fun CircleButton(onClick: () -> Unit, content: @Composable () -> Unit) {
    val p = LocalPalette.current
    Surface(onClick = onClick, shape = CircleShape, color = p.card, modifier = Modifier.size(40.dp)) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { content() }
    }
}

@Composable
fun StatusDot(ui: DashState) {
    val p = LocalPalette.current
    val c by animateColorAsState(
        when { ui.error != null -> p.bad; ui.loading -> p.warn; else -> p.good }, tween(400), label = "st")
    val tr = rememberInfiniteTransition(label = "pulse")
    val sc by tr.animateFloat(0.75f, 1.15f, infiniteRepeatable(tween(700), RepeatMode.Reverse), label = "sc")
    Box(
        Modifier.size(12.dp).graphicsLayer {
            val k = if (ui.loading) sc else 1f
            scaleX = k; scaleY = k
        }.clip(CircleShape).background(c)
    )
}

// ── CPU speedometer (адаптивный размер) ──

@Composable
fun GaugeSection(s: Stats) {
    val p = LocalPalette.current
    val target = s.cpu.toFloat().coerceIn(0f, 100f)
    val cpu by animateFloatAsState(target, tween(1100, easing = CubicBezierEasing(0.25f, 0.8f, 0.25f, 1f)), label = "cpu")
    val dot by animateColorAsState(levelColor(target, p), tween(700), label = "dot")
    val glow by animateColorAsState(dot.copy(alpha = if (p.isDark) 0.20f else 0.14f), tween(700), label = "glow")

    BoxWithConstraints(contentAlignment = Alignment.Center) {
        val side = min(maxWidth.value, maxHeight.value).dp.coerceAtLeast(120.dp)
        Box(Modifier.size(side), contentAlignment = Alignment.Center) {
            Box(Modifier.size(side * 0.96f).background(Brush.radialGradient(listOf(glow, Color.Transparent))))
            Canvas(Modifier.size(side)) {
                val strokePx = (side.value * 0.065f).coerceIn(10f, 22f)
                val pad = side.value * 0.10f
                val arcSize = Size(size.width - pad * 2, size.height - pad * 2)
                val topLeft = Offset(pad, pad)
                val segs = 5
                val gap = 14f
                val total = 240f
                val start = 150f
                val segSweep = (total - gap * (segs - 1)) / segs
                val segColors = listOf(p.good, p.good, p.warn, p.high, p.bad)
                for (i in 0 until segs) {
                    val a0 = start + i * (segSweep + gap)
                    drawArc(color = p.track, startAngle = a0, sweepAngle = segSweep, useCenter = false,
                        topLeft = topLeft, size = arcSize, style = Stroke(strokePx, cap = StrokeCap.Round))
                    val fill = ((cpu - i * 20f) / 20f).coerceIn(0f, 1f)
                    if (fill > 0.02f) {
                        drawArc(color = segColors[i], startAngle = a0, sweepAngle = segSweep * fill, useCenter = false,
                            topLeft = topLeft, size = arcSize, style = Stroke(strokePx, cap = StrokeCap.Round))
                    }
                }
                val ang = Math.toRadians((start + total * cpu / 100f).toDouble())
                val r = arcSize.width / 2f
                val c = Offset(topLeft.x + r + r * cos(ang).toFloat(), topLeft.y + r + r * sin(ang).toFloat())
                drawCircle(dot.copy(alpha = 0.25f), strokePx * 0.95f, c)
                drawCircle(dot, strokePx * 0.45f, c)
            }
            val bigSp = (side.value * 0.20f).coerceIn(28f, 60f).sp
            val pctSp = (side.value * 0.08f).coerceIn(12f, 24f).sp
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Row(verticalAlignment = Alignment.Bottom) {
                    Text(fmt(cpu.toDouble(), 1), fontSize = bigSp, fontWeight = FontWeight.Bold, color = p.text, maxLines = 1)
                    Text("%", fontSize = pctSp, color = p.sub, modifier = Modifier.padding(bottom = (bigSp.value * 0.18f).dp, start = 2.dp))
                }
                Text("CPU load", fontSize = (side.value * 0.047f).coerceIn(9f, 13f).sp, color = p.sub)
                Spacer(Modifier.height(4.dp))
                Text(levelLabel(target), fontSize = (side.value * 0.052f).coerceIn(10f, 14f).sp,
                    fontWeight = FontWeight.SemiBold, color = dot, maxLines = 1)
                Spacer(Modifier.height(4.dp))
                Warnings(s)
            }
        }
    }
}

@Composable
fun Warnings(s: Stats) {
    val p = LocalPalette.current
    val warns = buildList {
        if (s.cpu >= 80) add(p.bad)
        if (s.ramPct >= 85) add(p.warn)
        if (s.diskPercent >= 90) add(p.warn)
        if (s.swapPct >= 50) add(p.high)
    }
    if (warns.isEmpty()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.CheckCircle, null, Modifier.size(13.dp), tint = p.good)
            Spacer(Modifier.width(4.dp))
            Text("all good", fontSize = 11.sp, color = p.good, maxLines = 1)
        }
    } else {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            warns.forEach { c -> Icon(Icons.Rounded.Warning, null, Modifier.size(16.dp), tint = c) }
        }
    }
}

// ── Cards ──

@Composable
fun DashboardCard(
    modifier: Modifier, index: Int, title: String, accent: Color, icon: ImageVector,
    spark: List<Float>, sparkMax: Float?, sub: String, value: @Composable () -> Unit,
) {
    val p = LocalPalette.current
    AnimatedCard(index, modifier) {
        Column(Modifier.fillMaxSize().clip(RoundedCornerShape(22.dp)).background(p.card).padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(title, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = p.text,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                Sparkline(spark, accent, Modifier.width(56.dp).height(26.dp), sparkMax)
            }
            Spacer(Modifier.weight(1f))
            value()
            Spacer(Modifier.height(4.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(sub, fontSize = 11.sp, color = p.sub, maxLines = 1,
                    overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                IconBox(icon, accent)
            }
        }
    }
}

@Composable
fun IconBox(icon: ImageVector, tint: Color) {
    Box(
        Modifier.size(30.dp).clip(RoundedCornerShape(10.dp)).background(tint.copy(alpha = 0.16f)),
        contentAlignment = Alignment.Center,
    ) { Icon(icon, null, Modifier.size(16.dp), tint = tint) }
}

@Composable
fun ValueRow(value: Double, decimals: Int, unit: String) {
    val p = LocalPalette.current
    Row(verticalAlignment = Alignment.Bottom) {
        AnimatedNumber(value, decimals, 24.sp, FontWeight.Bold, p.text)
        Spacer(Modifier.width(4.dp))
        Text(unit, fontSize = 12.sp, color = p.sub, modifier = Modifier.padding(bottom = 2.dp))
    }
}

// ── Containers card ──

@Composable
fun ContainersCard(containers: List<ContainerInfo>) {
    val p = LocalPalette.current
    Column(Modifier.fillMaxSize().clip(RoundedCornerShape(22.dp)).background(p.card).padding(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Containers", fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
                color = p.text, modifier = Modifier.weight(1f))
            Text("${containers.size}", fontSize = 12.sp, color = p.sub)
            Spacer(Modifier.width(6.dp))
            IconBox(Icons.Rounded.Dns, p.accent)
        }
        Spacer(Modifier.height(6.dp))
        if (containers.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("no containers", fontSize = 12.sp, color = p.sub)
            }
        } else {
            // Контейнеры в оставшемся месте; если много — внутренний скролл только внутри карточки
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                containers.forEachIndexed { i, c ->
                    ContainerRow(c)
                    if (i < containers.lastIndex) Spacer(Modifier.height(5.dp))
                }
            }
        }
    }
}

@Composable
private fun ContainerRow(c: ContainerInfo) {
    val p = LocalPalette.current
    val dotColor = if (c.isRunning) p.good else p.bad
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(8.dp).clip(CircleShape).background(dotColor))
        Spacer(Modifier.width(8.dp))
        Text(c.server, fontSize = 13.sp, color = p.text, fontFamily = FontFamily.Monospace,
            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 130.dp))
        Spacer(Modifier.width(8.dp))
        Text(c.port, fontSize = 11.sp, color = p.sub, fontFamily = FontFamily.Monospace,
            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        Text(c.status, fontSize = 10.sp, color = dotColor, fontWeight = FontWeight.SemiBold)
    }
}

// ── Sparkline ──

@Composable
fun Sparkline(values: List<Float>, color: Color, modifier: Modifier = Modifier, maxValue: Float? = null) {
    val reveal = remember { Animatable(0f) }
    LaunchedEffect(Unit) { reveal.animateTo(1f, tween(900, easing = FastOutSlowInEasing)) }
    val last by animateFloatAsState(values.lastOrNull() ?: 0f, tween(650), label = "sparkLast")
    Canvas(modifier) {
        if (values.isEmpty()) return@Canvas
        val pad = 3.dp.toPx()
        if (values.size == 1) {
            drawCircle(color, pad, Offset(size.width - pad, size.height / 2))
            return@Canvas
        }
        val pts = values.toMutableList().also { it[it.lastIndex] = last }
        val lo = if (maxValue != null) 0f else ((pts.minOrNull() ?: 0f) - 1f).coerceAtLeast(0f)
        val hi = maxValue ?: ((pts.maxOrNull() ?: 1f) + 1f)
        val span = (hi - lo).coerceAtLeast(0.001f)
        val stepX = size.width / (pts.size - 1)
        val offsets = pts.mapIndexed { i, v ->
            Offset(i * stepX, size.height - pad - ((v - lo) / span).coerceIn(0f, 1f) * (size.height - pad * 2))
        }
        val line = Path().apply {
            moveTo(offsets[0].x, offsets[0].y)
            for (i in 1 until offsets.size - 1) {
                val mx = (offsets[i].x + offsets[i + 1].x) / 2f
                val my = (offsets[i].y + offsets[i + 1].y) / 2f
                quadraticBezierTo(offsets[i].x, offsets[i].y, mx, my)
            }
            lineTo(offsets.last().x, offsets.last().y)
        }
        val fill = Path().apply {
            addPath(line); lineTo(size.width, size.height); lineTo(0f, size.height); close()
        }
        clipRect(right = size.width * reveal.value) {
            drawPath(fill, Brush.verticalGradient(listOf(color.copy(alpha = 0.25f), Color.Transparent)))
            drawPath(line, color, style = Stroke(2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
        if (reveal.value > 0.97f) drawCircle(color, pad, offsets.last())
    }
}

// ── Loading / errors ──

@Composable
fun LoadingBlock() {
    val p = LocalPalette.current
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            Modifier.size(180.dp).clip(CircleShape).background(p.card.copy(alpha = 0.5f)),
            contentAlignment = Alignment.Center,
        ) {
            val tr = rememberInfiniteTransition(label = "dots")
            val d by tr.animateFloat(0f, 4f, infiniteRepeatable(tween(1600, easing = LinearEasing), RepeatMode.Restart), label = "d")
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text("Connecting" + ".".repeat(d.toInt().coerceAtMost(3)),
                    fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = p.text)
                Spacer(Modifier.height(4.dp))
                Text("may take a few seconds", fontSize = 11.sp, color = p.sub)
            }
        }
    }
}

@Composable
fun ErrorBlock(msg: String, st: Settings, onRetry: () -> Unit, onSettings: () -> Unit) {
    val p = LocalPalette.current
    AnimatedCard(0, Modifier.fillMaxWidth()) {
        Column(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(p.card).padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(Modifier.size(54.dp).clip(CircleShape).background(p.bad.copy(alpha = 0.15f)),
                contentAlignment = Alignment.Center) {
                Icon(Icons.Rounded.CloudOff, null, Modifier.size(26.dp), tint = p.bad)
            }
            Spacer(Modifier.height(12.dp))
            Text("Server unreachable", fontSize = 17.sp, fontWeight = FontWeight.Bold, color = p.text)
            Spacer(Modifier.height(4.dp))
            Text(msg, fontSize = 12.sp, color = p.sub, textAlign = TextAlign.Center)
            Spacer(Modifier.height(2.dp))
            Text("http://${st.host}:${st.port}/stats", fontSize = 11.sp, color = p.sub, fontFamily = FontFamily.Monospace)
            Spacer(Modifier.height(14.dp))
            Row {
                Button(onClick = onRetry, shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = p.accent, contentColor = p.bg)) {
                    Text("Retry", fontWeight = FontWeight.SemiBold)
                }
                Spacer(Modifier.width(10.dp))
                TextButton(onClick = onSettings) { Text("Settings", color = p.accent, fontWeight = FontWeight.SemiBold) }
            }
        }
    }
}

@Composable
fun ErrorBanner(msg: String) {
    val p = LocalPalette.current
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(p.bad.copy(alpha = 0.12f))
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Rounded.CloudOff, null, Modifier.size(15.dp), tint = p.bad)
        Spacer(Modifier.width(8.dp))
        Text("No connection: $msg", fontSize = 11.sp, color = p.bad, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

// ── Staggered card appearance ──

@Composable
fun AnimatedCard(index: Int, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    var shown by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { delay(60L * index); shown = true }
    val a by animateFloatAsState(if (shown) 1f else 0f, tween(450), label = "cardA")
    val t by animateFloatAsState(if (shown) 0f else 40f, tween(500, easing = FastOutSlowInEasing), label = "cardT")
    Box(modifier.graphicsLayer { alpha = a; translationY = t }) { content() }
}

@Composable
fun AnimatedNumber(value: Double, decimals: Int, size: TextUnit, weight: FontWeight, color: Color) {
    val v by animateFloatAsState(value.toFloat(), tween(800, easing = FastOutSlowInEasing), label = "num")
    Text(fmt(v.toDouble(), decimals), fontSize = size, fontWeight = weight, color = color, maxLines = 1)
}

// ─────────────────────────── SETTINGS ───────────────────────────

@Composable
fun SettingsScreen(vm: StatsViewModel, onBack: () -> Unit, onSaved: () -> Unit) {
    val p = LocalPalette.current
    var host by rememberSaveable { mutableStateOf(vm.settings.host) }
    var port by rememberSaveable { mutableStateOf(vm.settings.port) }
    var hostErr by rememberSaveable { mutableStateOf<String?>(null) }
    var portErr by rememberSaveable { mutableStateOf<String?>(null) }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState())
            .imePadding().padding(horizontal = 16.dp)
    ) {
        Spacer(Modifier.height(12.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            CircleButton(onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back", Modifier.size(19.dp), tint = p.text) }
            Spacer(Modifier.width(12.dp))
            Text("Settings", fontSize = 24.sp, fontWeight = FontWeight.Bold, color = p.text)
        }
        Spacer(Modifier.height(20.dp))

        SectionTitle("Server")
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(p.card).padding(16.dp)) {
            OutlinedTextField(
                value = host, onValueChange = { host = it; hostErr = null },
                label = { Text("IP address or host") }, placeholder = { Text("192.168.1.100") },
                singleLine = true, isError = hostErr != null,
                supportingText = { if (hostErr != null) Text(hostErr!!) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next),
                shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth(), colors = fieldColors(),
            )
            Spacer(Modifier.height(10.dp))
            OutlinedTextField(
                value = port, onValueChange = { port = it; portErr = null },
                label = { Text("Port") }, placeholder = { Text("7800") },
                singleLine = true, isError = portErr != null,
                supportingText = { if (portErr != null) Text(portErr!!) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth(), colors = fieldColors(),
            )
            Spacer(Modifier.height(6.dp))
            Text("GET http://${host.ifBlank { "…" }}:${port.ifBlank { "…" }}/stats",
                fontSize = 12.sp, color = p.sub, fontFamily = FontFamily.Monospace)
            Spacer(Modifier.height(12.dp))
            Button(
                onClick = {
                    val h = host.trim(); val prt = port.trim()
                    hostErr = when {
                        h.isBlank() -> "Enter an IP or host"
                        h.contains("://") || h.contains("/") || h.contains(" ") -> "IP/host only, no http:// or path"
                        h.contains(":") -> "Use the separate port field"
                        !Regex("^[a-zA-Z0-9._-]+$").matches(h) -> "Invalid characters"
                        else -> null
                    }
                    val pn = prt.toIntOrNull()
                    portErr = if (pn == null || pn !in 1..65535) "Port must be 1–65535" else null
                    if (hostErr == null && portErr == null) { vm.applyServer(h, prt); onSaved() }
                },
                modifier = Modifier.fillMaxWidth().height(50.dp),
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(containerColor = p.accent, contentColor = p.bg),
            ) { Text("Save and connect", fontWeight = FontWeight.SemiBold, fontSize = 15.sp) }
        }

        Spacer(Modifier.height(20.dp))
        SectionTitle("Refresh interval")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(2, 3, 5, 10).forEach { sec ->
                IntervalChip(sec, vm.settings.intervalSec == sec) { vm.applyInterval(sec) }
            }
        }

        Spacer(Modifier.height(20.dp))
        SectionTitle("Theme")
        val preview = adaptivePreviewPalette()
        ThemeRow("Adaptive",
            if (Build.VERSION.SDK_INT >= 31) "Material You · system colors" else "Light / dark by system",
            listOf(preview.accent, preview.accent2, preview.good, preview.warn, preview.bad),
            vm.settings.themeId == "adaptive") { vm.applyTheme("adaptive") }
        Spacer(Modifier.height(8.dp))
        LinuxThemes.forEachIndexed { i, t ->
            ThemeRow(t.name, null, listOf(t.accent, t.accent2, t.good, t.warn, t.bad),
                vm.settings.themeId == t.id) { vm.applyTheme(t.id) }
            if (i < LinuxThemes.lastIndex) Spacer(Modifier.height(8.dp))
        }
        Spacer(Modifier.height(28.dp))
    }
}

@Composable
fun fieldColors() = OutlinedTextFieldDefaults.colors(
    focusedBorderColor = LocalPalette.current.accent,
    unfocusedBorderColor = LocalPalette.current.track,
    focusedLabelColor = LocalPalette.current.accent,
    unfocusedLabelColor = LocalPalette.current.sub,
    cursorColor = LocalPalette.current.accent,
    focusedTextColor = LocalPalette.current.text,
    unfocusedTextColor = LocalPalette.current.text,
    errorBorderColor = LocalPalette.current.bad,
)

@Composable
fun SectionTitle(t: String) {
    Text(t.uppercase(), fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
        color = LocalPalette.current.sub, letterSpacing = 1.5.sp,
        modifier = Modifier.padding(start = 6.dp, bottom = 8.dp))
}

@Composable
fun IntervalChip(sec: Int, selected: Boolean, onClick: () -> Unit) {
    val p = LocalPalette.current
    val bg by animateColorAsState(if (selected) p.accent.copy(alpha = 0.18f) else p.card, tween(300), label = "chipBg")
    val border by animateColorAsState(if (selected) p.accent else Color.Transparent, tween(300), label = "chipB")
    Surface(onClick = onClick, shape = RoundedCornerShape(14.dp), color = bg, border = BorderStroke(1.dp, border)) {
        Text("$sec s", Modifier.padding(horizontal = 18.dp, vertical = 10.dp),
            color = if (selected) p.accent else p.sub, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
    }
}

@Composable
fun ThemeRow(name: String, desc: String?, colors: List<Color>, selected: Boolean, onClick: () -> Unit) {
    val p = LocalPalette.current
    val border by animateColorAsState(if (selected) p.accent else Color.Transparent, tween(300), label = "thB")
    val chk by animateFloatAsState(if (selected) 1f else 0f, tween(250), label = "thChk")
    Surface(onClick = onClick, shape = RoundedCornerShape(18.dp), color = p.card,
        border = BorderStroke(1.5.dp, border), modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(name, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = p.text)
                if (desc != null) Text(desc, fontSize = 11.sp, color = p.sub)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                colors.forEach { c -> Box(Modifier.size(15.dp).clip(CircleShape).background(c)) }
            }
            Spacer(Modifier.width(10.dp))
            Icon(Icons.Rounded.CheckCircle, null,
                Modifier.size(20.dp).graphicsLayer { alpha = chk; scaleX = 0.5f + 0.5f * chk; scaleY = 0.5f + 0.5f * chk },
                tint = p.accent)
        }
    }
}

@Composable
fun adaptivePreviewPalette(): Palette {
    val dark = isSystemInDarkTheme()
    val ctx = LocalContext.current
    val cs = when {
        Build.VERSION.SDK_INT >= 31 -> if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
        dark -> darkColorScheme()
        else -> lightColorScheme()
    }
    return remember(cs) { paletteFromScheme(cs, dark) }
}

// ─────────────────────────── HELPERS ───────────────────────────

fun fmt(v: Double, d: Int): String = String.format(Locale.US, "%.${d}f", v)

fun time(ms: Long): String =
    if (ms == 0L) "—" else SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(ms))

fun levelColor(v: Float, p: Palette): Color = when {
    v < 40 -> p.good; v < 60 -> p.warn; v < 80 -> p.high; else -> p.bad
}

fun levelLabel(v: Float): String = when {
    v < 40 -> "Low load"; v < 60 -> "Moderate load"
    v < 80 -> "High load"; else -> "Critical load"
}

fun statusMessage(s: Stats): String {
    val issues = mutableListOf<String>()
    if (s.cpu >= 80) issues += "CPU is heavily loaded"
    if (s.ramPct >= 85) issues += "memory is almost full"
    if (s.diskPercent >= 90) issues += "disk is running low"
    if (s.swapPct >= 50) issues += "swap is actively used"
    return if (issues.isEmpty()) "System is stable, plenty of resources available."
    else "Warning: " + issues.joinToString(", ") + ". Worth checking the server."
}