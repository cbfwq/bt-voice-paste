# 蓝牙语音输入（内网离线版）

安卓手机语音输入 → 经典蓝牙串口（SPP）→ 内网电脑自动粘贴到当前光标处。

电脑端**不需要联网、不需要安装 Python 或任何第三方库、不监听网络端口、不把文字写入磁盘**，适合医院等内网环境。

## 目录结构

| 路径 | 说明 |
|---|---|
| `bin/VoiceBT.apk` | 手机端安装包（v1.2） |
| `bin/BtVoicePaste.exe` | 电脑端单文件可执行程序（Windows 64 位） |
| `bin/icon-preview.png` | 图标预览 |
| `pc/bt_paste.py` | 电脑端源码，仅用 Python 标准库 + ctypes |
| `pc/build_exe.bat` | 打包电脑端 exe 的批处理 |
| `android/` | 手机端 Android Kotlin 工程（Android Studio / Gradle 可编译） |
| `tools/make_icon.py` | 从照片生成安卓图标资源的脚本 |

## 使用步骤

1. **配对蓝牙**：Windows「设置 → 蓝牙和其他设备 → 添加设备」，配对手机；确认设备服务中有「串行端口」（设备管理器会出现 `Bluetooth 串行端口 (COMx)`）。电脑无蓝牙需插 USB 蓝牙适配器。
2. **启动电脑端**：双击 `bin/BtVoicePaste.exe`，右下角托盘出现图标（不抢焦点）。右键托盘 →「串口列表」可查看 COM 口。
3. **安装手机端**：把 `bin/VoiceBT.apk` 装到安卓手机，允许蓝牙权限，选中已配对电脑 →「连接电脑」。
   - 若连接失败，勾选「监听模式」→「开始监听」，由电脑侧主动连接串口。
4. **语音输入**：把光标放到要输入的文本框，点蓝色按钮「用输入法语音输入」，按自己输入法（讯飞/搜狗/百度等）的麦克风说话；停顿 2.5 秒自动发送并清空输入框，也可点「发送文字」手动发送。

## 电脑端参数

```text
BtVoicePaste.exe --list              列出所有串口（标出蓝牙串口）
BtVoicePaste.exe --port COM5         指定串口
BtVoicePaste.exe --mode type         病历系统禁用 Ctrl+V 时改用 Unicode 逐字输入
BtVoicePaste.exe --append            连续多句合并后再粘贴
BtVoicePaste.exe --no-paste          只写剪贴板，不自动粘贴
```

手机 → 电脑的文本协议：每行一条 UTF-8 文本，以 `\n` 结束；控制命令 `C:ENTER`、`C:CLEAR`、`C:MODE_PASTE`、`C:MODE_TYPE`。

## 从源码构建

**电脑端 exe**（在装有 Python 3 与 PyInstaller 的机器上）：

```bat
cd pc
build_exe.bat
```

**手机端 APK**（JDK 17 + Android SDK 34 + Gradle 8.7）：

```bat
cd android
gradle assembleDebug
```

产物在 `android/app/build/outputs/apk/debug/app-debug.apk`。

## 自定义图标

```bat
pip install pillow
python tools/make_icon.py 你的照片.jpg left,top,right,bottom
```

脚本会裁出人脸并生成蓝色圆角底 + 圆形头像的各密度图标与自适应图标，覆盖 `android/app/src/main/res/mipmap-*`，并输出 `图标预览.png`。然后在 `AndroidManifest.xml` 的 `<application>` 中加上：

```xml
android:icon="@mipmap/ic_launcher"
android:roundIcon="@mipmap/ic_launcher_round"
```

仓库默认使用系统图标，不包含个人照片。

## 说明

- 语音识别在手机端完成，调用的是手机自带输入法的语音功能，不依赖 Google 语音服务；如需直接调用识别引擎，可用手机端「选引擎识别」按钮自行指定。
- 蓝牙有效距离约 10 米；文字仅经蓝牙串口传输，不经过任何网络。
