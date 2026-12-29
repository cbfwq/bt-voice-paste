package com.example.voicebt

import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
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
import java.io.IOException
import java.io.OutputStream
import java.util.UUID

class MainActivity : Activity() {

    private val sppUuid: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")

    private lateinit var statusText: TextView
    private lateinit var logText: TextView
    private lateinit var deviceSpinner: Spinner
    private lateinit var resultEdit: EditText
    private lateinit var autoSend: CheckBox
    private lateinit var listenMode: CheckBox
    private lateinit var connectBtn: Button

    private var btAdapter: BluetoothAdapter? = null
    private val devices = mutableListOf<BluetoothDevice>()
    private var btSocket: BluetoothSocket? = null
    private var outStream: OutputStream? = null
    private var connecting = false
    private var imeCaptureMode = false
    private val imeHandler = Handler(Looper.getMainLooper())
    private var imeRunnable: Runnable? = null

    companion object {
        private const val REQ_BT_PERMISSION = 1001
        private const val REQ_VOICE = 1002
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val blue = Color.parseColor("#1565C0")

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(20), dp(18), dp(24))
            setBackgroundColor(Color.parseColor("#F4F6F9"))
        }

        root.addView(label("蓝牙语音输入", 22f, true, blue))
        root.addView(label("手机输入法语音 -> 蓝牙串口 -> 电脑自动粘贴", 13f, false,
            Color.parseColor("#607D8B")).apply {
            setPadding(0, dp(2), 0, dp(14))
        })

        statusText = label("蓝牙状态：初始化中...", 15f, true, Color.parseColor("#263238"))
        root.addView(statusText.apply { setPadding(0, 0, 0, dp(12)) })

        root.addView(label("已配对的蓝牙设备", 14f, true))
        deviceSpinner = Spinner(this).apply { setPadding(0, dp(6), 0, dp(6)) }
        root.addView(deviceSpinner)

        val rowConnect = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, dp(8))
        }
        connectBtn = button("连接电脑") {
            if (listenMode.isChecked) startListen() else connectSelected()
        }
        val refreshBtn = button("刷新设备") { loadDevices() }
        val disconnectBtn = button("断开") { disconnect() }
        rowConnect.addView(connectBtn, LinearLayout.LayoutParams(0,
            LinearLayout.LayoutParams.WRAP_CONTENT, 1.3f))
        rowConnect.addView(refreshBtn, LinearLayout.LayoutParams(0,
            LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(8) })
        rowConnect.addView(disconnectBtn, LinearLayout.LayoutParams(0,
            LinearLayout.LayoutParams.WRAP_CONTENT, 0.8f).apply { leftMargin = dp(8) })
        root.addView(rowConnect)

        listenMode = CheckBox(this).apply {
            text = "监听模式（由电脑主动连接，用于传出串口）"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setOnCheckedChangeListener { _, checked ->
                connectBtn.text = if (checked) "开始监听" else "连接电脑"
            }
        }
        root.addView(listenMode)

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

        btAdapter = (getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
            ?: BluetoothAdapter.getDefaultAdapter()
        loadDevices()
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
        val cur = logText.text.toString()
        val lines = (cur + "\n" + line).trim().split("\n").takeLast(12)
        logText.text = lines.joinToString("\n")
    }

    private fun ensurePermission(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT)
            != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(
                arrayOf(android.Manifest.permission.BLUETOOTH_CONNECT),
                REQ_BT_PERMISSION)
            return false
        }
        return true
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_BT_PERMISSION) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                loadDevices()
            } else {
                setStatus("蓝牙权限未授予", Color.parseColor("#C62828"))
                toast("请允许蓝牙连接权限")
            }
        }
    }

    private fun loadDevices() {
        if (!ensurePermission()) return
        val adapter = btAdapter
        if (adapter == null) {
            setStatus("本机不支持蓝牙", Color.parseColor("#C62828"))
            return
        }
        devices.clear()
        try {
            devices.addAll(adapter.bondedDevices.sortedBy { it.name ?: "" })
        } catch (e: SecurityException) {
            setStatus("读取蓝牙设备失败：${e.message}", Color.parseColor("#C62828"))
            return
        }
        val names = devices.map { "${it.name ?: "未知设备"} (${it.address})" }
        deviceSpinner.adapter = ArrayAdapter(this,
            android.R.layout.simple_spinner_item, names).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        if (devices.isEmpty()) {
            setStatus("未找到已配对设备，请先在手机蓝牙设置中配对电脑",
                Color.parseColor("#E65100"))
        } else {
            setStatus("已找到 ${devices.size} 个已配对设备，请选择电脑并连接")
        }
    }

    private fun connectSelected() {
        if (!ensurePermission()) return
        if (connecting) return
        val adapter = btAdapter
        if (adapter == null || !adapter.isEnabled) {
            toast("请先打开手机蓝牙")
            return
        }
        val dev = devices.getOrNull(deviceSpinner.selectedItemPosition)
        if (dev == null) {
            toast("请先配对电脑蓝牙")
            return
        }
        connecting = true
        disconnect()
        val devName = dev.name ?: dev.address
        setStatus("正在连接 $devName ...", Color.parseColor("#E65100"))
        Thread {
            var sock: BluetoothSocket? = null
            try {
                sock = dev.createRfcommSocketToServiceRecord(sppUuid)
                try {
                    sock!!.connect()
                } catch (e: IOException) {
                    try { sock?.close() } catch (_: Exception) { }
                    sock = dev.createInsecureRfcommSocketToServiceRecord(sppUuid)
                    sock!!.connect()
                }
                outStream = sock!!.outputStream
                btSocket = sock
                runOnUiThread {
                    setStatus("已连接：$devName", Color.parseColor("#2E7D32"))
                    appendLog("蓝牙串口已连接：$devName")
                }
            } catch (e: Exception) {
                try { sock?.close() } catch (_: Exception) { }
                runOnUiThread {
                    setStatus("连接失败：${e.message ?: "无法建立串口"}",
                        Color.parseColor("#C62828"))
                    appendLog("连接失败：${e.message}")
                    toast("连接失败：请确认电脑已配对并启用「串行端口」服务")
                }
            } finally {
                connecting = false
            }
        }.start()
    }

    private fun startListen() {
        if (!ensurePermission()) return
        val adapter = btAdapter
        if (adapter == null || !adapter.isEnabled) {
            toast("请先打开手机蓝牙")
            return
        }
        disconnect()
        setStatus("正在监听，等待电脑连接...", Color.parseColor("#E65100"))
        Thread {
            try {
                val server: BluetoothServerSocket =
                    adapter.listenUsingRfcommWithServiceRecord("VoiceBT", sppUuid)
                val sock = server.accept(60000)
                try { server.close() } catch (_: Exception) { }
                if (sock != null) {
                    outStream = sock.outputStream
                    btSocket = sock
                    val name = try {
                        sock.remoteDevice.name ?: sock.remoteDevice.address
                    } catch (_: Exception) { "电脑" }
                    runOnUiThread {
                        setStatus("已连接：$name", Color.parseColor("#2E7D32"))
                        appendLog("蓝牙串口已连接（监听模式）：$name")
                    }
                } else {
                    runOnUiThread {
                        setStatus("监听超时，未收到电脑连接", Color.parseColor("#C62828"))
                        appendLog("监听超时（60 秒）")
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    setStatus("监听失败：${e.message ?: "未知错误"}", Color.parseColor("#C62828"))
                    appendLog("监听失败：${e.message}")
                }
            }
        }.start()
    }

    private fun disconnect() {
        try { outStream?.close() } catch (_: Exception) { }
        try { btSocket?.close() } catch (_: Exception) { }
        outStream = null
        btSocket = null
        setStatus("蓝牙未连接", Color.parseColor("#607D8B"))
    }

    private fun sendRaw(line: String): Boolean {
        val os = outStream
        if (os == null) {
            toast("请先点击「连接电脑」")
            return false
        }
        return try {
            os.write((line + "\n").toByteArray(Charsets.UTF_8))
            os.flush()
            appendLog("已发送：${line.take(60)}")
            true
        } catch (e: IOException) {
            disconnect()
            appendLog("发送失败：${e.message}")
            toast("发送失败，蓝牙已断开，请重新连接")
            false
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
}
