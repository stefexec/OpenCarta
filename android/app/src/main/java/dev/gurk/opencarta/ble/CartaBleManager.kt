package dev.gurk.opencarta.ble

import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

data class TelemetryTick(
    val currentTemp: Int,
    val waxTemp: Int,
    val remainingSec: Int,
    val unitByte: Int
)

private data class PendingWrite(
    val bytes: ByteArray,
    val label: String,
    val attempt: Int = 0
)

@SuppressLint("MissingPermission")
class CartaBleManager(private val context: Context) {

    private val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val bluetoothAdapter: BluetoothAdapter? get() = bluetoothManager.adapter
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _state = MutableStateFlow(CartaState())
    val state: StateFlow<CartaState> = _state.asStateFlow()

    private val presetPrefs = context.getSharedPreferences("opencarta_presets", Context.MODE_PRIVATE)

    init {
        loadCachedPresets()
    }

    private val _scannedDevices = MutableStateFlow<List<ScannedDevice>>(emptyList())
    val scannedDevices: StateFlow<List<ScannedDevice>> = _scannedDevices.asStateFlow()

    private val _logs = MutableStateFlow<List<BleLogEntry>>(emptyList())
    val logs: StateFlow<List<BleLogEntry>> = _logs.asStateFlow()

    private val _hideRepetitiveLogs = MutableStateFlow(true)
    val hideRepetitiveLogs: StateFlow<Boolean> = _hideRepetitiveLogs.asStateFlow()

    private val _showAllBleDevices = MutableStateFlow(false)
    val showAllBleDevices: StateFlow<Boolean> = _showAllBleDevices.asStateFlow()

    private val _telemetryTicks = MutableSharedFlow<TelemetryTick>(extraBufferCapacity = 32)
    val telemetryTicks = _telemetryTicks.asSharedFlow()

    private val _offlineSessions = MutableSharedFlow<OfflineSessionRecord>(extraBufferCapacity = 32)
    val offlineSessions = _offlineSessions.asSharedFlow()

    private val _ledCustomized = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
    val ledCustomized = _ledCustomized.asSharedFlow()

    @Volatile private var gatt: BluetoothGatt? = null
    @Volatile private var writeChar: BluetoothGattCharacteristic? = null
    @Volatile private var notifyChar: BluetoothGattCharacteristic? = null

    private val disReadQueue = ConcurrentLinkedQueue<BluetoothGattCharacteristic>()
    private val writeQueue = ConcurrentLinkedDeque<PendingWrite>()
    private val isWriting = AtomicBoolean(false)

    /**
     * False until the DIS reads are done. Android allows only one outstanding GATT operation,
     * so writes queued in the meantime wait instead of failing with "busy".
     */
    private val linkReady = AtomicBoolean(false)

    /** Offline history is pulled once per connection (on the first `0xaa` with a non-zero total). */
    private val historySyncedThisConnection = AtomicBoolean(false)
    private var historySyncJob: Job? = null
    private val logIdGen = AtomicLong(1)
    private var last99Key = ""
    private var isScanning = false
    private val discoveredMap = LinkedHashMap<String, Pair<ScannedDevice, Long>>()
    private var pruneJob: Job? = null

    private fun encodePresetMap(map: Map<Int, HeatPreset>): String {
        val obj = org.json.JSONObject()
        map.forEach { (slot, preset) ->
            obj.put(
                slot.toString(),
                org.json.JSONObject()
                    .put("temp", preset.temp)
                    .put("sec", preset.timeSec)
            )
        }
        return obj.toString()
    }

    private fun decodePresetMap(json: String?): Map<Int, HeatPreset>? {
        if (json.isNullOrBlank()) return null
        return try {
            val obj = org.json.JSONObject(json)
            val out = mutableMapOf<Int, HeatPreset>()
            obj.keys().forEach { k ->
                val slot = k.toIntOrNull() ?: return@forEach
                val item = obj.getJSONObject(k)
                out[slot] = HeatPreset(item.getInt("temp"), item.getInt("sec"))
            }
            out.ifEmpty { null }
        } catch (_: Exception) {
            null
        }
    }

    private fun saveCachedPresets() {
        val s = _state.value
        presetPrefs.edit()
            .putInt("unitByte", s.unitByte)
            .putInt("activeHeatPreset", s.activeHeatPreset)
            .putString("waxC", encodePresetMap(s.concentratePresetsC))
            .putString("waxF", encodePresetMap(s.concentratePresetsF))
            .putString("herbC", encodePresetMap(s.herbPresetsC))
            .putString("herbF", encodePresetMap(s.herbPresetsF))
            .apply()
    }

