package app.varco.vpn

import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.service.quicksettings.TileService
import android.content.ComponentName
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.Config
import kotlinx.coroutines.CompletableDeferred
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
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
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
    val progress: String? = null, // passo in corso (es. creazione di un server a ore)
)

/** Cuore dell'app: accende, spegne e mette in pausa il tunnel WireGuard. */
object Vpn {
    // DNS gratuiti di AdGuard: bloccano pubblicità e tracciamento in tutte le app.
    private val ADBLOCK_DNS = "94.140.14.14, 94.140.15.15, 2a10:50c0::ad1:ff, 2a10:50c0::ad2:ff"
    private const val DEFAULT_DNS = "1.1.1.1, 9.9.9.9"
    const val SOURCE_VPNGATE = "vpngate"
    private const val CONNECTED_OK = "\u0000ok"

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
        if (_state.value.status != Status.ON || ovpn != null || TorLocal.active) return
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
        if (!store.wantConnected) scope.launch { cleanupCloud() }
        // server a ore rimasto a metà (app chiusa durante la creazione): lo cancello, altrimenti costerebbe
        store.pendingCloud?.let { id -> scope.launch { if (runCatching { vultr()?.delete(id) }.isSuccess) store.pendingCloud = null } }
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
                    // Il DNS anti-pubblicità vale quando tutto il traffico passa dalla VPN. Con le VPN "parziali"
                    // (lavoro, università: solo la rete interna) resta il loro DNS, che serve per i nomi interni.
                    val full = isFullTunnel(server.config)
                    val dns = if (store.adblock && full) ADBLOCK_DNS else dnsOf(server.config) ?: (if (full) DEFAULT_DNS else null)
                    if (dns != null) out.append("DNS = ").append(dns).append('\n')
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

    private fun isFullTunnel(cfg: String): Boolean =
        Regex("""(?im)^\s*AllowedIPs\s*=\s*(.+)$""").findAll(cfg).flatMap { it.groupValues[1].split(',') }.map { it.trim() }
            .any { it == "0.0.0.0/0" || it == "::/0" || it == "0.0.0.0/1" || it == "128.0.0.0/1" }

