# -*- coding: utf-8 -*-
"""
蓝牙语音接收器（内网零依赖版）
仅使用 Python 标准库 + ctypes，无需 pip install，无需联网。

原理：手机通过 BLE 发送 UTF-8 文本 -> Node BLE 服务端 -> 本程序写入 Windows 剪贴板
      -> 模拟 Ctrl+V 粘贴到当前光标所在窗口（或用 Unicode 逐字输入）。
      仍保留经典蓝牙串口(SPP)兼容模式。

用法：
  bt_paste.exe --list              列出所有串口（标出蓝牙串口）
  bt_paste.exe                     自动选择蓝牙串口并开始监听
  bt_paste.exe --port COM5         指定串口
  bt_paste.exe --mode type         病历系统禁用粘贴时，改用逐字输入
  bt_paste.exe --append            连续语音追加到剪贴板现有文字后面
  bt_paste.exe --no-paste          只写剪贴板，不自动粘贴
  bt_paste.exe --stdin             从标准输入读取（供 Node BLE 服务端调用）

协议（手机端发送）：
  普通文本 + \n      写入剪贴板并粘贴
  C:ENTER\n          模拟按一次回车
  C:CLEAR\n          清空剪贴板
  C:MODE_PASTE\n     切换为粘贴模式
  C:MODE_TYPE\n      切换为逐字输入模式
"""

import argparse
import ctypes
from ctypes import wintypes
import json
import os
from pathlib import Path
import subprocess
import sys
import threading
import time
import winreg

# ---------------------------------------------------------------------------
# Win32 基础声明
# ---------------------------------------------------------------------------
k32 = ctypes.windll.kernel32
u32 = ctypes.windll.user32
sh32 = ctypes.windll.shell32

INVALID_HANDLE_VALUE = wintypes.HANDLE(-1).value
GENERIC_READ = 0x80000000
GENERIC_WRITE = 0x40000000
OPEN_EXISTING = 3
PURGE_RXCLEAR = 0x0008
PURGE_TXCLEAR = 0x0004
CF_UNICODETEXT = 13
GMEM_MOVEABLE = 0x0002
VK_CONTROL = 0x11
VK_RETURN = 0x0D
VK_V = 0x56
KEYEVENTF_KEYUP = 0x0002
KEYEVENTF_UNICODE = 0x0004
INPUT_KEYBOARD = 1
WM_APP_TRAY = 0x8001
WM_DESTROY = 0x0002
WM_RBUTTONUP = 0x0205
WM_LBUTTONDBLCLK = 0x0203
WM_COMMAND = 0x0111
NIM_ADD = 0
NIM_MODIFY = 1
NIM_DELETE = 2
NIF_MESSAGE = 0x0001
NIF_ICON = 0x0002
NIF_TIP = 0x0004
NIF_INFO = 0x0010
NIIF_INFO = 0x0001


class COMMTIMEOUTS(ctypes.Structure):
    _fields_ = [
        ("ReadIntervalTimeout", wintypes.DWORD),
        ("ReadTotalTimeoutMultiplier", wintypes.DWORD),
        ("ReadTotalTimeoutConstant", wintypes.DWORD),
        ("WriteTotalTimeoutMultiplier", wintypes.DWORD),
        ("WriteTotalTimeoutConstant", wintypes.DWORD),
    ]


class MOUSEINPUT(ctypes.Structure):
    _fields_ = [
        ("dx", wintypes.LONG), ("dy", wintypes.LONG),
        ("mouseData", wintypes.DWORD), ("dwFlags", wintypes.DWORD),
        ("time", wintypes.DWORD), ("dwExtraInfo", ctypes.c_size_t),
    ]


class KEYBDINPUT(ctypes.Structure):
    _fields_ = [
        ("wVk", wintypes.WORD), ("wScan", wintypes.WORD),
        ("dwFlags", wintypes.DWORD), ("time", wintypes.DWORD),
        ("dwExtraInfo", ctypes.c_size_t),
    ]


class HARDWAREINPUT(ctypes.Structure):
    _fields_ = [
        ("uMsg", wintypes.DWORD),
        ("wParamL", wintypes.WORD), ("wParamH", wintypes.WORD),
    ]


class _INPUTUNION(ctypes.Union):
    _fields_ = [("mi", MOUSEINPUT), ("ki", KEYBDINPUT), ("hi", HARDWAREINPUT)]


