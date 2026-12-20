package com.example.pc.ui

import com.example.pc.*
import com.example.pc.data.*
import com.example.pc.network.*
import com.example.pc.ui.*
import com.example.pc.ui.widgets.*
import com.example.pc.update.UpdateManager

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.content.BroadcastReceiver
import android.content.IntentFilter
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.floatingactionbutton.FloatingActionButton
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import okhttp3.*
import java.util.concurrent.TimeUnit

data class Device(
    val ipAddress: String,
    var pcName: String = "Загрузка...",
    var status: String = "Проверка...",
    var quickStats: String = "CPU: --% | GPU: --%",
    var isOnline: Boolean = false
)

class MainActivity : BaseActivity() {

    private val handler = Handler(Looper.getMainLooper())
    private val uiScope = MainScope()
    private lateinit var devicesRecyclerView: RecyclerView
    private lateinit var fabAdd: FloatingActionButton
    private lateinit var fabSettings: FloatingActionButton

    private lateinit var deviceAdapter: DeviceAdapter
    private val devices = mutableListOf<Device>()
    private lateinit var updateManager: UpdateManager

    private val statsReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (isFinishing || isDestroyed) return
            try {
                if (intent?.action == PCForegroundService.ACTION_STATS_UPDATE) {
                    val ip = intent.getStringExtra("DEVICE_IP") ?: return
                    val authFailed = intent.getBooleanExtra("AUTH_FAILED", false)
                    if (authFailed) {
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) handleAuthRevoked(ip)
                        }
                        return
                    }
                    val isOnline = intent.getBooleanExtra("IS_ONLINE", false)
                    val statsJson = intent.getStringExtra("STATS_JSON")

