package com.example.btgamepad

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.Spinner
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

class MainActivity : AppCompatActivity() {

    private lateinit var hid: HidGamepad
    private lateinit var statusFull: TextView      // 面板里显示完整状态
    private lateinit var miniStatus: TextView      // 左上角触发胶囊（短状态）
    private lateinit var configPanel: View         // 默认隐藏的配置面板
    private lateinit var diag: TextView
    private lateinit var reportView: TextView
    private lateinit var logView: TextView
    private lateinit var hostSpinner: Spinner

    private val state = GamepadState()
    private val dpad = BooleanArray(4) // up, right, down, left

    /**
     * 流畅度关键：发包循环跑在**独立线程**，绝不占 UI 线程。
     * 旧版把 20ms 循环放在主 Looper 上，跟触摸事件、摇杆 invalidate、
     * 每帧 setText、每 0.5s 的蓝牙 binder 调用抢同一条线程，
     * 一旦手指连续滑动就会排队漂移，20ms 变成 40~60ms —— 这就是「一卡一卡」。
     */
    private val uiHandler = Handler(Looper.getMainLooper())
    private val reportThread = HandlerThread("hid-report").apply { start() }
    private val reportHandler = Handler(reportThread.looper)

    private val logLines = mutableListOf<String>()
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
    private var hosts = emptyList<android.bluetooth.BluetoothDevice>()
    @Volatile private var panelOpen = false
    @Volatile private var shortStatus = "初始化…"

    companion object {
        const val PERIOD_MS = 20L        // 50Hz 定时保活
        const val MIN_FLUSH_GAP_MS = 8L // 即时帧最小间隔，防止触摸 MOVE 淹没蓝牙栈
    }

    /** 发包节奏诊断：只统计定时帧的间隔偏差，即时帧不计入 */
    private var lastTickAt = 0L
    private var nextTickAt = 0L
    private var jitterSum = 0L
    private var jitterMax = 0L
    private var jitterCount = 0
    private var diagTick = 0

    /** 输入变化时立刻补一帧：消除「按下后要等最多 20ms 才发」的相位延迟 */
    private var lastFlushAt = 0L
    private val flushRunnable = Runnable {
        lastFlushAt = SystemClock.elapsedRealtime()
        emit()
    }

    private fun emit() {
        hid.send(state.report())
    }

    /**
     * 去抖 + 尾部必发：连续 MOVE 时不断重排最后一次，
     * 保证按下 / 松开这种单次事件绝不会被节流丢掉。
     */
    private fun flushNow() {
        reportHandler.removeCallbacks(flushRunnable)
        val wait = MIN_FLUSH_GAP_MS - (SystemClock.elapsedRealtime() - lastFlushAt)
        if (wait > 0) reportHandler.postDelayed(flushRunnable, wait)
        else reportHandler.post(flushRunnable)
    }

    /** 精准调度：用绝对时间轴对齐，不让某一次的迟到累积成长期漂移 */
    private val tick = object : Runnable {
        override fun run() {
            val now = SystemClock.elapsedRealtime()
            if (lastTickAt > 0) recordJitter(now - lastTickAt)
            lastTickAt = now
            emit()
            if (++diagTick % 10 == 0) updateUi()   // 每 200ms 刷一次界面，且只有面板打开才写

            val now2 = SystemClock.elapsedRealtime()
            nextTickAt += PERIOD_MS
            if (nextTickAt < now2) nextTickAt = now2 + PERIOD_MS
            reportHandler.postDelayed(this, (nextTickAt - now2).coerceAtLeast(0L))
        }
    }

    /** 最近 100 帧里，每帧间隔相对 20ms 的偏差（毫秒） */
    private fun recordJitter(gap: Long) {
        val dev = abs(gap - PERIOD_MS).coerceAtMost(200L)
        jitterSum += dev
        jitterCount++
        if (dev > jitterMax) jitterMax = dev
        if (jitterCount >= 100) {
            jitterSum = dev
            jitterCount = 1
            jitterMax = dev
        }
    }