class INPUT(ctypes.Structure):
    _fields_ = [("type", wintypes.DWORD), ("union", _INPUTUNION)]


WNDPROC = ctypes.WINFUNCTYPE(ctypes.c_ssize_t, wintypes.HWND,
                             wintypes.UINT, wintypes.WPARAM, wintypes.LPARAM)


class WNDCLASSW(ctypes.Structure):
    _fields_ = [
        ("style", wintypes.UINT),
        ("lpfnWndProc", WNDPROC),
        ("cbClsExtra", ctypes.c_int),
        ("cbWndExtra", ctypes.c_int),
        ("hInstance", wintypes.HINSTANCE),
        ("hIcon", wintypes.HICON),
        ("hCursor", wintypes.HANDLE),
        ("hbrBackground", wintypes.HANDLE),
        ("lpszMenuName", wintypes.LPCWSTR),
        ("lpszClassName", wintypes.LPCWSTR),
    ]


class NOTIFYICONDATAW(ctypes.Structure):
    _fields_ = [
        ("cbSize", wintypes.DWORD),
        ("hWnd", wintypes.HWND),
        ("uID", wintypes.UINT),
        ("uFlags", wintypes.UINT),
        ("uCallbackMessage", wintypes.UINT),
        ("hIcon", wintypes.HICON),
        ("szTip", wintypes.WCHAR * 128),
        ("dwState", wintypes.DWORD),
        ("dwStateMask", wintypes.DWORD),
        ("szInfo", wintypes.WCHAR * 256),
        ("uTimeout", wintypes.UINT),
        ("szInfoTitle", wintypes.WCHAR * 64),
        ("dwInfoFlags", wintypes.DWORD),
        ("guidItem", ctypes.c_byte * 16),
        ("hBalloonIcon", wintypes.HICON),
    ]


k32.CreateFileW.argtypes = [wintypes.LPCWSTR, wintypes.DWORD, wintypes.DWORD,
                            wintypes.LPVOID, wintypes.DWORD, wintypes.DWORD, wintypes.HANDLE]
k32.CreateFileW.restype = wintypes.HANDLE
k32.ReadFile.argtypes = [wintypes.HANDLE, wintypes.LPVOID, wintypes.DWORD,
                         ctypes.POINTER(wintypes.DWORD), wintypes.LPVOID]
k32.WriteFile.argtypes = [wintypes.HANDLE, wintypes.LPVOID, wintypes.DWORD,
                          ctypes.POINTER(wintypes.DWORD), wintypes.LPVOID]
k32.SetCommTimeouts.argtypes = [wintypes.HANDLE, ctypes.POINTER(COMMTIMEOUTS)]
k32.SetupComm.argtypes = [wintypes.HANDLE, wintypes.DWORD, wintypes.DWORD]
k32.PurgeComm.argtypes = [wintypes.HANDLE, wintypes.DWORD]
k32.CloseHandle.argtypes = [wintypes.HANDLE]
k32.GlobalAlloc.argtypes = [wintypes.UINT, ctypes.c_size_t]
k32.GlobalAlloc.restype = wintypes.HGLOBAL
k32.GlobalLock.argtypes = [wintypes.HGLOBAL]
k32.GlobalLock.restype = wintypes.LPVOID
k32.GlobalUnlock.argtypes = [wintypes.HGLOBAL]
k32.GlobalSize.argtypes = [wintypes.HGLOBAL]
k32.GlobalSize.restype = ctypes.c_size_t

u32.OpenClipboard.argtypes = [wintypes.HWND]
u32.EmptyClipboard.argtypes = []
u32.SetClipboardData.argtypes = [wintypes.UINT, wintypes.HANDLE]
u32.SetClipboardData.restype = wintypes.HANDLE
u32.GetClipboardData.argtypes = [wintypes.UINT]
u32.GetClipboardData.restype = wintypes.HANDLE
u32.CloseClipboard.argtypes = []
u32.SendInput.argtypes = [wintypes.UINT, ctypes.POINTER(INPUT), ctypes.c_int]
u32.SendInput.restype = wintypes.UINT
u32.LoadIconW.argtypes = [wintypes.HINSTANCE, wintypes.LPCWSTR]
u32.LoadIconW.restype = wintypes.HICON
u32.CreatePopupMenu.argtypes = []
u32.CreatePopupMenu.restype = wintypes.HMENU
u32.AppendMenuW.argtypes = [wintypes.HMENU, wintypes.UINT, ctypes.c_size_t, wintypes.LPCWSTR]
u32.TrackPopupMenu.argtypes = [wintypes.HMENU, wintypes.UINT, ctypes.c_int, ctypes.c_int,
                               ctypes.c_int, wintypes.HWND, wintypes.LPVOID]
