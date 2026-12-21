package app.varco.vpn

import android.util.Base64
import com.wireguard.crypto.KeyPair
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** Una città dove si può creare un server a ore. */
data class CloudRegion(val id: String, val city: String, val country: String, val plan: String, val monthlyUsd: Double) {
    /** Vultr fattura a ore fino a 672 ore al mese. */
    val hourlyUsd: Double get() = monthlyUsd / 672.0
}

/**
 * "Server a ore" con Vultr: crea un server tuo nel paese scelto, lo configura da solo (WireGuard)
 * e lo cancella quando ti scolleghi. Si paga solo il tempo di uso, direttamente a Vultr.
 */
class VultrClient(private val apiKey: String, private val base: String = "https://api.vultr.com") {

    private fun call(method: String, path: String, body: JSONObject? = null): JSONObject {
        val c = URL(base + path).openConnection() as HttpURLConnection
        c.requestMethod = method
        c.connectTimeout = 15_000
        c.readTimeout = 30_000
        c.setRequestProperty("Authorization", "Bearer $apiKey")
        c.setRequestProperty("Content-Type", "application/json")
        if (body != null) {
            c.doOutput = true
            c.outputStream.use { it.write(body.toString().toByteArray()) }
        }
        try {
            val code = c.responseCode
            val text = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
            if (code == 401 || code == 403) throw IllegalStateException(
                "Vultr ha rifiutato la chiave API. Controlla la chiave e in Vultr (Account → API) consenti l'accesso da tutti gli indirizzi IPv4.")
            if (code !in 200..299) {
                val msg = runCatching { JSONObject(text).optString("error") }.getOrNull().orEmpty()
                throw IllegalStateException("Vultr: ${msg.ifBlank { "errore $code" }}")
            }
            return if (text.isBlank()) JSONObject() else JSONObject(text)
        } finally {
            c.disconnect()
        }
    }

    /** Città disponibili, ciascuna con il piano più economico che ha un indirizzo IPv4. */
    suspend fun regions(): List<CloudRegion> = withContext(Dispatchers.IO) {
        val regions = call("GET", "/v2/regions?per_page=500").getJSONArray("regions")
        val plans = call("GET", "/v2/plans?type=vc2&per_page=500").getJSONArray("plans")
        val cheapest = HashMap<String, Pair<String, Double>>()
        for (i in 0 until plans.length()) {
            val p = plans.getJSONObject(i)
            val id = p.getString("id")
            if (id.endsWith("-v6")) continue // solo IPv6: molti siti non funzionerebbero
            val cost = p.optDouble("monthly_cost", Double.MAX_VALUE)
            val locs = p.optJSONArray("locations") ?: JSONArray()
            for (j in 0 until locs.length()) {
                val r = locs.getString(j)
                if ((cheapest[r]?.second ?: Double.MAX_VALUE) > cost) cheapest[r] = id to cost
            }
        }
        (0 until regions.length()).mapNotNull { i ->
            val r = regions.getJSONObject(i)
            val id = r.getString("id")
            val plan = cheapest[id] ?: return@mapNotNull null
            CloudRegion(id, r.optString("city"), r.optString("country").uppercase(), plan.first, plan.second)
        }.sortedWith(compareBy({ countryName(it.country) }, { it.city }))
    }

    private fun ubuntuOsId(): Int {
        val os = call("GET", "/v2/os?per_page=500").getJSONArray("os")
        var best: Pair<Int, String>? = null
        for (i in 0 until os.length()) {
            val o = os.getJSONObject(i)
            val name = o.optString("name")
            if (name.startsWith("Ubuntu") && name.contains("LTS") && name.contains("x64")) {
                if (best == null || name > best.second) best = o.getInt("id") to name
            }
        }
        return best?.first ?: throw IllegalStateException("Vultr: immagine Ubuntu non trovata")
    }

    /** Crea il server e restituisce (id, profilo WireGuard da completare con l'indirizzo). */
    suspend fun create(region: CloudRegion, dns: String): CloudStart = withContext(Dispatchers.IO) {
        val server = KeyPair()
        val client = KeyPair()
        val script = bootScript(server.privateKey.toBase64(), client.publicKey.toBase64())
        val body = JSONObject()
            .put("region", region.id).put("plan", region.plan).put("os_id", ubuntuOsId())
            .put("label", "varco-${region.country.lowercase()}-${region.id}")
            .put("hostname", "varco").put("tags", JSONArray().put("varco"))
            .put("backups", "disabled").put("enable_ipv6", false)
            .put("user_data", Base64.encodeToString(script.toByteArray(), Base64.NO_WRAP))
        val inst = call("POST", "/v2/instances", body).getJSONObject("instance")
        CloudStart(inst.getString("id"), server.publicKey.toBase64(), client.privateKey.toBase64(), dns)
    }

