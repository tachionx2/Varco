package app.varco.vpn

import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

class VarcoApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Vpn.init(this)
    }
}

/**
 * Tiene il conto alla rovescia della pausa (anche ad app chiusa) e riaccende la VPN alla scadenza.
 * Mostra una notifica con il pulsante "Riprendi ora".
 */
class PauseService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var timer: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Vpn.init(this)
        if (intent?.action == ACTION_RESUME) {
            // Riaccendo mentre il servizio è ancora in primo piano, poi chiudo.
            timer?.cancel()
            timer = scope.launch {
                withContext(Dispatchers.IO) { Vpn.connect() }
                stopSelf()
            }
            return START_NOT_STICKY
        }
        val until = intent?.getLongExtra(EXTRA_UNTIL, 0L)?.takeIf { it > 0 } ?: Vpn.store.pausedUntil
        ServiceCompat.startForeground(
            this, NOTIF_ID, notification(until),
            if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0,
        )
        timer?.cancel()
        timer = scope.launch {
            val left = until - System.currentTimeMillis()
            if (left > 0) delay(left)
            if (Vpn.store.wantConnected && Vpn.store.pausedUntil in 1..System.currentTimeMillis()) {
                withContext(Dispatchers.IO) { Vpn.connect() }
            }
            stopSelf()
        }
        return START_REDELIVER_INTENT
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun notification(until: Long): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Pausa VPN", NotificationManager.IMPORTANCE_LOW))
        }
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val resume = PendingIntent.getService(
            this, 1, Intent(this, PauseService::class.java).setAction(ACTION_RESUME), PendingIntent.FLAG_IMMUTABLE,
        )
        val at = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(until))
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_tile)
            .setContentTitle("VPN in pausa")
            .setContentText("Riprende da sola alle $at")
            .setContentIntent(open)
            .setOngoing(true)
            .setSilent(true)
            .addAction(0, "Riprendi ora", resume)
            .build()
    }

    companion object {
        private const val CHANNEL = "pause"
        private const val NOTIF_ID = 7
        private const val EXTRA_UNTIL = "until"
        private const val ACTION_RESUME = "app.varco.vpn.RESUME"

        fun start(ctx: Context, until: Long) {
            runCatching {
                ContextCompat.startForegroundService(ctx, Intent(ctx, PauseService::class.java).putExtra(EXTRA_UNTIL, until))
            }
        }

        fun stop(ctx: Context) {
            runCatching { ctx.stopService(Intent(ctx, PauseService::class.java)) }
        }
    }
}

/** Interruttore Varco nella tendina rapida di Android. */
class VarcoTileService : TileService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    override fun onStartListening() {
        Vpn.init(this)
        render()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun render() {
        val t = qsTile ?: return
        val s = Vpn.state.value
        t.state = when (s.status) {
            Status.ON, Status.CONNECTING, Status.ERROR -> Tile.STATE_ACTIVE
            else -> Tile.STATE_INACTIVE
        }
        if (Build.VERSION.SDK_INT >= 29) {
            t.subtitle = when (s.status) {
                Status.PAUSED -> "In pausa"
                Status.ERROR -> "Problema"
                Status.ON, Status.CONNECTING -> s.server?.name ?: ""
                else -> "Spenta"
            }
        }
        t.updateTile()
    }

    override fun onClick() {
        Vpn.init(this)
        val needsUi = Vpn.permissionIntent(this) != null || Vpn.store.servers.isEmpty()
        if (needsUi) {
            val i = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (Build.VERSION.SDK_INT >= 34) {
                startActivityAndCollapse(PendingIntent.getActivity(this, 0, i, PendingIntent.FLAG_IMMUTABLE))
            } else {
                @Suppress("DEPRECATION")
                startActivityAndCollapse(i)
            }
            return
        }
        scope.launch(Dispatchers.IO) {
            when (Vpn.state.value.status) {
                Status.OFF -> Vpn.connect()
                Status.PAUSED -> { Vpn.connect(); PauseService.stop(this@VarcoTileService) }
                else -> Vpn.disconnect()
            }
            launch(Dispatchers.Main) { render() }
        }
    }
}
