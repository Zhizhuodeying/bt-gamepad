package com.example.btgamepad

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHidDevice
import android.bluetooth.BluetoothHidDeviceAppSdpSettings
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.SystemClock
import androidx.core.content.ContextCompat
import java.util.concurrent.atomic.AtomicLong

/**
 * 把手机注册成一台蓝牙 HID 手柄（Android 9 / API 28+）。
 *
 * 状态机设计（关键）：不能只依赖 BluetoothHidDevice.Callback.onConnectionStateChanged。
 * 该回调在部分 ROM 上不上报 STATE_CONNECTED（AOSP 老问题），只靠它会让
 * connected 永远为 false → 一直显示「与主机断开」、永远不发包。
 * 因此这里用四个信号源共同判定：
 *   1) onAppStatusChanged(pluggedDevice) —— 系统明确告知虚拟线缆已插
 *   2) onConnectionStateChanged 回调
 *   3) ACTION_CONNECTION_STATE_CHANGED 广播（callback 兜底）
 *   4) sendReport() 返回 true —— 底层能发就说明链路通，自动自愈
 *
 * 流畅度相关的两个坑（本轮修复）：
 *   - 断开时**绝不能清 host**。send() 需要目标设备才能试探发包，清掉之后
 *     host 为 null → send() 直接 return false → 永远无法自愈，链路彻底死锁。
 *     现在断开只清 connected，host 保留；resetLink 后 host 为空时还会从已配对
 *     列表兜底解析目标。
 *   - 试探发包间隔从 500ms 降到 100ms，避免「断开后半秒才缓过来」的顿挫。
 *
 * 跨线程可见性：状态字段由 Binder 回调线程写、report 发包线程读，全部 @Volatile；
 * 计数用 AtomicLong，避免 ++ 丢计数。
 */