    /** Stato del server: indirizzo IPv4 quando è acceso, altrimenti null. */
    suspend fun ip(id: String): String? = withContext(Dispatchers.IO) {
        val i = call("GET", "/v2/instances/$id").getJSONObject("instance")
        val ip = i.optString("main_ip")
        if (i.optString("status") == "active" && ip.isNotBlank() && ip != "0.0.0.0") ip else null
    }

    /** true quando il server ha finito di configurarsi (porta di "pronto" aperta). */
    suspend fun ready(ip: String): Boolean = withContext(Dispatchers.IO) {
        runCatching { java.net.Socket().use { it.connect(java.net.InetSocketAddress(ip, 7999), 3000) }; true }.getOrDefault(false)
    }

    suspend fun delete(id: String) = withContext(Dispatchers.IO) { call("DELETE", "/v2/instances/$id") }

    /** Server Varco ancora accesi nell'account (per non lasciarne nessuno a pagamento per sbaglio). */
    suspend fun running(): List<Pair<String, String>> = withContext(Dispatchers.IO) {
        val a = call("GET", "/v2/instances?tag=varco&per_page=500").getJSONArray("instances")
        (0 until a.length()).map { a.getJSONObject(it).let { o -> o.getString("id") to o.optString("label") } }
    }

    companion object {
        /** Configurazione automatica del server al primo avvio (cloud-init). */
        fun bootScript(serverPriv: String, clientPub: String) = """#!/bin/bash
# Varco: server WireGuard a ore (creato dall'app, cancellato quando ti scolleghi)
export DEBIAN_FRONTEND=noninteractive
systemctl stop unattended-upgrades apt-daily.timer apt-daily-upgrade.timer 2>/dev/null || true
for i in ${'$'}(seq 1 60); do apt-get update -qq && apt-get install -y -qq iproute2 wireguard-tools iptables python3-minimal >/dev/null && break; sleep 3; done
IF=${'$'}(ip -4 route show default | awk '{print ${'$'}5; exit}')
umask 077; mkdir -p /etc/wireguard
cat > /etc/wireguard/wg0.conf <<EOF
[Interface]
Address = 10.66.66.1/24
ListenPort = 51820
PrivateKey = $serverPriv
PostUp = iptables -t nat -A POSTROUTING -s 10.66.66.0/24 -o ${'$'}IF -j MASQUERADE; iptables -I FORWARD -i wg0 -j ACCEPT; iptables -I FORWARD -o wg0 -j ACCEPT; iptables -I INPUT -p udp --dport 51820 -j ACCEPT
PostDown = iptables -t nat -D POSTROUTING -s 10.66.66.0/24 -o ${'$'}IF -j MASQUERADE; iptables -D FORWARD -i wg0 -j ACCEPT; iptables -D FORWARD -o wg0 -j ACCEPT; iptables -D INPUT -p udp --dport 51820 -j ACCEPT

[Peer]
PublicKey = $clientPub
AllowedIPs = 10.66.66.2/32
EOF
sysctl -q -w net.ipv4.ip_forward=1
if command -v ufw >/dev/null && ufw status | grep -q active; then ufw allow 51820/udp; ufw route allow in on wg0 out on ${'$'}IF; fi
systemctl enable --now wg-quick@wg0 2>/dev/null || wg-quick up wg0
# segnale "pronto" per l'app: una porta TCP che accetta e chiude subito (nessun dato)
iptables -I INPUT -p tcp --dport 7999 -j ACCEPT
if command -v ufw >/dev/null && ufw status | grep -q active; then ufw allow 7999/tcp; fi
nohup python3 -c "import socket;s=socket.socket();s.setsockopt(socket.SOL_SOCKET,socket.SO_REUSEADDR,1);s.bind(('0.0.0.0',7999));s.listen(8)
while True: s.accept()[0].close()" >/dev/null 2>&1 &
"""
    }
}

data class CloudStart(val id: String, val serverPub: String, val clientPriv: String, val dns: String) {
    fun profile(ip: String, region: CloudRegion): String {
        val meta = JSONObject().put("n", "${region.city} (a ore)").put("c", region.country).put("ci", region.city)
        return """# Varco: $meta
[Interface]
PrivateKey = $clientPriv
Address = 10.66.66.2/32
DNS = $dns

[Peer]
PublicKey = $serverPub
Endpoint = $ip:51820
AllowedIPs = 0.0.0.0/0, ::/0
PersistentKeepalive = 25
"""
    }
}
