package app.varco.vpn

import android.content.Context
import android.content.Intent
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.net.VpnService
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.FileDescriptor
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicReference

/** Riconoscimento e preparazione dei profili OpenVPN (.ovpn). */
object OvpnConfig {
    // Direttive che eseguono programmi, scrivono file o interferiscono con la gestione di Varco: rimosse.
    private val REMOVED = setOf(
        "up", "down", "route-up", "route-pre-down", "ipchange", "tls-verify", "auth-user-pass-verify",
        "client-connect", "client-disconnect", "learn-address", "plugin", "daemon", "log", "log-append",
        "management", "management-hold", "management-query-passwords", "management-client", "management-signal",
        "management-up-down", "management-forget-disconnect", "user", "group", "chroot", "writepid", "status",
        "dev-node", "script-security", "auth-user-pass", "askpass", "syslog", "cd", "machine-readable-output",
        "verb", "mute", "service", "tmp-dir", "config", "dev", "dev-type", "setenv",
        "iproute", "pkcs11-providers", "pkcs11-id-management", "providers", "engine", "replay-persist", "dns-updown",
        "tls-export-cert", "up-restart", "mode", "server", "server-bridge", "tls-server", "client-config-dir",
        "ifconfig-pool-persist", "tls-crypt-v2-verify", "setcon", "echo", "connect-retry-max",
    )

    // Per i profili di sconosciuti (server gratuiti): passano solo le direttive di questo elenco.
    private val STRICT_OK = setOf(
        "client", "tls-client", "pull", "proto", "remote", "resolv-retry", "nobind", "persist-key", "persist-tun",
        "cipher", "auth", "data-ciphers", "data-ciphers-fallback", "remote-cert-tls", "ns-cert-type", "comp-lzo",
        "compress", "key-direction", "tls-version-min", "tls-cipher", "float", "redirect-gateway", "remote-random",
        "explicit-exit-notify", "tun-mtu", "mssfix", "fragment", "sndbuf", "rcvbuf", "keepalive", "ping",
        "ping-restart", "reneg-sec", "route-delay", "verify-x509-name", "allow-compression",
    )
    private val INLINE_OK = setOf(
        "ca", "cert", "key", "dh", "extra-certs", "pkcs12", "secret", "tls-auth", "tls-crypt", "tls-crypt-v2",
        "crl-verify", "http-proxy-user-pass", "connection", "peer-fingerprint", "auth-user-pass",
    )
    private val KEY = Regex("^[a-z0-9-]+$")

    /** Direttiva accettabile? Il nome deve essere scritto in chiaro (niente virgolette o barre rovesciate). */
    private fun lineOk(line: String, strict: Boolean): Boolean {
        if (line.isEmpty() || line.startsWith("#") || line.startsWith(";")) return false
        val key = line.split(Regex("""\s+"""), limit = 2)[0].lowercase().removePrefix("--")
        if (!KEY.matches(key) || key.startsWith("management") || key in REMOVED) return false
        return !strict || key in STRICT_OK
    }

    /** Protocollo (true = TCP) e porta del primo server del profilo. */
    fun remoteEndpoint(text: String): Pair<Boolean, Int> {
        var tcp = Regex("""(?m)^\s*proto\s+(\S+)""").find(text)?.groupValues?.get(1)?.lowercase()?.startsWith("tcp") == true
        val m = Regex("""(?m)^\s*remote\s+\S+(?:\s+(\d+))?(?:\s+(\S+))?""").find(text)
        m?.groupValues?.getOrNull(2)?.takeIf { it.isNotEmpty() }?.let { tcp = it.lowercase().startsWith("tcp") }
        return tcp to (m?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 1194)
    }

    fun isOpenVpn(text: String): Boolean =
        Regex("""(?m)^\s*remote\s+\S+""").containsMatchIn(text) &&
            Regex("""(?m)^\s*(client|tls-client|pull)\b""").containsMatchIn(text)

    fun needsAuth(text: String): Boolean = Regex("""(?m)^\s*auth-user-pass\b""").containsMatchIn(text)

    fun remoteHost(text: String): String? =
        Regex("""(?m)^\s*remote\s+(\S+)""").find(text)?.groupValues?.get(1)

