package app.varco.vpn

import android.content.Context
import com.wireguard.config.Config
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.util.Locale
import java.util.UUID

/** Un server: un profilo WireGuard completo più nome e paese da mostrare. */
data class Server(
    val id: String,
    val name: String,
    val country: String, // codice ISO a 2 lettere, "" se sconosciuto
    val city: String,
    val config: String,  // testo del profilo WireGuard
    val tor: Boolean = false, // profilo "Tor sopra la VPN" creato da install.sh
    val kind: String = KIND_WG, // "wg" (WireGuard) o "ovpn" (OpenVPN)
    val user: String = "",      // solo OpenVPN, facoltativi
    val pass: String = "",
    val source: String = "",    // "vpngate" per i server gratuiti, "cloud" per i server a ore
    val cloudId: String = "",   // id del server a ore presso Vultr
) {
    val isOpenVpn: Boolean get() = kind == KIND_OVPN
    val isTorLocal: Boolean get() = kind == KIND_TORLOCAL

    /** Indirizzo del pannello del server dentro il tunnel (es. 10.67.67.2 -> 10.67.67.1). */
    val panelGateway: String?
        get() = Regex("""(?im)^\s*Address\s*=\s*(\d+\.\d+\.\d+)\.\d+""").find(config)?.groupValues?.get(1)?.let { "$it.1" }
    val needsAuth: Boolean get() = isOpenVpn && OvpnConfig.needsAuth(config)

    val endpointHost: String?
        get() = if (isOpenVpn) OvpnConfig.remoteHost(config)
        else Regex("""(?im)^\s*Endpoint\s*=\s*\[?([^\]\s]+?)\]?:\d+\s*$""").find(config)?.groupValues?.get(1)

    fun toJson() = JSONObject().put("id", id).put("name", name).put("country", country).put("city", city).put("config", config)
        .put("tor", tor).put("kind", kind).put("user", user).put("pass", pass).put("source", source).put("cloudId", cloudId)

    /** Gruppo nell'elenco: i profili Tor stanno insieme, gli altri per paese. */
    val groupKey: String get() = if (tor) "~TOR" else country
    val flag: String get() = if (tor) "🧅" else flagOf(country)

    companion object {
        fun fromJson(o: JSONObject) = Server(
            o.getString("id"), o.optString("name"), o.optString("country"), o.optString("city"), o.getString("config"),
            o.optBoolean("tor", false), o.optString("kind", KIND_WG).ifBlank { KIND_WG },
            o.optString("user"), o.optString("pass"), o.optString("source"), o.optString("cloudId"),
        )

        const val KIND_WG = "wg"
        const val KIND_OVPN = "ovpn"
        const val KIND_TORLOCAL = "torlocal"
        const val TORLOCAL_ID = "tor-local"

        /** "Tor da solo": nessun server, Tor gira dentro Varco. country = paese di uscita ("" automatico). */
        fun torLocal(exitCc: String = "") = Server(
            TORLOCAL_ID, "Tor · anonimato gratuito", exitCc,
            if (exitCc.isBlank()) "Uscita Tor: automatica" else "Uscita Tor: ${countryName(exitCc)}", "",
            tor = true, kind = KIND_TORLOCAL, source = KIND_TORLOCAL,
        )

        /**
         * Legge un profilo WireGuard (da QR, file o testo incollato).
         * Riconosce la riga "# Varco: {...}" scritta da install.sh con nome, paese e città.
         * Lancia IllegalArgumentException con un messaggio comprensibile se il testo non va bene.
         */
        fun parse(text: String, fallbackName: String): Server {
            val clean = text.replace("\r\n", "\n").trim()
            if (OvpnConfig.isOpenVpn(clean)) {
                if (clean.length > 64_000) throw IllegalArgumentException("Profilo OpenVPN troppo grande")
                return Server(UUID.randomUUID().toString(), fallbackName.take(60), "", "", clean, kind = KIND_OVPN)
            }
            if (!clean.contains("[Interface]", ignoreCase = true) || !clean.contains("[Peer]", ignoreCase = true)) {
                throw IllegalArgumentException("Non è un profilo valido: serve un profilo WireGuard (.conf) o OpenVPN (.ovpn).")
            }
            try {
                Config.parse(ByteArrayInputStream(clean.toByteArray()))
            } catch (e: Exception) {
                throw IllegalArgumentException("Profilo WireGuard non valido: ${e.message ?: "errore di lettura"}")
            }
            var name = fallbackName
            var country = ""
            var city = ""
            var tor = false
            Regex("""(?m)^#\s*Varco:\s*(\{.*\})\s*$""").find(clean)?.let { m ->
                runCatching {
                    val o = JSONObject(m.groupValues[1])
                    name = o.optString("n").ifBlank { name }
                    country = o.optString("c").uppercase(Locale.ROOT).takeIf { it.matches(Regex("[A-Z]{2}")) } ?: ""
                    city = o.optString("ci")
                    tor = o.optBoolean("tor", false)
                }
            }
            return Server(UUID.randomUUID().toString(), name.take(60), country, city.take(60), clean, tor, KIND_WG)
        }
    }
}

