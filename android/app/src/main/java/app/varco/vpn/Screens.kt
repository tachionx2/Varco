package app.varco.vpn

import android.content.Intent
import android.content.pm.PackageManager
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.drawable.toBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// ======================================================================= HOME
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun HomeScreen(
    st: VpnState, message: String?, onMessageShown: () -> Unit,
    onPower: () -> Unit, onPause: (Int) -> Unit, onResume: () -> Unit, onServers: () -> Unit,
    onSettings: () -> Unit, onAdblock: (Boolean) -> Unit, onRetry: () -> Unit,
) {
    Page {
        Row(Modifier.fillMaxWidth().padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(20.dp).clip(RoundedCornerShape(6.dp)).background(VarcoColors.Accent))
            Spacer(Modifier.width(10.dp))
            Text("Varco", fontWeight = FontWeight.Bold, fontSize = 20.sp, modifier = Modifier.weight(1f))
            IconButton(onClick = onSettings) { Icon(Icons.Default.Settings, "Impostazioni", tint = MaterialTheme.colorScheme.onSurfaceVariant) }
        }

        Spacer(Modifier.height(28.dp))
        PowerButton(st.status, onPower)
        Spacer(Modifier.height(22.dp))
        Text(
            when (st.status) {
                Status.OFF -> "Non protetto"; Status.CONNECTING -> "Connessione…"; Status.ON -> "Protetto"
                Status.PAUSED -> "In pausa"; Status.ERROR -> "Problema di connessione"
            },
            fontSize = 22.sp, fontWeight = FontWeight.Bold, modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center,
        )
        st.progress?.let {
            Text(it, color = VarcoColors.Accent, fontSize = 13.sp, modifier = Modifier.fillMaxWidth().padding(top = 4.dp), textAlign = TextAlign.Center)
        }
        Text(
            ipLine(st), color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp,
            modifier = Modifier.fillMaxWidth().padding(top = 4.dp), textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(24.dp))

        if (st.error != null && st.status != Status.CONNECTING) {
            Notice(st.error, VarcoColors.Err) {
                if (st.server != null) TextButton(onClick = onRetry) { Text("Riprova") }
            }
            Spacer(Modifier.height(12.dp))
        }
        message?.let {
            Notice(it, VarcoColors.Accent) { TextButton(onClick = onMessageShown) { Text("OK") } }
            Spacer(Modifier.height(12.dp))
        }

        Card(onClick = onServers) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(st.server?.flag ?: "＋", fontSize = 26.sp)
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(st.server?.name ?: "Aggiungi il tuo primo server", fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        st.server?.let {
                            if (it.tor) listOf("Tor sopra la VPN", it.city).filter { x -> x.isNotBlank() }.joinToString(" · ")
                            else listOf(it.city, countryName(it.country)).filter { x -> x.isNotBlank() }.joinToString(" · ")
                        }
                            ?: "Inquadra il QR del tuo server",
                        color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp, maxLines = 1,
                    )
                }
                Text("›", fontSize = 24.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Spacer(Modifier.height(12.dp))

        if (st.server?.tor == true && (st.status == Status.ON || st.status == Status.ERROR)) {
            TorExitCard(st)
            Spacer(Modifier.height(12.dp))
        }

        if (st.status == Status.PAUSED) {
            Card {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Countdown(st.pausedUntil, Modifier.weight(1f))
                    Button(onClick = onResume) { Text("Riprendi ora") }
                }
            }
            Spacer(Modifier.height(12.dp))
        } else if (st.status == Status.ON || st.status == Status.ERROR) {
            var custom by remember { mutableStateOf(false) }
            Card {
                Text("Metti in pausa", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(8.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(5 to "5 min", 15 to "15 min", 60 to "1 ora", 180 to "3 ore").forEach { (m, l) -> Chip(l) { onPause(m) } }
                    Chip("Altro…") { custom = true }
                }
            }
            if (custom) CustomPauseDialog(onDismiss = { custom = false }, onPause = { custom = false; onPause(it) })
            Spacer(Modifier.height(12.dp))
        }

        Card {
            SwitchRow("Blocca pubblicità", "In tutte le app e i siti, tramite DNS anti-pubblicità", st.adblock, onAdblock)
        }
    }
}