    /**
     * Profilo pronto per il processo OpenVPN, con la gestione affidata a Varco.
     * [strict]: profilo di sconosciuti (server gratuiti), passano solo le direttive conosciute e innocue.
     */
    fun prepare(text: String, managementSocket: String, strict: Boolean = false): String {
        val out = StringBuilder()
        var inline: String? = null
        var cipher: String? = null
        var hasFallback = false
        for (raw in text.replace("\r\n", "\n").replace("\uFEFF", "").replace("\u0000", "").lines()) {
            val line = raw.trim()
            val tag = inline
            if (tag != null) {
                // OpenVPN chiude il blocco su qualunque riga che INIZIA con la chiusura: faccio lo stesso,
                // così nessuna riga può essere "dati" per Varco e "direttiva" per OpenVPN.
                if (line.lowercase().startsWith("</$tag>")) { out.append("</$tag>\n"); inline = null }
                else if (tag != "connection" || lineOk(line, strict)) out.append(raw).append('\n')
                continue
            }
            if (line.startsWith("<")) {
                val t = Regex("""^<([a-z0-9-]+)>$""", RegexOption.IGNORE_CASE).find(line)?.groupValues?.get(1)?.lowercase()
                if (t != null && t in INLINE_OK && !(strict && t == "auth-user-pass")) { inline = t; out.append("<$t>\n") }
                continue
            }
            if (!lineOk(line, strict)) continue
            val key = line.split(Regex("""\s+"""), limit = 2)[0].lowercase().removePrefix("--")
            if (key == "cipher") cipher = line.split(Regex("""\s+""")).getOrNull(1)
            if (key == "data-ciphers-fallback") hasFallback = true
            out.append(line).append('\n')
        }
        inline?.let { out.append("</$it>\n") }
        out.append("dev tun\n")
        if (needsAuth(text)) out.append("auth-user-pass\n")
        // Server più vecchi (es. VPN Gate) usano cifrari CBC senza negoziazione: li accetto come riserva.
        if (cipher != null && !hasFallback) out.append("data-ciphers-fallback ").append(cipher).append('\n')
        out.append("management ").append(managementSocket).append(" unix\n")
        out.append("management-hold\nmanagement-query-passwords\nscript-security 1\nverb 3\n")
        // Un server spento va riconosciuto in fretta (10 s a tentativo, 2 tentativi) per passare al successivo.
        out.append("server-poll-timeout 10\nconnect-retry 2\nconnect-retry-max 2\nresolv-retry 20\n")
        return out.toString()
    }
}