fun flagOf(cc: String): String {
    if (!cc.matches(Regex("[A-Z]{2}"))) return "🌐"
    return String(Character.toChars(0x1F1E6 + cc[0].code - 'A'.code)) + String(Character.toChars(0x1F1E6 + cc[1].code - 'A'.code))
}

fun groupName(key: String): String = if (key == "~TOR") "Tor (anonimato)" else countryName(key)

fun countryName(cc: String): String =
    if (cc.matches(Regex("[A-Z]{2}"))) Locale("", cc).getDisplayCountry(Locale.ITALIAN).ifBlank { cc } else "Altro"

/** Impostazioni salvate sul telefono (solo in locale). */
class Store(ctx: Context) {
    private val p = ctx.getSharedPreferences("varco", Context.MODE_PRIVATE)

    var servers: List<Server>
        get() = runCatching {
            val a = JSONArray(p.getString("servers", "[]"))
            (0 until a.length()).map { Server.fromJson(a.getJSONObject(it)) }
        }.getOrDefault(emptyList())
        set(v) = p.edit().putString("servers", JSONArray().apply { v.forEach { put(it.toJson()) } }.toString()).apply()

    var selectedId: String?
        get() = p.getString("selected", null)
        set(v) = p.edit().putString("selected", v).apply()

    /** L'utente vuole essere connesso (serve per ripartire dopo pausa o riavvio). */
    var wantConnected: Boolean
        get() = p.getBoolean("want", false)
        set(v) = p.edit().putBoolean("want", v).apply()

    var adblock: Boolean
        get() = p.getBoolean("adblock", true)
        set(v) = p.edit().putBoolean("adblock", v).apply()

    var excludedApps: Set<String>
        get() = p.getStringSet("excluded", emptySet())!!.toSet()
        set(v) = p.edit().putStringSet("excluded", v.toSet()).apply()

    var pausedUntil: Long
        get() = p.getLong("paused", 0L)
        set(v) = p.edit().putLong("paused", v).apply()

    /** Chiave API di Vultr per i server a ore (solo su questo telefono). */
    var vultrKey: String?
        get() = p.getString("vultr", null)?.takeIf { it.isNotBlank() }
        set(v) = p.edit().putString("vultr", v).apply()

    /** Server a ore appena chiesto a Vultr e non ancora in elenco: se l'app si chiude a metà, al prossimo avvio lo cancella. */
    var pendingCloud: String?
        get() = p.getString("pendingCloud", null)?.takeIf { it.isNotBlank() }
        set(v) = p.edit().putString("pendingCloud", v).apply()

    fun selected(): Server? = servers.let { list -> list.find { it.id == selectedId } ?: list.firstOrNull() }
}
