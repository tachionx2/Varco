package app.varco.vpn

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

data class IpInfo(val ip: String, val country: String, val city: String)

object Net {
    private fun get(url: String, timeoutMs: Int = 8000): JSONObject {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = timeoutMs
        c.readTimeout = timeoutMs
        c.useCaches = false
        c.setRequestProperty("Accept", "application/json")
        try {
            if (c.responseCode !in 200..299) throw java.io.IOException("HTTP ${c.responseCode}")
            return JSONObject(c.inputStream.bufferedReader().use { it.readText() })
        } finally {
            c.disconnect()
        }
    }

    /** Indirizzo con cui i siti ti vedono in questo momento. null se non c'è connessione. */
    suspend fun myIp(): IpInfo? = withContext(Dispatchers.IO) {
        runCatching {
            val o = get("https://ipinfo.io/json")
            IpInfo(o.getString("ip"), o.optString("country"), o.optString("city"))
        }.recoverCatching {
            val o = get("https://api.country.is/")
            IpInfo(o.getString("ip"), o.optString("country"), "")
        }.getOrNull()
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
