package app.morsecode.transfer

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import app.morsecode.MainActivity
import app.morsecode.R
import app.morsecode.core.model.TransferState
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Owns the transfer notification and the process lifetime it implies.
 *
 * The service is started by [LanTransferCoordinator] the moment a paired session activates
 * its engine, and stopped by the coordinator on disconnect; it additionally watches the
 * connection state and the engine's liveness so a session that dies underneath the app
 * (peer vanished, session expiry) takes the service with it instead of leaving a stale
 * notification behind. Its only jobs are: keep the process foreground while bytes move,
 * show honest progress, and offer Pause all. It never starts a transfer on its own and it
 * never resurrects a session -- process restoration is the engine's persisted snapshots
 * being adopted at the next pairing, not this service relaunching sockets.
 */
@AndroidEntryPoint
public class TransferService : Service() {

    @Inject internal lateinit var coordinator: LanTransferCoordinator

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var lastText: String? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
        startInForeground(buildNotification())
        scope.launch {
            coordinator.snapshots.collectLatest { snapshots ->
                val notification = buildNotification(snapshots.values.toList())
                val manager = getSystemService(NotificationManager::class.java)
                if (notification.text != lastText) {
                    lastText = notification.text
                    manager?.notify(NOTIFICATION_ID, notification.notification)
                }
            }
        }
        scope.launch {
            coordinator.connection.collect { state ->
                if (state !is LanTransferCoordinator.ConnectionState.Connected) {
                    stopSelf()
                }
            }
        }
        scope.launch {
            while (isActive) {
                delay(ENGINE_POLL_MILLIS)
                val connected = coordinator.connection.value is LanTransferCoordinator.ConnectionState.Connected
                if (connected && !coordinator.engineOpen()) {
                    coordinator.disconnect()
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_PAUSE_ALL) {
            scope.launch { coordinator.pauseAll() }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private data class Built(val notification: Notification, val text: String)

    private fun buildNotification(
        snapshots: List<app.morsecode.core.transfer.model.TransferSnapshot> = coordinator.snapshots.value.values.toList(),
    ): Built {
        val active = snapshots.filter { !it.state.isTerminal }
        val totalBytes = snapshots.sumOf { it.descriptor.totalBytes }
        val doneBytes = snapshots.sumOf { minOf(it.confirmedBytes, it.descriptor.totalBytes) }
        val percent = if (totalBytes > 0L) (doneBytes * 100L / totalBytes).toInt() else 0
        val peer = (coordinator.connection.value as? LanTransferCoordinator.ConnectionState.Connected)?.peerName
        val text = when {
            active.isNotEmpty() -> getString(
                R.string.transfer_service_progress,
                active.size,
                percent,
                peer ?: "",
            )
            peer != null -> getString(R.string.transfer_service_waiting, peer)
            else -> getString(R.string.transfer_service_waiting, "")
        }
        val bigText = active.joinToString("\n") { snapshot ->
            val total = snapshot.descriptor.totalBytes
            val pct = if (total > 0L) {
                (minOf(snapshot.confirmedBytes, total) * 100L / total).toInt()
            } else if (snapshot.state == TransferState.COMPLETED) {
                100
            } else {
                0
            }
            "${snapshot.descriptor.displayName} — $pct%"
        }
        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val pauseAll = PendingIntent.getService(
            this,
            1,
            Intent(this, TransferService::class.java).setAction(ACTION_PAUSE_ALL),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_transfer)
            .setContentTitle(getString(R.string.transfer_service_title))
            .setContentText(text)
            .setContentIntent(openApp)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(if (totalBytes > 0L) 100 else 0, percent, totalBytes == 0L && active.isNotEmpty())
            .setSilent(true)
        if (bigText.isNotBlank()) {
            builder.setStyle(NotificationCompat.BigTextStyle().bigText(bigText))
        }
        if (active.isNotEmpty()) {
            builder.addAction(NotificationCompat.Action(0, getString(R.string.transfer_service_pause_all), pauseAll))
        }
        return Built(builder.build(), text)
    }

    private fun startInForeground(built: Built) {
        lastText = built.text
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                built.notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            startForeground(NOTIFICATION_ID, built.notification)
        }
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.transfer_service_channel),
                    NotificationManager.IMPORTANCE_LOW,
                ),
            )
        }
    }

    private companion object {
        const val CHANNEL_ID: String = "transfers"
        const val NOTIFICATION_ID: Int = 4101
        const val ACTION_PAUSE_ALL: String = "app.morsecode.transfer.PAUSE_ALL"
        const val ENGINE_POLL_MILLIS: Long = 5_000L
    }
}