sh32.Shell_NotifyIconW.argtypes = [wintypes.DWORD, ctypes.POINTER(NOTIFYICONDATAW)]
sh32.Shell_NotifyIconW.restype = wintypes.BOOL
k32.GetModuleHandleW.argtypes = [wintypes.LPCWSTR]
k32.GetModuleHandleW.restype = wintypes.HMODULE
k32.GlobalFree.argtypes = [wintypes.HGLOBAL]
u32.GetCursorPos.argtypes = [ctypes.POINTER(wintypes.POINT)]
u32.SetForegroundWindow.argtypes = [wintypes.HWND]
u32.DestroyMenu.argtypes = [wintypes.HMENU]
u32.DefWindowProcW.argtypes = [wintypes.HWND, wintypes.UINT, wintypes.WPARAM, wintypes.LPARAM]
u32.DefWindowProcW.restype = ctypes.c_ssize_t
u32.RegisterClassW.argtypes = [ctypes.POINTER(WNDCLASSW)]
u32.RegisterClassW.restype = ctypes.c_ushort
u32.CreateWindowExW.argtypes = [wintypes.DWORD, wintypes.LPCWSTR, wintypes.LPCWSTR,
                                wintypes.DWORD, ctypes.c_int, ctypes.c_int,
                                ctypes.c_int, ctypes.c_int, wintypes.HWND,
                                wintypes.HMENU, wintypes.HINSTANCE, wintypes.LPVOID]
u32.CreateWindowExW.restype = wintypes.HWND
u32.GetMessageW.argtypes = [ctypes.POINTER(wintypes.MSG), wintypes.HWND,
                            wintypes.UINT, wintypes.UINT]
u32.GetMessageW.restype = ctypes.c_int
u32.TranslateMessage.argtypes = [ctypes.POINTER(wintypes.MSG)]
u32.DispatchMessageW.argtypes = [ctypes.POINTER(wintypes.MSG)]
u32.PostQuitMessage.argtypes = [ctypes.c_int]
u32.DestroyWindow.argtypes = [wintypes.HWND]
u32.MessageBoxW.argtypes = [wintypes.HWND, wintypes.LPCWSTR, wintypes.LPCWSTR, wintypes.UINT]
u32.MessageBoxW.restype = ctypes.c_int


def log(msg):
    try:
        print(msg, flush=True)
    except Exception:
        pass


def message_box(text, title="蓝牙语音接收器"):
    u32.MessageBoxW(None, text, title, 0x40)


# ---------------------------------------------------------------------------
# 串口枚举
# ---------------------------------------------------------------------------
def list_ports():
    """返回 [(COM名, 是否蓝牙), ...]"""
    all_ports = {}
    try:
        with winreg.OpenKey(winreg.HKEY_LOCAL_MACHINE,
                            r"HARDWARE\DEVICEMAP\SERIALCOMM") as key:
            i = 0
            while True:
                try:
                    _, name, _ = winreg.EnumValue(key, i)
                    all_ports[name] = False
                    i += 1
                except OSError:
                    break
    except OSError:
        pass

    bt_ports = set()
    try:
        root = r"SYSTEM\CurrentControlSet\Enum\BLUETOOTH"
        with winreg.OpenKey(winreg.HKEY_LOCAL_MACHINE, root) as key:
            i = 0
            while True:
                try:
                    sub = winreg.EnumKey(key, i)
                    i += 1
                except OSError:
                    break
                # 递归两层查找 Device Parameters\PortName
                try:
                    with winreg.OpenKey(key, sub) as k1:
                        j = 0
                        while True:
                            try:
                                sub2 = winreg.EnumKey(k1, j)
                                j += 1
                            except OSError:
                                break
                            try:
                                with winreg.OpenKey(k1, sub2 + r"\Device Parameters") as k2:
                                    port, _ = winreg.QueryValueEx(k2, "PortName")
                                    if port:
                                        bt_ports.add(port)
                            except OSError:
                                pass
                except OSError:
                    pass
    except OSError:
        pass

    for p in bt_ports:
        all_ports[p] = True

    # 排序：COM 数字升序
    def com_num(item):
        digits = "".join(c for c in item[0] if c.isdigit())
        return int(digits) if digits else 0

    return sorted(all_ports.items(), key=com_num)


