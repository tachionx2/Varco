package app.varco.vpn

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.VpnService
import android.os.ParcelFileDescriptor
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.torproject.jni.TorService
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

/** Libreria tun2socks (hev-socks5-tunnel, MIT): porta il traffico della VPN di Android in un proxy SOCKS. */
object TProxyService {
    @JvmStatic external fun TProxyStartService(configPath: String, fd: Int): Boolean
    @JvmStatic external fun TProxyStopService(): Boolean
    @JvmStatic external fun TProxyIsRunning(): Boolean
    // la libreria registra tutte e quattro: se ne manca una Android chiude l'app
    @JvmStatic external fun TProxyGetStats(): LongArray?

    val available: Boolean by lazy { runCatching { System.loadLibrary("hev-socks5-tunnel"); true }.getOrDefault(false) }
}

/** Servizio VPN di Android per la modalità "Tor da solo" (nessun server necessario). */
class TorVpnService : VpnService() {
    override fun onCreate() { super.onCreate(); instance.set(this) }
    override fun onDestroy() { instance.compareAndSet(this, null); super.onDestroy() }
    override fun onRevoke() { Vpn.onTorRevoked(); super.onRevoke() }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_NOT_STICKY

    companion object {
        val instance = AtomicReference<TorVpnService?>(null)
        fun obtain(ctx: Context): TorVpnService? {
            instance.get()?.let { return it }
            runCatching { ctx.startService(Intent(ctx, TorVpnService::class.java)) }
            for (i in 0 until 50) { instance.get()?.let { return it }; Thread.sleep(100) }
            return null
        }
    }
}

/**
 * "Tor da solo": Tor gira dentro Varco e tutto il traffico del telefono passa dalla rete Tor.
 * - Tor (Guardian Project) ascolta su 127.0.0.1:39050 (SOCKS);
 * - tun2socks prende il traffico della VPN di Android e lo consegna a Tor, con i nomi dei siti
 *   (i nomi li risolve Tor all'uscita: nessuna richiesta DNS esce in chiaro);
 * - con il blocco pubblicità attivo, un piccolo filtro in mezzo rifiuta i domini pubblicitari;
 * - UDP non passa (Tor non lo supporta): le app ripiegano su TCP, niente fughe.
 * Varco stesso è escluso dalla VPN, perché le connessioni di Tor devono uscire direttamente.
 */
object TorLocal {
    const val SOCKS_PORT = 39050
    const val FILTER_PORT = 39051
    private const val DNS_FAKE = "198.18.0.2"

    @Volatile private var pfd: ParcelFileDescriptor? = null
    @Volatile private var filter: SocksFilter? = null
    @Volatile var active = false
        private set

    val proxy: Proxy get() = Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", SOCKS_PORT))

    fun componentsReady(): Boolean = TProxyService.available

