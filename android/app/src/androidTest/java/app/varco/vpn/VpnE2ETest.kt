package app.varco.vpn

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Base64
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetAddress

/**
 * Prova reale su emulatore: un server WireGuard gira sulla macchina di CI (10.0.2.2:51820)
 * e il profilo arriva come argomento "wgConf" (base64).
 */
@RunWith(AndroidJUnit4::class)
class VpnE2ETest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val conf by lazy {
        String(Base64.decode(InstrumentationRegistry.getArguments().getString("wgConf")!!, Base64.DEFAULT))
    }

    private fun log(msg: String) = println("VARCO-E2E: $msg")

    private fun vpnActive(): Boolean {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        return cm.allNetworks.any { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true }
    }

    private suspend fun waitFor(what: String, seconds: Int, cond: () -> Boolean) {
        repeat(seconds * 4) { if (cond()) return; delay(250) }
        throw AssertionError("Timeout: $what (stato: ${Vpn.state.value})")
    }

    private fun resolves(host: String): String = runCatching { InetAddress.getByName(host).hostAddress ?: "" }.getOrDefault("NXDOMAIN")

    @Test
    fun flussoCompleto() = runBlocking {
        // L'app aperta in primo piano, come la usa una persona (verifica anche che l'interfaccia parta senza errori).
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        Vpn.init(ctx)
        assertNull("permesso VPN non concesso dal test", Vpn.permissionIntent(ctx))
        Vpn.disconnect()
        Vpn.store.servers = emptyList()
        Vpn.store.selectedId = null
        Vpn.store.adblock = true
        Vpn.store.excludedApps = emptySet()

        // 1) Import del profilo con nome e paese scritti da install.sh
        val s = Server.parse(conf, "fallback")
        assertEquals("CI Milano", s.name)
        assertEquals("IT", s.country)
        assertFalse(s.tor)
        val torMeta = conf.replace(Regex("(?m)^# Varco:.*$"), "# Varco: {\"n\":\"CI · Tor\",\"c\":\"DE\",\"ci\":\"Uscita Tor: DE\",\"tor\":true}")
        val t = Server.parse(torMeta, "x")
        assertTrue("profilo Tor riconosciuto", t.tor)
        assertEquals("~TOR", t.groupKey)
        assertEquals("🧅", t.flag)
        Vpn.addServers(listOf(s))
        assertEquals(1, Vpn.state.value.servers.size)
        log("import ok")

        // 2) Connessione: tunnel attivo e internet raggiungibile attraverso il server
        assertNull(Vpn.connect())
        waitFor("connessione verificata", 45) { Vpn.state.value.status == Status.ON && Vpn.state.value.ip != null }
        waitFor("rete VPN attiva", 15) { vpnActive() }
        log("connesso, ip visto dai siti: ${Vpn.state.value.ip}")

        // 3) Blocco pubblicità via DNS
        val adHosts = listOf("pagead2.googlesyndication.com", "ad.doubleclick.net", "googleads.g.doubleclick.net")
        val results = adHosts.associateWith { resolves(it) }
        log("adblock on: $results  resolver=${resolves("whoami.akamai.net")}")
        assertTrue("i domini pubblicitari devono essere bloccati: $results",
            results.values.count { it == "0.0.0.0" || it == "::" || it == "NXDOMAIN" } >= 2)
        Vpn.setAdblock(false)
        delay(1500)
        waitFor("riconnessione senza adblock", 45) { Vpn.state.value.status == Status.ON && Vpn.state.value.ip != null }
        val normal = resolves("googleadservices.com")
        assertTrue("senza adblock deve risolvere normalmente, ottenuto $normal", normal != "0.0.0.0" && normal != "NXDOMAIN")
        log("adblock off: googleadservices.com -> $normal")
        Vpn.setAdblock(true)
        delay(1500)
        waitFor("riconnessione con adblock", 45) { Vpn.state.value.status == Status.ON && Vpn.state.value.ip != null }

        // 4) App escluse: la configurazione resta valida e la VPN torna su
        Vpn.setExcluded(setOf("com.android.chrome"))
        delay(1500)
        waitFor("riconnessione con app escluse", 45) { Vpn.state.value.status == Status.ON && Vpn.state.value.ip != null }
        Vpn.setExcluded(emptySet())
        delay(1500)
        waitFor("riconnessione senza app escluse", 45) { Vpn.state.value.status == Status.ON && Vpn.state.value.ip != null }
        log("app escluse ok")

        // 5) Pausa di 1 minuto: VPN spenta, poi riparte da sola
        Vpn.pause(1)
        assertEquals(Status.PAUSED, Vpn.state.value.status)
        waitFor("tunnel spento in pausa", 10) { !vpnActive() }
        log("in pausa")
        waitFor("ripresa automatica dopo la pausa", 120) { Vpn.state.value.status == Status.ON && Vpn.state.value.ip != null }
        waitFor("rete VPN attiva dopo la pausa", 15) { vpnActive() }
        assertEquals(0L, Vpn.store.pausedUntil)
        log("ripresa automatica ok")

        // 6) Disconnessione
        Vpn.disconnect()
        assertEquals(Status.OFF, Vpn.state.value.status)
        waitFor("tunnel spento", 10) { !vpnActive() }
        assertFalse(Vpn.store.wantConnected)
        log("disconnessione ok")

        // 7) Server irraggiungibile: errore chiaro, nessun falso "protetto"
        val dead = Server.parse(conf.replace(Regex("(?m)^Endpoint\\s*=.*$"), "Endpoint = 10.0.2.2:51999"), "morto")
        Vpn.addServers(listOf(dead))
        Vpn.select(Vpn.store.servers.first { it.config.contains("51999") }.id)
        assertNull(Vpn.connect())
        waitFor("errore server irraggiungibile", 100) { Vpn.state.value.status == Status.ERROR }
        assertNotNull(Vpn.state.value.error)
        log("server morto -> errore: ${Vpn.state.value.error}")
        Vpn.disconnect()
        Vpn.store.servers = emptyList()

        // 8) OpenVPN con nome utente e password (VPN di lavoro/università)
        val ovpnText = String(Base64.decode(InstrumentationRegistry.getArguments().getString("ovpnConf")!!, Base64.DEFAULT))
        val o = Server.parse(ovpnText, "Lavoro")
        assertTrue("riconosciuto come OpenVPN", o.isOpenVpn)
        assertTrue("chiede le credenziali", o.needsAuth)
        Vpn.addServers(listOf(o))
        val oid = Vpn.store.servers.first { it.isOpenVpn }.id
        Vpn.select(oid)
        Vpn.renameServer(oid, "Lavoro", "IT", "prova", "sbagliata")
        val bad = Vpn.connect()
        assertNotNull("password errata rifiutata", bad)
        assertTrue("messaggio credenziali: $bad", bad!!.contains("non accettati"))
        log("OpenVPN password errata -> $bad")
        Vpn.renameServer(oid, "Lavoro", "IT", "prova", "s3gr3ta pass")
        assertNull(Vpn.connect())
        waitFor("OpenVPN connesso e verificato", 60) { Vpn.state.value.status == Status.ON && Vpn.state.value.ip != null }
        waitFor("rete VPN attiva (OpenVPN)", 15) { vpnActive() }
        log("OpenVPN connesso: ${Vpn.state.value.ip}")
        Vpn.pause(1)
        waitFor("OpenVPN spento in pausa", 15) { !vpnActive() }
        waitFor("OpenVPN ripreso dopo la pausa", 120) { Vpn.state.value.status == Status.ON && Vpn.state.value.ip != null }
        log("OpenVPN: pausa e ripresa ok")
        Vpn.disconnect()
        waitFor("OpenVPN spento", 15) { !vpnActive() }
        log("OpenVPN disconnesso")

        // 9) Server gratuiti VPN Gate: elenco reale e prova di collegamento (dipende da server esterni: solo informativo)
        val gate = runCatching { VpnGate.list(ctx, force = true) }
        log("VPN Gate: ${gate.getOrNull()?.size ?: 0} server, ${gate.getOrNull()?.map { it.country }?.distinct()?.size ?: 0} paesi ${gate.exceptionOrNull()?.message ?: ""}")
        gate.getOrNull()?.take(4)?.forEach { g ->
            Vpn.useGate(g)  // senza alternative: provo esattamente questo server
            delay(1000)
            waitFor("tentativo VPN Gate", 70) { Vpn.state.value.status != Status.CONNECTING }
            runCatching { waitFor("verifica VPN Gate", 40) { Vpn.state.value.ip != null || Vpn.state.value.status != Status.ON } }
            log("VPN Gate ${g.country} ${g.host}: ${Vpn.state.value.status} ip=${Vpn.state.value.ip} err=${Vpn.state.value.error}")
            Vpn.disconnect()
        }
        Vpn.store.servers = emptyList()
        scenario.close()
    }
}
