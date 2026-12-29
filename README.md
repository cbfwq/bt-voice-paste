# 蓝牙语音输入（BLE 离线版）

安卓手机语音输入 → 低功耗蓝牙 BLE → Windows 电脑自动粘贴到当前光标处。

电脑端**不需要联网、不需要 COM 口、不需要系统蓝牙配对**，文字仅经蓝牙传输，不写入磁盘，适合医院等内网环境。

## 下载正式版

- 发布页：[蓝牙语音输入 BLE v1.3.0](https://github.com/cbfwq/bt-voice-paste/releases/tag/v1.3.0)
- 电脑端单文件 EXE：[BtVoiceInput-BLE-v1.3.0.exe](https://github.com/cbfwq/bt-voice-paste/releases/download/v1.3.0/BtVoiceInput-BLE-v1.3.0.exe)
- 手机端 APK：[VoiceBT-1.3-ble-debug.apk](https://github.com/cbfwq/bt-voice-paste/releases/download/v1.3.0/VoiceBT-1.3-ble-debug.apk)
- 组合包：[BtVoiceInput-BLE-v1.3.0.zip](https://github.com/cbfwq/bt-voice-paste/releases/download/v1.3.0/BtVoiceInput-BLE-v1.3.0.zip)

电脑端双击 EXE 后仅在系统托盘运行，右键托盘图标可查看状态或退出。

## BLE 版目录

| 路径 | 说明 |
|---|---|
| `pc/ble/启动蓝牙语音输入.cmd` | 电脑端 BLE 命令行启动入口 |
| `pc/build_ble_exe.bat` | 打包单文件托盘程序，输出 `pc/蓝牙语音输入-BLE版.exe` |
| `pc/ble/server.js` | Node BLE 服务端，提供 Nordic UART Service |
| `pc/ble/package.json` | Node 依赖与启动命令 |
| `pc/ble/runtime/` | 正式测试包内的 Node 与文字接收器运行时（打包时生成） |
| `蓝牙语音输入/VoiceBT/` | 手机端 Android Kotlin BLE 客户端 |
| `蓝牙语音输入/bt_paste.py` | Windows 剪贴板、自动粘贴、逐字输入与托盘接收器 |
| `.github/workflows/build-ble-apk.yml` | GitHub Actions 自动构建 APK |

## 使用步骤

1. **启动电脑端**：双击 `蓝牙语音输入-BLE版.exe`。程序不弹命令行窗口，只在系统托盘运行；右键托盘图标可「查看状态」「BLE 状态」「退出」。
2. **安装手机端**：安装 `VoiceBT-1.3-ble-debug.apk`，允许“附近的设备”或蓝牙扫描/连接权限。
3. **连接**：手机端点击「连接电脑」，程序自动扫描并连接 `BLE-Voice-Input`。无需在手机或 Windows 系统设置里配对。
4. **语音输入**：把光标放到要输入的文本框，点手机端蓝色按钮「用输入法语音输入」，按输入法麦克风说话；停顿 2.5 秒自动发送并清空，也可点「发送文字」。

电脑端与手机端必须同时打开蓝牙。BLE 不依赖 Wi-Fi、路由器、互联网或 COM 口。

## 电脑端运行方式

正式测试包已内置 Node 和 `bt_paste_stdin.exe`，直接双击启动即可。

开发环境运行：

```bat
cd pc\ble
npm install
npm start
```

Node 服务端会启动 Python 接收器的 `--stdin` 模式。若 Python 接收器退出，Node 会在 3 秒后自动重启。

**单文件托盘 EXE**（Windows + Python 3 + PyInstaller）：

```bat
cd pc
build_ble_exe.bat
```

生成 `pc/蓝牙语音输入-BLE版.exe`。Node 运行时、BLE 模块和 Python 接收逻辑全部内嵌，无需安装 Python/Node，也不需要旁边的文件夹。

## 手机端构建

JDK 17 + Android SDK 34 + Gradle 8.7：

```bat
cd 蓝牙语音输入\VoiceBT
gradle wrapper --gradle-version 8.7 --distribution-type bin
gradlew assembleDebug
```

产物：`app/build/outputs/apk/debug/app-debug.apk`。

仓库推送到 `main` 时，GitHub Actions 也会自动构建并上传 APK Artifact。

## 蓝牙协议

使用 Nordic UART Service：

- Service：`6e400001-b5a3-f393-e0a9-e50e24dcca9e`
- RX Write：`6e400002-b5a3-f393-e0a9-e50e24dcca9e`
- TX Notify：`6e400003-b5a3-f393-e0a9-e50e24dcca9e`

每行一条 UTF-8 文本，以 `\n` 结束；不带换行的手机 App 会在 350 ms 空闲后自动提交。长文本会按 BLE MTU 分包。

控制命令：`C:ENTER`、`C:CLEAR`、`C:MODE_PASTE`、`C:MODE_TYPE`。

## 经典蓝牙兼容模式

旧版 `蓝牙语音接收.exe` 仍保留经典蓝牙串口（SPP）兼容模式；新的 BLE 测试包不需要旧 exe，也不依赖 COM 口。

## 许可

本项目采用 MIT License，详见 [LICENSE](LICENSE)。