# ---------------------------------------------------------------------------
# 剪贴板 / 键盘输入
# ---------------------------------------------------------------------------
def set_clipboard(text):
    data = text.encode("utf-16-le") + b"\x00\x00"
    hmem = k32.GlobalAlloc(GMEM_MOVEABLE, len(data))
    if not hmem:
        raise OSError("GlobalAlloc 失败")
    ptr = k32.GlobalLock(hmem)
    if not ptr:
        k32.GlobalFree(hmem)
        raise OSError("GlobalLock 失败")
    ctypes.memmove(ptr, data, len(data))
    k32.GlobalUnlock(hmem)

    for _ in range(10):
        if u32.OpenClipboard(None):
            break
        time.sleep(0.02)
    else:
        k32.GlobalFree(hmem)
        raise OSError("无法打开剪贴板")

    try:
        u32.EmptyClipboard()
        if not u32.SetClipboardData(CF_UNICODETEXT, hmem):
            k32.GlobalFree(hmem)
            raise OSError("SetClipboardData 失败")
        hmem = None  # 系统接管
    finally:
        u32.CloseClipboard()


def get_clipboard():
    for _ in range(10):
        if u32.OpenClipboard(None):
            break
        time.sleep(0.02)
    else:
        return ""
    try:
        hmem = u32.GetClipboardData(CF_UNICODETEXT)
        if not hmem:
            return ""
        ptr = k32.GlobalLock(hmem)
        if not ptr:
            return ""
        size = k32.GlobalSize(hmem)
        raw = ctypes.string_at(ptr, size)
        k32.GlobalUnlock(hmem)
        return raw.decode("utf-16-le", errors="replace").rstrip("\x00")
    finally:
        u32.CloseClipboard()


def _send_inputs(inputs):
    arr = (INPUT * len(inputs))(*inputs)
    u32.SendInput(len(inputs), arr, ctypes.sizeof(INPUT))


def _key(vk, up=False):
    inp = INPUT()
    inp.type = INPUT_KEYBOARD
    inp.union.ki = KEYBDINPUT(wVk=vk, wScan=0,
                              dwFlags=KEYEVENTF_KEYUP if up else 0,
                              time=0, dwExtraInfo=0)
    return inp


def paste_clipboard():
    _send_inputs([_key(VK_CONTROL), _key(VK_V),
                  _key(VK_V, True), _key(VK_CONTROL, True)])


def press_enter():
    _send_inputs([_key(VK_RETURN), _key(VK_RETURN, True)])


def type_unicode(text):
    """逐字符输入 Unicode（含中文），用于禁用 Ctrl+V 的病历系统"""
    units = text.encode("utf-16-le")
    for i in range(0, len(units), 2):
        code = units[i] | (units[i + 1] << 8)
        down = INPUT()
        down.type = INPUT_KEYBOARD
        down.union.ki = KEYBDINPUT(wVk=0, wScan=code, dwFlags=KEYEVENTF_UNICODE,
                                   time=0, dwExtraInfo=0)
        up = INPUT()
        up.type = INPUT_KEYBOARD
        up.union.ki = KEYBDINPUT(wVk=0, wScan=code,
                                 dwFlags=KEYEVENTF_UNICODE | KEYEVENTF_KEYUP,
                                 time=0, dwExtraInfo=0)
        _send_inputs([down, up])
        time.sleep(0.004)


