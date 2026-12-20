package app.varco.vpn

import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.service.quicksettings.TileService
import android.content.ComponentName
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.Config
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.ByteArrayInputStream

enum class Status { OFF, CONNECTING, ON, PAUSED, ERROR }

data class VpnState(
    val status: Status = Status.OFF,
    val server: Server? = null,
    val servers: List<Server> = emptyList(),
    val pausedUntil: Long = 0,
    val error: String? = null,
    val ip: IpInfo? = null,
    val checkingIp: Boolean = false,
    val adblock: Boolean = true,
    val excludedApps: Set<String> = emptySet(),
)

/** Cuore dell'app: accende, spegne e mette in pausa il tunnel WireGuard. */
object Vpn {
    // DNS gratuiti di AdGuard: bloccano pubblicità e tracciamento in tutte le app.
    private val ADBLOCK_DNS = "94.140.14.14, 94.140.15.15, 2a10:50c0::ad1:ff, 2a10:50c0::ad2:ff"
    private const val DEFAULT_DNS = "1.1.1.1, 9.9.9.9"

    private lateinit var app: Context
    lateinit var store: Store
        private set
    private val backend by lazy { GoBackend(app) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Mutex()
    private var ipJob: Job? = null

    private val _state = MutableStateFlow(VpnState())
    val state: StateFlow<VpnState> = _state.asStateFlow()

    private val tunnel = object : Tunnel {
        override fun getName() = "varco"
        override fun onStateChange(newState: Tunnel.State) {
            if (newState == Tunnel.State.DOWN && _state.value.status == Status.ON) scope.launch { onUnexpectedDown() }
        }
    }

    /**
     * Il tunnel è caduto senza che l'utente lo chiedesse. Due casi:
     * - un'altra app VPN ha preso il controllo (permesso revocato): rispetto la scelta e mi spengo;
     * - riavvio interno del servizio VPN (es. cambio impostazioni): mi riconnetto da solo.
     */
    private suspend fun onUnexpectedDown() {
        delay(700)
        if (_state.value.status != Status.ON) return
        if (runCatching { backend.getState(tunnel) }.getOrNull() == Tunnel.State.UP) return
        if (VpnService.prepare(app) != null || !store.wantConnected) {
            store.wantConnected = false
            _state.update { it.copy(status = Status.OFF, ip = null) }
            updateTile()
            refreshIp()
        } else {
            connect()
        }
    }

    fun init(ctx: Context) {
        if (::app.isInitialized) return
        app = ctx.applicationContext
        store = Store(app)
        GoBackend.setAlwaysOnCallback { scope.launch { connect() } }
        publish()
        // Se ero in pausa e l'app è stata chiusa, la pausa riparte (o è già scaduta).
        if (store.wantConnected && store.pausedUntil > System.currentTimeMillis()) {
            _state.update { it.copy(status = Status.PAUSED) }
            PauseService.start(app, store.pausedUntil)
        }
    }

    private fun publish() {
        _state.update {
            it.copy(
                servers = store.servers, server = store.selected(), pausedUntil = store.pausedUntil,
                adblock = store.adblock, excludedApps = store.excludedApps,
            )
        }
    }

    /** Intent da mostrare per il permesso VPN di Android, o null se già concesso. */
    fun permissionIntent(ctx: Context): Intent? = VpnService.prepare(ctx)

    private fun buildConfig(server: Server): Config {
        val out = StringBuilder()
        var inInterface = false
        for (raw in server.config.lines()) {
            val line = raw.trim()
            if (line.startsWith("[")) {
                inInterface = line.equals("[Interface]", ignoreCase = true)
                out.append(raw).append('\n')
                if (inInterface) {
                    val dns = if (store.adblock) ADBLOCK_DNS else (dnsOf(server.config) ?: DEFAULT_DNS)
                    out.append("DNS = ").append(dns).append('\n')
                    val ex = store.excludedApps.filter { it.isNotBlank() && it != app.packageName }
                    if (ex.isNotEmpty()) out.append("ExcludedApplications = ").append(ex.joinToString(", ")).append('\n')
                }
                continue
            }
            if (inInterface) {
                val key = line.substringBefore('=').trim().lowercase()
                if (key == "dns" || key == "excludedapplications" || key == "includedapplications") continue
            }
            out.append(raw).append('\n')
        }
        return Config.parse(ByteArrayInputStream(out.toString().toByteArray()))
    }

    private fun dnsOf(cfg: String) =
        Regex("""(?im)^\s*DNS\s*=\s*(.+)$""").find(cfg)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }

    /** Connette al server selezionato. Restituisce un messaggio d'errore o null. */
    suspend fun connect(): String? = lock.withLock {
        val server = store.selected() ?: return@withLock "Aggiungi prima un server".also { setError(it) }
        if (VpnService.prepare(app) != null) return@withLock "Serve il permesso VPN: apri Varco e tocca Connetti".also { setError(it) }
        store.wantConnected = true
        store.pausedUntil = 0
        ipJob?.cancel()
        _state.update { it.copy(status = Status.CONNECTING, error = null, server = server, pausedUntil = 0, ip = null) }
        try {
            val cfg = buildConfig(server)
            backend.setState(tunnel, Tunnel.State.UP, cfg) // se era già su, la libreria lo riconfigura
            _state.update { it.copy(status = Status.ON) }
            updateTile()
            verify()
            null
        } catch (e: Exception) {
            store.wantConnected = false
            val msg = "Connessione non riuscita: ${e.message ?: e.javaClass.simpleName}"
            runCatching { backend.setState(tunnel, Tunnel.State.DOWN, null) }
            setError(msg)
            msg
        }
    }

