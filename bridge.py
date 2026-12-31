"""
电脑端接收脚本 —— 让网页手柄今晚就能控制电脑游戏。

用法:
    pip install pynput websockets
    python bridge.py

然后手机（或电脑浏览器）打开 index.html，在 Wi-Fi 模式里填屏幕上打印的
ws://地址:8765，连上后网页每 20ms 发一条 7 字节 HID 报告，本脚本把它
翻译成键盘按键 + 鼠标移动注入到系统。

这是「应用层转发」路线，不是真蓝牙：接收端要装这个脚本。
真蓝牙免驱方案请用 android/ 里的 Android 工程。
"""

import asyncio
import json
import socket
import sys

try:
    from websockets.asyncio.server import serve
except ImportError:
    try:
        from websockets import serve
    except ImportError:
        print("缺少依赖，请先执行: pip install pynput websockets")
        sys.exit(1)

try:
    from pynput.keyboard import Controller as Keyboard, Key
    from pynput.mouse import Controller as Mouse
except ImportError:
    print("缺少依赖，请先执行: pip install pynput websockets")
    sys.exit(1)

kb = Keyboard()
mouse = Mouse()
pressed = set()

# 按钮位 -> 键位（与 index.html 的键盘映射保持一致）
BUTTON_KEYS = {
    0: Key.space,   # A
    1: "j",         # B
    2: "k",         # X
    3: "l",         # Y
    4: "q",         # L1
    5: "e",         # R1
    6: "z",         # L2
    7: "c",         # R2
    8: Key.tab,     # SELECT
    9: Key.enter,   # START
    10: "u",        # L3
    11: "o",        # R3
    12: Key.esc,    # HOME
}

HAT_KEYS = {
    0: (Key.up,),
    1: (Key.up, Key.right),
    2: (Key.right,),
    3: (Key.right, Key.down),
    4: (Key.down,),
    5: (Key.down, Key.left),
    6: (Key.left,),
    7: (Key.left, Key.up),
}


def apply(report):
    global pressed
    if not isinstance(report, list) or len(report) < 7:
        return
    x, y, rx, ry, hat, b0, b1 = [int(v) & 0xFF for v in report[:7]]

    want = set()
    # 左摇杆是模拟量，键盘只能表达开关，用阈值转 WASD
    if x < 0x60:
        want.add("a")
    elif x > 0xA0:
        want.add("d")
    if y < 0x60:
        want.add("w")
    elif y > 0xA0:
        want.add("s")

    for k in HAT_KEYS.get(hat, ()):
        want.add(k)

    bits = b0 | (b1 << 8)
    for bit, key in BUTTON_KEYS.items():
        if bits & (1 << bit):
            want.add(key)

    for k in pressed - want:
        try:
            kb.release(k)
        except Exception:
            pass
    for k in want - pressed:
        try:
            kb.press(k)
        except Exception:
            pass
    pressed = want

    # 右摇杆 -> 相对鼠标移动（控制视角）
    dx = (rx - 128) / 10.0
    dy = (ry - 128) / 10.0
    if abs(dx) > 0.4 or abs(dy) > 0.4:
        try:
            mouse.move(round(dx), round(dy))
        except Exception:
            pass


def release_all():
    global pressed
    for k in list(pressed):
        try:
            kb.release(k)
        except Exception:
            pass
    pressed.clear()


async def handle(ws, path=None):
    print("[+] 手柄已连接")
    try:
        async for msg in ws:
            try:
                apply(json.loads(msg).get("r", []))
            except Exception as exc:
                print("[!] 报文解析失败:", exc)
    finally:
        release_all()
        print("[-] 手柄已断开")


def local_ip():
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("8.8.8.8", 80))
        ip = s.getsockname()[0]
        s.close()
        return ip
    except Exception:
        try:
            return socket.gethostbyname(socket.gethostname())
        except Exception:
            return "127.0.0.1"


async def main():
    addr = "ws://%s:8765" % local_ip()
    print("=" * 52)
    print("  网页手柄 Wi-Fi 地址:  " + addr)
    print("  电脑和手机必须连同一个 Wi-Fi")
    print("  按 Ctrl+C 退出")
    print("=" * 52)
    async with serve(handle, "0.0.0.0", 8765):
        await asyncio.Future()


if __name__ == "__main__":
    try:
        asyncio.run(main())
    except KeyboardInterrupt:
        release_all()
        print("\n已退出")