    /** Avvia Tor (se non è già acceso) e aspetta il primo circuito. */
    private suspend fun startTor(ctx: Context, exitNodes: List<String>, timeoutMs: Long = 150_000): String? {
        val torrc = buildString {
            append("SOCKSPort 127.0.0.1:$SOCKS_PORT\n")
            append("HTTPTunnelPort 0\n")
            append("AvoidDiskWrites 1\n")
            if (exitNodes.isNotEmpty()) {
                append("ExitNodes ").append(exitNodes.joinToString(",") { "$$it" }).append('\n')
                append("StrictNodes 1\n")
            }
        }
        // sempre da capo: un Tor già acceso non riannuncerebbe lo stato "pronto"
        stopTor(ctx)
        kotlinx.coroutines.delay(800)
        TorService.getTorrc(ctx).apply { parentFile?.mkdirs(); writeText(torrc) }
        val done = CompletableDeferred<String?>()
        val rx = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                if (i.action == TorService.ACTION_STATUS && i.getStringExtra(TorService.EXTRA_STATUS) == TorService.STATUS_ON) done.complete(null)
                if (i.action == TorService.ACTION_ERROR) done.complete("Tor: " + (i.getStringExtra(Intent.EXTRA_TEXT) ?: "errore"))
            }
        }
        val lbm = LocalBroadcastManager.getInstance(ctx)
        lbm.registerReceiver(rx, IntentFilter(TorService.ACTION_STATUS).apply { addAction(TorService.ACTION_ERROR) })
        try {
            ctx.startService(Intent(ctx, TorService::class.java))
            val r = withTimeoutOrNull(timeoutMs) { done.await() ?: "ok" }
            return when (r) {
                "ok" -> null
                null -> "Tor non è riuscito a collegarsi alla sua rete in tempo. Controlla internet e riprova."
                else -> r
            }
        } finally {
            lbm.unregisterReceiver(rx)
        }
    }

    private fun stopTor(ctx: Context) {
        runCatching { ctx.stopService(Intent(ctx, TorService::class.java)) }
    }

    /**
     * Cambia impostazioni a Tor acceso, dal suo canale di controllo (niente riavvio: pochi secondi invece di decine).
     * Restituisce false se il canale non è disponibile.
     */
    private fun control(ctx: Context, f: (net.freehaven.tor.control.TorControlConnection) -> Unit): Boolean {
        val latch = java.util.concurrent.CountDownLatch(1)
        var svc: TorService? = null
        val conn = object : android.content.ServiceConnection {
            override fun onServiceConnected(n: android.content.ComponentName?, b: android.os.IBinder?) {
                svc = (b as? TorService.LocalBinder)?.service
                latch.countDown()
            }
            override fun onServiceDisconnected(n: android.content.ComponentName?) {}
        }
        if (!runCatching { ctx.bindService(Intent(ctx, TorService::class.java), conn, 0) }.getOrDefault(false)) return false
        return try {
            if (!latch.await(3, java.util.concurrent.TimeUnit.SECONDS)) return false
            val c = svc?.torControlConnection ?: return false
            f(c)
            true
        } catch (e: Exception) {
            android.util.Log.w("VARCO", "controllo Tor: $e")
            false
        } finally {
            runCatching { ctx.unbindService(conn) }
        }
    }

    /** Applica le uscite scelte a Tor acceso. */
    private fun applyExits(ctx: Context, fps: List<String>): Boolean = control(ctx) { c ->
        if (fps.isEmpty()) c.resetConf(listOf("ExitNodes", "StrictNodes"))
        else c.setConf(listOf("ExitNodes " + fps.joinToString(",") { "$$it" }, "StrictNodes 1"))
        c.signal("NEWNYM") // le nuove connessioni usano subito percorsi nuovi
    }

    /** Collega: Tor, poi la VPN di Android verso Tor. Restituisce un errore o null. */
    suspend fun start(ctx: Context, exitCc: String, adblock: Boolean, excluded: Set<String>, progress: (String) -> Unit): String? =
        withContext(Dispatchers.IO) {
            if (!componentsReady()) return@withContext "Componente Tor non incluso in questa versione dell'app"
            appCtx = ctx.applicationContext
            stopTunnel()
            val svc = TorVpnService.obtain(ctx) ?: return@withContext "Servizio VPN di Android non disponibile"
            progress("Mi collego alla rete Tor (la prima volta può volerci un minuto)…")
            // Paese già scelto in passato: le sue uscite sono in memoria sul telefono, Tor parte una volta sola.
            val known = if (exitCc.isBlank()) emptyList() else runCatching { exitsIn(exitCc, diskOnly = true) }.getOrDefault(emptyList())
            startTor(ctx, known)?.let { stopTor(ctx); return@withContext it }
            if (exitCc.isNotBlank() && known.isEmpty()) {
                progress("Scelgo le uscite Tor in ${countryName(exitCc)}…")
                val fps = runCatching { exitsIn(exitCc) }.getOrDefault(emptyList())
                if (fps.isEmpty()) { stopTor(ctx); return@withContext "Nessuna uscita Tor disponibile ora in ${countryName(exitCc)}: scegli un altro paese." }
                if (!applyExits(ctx, fps)) startTor(ctx, fps)?.let { stopTor(ctx); return@withContext it }
            }
            progress("Avvio la protezione…")
            val port = if (adblock) {
                runCatching { SocksFilter(ctx, FILTER_PORT, SOCKS_PORT).also { it.start(); filter = it } }.getOrNull()?.let { FILTER_PORT } ?: SOCKS_PORT
            } else SOCKS_PORT
            val b = svc.Builder()
                .setSession("Varco · Tor")
                .setMtu(8500)
                .addAddress("198.18.0.1", 32)
                .addAddress("fd00:7a:6f::1", 128)
                .addRoute("0.0.0.0", 0)
                .addRoute("::", 0)
                .addDnsServer(DNS_FAKE)
            runCatching { b.addDisallowedApplication(ctx.packageName) }
            for (p in excluded) runCatching { b.addDisallowedApplication(p) }
            val fd = b.establish() ?: run { stopAll(ctx); return@withContext "Serve il permesso VPN: apri Varco e tocca Connetti" }
            pfd = fd
            val conf = File(ctx.filesDir, "tun2socks.yml")
            conf.writeText(
                """
                tunnel:
                  mtu: 8500
                  ipv4: 198.18.0.1
                  ipv6: 'fd00:7a:6f::1'
                socks5:
                  port: $port
                  address: 127.0.0.1
                  udp: 'udp'
                mapdns:
                  address: $DNS_FAKE
                  port: 53
                  network: 100.64.0.0
                  netmask: 255.192.0.0
                  cache-size: 10000
                misc:
                  task-stack-size: 81920
                  connect-timeout: 30000
                """.trimIndent() + "\n"
            )
            if (!TProxyService.TProxyStartService(conf.absolutePath, fd.fd)) {
                stopAll(ctx); return@withContext "Avvio del tunnel non riuscito"
            }
            active = true
            // tengo aggiornata la copia dell'elenco delle uscite per i prossimi avvii
            if (exitCc.isNotBlank()) Thread { runCatching { onionoo() } }.start()
            null
        }

    /** Cambia il paese di uscita con Tor acceso (la VPN resta su: niente fughe nel frattempo). */
    suspend fun setExit(ctx: Context, cc: String): String? = withContext(Dispatchers.IO) {
        val fps = if (cc.isBlank()) emptyList() else runCatching { exitsIn(cc) }.getOrElse { return@withContext "Elenco delle uscite non disponibile: ${it.message}" }
        if (cc.isNotBlank() && fps.isEmpty()) return@withContext "Nessuna uscita Tor disponibile ora in ${countryName(cc)}"
        if (applyExits(ctx, fps)) null else startTor(ctx, fps)
    }

    private fun stopTunnel() {
        if (TProxyService.available) runCatching { TProxyService.TProxyStopService() }
        runCatching { pfd?.close() }
        pfd = null
        filter?.stop()
        filter = null
        active = false
    }

    fun stopAll(ctx: Context) {
        stopTunnel()
        stopTor(ctx)
    }

    // ---------- paesi di uscita (Onionoo, letto attraverso Tor stesso) ----------
    @Volatile private var relaysCache: Pair<Long, org.json.JSONArray>? = null
    @Volatile private var appCtx: Context? = null
    private fun diskCache(): File? = appCtx?.let { File(it.filesDir, "tor-exits.json") }

    /** Elenco delle uscite: memoria (10 minuti), poi rete attraverso Tor, poi copia sul telefono (fino a 3 giorni). */
    private fun onionoo(diskOnly: Boolean = false): org.json.JSONArray {
        relaysCache?.let { (t, r) -> if (diskOnly || System.currentTimeMillis() - t < 10 * 60_000) return r }
        val disk = { diskCache()?.takeIf { it.exists() && System.currentTimeMillis() - it.lastModified() < 3 * 86_400_000L }
            ?.let { f -> runCatching { JSONObject(f.readText()).getJSONArray("relays") }.getOrNull() } }
        if (diskOnly) return disk() ?: org.json.JSONArray()
        val url = URL("https://onionoo.torproject.org/details?type=relay&running=true&flag=Exit&fields=fingerprint,country,exit_probability,or_addresses,exit_addresses")
        val c = url.openConnection(proxy) as HttpURLConnection
        c.connectTimeout = 30_000
        c.readTimeout = 60_000
        try {
            if (c.responseCode !in 200..299) throw java.io.IOException("HTTP ${c.responseCode}")
            val text = c.inputStream.bufferedReader().use { it.readText() }
            val r = JSONObject(text).getJSONArray("relays")
            relaysCache = System.currentTimeMillis() to r
            runCatching { diskCache()?.writeText(text) }
            return r
        } catch (e: Exception) {
            return disk() ?: throw e
        } finally { c.disconnect() }
    }

    /** Paese di un'uscita Tor secondo l'elenco ufficiale dei nodi (i servizi web spesso non lo dicono per Tor). */
    fun countryOfExit(ip: String): String? {
        val r = onionoo()
        for (i in 0 until r.length()) {
            val o = r.getJSONObject(i)
            val ex = o.optJSONArray("exit_addresses")
            val or = o.optJSONArray("or_addresses")
            val hit = (ex != null && (0 until ex.length()).any { ex.getString(it) == ip }) ||
                (or != null && (0 until or.length()).any { or.getString(it).substringBeforeLast(':').trim('[', ']') == ip })
            if (hit) return o.optString("country").uppercase().takeIf { it.length == 2 }
        }
        return null
    }

    fun countries(): Map<String, Int> {
        val r = onionoo()
        val out = HashMap<String, Int>()
        for (i in 0 until r.length()) {
            val cc = r.getJSONObject(i).optString("country").uppercase()
            if (cc.length == 2) out[cc] = (out[cc] ?: 0) + 1
        }
        return out
    }

    private fun exitsIn(cc: String, diskOnly: Boolean = false): List<String> {
        val r = onionoo(diskOnly)
        return (0 until r.length()).map { r.getJSONObject(it) }
            .filter { it.optString("country").equals(cc, ignoreCase = true) }
            .sortedByDescending { it.optDouble("exit_probability", 0.0) }
            .take(40).map { it.getString("fingerprint") }
    }
}

