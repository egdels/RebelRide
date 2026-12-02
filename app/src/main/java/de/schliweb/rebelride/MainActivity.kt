package de.schliweb.rebelride

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.os.*
import android.view.View
import android.view.WindowManager
import android.widget.*
import androidx.annotation.RequiresPermission
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import java.util.*

/**
 * MainActivity serves as the entry point of the Android application, responsible for
 * managing the user interface and Bluetooth GATT communication for interacting with a scooter.
 * It includes functionality to wake up, unlock, and lock the scooter using specific Bluetooth commands.
 *
 * This activity implements the logic for performing BLE operations such as
 * connecting to a remote Bluetooth device, discovering services, and sending commands
 * to a BLE characteristic.
 *
 * Key Functionalities:
 * - User inputs the MAC address and password for communication with the scooter.
 * - Provides options through buttons to unlock, lock, and wake up the scooter.
 * - Manages Bluetooth permissions dynamically for successful connections.
 * - Handles BLE service discovery, characteristic write operations, and notifications.
 *
 * Permissions:
 * The activity requires `BLUETOOTH_CONNECT` permission to create and manage GATT connections.
 * If not granted, it dynamically requests the required permission from the user.
 */
class MainActivity : AppCompatActivity() {
    // UUIDs for the BLE service and characteristics
    private val SERVICE_UUID = UUID.fromString("00002c00-0000-1000-8000-00805f9b34fb")
    private val CHAR_WRITE_UUID = UUID.fromString("00002c01-0000-1000-8000-00805f9b34fb")
    private val CHAR_NOTIFY_UUID = UUID.fromString("00002c03-0000-1000-8000-00805f9b34fb")
    private val CCCD_UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    private lateinit var logView: TextView
    private lateinit var editMac: EditText
    private lateinit var editPass: EditText
    private lateinit var listDevices: ListView
    private lateinit var btnScan: Button
    private lateinit var btnToggleLog: MaterialButton
    private lateinit var devicesSection: View
    private lateinit var txtStatus: TextView
    private lateinit var statusDot: View
    private lateinit var progressStatus: View

    // Kind of the status shown at the top of the screen
    private enum class StatusKind { IDLE, BUSY, SUCCESS, ERROR }
    @Volatile
    private var statusKind = StatusKind.IDLE

    private var isScanning = false
    private var isLogVisible = false
    private val discoveredDevices = mutableListOf<BluetoothDevice>()
    private lateinit var deviceAdapter: ArrayAdapter<String>
    private lateinit var bluetoothAdapter: BluetoothAdapter

    // Scan timeout (20 seconds)
    private val SCAN_PERIOD: Long = 20000

    // Map to store device addresses and names
    private val deviceMap = mutableMapOf<String, BluetoothDevice>()

    // SharedPreferences for saving user inputs
    private lateinit var sharedPreferences: SharedPreferences

    // Keys for SharedPreferences
    private val PREFS_NAME = "RebelRidePrefs"
    private val KEY_MAC_ADDRESS = "mac_address"
    private val KEY_PASSWORD = "password"

    // Operation types for the scooter
    private enum class ScooterOperation(val command: String, val param: String) {
        WAKE_UP("AT+OKSCT=OKAIYLBT,0,2,2,2,2,0000$", ""),
        LOCK("AT+BKSCT=", ",1$"),
        UNLOCK("AT+BKSCT=", ",0$")
    }

    // Request code for scanning permissions
    private val PERMISSION_REQUEST_CODE_SCAN = 2

    // GATT Connection Management
    private var bluetoothGatt: BluetoothGatt? = null
    private var connectionState = ConnectionState.DISCONNECTED
    private val operationQueue = mutableListOf<PendingOperation>()
    private var isOperationInProgress = false

    // Connection states
    private enum class ConnectionState {
        DISCONNECTED,
        SEARCHING,
        CONNECTING,
        CONNECTED,
        DISCONNECTING
    }

    // Pending operation data class
    private data class PendingOperation(
        val mac: String,
        val operation: ScooterOperation,
        val password: String = ""
    )

    // Timeout for the whole operation (connect + discovery + write + response)
    private val OPERATION_TIMEOUT = 15000L // 15 seconds
    private var connectionTimeoutHandler: Handler? = null

    // Handler used to serialize all connection state changes on the main thread
    private val mainHandler = Handler(Looper.getMainLooper())

    // Retry handling for unstable BLE connections (e.g. GATT error 133)
    private var retryCount = 0
    private val MAX_RETRIES = 3
    private val RETRY_DELAY = 600L // ms
    private val QUEUE_DELAY = 500L // ms, give the BLE stack time to settle after close()

