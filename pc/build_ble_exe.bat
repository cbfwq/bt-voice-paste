@echo off
chcp 65001 >nul
cd /d "%~dp0"

if exist "%~dp0ble\runtime\node\node.exe" goto node_ready
where node >nul 2>nul
if errorlevel goto no_node
if not exist "%~dp0ble\runtime\node" mkdir "%~dp0ble\runtime\node"
for /f "delims=" %%N in ('where node') do copy /y "%%N" "%~dp0ble\runtime\node\node.exe" >nul
goto node_ready

:no_node
echo 未找到 Node.js。请先安装 Node.js 22，或把 node.exe 放到：
echo %~dp0ble\runtime\node\node.exe
pause
exit /b 1

:node_ready
echo 正在安装/检查 PyInstaller...
python -m pip install --quiet pyinstaller

echo 正在打包单文件 BLE 托盘程序...
python -m PyInstaller --onefile --windowed --clean ^
  --name "蓝牙语音输入-BLE版" ^
  --distpath "%~dp0" ^
  --workpath "%~dp0build_ble" ^
  --specpath "%~dp0build_ble" ^
  --add-data "%~dp0ble\server.js;." ^
  --add-data "%~dp0ble\node_modules;node_modules" ^
  --add-data "%~dp0ble\runtime\node\node.exe;runtime\node" ^
  "%~dp0..\蓝牙语音输入\bt_paste.py"

if errorlevel 1 (
    echo 打包失败。
    pause
    exit /b 1
)

echo.
echo 打包完成：%~dp0蓝牙语音输入-BLE版.exe
pause