    suspend fun disconnect() = lock.withLock {
        store.wantConnected = false
        store.pausedUntil = 0
        runCatching { backend.setState(tunnel, Tunnel.State.DOWN, null) }
        _state.update { it.copy(status = Status.OFF, error = null, pausedUntil = 0, ip = null) }
        PauseService.stop(app)
        updateTile()
        refreshIp()
    }

    /** Pausa: spegne il tunnel e lo riaccende da solo dopo [minutes] minuti. */
    suspend fun pause(minutes: Int) = lock.withLock {
        val until = System.currentTimeMillis() + minutes * 60_000L
        store.pausedUntil = until
        store.wantConnected = true
        runCatching { backend.setState(tunnel, Tunnel.State.DOWN, null) }
        _state.update { it.copy(status = Status.PAUSED, pausedUntil = until, error = null, ip = null) }
        PauseService.start(app, until)
        updateTile()
        refreshIp()
    }

    fun resumeAsync() = scope.launch { connect(); PauseService.stop(app) }

    /** Dopo la connessione controllo che internet passi davvero dal server. */
    private fun verify() {
        ipJob?.cancel()
        ipJob = scope.launch {
            _state.update { it.copy(checkingIp = true) }
            var info: IpInfo? = null
            // Dopo una (ri)connessione WireGuard può impiegare qualche secondo per la prima stretta di mano.
            for (attempt in 1..4) {
                delay(longArrayOf(800L, 2000L, 3000L, 4000L)[attempt - 1])
                info = Net.myIp()
                if (info != null) break
            }
            val s = _state.value
            if (s.status != Status.ON && s.status != Status.ERROR) return@launch
            _state.update {
                if (info == null) it.copy(checkingIp = false, ip = null, status = Status.ERROR,
                    error = "Il server non risponde. Controlla che sia acceso e che la porta UDP 51820 sia aperta.")
                else it.copy(checkingIp = false, ip = info, error = null, status = Status.ON)
            }
            updateTile()
        }
    }

    fun refreshIp() {
        if (_state.value.status == Status.ON || _state.value.status == Status.ERROR) { verify(); return }
        ipJob?.cancel()
        ipJob = scope.launch {
            _state.update { it.copy(checkingIp = true) }
            delay(400)
            val info = Net.myIp()
            _state.update { it.copy(checkingIp = false, ip = info) }
        }
    }

    private fun setError(msg: String) {
        _state.update { s -> s.copy(status = if (s.status == Status.ON) Status.ERROR else Status.OFF, error = msg) }
        updateTile()
    }

    // ---------- gestione server e impostazioni ----------
    fun addServers(list: List<Server>) {
        val all = store.servers.toMutableList()
        for (s in list) {
            val i = all.indexOfFirst { it.config.trim() == s.config.trim() }
            if (i >= 0) all[i] = s.copy(id = all[i].id) else all.add(s)
        }
        store.servers = all
        if (store.selectedId == null || all.none { it.id == store.selectedId }) store.selectedId = list.firstOrNull()?.id
        publish()
        // Paese e città dove mancano
        for (s in list.filter { it.country.isBlank() }) scope.launch {
            val host = s.endpointHost ?: return@launch
            val (cc, city) = Net.locate(host) ?: return@launch
            updateServer(s.config) { it.copy(country = cc, city = it.city.ifBlank { city }) }
        }
    }

    private fun updateServer(config: String, f: (Server) -> Server) {
        store.servers = store.servers.map { if (it.config.trim() == config.trim()) f(it) else it }
        publish()
    }

    fun renameServer(id: String, name: String, country: String) {
        store.servers = store.servers.map {
            if (it.id == id) it.copy(name = name.trim().ifBlank { it.name }, country = country) else it
        }
        publish()
    }

    fun deleteServer(id: String) {
        val wasSelected = store.selectedId == id
        store.servers = store.servers.filter { it.id != id }
        if (wasSelected) {
            store.selectedId = store.servers.firstOrNull()?.id
            if (_state.value.status != Status.OFF) scope.launch { disconnect() }
        }
        publish()
    }

    /** Sceglie un server; se ero connesso, mi sposto subito sul nuovo. */
    fun select(id: String) {
        store.selectedId = id
        publish()
        if (_state.value.status != Status.OFF) scope.launch { connect(); PauseService.stop(app) }
    }

    fun setAdblock(on: Boolean) { store.adblock = on; publish(); reconnectIfActive() }

    fun setExcluded(apps: Set<String>) { store.excludedApps = apps; publish(); reconnectIfActive() }

    private fun reconnectIfActive() {
        if (_state.value.status == Status.ON || _state.value.status == Status.ERROR) scope.launch { connect() }
    }

    fun updateTile() {
        runCatching { TileService.requestListeningState(app, ComponentName(app, VarcoTileService::class.java)) }
    }
}