    private fun loadCachedPresets() {
        val unit = presetPrefs.getInt("unitByte", 0x22)
        val slot = presetPrefs.getInt("activeHeatPreset", 1).coerceIn(1, 5)
        val waxC = decodePresetMap(presetPrefs.getString("waxC", null))
        val waxF = decodePresetMap(presetPrefs.getString("waxF", null))
        val herbC = decodePresetMap(presetPrefs.getString("herbC", null))
        val herbF = decodePresetMap(presetPrefs.getString("herbF", null))
        _state.update {
            val nextWaxC = waxC ?: it.concentratePresetsC
            val nextWaxF = waxF ?: it.concentratePresetsF
            val nextHerbC = herbC ?: it.herbPresetsC
            val nextHerbF = herbF ?: it.herbPresetsF
            val isF = unit == 0x11
            val activeWax = (if (isF) nextWaxF else nextWaxC)[slot]
            val activeHerb = (if (isF) nextHerbF else nextHerbC)[slot]
            it.copy(
                unitByte = unit,
                activeHeatPreset = slot,
                concentratePresetsC = nextWaxC,
                concentratePresetsF = nextWaxF,
                herbPresetsC = nextHerbC,
                herbPresetsF = nextHerbF,
                waxTemp = activeWax?.temp ?: it.waxTemp,
                waxTimerSec = activeWax?.timeSec ?: it.waxTimerSec,
                herbTemp = activeHerb?.temp ?: it.herbTemp,
                herbTimerSec = activeHerb?.timeSec ?: it.herbTimerSec
            )
        }
    }

    fun isBluetoothEnabled(): Boolean = bluetoothAdapter?.isEnabled == true

    fun setShowAllBleDevices(showAll: Boolean) {
        _showAllBleDevices.value = showAll
        if (isScanning) {
            stopScan()
            startScan()
        }
    }

    fun setHideRepetitiveLogs(hide: Boolean) {
        _hideRepetitiveLogs.value = hide
    }

    fun clearLogs() {
        _logs.value = emptyList()
    }

    fun continueOffline() {
        stopScan()
        _state.update { it.copy(continuedOffline = true) }
    }

    fun returnToConnectScreen() {
        _state.update { it.copy(continuedOffline = false) }
        if (!_state.value.isConnected) {
            startScan()
        }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val device = result.device ?: return
            val address = device.address ?: return
            val scanRecord = result.scanRecord
            val advName = scanRecord?.deviceName ?: device.name ?: ""
            val cleanName = advName.replace("\u0000", "").trim()
            val serviceUuids = scanRecord?.serviceUuids?.map { it.uuid } ?: emptyList()
            val parsedAdv = parseCartaAdvertisement(
                scanRecord?.getManufacturerSpecificData(CartaUuids.TELINK_MANUFACTURER_ID)
            )

            val now = System.currentTimeMillis()
            synchronized(discoveredMap) {
                val existing = discoveredMap[address]?.first
                val isCarta = parsedAdv != null ||
                    serviceUuids.contains(CartaUuids.CARTA_SERVICE) ||
                    cleanName.startsWith("Pfeifi", ignoreCase = true) ||
                    cleanName.startsWith("CARTA", ignoreCase = true) ||
                    cleanName.startsWith("Focus", ignoreCase = true) ||
                    existing?.isCartaMatch == true

                if (!_showAllBleDevices.value && !isCarta) return

                val displayName = when {
                    cleanName.isNotEmpty() -> cleanName
                    existing != null && !existing.name.startsWith("Unknown BLE") -> existing.name
                    else -> "Unknown BLE ($address)"
                }

                discoveredMap[address] = ScannedDevice(
                    address = address,
                    name = displayName,
                    rssi = result.rssi,
                    isCartaMatch = isCarta,
                    batteryPercent = parsedAdv?.batteryPercent ?: existing?.batteryPercent,
                    modelNumber = parsedAdv?.modelNumber ?: existing?.modelNumber,
                    serialNumber = parsedAdv?.serialNumber ?: existing?.serialNumber
                ) to now
                val sorted = discoveredMap.values
                    .map { it.first }
                    .sortedWith(
                        compareByDescending<ScannedDevice> { it.isCartaMatch }.thenByDescending { it.rssi }
                    )
                _scannedDevices.value = sorted
            }
        }

