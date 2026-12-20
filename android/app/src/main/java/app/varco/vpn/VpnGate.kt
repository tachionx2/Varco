package app.varco.vpn

import android.content.Context
import android.util.Base64
import kotlinx.coroutines.Dispatchers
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

    private fun cache(ctx: Context) = File(ctx.cacheDir, "vpngate.csv")

    /** Elenco (dalla cache se recente). Lancia un'eccezione con messaggio chiaro se non disponibile. */
    suspend fun list(ctx: Context, force: Boolean = false): List<GateServer> = withContext(Dispatchers.IO) {
        val f = cache(ctx)
        val fresh = f.exists() && System.currentTimeMillis() - f.lastModified() < MAX_AGE
        val text = if (!force && fresh) f.readText() else runCatching { download() }.onSuccess { f.writeText(it) }
            .getOrElse { e -> if (f.exists()) f.readText() else throw IllegalStateException("Elenco VPN Gate non raggiungibile: ${e.message}") }
        parse(text)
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
            )
        }
        return out.sortedByDescending { it.score }
    }
}
