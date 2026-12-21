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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.net.URL

/** "Server a ore": API Vultr finta che crea un server vero (contenitore) con lo script dell'app. */
@RunWith(AndroidJUnit4::class)
class CloudE2ETest {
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
    private fun mock() = JSONObject(URL("http://10.0.2.2:8099/mock/state").readText())

    @Test
    fun serverAOre() = runBlocking {
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        Vpn.init(ctx)
        Vpn.disconnect()
        Vpn.store.servers = emptyList()
        Vpn.cloudBase = "http://10.0.2.2:8099"

        Vpn.store.vultrKey = "chiave-sbagliata"
        val bad = runCatching { Vpn.vultr()!!.regions() }.exceptionOrNull()
        assertTrue("chiave errata spiegata: ${bad?.message}", bad?.message?.contains("chiave API") == true)
        log("chiave sbagliata -> ${bad?.message}")

        Vpn.store.vultrKey = "TESTKEY"
        val regions = Vpn.vultr()!!.regions()
        val mil = regions.first { it.id == "mil" }
        assertEquals("IT", mil.country)
        assertEquals("piano più economico con IPv4", "vc2-1c-1gb", mil.plan)
        log("città: ${regions.map { it.city }}  Milano ≈ ${"%.4f".format(mil.hourlyUsd)} $/ora")

        assertNull(Vpn.startCloud(mil))
        waitFor("collegato al server a ore e verificato", 90) { Vpn.state.value.status == Status.ON && Vpn.state.value.ip != null }
        waitFor("rete VPN attiva", 15) { vpnActive() }
        val s = Vpn.store.selected()!!
        assertEquals("cloud", s.source)
        assertEquals("IT", s.country)
        assertEquals("Milan (a ore)", s.name)
        log("server a ore collegato: ${Vpn.state.value.ip}")

        Vpn.disconnect()
        waitFor("tunnel spento", 15) { !vpnActive() }
        // l'API finta si raggiunge solo fuori dal tunnel (dentro, tutto va al server a ore)
        val m = mock()
        assertEquals(1, m.getInt("created"))
        assertEquals("Ubuntu 24.04 più recente", 2284, m.getInt("os_id"))
        waitFor("server cancellato alla disconnessione", 30) { mock().getInt("deleted") == 1 && Vpn.store.servers.none { it.source == "cloud" } }
        log("disconnesso: server cancellato da Vultr e dall'elenco")
        assertNotNull(Vpn.state.value)
        scenario.close()
    }
}