        override fun onScanFailed(errorCode: Int) {
            isScanning = false
            addLog("INFO", "BLE scan failed (code $errorCode)")
            _state.update {
                if (it.connectionStatus == ConnectionStatus.SCANNING) {
                    it.copy(connectionStatus = ConnectionStatus.DISCONNECTED)
                } else it
            }
        }
    }

    fun startScan() {
        val adapter = bluetoothAdapter
        if (adapter == null || !adapter.isEnabled) {
            addLog("INFO", "Bluetooth is disabled")
            return
        }
        val scanner = adapter.bluetoothLeScanner ?: return
        if (isScanning) return

        synchronized(discoveredMap) {
            discoveredMap.clear()
            _scannedDevices.value = emptyList()
        }
        isScanning = true
        _state.update { it.copy(connectionStatus = ConnectionStatus.SCANNING) }
        addLog("INFO", "Scanning for Carta devices...")

        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        scanner.startScan(null, settings, scanCallback)

        pruneJob?.cancel()
        pruneJob = scope.launch {
            while (isScanning) {
                delay(2500)
                val cutoff = System.currentTimeMillis() - 6000
                synchronized(discoveredMap) {
                    val removed = discoveredMap.entries.removeIf { it.value.second < cutoff }
                    if (removed) {
                        _scannedDevices.value = discoveredMap.values
                            .map { it.first }
                            .sortedWith(
                                compareByDescending<ScannedDevice> { it.isCartaMatch }.thenByDescending { it.rssi }
                            )
                    }
                }
            }
        }
    }

    fun stopScan() {
        pruneJob?.cancel()
        pruneJob = null
        if (!isScanning) return
        isScanning = false
        try {
            bluetoothAdapter?.bluetoothLeScanner?.stopScan(scanCallback)
        } catch (_: Exception) {
        }
        _state.update {
            if (it.connectionStatus == ConnectionStatus.SCANNING) {
                it.copy(connectionStatus = ConnectionStatus.DISCONNECTED)
            } else it
        }
    }

    fun connect(address: String, knownName: String? = null) {
        stopScan()
        val device = bluetoothAdapter?.getRemoteDevice(address) ?: return
        disconnect()

        val cleanName = (knownName ?: device.name ?: "Carta").replace("\u0000", "").trim()
        _state.update {
            it.copy(
                connectionStatus = ConnectionStatus.CONNECTING,
                continuedOffline = false,
                deviceAddress = address,
                deviceName = cleanName
            )
        }
        addLog("INFO", "Connecting to $cleanName ($address)...")
        gatt = device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
    }

    /** Clears everything that belongs to a single GATT connection. */
    private fun resetLinkState() {
        mainHandler.removeCallbacks(writeUnlockRunnable)
        historySyncJob?.cancel()
        historySyncJob = null
        writeQueue.clear()
        disReadQueue.clear()
        isWriting.set(false)
        linkReady.set(false)
        historySyncedThisConnection.set(false)
        writeChar = null
        notifyChar = null
    }

    fun disconnect() {
        resetLinkState()
        try {
            gatt?.disconnect()
            gatt?.close()
        } catch (_: Exception) {
        }
        gatt = null
        synchronized(discoveredMap) {
            discoveredMap.clear()
            _scannedDevices.value = emptyList()
        }
        _state.update {
            it.copy(
                connectionStatus = ConnectionStatus.DISCONNECTED,
                remainingSec = 0
            )
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                addLog("INFO", "GATT connected, discovering services...")
                g.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                addLog("INFO", "Disconnected (status=$status)")
                try { g.close() } catch (_: Exception) {}
                // Ignore late callbacks from a previous GATT instance (e.g. after a quick reconnect)
                if (gatt != null && gatt != g) return
                resetLinkState()
                gatt = null
                synchronized(discoveredMap) {
                    discoveredMap.clear()
                    _scannedDevices.value = emptyList()
                }
                _state.update {
                    it.copy(
                        connectionStatus = ConnectionStatus.DISCONNECTED,
                        remainingSec = 0
                    )
                }
                if (!_state.value.continuedOffline) {
                    mainHandler.post { startScan() }
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                addLog("INFO", "Service discovery failed: $status")
                disconnect()
                return
            }

            val cartaService = g.getService(CartaUuids.CARTA_SERVICE)
            if (cartaService == null) {
                addLog("INFO", "Carta GATT service not found on device")
                disconnect()
                return
            }

            notifyChar = cartaService.getCharacteristic(CartaUuids.CARTA_NOTIFY)
            writeChar = cartaService.getCharacteristic(CartaUuids.CARTA_WRITE)

            if (notifyChar == null || writeChar == null) {
                addLog("INFO", "Carta notify/write characteristics missing")
                disconnect()
                return
            }

            // Queue DIS reads for after CCCD write completes
            disReadQueue.clear()
            g.getService(CartaUuids.DIS_SERVICE)?.let { dis ->
                dis.getCharacteristic(CartaUuids.DIS_MODEL)?.let { disReadQueue.add(it) }
                dis.getCharacteristic(CartaUuids.DIS_SERIAL)?.let { disReadQueue.add(it) }
                dis.getCharacteristic(CartaUuids.DIS_FIRMWARE)?.let { disReadQueue.add(it) }
            }

            g.setCharacteristicNotification(notifyChar, true)
            val cccd = notifyChar?.getDescriptor(CartaUuids.CCCD)
            if (cccd != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                } else {
                    @Suppress("DEPRECATION")
                    cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    @Suppress("DEPRECATION")
                    g.writeDescriptor(cccd)
                }
            } else {
                onReadyForSync(g)
            }
        }

        override fun onDescriptorWrite(
            g: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int
        ) {
            if (descriptor.uuid == CartaUuids.CCCD) {
                onReadyForSync(g)
            }
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicRead(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            @Suppress("DEPRECATION")
            val bytes = characteristic.value ?: byteArrayOf()
            handleDisRead(g, characteristic.uuid, bytes, status)
        }

        override fun onCharacteristicRead(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int
        ) {
            handleDisRead(g, characteristic.uuid, value, status)
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            @Suppress("DEPRECATION")
            val bytes = characteristic.value ?: return
            handleNotification(bytes)
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            handleNotification(value)
        }

        override fun onCharacteristicWrite(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            mainHandler.removeCallbacks(writeUnlockRunnable)
            mainHandler.postDelayed(writeUnlockRunnable, 60)
        }
    }

    private val writeUnlockRunnable = Runnable {
        if (isWriting.compareAndSet(true, false)) {
            drainWriteQueue()
        }
    }

    private fun onReadyForSync(g: BluetoothGatt) {
        _state.update { it.copy(connectionStatus = ConnectionStatus.CONNECTED) }
        addLog("INFO", "Notifications enabled! Reading device info & syncing...")
        if (!readNextDis(g)) {
            onLinkReady()
        } else {
            // Safety net: if a DIS read callback never arrives, don't hold the handshake forever.
            mainHandler.postDelayed({ if (gatt === g) onLinkReady() }, 3000)
        }
    }

    /** DIS reads are done: send the handshake first, then anything the UI queued meanwhile. */
    private fun onLinkReady() {
        if (!linkReady.compareAndSet(false, true)) return
        writeQueue.offerFirst(PendingWrite(CartaPackets.buildTimeSyncUtc(), "Time Sync UTC (0xdd)"))
        drainWriteQueue()
    }

    private fun readNextDis(g: BluetoothGatt): Boolean {
        val next = disReadQueue.poll() ?: return false
        return g.readCharacteristic(next)
    }

    private fun handleDisRead(g: BluetoothGatt, uuid: UUID, value: ByteArray, status: Int) {
        if (status == BluetoothGatt.GATT_SUCCESS && value.isNotEmpty()) {
            val text = String(value, Charsets.UTF_8).replace("\u0000", "").trim()
            val label = when (uuid) {
                CartaUuids.DIS_MODEL -> "Model"
                CartaUuids.DIS_SERIAL -> "Serial"
                CartaUuids.DIS_FIRMWARE -> "Firmware"
                else -> uuid.toString()
            }
            addLog("INFO", "DIS $label: $text")
            _state.update {
                when (uuid) {
                    CartaUuids.DIS_MODEL -> it.copy(modelNumber = text)
                    CartaUuids.DIS_SERIAL -> it.copy(serialNumber = text)
                    CartaUuids.DIS_FIRMWARE -> it.copy(firmwareVersion = text)
                    else -> it
                }
            }
        }
        if (!readNextDis(g)) {
            onLinkReady()
        }
    }

    // ==================== COMMANDS ====================

    fun enqueuePacket(bytes: ByteArray, label: String = "") {
        if (!_state.value.isConnected || writeChar == null || gatt == null) return
        writeQueue.add(PendingWrite(bytes, label))
        drainWriteQueue()
    }

    private fun drainWriteQueue() {
        if (!linkReady.get()) return
        if (!isWriting.compareAndSet(false, true)) return
        val next = writeQueue.poll()
        if (next == null) {
            isWriting.set(false)
            return
        }
        val bytes = next.bytes
        val label = next.label
        val g = gatt
        val ch = writeChar
        if (g == null || ch == null) {
            isWriting.set(false)
            return
        }

        if (next.attempt == 0) {
            addLog("TX", "${CartaPackets.toHex(bytes)}${if (label.isNotEmpty()) "  // $label" else ""}")
        }

        val ok = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeCharacteristic(ch, bytes, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE) == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            ch.value = bytes
            ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            @Suppress("DEPRECATION")
            g.writeCharacteristic(ch)
        }

        if (!ok) {
            // Usually "busy" (another GATT op in flight). Retry a few times, then drop the
            // packet, but always keep draining so the rest of the queue doesn't get stuck.
            if (next.attempt < MAX_WRITE_RETRIES) {
                writeQueue.offerFirst(next.copy(attempt = next.attempt + 1))
            } else {
                addLog("INFO", "Write failed for ${label.ifEmpty { CartaPackets.toHex(bytes) }} (dropped after ${next.attempt + 1} attempts)")
            }
            mainHandler.removeCallbacks(writeUnlockRunnable)
            mainHandler.postDelayed(writeUnlockRunnable, 100)
        } else {
            // Fallback unlock in case onCharacteristicWrite isn't triggered on some stacks
            mainHandler.removeCallbacks(writeUnlockRunnable)
            mainHandler.postDelayed(writeUnlockRunnable, 180)
        }
    }

    fun sendTimeSync() {
        enqueuePacket(CartaPackets.buildTimeSyncUtc(), "Time Sync UTC (0xdd)")
    }

    fun syncSessionHistory(totalRecords: Int = _state.value.dabCounter1.toInt()) {
        if (totalRecords <= 0 || !_state.value.isConnected) return
        val startIdx = maxOf(1, totalRecords - 30)
        historySyncJob?.cancel()
        historySyncJob = scope.launch {
            for (idx in totalRecords downTo startIdx) {
                enqueuePacket(
                    CartaPackets.buildQuerySessionFa(totalRecords, idx),
                    "Query Session #$idx/$totalRecords (0xfa)"
                )
                delay(65)
            }
        }
    }

    fun send11Settings(
        unitByte: Int = _state.value.unitByte,
        brightness: Int = _state.value.ledBrightness,
        heatPreset: Int = _state.value.activeHeatPreset,
        ledPreset: Int = _state.value.activeLedPreset,
        vibeLevel: Int = _state.value.vibeLevel,
        lowPowerMode: Boolean = _state.value.lowPowerMode
    ) {
        _state.update {
            it.copy(
                unitByte = unitByte,
                ledBrightness = brightness,
                activeHeatPreset = heatPreset,
                activeLedPreset = ledPreset,
                vibeLevel = vibeLevel,
                lowPowerMode = lowPowerMode
            )
        }
        val pkt = CartaPackets.buildSettings11(
            unitByte = unitByte,
            brightness = brightness,
            heatPreset = heatPreset,
            ledPreset = ledPreset,
            vibeLevel = vibeLevel,
            lowPowerMode = lowPowerMode
        )
        enqueuePacket(
            pkt,
            "Settings (unit=0x${unitByte.toString(16)}, P$heatPreset, LED=$ledPreset, vibe=${vibeLevel * 10}%, LP=${if (lowPowerMode) 1 else 0})"
        )
    }

    fun selectHeatPreset(slot: Int) {
        val s = slot.coerceIn(1, 5)
        val cur = _state.value
        val waxTbl = if (cur.isFahrenheit) cur.concentratePresetsF else cur.concentratePresetsC
        val herbTbl = if (cur.isFahrenheit) cur.herbPresetsF else cur.herbPresetsC
        val waxPreset = waxTbl[s]
        val herbPreset = herbTbl[s]
        _state.update {
            it.copy(
                activeHeatPreset = s,
                isManualHeat = false,
                waxTemp = waxPreset?.temp ?: it.waxTemp,
                waxTimerSec = waxPreset?.timeSec ?: it.waxTimerSec,
                herbTemp = herbPreset?.temp ?: it.herbTemp,
                herbTimerSec = herbPreset?.timeSec ?: it.herbTimerSec
            )
        }
        saveCachedPresets()
        send11Settings(heatPreset = s)
    }

    fun setUnit(fahrenheit: Boolean) {
        val unit = if (fahrenheit) 0x11 else 0x22
        send11Settings(unitByte = unit)
    }

    fun setLedSlot(slot: Int) {
        send11Settings(ledPreset = slot.coerceIn(0, 5))
    }

    fun setVibeLevel(level: Int) {
        // level in {2, 4, 6, 8, 10}
        send11Settings(vibeLevel = level.coerceIn(2, 10))
    }

    fun setLowPowerMode(enabled: Boolean) {
        val brightness = if (enabled) 0x02 else 0x08
        send11Settings(lowPowerMode = enabled, brightness = brightness)
    }

    fun powerOffDevice() {
        val cur = _state.value
        val pkt = CartaPackets.buildSettings11(
            unitByte = cur.unitByte,
            brightness = cur.ledBrightness,
            heatPreset = cur.activeHeatPreset,
            ledPreset = cur.activeLedPreset,
            vibeLevel = cur.vibeLevel,
            lowPowerMode = cur.lowPowerMode,
            powerByte = 0xAF
        )
        enqueuePacket(pkt, "POWER OFF (0x11 af)")
    }

    fun saveHeatPresets(
        waxPresets: Map<Int, HeatPreset>,
        herbPresets: Map<Int, HeatPreset>,
        editedSlot: Int
    ) {
        val cur = _state.value
        val isF = cur.isFahrenheit
        val nextWaxC = cur.concentratePresetsC.toMutableMap()
        val nextWaxF = cur.concentratePresetsF.toMutableMap()
        val nextHerbC = cur.herbPresetsC.toMutableMap()
        val nextHerbF = cur.herbPresetsF.toMutableMap()

        waxPresets.forEach { (s, p) ->
            val c = if (isF) kotlin.math.round((p.temp - 32) * 5.0 / 9.0).toInt() else p.temp
            val f = if (isF) p.temp else kotlin.math.round(p.temp * 9.0 / 5.0 + 32.0).toInt()
            nextWaxC[s] = HeatPreset(c, p.timeSec)
            nextWaxF[s] = HeatPreset(f, p.timeSec)
        }
        herbPresets.forEach { (s, p) ->
            val c = if (isF) kotlin.math.round((p.temp - 32) * 5.0 / 9.0).toInt() else p.temp
            val f = if (isF) p.temp else kotlin.math.round(p.temp * 9.0 / 5.0 + 32.0).toInt()
            nextHerbC[s] = HeatPreset(c, p.timeSec)
            nextHerbF[s] = HeatPreset(f, p.timeSec)
        }

        val activeSlot = cur.activeHeatPreset
        val activeWax = (if (isF) nextWaxF else nextWaxC)[activeSlot]
        val activeHerb = (if (isF) nextHerbF else nextHerbC)[activeSlot]

        _state.update {
            it.copy(
                concentratePresetsC = nextWaxC,
                concentratePresetsF = nextWaxF,
                herbPresetsC = nextHerbC,
                herbPresetsF = nextHerbF,
                isManualHeat = false,
                waxTemp = activeWax?.temp ?: it.waxTemp,
                waxTimerSec = activeWax?.timeSec ?: it.waxTimerSec,
                herbTemp = activeHerb?.temp ?: it.herbTemp,
                herbTimerSec = activeHerb?.timeSec ?: it.herbTimerSec
            )
        }
        saveCachedPresets()

        val pkt66 = CartaPackets.buildPresetTable66(
            presets = if (isF) nextWaxF else nextWaxC,
            unitByte = cur.unitByte
        )
        val editedWax = waxPresets[editedSlot]
        enqueuePacket(
            pkt66,
            "SAVE PRESET TABLE (0x66, P$editedSlot=${editedWax?.temp ?: cur.waxTemp}°/${editedWax?.timeSec ?: cur.waxTimerSec}s)"
        )
    }

    fun sendCcCommand(
        actionByte: Int,
        targetPresetSlot: Int? = null,
        waxTemp: Int = _state.value.waxTemp,
        waxTimerSec: Int = _state.value.waxTimerSec,
        herbTemp: Int = _state.value.herbTemp,
        herbTimerSec: Int = _state.value.herbTimerSec
    ) {
        val cur = _state.value
        if (actionByte == 0xA5 && cur.isConnected && !cur.hasAtomizer) {
            addLog("SYS", "Blocked START SESH: no atomizer attached")
            return
        }
        // Start/stop after a manual temp/timer scrub uses slot 0, exactly like the curve
        // runner (verified on-device): a preset slot here would pair the manual values with
        // a preset index the device may prefer over them.
        val slot = targetPresetSlot ?: if (actionByte != 0x00 && cur.isManualHeat) 0 else cur.activeHeatPreset
        if (actionByte == 0x00 && slot in 1..5) {
            val waxMap = (if (cur.isFahrenheit) cur.concentratePresetsF else cur.concentratePresetsC)
                .toMutableMap()
                .apply { put(slot, HeatPreset(waxTemp, waxTimerSec)) }
            val herbMap = (if (cur.isFahrenheit) cur.herbPresetsF else cur.herbPresetsC)
                .toMutableMap()
                .apply { put(slot, HeatPreset(herbTemp, herbTimerSec)) }
            saveHeatPresets(waxMap, herbMap, slot)
            return
        }
        val pkt = CartaPackets.buildCcCommand(
            herbTemp = herbTemp,
            waxTemp = waxTemp,
            unitByte = cur.unitByte,
            herbTimerSec = herbTimerSec,
            waxTimerSec = waxTimerSec,
            presetSlot = slot,
            actionByte = actionByte
        )
        val label = when (actionByte) {
            0xA5 -> "START SESH"
            0xAF -> "STOP SESH"
            else -> "LIVE TEMP ADJUST"
        }
        _state.update {
            it.copy(
                isManualHeat = if (slot == 0 && actionByte == 0x00) true else it.isManualHeat,
                waxTemp = waxTemp,
                waxTimerSec = waxTimerSec,
                herbTemp = herbTemp,
                herbTimerSec = herbTimerSec
            )
        }
        enqueuePacket(pkt, "$label (${waxTemp}°, ${waxTimerSec}s, P$slot)")
    }

    fun sendTimeouts(ledMinutes: Int, sleepMinutes: Int) {
        val ledSec = ledMinutes.coerceIn(1, 15) * 60
        val sleepSec = sleepMinutes.coerceIn(1, 15) * 60
        _state.update { it.copy(ledTimeoutSec = ledSec, sleepTimeoutSec = sleepSec) }
        enqueuePacket(
            CartaPackets.buildTimeoutsD1(ledSec, sleepSec),
            "Set Timeouts (LED=${ledMinutes}m, Sleep=${sleepMinutes}m)"
        )
    }

    fun sendRename(newName: String) {
        val trimmed = CartaPackets.truncateUtf8(newName)
        if (trimmed.isEmpty()) return
        val (p1, p2) = CartaPackets.buildRenamePackets(trimmed)
        _state.update { it.copy(deviceName = trimmed) }
        enqueuePacket(p1, "Rename Part 1 (\"$trimmed\")")
        scope.launch {
            delay(180)
            enqueuePacket(p2, "Rename Part 2")
        }
    }

    fun sendLedConfig(slot: Int, config: LedPresetConfig) {
        val s = slot.coerceIn(1, 5)
        _ledCustomized.tryEmit(Unit)
        _state.update {
            val updated = it.ledPresets.toMutableMap()
            updated[s] = config
            it.copy(activeLedPreset = s, ledPresets = updated)
        }
        send11Settings(ledPreset = s)
        scope.launch {
            delay(150)
            enqueuePacket(
                CartaPackets.buildLedPresetConfig(s, config),
                "LED Slot $s Config (mode=0x${config.mode.byteValue.toString(16)})"
            )
        }
    }

    // ==================== NOTIFICATIONS ====================

    private fun handleNotification(b: ByteArray) {
        if (b.isEmpty()) return
        val hideSpam = _hideRepetitiveLogs.value
        val hex = CartaPackets.toHex(b)

        when (val n = CartaParser.parse(b)) {
            is CartaNotification.Status -> {
                val st = n.status
                val key = "${b[2].toInt() and 0xFF}-${st.unitByte}-${st.rawPreset}-${st.remainingSec}-${st.waxTemp}-" +
                    "${st.batteryPercent}-${b[13].toInt() and 0xFF}-${b[16].toInt() and 0xFF}-${b[17].toInt() and 0xFF}"
                if (!hideSpam || key != last99Key) {
                    addLog("RX", "$hex  // Status (0x99)")
                    last99Key = key
                }

                _state.update {
                    val presetSlot = if (st.rawPreset in 1..5) st.rawPreset else it.activeHeatPreset
                    val presetTbl = if (st.unitByte == 0x11) it.concentratePresetsF else it.concentratePresetsC
                    val activePreset = if (!st.isManual) presetTbl[presetSlot] else null
                    it.copy(
                        unitByte = st.unitByte,
                        hasAtomizer = st.atomizerAttached,
                        activeHeatPreset = presetSlot,
                        isManualHeat = st.isManual,
                        remainingSec = st.remainingSec,
                        currentTemp = st.currentTemp,
                        herbTemp = st.herbTemp,
                        waxTemp = activePreset?.temp ?: st.waxTemp,
                        batteryPercent = st.batteryPercent,
                        isCharging = st.isCharging,
                        activeLedPreset = st.ledPreset,
                        ledBrightness = if (st.ledBrightness > 0) st.ledBrightness else it.ledBrightness,
                        herbTimerSec = st.herbTimerSec,
                        waxTimerSec = activePreset?.timeSec ?: st.waxTimerSec,
                        vibeLevel = if (st.vibeLevel > 0) st.vibeLevel else it.vibeLevel,
                        lowPowerMode = st.lowPowerMode,
                        standbyCountdown = st.standbyCountdown
                    )
                }
                _telemetryTicks.tryEmit(
                    TelemetryTick(st.currentTemp, _state.value.waxTemp, st.remainingSec, st.unitByte)
                )
            }

            is CartaNotification.SessionStream -> {
                if (!hideSpam) {
                    addLog("RX", "$hex  // Session Stream (phase=${n.phase})")
                }
                _state.update { it.copy(sessionHeatingPhase = n.phase) }
            }

            is CartaNotification.DabCounters -> {
                addLog("RX", "$hex  // Dab Counters: ${n.c1}, ${n.c2}, ${n.c3}, ${n.c4}")
                _state.update {
                    it.copy(dabCounter1 = n.c1, dabCounter2 = n.c2, dabCounter3 = n.c3, dabCounter4 = n.c4)
                }
                if (n.c1 > 0L && historySyncedThisConnection.compareAndSet(false, true)) {
                    syncSessionHistory(n.c1.toInt())
                }
            }

            is CartaNotification.PresetTable -> {
                val op = n.opcode
                val map = n.presets
                addLog("RX", "$hex  // Preset Table (0x${op.toString(16)})")
                _state.update {
                    val active = map[it.activeHeatPreset]
                    when (op) {
                        0x22 -> it.copy(
                            concentratePresetsC = map,
                            waxTemp = if (!it.isManualHeat && !it.isFahrenheit && active != null) active.temp else it.waxTemp,
                            waxTimerSec = if (!it.isManualHeat && !it.isFahrenheit && active != null) active.timeSec else it.waxTimerSec
                        )
                        0x33 -> it.copy(
                            concentratePresetsF = map,
                            waxTemp = if (!it.isManualHeat && it.isFahrenheit && active != null) active.temp else it.waxTemp,
                            waxTimerSec = if (!it.isManualHeat && it.isFahrenheit && active != null) active.timeSec else it.waxTimerSec
                        )
                        0x44 -> it.copy(herbPresetsC = map)
                        0x55 -> it.copy(herbPresetsF = map)
                        else -> it
                    }
                }
                saveCachedPresets()
            }

            is CartaNotification.LedSlot -> {
                addLog("RX", "$hex  // Stored LED Slot ${n.slot}")
                _state.update {
                    val updated = it.ledPresets.toMutableMap()
                    updated[n.slot] = n.config
                    it.copy(ledPresets = updated)
                }
            }

            is CartaNotification.Timeouts -> {
                addLog("RX", "$hex  // Timeouts: LED=${n.ledSec}s, Sleep=${n.sleepSec}s")
                _state.update { it.copy(ledTimeoutSec = n.ledSec, sleepTimeoutSec = n.sleepSec) }
            }

            is CartaNotification.SessionRecord -> {
                val r = n.record
                addLog(
                    "RX",
                    "$hex  // Session #${r.index}/${r.totalRecords} (%04d-%02d-%02d %02d:%02d UTC, ${r.temp}°, ${r.durationSec}s)"
                        .format(r.year, r.month, r.day, r.hour, r.minute)
                )
                _offlineSessions.tryEmit(r)
            }

            is CartaNotification.Unknown -> addLog("RX", hex)
        }
    }

    private fun addLog(dir: String, msg: String) {
        val ts = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
        val entry = BleLogEntry(logIdGen.getAndIncrement(), ts, dir, msg)
        _logs.update { current ->
            (current + entry).takeLast(250)
        }
    }

    private companion object {
        const val MAX_WRITE_RETRIES = 3
    }
}