/**
 * Filtro SOCKS5 davanti a Tor: rifiuta i domini pubblicitari (stesso elenco dell'estensione),
 * per tutto il resto inoltra la richiesta a Tor così com'è.
 */
class SocksFilter(private val ctx: Context, private val port: Int, private val torPort: Int) {
    private var server: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool()
    private val blocked: Set<String> by lazy {
        runCatching { ctx.assets.open("adblock-domains.txt").bufferedReader().useLines { s -> s.map { it.trim() }.filter { it.isNotEmpty() }.toHashSet() } }
            .getOrDefault(hashSetOf())
    }

    fun isBlocked(host: String): Boolean {
        var h = host.lowercase().trimEnd('.')
        while (true) {
            if (h in blocked) return true
            val i = h.indexOf('.')
            if (i < 0) return false
            h = h.substring(i + 1)
            if (!h.contains('.')) return false
        }
    }

    fun start() {
        blocked.size // carica l'elenco prima della prima connessione
        val s = ServerSocket()
        s.reuseAddress = true
        s.bind(InetSocketAddress("127.0.0.1", port), 256)
        server = s
        pool.execute {
            while (!s.isClosed) {
                val c = runCatching { s.accept() }.getOrNull() ?: break
                pool.execute { handle(c) }
            }
        }
    }