private fun ipLine(st: VpnState): String = when {
    st.status == Status.PAUSED -> "La VPN riprenderà da sola"
    st.checkingIp -> if (st.status == Status.OFF) "Controllo il tuo indirizzo…" else "Verifico la connessione…"
    st.ip != null -> "${flagOf(st.ip.country)} ${listOf(st.ip.city, countryName(st.ip.country)).filter { it.isNotBlank() }.joinToString(", ")} · ${st.ip.ip}"
    st.status == Status.OFF -> "Il tuo indirizzo reale è visibile ai siti"
    else -> ""
}

@Composable
private fun PowerButton(status: Status, onClick: () -> Unit) {
    val target = when (status) {
        Status.ON -> VarcoColors.On; Status.PAUSED -> VarcoColors.Pause; Status.ERROR -> VarcoColors.Err
        Status.CONNECTING -> VarcoColors.Accent; Status.OFF -> VarcoColors.Off
    }
    val c by animateColorAsState(target, label = "power")
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Box(
            Modifier.size(176.dp).clip(CircleShape).background(c.copy(alpha = 0.15f)),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                Modifier.size(148.dp).clip(CircleShape).background(c).clickable(onClick = onClick),
                contentAlignment = Alignment.Center,
            ) {
                if (status == Status.CONNECTING) CircularProgressIndicator(color = Color.White, strokeWidth = 3.dp, modifier = Modifier.size(56.dp))
                else Canvas(Modifier.size(56.dp)) {
                    val w = size.minDimension * 0.1f
                    drawArc(Color.White, -60f, 300f, false, style = Stroke(w, cap = StrokeCap.Round),
                        topLeft = androidx.compose.ui.geometry.Offset(w, w * 1.6f),
                        size = androidx.compose.ui.geometry.Size(size.width - 2 * w, size.height - 2 * w))
                    drawLine(Color.White, androidx.compose.ui.geometry.Offset(size.width / 2, w / 2),
                        androidx.compose.ui.geometry.Offset(size.width / 2, size.height * 0.48f), w, StrokeCap.Round)
                }
            }
        }
    }
}

@Composable
private fun Countdown(until: Long, modifier: Modifier) {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(until) { while (true) { now = System.currentTimeMillis(); delay(15_000) } }
    val m = ((until - now + 59_999) / 60_000).coerceAtLeast(0)
    val txt = if (m >= 60) "${m / 60} h ${if (m % 60 > 0) "${m % 60} min" else ""}" else "$m min"
    Text("Riprende tra ${txt.trim()}", color = VarcoColors.Pause, fontWeight = FontWeight.SemiBold, modifier = modifier)
}

@Composable
private fun CustomPauseDialog(onDismiss: () -> Unit, onPause: (Int) -> Unit) {
    var value by remember { mutableStateOf("30") }
    var hours by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Pausa personalizzata") },
        text = {
            Column {
                OutlinedTextField(value, { v -> value = v.filter { it.isDigit() }.take(3) }, label = { Text("Durata") }, singleLine = true)
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Chip("minuti", selected = !hours) { hours = false }
                    Spacer(Modifier.width(8.dp))
                    Chip("ore", selected = hours) { hours = true }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val n = value.toIntOrNull()?.coerceIn(1, 999) ?: return@TextButton
                onPause(if (hours) n * 60 else n)
            }) { Text("Pausa") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Annulla") } },
    )
}

