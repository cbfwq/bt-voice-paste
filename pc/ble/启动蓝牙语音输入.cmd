@echo off
chcp 65001 >nul
cd /d "%~dp0"

set "NODE_EXE=%~dp0runtime\node\node.exe"
if exist "%NODE_EXE%" goto node_ready

set "NODE_EXE=node"
where node >nul 2>nul
if not errorlevel 1 goto node_ready
set "NODE_EXE=%USERPROFILE%\.workbuddy\binaries\node\versions\22.23.4-6\node.exe"

:node_ready
set "BLE_RECEIVER_EXE="
if exist "%~dp0runtime\python\bt_paste_stdin.exe" goto receiver_flat
if exist "%~dp0runtime\python\bt_paste_stdin\bt_paste_stdin.exe" goto receiver_dir
goto start

:receiver_flat
set "BLE_RECEIVER_EXE=%~dp0runtime\python\bt_paste_stdin.exe"
goto start

:receiver_dir
set "BLE_RECEIVER_EXE=%~dp0runtime\python\bt_paste_stdin\bt_paste_stdin.exe"

:start
echo 正在启动蓝牙语音输入 BLE 版...
echo 请保持此窗口打开，按 Ctrl+C 退出。
echo.

"%NODE_EXE%" server.js
if errorlevel 1 (
    echo.
    echo 启动失败。请确认电脑蓝牙已打开。
    pause
)