# ---------------------------------------------------------------------------
# 托盘图标
# ---------------------------------------------------------------------------
class Tray:
    ID = 1
    MENU_EXIT = 1001
    MENU_STATUS = 1002
    MENU_PORTS = 1003

    def __init__(self):
        self.hwnd = None
        self.nid = NOTIFYICONDATAW()
        self.on_exit = None
        self.on_ports = None
        self.status_text = "蓝牙语音接收器已启动"
        self.ports_label = "串口列表"
        self.pid = os.getpid()

    def start(self):
        def wndproc(hwnd, msg, wparam, lparam):
            if msg == WM_APP_TRAY:
                ev = lparam & 0xFFFF
                if ev == WM_RBUTTONUP:
                    menu = u32.CreatePopupMenu()
                    u32.AppendMenuW(menu, 0, self.MENU_STATUS, "查看状态")
                    u32.AppendMenuW(menu, 0, self.MENU_PORTS, self.ports_label)
                    u32.AppendMenuW(menu, 0, self.MENU_EXIT, "退出")
                    pt = wintypes.POINT()
                    u32.GetCursorPos(ctypes.byref(pt))
                    u32.SetForegroundWindow(hwnd)
                    u32.TrackPopupMenu(menu, 0, pt.x, pt.y, 0, hwnd, None)
                    u32.DestroyMenu(menu)
                elif ev == WM_LBUTTONDBLCLK:
                    self.balloon("蓝牙语音接收器", self.status_text)
            elif msg == WM_COMMAND:
                cmd = wparam & 0xFFFF
                if cmd == self.MENU_EXIT and self.on_exit:
                    self.on_exit()
                elif cmd == self.MENU_STATUS:
                    self.balloon("蓝牙语音接收器", self.status_text)
                elif cmd == self.MENU_PORTS and self.on_ports:
                    self.on_ports()
            elif msg == WM_DESTROY:
                u32.PostQuitMessage(0)
                return 0
            return u32.DefWindowProcW(hwnd, msg, wparam, lparam)

        self._wndproc = WNDPROC(wndproc)
        wc = WNDCLASSW()
        wc.lpfnWndProc = self._wndproc
        wc.hInstance = k32.GetModuleHandleW(None)
        wc.lpszClassName = "BtVoicePasteTrayClass"
        u32.RegisterClassW(ctypes.byref(wc))
        self.hwnd = u32.CreateWindowExW(0, wc.lpszClassName, "蓝牙语音接收器",
                                        0, 0, 0, 0, 0, None, None, wc.hInstance, None)

        self.nid = NOTIFYICONDATAW()
        self.nid.cbSize = ctypes.sizeof(NOTIFYICONDATAW)
        self.nid.hWnd = self.hwnd
        self.nid.uID = self.ID
        self.nid.uFlags = NIF_MESSAGE | NIF_ICON | NIF_TIP
        self.nid.uCallbackMessage = WM_APP_TRAY
        self.nid.hIcon = u32.LoadIconW(None, wintypes.LPCWSTR(32512))
        self.nid.szTip = "蓝牙语音接收器：启动中"
        sh32.Shell_NotifyIconW(NIM_ADD, ctypes.byref(self.nid))

    def set_tip(self, text):
        self.status_text = text
        if not self.hwnd:
            return
        self.nid.uFlags = NIF_TIP
        self.nid.szTip = text[:127]
        sh32.Shell_NotifyIconW(NIM_MODIFY, ctypes.byref(self.nid))

    def balloon(self, title, text):
        if not self.hwnd:
            return
        self.nid.uFlags = NIF_INFO
        self.nid.szInfoTitle = title[:63]
        self.nid.szInfo = text[:255]
        self.nid.dwInfoFlags = NIIF_INFO
        self.nid.uTimeout = 3000
        sh32.Shell_NotifyIconW(NIM_MODIFY, ctypes.byref(self.nid))

    def stop(self):
        if self.hwnd:
            sh32.Shell_NotifyIconW(NIM_DELETE, ctypes.byref(self.nid))
            u32.DestroyWindow(self.hwnd)
            self.hwnd = None

    def run(self):
        msg = wintypes.MSG()
        while u32.GetMessageW(ctypes.byref(msg), None, 0, 0) > 0:
            u32.TranslateMessage(ctypes.byref(msg))
            u32.DispatchMessageW(ctypes.byref(msg))


# ---------------------------------------------------------------------------
# 蓝牙串口监听
# ---------------------------------------------------------------------------
def open_port(port, baud=115200):
    path = "\\\\.\\" + port if not port.startswith("\\\\.\\") else port
    h = k32.CreateFileW(path, GENERIC_READ | GENERIC_WRITE, 0, None,
                        OPEN_EXISTING, 0, None)
    if h == INVALID_HANDLE_VALUE or not h:
        raise OSError("无法打开 %s" % port)
    k32.SetupComm(h, 4096, 4096)
    to = COMMTIMEOUTS(0, 0, 120, 0, 1000)
    k32.SetCommTimeouts(h, ctypes.byref(to))
    k32.PurgeComm(h, PURGE_RXCLEAR | PURGE_TXCLEAR)
    return h