    // Targeted search for the scooter before connecting. Connecting to a device
    // that was seen in a scan is far more reliable than connecting to a bare MAC
    // address, and it lets us tell "scooter not in range" apart from a GATT error.
    private val SEARCH_TIMEOUT = 8000L // ms

    // How long to wait for the scooter to confirm enabling notifications
    // before the command is sent anyway
    private val CCCD_CONFIRM_TIMEOUT = 1500L // ms
    private var searchCallback: ScanCallback? = null
    private var searchTimeoutRunnable: Runnable? = null

    // Devices found by a targeted search in this session (MAC -> device)
    private val knownDevices = mutableMapOf<String, BluetoothDevice>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Keep screen on while app is running
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        setContentView(R.layout.activity_main)

        // Initialize UI components
        editMac = findViewById(R.id.editMac)
        editPass = findViewById(R.id.editPass)
        val btnUnlock = findViewById<Button>(R.id.btnUnlock)
        val btnLock = findViewById<Button>(R.id.btnLock)
        logView = findViewById(R.id.txtLog)
        btnScan = findViewById(R.id.btnScan)
        listDevices = findViewById(R.id.listDevices)
        btnToggleLog = findViewById(R.id.btnToggleLog)
        devicesSection = findViewById(R.id.devicesSection)
        txtStatus = findViewById(R.id.txtStatus)
        statusDot = findViewById(R.id.statusDot)
        progressStatus = findViewById(R.id.progressStatus)

        // Initialize SharedPreferences
        sharedPreferences = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        // Load saved values
        loadSavedValues()

        // Set up log toggle button
        btnToggleLog.setOnClickListener {
            toggleLogVisibility()
        }

        // Log is hidden initially (see layout)

        // Initialize Bluetooth adapter
        val btManager = getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        if (btManager != null) {
            bluetoothAdapter = btManager.adapter
        }

        // Initialize device adapter
        deviceAdapter = ArrayAdapter(this, R.layout.item_device, mutableListOf<String>())
        listDevices.adapter = deviceAdapter

        // Set up scan button click listener
        btnScan.setOnClickListener {
            if (!isScanning) {
                clearLog()
                startScan()
            } else {
                stopScan()
            }
        }

        // Set up device selection listener
        listDevices.setOnItemClickListener { _, _, position, _ ->
            val deviceInfo = deviceAdapter.getItem(position) ?: return@setOnItemClickListener
            val macAddress = deviceInfo.substringAfterLast("(").substringBefore(")")
            editMac.setText(macAddress)
            // Save the MAC address (keep existing password)
            val currentPassword = editPass.text.toString().trim()
            saveValues(macAddress, currentPassword)
            log("Selected device: $deviceInfo")
            // The list is only needed for picking the scooter
            if (isScanning) {
                stopScan()
            }
            devicesSection.visibility = View.GONE
            setStatus(getString(R.string.status_device_selected), StatusKind.IDLE)
        }

        btnUnlock.setOnClickListener {
            clearLog()
            val mac = editMac.text.toString().trim()
            val pass = editPass.text.toString().trim()
            if (mac.isEmpty() || pass.isEmpty()) {
                toast(getString(R.string.insert_mac_and_password))
                return@setOnClickListener
            }
            // Save values
            saveValues(mac, pass)
            unlockScooter(mac, pass)
        }
        btnLock.setOnClickListener {
            clearLog()
            val mac = editMac.text.toString().trim()
            val pass = editPass.text.toString().trim()
            if (mac.isEmpty() || pass.isEmpty()) {
                toast(getString(R.string.insert_mac_and_password))
                return@setOnClickListener
            }
            // Save values
            saveValues(mac, pass)
            lockScooter(mac, pass)
        }

