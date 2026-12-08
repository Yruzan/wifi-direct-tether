package com.wifidirecttether

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Mengelola aturan routing lokal Wi-Fi Direct (192.168.49.0/24) via root (su).
 * Tidak menyentuh iptables, DNS, atau file sistem permanen.
 * Semua aturan hanya hidup di RAM dan otomatis dihapus saat berhenti atau reboot.
 */
object RootRouteManager {

    private const val P2P_SUBNET = "192.168.49.0/24"

    data class CommandResult(val success: Boolean, val output: String)

    suspend fun enableLanBypass(): CommandResult = runSuCommands(
        listOf(
            "ip rule del pref 11500 2>/dev/null || true",
            "ip rule del pref 11501 2>/dev/null || true",
            "ip rule add pref 11500 iif lo oif p2p0 lookup local_network",
            "ip rule add pref 11501 to $P2P_SUBNET lookup local_network"
        )
    )

    suspend fun disableLanBypass(): CommandResult = runSuCommands(
        listOf(
            "ip rule del pref 11500 2>/dev/null || true",
            "ip rule del pref 11501 2>/dev/null || true"
        )
    )

    private suspend fun runSuCommands(commands: List<String>): CommandResult =
        withContext(Dispatchers.IO) {
            val suBinary = listOf("su", "/system/bin/su", "/system/xbin/su", "/sbin/su", "/vendor/bin/su")
                .firstOrNull { path ->
                    path == "su" || java.io.File(path).exists()
                } ?: "su"
            try {
                val script = commands.joinToString("; ")
                val process = ProcessBuilder(suBinary, "-c", script)
                    .redirectErrorStream(true)
                    .start()
                val output = process.inputStream.bufferedReader().readText().trim()
                val exitCode = process.waitFor()
                CommandResult(exitCode == 0, output)
            } catch (e: Exception) {
                CommandResult(false, e.message ?: "Gagal menjalankan su")
            }
        }
}
