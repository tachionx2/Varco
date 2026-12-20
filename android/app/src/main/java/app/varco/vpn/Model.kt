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
) {
    val endpointHost: String?
        get() = Regex("""(?im)^\s*Endpoint\s*=\s*\[?([^\]\s]+?)\]?:\d+\s*$""").find(config)?.groupValues?.get(1)

    fun toJson() = JSONObject().put("id", id).put("name", name).put("country", country).put("city", city).put("config", config).put("tor", tor)

    /** Gruppo nell'elenco: i profili Tor stanno insieme, gli altri per paese. */
    val groupKey: String get() = if (tor) "~TOR" else country
    val flag: String get() = if (tor) "🧅" else flagOf(country)

    companion object {
        fun fromJson(o: JSONObject) = Server(
            o.getString("id"), o.optString("name"), o.optString("country"), o.optString("city"), o.getString("config"),
            o.optBoolean("tor", false),
        )

        /**
         * Legge un profilo WireGuard (da QR, file o testo incollato).
         * Riconosce la riga "# Varco: {...}" scritta da install.sh con nome, paese e città.
         * Lancia IllegalArgumentException con un messaggio comprensibile se il testo non va bene.
         */
        fun parse(text: String, fallbackName: String): Server {
            val clean = text.replace("\r\n", "\n").trim()
            if (!clean.contains("[Interface]", ignoreCase = true) || !clean.contains("[Peer]", ignoreCase = true)) {
                throw IllegalArgumentException("Non è un profilo WireGuard valido (mancano [Interface] o [Peer]).")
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
            return Server(UUID.randomUUID().toString(), name.take(60), country, city.take(60), clean, tor)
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

    fun selected(): Server? = servers.let { list -> list.find { it.id == selectedId } ?: list.firstOrNull() }
}