        val btnWakeUp = findViewById<Button>(R.id.btnWakeUp)
        btnWakeUp.setOnClickListener {
            clearLog()
            val mac = editMac.text.toString().trim()
            val pass = editPass.text.toString().trim()
            if (mac.isEmpty()) {
                toast(getString(R.string.insert_mac))
                return@setOnClickListener
            }
            // Save values (also save password if provided)
            saveValues(mac, pass)

            // Disable the button
            btnWakeUp.isEnabled = false
            // Add visual feedback
            btnWakeUp.alpha = 0.5f
            log("Wake Up button disabled for 30 seconds")

            wakeUpScooter(mac)

            // Re-enable the button after 30 seconds
            Handler(Looper.getMainLooper()).postDelayed({
                btnWakeUp.isEnabled = true
                btnWakeUp.alpha = 1.0f
                log("Wake Up button enabled")
            }, 30000) // 30 seconds
        }
    }


    /**
     * Wake up the scooter
     * @param mac MAC address of the scooter
     */
    private fun wakeUpScooter(mac: String) {
        connectToDevice(mac, ScooterOperation.WAKE_UP, "")
    }

    /**
     * Lock the scooter
     * @param mac MAC address of the scooter
     * @param passwd Password for the scooter
     */
    private fun lockScooter(mac: String, passwd: String) {
        connectToDevice(mac, ScooterOperation.LOCK, passwd)
    }

    /**
     * Unlock the scooter
     * @param mac MAC address of the scooter
     * @param passwd Password for the scooter
     */
    private fun unlockScooter(mac: String, passwd: String) {
        connectToDevice(mac, ScooterOperation.UNLOCK, passwd)
    }

    /**
     * Cleanup resources when activity is destroyed
     */
    override fun onDestroy() {
        super.onDestroy()

        // Stop a running targeted search and clean up GATT connection
        stopDeviceSearch()
        closeGattConnection()

        // Clear operation queue
        operationQueue.clear()

        // Cancel any pending timeouts
        connectionTimeoutHandler?.removeCallbacksAndMessages(null)

        log("Activity destroyed, resources cleaned up")
    }

    /**
     * Handle activity pause - disconnect if connected
     */
    override fun onPause() {
        super.onPause()

        // Optionally disconnect when app goes to background
        // Uncomment if you want to always disconnect when app is paused
        // if (connectionState == ConnectionState.CONNECTED) {
        //     disconnectDevice()
        // }
    }

    /**
     * Clear the log view
     */
    private fun clearLog() {
        runOnUiThread { logView.text = "" }
    }

    /**
     * Log a message to the UI
     * @param msg The message to log
     */
    private fun log(msg: String) {
        // Mirror the log to logcat (tag "RebelRide") so it can be read via adb.
        // The scooter password is masked there.
        android.util.Log.d("RebelRide", msg.replace(Regex("AT\\+BKSCT=[^,]*"), "AT+BKSCT=***"))
        runOnUiThread { logView.append("$msg\n") }
    }

    /**
     * Show a toast message
     * @param msg The message to display
     */
    private fun toast(msg: String) = runOnUiThread {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    /**
     * Toggle the visibility of the log area
     */
    private fun toggleLogVisibility() {
        isLogVisible = !isLogVisible

        // Update the log visibility
        logView.visibility = if (isLogVisible) View.VISIBLE else View.GONE

        // Update the toggle button
        btnToggleLog.setText(if (isLogVisible) R.string.hide_log else R.string.show_log)
        btnToggleLog.setIconResource(if (isLogVisible) R.drawable.ic_expand_less else R.drawable.ic_expand_more)
    }

    /**
     * Show the current state at the top of the screen
     * @param text Short, user-readable status
     * @param kind Determines the indicator color and whether the progress bar is shown
     */
    private fun setStatus(text: String, kind: StatusKind) {
        statusKind = kind
        runOnUiThread {
            txtStatus.text = text
            progressStatus.visibility = if (kind == StatusKind.BUSY) View.VISIBLE else View.INVISIBLE
            val colorRes = when (kind) {
                StatusKind.IDLE -> R.color.status_idle
                StatusKind.BUSY -> R.color.status_busy
                StatusKind.SUCCESS -> R.color.status_success
                StatusKind.ERROR -> R.color.status_error
            }
            statusDot.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, colorRes))
        }
    }

    /**
     * User-readable name of an operation
     */
    private fun operationLabel(operation: ScooterOperation): String = getString(
        when (operation) {
            ScooterOperation.WAKE_UP -> R.string.wake_up
            ScooterOperation.LOCK -> R.string.lock
            ScooterOperation.UNLOCK -> R.string.unlock
        }
    )

    /**
     * Save MAC address and password to SharedPreferences
     */
    private fun saveValues(mac: String, password: String) {
        sharedPreferences.edit().apply {
            putString(KEY_MAC_ADDRESS, mac)
            putString(KEY_PASSWORD, password)
            apply()
        }
    }

    /**
     * Load saved MAC address and password from SharedPreferences
     */
    private fun loadSavedValues() {
        val savedMac = sharedPreferences.getString(KEY_MAC_ADDRESS, "")
        val savedPassword = sharedPreferences.getString(KEY_PASSWORD, "")

        if (!savedMac.isNullOrEmpty()) {
            editMac.setText(savedMac)
        }

        if (!savedPassword.isNullOrEmpty()) {
            editPass.setText(savedPassword)
        }
    }

    /**
     * Handle permission request results
     */
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)

        if (requestCode == PERMISSION_REQUEST_CODE_SCAN) {
            // Check if all required permissions are granted
            if (grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }) {
                log("Alle Berechtigungen erteilt. Starte Scan...")
                // Start scanning now that we have permissions
                startScan()
            } else {
                log("Einige Berechtigungen wurden verweigert. Scanning nicht möglich.")
                toast("Berechtigungen für Bluetooth-Scan werden benötigt.")
            }
        }
    }

    /**
     * Start scanning for nearby Bluetooth devices
     */
    private fun startScan() {
        val permissionsToRequest = mutableListOf<String>()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // Android 12+: BLUETOOTH_SCAN (declared with neverForLocation) is sufficient
            if (ActivityCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED) {
                permissionsToRequest.add(Manifest.permission.BLUETOOTH_SCAN)
            }
        } else {
            // Pre-Android 12: location permission is required for BLE scanning
            if (ActivityCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                permissionsToRequest.add(Manifest.permission.ACCESS_FINE_LOCATION)
            }
        }

        if (permissionsToRequest.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, permissionsToRequest.toTypedArray(), PERMISSION_REQUEST_CODE_SCAN)
            log("Erforderliche Berechtigungen werden angefordert: ${permissionsToRequest.joinToString(", ")}")
            return
        }

        // Never scan while a connection is active - it destabilizes the BLE stack
        if (connectionState != ConnectionState.DISCONNECTED) {
            log("Scan nicht möglich: Verbindung aktiv.")
            toast("Bitte warten, Verbindung aktiv.")
            return
        }

        // Clear previous results
        deviceMap.clear()
        deviceAdapter.clear()
        deviceAdapter.notifyDataSetChanged()

        log("Scanning for devices...")
        btnScan.setText(R.string.stop_scan)
        devicesSection.visibility = View.VISIBLE
        isScanning = true

        // Start scan with low-latency settings for fast device discovery
        val scanSettings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        val scanner = bluetoothAdapter.bluetoothLeScanner
        scanner?.startScan(null, scanSettings, scanCallback)

        // Set a timeout to stop scanning after SCAN_PERIOD
        Handler(Looper.getMainLooper()).postDelayed({
            if (isScanning) {
                stopScan()
            }
        }, SCAN_PERIOD)
    }

    /**
     * Stop scanning for nearby Bluetooth devices
     */
    private fun stopScan() {
        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED) {
            return
        }

        val scanner = bluetoothAdapter.bluetoothLeScanner
        scanner?.stopScan(scanCallback)

        btnScan.setText(R.string.scan)
        isScanning = false
        if (deviceMap.isEmpty()) {
            devicesSection.visibility = View.GONE
        }
        log("Scan stopped. Found ${deviceMap.size} devices.")
    }

    /**
     * Callback for Bluetooth LE scan results
     */
    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val device = result.device
            val deviceAddress = device.address
            val deviceName = if (ActivityCompat.checkSelfPermission(this@MainActivity, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED) {
                device.name ?: getString(R.string.unknown_device)
            } else {
                getString(R.string.unknown_device)
            }

            // Only add the device if it's not already in the list
            if (!deviceMap.containsKey(deviceAddress)) {
                deviceMap[deviceAddress] = device
                val displayName = "$deviceName ($deviceAddress)"

                runOnUiThread {
                    deviceAdapter.add(displayName)
                    deviceAdapter.notifyDataSetChanged()
                    log("Found device: $displayName")
                }
            }
        }

        override fun onScanFailed(errorCode: Int) {
            log("Scan failed with error code: $errorCode")
            isScanning = false
            btnScan.setText(R.string.scan)
            devicesSection.visibility = View.GONE
        }
    }



    /**
     * GATT connection management
     *
     * All state changes are serialized on the main thread (mainHandler) to avoid
     * race conditions between GATT binder callbacks and UI thread.
     */

    /**
     * Connect to a device with proper connection management.
     * Queues the operation if a connection is already in progress.
     * @param mac MAC address of the device
     * @param operation The operation to perform after connection
     * @param password Password for the operation (if needed)
     */
    private fun connectToDevice(mac: String, operation: ScooterOperation, password: String = "") {
        mainHandler.post {
            // Bluetooth must be available and switched on
            if (!::bluetoothAdapter.isInitialized) {
                log("Bluetooth Adapter nicht verfügbar!")
                toast("Bluetooth nicht verfügbar!")
                setStatus(getString(R.string.status_bluetooth_off), StatusKind.ERROR)
                return@post
            }
            if (!bluetoothAdapter.isEnabled) {
                log("Bluetooth ist deaktiviert!")
                toast("Bitte Bluetooth einschalten.")
                setStatus(getString(R.string.status_bluetooth_off), StatusKind.ERROR)
                return@post
            }

            // Android only accepts upper-case MAC addresses
            val address = mac.uppercase(Locale.ROOT)
            if (!BluetoothAdapter.checkBluetoothAddress(address)) {
                log("Ungültige MAC-Adresse: $mac")
                toast("Ungültige MAC-Adresse!")
                setStatus(getString(R.string.status_invalid_mac), StatusKind.ERROR)
                return@post
            }

            // Never scan and connect at the same time - it destabilizes the BLE stack
            if (isScanning) {
                stopScan()
            }

            // Check if already searching, connected or connecting
            if (connectionState != ConnectionState.DISCONNECTED) {
                // Add to queue if busy
                operationQueue.add(PendingOperation(address, operation, password))
                log("Operation queued. Current state: $connectionState")
                return@post
            }

            // Check permissions for connecting and for the targeted search
            val missingPermissions = mutableListOf<String>()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (ActivityCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                    missingPermissions.add(Manifest.permission.BLUETOOTH_CONNECT)
                }
                if (ActivityCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED) {
                    missingPermissions.add(Manifest.permission.BLUETOOTH_SCAN)
                }
            } else if (ActivityCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                missingPermissions.add(Manifest.permission.ACCESS_FINE_LOCATION)
            }
            if (missingPermissions.isNotEmpty()) {
                ActivityCompat.requestPermissions(this, missingPermissions.toTypedArray(), 1)
                log("Berechtigungen werden angefordert, bitte danach erneut versuchen.")
                return@post
            }

            retryCount = 0

            // Reuse a device that was already seen in a scan; otherwise search for it first
            val knownDevice = knownDevices[address] ?: deviceMap[address]
            if (knownDevice != null) {
                startConnectionAttempt(knownDevice, operation, password)
            } else {
                startDeviceSearch(address, operation, password)
            }
        }
    }

    /**
     * Search for the scooter with a scan filtered on its MAC address and
     * connect as soon as it is seen. Reports clearly if it is not in range.
     */
    private fun startDeviceSearch(address: String, operation: ScooterOperation, password: String) {
        val scanner = bluetoothAdapter.bluetoothLeScanner
        if (scanner == null) {
            log("BLE-Scanner nicht verfügbar, verbinde direkt...")
            connectDirectly(address, operation, password)
            return
        }

        connectionState = ConnectionState.SEARCHING
        setStatus(getString(R.string.status_searching), StatusKind.BUSY)
        log("Suche Roller $address ...")

        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                mainHandler.post {
                    // Ignore late results of a search that was already finished
                    if (searchCallback !== this) return@post
                    stopDeviceSearch()
                    knownDevices[address] = result.device
                    log("Roller gefunden (Signal: ${result.rssi} dBm).")
                    connectionState = ConnectionState.DISCONNECTED
                    startConnectionAttempt(result.device, operation, password)
                }
            }

            override fun onScanFailed(errorCode: Int) {
                mainHandler.post {
                    if (searchCallback !== this) return@post
                    stopDeviceSearch()
                    log("Suche fehlgeschlagen (Fehler $errorCode), verbinde direkt...")
                    connectionState = ConnectionState.DISCONNECTED
                    connectDirectly(address, operation, password)
                }
            }
        }
        searchCallback = callback

        val filters = listOf(ScanFilter.Builder().setDeviceAddress(address).build())
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        try {
            scanner.startScan(filters, settings, callback)
        } catch (e: SecurityException) {
            searchCallback = null
            connectionState = ConnectionState.DISCONNECTED
            log("Fehlende Berechtigung für die Suche, verbinde direkt...")
            connectDirectly(address, operation, password)
            return
        }

        val timeout = Runnable {
            if (searchCallback !== callback) return@Runnable
            stopDeviceSearch()
            connectionState = ConnectionState.DISCONNECTED
            log("Roller nicht gefunden. Ist er in Reichweite und eingeschaltet?")
            setStatus(getString(R.string.status_not_found), StatusKind.ERROR)
            mainHandler.postDelayed({ processNextOperation() }, QUEUE_DELAY)
        }
        searchTimeoutRunnable = timeout
        mainHandler.postDelayed(timeout, SEARCH_TIMEOUT)
    }

    /**
     * Stop a running targeted search (does not change the connection state)
     */
    private fun stopDeviceSearch() {
        searchTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        searchTimeoutRunnable = null
        val callback = searchCallback ?: return
        searchCallback = null
        try {
            bluetoothAdapter.bluetoothLeScanner?.stopScan(callback)
        } catch (e: SecurityException) {
            // ignore
        }
    }

    /**
     * Fallback when searching is not possible: connect to the bare MAC address
     */
    private fun connectDirectly(address: String, operation: ScooterOperation, password: String) {
        val device = try {
            bluetoothAdapter.getRemoteDevice(address)
        } catch (e: IllegalArgumentException) {
            log("Ungültige MAC-Adresse: $address")
            toast("Ungültige MAC-Adresse!")
            return
        }
        startConnectionAttempt(device, operation, password)
    }

    /**
     * Start a single connection attempt (also used for retries)
     */
    private fun startConnectionAttempt(device: BluetoothDevice, operation: ScooterOperation, password: String) {
        // Check permissions
        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.BLUETOOTH_CONNECT), 1)
            log("Permission BLUETOOTH_CONNECT wird angefordert.")
            return
        }

        // Update state and start connection
        connectionState = ConnectionState.CONNECTING
        isOperationInProgress = true
        setStatus(
            if (retryCount == 0) getString(R.string.status_connecting)
            else getString(R.string.status_connecting_retry, retryCount + 1, MAX_RETRIES + 1),
            StatusKind.BUSY
        )

        // Timeout covers the whole operation (connect, discovery, write, response)
        startOperationTimeout()

        // TRANSPORT_LE avoids accidental BR/EDR connections on dual-mode devices,
        // one of the most common causes of GATT error 133
        bluetoothGatt = device.connectGatt(
            this,
            false,
            createImprovedGattCallback(device, operation, password),
            BluetoothDevice.TRANSPORT_LE
        )
        log("Verbindungsversuch gestartet (Versuch ${retryCount + 1}/${MAX_RETRIES + 1})...")
    }

    /**
     * Forget a device after a failed operation, so the next attempt searches for it again
     */
    private fun forgetDevice(address: String) {
        knownDevices.remove(address)
        deviceMap.remove(address)
    }

    /**
     * Disconnect from the current device
     */
    private fun disconnectDevice() {
        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            return
        }

        bluetoothGatt?.let { gatt ->
            connectionState = ConnectionState.DISCONNECTING
            gatt.disconnect()
        }
    }

    /**
     * Close GATT connection and cleanup resources
     */
    private fun closeGattConnection() {
        connectionTimeoutHandler?.removeCallbacksAndMessages(null)
        try {
            bluetoothGatt?.close()
        } catch (e: SecurityException) {
            log("Fehlende Berechtigung beim Schließen der Verbindung")
        }
        bluetoothGatt = null
        connectionState = ConnectionState.DISCONNECTED
        isOperationInProgress = false

        // The connection ended while we were still waiting for the scooter
        if (statusKind == StatusKind.BUSY) {
            setStatus(getString(R.string.status_no_answer), StatusKind.ERROR)
        }

        // Process next operation in queue with a small delay so the
        // BLE stack has time to settle after close()
        mainHandler.postDelayed({ processNextOperation() }, QUEUE_DELAY)
    }

    /**
     * Process the next operation in the queue
     */
    private fun processNextOperation() {
        if (operationQueue.isNotEmpty() && connectionState == ConnectionState.DISCONNECTED) {
            val nextOperation = operationQueue.removeAt(0)
            log("Processing queued operation: ${nextOperation.operation}")
            connectToDevice(nextOperation.mac, nextOperation.operation, nextOperation.password)
        }
    }

    /**
     * Start the operation timeout handler. The timeout covers the whole
     * operation: connect, service discovery, writes and the response.
     */
    private fun startOperationTimeout() {
        connectionTimeoutHandler?.removeCallbacksAndMessages(null)
        connectionTimeoutHandler = Handler(Looper.getMainLooper())
        connectionTimeoutHandler?.postDelayed({
            if (connectionState != ConnectionState.DISCONNECTED) {
                log("Operations-Timeout erreicht!")
                bluetoothGatt?.device?.address?.let { forgetDevice(it) }
                setStatus(getString(R.string.status_timeout), StatusKind.ERROR)
                closeGattConnection()
            }
        }, OPERATION_TIMEOUT)
    }

    /**
     * Version-aware characteristic write.
     * On Android 13+ the new API with explicit payload is used, because the
     * deprecated characteristic.value based write is unreliable there.
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    private fun writeValue(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, bytes: ByteArray): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeCharacteristic(
                characteristic,
                bytes,
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            ) == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            characteristic.value = bytes
            @Suppress("DEPRECATION")
            gatt.writeCharacteristic(characteristic)
        }
    }

    /**
     * Version-aware descriptor write (used to enable notifications via CCCD)
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    private fun writeDescriptorValue(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, bytes: ByteArray): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeDescriptor(descriptor, bytes) == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            descriptor.value = bytes
            @Suppress("DEPRECATION")
            gatt.writeDescriptor(descriptor)
        }
    }

    /**
     * Creates an improved GATT callback with proper write sequencing,
     * CCCD-based notification enabling, retries and error handling.
     */
    private fun createImprovedGattCallback(device: BluetoothDevice, operation: ScooterOperation, password: String): BluetoothGattCallback {
        return object : BluetoothGattCallback() {
            // Command payload, prepared once
            private val commandBytes: ByteArray = when (operation) {
                ScooterOperation.WAKE_UP -> operation.command
                ScooterOperation.LOCK, ScooterOperation.UNLOCK -> operation.command + password + operation.param
            }.toByteArray(Charsets.UTF_8)
            private val terminatorBytes: ByteArray = "\r\n".toByteArray(Charsets.UTF_8)

            private var writeCharacteristic: BluetoothGattCharacteristic? = null
            @Volatile
            private var commandSent = false
            private var terminatorSent = false
            private var responseReceived = false

            @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
            override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                if (ActivityCompat.checkSelfPermission(this@MainActivity, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                    log("Permission BLUETOOTH_CONNECT fehlt!")
                    return
                }

                mainHandler.post {
                    when (newState) {
                        BluetoothGatt.STATE_CONNECTED -> {
                            if (status == BluetoothGatt.GATT_SUCCESS) {
                                connectionState = ConnectionState.CONNECTED
                                log("Verbunden, Service-Discovery...")
                                // Prefer a fast, stable connection while we talk to the scooter
                                try {
                                    gatt.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
                                } catch (e: SecurityException) {
                                    // Non-fatal, continue without priority boost
                                }
                                gatt.discoverServices()
                            } else {
                                log("Verbindung mit Fehler: $status")
                                handleFailure(status)
                            }
                        }

                        BluetoothGatt.STATE_DISCONNECTED -> {
                            log("Verbindung getrennt (Status: $status)")
                            if (status != BluetoothGatt.GATT_SUCCESS && !responseReceived) {
                                handleFailure(status)
                            } else {
                                closeGattConnection()
                            }
                        }

                        BluetoothGatt.STATE_CONNECTING -> log("Verbindungsaufbau...")
                        BluetoothGatt.STATE_DISCONNECTING -> log("Verbindungsabbau...")
                    }
                }
            }

            /**
             * Handle a failed connection attempt: retry on transient errors
             * (e.g. GATT error 133), otherwise give up and clean up.
             */
            private fun handleFailure(status: Int) {
                connectionTimeoutHandler?.removeCallbacksAndMessages(null)
                try {
                    bluetoothGatt?.close()
                } catch (e: SecurityException) {
                    // ignore
                }
                bluetoothGatt = null
                connectionState = ConnectionState.DISCONNECTED
                isOperationInProgress = false

                if (retryCount < MAX_RETRIES) {
                    retryCount++
                    log("Wiederhole Verbindung in ${RETRY_DELAY}ms (Fehler $status, Versuch $retryCount/$MAX_RETRIES)...")
                    mainHandler.postDelayed({
                        if (connectionState == ConnectionState.DISCONNECTED) {
                            startConnectionAttempt(device, operation, password)
                        }
                    }, RETRY_DELAY)
                } else {
                    log("Verbindung endgültig fehlgeschlagen (Status: $status)")
                    forgetDevice(device.address)
                    setStatus(getString(R.string.status_failed, status), StatusKind.ERROR)
                    mainHandler.postDelayed({ processNextOperation() }, QUEUE_DELAY)
                }
            }

            @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
            override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                if (ActivityCompat.checkSelfPermission(this@MainActivity, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                    log("Permission BLUETOOTH_CONNECT fehlt!")
                    return
                }

                if (status != BluetoothGatt.GATT_SUCCESS) {
                    log("Service-Discovery fehlgeschlagen: $status")
                    disconnectDevice()
                    return
                }

                log("Services gefunden.")
                val service: BluetoothGattService? = gatt.getService(SERVICE_UUID)
                if (service == null) {
                    log("Service nicht gefunden!")
                    disconnectDevice()
                    return
                }

                val charWrite = service.getCharacteristic(CHAR_WRITE_UUID)
                val charNotify = service.getCharacteristic(CHAR_NOTIFY_UUID)
                if (charWrite == null || charNotify == null) {
                    log("Erforderliche Charakteristiken nicht gefunden!")
                    disconnectDevice()
                    return
                }
                writeCharacteristic = charWrite

                // Enable notifications locally ...
                gatt.setCharacteristicNotification(charNotify, true)

                // ... and remotely by writing the CCCD. Without this the scooter
                // will not send any notifications at all.
                val cccd = charNotify.getDescriptor(CCCD_UUID)
                if (cccd != null) {
                    val ok = writeDescriptorValue(gatt, cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                    log("Aktiviere Notifications (CCCD-Write gestartet: $ok)")
                    if (!ok) {
                        // Fall back: try to send the command anyway
                        sendCommand(gatt)
                    }
                    // The command is sent in onDescriptorWrite. Some devices never
                    // confirm the CCCD write - do not let that block the command.
                    if (ok) {
                        mainHandler.postDelayed({
                            if (!commandSent && bluetoothGatt === gatt) {
                                log("Keine Bestätigung für Notifications, sende Kommando trotzdem.")
                                try {
                                    sendCommand(gatt)
                                } catch (e: SecurityException) {
                                    log("Fehlende Berechtigung beim Senden")
                                }
                            }
                        }, CCCD_CONFIRM_TIMEOUT)
                    }
                } else {
                    log("CCCD-Descriptor nicht gefunden, sende Kommando direkt.")
                    sendCommand(gatt)
                }
            }

            @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
            override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
                if (descriptor.uuid == CCCD_UUID) {
                    if (status == BluetoothGatt.GATT_SUCCESS) {
                        log("Notifications aktiviert.")
                    } else {
                        log("CCCD-Write fehlgeschlagen: $status - sende Kommando trotzdem.")
                    }
                    // Only one outstanding GATT operation at a time:
                    // start the first write only after the descriptor write completed
                    sendCommand(gatt)
                }
            }

            @Synchronized
            @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
            private fun sendCommand(gatt: BluetoothGatt) {
                val characteristic = writeCharacteristic ?: return
                if (commandSent) return
                commandSent = true
                setStatus(getString(R.string.status_sending, operationLabel(operation)), StatusKind.BUSY)

                val success = writeValue(gatt, characteristic, commandBytes)
                log("Sende Kommando: ${String(commandBytes, Charsets.UTF_8)} (Erfolg: $success)")
                if (!success) {
                    log("Fehler beim Senden des Kommandos")
                    mainHandler.post { disconnectDevice() }
                }
            }

            @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
            override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    log("Schreibfehler: $status")
                    mainHandler.post { disconnectDevice() }
                    return
                }

                // Send the terminator only after the command write was confirmed -
                // BLE allows only one outstanding write per connection.
                if (commandSent && !terminatorSent) {
                    terminatorSent = true
                    val success = writeValue(gatt, characteristic, terminatorBytes)
                    log("Sende Terminator \\r\\n (Erfolg: $success)")
                    if (!success) {
                        log("Fehler beim Senden des Terminators")
                        mainHandler.post { disconnectDevice() }
                    }
                } else if (terminatorSent) {
                    log("Kommando vollständig gesendet, warte auf Antwort...")
                }
            }

            // Android 13+ callback with explicit payload
            override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
                handleNotification(value)
            }

            // Pre-Android 13 callback
            @Deprecated("Deprecated in Java")
            @Suppress("DEPRECATION")
            override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                    handleNotification(characteristic.value ?: ByteArray(0))
                }
            }

            private fun handleNotification(value: ByteArray) {
                responseReceived = true
                setStatus(getString(R.string.status_answered, operationLabel(operation)), StatusKind.SUCCESS)
                log("Notification empfangen: ${String(value, Charsets.UTF_8)}")

                // Disconnect shortly after receiving the response
                mainHandler.postDelayed({ disconnectDevice() }, 500)
            }
        }
    }
}