class Receiver:
    def __init__(self, args, tray):
        self.args = args
        self.tray = tray
        self.stop_event = threading.Event()
        self.mode = "type" if args.mode == "type" else "paste"
        self.last_line = None
        self.last_time = 0.0

    def handle_line(self, line):
        line = line.strip("\r\n")
        if not line:
            return
        now = time.monotonic()
        # 防重连导致的重复投递
        if line == self.last_line and now - self.last_time < 0.6:
            return
        self.last_line = line
        self.last_time = now

        if line.startswith("C:"):
            cmd = line[2:].strip().upper()
            if cmd == "ENTER":
                press_enter()
                log("[命令] 回车")
            elif cmd == "CLEAR":
                set_clipboard("")
                log("[命令] 清空剪贴板")
            elif cmd == "MODE_PASTE":
                self.mode = "paste"
                log("[命令] 模式=粘贴")
            elif cmd == "MODE_TYPE":
                self.mode = "type"
                log("[命令] 模式=逐字输入")
            return

        text = line
        if self.args.append:
            old = get_clipboard()
            text = (old + "\n" + text) if old else text
        if self.args.no_paste:
            set_clipboard(text)
            log("[剪贴板] %d 字，不自动粘贴" % len(text))
            self.tray.set_tip("已写入剪贴板：%d 字" % len(text))
            return

        if self.mode == "paste":
            set_clipboard(text)
            time.sleep(0.03)
            paste_clipboard()
        else:
            type_unicode(text)
        log("[已输入] %s" % text[:80])
        self.tray.set_tip("已输入 %d 字 · %s" % (len(text), self.args.port or "自动端口"))

    def listen_port(self, port):
        """监听单个端口；返回 True 表示发生过通信，False 表示超时未通"""
        try:
            h = open_port(port, self.args.baud)
        except OSError as e:
            log("[端口] %s：%s" % (port, e))
            return False

        log("[连接] 已打开 %s，等待手机发送..." % port)
        self.tray.set_tip("等待手机语音输入 · %s" % port)
        buf = bytearray()
        last_data = time.monotonic()
        start = time.monotonic()
        got_any = False

        try:
            while not self.stop_event.is_set():
                chunk = ctypes.create_string_buffer(4096)
                read = wintypes.DWORD(0)
                ok = k32.ReadFile(h, chunk, 4096, ctypes.byref(read), None)
                now = time.monotonic()
                if ok and read.value > 0:
                    buf.extend(chunk.raw[:read.value])
                    last_data = now
                    got_any = True
                    while b"\n" in buf:
                        raw, _, buf = buf.partition(b"\n")
                        self.handle_line(raw.decode("utf-8", errors="replace"))
                elif buf and now - last_data >= self.args.idle / 1000.0:
                    # 兼容不带换行的发送端
                    self.handle_line(bytes(buf).decode("utf-8", errors="replace"))
                    buf.clear()
                elif not got_any and now - start > self.args.scan_timeout:
                    log("[扫描] %s 未收到数据，尝试下一个端口" % port)
                    return False
        finally:
            k32.CloseHandle(h)
        return got_any

    def run(self):
        ports = self.args.ports
        if not ports:
            log("[错误] 未找到可用串口，请先通过蓝牙配对手机与电脑。")
            self.tray.set_tip("未找到蓝牙串口，请先配对")
            return
        idx = 0
        while not self.stop_event.is_set():
            port = ports[idx % len(ports)]
            got = self.listen_port(port)
            if got:
                # 有数据后锁定该端口；断线则持续重连同一端口
                while not self.stop_event.is_set():
                    if self.listen_port(port):
                        continue
                    self.tray.set_tip("连接中断，正在重连 %s ..." % port)
                    log("[重连] 等待 %s ..." % port)
                    for _ in range(20):
                        if self.stop_event.is_set():
                            return
                        time.sleep(0.1)
            else:
                idx += 1
                time.sleep(0.2)


