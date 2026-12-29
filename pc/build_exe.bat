@echo off
cd /d "%~dp0..\蓝牙语音输入"
python -m pip install --quiet pyinstaller
python -m PyInstaller --onefile --windowed --clean --name "BtVoicePaste" --distpath "%~dp0" bt_paste.py
pause