/** Una connessione OpenVPN: processo separato + interfaccia di gestione (protocollo Android di OpenVPN). */
class OpenVpnSession(
    private val ctx: Context,
    private val service: OpenVpnService,
    private val server: Server,
    private val forcedDns: List<String>?,
    private val excludedApps: Set<String>,
    private val onState: (state: String, detail: String) -> Unit,
) {
    private var process: Process? = null
    private var socket: LocalSocket? = null
    private var out: OutputStream? = null
    @Volatile private var stopping = false
    private val log = ArrayDeque<String>()

    // configurazione raccolta prima di OPENTUN
    private var ifconfig: String? = null
    private var ifconfig6: String? = null
    private val routes = mutableListOf<Pair<String, Int>>()
    private val routes6 = mutableListOf<Pair<String, Int>>()
    private val dns = mutableListOf<String>()
    private var domain: String? = null

    fun lastLog(): String = synchronized(log) { log.joinToString("\n") }

    fun start() {
        val dir = File(ctx.noBackupFilesDir, "ovpn").apply { mkdirs() }
        val sock = File(dir, "mgmt")
        sock.delete()
        val cfg = File(dir, "profile.conf")
        cfg.writeText(OvpnConfig.prepare(server.config, sock.absolutePath, strict = server.source == Vpn.SOURCE_VPNGATE))
        val exe = File(ctx.applicationInfo.nativeLibraryDir, "libovpnexec.so")
        if (!exe.exists()) throw IllegalStateException("Componente OpenVPN mancante per questo processore")
        val p = ProcessBuilder(exe.absolutePath, "--config", cfg.absolutePath)
            .directory(dir).redirectErrorStream(true).start()
        process = p
        Thread({
            p.inputStream.bufferedReader().forEachLine { l ->
                synchronized(log) { log.addLast(l); while (log.size > 40) log.removeFirst() }
                android.util.Log.i("VARCO-OVPN", l)
            }
            val code = runCatching { p.waitFor() }.getOrDefault(-1)
            if (!stopping) onState("EXITED", "codice $code")
        }, "ovpn-out").start()

        // il processo crea il socket di gestione: mi collego appena esiste
        var s: LocalSocket? = null
        for (i in 0 until 50) {
            if (sock.exists()) {
                s = runCatching { LocalSocket().apply { connect(LocalSocketAddress(sock.absolutePath, LocalSocketAddress.Namespace.FILESYSTEM)) } }.getOrNull()
                if (s != null) break
            }
            if (!p.isAlive) break
            Thread.sleep(100)
        }
        if (s == null) {
            stop()
            throw IllegalStateException("OpenVPN non è partito: ${lastLog().lines().lastOrNull { it.isNotBlank() } ?: ""}")
        }
        socket = s
        out = s.outputStream
        Thread({ readLoop(s) }, "ovpn-mgmt").start()
    }

    private fun send(cmd: String) {
        synchronized(this) { runCatching { out?.write((cmd + "\n").toByteArray()); out?.flush() } }
    }

    private fun quote(v: String) = "\"" + v.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    private fun readLoop(s: LocalSocket) {
        val input = s.inputStream
        val buf = StringBuilder()
        val chunk = ByteArray(4096)
        while (!stopping) {
            val n = runCatching { input.read(chunk) }.getOrDefault(-1)
            if (n <= 0) break
            // i descrittori arrivano insieme al messaggio che li annuncia
            val fds = runCatching { s.ancillaryFileDescriptors }.getOrNull()
            buf.append(String(chunk, 0, n, Charsets.UTF_8))
            while (true) {
                val i = buf.indexOf("\n")
                if (i < 0) break
                val line = buf.substring(0, i).trimEnd('\r')
                buf.delete(0, i + 1)
                handle(line, fds)
            }
        }
    }

    private fun handle(line: String, fds: Array<FileDescriptor>?) {
        android.util.Log.i("VARCO-MGMT", line.take(200))
        when {
            line.startsWith(">INFO:") -> { send("state on"); send("hold release") }
            line.startsWith(">HOLD:") -> send("hold release")
            line.startsWith(">PASSWORD:Verification Failed") -> onState("AUTH_FAILED", line)
            line.startsWith(">PASSWORD:Need 'Auth'") -> {
                send("username \"Auth\" ${quote(server.user)}")
                send("password \"Auth\" ${quote(server.pass)}")
            }
            line.startsWith(">PASSWORD:Need") -> onState("AUTH_FAILED", "Il profilo richiede una password non supportata")
            line.startsWith(">NEED-OK:") -> needOk(line, fds)
            line.startsWith(">STATE:") -> {
                val parts = line.removePrefix(">STATE:").split(',')
                onState(parts.getOrElse(1) { "" }, parts.getOrElse(2) { "" })
            }
            line.startsWith(">FATAL:") -> onState("FATAL", line.removePrefix(">FATAL:"))
        }
    }

    private fun needOk(line: String, fds: Array<FileDescriptor>?) {
        val cmd = Regex("""Need '([A-Z0-9_]+)'""").find(line)?.groupValues?.get(1) ?: return
        val msg = line.substringAfter("MSG:", "").trim()
        when (cmd) {
            "PROTECTFD" -> {
                fds?.forEach { fd ->
                    runCatching { ParcelFileDescriptor.dup(fd).use { service.protect(it.fd) } }
                }
                send("needok 'PROTECTFD' ok")
            }
            "IFCONFIG" -> { ifconfig = msg; send("needok 'IFCONFIG' ok") }
            "IFCONFIG6" -> { ifconfig6 = msg; send("needok 'IFCONFIG6' ok") }
            "ROUTE" -> {
                val p = msg.split(' ')
                if (p.size >= 2) routes.add(p[0] to maskToPrefix(p[1]))
                send("needok 'ROUTE' ok")
            }
            "ROUTE6" -> {
                val p = msg.split(' ')[0].split('/')
                if (p.size == 2) routes6.add(p[0] to (p[1].toIntOrNull() ?: 128))
                send("needok 'ROUTE6' ok")
            }
            "DNSSERVER", "DNS6SERVER" -> { dns.add(msg); send("needok '$cmd' ok") }
            "DNSDOMAIN" -> { domain = msg; send("needok 'DNSDOMAIN' ok") }
            "PERSIST_TUN_ACTION" -> send("needok 'PERSIST_TUN_ACTION' OPEN_BEFORE_CLOSE")
            "OPENTUN" -> openTun()
            else -> send("needok '$cmd' ok")
        }
    }

    private fun openTun() {
        val pfd = runCatching { buildInterface() }.getOrNull()
        if (pfd == null) {
            send("needok 'OPENTUN' cancel")
            onState("FATAL", "Android non ha creato l'interfaccia VPN")
            return
        }
        synchronized(this) {
            runCatching {
                socket?.setFileDescriptorsForSend(arrayOf(pfd.fileDescriptor))
                out?.write("needok 'OPENTUN' ok\n".toByteArray()); out?.flush()
                socket?.setFileDescriptorsForSend(null)
            }
        }
        pfd.close() // OpenVPN ne ha ricevuto una copia
        routes.clear(); routes6.clear(); dns.clear()
    }

    private fun buildInterface(): ParcelFileDescriptor? {
        val b = service.Builder().setSession(server.name)
        // IFCONFIG: "locale remoto_o_maschera mtu topologia"
        val ip = ifconfig?.split(' ') ?: return null
        val topology = ip.getOrNull(3) ?: "subnet"
        val prefix = when (topology) { "subnet" -> maskToPrefix(ip.getOrElse(1) { "255.255.255.0" }); "net30" -> 30; else -> 32 }
        b.addAddress(ip[0], prefix)
        ip.getOrNull(2)?.toIntOrNull()?.let { b.setMtu(it) }
        var has6 = false
        ifconfig6?.split(' ')?.get(0)?.split('/')?.let { if (it.size == 2) { b.addAddress(it[0], it[1].toInt()); has6 = true } }
        for ((net, pfx) in routes) runCatching { b.addRoute(net, pfx) }
        for ((net, pfx) in routes6) runCatching { b.addRoute(net, pfx); has6 = true }
        // Senza IPv6 nella VPN blocco IPv6, così non esce nulla fuori dal tunnel.
        val full = routes.any { it.second <= 1 } || routes.any { it.first == "0.0.0.0" }
        if (!has6 && full) { b.addAddress("fd66:6f76::1", 128); b.addRoute("::", 0) }
        val servers = forcedDns ?: dns.ifEmpty { listOf("1.1.1.1", "9.9.9.9") }
        for (d in servers) runCatching { b.addDnsServer(d) }
        domain?.let { runCatching { b.addSearchDomain(it) } }
        for (pkg in excludedApps) runCatching { b.addDisallowedApplication(pkg) }
        b.setBlocking(false)
        return b.establish()
    }

    private fun maskToPrefix(mask: String): Int =
        mask.split('.').mapNotNull { it.toIntOrNull() }.takeIf { it.size == 4 }
            ?.sumOf { Integer.bitCount(it) } ?: 32

    fun stop() {
        stopping = true
        send("signal SIGTERM")
        val p = process
        if (p != null) {
            val t0 = System.currentTimeMillis()
            while (p.isAlive && System.currentTimeMillis() - t0 < 3000) Thread.sleep(100)
            if (p.isAlive) p.destroyForcibly()
        }
        runCatching { socket?.close() }
        socket = null
        process = null
    }
}

/** Servizio VPN usato dalle connessioni OpenVPN (WireGuard usa quello della sua libreria). */
class OpenVpnService : VpnService() {
    override fun onCreate() {
        super.onCreate()
        instance.set(this)
    }

    override fun onDestroy() {
        instance.compareAndSet(this, null)
        super.onDestroy()
    }

    override fun onRevoke() {
        // un'altra VPN ha preso il controllo, o l'utente l'ha spenta dalle impostazioni
        Vpn.onOpenVpnRevoked()
        super.onRevoke()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_NOT_STICKY

    companion object {
        val instance = AtomicReference<OpenVpnService?>(null)

        /** Avvia il servizio e aspetta che sia pronto (massimo 5 secondi). */
        fun obtain(ctx: Context): OpenVpnService? {
            instance.get()?.let { return it }
            runCatching { ctx.startService(Intent(ctx, OpenVpnService::class.java)) }
            for (i in 0 until 50) {
                instance.get()?.let { return it }
                Thread.sleep(100)
            }
            return null
        }

        fun stop(ctx: Context) {
            runCatching { ctx.stopService(Intent(ctx, OpenVpnService::class.java)) }
        }
    }
}
