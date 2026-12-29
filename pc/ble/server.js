const fs = require('fs');
const path = require('path');
const { spawn } = require('child_process');
const bleno = require('@stoprocent/bleno');

const SERVICE_UUID = '6e400001-b5a3-f393-e0a9-e50e24dcca9e';
const RX_UUID = '6e400002-b5a3-f393-e0a9-e50e24dcca9e';
const TX_UUID = '6e400003-b5a3-f393-e0a9-e50e24dcca9e';
const IDLE_FLUSH_MS = 350;
const externalReceiver = process.env.BLE_EXTERNAL_RECEIVER === '1';

function pickFile(candidates, fallback) {
  for (const candidate of candidates) {
    if (candidate && fs.existsSync(candidate)) return candidate;
  }
  return fallback;
}

const receiverExe = pickFile([
  process.env.BLE_RECEIVER_EXE,
  path.join(__dirname, 'runtime', 'python', 'bt_paste_stdin.exe'),
  path.join(__dirname, 'runtime', 'python', 'bt_paste_stdin', 'bt_paste_stdin.exe'),
  path.join(__dirname, 'bt_paste_stdin.exe'),
], null);

const pythonExe = pickFile([
  process.env.BLE_PYTHON,
  path.join(__dirname, 'runtime', 'python', 'pythonw.exe'),
  path.join(__dirname, 'runtime', 'python', 'python.exe'),
], 'python');

const pythonScript = pickFile([
  process.env.BLE_PYTHON_SCRIPT,
  path.join(__dirname, 'bt_paste.py'),
  path.join(__dirname, '..', '..', '蓝牙语音输入', 'bt_paste.py'),
], path.join(__dirname, 'bt_paste.py'));

let pythonProcess = null;
let pythonRestartTimer = null;
let stopping = false;
let writeQueue = Promise.resolve();
const buffers = new Map();
const flushTimers = new Map();

function log(message) {
  const time = new Date().toLocaleTimeString('zh-CN', { hour12: false });
  console.log(`[${time}] ${message}`);
}

function startPython() {
  if (pythonProcess || stopping) return;
  if (externalReceiver) {
    log('使用外置托盘接收器（单文件 EXE 模式）');
    return;
  }

  const executable = receiverExe || pythonExe;
  const args = receiverExe ? ['--stdin'] : [pythonScript, '--stdin'];
  log(`启动文字接收器: ${executable}`);
  pythonProcess = spawn(executable, args, {
    cwd: __dirname,
    windowsHide: true,
    stdio: ['pipe', 'pipe', 'pipe'],
    env: { ...process.env, PYTHONIOENCODING: 'utf-8' },
  });

  pythonProcess.stdin.on('error', (error) => {
    log(`接收器输入管道错误: ${error.message}`);
  });
  pythonProcess.stdout.on('data', (data) => {
    const text = data.toString('utf8').trim();
    if (text) log(`[Python] ${text}`);
  });
  pythonProcess.stderr.on('data', (data) => {
    const text = data.toString('utf8').trim();
    if (text) log(`[Python 错误] ${text}`);
  });
  pythonProcess.on('error', (error) => {
    log(`Python 启动失败: ${error.message}`);
  });
  pythonProcess.on('exit', (code, signal) => {
    pythonProcess = null;
    if (!stopping) {
      log(`Python 接收器已退出 (code=${code}, signal=${signal})，3 秒后重启`);
      pythonRestartTimer = setTimeout(startPython, 3000);
    }
  });
}

function forwardLine(line) {
  const text = line.replace(/[\r\n]+$/, '');
  if (!text) return;
  if (externalReceiver) {
    process.stdout.write('__DATA__' + JSON.stringify(text) + '\n');
    return;
  }
  if (!pythonProcess || !pythonProcess.stdin.writable) return;

  const targetProcess = pythonProcess;
  writeQueue = writeQueue.then(() => new Promise((resolve) => {
    targetProcess.stdin.write(text + '\n', 'utf8', () => resolve());
  })).catch((error) => {
    log(`转发失败: ${error.message}`);
  });
}

