package com.wifidirecttether

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

class TetherService : Service() {

    data class TetherState(
        val isRunning: Boolean = false,
        val ssid: String = "-",
        val passphrase: String = "-",
        val logs: List<String> = listOf("Siap.")
    )

    companion object {
        const val ACTION_START = "com.wifidirecttether.START"
        const val ACTION_STOP = "com.wifidirecttether.STOP"
        const val EXTRA_USE_ROOT = "use_root"
        private const val CHANNEL_ID = "tether_channel"
        private const val NOTIF_ID = 1001

        private val _state = MutableStateFlow(TetherState())
        val state: StateFlow<TetherState> = _state

        fun appendLog(msg: String) {
            val current = _state.value
            val updated = (current.logs + msg).takeLast(40)
            _state.value = current.copy(logs = updated)
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var p2pManager: WifiP2pManager? = null
    private var p2pChannel: WifiP2pManager.Channel? = null
    private var proxyServer: HttpProxyServer? = null
    private var rootApplied = false
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        p2pManager = getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
        p2pChannel = p2pManager?.initialize(this, mainLooper, null)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val useRoot = intent.getBooleanExtra(EXTRA_USE_ROOT, true)
                startTethering(useRoot)
            }
            ACTION_STOP -> {
                stopTethering()
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    @SuppressLint("MissingPermission")
    private fun startTethering(useRoot: Boolean) {
        if (_state.value.isRunning) return

        startForeground(NOTIF_ID, buildNotification("Menjalankan Wi-Fi Direct & Proxy..."))
        acquireLocks()
        _state.value = _state.value.copy(isRunning = true)

        proxyServer = HttpProxyServer(8080) { log -> appendLog(log) }
        try {
            proxyServer?.start()
        } catch (e: Exception) {
            appendLog("Gagal menjalankan proxy: ${e.message}")
            stopTethering()
            stopSelf()
            return
        }

        if (useRoot) {
            serviceScope.launch {
                val res = RootRouteManager.enableLanBypass()
                if (res.success) {
                    rootApplied = true
                    appendLog("Root bypass LAN aktif (pref 11500 & 11501 untuk local_network).")
                } else {
                    appendLog("Gagal aktifkan root bypass: ${res.output}")
                }
            }
        }

        val manager = p2pManager
        val channel = p2pChannel
        if (manager == null || channel == null) {
            appendLog("Wi-Fi Direct tidak tersedia di perangkat ini.")
            return
        }

        manager.removeGroup(channel, object : WifiP2pManager.ActionListener {
            override fun onSuccess() = createP2pGroup(manager, channel)
            override fun onFailure(reason: Int) = createP2pGroup(manager, channel)
        })
    }

    @SuppressLint("MissingPermission")
    private fun createP2pGroup(manager: WifiP2pManager, channel: WifiP2pManager.Channel) {
        manager.createGroup(channel, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                appendLog("Grup Wi-Fi Direct dibuat. Mengambil info SSID...")
                fetchGroupInfoWithRetry(manager, channel, attempt = 1)
            }

            override fun onFailure(reason: Int) {
                appendLog("Gagal membuat grup Wi-Fi Direct (kode: $reason). Pastikan Wi-Fi & Lokasi aktif.")
            }
        })
    }

    @SuppressLint("MissingPermission")
    private fun fetchGroupInfoWithRetry(
        manager: WifiP2pManager,
        channel: WifiP2pManager.Channel,
        attempt: Int
    ) {
        if (!_state.value.isRunning) return
        manager.requestGroupInfo(channel) { group ->
            if (group != null && !group.networkName.isNullOrEmpty()) {
                val ssid = group.networkName ?: "-"
                val pass = group.passphrase ?: "-"
                _state.value = _state.value.copy(ssid = ssid, passphrase = pass)
                appendLog("SSID: $ssid | Password: $pass | Proxy: 192.168.49.1:8080")
            } else if (attempt < 10) {
                serviceScope.launch {
                    delay(500)
                    fetchGroupInfoWithRetry(manager, channel, attempt + 1)
                }
            } else {
                appendLog("Grup aktif, tetapi SSID belum terbaca. Coba cek di menu Wi-Fi Direct HP A.")
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopTethering() {
        proxyServer?.stop()
        proxyServer = null

        val manager = p2pManager
        val channel = p2pChannel
        if (manager != null && channel != null) {
            manager.removeGroup(channel, null)
        }

        if (rootApplied) {
            runBlocking {
                withContext(NonCancellable) {
                    val res = RootRouteManager.disableLanBypass()
                    if (res.success) {
                        appendLog("Rute root dibersihkan (pref 11500 & 11501 dihapus).")
                    } else {
                        appendLog("Info pembersihan rute: ${res.output}")
                    }
                    rootApplied = false
                }
            }
        }

        releaseLocks()

        _state.value = _state.value.copy(
            isRunning = false,
            ssid = "-",
            passphrase = "-"
        )
    }

    override fun onDestroy() {
        stopTethering()
        serviceScope.cancel()
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    private fun acquireLocks() {
        try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wm?.createWifiLock(mode, "WifiDirectTether::WifiLock")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {
        }

        try {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
            wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "WifiDirectTether::WakeLock")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {
        }
    }

    private fun releaseLocks() {
        try {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        } catch (_: Exception) {
        }
        wifiLock = null

        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {
        }
        wakeLock = null
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Wi-Fi Direct Tether",
                NotificationManager.IMPORTANCE_LOW
            )
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Wi-Fi Direct Tether Aktif")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_tether)
            .setOngoing(true)
            .build()
    }
}
