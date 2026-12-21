package app.varco.vpn

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class Screen { HOME, SERVERS, SETTINGS, APPS }

class MainActivity : ComponentActivity() {
    private var screen by mutableStateOf(Screen.HOME)
    private var message by mutableStateOf<String?>(null)
    private var editRequest by mutableStateOf<String?>(null)
    private var pendingAfterPermission: (() -> Unit)? = null

    private val vpnPermission = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val next = pendingAfterPermission
        pendingAfterPermission = null
        if (Vpn.permissionIntent(this) == null) next?.invoke()
        else message = "Senza il permesso VPN di Android, Varco non può proteggere la connessione."
    }

    private val scanQr = registerForActivityResult(ScanContract()) { r ->
        r.contents?.let { importText(it, "Server ${Vpn.store.servers.size + 1}") }
    }

    private val openFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let { importUri(it) } }

    private val notifPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        Vpn.init(this)
        handleIntent(intent)
        setContent {
            VarcoTheme {
                val st by Vpn.state.collectAsStateWithLifecycle()
                BackHandler(enabled = screen != Screen.HOME) {
                    screen = if (screen == Screen.APPS) Screen.SETTINGS else Screen.HOME
                }
                when (screen) {
                    Screen.HOME -> HomeScreen(
                        st = st, message = message, onMessageShown = { message = null },
                        onPower = ::onPower, onPause = ::onPause, onResume = { Vpn.resumeAsync() },
                        onServers = { screen = Screen.SERVERS },
                        onSettings = { screen = Screen.SETTINGS }, onAdblock = { Vpn.setAdblock(it) },
                        onRetry = { withPermission { lifecycleScope.launch(Dispatchers.IO) { Vpn.connect() } } },
                    )
                    Screen.SERVERS -> ServersScreen(
                        st = st, message = message, onMessageShown = { message = null },
                        onBack = { screen = Screen.HOME },
                        onSelect = { id -> withPermission { Vpn.select(id); if (st.status == Status.OFF) connectNow(); screen = Screen.HOME } },
                        onScan = ::startScan, onFile = { openFile.launch(arrayOf("*/*")) },
                        onPaste = { text -> importText(text, "Server ${Vpn.store.servers.size + 1}") },
                        onRename = { id, name, cc, user, pass -> Vpn.renameServer(id, name, cc, user, pass) },
                        onDelete = { Vpn.deleteServer(it) },
                        onGate = { g, alts -> withPermission { Vpn.useGate(g, alts); screen = Screen.HOME } },
                        editRequest = editRequest, onEditHandled = { editRequest = null },
                        onCloud = { reg -> withPermission { screen = Screen.HOME; lifecycleScope.launch(Dispatchers.IO) { Vpn.startCloud(reg) } } },
                        onTor = { withPermission { Vpn.useTorLocal(); screen = Screen.HOME } },
                    )
                    Screen.SETTINGS -> SettingsScreen(
                        st = st, onBack = { screen = Screen.HOME }, onApps = { screen = Screen.APPS },
                        onAdblock = { Vpn.setAdblock(it) }, onKillSwitch = ::openVpnSettings,
                    )
                    Screen.APPS -> AppsScreen(
                        excluded = st.excludedApps, onBack = { screen = Screen.SETTINGS },
                        onChange = { Vpn.setExcluded(it) },
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        Vpn.refreshIp()
    }

    private fun handleIntent(i: Intent?) {
        val uri = i?.data ?: return
        if (i.action == Intent.ACTION_VIEW) importUri(uri)
    }

    // ---------- azioni ----------
    private fun withPermission(action: () -> Unit) {
        val req = Vpn.permissionIntent(this)
        if (req == null) action() else {
            pendingAfterPermission = action
            vpnPermission.launch(req)
        }
    }

    private fun connectNow() = lifecycleScope.launch(Dispatchers.IO) { Vpn.connect() }

    private fun onPower() {
        val s = Vpn.state.value
        if (s.servers.isEmpty()) { screen = Screen.SERVERS; return }
        when (s.status) {
            Status.OFF -> withPermission { connectNow() }
            Status.PAUSED -> withPermission { Vpn.resumeAsync() }
            else -> lifecycleScope.launch(Dispatchers.IO) { Vpn.disconnect() }
        }
    }

    private fun onPause(minutes: Int) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        lifecycleScope.launch(Dispatchers.IO) { Vpn.pause(minutes) }
    }

    private fun startScan() {
        scanQr.launch(
            ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE).setPrompt("Inquadra il QR del tuo server Varco")
                .setBeepEnabled(false).setOrientationLocked(false),
        )
    }

    private fun importUri(uri: Uri) {
        lifecycleScope.launch {
            val text = withContext(Dispatchers.IO) {
                runCatching { contentResolver.openInputStream(uri)?.use { it.readBytes().take(64_000).toByteArray().decodeToString() } }.getOrNull()
            }
            val name = uri.lastPathSegment?.substringAfterLast('/')?.removeSuffix(".conf")?.removeSuffix(".ovpn") ?: "Server"
            if (text == null) message = "Non riesco a leggere il file" else importText(text, name)
        }
    }

    private fun importText(text: String, fallbackName: String) {
        try {
            val s = Server.parse(text, fallbackName)
            Vpn.addServers(listOf(s))
            screen = Screen.SERVERS
            if (s.needsAuth) {
                message = "Server \"${s.name}\" aggiunto: inserisci nome utente e password"
                editRequest = Vpn.store.servers.firstOrNull { it.config.trim() == s.config.trim() }?.id
            } else {
                message = "Server \"${s.name}\" aggiunto"
            }
        } catch (e: IllegalArgumentException) {
            message = e.message
        }
    }

    private fun openVpnSettings() {
        runCatching { startActivity(Intent(Settings.ACTION_VPN_SETTINGS)) }
            .onFailure { message = "Apri Impostazioni → Rete → VPN" }
    }
}

// ---------- tema ----------
object VarcoColors {
    val On = Color(0xFF12A150)
    val Pause = Color(0xFFD99A00)
    val Err = Color(0xFFD93025)
    val Off = Color(0xFF9AA1AB)
    val Accent = Color(0xFF1F6FEB)
}

@Composable
fun VarcoTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val scheme = if (dark) darkColorScheme(
        primary = Color(0xFF5B9DFF), background = Color(0xFF111317), surface = Color(0xFF1B1E24),
        surfaceVariant = Color(0xFF22262D), onBackground = Color(0xFFECEEF1), onSurface = Color(0xFFECEEF1),
        onSurfaceVariant = Color(0xFF9AA1AB), outline = Color(0xFF2A2E36),
    ) else lightColorScheme(
        primary = VarcoColors.Accent, background = Color(0xFFF6F7F9), surface = Color.White,
        surfaceVariant = Color(0xFFEFF1F4), onBackground = Color(0xFF15181D), onSurface = Color(0xFF15181D),
        onSurfaceVariant = Color(0xFF6B7280), outline = Color(0xFFE5E7EB),
    )
    // Surface imposta il colore del testo giusto (chiaro su scuro e viceversa) per tutta l'app.
    MaterialTheme(colorScheme = scheme) {
        androidx.compose.material3.Surface(
            modifier = androidx.compose.ui.Modifier.fillMaxSize(),
            color = scheme.background,
            contentColor = scheme.onBackground,
            content = content,
        )
    }
}
