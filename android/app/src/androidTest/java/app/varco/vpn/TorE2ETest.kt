package app.varco.vpn

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.net.HttpURLConnection
import java.net.URL

/** "Tor da solo": Tor dentro Varco, nessun server. Prova reale sulla rete Tor. */
@RunWith(AndroidJUnit4::class)
class TorE2ETest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private fun log(m: String) = println("VARCO-E2E: $m")
    private fun vpnActive(): Boolean {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        return cm.allNetworks.any { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true }
    }
    private suspend fun waitFor(what: String, seconds: Int, cond: () -> Boolean) {
        repeat(seconds * 4) { if (cond()) return; delay(250) }
        throw AssertionError("Timeout: $what (stato: ${Vpn.state.value})")
    }

    /** Domanda al servizio ufficiale di Tor se la richiesta arriva dalla rete Tor. */
    private fun isTor(): Boolean {
        val c = URL("https://check.torproject.org/api/ip").openConnection(TorLocal.proxy) as HttpURLConnection
        c.connectTimeout = 30_000; c.readTimeout = 30_000
        c.setRequestProperty("Connection", "close")
        return try { JSONObject(c.inputStream.bufferedReader().readText()).optBoolean("IsTor") } finally { c.disconnect() }
    }

    @Test
    fun torDaSolo() = runBlocking {
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        Vpn.init(ctx)
        Vpn.disconnect()
        assertTrue("libreria tun2socks inclusa", TorLocal.componentsReady())

        val real = Net.myIp()
        log("indirizzo reale: $real")

        // filtro pubblicità (stesso elenco dell'estensione)
        val f = SocksFilter(ctx, 0, 0)
        assertTrue("dominio pubblicitario bloccato", f.isBlocked("pagead2.googlesyndication.com") || f.isBlocked("doubleclick.net"))
        assertFalse("sito normale non bloccato", f.isBlocked("www.wikipedia.org"))

        Vpn.store.adblock = true
        Vpn.useTorLocal()
        waitFor("collegato a Tor e verificato", 240) { Vpn.state.value.status == Status.ON && Vpn.state.value.ip != null }
        waitFor("rete VPN attiva", 15) { vpnActive() }
        val ip = Vpn.state.value.ip!!
        log("uscita Tor automatica: $ip")
        assertNotEquals("indirizzo cambiato", real?.ip, ip.ip)
        assertTrue("il servizio di Tor conferma: traffico dalla rete Tor", isTor())
        assertEquals(Server.KIND_TORLOCAL, Vpn.store.selected()!!.kind)

        // paese di uscita scelto dall'app
        val countries = Vpn.torCountries()
        log("paesi di uscita: ${countries.size} (DE=${countries["DE"]}, NL=${countries["NL"]})")
        assertTrue("elenco paesi", countries.size > 10)
        val cc = listOf("DE", "NL", "US", "FR").first { (countries[it] ?: 0) > 5 }
        val t0 = System.currentTimeMillis()
        assertNull(Vpn.setTorExit(cc))
        log("cambio di uscita applicato in ${System.currentTimeMillis() - t0} ms")
        waitFor("verificato dopo il cambio di uscita", 120) { Vpn.state.value.status == Status.ON && Vpn.state.value.ip != null }
        log("uscita in $cc: ${Vpn.state.value.ip}")
        assertEquals("uscita nel paese scelto", cc, Vpn.state.value.ip!!.country.uppercase())
        assertTrue(isTor())

        // pausa: tutto spento, poi riprende da solo
        Vpn.pause(1)
        assertEquals(Status.PAUSED, Vpn.state.value.status)
        waitFor("VPN spenta in pausa", 15) { !vpnActive() }
        assertFalse("Tor spento in pausa", TorLocal.active)
        waitFor("ripresa automatica", 300) { Vpn.state.value.status == Status.ON && Vpn.state.value.ip != null }
        assertEquals("paese di uscita ricordato", cc, Vpn.state.value.ip!!.country.uppercase())
        log("ripresa dopo la pausa: ${Vpn.state.value.ip}")

        Vpn.disconnect()
        waitFor("disconnesso", 15) { !vpnActive() }
        assertFalse(TorLocal.active)
        scenario.close()
    }
}