@Composable
private fun TorExitCard(st: VpnState) {
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var open by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var err by remember { mutableStateOf<String?>(null) }
    val cc = st.server?.country ?: ""
    Card(onClick = { open = true }) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("🧅", fontSize = 22.sp)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text("Paese di uscita di Tor", fontWeight = FontWeight.SemiBold)
                Text(if (busy) "Cambio in corso…" else if (cc.isBlank()) "🌐 Automatico (il più veloce)" else "${flagOf(cc)} ${countryName(cc)}",
                    fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Text("›", fontSize = 24.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        err?.let { Text(it, fontSize = 12.sp, color = VarcoColors.Err) }
    }
    if (open) {
        val countries by produceState<Result<Map<String, Int>>?>(null) { value = runCatching { Vpn.torCountries() } }
        AlertDialog(
            onDismissRequest = { open = false },
            title = { Text("Esci da Tor in…") },
            text = {
                val r = countries
                when {
                    r == null -> Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                    r.isFailure -> Text("Non riesco a leggere l'elenco dal tuo server: ${r.exceptionOrNull()?.message}. " +
                        "Rilancia una volta install.sh sul server per attivare questa funzione.", fontSize = 13.sp)
                    else -> {
                        val list = r.getOrDefault(emptyMap()).entries.sortedBy { countryName(it.key) }
                        LazyColumn(Modifier.height(380.dp)) {
                            item {
                                Text("🌐  Automatico (il più veloce)", modifier = Modifier.fillMaxWidth().clickable {
                                    open = false; busy = true
                                    scope.launch { err = Vpn.setTorExit(""); busy = false }
                                }.padding(vertical = 12.dp))
                            }
                            items(list, key = { it.key }) { (code, n) ->
                                Row(Modifier.fillMaxWidth().clickable {
                                    open = false; busy = true
                                    scope.launch { err = Vpn.setTorExit(code); busy = false }
                                }.padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Text("${flagOf(code)}  ${countryName(code)}", modifier = Modifier.weight(1f))
                                    Text("$n nodi", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { open = false }) { Text("Chiudi") } },
        )
    }
}

// ======================================================================= SERVER
@Composable
fun ServersScreen(
    st: VpnState, message: String?, onMessageShown: () -> Unit, onBack: () -> Unit,
    onSelect: (String) -> Unit, onScan: () -> Unit, onFile: () -> Unit, onPaste: (String) -> Unit,
    onRename: (String, String, String, String?, String?) -> Unit, onDelete: (String) -> Unit,
    onGate: (GateServer, List<GateServer>) -> Unit, editRequest: String?, onEditHandled: () -> Unit,
    onCloud: (CloudRegion) -> Unit,
    onTor: () -> Unit = {},
) {
    var addMenu by remember { mutableStateOf(false) }
    var pasteDialog by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<Server?>(null) }
    var tab by remember { mutableStateOf(0) }
    LaunchedEffect(editRequest, st.servers) {
        if (editRequest != null) {
            st.servers.find { it.id == editRequest }?.let { editing = it; tab = 0 }
            onEditHandled()
        }
    }
    var deleting by remember { mutableStateOf<Server?>(null) }

    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).systemBarsPadding()) {
        TopBar("Posizione", onBack) {
            Box {
                IconButton(onClick = { addMenu = true }) { Icon(Icons.Default.Add, "Aggiungi server") }
                DropdownMenu(addMenu, { addMenu = false }) {
                    DropdownMenuItem(text = { Text("Inquadra QR") }, onClick = { addMenu = false; onScan() })
                    DropdownMenuItem(text = { Text("Apri file .conf / .ovpn") }, onClick = { addMenu = false; onFile() })
                    DropdownMenuItem(text = { Text("Incolla testo") }, onClick = { addMenu = false; pasteDialog = true })
                }
            }
        }
        message?.let {
            Box(Modifier.padding(horizontal = 16.dp)) { Notice(it, VarcoColors.Accent) { TextButton(onClick = onMessageShown) { Text("OK") } } }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Chip("I miei server", selected = tab == 0) { tab = 0 }
            Chip("Gratuiti nel mondo", selected = tab == 1) { tab = 1 }
            Chip("A ore", selected = tab == 2) { tab = 2 }
        }
        if (tab == 2) {
            CloudTab(onCloud)
        } else if (tab == 1) {
            GateList(onGate, onTor)
        } else if (st.servers.isEmpty()) {
            Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text("Nessun server ancora", fontWeight = FontWeight.Bold, fontSize = 18.sp)
                Spacer(Modifier.height(8.dp))
                Text(
                    "Installa il tuo server con lo script install.sh: alla fine mostra un QR. Inquadralo qui. " +
                        "Puoi anche aggiungere un profilo OpenVPN (.ovpn) del lavoro o dell'università, con nome utente e password.",
                    textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(20.dp))
                Button(onClick = onScan, modifier = Modifier.fillMaxWidth()) { Text("Inquadra il QR") }
                OutlinedButton(onClick = onFile, modifier = Modifier.fillMaxWidth()) { Text("Apri un file .conf o .ovpn") }
                OutlinedButton(onClick = { tab = 1 }, modifier = Modifier.fillMaxWidth()) { Text("Usa un server gratuito") }
                OutlinedButton(onClick = { pasteDialog = true }, modifier = Modifier.fillMaxWidth()) { Text("Incolla il testo del profilo") }
            }
        } else {
            val groups = st.servers.filter { it.source != Vpn.SOURCE_VPNGATE || it.id == st.server?.id }.groupBy { it.groupKey }.toSortedMap(compareBy<String> { it != "~TOR" }.thenBy { groupName(it) })
            LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                groups.forEach { (cc, list) ->
                    item(key = "g$cc") {
                        Text("${if (cc == "~TOR") "🧅" else flagOf(cc)}  ${groupName(cc)}", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 10.dp, bottom = 2.dp))
                    }
                    items(list, key = { it.id }) { s ->
                        val sel = s.id == st.server?.id
                        Surface(
                            shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.surface,
                            modifier = Modifier.fillMaxWidth()
                                .border(1.dp, if (sel) VarcoColors.On else MaterialTheme.colorScheme.outline, RoundedCornerShape(12.dp))
                                .clickable { onSelect(s.id) },
                        ) {
                            Row(Modifier.padding(start = 14.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(s.name, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(
                                        listOf(s.city.ifBlank { s.endpointHost ?: "" }, if (s.isOpenVpn) "OpenVPN" else "WireGuard")
                                            .filter { it.isNotBlank() }.joinToString(" · "),
                                        fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1,
                                    )
                                }
                                IconButton(onClick = { editing = s }) { Icon(Icons.Default.Edit, "Modifica", tint = MaterialTheme.colorScheme.onSurfaceVariant) }
                                IconButton(onClick = { deleting = s }) { Icon(Icons.Default.Delete, "Elimina", tint = MaterialTheme.colorScheme.onSurfaceVariant) }
                            }
                        }
                    }
                }
            }
        }
    }

    if (pasteDialog) {
        val clip = LocalClipboardManager.current
        var text by remember { mutableStateOf(clip.getText()?.text?.takeIf { it.contains("[Interface]") } ?: "") }
        AlertDialog(
            onDismissRequest = { pasteDialog = false },
            title = { Text("Incolla profilo WireGuard") },
            text = { OutlinedTextField(text, { text = it }, minLines = 6, maxLines = 12, modifier = Modifier.fillMaxWidth(), placeholder = { Text("[Interface]\nPrivateKey = …") }) },
            confirmButton = { TextButton(onClick = { pasteDialog = false; onPaste(text) }) { Text("Aggiungi") } },
            dismissButton = { TextButton(onClick = { pasteDialog = false }) { Text("Annulla") } },
        )
    }
    editing?.let { s ->
        var name by remember(s.id) { mutableStateOf(s.name) }
        var cc by remember(s.id) { mutableStateOf(s.country) }
        var user by remember(s.id) { mutableStateOf(s.user) }
        var pass by remember(s.id) { mutableStateOf(s.pass) }
        AlertDialog(
            onDismissRequest = { editing = null },
            title = { Text("Modifica server") },
            text = {
                Column {
                    OutlinedTextField(name, { name = it.take(60) }, label = { Text("Nome") }, singleLine = true)
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(cc, { v -> cc = v.uppercase().filter { it in 'A'..'Z' }.take(2) },
                        label = { Text("Paese (es. IT, DE, US)") }, singleLine = true,
                        supportingText = { Text("${flagOf(cc)} ${countryName(cc)}") })
                    if (s.isOpenVpn) {
                        Spacer(Modifier.height(4.dp))
                        Text(if (s.needsAuth) "Questo server chiede nome utente e password" else "Nome utente e password (solo se il server li chiede)",
                            fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        OutlinedTextField(user, { user = it.take(200) }, label = { Text("Nome utente") }, singleLine = true)
                        OutlinedTextField(pass, { pass = it.take(200) }, label = { Text("Password") }, singleLine = true,
                            visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation())
                    }
                }
            },
            confirmButton = { TextButton(onClick = { onRename(s.id, name, cc, if (s.isOpenVpn) user else null, if (s.isOpenVpn) pass else null); editing = null }) { Text("Salva") } },
            dismissButton = { TextButton(onClick = { editing = null }) { Text("Annulla") } },
        )
    }
    deleting?.let { s ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("Eliminare \"${s.name}\"?") },
            text = { Text("Il profilo viene tolto solo da questo telefono. Puoi reimportarlo dal QR del server.") },
            confirmButton = { TextButton(onClick = { onDelete(s.id); deleting = null }) { Text("Elimina", color = VarcoColors.Err) } },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("Annulla") } },
        )
    }
}