class NodeBleService:
    """管理内置 Node BLE 服务；单文件 EXE 模式下由本进程直接接收文字。"""

    def __init__(self, receiver, tray):
        self.receiver = receiver
        self.tray = tray
        self.process = None
        self.stopping = False
        self.lock = threading.Lock()
        log_dir = Path(os.environ.get("LOCALAPPDATA", str(Path.home()))) / "BtVoicePaste"
        self.log_path = log_dir / "ble_service.log"

    def _paths(self):
        if getattr(sys, "_MEIPASS", None):
            base = Path(sys._MEIPASS)
            internal = base / "_internal"
            if internal.exists():
                base = internal
        else:
            base = Path(__file__).resolve().parent.parent / "pc" / "ble"

        node = os.environ.get("BLE_NODE_EXE") or str(base / "runtime" / "node" / "node.exe")
        server = os.environ.get("BLE_SERVER_SCRIPT") or str(base / "server.js")
        if not Path(node).exists() and node != "node":
            node = "node"
        return base, node, server

    def _service_log(self, message):
        try:
            self.log_path.parent.mkdir(parents=True, exist_ok=True)
            with self.log_path.open("a", encoding="utf-8") as fh:
                fh.write("%s %s\n" % (time.strftime("%Y-%m-%d %H:%M:%S"), message))
        except Exception:
            pass

    def start(self):
        with self.lock:
            if self.stopping or (self.process and self.process.poll() is None):
                return
            base, node, server = self._paths()
            self._service_log("启动 Node：%s；服务：%s；目录：%s" % (node, server, base))
            if not Path(server).exists():
                raise FileNotFoundError("找不到 BLE 服务脚本：%s" % server)

            env = os.environ.copy()
            env["BLE_EXTERNAL_RECEIVER"] = "1"
            env["PYTHONIOENCODING"] = "utf-8"
            flags = getattr(subprocess, "CREATE_NO_WINDOW", 0)
            self.process = subprocess.Popen(
                [node, server],
                cwd=str(base),
                env=env,
                stdin=subprocess.DEVNULL,
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                creationflags=flags,
            )
            proc = self.process
            threading.Thread(target=self._read_stdout, args=(proc,), daemon=True).start()
            threading.Thread(target=self._read_stderr, args=(proc,), daemon=True).start()
            threading.Thread(target=self._monitor, args=(proc,), daemon=True).start()
            self.tray.set_tip("蓝牙语音输入 BLE · 正在启动")
            self._service_log("Node 进程已创建，PID=%s" % self.process.pid)
            log("[BLE] Node 服务已启动")

    def _read_stdout(self, proc):
        try:
            for raw in iter(proc.stdout.readline, b""):
                line = raw.decode("utf-8", errors="replace").rstrip("\r\n")
                if line.startswith("__DATA__"):
                    try:
                        text = json.loads(line[len("__DATA__"):])
                    except Exception:
                        continue
                    self.receiver.handle_line(text)
                else:
                    self._service_log(line)
                    if "BLE 服务已就绪" in line:
                        self.tray.set_tip("蓝牙语音输入 BLE · 等待手机连接")
                        self.tray.balloon("蓝牙语音输入 BLE", "BLE 服务已就绪，等待手机连接")
                    log("[BLE] %s" % line)
        except Exception as exc:
            if not self.stopping:
                log("[BLE] 读取服务输出失败：%s" % exc)

    def _read_stderr(self, proc):
        try:
            for raw in iter(proc.stderr.readline, b""):
                line = raw.decode("utf-8", errors="replace").rstrip("\r\n")
                if line:
                    self._service_log("STDERR: %s" % line)
                    log("[BLE 错误] %s" % line)
        except Exception as exc:
            if not self.stopping:
                log("[BLE 错误] %s" % exc)

    def _monitor(self, proc):
        code = proc.wait()
        if self.stopping or self.receiver.stop_event.is_set():
            return
        self.tray.set_tip("蓝牙语音输入 BLE · 服务已停止")
        self.tray.balloon("蓝牙语音输入 BLE", "BLE 服务已停止，3 秒后自动重启")
        self._service_log("Node 服务退出，code=%s，3 秒后重启" % code)
        log("[BLE] Node 服务退出（code=%s），3 秒后重启" % code)
        if self.receiver.stop_event.wait(3):
            return
        try:
            self.start()
        except Exception as exc:
            log("[BLE] 自动重启失败：%s" % exc)
            self.tray.balloon("蓝牙语音输入 BLE", "BLE 服务重启失败：%s" % exc)

    def stop(self):
        self.stopping = True
        proc = self.process
        if proc and proc.poll() is None:
            try:
                proc.terminate()
                proc.wait(timeout=3)
            except Exception:
                try:
                    proc.kill()
                except Exception:
                    pass


