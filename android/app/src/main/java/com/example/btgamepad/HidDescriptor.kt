package com.example.btgamepad

/**
 * HID 报告描述符：向主机声明「我是一台游戏手柄」。
 *
 * 这段字节是蓝牙 HID 的灵魂。主机（Windows / macOS / Linux / Android TV）
 * 在配对时会读取它，之后就按这里声明的格式去解析 APP 发过去的每一个报文。
 * 主机不需要安装任何驱动或软件 —— 系统内置 HID 驱动就能认。
 *
 * 报文布局（Report ID = 1，共 7 字节）：
 *   B0  X    左摇杆水平  0x00..0xFF，居中 0x80
 *   B1  Y    左摇杆垂直
 *   B2  Rx   右摇杆水平
 *   B3  Ry   右摇杆垂直
 *   B4  Hat  十字键 0..7 八个方向，8 = 松开
 *   B5  按钮 1..8 位图（bit0 = 按钮 1）
 *   B6  按钮 9..16 位图
 */
object HidDescriptor {

    const val REPORT_ID = 1
    const val REPORT_LENGTH = 7

    /** 从十六进制字符串构造描述符，避免 Kotlin Byte 字面量溢出 */
    private fun hidBytes(hex: String): ByteArray {
        val s = hex.replace(Regex("[^0-9A-Fa-f]"), "")
        require(s.length % 2 == 0) { "描述符十六进制长度必须为偶数" }
        return ByteArray(s.length / 2) { i ->
            s.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    /**
     * 逐行含义：
     *   05 01                                  Usage Page (Generic Desktop)
     *   09 05                                  Usage (Game Pad)
     *   A1 01                                  Collection (Application)
     *   85 01                                  Report ID (1)
     *   09 30 09 31 09 33 09 34               X / Y / Rx / Ry
     *   15 00 26 FF 00 75 08 95 04 81 02     4 个 8bit 绝对轴
     *   09 39 15 00 25 07 75 08 95 01 81 42  Hat switch
     *   05 09 19 01 29 10 ... 81 02          16 个 1bit 按钮
     *   C0                                     End Collection
     *
     * 注意：字符串里只能出现十六进制数字和空白，hidBytes() 会过滤其它字符，
     * 所以注释一律写在 KDoc 里，不要写进行内。
     */
    val GAMEPAD: ByteArray = hidBytes(
        """
        05 01 09 05 A1 01 85 01
        09 30 09 31 09 33 09 34
        15 00 26 FF 00 75 08 95 04 81 02
        09 39 15 00 25 07 75 08 95 01 81 42
        05 09 19 01 29 10 15 00 25 01 75 01 95 10 81 02
        C0
        """
    )

    /** 归一化摇杆值 (-1..1) → HID 轴值 0..255，居中 128 */
    fun axis(v: Float): Int {
        val c = v.coerceIn(-1f, 1f)
        return (128 + c * 127f).toInt().coerceIn(0, 255)
    }
}

/** 按钮位索引 */
object Btn {
    const val A = 0
    const val B = 1
    const val X = 2
    const val Y = 3
    const val L1 = 4
    const val R1 = 5
    const val L2 = 6
    const val R2 = 7
    const val SELECT = 8
    const val START = 9
    const val L3 = 10
    const val R3 = 11
    const val HOME = 12
}

/**
 * 手柄当前状态 → 7 字节报文。
 *
 * 线程安全是硬要求：触摸事件在 UI 线程写，HID 发包在独立的 report 线程读。
 * 若直接逐字段读写，会拼出「新 x + 旧 y」的撕裂帧，摇杆会自己抖一下 ——
 * 这也是「一卡一卡」的一个隐蔽来源。所有读写走同一把锁，report() 一次取完整快照。
 */
class GamepadState {
    private val lock = Any()
    private var x = 0f
    private var y = 0f
    private var rx = 0f
    private var ry = 0f
    private var hat = 8
    private var buttons = 0

    fun setLeft(nx: Float, ny: Float) = synchronized(lock) { x = nx; y = ny }
    fun setRight(nrx: Float, nry: Float) = synchronized(lock) { rx = nrx; ry = nry }
    fun setHat(v: Int) = synchronized(lock) { hat = v }
    fun setButton(bit: Int, down: Boolean) = synchronized(lock) {
        buttons = if (down) buttons or (1 shl bit) else buttons and (1 shl bit).inv()
    }

    fun report(): ByteArray = synchronized(lock) {
        byteArrayOf(
            HidDescriptor.axis(x).toByte(),
            HidDescriptor.axis(y).toByte(),
            HidDescriptor.axis(rx).toByte(),
            HidDescriptor.axis(ry).toByte(),
            hat.coerceIn(0, 8).toByte(),
            (buttons and 0xFF).toByte(),
            ((buttons shr 8) and 0xFF).toByte()
        )
    }

    fun hex(): String = report().joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }
}
