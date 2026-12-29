@echo off
python -m pip install --quiet pyinstaller
python -m PyInstaller --onefile --windowed --clean --name "BtVoicePaste" --distpath ..\bin bt_paste.py
pause
