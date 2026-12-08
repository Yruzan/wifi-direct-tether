package com.wifidirecttether

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.wifidirecttether.databinding.ActivityMainBinding
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val denied = results.filterValues { !it }.keys
        if (denied.isEmpty()) {
            startTetherService()
        } else {
            TetherService.appendLog("Izin ditolak: ${denied.joinToString()}")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.btnStart.setOnClickListener {
            if (hasRequiredPermissions()) {
                startTetherService()
            } else {
                requestRequiredPermissions()
            }
        }

        binding.btnStop.setOnClickListener {
            val intent = Intent(this, TetherService::class.java).apply {
                action = TetherService.ACTION_STOP
            }
            startService(intent)
        }

        binding.btnResetRoute.setOnClickListener {
            lifecycleScope.launch {
                val res = RootRouteManager.disableLanBypass()
                if (res.success) {
                    TetherService.appendLog("Rute root (pref 11500 & 11501) bersih.")
                } else {
                    TetherService.appendLog("Reset rute gagal: ${res.output}")
                }
            }
        }

        lifecycleScope.launch {
            TetherService.state.collect { st ->
                binding.tvStatus.text = if (st.isRunning) "Status: Aktif" else "Status: Nonaktif"
                binding.tvSsid.text = "SSID Wi-Fi Direct: ${st.ssid}"
                binding.tvPass.text = "Password: ${st.passphrase}"
                binding.btnStart.isEnabled = !st.isRunning
                binding.btnStop.isEnabled = st.isRunning
                binding.switchRootBypass.isEnabled = !st.isRunning
                binding.tvLogs.text = st.logs.joinToString("\n")
            }
        }
    }

    private fun startTetherService() {
        val intent = Intent(this, TetherService::class.java).apply {
            action = TetherService.ACTION_START
            putExtra(TetherService.EXTRA_USE_ROOT, binding.switchRootBypass.isChecked)
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun requiredPermissions(): Array<String> {
        val list = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            list += Manifest.permission.NEARBY_WIFI_DEVICES
            list += Manifest.permission.POST_NOTIFICATIONS
        } else {
            list += Manifest.permission.ACCESS_FINE_LOCATION
        }
        return list.toTypedArray()
    }

    private fun hasRequiredPermissions(): Boolean {
        return requiredPermissions().all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun requestRequiredPermissions() {
        permissionLauncher.launch(requiredPermissions())
    }
}