class HidGamepad(
    private val context: Context,
    private val reportProvider: () -> ByteArray,
    private val onStatus: (String) -> Unit,
    private val onEvent: (String) -> Unit = {}
) {

    private val adapter: BluetoothAdapter? = BluetoothAdapter.getDefaultAdapter()
    @Volatile private var proxy: BluetoothHidDevice? = null
    @Volatile private var host: BluetoothDevice? = null
    @Volatile private var pending = false

    @Volatile var registered = false
        private set
    @Volatile var connected = false
        private set
    @Volatile var profileAvailable = false
        private set
    @Volatile var lastError: String = ""
        private set

    /** 发包统计（跨线程，用原子类型） */
    private val sendOk = AtomicLong(0)
    private val sendFail = AtomicLong(0)
    private var failReported = false
    /** 未确认连接时的试探发包计数：20ms 一帧，每 5 帧 = 100ms 试一次 */
    private var probeTick = 0
    /** 状态去重：广播与 callback 常重复上报同一次事件 */
    @Volatile private var lastStateKey = ""
    private var receiverRegistered = false

    /** host 被清空时（重置链路后）从已配对列表兜底解析目标，500ms 查一次即可 */
    @Volatile private var cachedBonded: BluetoothDevice? = null
    private var bondedQueriedAt = 0L

    private fun log(msg: String) = onEvent(msg)

    /** 统一的连接状态入口，callback / 广播 / 虚拟线缆都走这里 */
    @SuppressLint("MissingPermission")
    private fun applyConnectionState(device: BluetoothDevice?, state: Int, source: String) {
        val addr = device?.address ?: "?"
        val key = "$addr:$state"
        if (key == lastStateKey) return          // 同一状态重复上报，忽略
        lastStateKey = key
        val name = device?.let { safeName(it) } ?: "未知设备"
        when (state) {
            BluetoothProfile.STATE_CONNECTED -> {
                connected = true
                if (device != null) host = device
                log("[$source] 已连接主机：$name → 恢复 50Hz 发包")
                onStatus("已连接主机：$name，现在可以操作了")
            }
            BluetoothProfile.STATE_CONNECTING -> {
                log("[$source] 正在连接：$name")
                onStatus("正在连接主机…")
            }
            BluetoothProfile.STATE_DISCONNECTING -> {
                log("[$source] 正在断开：$name")
                onStatus("正在断开…")
            }
            else -> {
                val was = connected
                connected = false
                // 关键：保留 host！清掉会让 send() 无法试探发包，形成永久死锁
                log("[$source] 与 $name 断开${if (was) "（此前已连接）" else ""} → 保留目标，100ms 试探重连")
                onStatus("与主机断开 → 正在自动重连（也可让电脑端重新连接）")
            }
        }
    }

    /** callback 兜底：部分 ROM 只发这个系统广播，不回调 onConnectionStateChanged */
    private val stateReceiver = object : BroadcastReceiver() {
        @SuppressLint("MissingPermission")
        override fun onReceive(ctx: Context, intent: Intent) {
            if (intent.action != BluetoothHidDevice.ACTION_CONNECTION_STATE_CHANGED) return
            val state = intent.getIntExtra(
                BluetoothProfile.EXTRA_STATE, BluetoothProfile.STATE_DISCONNECTED
            )
            @Suppress("DEPRECATION")
            val device = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
            log("收到 HID 连接广播：state=$state device=${device?.let { safeName(it) } ?: "?"}")
            applyConnectionState(device, state, "广播")
        }
    }

    private fun registerStateReceiver() {
        if (receiverRegistered) return
        val filter = IntentFilter(BluetoothHidDevice.ACTION_CONNECTION_STATE_CHANGED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(stateReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            context.registerReceiver(stateReceiver, filter)
        }
        receiverRegistered = true
        log("已监听 HID 连接状态广播（callback 兜底）")
    }

    private fun unregisterStateReceiver() {
        if (!receiverRegistered) return
        try { context.unregisterReceiver(stateReceiver) } catch (_: Exception) { }
        receiverRegistered = false
    }

    private val callback = object : BluetoothHidDevice.Callback() {

        override fun onAppStatusChanged(pluggedDevice: BluetoothDevice?, isRegistered: Boolean) {
            registered = isRegistered
            if (isRegistered) {
                if (pluggedDevice != null) {
                    // 系统明确告知「虚拟线缆已插在设备上」——这是最可靠的已连接信号
                    host = pluggedDevice
                    connected = true
                    lastStateKey = ""
                    log("注册时系统报告已有主机：${safeName(pluggedDevice)} → 判定已连接")
                    onStatus("HID 已注册 ✓ 主机 ${safeName(pluggedDevice)} 已连上，可以操作了")
                } else {
                    log("HID 设备已注册 ✓（当前无已连接主机）")
                    onStatus("HID 已注册 ✓ 点「发现」，让电脑搜你的手机蓝牙名称")
                }
            } else {
                // 系统注销注册：必须释放 profile，否则 start() 的防重入会永久挡住重注册
                registered = false
                connected = false
                host = null
                lastStateKey = ""
                proxy?.let { adapter?.closeProfileProxy(BluetoothProfile.HID_DEVICE, it) }
                proxy = null
                pending = false
                profileAvailable = false
                log("HID 注册被系统注销 → 已释放 profile，点「刷新」即可重新注册")
                onStatus("HID 注册被注销 → 点「刷新」重新注册（回前台也会自动重试）")
            }
        }

        @SuppressLint("MissingPermission")
        override fun onConnectionStateChanged(device: BluetoothDevice, state: Int) {
            applyConnectionState(device, state, "回调")
        }

        /**
         * 配对后主机会来要一次当前状态。
         * 描述符带 Report ID=1，Android 的 replyReport 会把 id 单独传下去，
         * 所以 data 里只放 7 字节报文，不要重复带 Report ID。
         */
        override fun onGetReport(device: BluetoothDevice, type: Byte, id: Byte, bufferSize: Int) {
            if (type == BluetoothHidDevice.REPORT_TYPE_INPUT) {
                val cur = reportProvider()
                val n = if (bufferSize > 0) bufferSize else cur.size
                val data = ByteArray(n)
                cur.copyInto(data, 0, 0, minOf(cur.size, n))
                proxy?.replyReport(device, type, id, data)
                log("GET_REPORT(input, id=$id, 请求 $bufferSize B) → 已回 ${data.size} B")
            } else {
                proxy?.reportError(device, BluetoothHidDevice.ERROR_RSP_UNSUPPORTED_REQ)
                log("GET_REPORT 非 input 类型($type) → 回 unsupported")
            }
        }

        override fun onSetReport(device: BluetoothDevice, type: Byte, id: Byte, data: ByteArray) {
            proxy?.reportError(device, BluetoothHidDevice.ERROR_RSP_UNSUPPORTED_REQ)
            log("SET_REPORT(type=$type, ${data.size} B) → 手柄无输出报表，回 unsupported")
        }

        /** 主机切换协议模式；握手由系统完成，这里只记录，不要误发 replyReport */
        override fun onSetProtocol(device: BluetoothDevice, protocol: Byte) {
            val p = when (protocol) {
                BluetoothHidDevice.PROTOCOL_REPORT_MODE -> "Report 模式"
                BluetoothHidDevice.PROTOCOL_BOOT_MODE -> "Boot 模式"
                else -> "未知($protocol)"
            }
            log("SET_PROTOCOL → $p（系统完成握手）")
        }

        override fun onInterruptData(device: BluetoothDevice, reportId: Byte, data: ByteArray) {
            log("收到主机中断数据 ${data.size} B（手柄无输出，忽略）")
        }

        override fun onVirtualCableUnplug(device: BluetoothDevice) {
            connected = false
            host = device          // 保留目标供试探重连，清掉就会死锁
            lastStateKey = ""
            log("主机拔出虚拟线缆：${safeName(device)} → 保留目标，100ms 试探重连")
            onStatus("主机拔出虚拟线缆 → 正在自动重连")
        }
    }

    private val profileListener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, p: BluetoothProfile) {
            if (profile != BluetoothProfile.HID_DEVICE) return
            pending = false
            profileAvailable = true
            proxy = p as BluetoothHidDevice
            log("系统 HID Device profile 已连接")
            register()
        }

        override fun onServiceDisconnected(profile: Int) {
            pending = false
            proxy = null
            profileAvailable = false
            registered = false
            connected = false
            host = null
            lastStateKey = ""
            log("系统 HID Device profile 断开")
            onStatus("蓝牙 HID profile 断开，重进 APP 或点「刷新」")
        }
    }

    @SuppressLint("MissingPermission")
    fun start() {
        registerStateReceiver()
        if (pending) return
        val a = adapter
        if (a == null) {
            lastError = "这台设备没有蓝牙适配器"
            onStatus(lastError)
            log(lastError)
            return
        }
        if (!a.isEnabled) {
            // 蓝牙被关过，proxy 已失效，必须清掉才能重新走完整流程
            proxy?.let { a.closeProfileProxy(BluetoothProfile.HID_DEVICE, it) }
            proxy = null
            registered = false
            connected = false
            host = null
            pending = false
            profileAvailable = false
            lastError = "系统蓝牙没打开"
            onStatus("系统蓝牙没打开 → 点「蓝牙」去设置里打开，回来会自动重试")
            log(lastError)
            return
        }
        if (proxy != null) {
            if (registered) {
                log("HID 已就绪，无需重复注册")
                return
            }
            // 关键修复：profile 还在但注册丢了 → 直接重新 registerApp，
            // 不要走 getProfileProxy（旧的防重入会在这里直接 return）
            log("profile 仍在但注册已丢失 → 直接重新 registerApp")
            register()
            return
        }
        pending = true
        log("正在获取系统 HID Device profile…")
        val ok = a.getProfileProxy(context, profileListener, BluetoothProfile.HID_DEVICE)
        if (!ok) {
            pending = false
            lastError = "getProfileProxy 失败：这台手机的 ROM 可能阉割了蓝牙 HID 设备能力"
            onStatus(lastError)
            log(lastError)
        } else {
            onStatus("正在连接系统 HID profile…")
        }
    }

    @SuppressLint("MissingPermission")
    private fun register() {
        val p = proxy ?: return

        // HID 1.11 §4.2：SDP 的 DeviceSubclass 必须与报告描述符一致。
        // SUBCLASS2_GAMEPAD = 2，配合描述符里的 Usage(Game Pad)，
        // 主机才会按「游戏控制器」加载 HID 驱动。
        val subclass = (BluetoothHidDevice.SUBCLASS1_NONE.toInt() or
                BluetoothHidDevice.SUBCLASS2_GAMEPAD.toInt()).toByte()
        val sdp = BluetoothHidDeviceAppSdpSettings(
            "BT Gamepad",                  // HID SDP 记录名
            "Virtual Bluetooth Gamepad",  // 描述
            "WorkBuddy",                   // 厂商
            subclass,
            HidDescriptor.GAMEPAD         // 报告描述符
        )
        val ok = p.registerApp(sdp, null, null, ContextCompat.getMainExecutor(context), callback)
        lastError = if (ok) "" else "registerApp() 失败：HID 槽位被占用或 ROM 不支持"
        log(if (ok) "registerApp ✓ 子类=GAMEPAD(0x02)，等待 onAppStatusChanged"
            else "registerApp ✗ $lastError")
        onStatus(if (ok) "正在向系统注册 HID 设备…" else lastError)
    }

    /**
     * 主动连回已配对主机。
     * 注意：HID 规范里由 HID Host（电脑）主导建立控制/中断通道，手机端 connect()
     * 返回 true 只代表「命令已发出」，不代表连上。Windows 没加载 HID 驱动时
     * 这条路必然没反应 —— 真正可靠的是让电脑端重新连接设备。
     */
    @SuppressLint("MissingPermission")
    fun connect(device: BluetoothDevice): Boolean {
        val p = proxy ?: return false
        if (!registered) {
            log("connect 被拒：HID 未注册 → 自动重新注册")
            onStatus("HID 未注册，正在重新注册…稍后再点一次「连接」")
            start()
            return false
        }
        host = device          // 记下目标，回调缺失时也能靠试探发包自愈
        lastStateKey = ""
        val issued = p.connect(device)
        val name = safeName(device)
        log("connect($name) 命令发出=$issued（true 只代表发出，不代表连上）")
        onStatus(
            if (issued) "已发起连接 $name；HID 由电脑端主导，若 3 秒后仍断开请在电脑上重新连接"
            else "connect 被系统拒绝 → 点「重置」，并让电脑端删除设备重新配对"
        )
        return issued
    }

    /** 一键重置：注销 → 释放 profile → 重新注册，用于卡死状态恢复 */
    fun resetLink() {
        log("重置链路：注销 → 释放 profile → 重新注册")
        stop()
        start()
        onStatus("已重置 → 让电脑端重新连接设备，或点「发现」重新配对")
    }

    /**
     * host 为 null 时（例如刚重置完）从已配对设备里兜底挑一个目标。
     * bondedDevices 是跨进程调用，500ms 查一次即可，不能进 20ms 热循环。
     */
    @SuppressLint("MissingPermission")
    private fun resolveTarget(): BluetoothDevice? {
        host?.let { return it }
        val now = SystemClock.elapsedRealtime()
        if (now - bondedQueriedAt < 500) return cachedBonded
        bondedQueriedAt = now
        cachedBonded = try {
            adapter?.bondedDevices?.firstOrNull()
        } catch (_: SecurityException) {
            null
        }
        return cachedBonded
    }

    /**
     * 由独立 report 线程每 20ms 调一次，也在输入变化的瞬间被即时帧调用。
     * 软门禁：未确认连接时每 100ms 试探一次 sendReport；
     * 一旦返回 true 就自动判定链路已连通并恢复全速发包。
     */
    @SuppressLint("MissingPermission")
    fun send(report: ByteArray): Boolean {
        if (!registered) return false
        val p = proxy ?: return false
        if (!connected) {
            probeTick++
            if (probeTick % 5 != 0) return false
        }
        val d = resolveTarget() ?: return false
        return try {
            val ok = p.sendReport(d, HidDescriptor.REPORT_ID, report)
            if (ok) {
                if (!connected) {
                    connected = true
                    host = d                  // 试探成功，把目标锁回来
                    lastStateKey = ""
                    log("sendReport 成功 → 自动判定链路已连通（回调未上报，已自愈）")
                    onStatus("链路已连通 ✓ 正在 50Hz 发包")
                } else if (host == null) {
                    host = d
                }
                sendOk.incrementAndGet()
                sendFail.set(0)
                failReported = false
            } else if (connected) {
                val n = sendFail.incrementAndGet()
                if (n == 10L && !failReported) {
                    failReported = true
                    log("连续 10 次 sendReport 返回 false → 链路可能已断")
                    onStatus("连续发包失败 → 看事件日志，必要时点「重置」")
                }
            }
            ok
        } catch (e: SecurityException) {
            log("sendReport SecurityException：${e.message}")
            onStatus("缺少蓝牙权限：${e.message}")
            false
        }
    }

    @SuppressLint("MissingPermission")
    fun pairedHosts(): List<BluetoothDevice> = adapter?.bondedDevices?.toList() ?: emptyList()

    @SuppressLint("MissingPermission")
    fun diagnostics(): String {
        val a = adapter ?: return "蓝牙适配器：这台设备没有"
        val on = try { a.isEnabled } catch (_: SecurityException) { false }
        val name = try { a.name ?: "未知" } catch (_: SecurityException) { "无权限读取" }
        val scan = try { a.scanMode } catch (_: SecurityException) { -1 }
        @Suppress("DEPRECATION")
        val scanText = when (scan) {
            BluetoothAdapter.SCAN_MODE_CONNECTABLE_DISCOVERABLE -> "可被发现 ✓"
            BluetoothAdapter.SCAN_MODE_CONNECTABLE -> "仅可连接（点「发现」）"
            else -> "不可发现"
        }
        val hidText = when {
            registered -> "HID 已注册 ✓"
            profileAvailable -> "HID profile 就绪 / 注册未完成"
            else -> "HID profile 未就绪 ✗"
        }
        val link = if (connected) "连接：已连通 ✓" else "连接：未连通（100ms 试探重连中）"
        val hostText = host?.let { "主机：${safeName(it)}" } ?: "主机：待解析"
        return "本机蓝牙名：$name  |  蓝牙：${if (on) "开" else "关 ✗"}  |  $scanText  |  $hidText  |  $link  |  $hostText" +
                "  |  发包 ${sendOk.get()} 成功 / ${sendFail.get()} 失败" +
                if (lastError.isNotEmpty()) "  |  $lastError" else ""
    }

    @SuppressLint("MissingPermission")
    fun stop() {
        proxy?.let { p ->
            host?.let { p.disconnect(it) }
            p.unregisterApp()
        }
        adapter?.closeProfileProxy(BluetoothProfile.HID_DEVICE, proxy)
        proxy = null
        host = null
        pending = false
        registered = false
        connected = false
        profileAvailable = false
        lastStateKey = ""
        cachedBonded = null
        unregisterStateReceiver()
        log("已注销 HID 设备并释放 profile")
    }

    @SuppressLint("MissingPermission")
    fun safeName(d: BluetoothDevice): String = try {
        d.name ?: d.address
    } catch (_: SecurityException) {
        "未知设备"
    }
}