    private fun perfText(): String {
        val avg = if (jitterCount > 0) jitterSum / jitterCount else 0L
        return "回报 50Hz · 抖动 ±${avg}ms（峰值 ${jitterMax}ms）"
    }

    /** 诊断里的蓝牙 API 调用放在 report 线程算，主线程只做一次 setText */
    private fun updateUi() {
        if (!panelOpen) return
        val hex = state.hex()
        val text = hid.diagnostics() + "  |  " + perfText()
        uiHandler.post {
            reportView.text = hex
            diag.text = text
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        statusFull = findViewById(R.id.statusFull)
        miniStatus = findViewById(R.id.miniStatus)
        configPanel = findViewById(R.id.configPanel)
        diag = findViewById(R.id.diag)
        reportView = findViewById(R.id.report)
        logView = findViewById(R.id.logView)
        hostSpinner = findViewById(R.id.hostSpinner)

        hid = HidGamepad(
            this,
            { state.report() },
            { msg -> setStatus(msg) },
            { msg -> appendLog(msg) }
        )

        appendLog("APP 启动 · 报文 7 字节 / Report ID 1 / SDP 子类 GAMEPAD")
        appendLog("发包已移至独立线程 + 输入即时帧，面板里可看「抖动 ±Xms」")
        appendLog("提示：电脑列表显示「手机」是正常的（CoD 限制），看日志判断真实连接")

        findViewById<JoystickView>(R.id.stickL).onChange = { x, y ->
            state.setLeft(x, y)
            flushNow()
        }
        findViewById<JoystickView>(R.id.stickR).onChange = { x, y ->
            state.setRight(x, y)
            flushNow()
        }

        bindHold(R.id.btnA, Btn.A)
        bindHold(R.id.btnB, Btn.B)
        bindHold(R.id.btnX, Btn.X)
        bindHold(R.id.btnY, Btn.Y)
        bindHold(R.id.btnL1, Btn.L1)
        bindHold(R.id.btnR1, Btn.R1)
        bindHold(R.id.btnL2, Btn.L2)
        bindHold(R.id.btnR2, Btn.R2)
        bindHold(R.id.btnSelect, Btn.SELECT)
        bindHold(R.id.btnStart, Btn.START)
        bindHold(R.id.btnHome, Btn.HOME)
        bindHold(R.id.btnL3, Btn.L3)
        bindHold(R.id.btnR3, Btn.R3)

        bindDpad(R.id.dpUp, 0)
        bindDpad(R.id.dpRight, 1)
        bindDpad(R.id.dpDown, 2)
        bindDpad(R.id.dpLeft, 3)

        // 隐藏式配置开关：左上角胶囊 / 面板里的「收起」
        miniStatus.setOnClickListener { togglePanel() }
        findViewById<Button>(R.id.btnToggle).setOnClickListener { togglePanel() }

        findViewById<Button>(R.id.btnDiscover).setOnClickListener { makeDiscoverable() }
        findViewById<Button>(R.id.btnBtSettings).setOnClickListener { openBtSettings() }
        findViewById<Button>(R.id.btnRefresh).setOnClickListener {
            if (!hid.registered) hid.start()
            refreshHosts()
            refreshDiag()
            appendLog("手动刷新：注册状态 = ${hid.registered}")
        }
        findViewById<Button>(R.id.btnConnect).setOnClickListener {
            val pos = hostSpinner.selectedItemPosition
            if (pos in hosts.indices) {
                val d = hosts[pos]
                appendLog("手动连接：选中第 ${pos + 1} 项 → ${hid.safeName(d)}")
                hid.connect(d)
                // connect() 返回 true 只代表命令发出，3 秒后复查真实状态
                uiHandler.postDelayed({
                    if (hid.connected) {
                        appendLog("3 秒检查：已连通 ✓")
                    } else {
                        appendLog("3 秒后仍未连通 → 手机端 connect 常无效，需电脑端重新连接")
                        setStatus("仍未连上 → 在电脑蓝牙设备里点「连接」，或删除后重新配对")
                    }
                    refreshDiag()
                }, 3000)
            } else {
                setStatus("没有已配对主机，先点「发现」让电脑/电视来配对")
                appendLog("已配对列表为空，无法 connect")
            }
        }
        findViewById<Button>(R.id.btnStop).setOnClickListener {
            hid.resetLink()
            setStatus("已重置链路 → 让电脑端重新连接设备")
            refreshDiag()
        }

        ensurePermissions()
        nextTickAt = SystemClock.elapsedRealtime()
        reportHandler.post(tick)
        // 4 秒后如果还没注册成功，给出明确结论，别让用户干等
        uiHandler.postDelayed({
            if (!hid.registered) {
                setStatus("⚠ HID 还没注册成功：${hid.lastError.ifEmpty { "系统没有回调注册结果" }}。" +
                        "多半是这台手机的 ROM 没开放蓝牙 HID 设备能力（Android 9+ 才行）")
                appendLog("4 秒超时：HID 仍未注册")
                refreshDiag()
            }
        }, 4000)
    }

    /** 状态统一入口：全文进面板，短版进胶囊 */
    private fun setStatus(msg: String) {
        shortStatus = if (msg.length > 24) msg.take(23) + "…" else msg
        runOnUiThread {
            statusFull.text = msg
            updatePill()
        }
    }

    /** 连接事件日志：最近 16 行，带时间戳，用来定位掉线原因 */
    private fun appendLog(msg: String) {
        val line = "${timeFmt.format(Date())}  $msg"
        val text = synchronized(logLines) {
            logLines.add(line)
            while (logLines.size > 16) logLines.removeAt(0)
            logLines.joinToString("\n")
        }
        uiHandler.post { logView.text = text }
    }

    private fun updatePill() {
        miniStatus.text = (if (panelOpen) "收起 ▴  ·  " else "设置 ▾  ·  ") + shortStatus
    }

    /** 展开 / 收起配置面板；收起后整个屏幕都是手柄区 */
    private fun togglePanel() {
        panelOpen = !panelOpen
        configPanel.visibility = if (panelOpen) View.VISIBLE else View.GONE
        updatePill()
        if (panelOpen) {
            refreshDiag()
            refreshHosts()
        }
    }

    /** 手机自己的蓝牙名称 —— 主机蓝牙列表里显示的是它，不是 "BT Gamepad" */
    @SuppressLint("MissingPermission")
    private fun adapterName(): String = try {
        BluetoothAdapter.getDefaultAdapter()?.name ?: "本机蓝牙名称"
    } catch (_: SecurityException) {
        "（需蓝牙权限才能读名称）"
    }

    @SuppressLint("MissingPermission")
    private fun makeDiscoverable() {
        val a = BluetoothAdapter.getDefaultAdapter()
        if (a == null) {
            setStatus("这台设备没有蓝牙适配器")
            return
        }
        if (!a.isEnabled) {
            setStatus("系统蓝牙没打开 → 先点「蓝牙」，打开后回来会自动重试")
            openBtSettings()
            return
        }
        if (!hid.registered) {
            hid.start()
            setStatus("HID 还没注册，正在重试…稍等 1 秒再点一次「发现」")
            return
        }
        val name = adapterName()
        @Suppress("DEPRECATION")
        val intent = Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE)
            .putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 300)
        @Suppress("DEPRECATION")
        startActivityForResult(intent, 2001)
        setStatus("已弹出可被发现请求 → 点允许，然后去电脑蓝牙设置里搜「$name」")
        appendLog("请求可被发现 300 秒：搜「$name」；旧配对必须先删除")
    }

    private fun openBtSettings() {
        try {
            startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
        } catch (e: Exception) {
            setStatus("打不开系统蓝牙设置：${e.message}")
        }
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != 2001) return
        val name = adapterName()
        if (resultCode == 0) {
            setStatus("你取消了「可被发现」，主机搜不到这台手机")
            appendLog("可被发现被取消")
        } else {
            setStatus("可被发现约 $resultCode 秒 → 电脑里搜「$name」并配对；" +
                    "若之前配过对，请先在电脑端删除旧设备再搜")
            appendLog("可被发现 $resultCode 秒 · 电脑端搜「$name」")
            appendLog("⚠ Windows 缓存旧描述符：改版后必须「删除设备 → 重新配对」")
            if (!hid.registered) hid.start()
            refreshHosts()
        }
        refreshDiag()
    }

    private fun bindHold(id: Int, bit: Int) {
        val v = findViewById<View>(id)
        v.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.isPressed = true
                    state.setButton(bit, true)
                    flushNow()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.isPressed = false
                    state.setButton(bit, false)
                    flushNow()
                }
            }
            true
        }
    }

    private fun bindDpad(id: Int, index: Int) {
        val v = findViewById<View>(id)
        v.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.isPressed = true
                    dpad[index] = true
                    updateHat()
                    flushNow()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.isPressed = false
                    dpad[index] = false
                    updateHat()
                    flushNow()
                }
            }
            true
        }
    }

    /** HID Hat switch：0=上 1=右上 2=右 3=右下 4=下 5=左下 6=左 7=左上，8=松开 */
    private fun updateHat() {
        val u = dpad[0]
        val r = dpad[1]
        val d = dpad[2]
        val l = dpad[3]
        state.setHat(
            when {
                u && r -> 1
                r && d -> 3
                d && l -> 5
                l && u -> 7
                u -> 0
                r -> 2
                d -> 4
                l -> 6
                else -> 8
            }
        )
    }

    private fun neededPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_ADVERTISE
            )
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

    private fun permissionsGranted(): Boolean = neededPermissions().all {
        ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
    }

    private fun ensurePermissions() {
        if (permissionsGranted()) {
            appendLog("蓝牙权限已授予，开始注册 HID")
            hid.start()
            refreshHosts()
        } else {
            ActivityCompat.requestPermissions(this, neededPermissions(), 1001)
            setStatus("正在申请蓝牙权限…")
            appendLog("正在申请蓝牙权限")
        }
        refreshDiag()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 1001 && grantResults.isNotEmpty() &&
            grantResults.all { it == PackageManager.PERMISSION_GRANTED }
        ) {
            appendLog("蓝牙权限已授予")
            hid.start()
            refreshHosts()
        } else {
            setStatus("蓝牙权限被拒绝，无法注册 HID 设备（可在系统设置里手动授予）")
            appendLog("蓝牙权限被拒绝 ✗")
        }
        refreshDiag()
    }

    /** 从系统蓝牙设置 / 后台回来时，自动补一次注册 */
    override fun onResume() {
        super.onResume()
        appendLog("回到前台")
        if (permissionsGranted() && !hid.registered) hid.start()
        refreshHosts()
        refreshDiag()
    }

    /** 退后台会注销 HID 注册 —— 明确记一条，别让用户以为是无故掉线 */
    override fun onStop() {
        super.onStop()
        appendLog("进入后台 → 系统可能注销 HID 注册，回前台会自动重试")
    }

    private fun refreshDiag() {
        reportHandler.post {
            val text = hid.diagnostics() + "  |  " + perfText()
            uiHandler.post { diag.text = text }
        }
    }

    @SuppressLint("MissingPermission")
    private fun refreshHosts() {
        hosts = hid.pairedHosts()
        val names = hosts.map { d ->
            val n = try { d.name ?: "未知设备" } catch (_: SecurityException) { "未知设备" }
            "$n  ${d.address}"
        }
        hostSpinner.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            names.ifEmpty { listOf("（暂无已配对设备）") }
        )
    }

    override fun onDestroy() {
        reportHandler.removeCallbacks(tick)
        reportHandler.removeCallbacks(flushRunnable)
        reportThread.quitSafely()
        hid.stop()
        super.onDestroy()
    }
}
