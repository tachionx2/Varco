package app.varco.vpn

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

data class IpInfo(val ip: String, val country: String, val city: String)

object Net {
    private fun get(url: String, timeoutMs: Int = 5000, proxy: java.net.Proxy? = null): JSONObject = JSONObject(getText(url, timeoutMs, proxy))

    private fun getText(url: String, timeoutMs: Int = 5000, proxy: java.net.Proxy? = null): String {
        val c = (if (proxy != null) URL(url).openConnection(proxy) else URL(url).openConnection()) as HttpURLConnection
        c.connectTimeout = timeoutMs
        c.readTimeout = timeoutMs
        c.useCaches = false
        c.setRequestProperty("Accept", "application/json")
        // Sempre una connessione nuova: una connessione tenuta aperta mostrerebbe ancora l'uscita di prima
        // (per esempio dopo aver cambiato il paese di uscita di Tor).
        c.setRequestProperty("Connection", "close")
        try {
            if (c.responseCode !in 200..299) throw java.io.IOException("HTTP ${c.responseCode}")
            return c.inputStream.bufferedReader().use { it.readText() }
        } finally {
            c.disconnect()
        }
    }

    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * Indirizzo con cui i siti ti vedono. null se non c'è connessione entro [timeoutMs]:
     * la rete bloccata (server spento) non deve lasciare l'utente in attesa per minuti.
     */
    suspend fun myIp(timeoutMs: Long = 12_000, proxy: java.net.Proxy? = null): IpInfo? {
        val job = io.async { lookupIp(proxy) }
        return withTimeoutOrNull(timeoutMs) { job.await() } ?: run { job.cancel(); null }
    }

    private suspend fun lookupIp(proxy: java.net.Proxy? = null): IpInfo? = withContext(Dispatchers.IO) {
        val t = if (proxy != null) 12_000 else 5000
        val ipinfo = {
            val o = get("https://ipinfo.io/json", t, proxy)
            IpInfo(o.getString("ip"), o.optString("country"), o.optString("city"))
        }
        val countryIs = {
            val o = get("https://api.country.is/", t, proxy)
            IpInfo(o.getString("ip"), o.optString("country"), "")
        }
        // Cloudflare: molto affidabile, risponde "ip=..." e "loc=XX" in testo semplice
        // (per le uscite Tor scrive "T1" invece del paese)
        val cloudflare = {
            val tr = getText("https://www.cloudflare.com/cdn-cgi/trace", t, proxy)
            val kv = tr.lines().mapNotNull { l -> l.split('=', limit = 2).takeIf { it.size == 2 }?.let { it[0] to it[1] } }.toMap()
            IpInfo(kv.getValue("ip"), kv["loc"].orEmpty(), "")
        }
        // Attraverso Tor ipinfo spesso rifiuta: prima il servizio che indica comunque il paese vero
        val order = if (proxy != null) listOf(countryIs, ipinfo, cloudflare) else listOf(ipinfo, cloudflare, countryIs)
        var fallback: IpInfo? = null
        for (f in order) {
            val r = runCatching { f() }.getOrNull() ?: continue
            if (r.country.matches(Regex("[A-Za-z]{2}")) && !r.country.equals("T1", true)) return@withContext r.copy(country = r.country.uppercase())
            if (fallback == null) fallback = r.copy(country = "")
        }
        fallback
    }

    /** Pannello del proprio server (solo dentro il tunnel): GET o POST, risposta JSON. */
    suspend fun panel(gateway: String, path: String, post: Boolean = false, timeoutMs: Int = 60_000): JSONObject =
        withContext(Dispatchers.IO) {
            val c = URL("http://$gateway:8077$path").openConnection() as HttpURLConnection
            c.connectTimeout = 8000
            c.readTimeout = timeoutMs
            c.useCaches = false
            if (post) { c.requestMethod = "POST"; c.doOutput = true; c.outputStream.close() }
            try {
                val body = (if (c.responseCode in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() } ?: "{}"
                val o = JSONObject(body)
                if (c.responseCode !in 200..299) throw java.io.IOException(o.optString("error", "HTTP ${c.responseCode}"))
                o
            } finally {
                c.disconnect()
            }
        }

    /** Paese e città di un server (per i profili che non li indicano). */
    suspend fun locate(host: String): Pair<String, String>? = withContext(Dispatchers.IO) {
        runCatching {
            val ip = java.net.InetAddress.getByName(host).hostAddress ?: host
            val o = get("https://ipinfo.io/$ip/json")
            o.optString("country").uppercase() to o.optString("city")
        }.getOrNull()?.takeIf { it.first.matches(Regex("[A-Z]{2}")) }
    }
}
