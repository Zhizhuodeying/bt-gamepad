# 蓝牙手柄（bt-gamepad）

让手机或网页变成游戏手柄，控制电脑游戏 / 安卓设备。包含两条路线：

## 路线一：网页 + 电脑接收脚本（应用层转发，免驱动）

1. 安装依赖：`pip install pynput websockets`
2. 运行 `python bridge.py`，终端会打印一个 `ws://地址:8765`
3. 用浏览器打开 `index.html`，在 Wi-Fi 模式填入该地址
4. 连上后网页每 20ms 发送 7 字节 HID 报告，脚本翻译成键盘按键 + 鼠标移动注入系统

## 路线二：Android 真蓝牙工程（免中转）

`android/` 目录下是 Kotlin 编写的 Android 工程，用 Bluetooth HID 直接模拟手柄，无需电脑端脚本。

## 其他文件

- `make_icon.py`：生成应用图标
- `icon-check.html` / `layout-preview.html` / `troubleshoot.html`：图标检查、布局预览、排障页面
- `app-debug.apk`：已编译的调试安装包

## 说明

上传时已排除本机专用的 `android/local.properties` 和 `.gradle/` 构建缓存，换电脑后重新用 Android Studio 打开 `android/` 即可自动配置 SDK 路径。
