package com.example.voicebt

import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.speech.RecognizerIntent
import android.text.Editable
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import java.util.ArrayDeque
import java.util.UUID

class MainActivity : Activity() {

    private lateinit var statusText: TextView
    private lateinit var logText: TextView
    private lateinit var deviceSpinner: Spinner
    private lateinit var resultEdit: EditText
    private lateinit var autoSend: CheckBox
    private lateinit var connectBtn: Button

    private var btAdapter: BluetoothAdapter? = null
    private var bleScanner: BluetoothLeScanner? = null
    private val devices = mutableListOf<BluetoothDevice>()
    private var bluetoothGatt: BluetoothGatt? = null
    private var rxCharacteristic: BluetoothGattCharacteristic? = null
    private var txCharacteristic: BluetoothGattCharacteristic? = null
    private var connected = false
    private var connecting = false
    private var scanning = false
    private var autoConnectAfterScan = false
    private var manualDisconnect = false
    private var reconnectAttempts = 0
    private var targetDevice: BluetoothDevice? = null
    private var negotiatedMtu = 23
    private val writeQueue = ArrayDeque<ByteArray>()
    private var writing = false
    private val writeLock = Any()

    private var imeCaptureMode = false
    private val imeHandler = Handler(Looper.getMainLooper())
    private var imeRunnable: Runnable? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var reconnectRunnable: Runnable? = null
    private var scanTimeoutRunnable: Runnable? = null

    companion object {
        private const val REQ_BT_PERMISSION = 1001
        private const val REQ_VOICE = 1002
        private const val SCAN_TIMEOUT_MS = 12000L
        private const val PC_NAME = "BLE-Voice-Input"

        private val SERVICE_UUID: UUID =
            UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e")
        private val RX_UUID: UUID =
            UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e")
        private val TX_UUID: UUID =
            UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e")
        private val CCCD_UUID: UUID =
            UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    connecting = false
                    reconnectAttempts = 0
                    manualDisconnect = false
                    runOnUiThread {
                        setStatus("已连接，正在发现服务...", Color.parseColor("#E65100"))
                        appendLog("BLE 已连接：${targetDevice?.name ?: targetDevice?.address ?: "电脑"}")
                    }
                    if (gatt.device.bondState != BluetoothDevice.BOND_BONDED) {
                        // BLE 不要求系统配对。部分设备会在首次写入时弹配对框，属正常情况。
                        appendLog("提示：BLE 无需在系统设置中配对")
                    }
                    gatt.requestMtu(517)
                }