def main():
    parser = argparse.ArgumentParser(description="蓝牙语音接收与自动粘贴")
    parser.add_argument("--list", action="store_true", help="列出所有串口")
    parser.add_argument("--port", help="指定 COM 口，例如 COM5")
    parser.add_argument("--baud", type=int, default=115200, help="波特率，默认 115200")
    parser.add_argument("--mode", choices=["paste", "type"], default="paste",
                        help="paste=剪贴板粘贴；type=逐字输入（默认 paste）")
    parser.add_argument("--append", action="store_true", help="追加到剪贴板现有文字后面")
    parser.add_argument("--no-paste", action="store_true", help="只写剪贴板，不自动粘贴")
    parser.add_argument("--idle", type=int, default=250, help="无换行时，静默多少毫秒算一条消息")
    parser.add_argument("--scan-timeout", type=int, default=20,
                        help="多端口时单个端口等待多久后切换（秒）")
    parser.add_argument("--stdin", action="store_true",
                        help="从标准输入读取文字（供 Node BLE 服务端调用）")
    parser.add_argument("--tray-node", action="store_true",
                        help="单文件托盘模式：启动内置 Node BLE 服务")
    args = parser.parse_args()
    if getattr(sys, "frozen", False) and len(sys.argv) == 1:
        args.tray_node = True

    if args.stdin or args.tray_node:
        args.port = "BLE"
        args.ports = ["BLE"]
        ports = []
    else:
        ports = list_ports()

    def ports_text():
        if args.stdin or args.tray_node:
            return "当前为 BLE 模式，不使用 COM 口。\n文字由内置 Node BLE 服务送入。"
        if not ports:
            return "未找到任何串口。\n请先在 Windows 蓝牙设置中配对手机，并勾选「串行端口」服务。"
        return "\n".join("%s  %s" % (name, "[蓝牙串口]" if is_bt else "")
                         for name, is_bt in ports)

    if args.list:
        log(ports_text())
        message_box(ports_text(), "串口列表")
        return

    if not (args.stdin or args.tray_node):
        if args.port:
            args.ports = [args.port.upper()]
        else:
            bt = [name for name, is_bt in ports if is_bt]
            args.ports = bt if bt else [name for name, _ in ports]

    tray = Tray()
    tray.start()
    receiver = Receiver(args, tray)
    node_service = None
    tray.on_exit = lambda: (receiver.stop_event.set(), u32.PostQuitMessage(0))
    tray.on_ports = lambda: message_box(
        ports_text() + "\n\n当前监听：" + ", ".join(args.ports),
        "BLE 状态" if (args.stdin or args.tray_node) else "串口列表")

    if args.tray_node:
        tray.ports_label = "BLE 状态"
        node_service = NodeBleService(receiver, tray)
        try:
            node_service.start()
        except Exception as exc:
            message_box("BLE 服务启动失败：\n\n%s" % exc, "蓝牙语音输入 BLE")
            receiver.stop_event.set()
            u32.PostQuitMessage(0)
        tray.set_tip("蓝牙语音输入 BLE · 正在启动")
    elif args.stdin:
        tray.ports_label = "BLE 状态"

        def stdin_worker():
            stream = getattr(sys.stdin, "buffer", sys.stdin)
            try:
                while not receiver.stop_event.is_set():
                    raw = stream.readline()
                    if not raw:
                        break
                    if isinstance(raw, bytes):
                        line = raw.decode("utf-8", errors="replace")
                    else:
                        line = raw
                    receiver.handle_line(line)
            except Exception as exc:
                log("[标准输入] 读取失败: %s" % exc)
            finally:
                receiver.stop_event.set()
                u32.PostQuitMessage(0)

        worker = threading.Thread(target=stdin_worker, daemon=True)
        worker.start()
        tray.set_tip("蓝牙语音接收器 · BLE 待连接")
    else:
        if not any(is_bt for _, is_bt in ports) and not args.port:
            message_box("未检测到蓝牙串口。\n\n请先在 Windows 蓝牙设置中配对手机，"
                        "并在设备属性中启用「串行端口」服务，然后重启本程序。\n\n"
                        "右键托盘图标可随时查看串口列表。", "尚未发现蓝牙串口")
        worker = threading.Thread(target=receiver.run, daemon=True)
        worker.start()
        tray.set_tip("蓝牙语音接收器 · 等待手机连接")
        tray.balloon("蓝牙语音接收器",
                     "已启动，等待手机通过 BLE 发送（%s）" % ", ".join(args.ports))

    try:
        tray.run()
    finally:
        receiver.stop_event.set()
        if node_service:
            node_service.stop()
        tray.stop()


if __name__ == "__main__":
    main()
