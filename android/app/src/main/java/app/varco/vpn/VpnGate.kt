package app.varco.vpn

import android.content.Context
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Server gratuiti della rete VPN Gate (Università di Tsukuba, server di volontari).
 * Elenco pubblico: https://www.vpngate.net/api/iphone/  (CSV con profili OpenVPN in base64).
 */
data class GateServer(
    val host: String,
    val ip: String,
    val score: Long,
    val pingMs: Int,
    val speedMbps: Double,
    val country: String,
    val sessions: Int,
    val config: String,
    /** il profilo usa TCP (si può provare se risponde prima di collegarsi) */
    val tcp: Boolean = false,
    val port: Int = 1194,
) {
    fun toServer() = Server(
        id = "vg-$ip",
        name = "${countryName(country)} · ${host.removeSuffix(".opengw.net")}",
        country = country,
        city = "Gratuito (VPN Gate)",
        config = config,
        kind = Server.KIND_OVPN,
        // i server VPN Gate accettano qualunque utente: "vpn"/"vpn" è quello indicato dal progetto
        user = "vpn", pass = "vpn",
        source = Vpn.SOURCE_VPNGATE,
    )
}

object VpnGate {
    private const val URL_LIST = "https://www.vpngate.net/api/iphone/"
    private const val MAX_AGE = 30 * 60_000L

    private const val POOL_MS = 6 * 3600_000L

    private fun cache(ctx: Context) = File(ctx.cacheDir, "vpngate-pool.csv")

    /**
     * Elenco aggiornato. Il sito ne dà circa cento alla volta, ogni volta diversi: Varco li accumula
     * (quelli visti nelle ultime ore restano), così ci sono più paesi e più server per paese.
     */
    suspend fun list(ctx: Context, force: Boolean = false): List<GateServer> = withContext(Dispatchers.IO) {
        val f = cache(ctx)
        val old = if (f.exists()) runCatching { f.readText() }.getOrDefault("") else ""
        val fresh = f.exists() && System.currentTimeMillis() - f.lastModified() < MAX_AGE
        if (!force && fresh) parsePool(old).takeIf { it.isNotEmpty() }?.let { return@withContext it }
        runCatching { download() }.fold(
            onSuccess = { t -> val m = mergePool(old, t, System.currentTimeMillis()); runCatching { f.writeText(m) }; parsePool(m) },
            onFailure = { e -> parsePool(old).ifEmpty { throw IllegalStateException("Elenco VPN Gate non raggiungibile: ${e.message}") } },
        )
    }

    /** Riserva: righe "millisecondi<TAB>riga del sito", una per indirizzo; le nuove sostituiscono le vecchie. */
    fun mergePool(old: String, freshCsv: String, now: Long): String {
        val seen = HashSet<String>()
        val out = StringBuilder()
        fun ipOf(line: String) = line.split(',').getOrNull(1)?.trim()
        for (l in freshCsv.lineSequence()) {
            if (l.isBlank() || l.startsWith("*") || l.startsWith("#")) continue
            val ip = ipOf(l) ?: continue
            if (seen.add(ip)) out.append(now).append('\t').append(l).append('\n')
        }
        for (l in old.lineSequence()) {
            val i = l.indexOf('\t')
            if (i <= 0) continue
            val ts = l.substring(0, i).toLongOrNull() ?: continue
            if (now - ts > POOL_MS) continue
            val ip = ipOf(l.substring(i + 1)) ?: continue
            if (seen.add(ip)) out.append(l).append('\n')
        }
        return out.toString()
    }

    private fun parsePool(pool: String) = parse(pool.lineSequence().mapNotNull { l -> l.indexOf('\t').takeIf { it > 0 }?.let { l.substring(it + 1) } }.joinToString("\n"))

    /**
     * Toglie i server che di sicuro non rispondono (prova veloce in parallelo, solo per i profili TCP;
     * quelli UDP non si possono provare così e restano). L'ordine resta quello dato.
     */
    suspend fun alive(list: List<GateServer>): List<GateServer> = withContext(Dispatchers.IO) {
        list.map { g ->
            async {
                !g.tcp || runCatching { java.net.Socket().use { it.connect(java.net.InetSocketAddress(g.ip, g.port), 2500) }; true }.getOrDefault(false)
            }
        }.awaitAll().let { ok -> list.filterIndexed { i, _ -> ok[i] } }
    }

    private fun download(): String {
        val c = URL(URL_LIST).openConnection() as HttpURLConnection
        c.connectTimeout = 10_000
        c.readTimeout = 30_000
        c.setRequestProperty("User-Agent", "Varco")
        try {
            if (c.responseCode != 200) throw java.io.IOException("HTTP ${c.responseCode}")
            val t = c.inputStream.bufferedReader().use { it.readText() }
            if (!t.contains("*vpn_servers")) throw java.io.IOException("risposta inattesa")
            return t
        } finally {
            c.disconnect()
        }
    }

    fun parse(text: String): List<GateServer> {
        val out = mutableListOf<GateServer>()
        for (line in text.lineSequence()) {
            if (line.isBlank() || line.startsWith("*") || line.startsWith("#")) continue
            val p = line.split(',')
            if (p.size < 15) continue
            val cfg = runCatching { String(Base64.decode(p[14].trim(), Base64.DEFAULT)) }.getOrNull() ?: continue
            if (!OvpnConfig.isOpenVpn(cfg)) continue
            val cc = p[6].trim().uppercase()
            if (!cc.matches(Regex("[A-Z]{2}"))) continue
            out += GateServer(
                host = p[0].trim(), ip = p[1].trim(), score = p[2].trim().toLongOrNull() ?: 0,
                pingMs = p[3].trim().toIntOrNull() ?: 0, speedMbps = (p[4].trim().toDoubleOrNull() ?: 0.0) / 1_000_000,
                country = cc, sessions = p[7].trim().toIntOrNull() ?: 0, config = cfg,
                tcp = OvpnConfig.remoteEndpoint(cfg).first, port = OvpnConfig.remoteEndpoint(cfg).second,
            )
        }
        return out.sortedByDescending { it.score }
    }
}