function flushBuffer(connection) {
  const timer = flushTimers.get(connection);
  if (timer) clearTimeout(timer);
  flushTimers.delete(connection);
  const buffer = buffers.get(connection);
  if (!buffer) return;
  buffers.delete(connection);
  if (buffer.length) forwardLine(buffer.toString('utf8'));
}

class RxCharacteristic extends bleno.Characteristic {
  constructor(txCharacteristic) {
    super({
      uuid: RX_UUID,
      properties: ['write', 'writeWithoutResponse'],
      secure: [],
    });
    this.txCharacteristic = txCharacteristic;
  }

  onWriteRequest(connection, data, offset, withoutResponse, callback) {
    const current = buffers.get(connection) || Buffer.alloc(0);
    const combined = Buffer.concat([current, data]);
    let start = 0;
    let index = combined.indexOf(0x0a, start);
    while (index !== -1) {
      forwardLine(combined.slice(start, index).toString('utf8'));
      start = index + 1;
      index = combined.indexOf(0x0a, start);
    }
    const remaining = combined.slice(start);
    if (remaining.length) buffers.set(connection, remaining);
    else buffers.delete(connection);

    const oldTimer = flushTimers.get(connection);
    if (oldTimer) clearTimeout(oldTimer);
    flushTimers.set(connection, setTimeout(() => flushBuffer(connection), IDLE_FLUSH_MS));

    this.txCharacteristic.notify(Buffer.from('OK', 'utf8'), connection);
    callback(this.RESULT_SUCCESS);
  }
}

class TxCharacteristic extends bleno.Characteristic {
  constructor() {
    super({
      uuid: TX_UUID,
      properties: ['notify'],
      secure: [],
    });
  }

  onSubscribe(connection, maxValueSize, updateValueCallback) {
    log(`手机已订阅通知: ${connection}`);
    super.onSubscribe(connection, maxValueSize, updateValueCallback);
  }

  onUnsubscribe(connection) {
    log(`手机已取消通知: ${connection}`);
    super.onUnsubscribe(connection);
  }
}

const txCharacteristic = new TxCharacteristic();
const rxCharacteristic = new RxCharacteristic(txCharacteristic);
const service = new bleno.PrimaryService({
  uuid: SERVICE_UUID,
  characteristics: [rxCharacteristic, txCharacteristic],
});

bleno.on('stateChange', (state) => {
  log(`蓝牙状态: ${state}`);
  if (state === 'poweredOn') log('蓝牙已就绪');
  if (state === 'poweredOff') log('蓝牙已关闭，请打开 Windows 蓝牙');
});

bleno.on('advertisingStart', (error) => {
  if (error) log(`广播启动失败: ${error.message || error}`);
  else log('BLE 广播已启动，等待手机连接');
});

bleno.on('accept', (address) => {
  log(`手机已连接: ${address}`);
});

bleno.on('disconnect', (address) => {
  log(`手机已断开: ${address}`);
  buffers.delete(address);
  const timer = flushTimers.get(address);
  if (timer) clearTimeout(timer);
  flushTimers.delete(address);
});

async function main() {
  console.log('=== 蓝牙语音输入 BLE 版 - 电脑端 ===');
  console.log('无需网络，无需 COM 口。按 Ctrl+C 退出。\n');

  if (!externalReceiver && !receiverExe && !fs.existsSync(pythonScript)) {
    throw new Error(`找不到文字接收器脚本: ${pythonScript}`);
  }

  startPython();
  await bleno.waitForPoweredOnAsync(15000);
  await bleno.setServicesAsync([service]);
  await bleno.startAdvertisingAsync('BLE-Voice-Input', [SERVICE_UUID]);
  log('BLE 服务已就绪');
}

async function shutdown() {
  if (stopping) return;
  stopping = true;
  log('正在停止...');
  try { await bleno.stopAdvertisingAsync(); } catch (_) {}
  if (pythonRestartTimer) clearTimeout(pythonRestartTimer);
  if (pythonProcess && pythonProcess.stdin) pythonProcess.stdin.end();
  if (pythonProcess) pythonProcess.kill();
  process.exit(0);
}

main().catch((error) => {
  console.error('启动失败:', error);
  process.exitCode = 1;
});

process.on('SIGINT', shutdown);
process.on('SIGTERM', shutdown);