                    if (statsJson != null) {
                        val stats = gson.fromJson(statsJson, PCStats::class.java)
                        if (stats != null) {
                            updateDeviceStats(ip, stats)
                        }
                    } else {
                        val isUnreachable = intent.getBooleanExtra("SERVER_UNREACHABLE", false)
                        if (isUnreachable) {
                            runOnUiThread {
                                if (isFinishing || isDestroyed) return@runOnUiThread
                                val prefs = getSharedPreferences("PC_STATS_PREFS", Context.MODE_PRIVATE)
                                val isRussian = prefs.getString("APP_LANGUAGE", "RU") == "RU"
                                Toast.makeText(this@MainActivity, if (isRussian) "Сервер $ip недоступен" else "Server $ip is unreachable", Toast.LENGTH_SHORT).show()
                            }
                        }
                        updateDeviceStatusOnly(ip, isOnline)
                    }
                }
            } catch (e: Exception) {
                Log.e("MainActivity", "statsReceiver error", e)
            }
        }
    }

    override fun onAuthFailed() {
        val prefs = getSharedPreferences("PC_STATS_PREFS", Context.MODE_PRIVATE)
        val ip = prefs.getString("SERVER_IP", null)
        if (ip != null) {
            handleAuthRevoked(ip)
        }
    }

    private fun handleAuthRevoked(ip: String) {
        val prefs = getSharedPreferences("PC_STATS_PREFS", Context.MODE_PRIVATE)
        prefs.edit().remove("TOKEN_$ip").apply()
        val savedIpsSet = prefs.getStringSet("DEVICE_IPS", emptySet())?.toMutableSet() ?: mutableSetOf()
        if (savedIpsSet.contains(ip)) {
            savedIpsSet.remove(ip)
            prefs.edit().putStringSet("DEVICE_IPS", savedIpsSet).apply()
        }
        val index = devices.indexOfFirst { it.ipAddress == ip }
        if (index != -1) {
            devices.removeAt(index)
            deviceAdapter.notifyItemRemoved(index)
            saveDevices()
        }
        val isRussian = prefs.getString("APP_LANGUAGE", "RU") == "RU"
        Toast.makeText(this, if (isRussian) "⚠️ Связь с $ip сброшена, устройство и данные удалены" else "⚠️ Connection with $ip revoked, device removed", Toast.LENGTH_LONG).show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        devicesRecyclerView = findViewById(R.id.devicesRecyclerView)
        fabAdd = findViewById(R.id.fab_add)
        fabSettings = findViewById(R.id.fab_settings)

        setupRecyclerView()
        loadDevices()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 101)
        }

        val filter = IntentFilter(PCForegroundService.ACTION_STATS_UPDATE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(statsReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(statsReceiver, filter)
        }

        PCForegroundService.startService(this)
        PCForegroundService.refresh(this)

        fabAdd.setOnClickListener {
            vibrate()
            showAddDeviceDialog()
        }
        
        fabSettings.setOnClickListener {
            vibrate()
            val intent = Intent(this, SettingsActivity::class.java)
            startActivity(intent)
        }
        updateLabels()

        updateManager = UpdateManager(this)
        updateManager.checkOnStart()
    }

    override fun onResume() {
        super.onResume()
        updateLabels()
        if (::updateManager.isInitialized) {
            updateManager.onResume()
        }
        val prefs = getSharedPreferences("PC_STATS_PREFS", Context.MODE_PRIVATE)
        val savedIpsSet = prefs.getStringSet("DEVICE_IPS", emptySet()) ?: emptySet()
        val toRemove = devices.filter { it.ipAddress !in savedIpsSet || prefs.getString("TOKEN_${it.ipAddress}", null) == null }
        if (toRemove.isNotEmpty()) {
            toRemove.forEach { dev ->
                val index = devices.indexOfFirst { it.ipAddress == dev.ipAddress }
                if (index != -1) {
                    devices.removeAt(index)
                    deviceAdapter.notifyItemRemoved(index)
                }
            }
            saveDevices()
        }
    }

    private fun updateLabels() {
        val prefs = getSharedPreferences("PC_STATS_PREFS", Context.MODE_PRIVATE)
        val isRussian = prefs.getString("APP_LANGUAGE", "RU") == "RU"
        findViewById<TextView>(R.id.title)?.text = if (isRussian) "Мои Устройства" else "My Devices"
        
        var changed = false
        devices.forEach { dev ->
            if (!dev.isOnline) {
                val newName = if (isRussian) "Загрузка..." else "Loading..."
                if (dev.pcName != newName && (dev.pcName == "Загрузка..." || dev.pcName == "Loading...")) {
                    dev.pcName = newName
                    changed = true
                }
            }
        }
        if (changed && ::deviceAdapter.isInitialized) {
            deviceAdapter.notifyDataSetChanged()
        }
    }

    private fun updateDeviceStats(ip: String, stats: PCStats) {
        val prefs = getSharedPreferences("PC_STATS_PREFS", Context.MODE_PRIVATE)
        val isRussian = prefs.getString("APP_LANGUAGE", "RU") == "RU"
        val index = devices.indexOfFirst { it.ipAddress == ip }
        if (index != -1) {
            val device = devices[index]
            device.isOnline = true
            device.pcName = stats.pc_name
            device.status = "Online | ${stats.time}"
            device.quickStats = "CPU: ${stats.cpu.usage.toInt()}% | GPU: ${stats.gpu.getOrNull(0)?.load ?: 0}%"
            runOnUiThread {
                deviceAdapter.notifyItemChanged(index)
            }
        }
    }

    private fun updateDeviceStatusOnly(ip: String, isOnline: Boolean) {
        val prefs = getSharedPreferences("PC_STATS_PREFS", Context.MODE_PRIVATE)
        val isRussian = prefs.getString("APP_LANGUAGE", "RU") == "RU"
        val index = devices.indexOfFirst { it.ipAddress == ip }
        if (index != -1) {
            val device = devices[index]
            device.isOnline = isOnline
            if (!isOnline) {
                device.status = "Offline"
                device.pcName = if (isRussian) "Загрузка..." else "Loading..."
                device.quickStats = "CPU: --% | GPU: --%"
            }
            runOnUiThread {
                deviceAdapter.notifyItemChanged(index)
            }
        }
    }

    private fun setupRecyclerView() {
        deviceAdapter = DeviceAdapter(devices,
            onItemClick = { device ->
                vibrate()
                if (device.isOnline) {
                    val intent = Intent(this, DashboardActivity::class.java)
                    intent.putExtra("DEVICE_IP", device.ipAddress)
                    startActivity(intent)
                } else {
                    val isRussian = getSharedPreferences("PC_STATS_PREFS", Context.MODE_PRIVATE).getString("APP_LANGUAGE", "RU") == "RU"
                    Toast.makeText(this, if (isRussian) "Устройство не в сети" else "Device offline", Toast.LENGTH_SHORT).show()
                }
            },
            onItemLongClick = { device ->
                vibrate(20)
                showDeleteDeviceDialog(device)
            },
            onFilesClick = { device ->
                vibrate()
                if (device.isOnline) {
                    val intent = Intent(this, FileManagerActivity::class.java)
                    intent.putExtra("DEVICE_IP", device.ipAddress)
                    startActivity(intent)
                } else {
                    val isRussian = getSharedPreferences("PC_STATS_PREFS", Context.MODE_PRIVATE).getString("APP_LANGUAGE", "RU") == "RU"
                    Toast.makeText(this, if (isRussian) "Устройство не в сети" else "Device offline", Toast.LENGTH_SHORT).show()
                }
            }
        )
        devicesRecyclerView.adapter = deviceAdapter
        devicesRecyclerView.layoutManager = LinearLayoutManager(this)
    }

    private fun showAddDeviceDialog() {
        val prefs = getSharedPreferences("PC_STATS_PREFS", Context.MODE_PRIVATE)
        val isRussian = prefs.getString("APP_LANGUAGE", "RU") == "RU"
        
        val view = layoutInflater.inflate(R.layout.dialog_add_device, null)
        val inputIp = view.findViewById<com.google.android.material.textfield.TextInputEditText>(R.id.inputIp)
        val inputPin = view.findViewById<com.google.android.material.textfield.TextInputEditText>(R.id.inputPin)
        val ipLayout = view.findViewById<com.google.android.material.textfield.TextInputLayout>(R.id.ipInputLayout)
        val pinLayout = view.findViewById<com.google.android.material.textfield.TextInputLayout>(R.id.pinInputLayout)
        val btnScanLan = view.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnScanLan)
        val scanStatusRow = view.findViewById<View>(R.id.scanStatusRow)
        val scanProgress = view.findViewById<View>(R.id.scanProgress)
        val tvScanStatus = view.findViewById<TextView>(R.id.tvScanStatus)

        ipLayout.hint = if (isRussian) "IP (например: 192.168.1.23)" else "IP (e.g. 192.168.1.23)"
        pinLayout.hint = if (isRussian) "PIN-код (6 цифр)" else "PIN code (6 digits)"
        btnScanLan.text = if (isRussian) "Найти в сети" else "Scan LAN"

        btnScanLan.setOnClickListener {
            vibrate()
            btnScanLan.isEnabled = false
            scanStatusRow.visibility = View.VISIBLE
            scanProgress.visibility = View.VISIBLE
            tvScanStatus.text = if (isRussian) "Поиск PC Pulse в сети..." else "Scanning LAN for PC Pulse..."

            uiScope.launch {
                val found = UdpDiscoveryHelper.discoverServers(timeoutMs = 2000L)
                btnScanLan.isEnabled = true
                scanProgress.visibility = View.GONE

                when {
                    found.isEmpty() -> {
                        tvScanStatus.text = if (isRussian) "Сервер PC Pulse не найден в локальной сети" else "No PC Pulse server found on LAN"
                    }
                    found.size == 1 -> {
                        val srv = found.first()
                        inputIp.setText(srv.ip)
                        inputPin.requestFocus()
                        val ver = if (srv.version.isNotBlank()) " v${srv.version}" else ""
                        tvScanStatus.text = if (isRussian) "Найден: ${srv.name} (${srv.ip})$ver" else "Found: ${srv.name} (${srv.ip})$ver"
                    }
                    else -> {
                        tvScanStatus.text = if (isRussian) "Найдено ПК: ${found.size}" else "Found PCs: ${found.size}"
                        val labels = found.map { "${it.name} (${it.ip})" }.toTypedArray()
                        com.google.android.material.dialog.MaterialAlertDialogBuilder(this@MainActivity)
                            .setTitle(if (isRussian) "Выберите ПК" else "Select PC")
                            .setItems(labels) { _, which ->
                                val srv = found[which]
                                inputIp.setText(srv.ip)
                                inputPin.requestFocus()
                                tvScanStatus.text = if (isRussian) "Выбран: ${srv.name} (${srv.ip})" else "Selected: ${srv.name} (${srv.ip})"
                            }
                            .show()
                    }
                }
            }
        }

        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle(if (isRussian) "Добавить устройство" else "Add Device")
            .setView(view)
            .setPositiveButton(if (isRussian) "Подключить" else "Connect") { _, _ ->
                vibrate()
                val ip = inputIp.text.toString().trim()
                val pin = inputPin.text.toString().trim()
                
                if (ip.isEmpty() || pin.isEmpty()) {
                    Toast.makeText(this, 
                        if (isRussian) "Введите IP и PIN-код" else "Enter IP and PIN code", 
                        Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                
                if (devices.any { it.ipAddress == ip }) {
                    Toast.makeText(this, 
                        if (isRussian) "Устройство уже добавлено" else "Device already added", 
                        Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                
                val ipRegex = Regex("^((25[0-5]|(2[0-4]|1\\d|[1-9]|)\\d)\\.?\\b){4}$")
                if (!ipRegex.matches(ip)) {
                    Toast.makeText(this,
                        if (isRussian) "�������� ������ IP" else "Invalid IP format",
                        Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                
                val repo = PCRepositoryImpl()
                repo.pairDevice(ip, pin,
                    onSuccess = { token ->
                        runOnUiThread {
                            prefs.edit().putString("TOKEN_$ip", token).apply()
                            
                            val newDevice = Device(ip, pcName = if (isRussian) "��������..." else "Loading...")
                            devices.add(newDevice)
                            deviceAdapter.notifyItemInserted(devices.size - 1)
                            saveDevices()
                            
                            Toast.makeText(this, 
                                if (isRussian) "���������� ����������!" else "Device connected!", 
                                Toast.LENGTH_SHORT).show()
                        }
                    },
                    onError = { errorMsg ->
                        runOnUiThread {
                            Toast.makeText(this, 
                                errorMsg, 
                                Toast.LENGTH_SHORT).show()
                        }
                    }
                )
        }
        .setNegativeButton(if (isRussian) "Отмена" else "Cancel", null)
        .show()
    }

    private fun showDeleteDeviceDialog(device: Device) {
        val prefs = getSharedPreferences("PC_STATS_PREFS", Context.MODE_PRIVATE)
        val isRussian = prefs.getString("APP_LANGUAGE", "RU") == "RU"
        
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle(if (isRussian) "Удалить устройство?" else "Delete device?")
            .setMessage(if (isRussian) "Вы уверены?" else "Are you sure?")
            .setPositiveButton(if (isRussian) "Удалить" else "Delete") { _, _ ->
                vibrate()
                val index = devices.indexOf(device)
                if (index != -1) {
                    prefs.edit().remove("TOKEN_${device.ipAddress}").apply()
                    
                    devices.removeAt(index)
                    deviceAdapter.notifyItemRemoved(index)
                    saveDevices()
                }
            }
            .setNegativeButton(if (isRussian) "Отмена" else "Cancel", null)
            .show()
    }

    private fun saveDevices() {
        val prefs = getSharedPreferences("PC_STATS_PREFS", Context.MODE_PRIVATE)
        prefs.edit().putStringSet("DEVICE_IPS", devices.map { it.ipAddress }.toSet()).apply()
        PCForegroundService.startService(this)
    }

    private fun loadDevices() {
        val prefs = getSharedPreferences("PC_STATS_PREFS", Context.MODE_PRIVATE)
        val isRussian = prefs.getString("APP_LANGUAGE", "RU") == "RU"
        val ipSet = prefs.getStringSet("DEVICE_IPS", emptySet()) ?: emptySet()
        devices.clear()
        ipSet.forEach { devices.add(Device(it, pcName = if (isRussian) "Загрузка..." else "Loading...")) }
        deviceAdapter.notifyDataSetChanged()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (::updateManager.isInitialized) {
            updateManager.release()
        }
        uiScope.cancel()
        try {
            unregisterReceiver(statsReceiver)
        } catch (e: Exception) {
            // бывает если activity убили раньше чем зарегали
        }
    }
}

class DeviceAdapter(
    private val devices: List<Device>,
    private val onItemClick: (Device) -> Unit,
    private val onItemLongClick: (Device) -> Unit,
    private val onFilesClick: (Device) -> Unit
) : RecyclerView.Adapter<DeviceAdapter.DeviceViewHolder>() {
    class DeviceViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val deviceName: TextView = view.findViewById(R.id.deviceName)
        val deviceStatus: TextView = view.findViewById(R.id.deviceStatus)
        val quickStats: TextView = view.findViewById(R.id.quickStats)
        val btnFiles: View = view.findViewById(R.id.btnFiles)
    }
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): DeviceViewHolder {
        return DeviceViewHolder(LayoutInflater.from(parent.context).inflate(R.layout.item_device, parent, false))
    }
    override fun onBindViewHolder(holder: DeviceViewHolder, position: Int) {
        val device = devices[position]
        holder.deviceName.text = device.pcName
        holder.deviceStatus.text = device.status
        holder.quickStats.text = device.quickStats
        holder.itemView.setOnClickListener { onItemClick(device) }
        holder.itemView.setOnLongClickListener { onItemLongClick(device); true }
        holder.btnFiles.setOnClickListener { onFilesClick(device) }
    }
    override fun getItemCount() = devices.size
}