// ======================================================================= SERVER GRATUITI
@Composable
private fun GateList(onPick: (GateServer, List<GateServer>) -> Unit, onTor: () -> Unit) {
    val ctx = LocalContext.current
    var reload by remember { mutableStateOf(0) }
    var filter by remember { mutableStateOf("") }
    var expanded by remember { mutableStateOf(setOf<String>()) }
    val data by produceState<Result<List<GateServer>>?>(null, reload) {
        value = null
        value = runCatching { VpnGate.list(ctx, force = reload > 0) }
    }
    Column(Modifier.fillMaxSize()) {
        Box(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
            Card(onClick = onTor) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("🧅", fontSize = 26.sp)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text("Tor · anonimato gratuito", fontWeight = FontWeight.SemiBold)
                        Text("Nessun server da creare. Il massimo della privacy, più lento: non adatto allo streaming. " +
                            "Il paese di uscita lo scegli dopo il collegamento.", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Text("›", fontSize = 24.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        Box(Modifier.padding(horizontal = 16.dp)) {
            Notice("Server gratuiti di volontari (rete VPN Gate, Università di Tsukuba). Cambiano il tuo indirizzo e il paese, " +
                "ma chi li gestisce può vedere il traffico non cifrato e la rete conserva i registri delle connessioni: " +
                "per la privacy usa il tuo server o Tor.", VarcoColors.Pause) {}
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(filter, { filter = it }, placeholder = { Text("Cerca paese") }, singleLine = true, modifier = Modifier.weight(1f))
            TextButton(onClick = { reload++ }) { Text("Aggiorna") }
        }
        val r = data
        when {
            r == null -> Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            r.isFailure -> Text(r.exceptionOrNull()?.message ?: "Errore", color = VarcoColors.Err, modifier = Modifier.padding(16.dp))
            else -> {
                val all = r.getOrDefault(emptyList())
                val groups = all.groupBy { it.country }
                    .filter { (cc, _) -> filter.isBlank() || countryName(cc).contains(filter, true) || cc.contains(filter, true) }
                    .toSortedMap(compareBy { countryName(it) })
                LazyColumn(contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    item { Text("${all.size} server in ${groups.size} paesi", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    groups.forEach { (cc, list) ->
                        val open = cc in expanded
                        item(key = "h$cc") {
                            Row(
                                Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
                                    .clickable { expanded = if (open) expanded - cc else expanded + cc }.padding(vertical = 10.dp, horizontal = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(flagOf(cc), fontSize = 22.sp)
                                Spacer(Modifier.width(12.dp))
                                Text(countryName(cc), fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                                Text("${list.size} server  ${if (open) "▾" else "▸"}", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        if (open) items(list, key = { "g" + it.ip + it.host }) { g ->
                            Surface(
                                shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.surface,
                                modifier = Modifier.fillMaxWidth().border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(12.dp))
                                    .clickable { onPick(g, list) },
                            ) {
                                Row(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f)) {
                                        Text(g.host.removeSuffix(".opengw.net"), fontWeight = FontWeight.SemiBold, maxLines = 1)
                                        Text("${g.pingMs} ms · ${"%.0f".format(g.speedMbps)} Mbit/s · ${g.sessions} utenti",
                                            fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                    Text("Connetti", color = VarcoColors.Accent, fontSize = 13.sp)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

// ======================================================================= SERVER A ORE
@Composable
private fun CloudTab(onPick: (CloudRegion) -> Unit) {
    val ctx = LocalContext.current
    var key by remember { mutableStateOf(Vpn.store.vultrKey ?: "") }
    var saved by remember { mutableStateOf(Vpn.store.vultrKey != null) }
    var reload by remember { mutableStateOf(0) }
    var confirm by remember { mutableStateOf<CloudRegion?>(null) }
    var filter by remember { mutableStateOf("") }
    val scope = androidx.compose.runtime.rememberCoroutineScope()

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Notice("Un server tutto tuo nel paese che scegli, creato in circa 2 minuti e cancellato quando ti scolleghi. " +
            "Paghi solo il tempo di uso direttamente a Vultr (circa 1 centesimo all'ora). Indirizzo nuovo ogni volta e non condiviso.",
            VarcoColors.Accent) {}
        if (!saved) {
            Card {
                Text("Prima volta (5 minuti)", fontWeight = FontWeight.SemiBold)
                Text("1. Crea un account su vultr.com e aggiungi un metodo di pagamento.\n" +
                    "2. In Vultr apri Account → API, tocca \"Enable API\" e in \"Access Control\" consenti tutti gli IPv4.\n" +
                    "3. Copia la chiave API e incollala qui sotto.", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(6.dp))
                OutlinedTextField(key, { key = it.trim() }, label = { Text("Chiave API di Vultr") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                    visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation())
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { Vpn.store.vultrKey = key; saved = key.isNotBlank(); reload++ }, enabled = key.length > 10) { Text("Salva") }
                    OutlinedButton(onClick = {
                        runCatching { ctx.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse("https://my.vultr.com/settings/#settingsapi"))) }
                    }) { Text("Apri Vultr") }
                }
            }
            return@Column
        }
        val regions by produceState<Result<List<CloudRegion>>?>(null, reload) { value = null; value = runCatching { Vpn.vultr()!!.regions() } }
        val running by produceState<List<Pair<String, String>>>(emptyList(), reload) { value = runCatching { Vpn.vultr()!!.running() }.getOrDefault(emptyList()) }
        val mine = Vpn.store.servers.map { it.cloudId }.filter { it.isNotBlank() }.toSet()
        val orphans = running.filter { it.first !in mine }
        if (orphans.isNotEmpty()) {
            Notice("Hai ${orphans.size} server Varco ancora accesi su Vultr (costano finché esistono).", VarcoColors.Pause) {
                TextButton(onClick = { scope.launch { orphans.forEach { runCatching { Vpn.vultr()?.delete(it.first) } }; reload++ } }) { Text("Cancella") }
            }
        }
        OutlinedTextField(filter, { filter = it }, placeholder = { Text("Cerca paese o città") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        val r = regions
        when {
            r == null -> Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            r.isFailure -> {
                Text(r.exceptionOrNull()?.message ?: "Errore", color = VarcoColors.Err, fontSize = 13.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { reload++ }) { Text("Riprova") }
                    TextButton(onClick = { Vpn.store.vultrKey = null; saved = false; key = "" }) { Text("Cambia chiave") }
                }
            }
            else -> {
                val list = r.getOrDefault(emptyList()).filter {
                    filter.isBlank() || it.city.contains(filter, true) || countryName(it.country).contains(filter, true)
                }
                for (reg in list) {
                    Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.surface,
                        modifier = Modifier.fillMaxWidth().border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(12.dp)).clickable { confirm = reg }) {
                        Row(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(flagOf(reg.country), fontSize = 22.sp)
                            Spacer(Modifier.width(12.dp))
                            Column(Modifier.weight(1f)) {
                                Text(reg.city, fontWeight = FontWeight.SemiBold)
                                Text(countryName(reg.country), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Text("≈ ${"%.3f".format(reg.hourlyUsd)} $/ora", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
                TextButton(onClick = { Vpn.store.vultrKey = null; saved = false; key = "" }) { Text("Rimuovi la chiave Vultr da questo telefono") }
            }
        }
    }
    confirm?.let { reg ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text("Server a ${reg.city}?") },
            text = {
                Text("Varco crea un server tuo a ${reg.city} (${countryName(reg.country)}) e ti collega. " +
                    "Costo circa ${"%.3f".format(reg.hourlyUsd)} $ all'ora (massimo ${"%.0f".format(reg.monthlyUsd)} $ al mese), addebitato da Vultr. " +
                    "Il server viene cancellato quando ti scolleghi o scegli un altro server.")
            },
            confirmButton = { TextButton(onClick = { confirm = null; onPick(reg) }) { Text("Crea e collega") } },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("Annulla") } },
        )
    }
}

// ======================================================================= IMPOSTAZIONI
@Composable
fun SettingsScreen(st: VpnState, onBack: () -> Unit, onApps: () -> Unit, onAdblock: (Boolean) -> Unit, onKillSwitch: () -> Unit) {
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).systemBarsPadding()) {
        TopBar("Impostazioni", onBack)
        Column(Modifier.padding(16.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Card { SwitchRow("Blocca pubblicità", "Usa i DNS gratuiti di AdGuard dentro la VPN", st.adblock, onAdblock) }
            Card(onClick = onApps) {
                Text("App fuori dalla VPN", fontWeight = FontWeight.SemiBold)
                Text(
                    if (st.excludedApps.isEmpty()) "Nessuna: tutte le app passano dalla VPN" else "${st.excludedApps.size} app usano la connessione normale",
                    fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Card(onClick = onKillSwitch) {
                Text("Kill switch e VPN sempre attiva", fontWeight = FontWeight.SemiBold)
                Text(
                    "Nelle impostazioni VPN di Android tocca l'ingranaggio di Varco e attiva \"VPN sempre attiva\" e \"Blocca connessioni senza VPN\".",
                    fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Card {
                Text("Interruttore rapido", fontWeight = FontWeight.SemiBold)
                Text("Apri la tendina, tocca la matita e trascina il riquadro Varco tra i tuoi interruttori.",
                    fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Card {
                Text("Come funziona", fontWeight = FontWeight.SemiBold)
                Text(
                    "Varco cifra tutto il traffico del telefono con WireGuard fino al tuo server. I siti vedono l'indirizzo del server, " +
                        "il tuo operatore vede solo dati cifrati. Nessuna VPN rende anonimi al 100%: chi gestisce il server " +
                        "potrebbe vedere i siti visitati, e con un server tuo quella persona sei tu.\n\n" +
                        "Il blocco pubblicità funziona su siti e app, ma non può togliere gli spot dentro l'app YouTube, " +
                        "che arrivano dagli stessi server dei video: per YouTube senza spot usa il browser con l'estensione Varco.",
                    fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(6.dp))
                Text("Versione ${BuildConfigHelper.version(LocalContext.current)}", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("Include OpenVPN 2.6 (GPLv2, github.com/OpenVPN/openvpn) con mbed TLS (Apache 2.0), come programma separato, " +
                    "la libreria WireGuard (Apache 2.0), Tor di The Tor Project nella versione per Android del Guardian Project (BSD) " +
                    "e hev-socks5-tunnel (MIT). Server gratuiti: rete VPN Gate dell'Università di Tsukuba.",
                    fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

object BuildConfigHelper {
    fun version(ctx: android.content.Context): String =
        runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "" }.getOrDefault("")
}

// ======================================================================= APP ESCLUSE
private data class AppEntry(val pkg: String, val label: String, val icon: androidx.compose.ui.graphics.ImageBitmap?)

@Composable
fun AppsScreen(excluded: Set<String>, onBack: () -> Unit, onChange: (Set<String>) -> Unit) {
    val ctx = LocalContext.current
    var chosen by remember { mutableStateOf(excluded) }
    var filter by remember { mutableStateOf("") }
    val apps by produceState<List<AppEntry>?>(null) {
        value = withContext(Dispatchers.IO) {
            val pm = ctx.packageManager
            val i = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(i, PackageManager.GET_META_DATA)
                .map { it.activityInfo.applicationInfo }
                .distinctBy { it.packageName }
                .filter { it.packageName != ctx.packageName }
                .map { ai ->
                    AppEntry(ai.packageName, pm.getApplicationLabel(ai).toString(),
                        runCatching { pm.getApplicationIcon(ai).toBitmap(96, 96).asImageBitmap() }.getOrNull())
                }
                .sortedBy { it.label.lowercase() }
        }
    }
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).systemBarsPadding()) {
        TopBar("App fuori dalla VPN", { onChange(chosen); onBack() })
        Text(
            "Le app selezionate usano la connessione normale (utile per banca, lavoro o app che bloccano le VPN).",
            fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 16.dp),
        )
        OutlinedTextField(filter, { filter = it }, placeholder = { Text("Cerca app") }, singleLine = true,
            modifier = Modifier.fillMaxWidth().padding(16.dp))
        val list = apps
        if (list == null) {
            Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        } else {
            LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 16.dp)) {
                items(list.filter { filter.isBlank() || it.label.contains(filter, true) }, key = { it.pkg }) { a ->
                    Row(
                        Modifier.fillMaxWidth().clickable { chosen = if (a.pkg in chosen) chosen - a.pkg else chosen + a.pkg }.padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (a.icon != null) Image(a.icon, null, Modifier.size(36.dp)) else Spacer(Modifier.size(36.dp))
                        Spacer(Modifier.width(12.dp))
                        Text(a.label, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Checkbox(a.pkg in chosen, { chosen = if (it) chosen + a.pkg else chosen - a.pkg })
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outline)
                }
            }
            Button(onClick = { onChange(chosen); onBack() }, modifier = Modifier.fillMaxWidth().padding(16.dp)) { Text("Salva") }
        }
    }
}

// ======================================================================= componenti
@Composable
private fun Page(content: @Composable () -> Unit) {
    Column(
        Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).systemBarsPadding()
            .verticalScroll(rememberScrollState()).padding(horizontal = 18.dp, vertical = 8.dp),
    ) { content() }
}

@Composable
private fun TopBar(title: String, onBack: () -> Unit, actions: @Composable () -> Unit = {}) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Indietro") }
        Text(title, fontWeight = FontWeight.Bold, fontSize = 18.sp, modifier = Modifier.weight(1f))
        actions()
    }
}

@Composable
private fun Card(onClick: (() -> Unit)? = null, content: @Composable () -> Unit) {
    val shape = RoundedCornerShape(16.dp)
    Surface(
        shape = shape, color = MaterialTheme.colorScheme.surface,
        modifier = Modifier.fillMaxWidth().border(1.dp, MaterialTheme.colorScheme.outline, shape)
            .let { if (onClick != null) it.clip(shape).clickable(onClick = onClick) else it },
    ) { Column(Modifier.padding(horizontal = 16.dp, vertical = 14.dp)) { content() } }
}

@Composable
private fun Notice(text: String, color: Color, action: @Composable () -> Unit) {
    val shape = RoundedCornerShape(12.dp)
    Row(
        Modifier.fillMaxWidth().clip(shape).background(color.copy(alpha = 0.12f)).border(1.dp, color.copy(alpha = 0.35f), shape)
            .padding(start = 14.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text, fontSize = 13.sp, modifier = Modifier.weight(1f))
        action()
    }
}

@Composable
private fun Chip(label: String, selected: Boolean = false, onClick: () -> Unit) {
    val shape = RoundedCornerShape(50)
    Box(
        Modifier.clip(shape).border(1.dp, if (selected) VarcoColors.Accent else MaterialTheme.colorScheme.outline, shape)
            .background(if (selected) VarcoColors.Accent.copy(alpha = 0.1f) else Color.Transparent)
            .clickable(onClick = onClick).padding(horizontal = 14.dp, vertical = 8.dp),
    ) { Text(label, fontSize = 14.sp) }
}

@Composable
private fun SwitchRow(title: String, subtitle: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().clickable { onChange(!checked) }, verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, fontWeight = FontWeight.SemiBold)
            Text(subtitle, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked, onChange, colors = SwitchDefaults.colors(checkedTrackColor = VarcoColors.On))
    }
}