    fun stop() {
        runCatching { server?.close() }
        pool.shutdownNow()
    }

    private fun readN(i: InputStream, n: Int): ByteArray {
        val b = ByteArray(n)
        var o = 0
        while (o < n) { val r = i.read(b, o, n - o); if (r < 0) throw java.io.EOFException(); o += r }
        return b
    }

    private fun handle(c: Socket) {
        var t: Socket? = null
        try {
            c.tcpNoDelay = true
            val ci = c.getInputStream(); val co = c.getOutputStream()
            // saluto: VER NMETHODS METHODS
            val g = readN(ci, 2)
            if (g[0].toInt() != 5) return
            readN(ci, g[1].toInt() and 0xff)
            co.write(byteArrayOf(5, 0))
            // richiesta: VER CMD RSV ATYP ...
            val h = readN(ci, 4)
            val cmd = h[1].toInt()
            val atyp = h[3].toInt()
            val addr: ByteArray
            var host: String? = null
            when (atyp) {
                1 -> addr = readN(ci, 4)
                4 -> addr = readN(ci, 16)
                3 -> { val l = readN(ci, 1); val d = readN(ci, l[0].toInt() and 0xff); addr = l + d; host = String(d, Charsets.US_ASCII) }
                else -> return
            }
            val p = readN(ci, 2)
            if (cmd != 1) { co.write(byteArrayOf(5, 7, 0, 1, 0, 0, 0, 0, 0, 0)); return } // solo CONNECT (Tor non fa UDP)
            if (host != null && isBlocked(host)) { co.write(byteArrayOf(5, 2, 0, 1, 0, 0, 0, 0, 0, 0)); return }
            val ts = Socket()
            t = ts
            ts.tcpNoDelay = true
            ts.connect(InetSocketAddress("127.0.0.1", torPort), 10_000)
            val ti = ts.getInputStream(); val to = ts.getOutputStream()
            to.write(byteArrayOf(5, 1, 0))
            val ga = readN(ti, 2)
            if (ga[1].toInt() != 0) return
            to.write(h + addr + p) // la risposta di Tor torna al client attraverso il tubo qui sotto
            to.flush()
            pool.execute { pipe(ti, co, c, ts) }
            pipe(ci, to, c, ts)
        } catch (_: Exception) {
        } finally {
            if (t == null) runCatching { c.close() }
        }
    }

    private fun pipe(i: InputStream, o: OutputStream, a: Socket, b: Socket) {
        val buf = ByteArray(16 * 1024)
        try {
            while (true) { val n = i.read(buf); if (n < 0) break; o.write(buf, 0, n) }
        } catch (_: Exception) {
        } finally {
            runCatching { a.close() }; runCatching { b.close() }
        }
    }
}