    private fun dnsOf(cfg: String) =
        Regex("""(?im)^\s*DNS\s*=\s*(.+)$""").find(cfg)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }

    // ---------- OpenVPN ----------
    @Volatile private var ovpn: OpenVpnSession? = null

    // Il servizio OpenVPN resta vivo (inattivo) tra una connessione e l'altra: fermarlo mentre ne parte
    // una nuova farebbe chiudere da Android anche la nuova interfaccia VPN.
    private fun stopOpenVpn() {
        val s = ovpn
        ovpn = null
        s?.stop()
        if (TorLocal.active) TorLocal.stopAll(app)
    }

    /** Il sistema ha tolto la VPN "Tor da solo" (altra VPN o spenta dalle impostazioni). */
    fun onTorRevoked() {
        scope.launch {
            if (!TorLocal.active || _state.value.status == Status.CONNECTING) return@launch
            TorLocal.stopAll(app)
            store.wantConnected = false
            _state.update { it.copy(status = Status.OFF, ip = null) }
            updateTile()
            refreshIp()
        }
    }

    private suspend fun connectTorLocal(server: Server) {
        runCatching { backend.setState(tunnel, Tunnel.State.DOWN, null) }
        val s = ovpn; ovpn = null; s?.stop()
        val err = TorLocal.start(app, server.country, store.adblock, store.excludedApps.filter { it != app.packageName }.toSet()) { progress(it) }
        progress(null)
        if (err != null) {
            TorLocal.stopAll(app)
            throw IllegalStateException(err)
        }
    }

    /** Sceglie "Tor da solo" (lo aggiunge all'elenco se manca) e si collega. */
    fun useTorLocal() {
        if (store.servers.none { it.isTorLocal }) store.servers = listOf(Server.torLocal()) + store.servers
        store.selectedId = Server.TORLOCAL_ID
        publish()
        scope.launch { connect(); PauseService.stop(app) }
    }

    /** Il sistema ha tolto la VPN a Varco (altra VPN attivata o spenta dalle impostazioni). */
    fun onOpenVpnRevoked() {
        scope.launch {
            if (ovpn == null || _state.value.status == Status.CONNECTING) return@launch
            stopOpenVpn()
            store.wantConnected = false
            _state.update { it.copy(status = Status.OFF, ip = null) }
            updateTile()
            refreshIp()
        }
    }

    private suspend fun connectOpenVpn(server: Server) {
        runCatching { backend.setState(tunnel, Tunnel.State.DOWN, null) }
        stopOpenVpn()
        val svc = withContext(Dispatchers.IO) { OpenVpnService.obtain(app) }
            ?: throw IllegalStateException("servizio VPN di Android non disponibile")
        val result = CompletableDeferred<String?>()
        // Blocco pubblicità con i server gratuiti; con le VPN di lavoro/università tengo i loro DNS (servono per la rete interna).
        val forcedDns = if (store.adblock && server.source == SOURCE_VPNGATE) ADBLOCK_DNS.split(',').map { it.trim() } else null
        val ref = java.util.concurrent.atomic.AtomicReference<OpenVpnSession?>(null)
        val session = OpenVpnSession(app, svc, server, forcedDns, store.excludedApps.filter { it != app.packageName }.toSet()) { st, detail ->
            val me = ref.get()
            if (ovpn !== me && result.isCompleted) return@OpenVpnSession
            when (st) {
                "CONNECTED" -> if (!result.complete(null)) {
                    _state.update { it.copy(status = Status.ON, error = null) }
                    verify()
                }
                "RECONNECTING" -> if (result.isCompleted && _state.value.status == Status.ON) {
                    _state.update { it.copy(status = Status.CONNECTING, ip = null) }
                }
                "AUTH_FAILED" -> {
                    val msg = if (server.source == SOURCE_VPNGATE) "Questo server gratuito non accetta nuove connessioni ora (pieno o limitato)."
                    else if (server.user.isBlank()) "Questo server chiede nome utente e password: inseriscili con Modifica nell'elenco dei server."
                    else "Nome utente o password non accettati dal server."
                    if (!result.complete(msg)) { scope.launch { stopOpenVpn() }; setError(msg) }
                }
                "EXITED", "FATAL" -> {
                    val last = me?.lastLog()?.lines()?.lastOrNull { it.isNotBlank() }?.take(160) ?: detail
                    val msg = "OpenVPN si è fermato: $last"
                    if (!result.complete(msg) && store.wantConnected && ovpn === me) {
                        ovpn = null
                        _state.update { it.copy(status = Status.ERROR, error = msg, ip = null) }
                        updateTile()
                    }
                }
            }
        }
        ref.set(session)
        ovpn = session
        withContext(Dispatchers.IO) { session.start() }
        // result: null = collegato, testo = errore. withTimeoutOrNull restituisce null anche allo scadere,
        // quindi distinguo i due casi con un valore esplicito.
        val outcome = withTimeoutOrNull(45_000) { result.await() ?: CONNECTED_OK }
        val err = when (outcome) {
            CONNECTED_OK -> null
            null -> "Il server non risponde (OpenVPN): prova un altro server."
            else -> outcome
        }
        if (err != null) {
            stopOpenVpn()
            throw IllegalStateException(err)
        }
    }

    /** Connette al server selezionato. Restituisce un messaggio d'errore o null. */
    suspend fun connect(): String? = lock.withLock {
        val server = store.selected() ?: return@withLock "Aggiungi prima un server".also { setError(it) }
        if (VpnService.prepare(app) != null) return@withLock "Serve il permesso VPN: apri Varco e tocca Connetti".also { setError(it) }
        store.wantConnected = true
        store.pausedUntil = 0
        ipJob?.cancel()
        _state.update { it.copy(status = Status.CONNECTING, error = null, server = server, pausedUntil = 0, ip = null) }
        try {
            if (server.isTorLocal) {
                connectTorLocal(server)
            } else if (server.isOpenVpn) {
                connectOpenVpn(server)
            } else {
                stopOpenVpn()
                val cfg = buildConfig(server)
                backend.setState(tunnel, Tunnel.State.UP, cfg) // se era già su, la libreria lo riconfigura
            }
            _state.update { it.copy(status = Status.ON) }
            updateTile()
            verify()
            if (store.servers.any { it.source == SOURCE_CLOUD && it.id != server.id }) scope.launch { cleanupCloud(server.id) }
            null
        } catch (e: Exception) {
            store.wantConnected = false
            val msg = if (e is IllegalStateException && (server.isOpenVpn || server.isTorLocal)) e.message ?: "Connessione non riuscita"
            else "Connessione non riuscita: ${e.message ?: e.javaClass.simpleName}"
            runCatching { backend.setState(tunnel, Tunnel.State.DOWN, null) }
            setError(msg)
            msg
        }
    }

    suspend fun disconnect() = lock.withLock {
        store.wantConnected = false
        store.pausedUntil = 0
        runCatching { backend.setState(tunnel, Tunnel.State.DOWN, null) }
        stopOpenVpn()
        _state.update { it.copy(status = Status.OFF, error = null, pausedUntil = 0, ip = null) }
        PauseService.stop(app)
        updateTile()
        refreshIp()
        scope.launch { cleanupCloud() } // i server a ore si cancellano quando ti scolleghi
    }

    /** Pausa: spegne il tunnel e lo riaccende da solo dopo [minutes] minuti. */
    suspend fun pause(minutes: Int) = lock.withLock {
        val until = System.currentTimeMillis() + minutes * 60_000L
        store.pausedUntil = until
        store.wantConnected = true
        runCatching { backend.setState(tunnel, Tunnel.State.DOWN, null) }
        stopOpenVpn()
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
            // Con "Tor da solo" Varco è fuori dalla VPN: il controllo passa esplicitamente da Tor.
            val viaTor = store.selected()?.isTorLocal == true
            // Dopo una (ri)connessione WireGuard può impiegare qualche secondo per la prima stretta di mano.
            for (attempt in 1..4) {
                delay(longArrayOf(800L, 2000L, 3000L, 4000L)[attempt - 1])
                info = if (viaTor) Net.myIp(30_000, TorLocal.proxy) else Net.myIp()
                if (info != null) break
            }
            val got = info
            if (viaTor && got != null && got.country.isBlank()) {
                val cc = withContext(Dispatchers.IO) { runCatching { TorLocal.countryOfExit(got.ip) }.getOrNull() }
                if (cc != null) info = got.copy(country = cc)
            }
            val s = _state.value
            if (s.status != Status.ON && s.status != Status.ERROR) return@launch
            _state.update {
                if (info == null) it.copy(checkingIp = false, ip = null, status = Status.ERROR,
                    error = if (viaTor) "Tor non risponde in questo momento: tocca Riprova."
                    else "Il server non risponde. Controlla che sia acceso e che la porta UDP 51820 sia aperta.")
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

    fun renameServer(id: String, name: String, country: String, user: String? = null, pass: String? = null) {
        store.servers = store.servers.map {
            if (it.id == id) it.copy(
                name = name.trim().ifBlank { it.name }, country = country,
                user = user?.trim() ?: it.user, pass = pass ?: it.pass,
            ) else it
        }
        publish()
    }

    /**
     * Usa un server gratuito VPN Gate: lo aggiunge (sostituendo il precedente gratuito) e si collega.
     * I server dei volontari a volte sono pieni o spenti: in quel caso provo da solo i successivi
     * dello stesso paese ([alternatives], già ordinati per qualità), fino a 3 tentativi.
     */
    fun useGate(g: GateServer, alternatives: List<GateServer> = emptyList()) {
        scope.launch {
            // candidati: quello scelto e i migliori dello stesso paese; scarto subito quelli che non rispondono
            val cands = (listOf(g) + alternatives.filter { it.ip != g.ip }).take(8)
            _state.update { it.copy(status = Status.CONNECTING, error = null, ip = null) }
            progress("Cerco un server che risponde…")
            val tries = runCatching { VpnGate.alive(cands) }.getOrDefault(cands).ifEmpty { cands }.take(4)
            progress(null)
            for ((i, cand) in tries.withIndex()) {
                val s = cand.toServer()
                store.servers = store.servers.filter { it.source != SOURCE_VPNGATE } + s
                store.selectedId = s.id
                publish()
                val err = connect()
                PauseService.stop(app)
                if (err == null) return@launch
                if (i < tries.size - 1) _state.update { it.copy(error = "$err Provo un altro server di ${countryName(cand.country)}…") }
            }
        }
    }

    fun deleteServer(id: String) {
        store.servers.find { it.id == id && it.source == SOURCE_CLOUD }?.let { c ->
            scope.launch { runCatching { vultr()?.delete(c.cloudId) } }
        }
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

    // ---------- Tor sopra la VPN: paese di uscita scelto dall'app ----------
    suspend fun torExit(): String? = runCatching {
        store.selected()?.takeIf { it.isTorLocal }?.let { return it.country }
        Net.panel(store.selected()?.panelGateway ?: return null, "/tor").optString("exit")
    }.getOrNull()

    suspend fun torCountries(): Map<String, Int> {
        if (store.selected()?.isTorLocal == true) return withContext(Dispatchers.IO) { TorLocal.countries() }
        val o = Net.panel(store.selected()?.panelGateway ?: throw IllegalStateException("nessun server"), "/tor/countries")
            .getJSONObject("countries")
        return o.keys().asSequence().associateWith { o.getInt(it) }
    }

    /** Cambia il paese di uscita di Tor sul proprio server; poi verifica il nuovo indirizzo. */
    suspend fun setTorExit(cc: String): String? {
        val s = store.selected() ?: return "Nessun server"
        if (s.isTorLocal) {
            _state.update { it.copy(ip = null, checkingIp = true) }
            val err = TorLocal.setExit(app, cc)
            if (err == null) {
                store.servers = store.servers.map { if (it.id == s.id) Server.torLocal(cc) else it }
                publish()
            }
            verify()
            return err
        }
        val gw = s.panelGateway ?: return "Questo profilo non ha il pannello del server"
        return try {
            Net.panel(gw, "/tor?exit=${if (cc.isBlank()) "auto" else cc}", post = true)
            store.servers = store.servers.map {
                if (it.id == s.id) it.copy(country = cc, city = "Uscita Tor: ${if (cc.isBlank()) "automatica" else countryName(cc)}") else it
            }
            publish()
            _state.update { it.copy(ip = null, checkingIp = true) }
            delay(6000) // Tor costruisce i nuovi percorsi
            verify()
            null
        } catch (e: Exception) {
            "Il server non ha risposto: ${e.message ?: "errore"}. Rilancia una volta install.sh sul server per attivare questa funzione."
        }
    }

    // ---------- server a ore (Vultr) ----------
    /** Indirizzo dell'API: modificabile solo dai test automatici. */
    @Volatile var cloudBase: String = "https://api.vultr.com"
    private const val SOURCE_CLOUD = "cloud"

    fun vultr(): VultrClient? = store.vultrKey?.let { VultrClient(it, cloudBase) }

    private fun progress(msg: String?) = _state.update { it.copy(progress = msg) }

    /**
     * Crea un server nel paese scelto, aspetta che sia pronto e si collega.
     * Il server viene cancellato quando ti scolleghi (o scegli un altro server).
     */
    suspend fun startCloud(region: CloudRegion): String? {
        val api = vultr() ?: return "Inserisci prima la chiave API di Vultr"
        if (VpnService.prepare(app) != null) return "Serve il permesso VPN: tocca prima Connetti"
        disconnect()
        _state.update { it.copy(status = Status.CONNECTING, error = null, ip = null) }
        progress("Creo il tuo server a ${region.city}…")
        var start: CloudStart? = null
        try {
            start = api.create(region, if (store.adblock) ADBLOCK_DNS else DEFAULT_DNS)
            store.pendingCloud = start.id
            var ip: String? = null
            val t0 = System.currentTimeMillis()
            while (System.currentTimeMillis() - t0 < 6 * 60_000) {
                if (ip == null) {
                    ip = runCatching { api.ip(start.id) }.getOrNull()
                    progress(if (ip == null) "Il server di ${region.city} si sta accendendo…" else "Il server si configura (circa un minuto)…")
                } else if (api.ready(ip)) break
                delay(3000)
            }
            if (ip == null || !api.ready(ip)) throw IllegalStateException("Il server non si è avviato in tempo")
            val s = Server.parse(start.profile(ip, region), region.city).copy(source = SOURCE_CLOUD, cloudId = start.id)
            store.servers = store.servers + s
            store.selectedId = s.id
            store.pendingCloud = null
            publish()
            progress("Collegamento…")
            val err = connect()
            progress(null)
            return err
        } catch (e: Exception) {
            progress(null)
            start?.let { st -> if (runCatching { api.delete(st.id) }.isSuccess) store.pendingCloud = null } // niente server orfani a pagamento
            val msg = e.message ?: "errore"
            _state.update { it.copy(status = Status.OFF, error = "Server a ore non creato: $msg") }
            return msg
        }
    }

    /** Cancella i server a ore che non servono più (tutti tranne [keepId]). */
    private suspend fun cleanupCloud(keepId: String? = null) {
        val old = store.servers.filter { it.source == SOURCE_CLOUD && it.id != keepId }
        if (old.isEmpty()) return
        val api = vultr()
        for (s in old) {
            val ok = api != null && s.cloudId.isNotBlank() && runCatching { api.delete(s.cloudId) }.isSuccess
            if (ok || api == null) store.servers = store.servers.filter { it.id != s.id }
        }
        if (store.servers.none { it.id == store.selectedId }) store.selectedId = store.servers.firstOrNull()?.id
        publish()
    }

    fun updateTile() {
        runCatching { TileService.requestListeningState(app, ComponentName(app, VarcoTileService::class.java)) }
    }
}