                BluetoothProfile.STATE_DISCONNECTED -> {
                    connected = false
                    connecting = false
                    clearWriteQueue()
                    runOnUiThread {
                        setStatus("蓝牙已断开", Color.parseColor("#607D8B"))
                        appendLog("BLE 已断开（status=$status）")
                    }
                    closeGatt()
                    if (!manualDisconnect && reconnectAttempts < 3) {
                        scheduleReconnect()
                    } else if (!manualDisconnect) {
                        runOnUiThread {
                            setStatus("自动重连失败，请重新连接", Color.parseColor("#C62828"))
                            toast("自动重连失败，请重新扫描连接")
                        }
                    }
                }
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            negotiatedMtu = if (status == BluetoothGatt.GATT_SUCCESS) mtu else 23
            runOnUiThread { appendLog("MTU：$negotiatedMtu") }
            gatt.discoverServices()
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                runOnUiThread {
                    setStatus("发现蓝牙服务失败：$status", Color.parseColor("#C62828"))
                    appendLog("发现蓝牙服务失败：$status")
                }
                return
            }
            val service = gatt.getService(SERVICE_UUID)
            rxCharacteristic = service?.getCharacteristic(RX_UUID)
            txCharacteristic = service?.getCharacteristic(TX_UUID)
            if (rxCharacteristic == null || txCharacteristic == null) {
                runOnUiThread {
                    setStatus("电脑未提供 BLE 语音服务", Color.parseColor("#C62828"))
                    toast("请确认电脑端已启动 BLE 版")
                }
                return
            }
            gatt.setCharacteristicNotification(txCharacteristic, true)
            val descriptor = txCharacteristic?.getDescriptor(CCCD_UUID)
            if (descriptor != null) {
                descriptor.value = BluetoothGattCharacteristic.ENABLE_NOTIFICATION_VALUE
                gatt.writeDescriptor(descriptor)
            }
            connected = true
            runOnUiThread {
                setStatus("已连接：${targetDevice?.name ?: targetDevice?.address ?: "电脑"}",
                    Color.parseColor("#2E7D32"))
                connectBtn.text = "重新连接"
                appendLog("BLE 语音服务已就绪")
            }
        }

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (descriptor.uuid == CCCD_UUID) {
                runOnUiThread {
                    appendLog(if (status == BluetoothGatt.GATT_SUCCESS) "电脑通知已启用" else "通知启用失败：$status")
                }
            }
        }

        override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            synchronized(writeLock) {
                writing = false
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    if (writeQueue.isNotEmpty()) writeQueue.removeFirst()
                } else {
                    writeQueue.clear()
                }
            }
            if (status == BluetoothGatt.GATT_SUCCESS) {
                writeNextCharacteristic()
            } else {
                runOnUiThread {
                    appendLog("发送失败：GATT status=$status")
                    setStatus("发送失败，请重新连接", Color.parseColor("#C62828"))
                }
            }
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            handleIncoming(characteristic, value)
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            handleIncoming(characteristic, characteristic.value ?: byteArrayOf())
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            handleIncoming(characteristic, value)
        }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult?) {
            val device = result?.device ?: return
            if (!ensurePermission()) return
            val name = try { device.name ?: result.scanRecord?.deviceName } catch (_: SecurityException) { null }
            val matchesService = result.scanRecord?.serviceUuids?.any { it.uuid == SERVICE_UUID } == true
            if (!matchesService && name != PC_NAME) return

            val existing = devices.firstOrNull { it.address == device.address }
            if (existing == null) devices.add(device)
            devices.sortBy { it.name ?: it.address }
            updateDeviceSpinner()
            appendLog("发现 BLE 设备：${name ?: device.address}")

            if (autoConnectAfterScan && (name == PC_NAME || matchesService)) {
                autoConnectAfterScan = false
                stopScan()
                selectDevice(device)
                connectDevice(device)
            }
        }

        override fun onScanFailed(errorCode: Int) {
            scanning = false
            autoConnectAfterScan = false
            runOnUiThread {
                setStatus("BLE 扫描失败：$errorCode", Color.parseColor("#C62828"))
                appendLog("BLE 扫描失败：$errorCode")
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val blue = Color.parseColor("#1565C0")
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(20), dp(18), dp(24))
            setBackgroundColor(Color.parseColor("#F4F6F9"))
        }

        root.addView(label("蓝牙语音输入 BLE 版", 22f, true, blue))
        root.addView(label("手机输入法语音 -> 低功耗蓝牙 BLE -> 电脑自动粘贴", 13f, false,
            Color.parseColor("#607D8B")).apply {
            setPadding(0, dp(2), 0, dp(14))
        })

        statusText = label("蓝牙状态：初始化中...", 15f, true, Color.parseColor("#263238"))
        root.addView(statusText.apply { setPadding(0, 0, 0, dp(12)) })

        root.addView(label("扫描到的 BLE 设备", 14f, true))
        deviceSpinner = Spinner(this).apply { setPadding(0, dp(6), 0, dp(6)) }
        root.addView(deviceSpinner)

        val rowConnect = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, dp(8))
        }
        connectBtn = button("连接电脑") {
            val selected = devices.getOrNull(deviceSpinner.selectedItemPosition)
            if (selected != null) connectDevice(selected) else startScan(true)
        }
        val refreshBtn = button("扫描设备") { startScan(false) }
        val disconnectBtn = button("断开") { disconnect() }
        rowConnect.addView(connectBtn, LinearLayout.LayoutParams(0,
            LinearLayout.LayoutParams.WRAP_CONTENT, 1.3f))
        rowConnect.addView(refreshBtn, LinearLayout.LayoutParams(0,
            LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(8) })
        rowConnect.addView(disconnectBtn, LinearLayout.LayoutParams(0,
            LinearLayout.LayoutParams.WRAP_CONTENT, 0.8f).apply { leftMargin = dp(8) })
        root.addView(rowConnect)

        root.addView(label("先启动电脑端，再点「连接电脑」。无需系统配对，也无需 COM 口。",
            12f, false, Color.parseColor("#607D8B")).apply {
            setPadding(0, dp(2), 0, dp(8))
        })

        val voiceBtn = Button(this).apply {
            text = "用输入法语音输入"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            setBackgroundColor(blue)
            setOnClickListener { startImeVoice() }
        }
        root.addView(voiceBtn, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(72)).apply {
            topMargin = dp(6)
        })
        root.addView(label("点击上面按钮后，按输入法键盘上的麦克风说话（不再调用谷歌语音）",
            12f, false, Color.parseColor("#607D8B")).apply {
            setPadding(0, dp(4), 0, dp(4))
        })

        autoSend = CheckBox(this).apply {
            text = "输入法停顿 2.5 秒后自动发送"
            isChecked = true
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        }
        root.addView(autoSend)

        root.addView(label("语音文字（可手动修改后发送）", 14f, true))
        resultEdit = EditText(this).apply {
            hint = "点击蓝色按钮后，在此按输入法麦克风说话"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            minLines = 3
            maxLines = 6
            setBackgroundColor(Color.WHITE)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) { }
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { }
                override fun afterTextChanged(s: Editable?) {
                    if (!imeCaptureMode || !autoSend.isChecked) return
                    imeRunnable?.let { imeHandler.removeCallbacks(it) }
                    val text = s?.toString().orEmpty()
                    if (text.isBlank()) return
                    val task = Runnable {
                        if (imeCaptureMode && resultEdit.text.toString() == text) {
                            imeCaptureMode = false
                            if (sendRaw(text)) resultEdit.setText("")
                        }
                    }
                    imeRunnable = task
                    imeHandler.postDelayed(task, 2500)
                }
            })
        }
        root.addView(resultEdit, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        val row1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, 0)
        }
        row1.addView(button("发送文字") { sendEditText() },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row1.addView(button("发送回车") { sendRaw("C:ENTER") },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { leftMargin = dp(6) })
        row1.addView(button("选引擎识别") { pickRecognizer() },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { leftMargin = dp(6) })
        root.addView(row1)

        root.addView(label("电脑输入模式", 13f, true, Color.parseColor("#607D8B"))
            .apply { setPadding(0, dp(12), 0, dp(2)) })
        val row2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(4), 0, 0)
        }
        row2.addView(button("粘贴模式") { sendRaw("C:MODE_PASTE") },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row2.addView(button("逐字输入") { sendRaw("C:MODE_TYPE") },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { leftMargin = dp(6) })
        row2.addView(button("清空剪贴板") { sendRaw("C:CLEAR") },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { leftMargin = dp(6) })
        root.addView(row2)

        logText = label("", 12f, false, Color.parseColor("#607D8B")).apply {
            setPadding(dp(10), dp(10), dp(10), dp(10))
            setBackgroundColor(Color.parseColor("#E8EDF3"))
            gravity = Gravity.START
        }
        root.addView(logText, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = dp(16) })

        setContentView(ScrollView(this).apply { addView(root) })

        val manager = getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        btAdapter = manager?.adapter ?: BluetoothAdapter.getDefaultAdapter()
        bleScanner = btAdapter?.bluetoothLeScanner
        updateDeviceSpinner()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun label(text: String, sp: Float, bold: Boolean = false,
                      color: Int = Color.parseColor("#263238")): TextView {
        return TextView(this).apply {
            this.text = text
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
            if (bold) setTypeface(null, Typeface.BOLD)
            setTextColor(color)
        }
    }

    private fun button(text: String, action: (View) -> Unit): Button {
        return Button(this).apply {
            this.text = text
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setOnClickListener(action)
        }
    }

    private fun toast(text: String) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
    }

    private fun setStatus(text: String, color: Int = Color.parseColor("#263238")) {
        statusText.text = "蓝牙状态：$text"
        statusText.setTextColor(color)
    }

    private fun appendLog(line: String) {
        runOnUiThread {
            val cur = logText.text.toString()
            val lines = (cur + "\n" + line).trim().split("\n").takeLast(12)
            logText.text = lines.joinToString("\n")
        }
    }

    private fun ensurePermission(): Boolean {
        val permissions = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(
                android.Manifest.permission.BLUETOOTH_SCAN,
                android.Manifest.permission.BLUETOOTH_CONNECT
            )
        } else {
            emptyArray()
        }
        val missing = permissions.filter {
            checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), REQ_BT_PERMISSION)
            return false
        }
        return true
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_BT_PERMISSION) {
            if (grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }) {
                startScan(autoConnectAfterScan)
            } else {
                setStatus("蓝牙权限未授予", Color.parseColor("#C62828"))
                toast("请允许蓝牙扫描和连接权限")
            }
        }
    }

    private fun updateDeviceSpinner() {
        val names = devices.map { deviceName(it) }
        deviceSpinner.adapter = ArrayAdapter(this,
            android.R.layout.simple_spinner_item, names).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
    }

    private fun deviceName(device: BluetoothDevice): String {
        return try {
            val name = device.name
            if (name.isNullOrBlank()) device.address else "$name (${device.address.takeLast(5)})"
        } catch (_: SecurityException) {
            device.address
        }
    }

    private fun selectDevice(device: BluetoothDevice) {
        val index = devices.indexOfFirst { it.address == device.address }
        if (index >= 0) deviceSpinner.setSelection(index)
    }

    private fun startScan(connectWhenFound: Boolean) {
        if (!ensurePermission()) return
        val adapter = btAdapter
        if (adapter == null) {
            setStatus("本机不支持蓝牙", Color.parseColor("#C62828"))
            return
        }
        if (!adapter.isEnabled) {
            setStatus("请先打开手机蓝牙", Color.parseColor("#C62828"))
            toast("请先打开手机蓝牙")
            return
        }
        val scanner = bleScanner ?: adapter.bluetoothLeScanner
        if (scanner == null) {
            setStatus("本机不支持 BLE 扫描", Color.parseColor("#C62828"))
            return
        }

        stopScan()
        devices.clear()
        updateDeviceSpinner()
        autoConnectAfterScan = connectWhenFound
        scanning = true
        setStatus("正在扫描 BLE-Voice-Input ...", Color.parseColor("#E65100"))
        appendLog("开始 BLE 扫描")

        val filter = ScanFilter.Builder()
            .setServiceUuid(ParcelUuid(SERVICE_UUID))
            .build()
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .setReportDelay(0)
            .build()
        try {
            scanner.startScan(listOf(filter), settings, scanCallback)
        } catch (e: SecurityException) {
            scanning = false
            setStatus("没有蓝牙扫描权限", Color.parseColor("#C62828"))
            return
        } catch (e: Exception) {
            scanning = false
            setStatus("启动扫描失败：${e.message}", Color.parseColor("#C62828"))
            return
        }

        scanTimeoutRunnable = Runnable {
            stopScan()
            autoConnectAfterScan = false
            if (devices.isEmpty()) {
                setStatus("未找到电脑，请启动电脑端后重试", Color.parseColor("#C62828"))
                appendLog("扫描超时：未找到 BLE-Voice-Input")
                toast("未找到电脑。请确认电脑端已启动，并保持蓝牙打开")
            } else {
                setStatus("扫描完成，请选择设备后连接")
            }
        }
        mainHandler.postDelayed(scanTimeoutRunnable!!, SCAN_TIMEOUT_MS)
    }

    private fun stopScan() {
        scanTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        scanTimeoutRunnable = null
        if (!scanning) return
        scanning = false
        try {
            bleScanner?.stopScan(scanCallback)
        } catch (_: Exception) {
        }
    }

    private fun connectSelected() {
        val device = devices.getOrNull(deviceSpinner.selectedItemPosition)
        if (device == null) startScan(true) else connectDevice(device)
    }

    private fun connectDevice(device: BluetoothDevice) {
        if (!ensurePermission()) return
        val adapter = btAdapter
        if (adapter == null || !adapter.isEnabled) {
            toast("请先打开手机蓝牙")
            return
        }
        if (connecting || connected) disconnect()
        stopScan()
        reconnectRunnable?.let { mainHandler.removeCallbacks(it) }
        targetDevice = device
        connecting = true
        manualDisconnect = false
        reconnectAttempts = 0
        negotiatedMtu = 23
        clearWriteQueue()
        setStatus("正在连接 ${deviceName(device)} ...", Color.parseColor("#E65100"))
        appendLog("连接 BLE 设备：${deviceName(device)}")
        try {
            bluetoothGatt = device.connectGatt(this, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
            if (bluetoothGatt == null) {
                connecting = false
                setStatus("无法创建 GATT 连接", Color.parseColor("#C62828"))
            }
        } catch (e: SecurityException) {
            connecting = false
            setStatus("没有蓝牙连接权限", Color.parseColor("#C62828"))
        } catch (e: Exception) {
            connecting = false
            setStatus("连接失败：${e.message}", Color.parseColor("#C62828"))
        }
    }

    private fun scheduleReconnect() {
        reconnectAttempts += 1
        val device = targetDevice ?: return
        appendLog("${reconnectAttempts} 秒后尝试自动重连")
        reconnectRunnable = Runnable {
            if (manualDisconnect) return@Runnable
            runOnUiThread {
                setStatus("正在自动重连（$reconnectAttempts/3）...", Color.parseColor("#E65100"))
            }
            try {
                bluetoothGatt = device.connectGatt(this, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
            } catch (e: Exception) {
                appendLog("自动重连失败：${e.message}")
                if (reconnectAttempts < 3) scheduleReconnect()
            }
        }
        mainHandler.postDelayed(reconnectRunnable!!, reconnectAttempts * 1000L)
    }

    private fun disconnect() {
        manualDisconnect = true
        autoConnectAfterScan = false
        reconnectRunnable?.let { mainHandler.removeCallbacks(it) }
        stopScan()
        clearWriteQueue()
        try { bluetoothGatt?.disconnect() } catch (_: Exception) { }
        closeGatt()
        connected = false
        connecting = false
        connectBtn.text = "连接电脑"
        setStatus("蓝牙未连接", Color.parseColor("#607D8B"))
    }

    private fun closeGatt() {
        try { bluetoothGatt?.close() } catch (_: Exception) { }
        bluetoothGatt = null
        rxCharacteristic = null
        txCharacteristic = null
    }

    private fun clearWriteQueue() {
        synchronized(writeLock) {
            writeQueue.clear()
            writing = false
        }
    }

    private fun handleIncoming(characteristic: BluetoothGattCharacteristic, value: ByteArray) {
        if (characteristic.uuid == TX_UUID && value.isNotEmpty()) {
            appendLog("电脑：${value.toString(Charsets.UTF_8)}")
        }
    }

    private fun sendRaw(line: String): Boolean {
        if (!connected || bluetoothGatt == null || rxCharacteristic == null) {
            toast("请先点击「连接电脑」")
            return false
        }
        val bytes = (line + "\n").toByteArray(Charsets.UTF_8)
        val chunkSize = maxOf(20, negotiatedMtu - 3)
        synchronized(writeLock) {
            var offset = 0
            while (offset < bytes.size) {
                val end = minOf(offset + chunkSize, bytes.size)
                writeQueue.addLast(bytes.copyOfRange(offset, end))
                offset = end
            }
        }
        writeNextCharacteristic()
        appendLog("已发送：${line.take(60)}")
        return true
    }

    private fun writeNextCharacteristic() {
        val gatt = bluetoothGatt
        val characteristic = rxCharacteristic
        if (gatt == null || characteristic == null) {
            synchronized(writeLock) { writing = false }
            return
        }
        val chunk = synchronized(writeLock) {
            if (writing || writeQueue.isEmpty()) null else {
                writing = true
                writeQueue.first()
            }
        } ?: return

        characteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        val accepted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeCharacteristic(
                characteristic,
                chunk,
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            )
        } else {
            @Suppress("DEPRECATION")
            characteristic.value = chunk
            @Suppress("DEPRECATION")
            gatt.writeCharacteristic(characteristic)
        }
        if (!accepted) {
            synchronized(writeLock) {
                writing = false
                writeQueue.removeFirst()
            }
            writeNextCharacteristic()
        }
    }

    /** 拉起输入框与键盘，使用用户自己的输入法语音键，不再默认调用谷歌语音 */
    private fun startImeVoice() {
        imeCaptureMode = true
        resultEdit.setText("")
        resultEdit.requestFocus()
        resultEdit.post {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.showSoftInput(resultEdit, 0)
        }
        setStatus("请按输入法麦克风说话，停顿 2.5 秒自动发送", Color.parseColor("#1565C0"))
        appendLog("已切换到输入法语音模式")
    }

    private fun sendEditText() {
        imeCaptureMode = false
        imeRunnable?.let { imeHandler.removeCallbacks(it) }
        val text = resultEdit.text.toString()
        if (text.isBlank()) {
            toast("还没有识别到文字")
            return
        }
        if (sendRaw(text)) resultEdit.setText("")
    }

    /** 可选：手动指定手机上的语音识别引擎（如讯飞/百度/厂商引擎），不默认谷歌 */
    private fun pickRecognizer() {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
        val infos = try {
            packageManager.queryIntentActivities(intent, 0)
        } catch (e: Exception) {
            emptyList()
        }
        val seen = mutableSetOf<String>()
        val items = mutableListOf<Pair<String, String>>()
        for (info in infos) {
            val pkg = info.activityInfo.packageName
            if (seen.add(pkg)) {
                val name = info.activityInfo.loadLabel(packageManager)?.toString() ?: pkg
                items.add(name to pkg)
            }
        }
        if (items.isEmpty()) {
            toast("未找到识别引擎，请使用蓝色按钮的输入法语音模式")
            return
        }
        AlertDialog.Builder(this)
            .setTitle("选择语音识别引擎")
            .setItems(items.map { it.first }.toTypedArray()) { _, which ->
                startVoiceWithEngine(items[which].second)
            }
            .show()
    }

    @Suppress("DEPRECATION")
    private fun startVoiceWithEngine(pkg: String) {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            setPackage(pkg)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PROMPT, "请说话，识别后发送到电脑")
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        }
        startActivityForResult(intent, REQ_VOICE)
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_VOICE) return
        if (resultCode != RESULT_OK) {
            appendLog("语音识别已取消")
            return
        }
        val text = data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
            ?.firstOrNull().orEmpty()
        if (text.isBlank()) {
            appendLog("未识别到文字")
            return
        }
        resultEdit.setText(text)
        if (autoSend.isChecked) {
            if (sendRaw(text)) resultEdit.setText("")
        }
    }

    override fun onDestroy() {
        imeRunnable?.let { imeHandler.removeCallbacks(it) }
        reconnectRunnable?.let { mainHandler.removeCallbacks(it) }
        stopScan()
        disconnect()
        super.onDestroy()
    }
}
