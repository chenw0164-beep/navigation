/**
 * BLE 客户端：扫描 / 连接 / 断线重连 / 节流写
 *
 * 与 ESP32（NaviRelay-175）约定：
 *   服务  0000ffe0-0000-1000-8000-00805f9b34fb
 *   特征  0000ffe1-0000-1000-8000-00805f9b34fb  （JSON 快照，写）
 *
 * 教训（Android 版踩过）：写太快会把 GATT 队列打满、整包被系统丢弃，
 * 表现就是"屏幕不动"。这里统一 30ms 闸门 + 失败重发 + 超长分片。
 */
import { ble, constant } from '@kit.ConnectivityKit';
import { BusinessError } from '@kit.BasicServicesKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { util } from '@kit.ArkTS';
import { appendCruise, buildCruiseSnapshot, buildSnapshot, CruiseTelemetry, enforceFrameBudget, monotonicMs, NaviModel } from '../model/NaviState';

const SERVICE_UUID: string = '0000ffe0-0000-1000-8000-00805f9b34fb';
const CHAR_UUID: string = '0000ffe1-0000-1000-8000-00805f9b34fb';
const TEXT_CHAR_UUID: string = '0000ffe2-0000-1000-8000-00805f9b34fb';
const TARGET_NAME: string = 'NaviRelay-175';

const WRITE_GAP_MS: number = 30;     // 全局写闸门
const MAX_CHUNK_SIZE: number = 504;
const DEFAULT_ATT_PAYLOAD: number = 20;
const CHUNK_GAP_MS: number = 45;     // 与安卓版一致
const RETRY_MAX: number = 4;
const TEXT_RETRY_MAX: number = 2;
const MAX_TEXT_QUEUE: number = 64;
const MTU_WAIT_MS: number = 250;
const SCAN_FALLBACK_AFTER_TIMEOUTS: number = 3;
const SCAN_FALLBACK_MS: number = 6000;
const LINK_TIMEOUT_MS: number = 15000;
const DISCOVERY_TIMEOUT_MS: number = 8000;
const WRITE_TIMEOUT_MS: number = 2500;
const NAV_REPLAY_MS: number = 3000;
const STABLE_LINK_MS: number = 10000;

export type BleStateListener = (connected: boolean, text: string) => void;

/** 扫描到的设备（给界面列表用） */
export class BleDeviceItem {
  deviceId: string = '';
  name: string = '';
  rssi: number = 0;
}

export type BleDeviceListener = (devices: Array<BleDeviceItem>) => void;

export class BleClient {

  private static inst: BleClient | null = null;
  static getInstance(): BleClient {
    if (BleClient.inst === null) {
      BleClient.inst = new BleClient();
    }
    return BleClient.inst;
  }
  private gatt: ble.GattClientDevice | null = null;
  private connected: boolean = false;
  private scanning: boolean = false;
  private starting: boolean = false;

  private lastWriteAt: number = 0;
  private latestNav: NaviModel | null = null;
  private navObservedMs: number = -1;
  private navQueued: boolean = false;
  private latestCruise: CruiseTelemetry | undefined = undefined;
  private cruiseQueued: boolean = false;
  private textQueue: Array<Uint8Array> = [];
  private writeInFlight: boolean = false;
  private completedNoResponseFrames: number = 0;
  private connectionEpoch: number = 0;
  private attPayload: number = DEFAULT_ATT_PAYLOAD;
  private connectionListener: ((state: ble.BLEConnectionChangeState) => void) | null = null;
  private mtuListener: ((mtu: number) => void) | null = null;
  private pumpTimer: number = -1;
  private reconnectTimer: number = -1;
  private watchdogTimer: number = -1;
  private mtuWaitTimer: number = -1;
  private scanFallbackTimer: number = -1;
  private readySinceMs: number = -1;
  private sessionWasReady: boolean = false;
  private discoveredByScan: boolean = false;
  private directTimeoutStreak: number = 0;
  private scanListener: ((results: Array<ble.ScanResult>) => void) | null = null;
  private reconnectAttempts: number = 0;

  private savedAddress: string = '';
  private listener: BleStateListener | null = null;
  private deviceListener: BleDeviceListener | null = null;
  private hasService: boolean = false;
  private hasTextService: boolean = false;
  private discoverTries: number = 0;
  private found: Array<BleDeviceItem> = [];
  private encoder: util.TextEncoder = new util.TextEncoder();

  // ---------------------------------------------------------------- 对外接口

  setListener(l: BleStateListener): void {
    this.listener = l;
  }

  setDeviceListener(l: BleDeviceListener): void {
    this.deviceListener = l;
  }

  /** 界面「扫描设备」：手动开始扫描（清空旧列表） */
  beginScan(): void {
    if (this.scanning || this.gatt !== null) return;
    this.clearTimers();
    this.starting = true;
    this.discoveredByScan = true;
    this.directTimeoutStreak = 0;
    this.reconnectAttempts = 0;
    this.found = [];
    this.emitDevices();
    this.startScan();
  }

  endScan(): void {
    if (this.isConnected()) return;
    this.halt('扫描已停止');
  }

  connectDevice(address: string): void {
    this.connectTo(address);
  }

  disconnect(): void {
    this.halt('已断开');
  }

  isConnected(): boolean {
    return this.connected && this.hasService;
  }

  /** Whether a user-initiated scan, connection, or reconnect loop is currently active. */
  isActive(): boolean {
    return this.starting;
  }

  hasTextChannel(): boolean {
    return this.connected && this.hasTextService;
  }

  /** Retain an already-started background task while this user session reconnects. */
  isRecovering(): boolean {
    return this.starting && this.sessionWasReady && !this.hasService;
  }

  getCompletedNoResponseFrames(): number {
    return this.completedNoResponseFrames;
  }

  start(address: string): void {
    if (address.length > 0) {
      this.discoveredByScan = false;
      this.directTimeoutStreak = 0;
      this.connectTo(address);
    } else {
      this.beginScan();
    }
  }

  stop(): void {
    this.halt('已停止');
  }

  private halt(text: string): void {
    this.starting = false;
    this.sessionWasReady = false;
    this.discoveredByScan = false;
    this.directTimeoutStreak = 0;
    this.clearTimers();
    this.stopScan();
    this.latestNav = null;
    this.navObservedMs = -1;
    this.clearCruise();
    this.clearTextQueue();
    this.closeGatt();
    this.emit(false, text);
  }

  /** A short outage coalesces to the newest observation; explicit stop clears it. */
  push(model: NaviModel): void {
    if (this.starting) {
      this.latestNav = model;
      this.navObservedMs = monotonicMs();
      this.navQueued = true;
      this.pump();
    }
  }

  pushCruise(data: CruiseTelemetry): void {
    if (this.starting) {
      this.latestCruise = data;
      this.cruiseQueued = true;
      this.pump();
    }
  }

  pushTextPackets(packets: Array<Uint8Array>): void {
    if (!this.connected || !this.hasTextService || packets.length === 0) {
      return;
    }
    for (let i: number = 0; i < packets.length; i++) {
      if (this.textQueue.length >= MAX_TEXT_QUEUE) {
        this.textQueue.shift();
      }
      this.textQueue.push(packets[i]);
    }
    this.pump();
  }

  clearTextQueue(): void {
    this.textQueue = [];
  }

  clearCruise(): void {
    this.latestCruise = undefined;
    this.cruiseQueued = false;
  }

  // ---------------------------------------------------------------- 扫描

  private startScan(): void {
    if (!this.starting || this.scanning || this.gatt !== null) return;
    const listener = (results: Array<ble.ScanResult>): void => {
      if (this.scanning && this.scanListener === listener) this.onDeviceFound(results);
    };
    this.scanning = true;
    this.scanListener = listener;
    try {
      ble.on('BLEDeviceFind', listener);
      const filters: Array<ble.ScanFilter> = [{ name: TARGET_NAME }];
      const options: ble.ScanOptions = {
        interval: 0,
        dutyMode: ble.ScanDuty.SCAN_MODE_LOW_LATENCY,
        matchMode: ble.MatchMode.MATCH_MODE_AGGRESSIVE
      };
      ble.startBLEScan(filters, options);
      if (this.scanListener === listener) this.emit(false, '正在搜索 ' + TARGET_NAME);
    } catch (e) {
      const err = e as BusinessError;
      hilog.warn(0x0001, 'RelayBle', 'event=scan_error code=%{public}d', err.code);
      this.stopScan();
      this.scheduleReconnect();
    }
  }

  private stopScan(): void {
    if (!this.scanning) {
      return;
    }
    const listener = this.scanListener;
    this.scanning = false;
    this.scanListener = null;
    try { ble.stopBLEScan(); } catch (_) { }
    if (listener !== null) {
      try { ble.off('BLEDeviceFind', listener); } catch (_) { }
    }
  }

  private onDeviceFound = (results: Array<ble.ScanResult>): void => {
    let changed: boolean = false;
    for (let i = 0; i < results.length; i++) {
      const r = results[i];
      if (r.deviceId.length === 0) {
        continue;
      }
      // 记录到列表（同名去重）
      let exists: boolean = false;
      for (let k = 0; k < this.found.length; k++) {
        if (this.found[k].deviceId === r.deviceId) {
          exists = true;
          this.found[k].rssi = r.rssi;
          break;
        }
      }
      if (!exists) {
        const item = new BleDeviceItem();
        item.deviceId = r.deviceId;
        item.name = r.deviceName !== undefined && r.deviceName.length > 0 ? r.deviceName : r.deviceId;
        item.rssi = r.rssi;
        this.found.push(item);
        changed = true;
      }
      if (r.deviceName === TARGET_NAME || r.deviceId === this.savedAddress) {
        if (changed) {
          this.emitDevices();
        }
        this.connectTo(r.deviceId);
        return;
      }
    }
    if (changed) {
      this.emitDevices();
    }
  };

  private emitDevices(): void {
    const l: BleDeviceListener | null = this.deviceListener;
    if (l !== null) {
      l(this.found.slice());
    }
  }

  // ---------------------------------------------------------------- 连接

  connectTo(address: string): void {
    if (address.length === 0 || (this.gatt !== null && this.savedAddress === address)) return;
    if (this.savedAddress.length > 0 && address !== this.savedAddress) {
      this.sessionWasReady = false;
      this.latestNav = null;
      this.navObservedMs = -1;
      this.clearCruise();
      this.reconnectAttempts = 0;
    }
    this.starting = true;
    this.savedAddress = address;
    this.clearTimers();
    this.stopScan();
    this.closeGatt();
    try {
      const client: ble.GattClientDevice = ble.createGattClientDevice(address);
      this.gatt = client;
      const onState = (state: ble.BLEConnectionChangeState): void => {
        if (this.gatt === client) {
          this.onConnectionStateChange(state);
        }
      };
      const onMtu = (mtu: number): void => {
        if (this.gatt === client && this.connected && mtu >= 23) {
          this.attPayload = Math.min(MAX_CHUNK_SIZE, Math.floor(mtu) - 3);
          if (this.mtuWaitTimer !== -1) {
            clearTimeout(this.mtuWaitTimer);
            this.mtuWaitTimer = -1;
            this.pump();
          }
        }
      };
      this.connectionListener = onState;
      this.mtuListener = onMtu;
      client.on('BLEConnectionStateChange', onState);
      client.on('BLEMtuChange', onMtu);
      this.watch(this.connectionEpoch, LINK_TIMEOUT_MS, 'connect_timeout');
      this.emit(false, '正在连接接收端');
      client.connect();
    } catch (e) {
      const err = e as BusinessError;
      this.recover('connect_error', err.code);
    }
  }

  private onConnectionStateChange = (state: ble.BLEConnectionChangeState): void => {
    const st: ble.ProfileConnectionState = state.state;
    if (st === constant.ProfileConnectionState.STATE_CONNECTED) {
      if (this.connected) return;
      this.connected = true;
      this.discoverTries = 0;
      this.emit(false, '正在发现接收端服务');
      this.watch(this.connectionEpoch, DISCOVERY_TIMEOUT_MS, 'discovery_timeout');
      // 先取服务再协商 MTU，避免刚连上就请求导致 getServices 超时。
      const epoch: number = this.connectionEpoch;
      setTimeout(() => {
        if (this.connectionEpoch === epoch && this.connected) {
          this.refreshServices();
        }
      }, 700);
    } else if (st === constant.ProfileConnectionState.STATE_DISCONNECTED) {
      this.recover('link_disconnected');
    }
  };

  /** 协商 MTU：固件按 517 配置，安卓版也是 517，不协商会按 23 截断 */
  private setMtu(): void {
    const g: ble.GattClientDevice | null = this.gatt;
    if (g === null) {
      return;
    }
    try {
      g.setBLEMtuSize(517);
      console.info('[BLE] 请求 MTU 517');
    } catch (e) {
      const err = e as BusinessError;
      console.error('[BLE] setBLEMtuSize 失败: ' + err.code);
    }
  }

  /** 连接后必须取一次服务，否则 writeCharacteristicValue 会报 Not found character(401) */
  private async refreshServices(): Promise<void> {
    const g: ble.GattClientDevice | null = this.gatt;
    if (g === null) {
      return;
    }
    const epoch: number = this.connectionEpoch;
    try {
      const services: Array<ble.GattService> = await g.getServices();
      if (epoch !== this.connectionEpoch || !this.connected) {
        return;
      }
      let found: boolean = false;
      let foundText: boolean = false;
      for (let i = 0; i < services.length; i++) {
        const svc: ble.GattService = services[i];
        if (svc.serviceUuid.toLowerCase() === SERVICE_UUID.toLowerCase()) {
          const chars: Array<ble.BLECharacteristic> = svc.characteristics;
          for (let k = 0; k < chars.length; k++) {
            const uuid: string = chars[k].characteristicUuid.toLowerCase();
            if (uuid === CHAR_UUID.toLowerCase()) {
              found = true;
            } else if (uuid === TEXT_CHAR_UUID.toLowerCase()) {
              foundText = true;
            }
          }
        }
      }
      console.info('[BLE] 服务发现: ' + services.length + ' 个服务, FFE1=' + (found ? '有' : '无') +
        ', FFE2=' + (foundText ? '有' : '无'));
      if (found) {
        this.cancelWatch();
        this.hasService = true;
        this.hasTextService = foundText;
        this.sessionWasReady = true;
        this.directTimeoutStreak = 0;
        this.readySinceMs = monotonicMs();
        hilog.info(0x0001, 'RelayBle', 'event=ready epoch=%{public}d ffe2=%{public}d', epoch, foundText ? 1 : 0);
        this.setMtu();
        this.emit(true, '已连接');
        if (this.attPayload > DEFAULT_ATT_PAYLOAD) {
          this.pump();
        } else {
          // Real stacks negotiate MTU asynchronously; briefly wait to avoid splitting the first packet into 20B chunks.
          this.mtuWaitTimer = setTimeout(() => {
            if (this.connectionEpoch === epoch) {
              this.mtuWaitTimer = -1;
              this.pump();
            }
          }, MTU_WAIT_MS);
        }
        return;
      }
    } catch (e) {
      const err = e as BusinessError;
      console.error('[BLE] getServices 失败: ' + err.code);
    }
    // 失败重试（最多 5 次）
    if (epoch !== this.connectionEpoch || !this.connected) return;
    if (this.discoverTries < 5) {
      this.discoverTries++;
      setTimeout(() => {
        if (epoch === this.connectionEpoch && this.connected) {
          this.refreshServices();
        }
      }, 800);
    } else {
      this.recover('service_unavailable');
    }
  }

  private cancelWatch(): void {
    if (this.watchdogTimer !== -1) {
      clearTimeout(this.watchdogTimer);
      this.watchdogTimer = -1;
    }
  }

  private watch(epoch: number, ms: number, reason: string): void {
    this.cancelWatch();
    this.watchdogTimer = setTimeout(() => {
      if (this.connectionEpoch === epoch) this.recover(reason);
    }, ms);
  }

  private recover(reason: string, code: number = 0): void {
    if (!this.starting) return;
    if (this.readySinceMs >= 0 && monotonicMs() - this.readySinceMs >= STABLE_LINK_MS) {
      this.reconnectAttempts = 0;
    }
    if (reason === 'connect_timeout') {
      this.directTimeoutStreak++;
    } else {
      this.directTimeoutStreak = 0;
    }
    hilog.warn(0x0001, 'RelayBle', 'event=%{public}s epoch=%{public}d code=%{public}d retry=%{public}d',
      reason, this.connectionEpoch, code, this.reconnectAttempts + 1);
    this.closeGatt();
    this.emit(false, reason === 'link_disconnected' ? '蓝牙已断开，正在重连' : '接收服务未就绪，正在重连');
    this.scheduleReconnect();
  }

  private closeGatt(): void {
    this.connected = false;
    this.readySinceMs = -1;
    this.cancelWatch();
    this.resetWrites();
    const g: ble.GattClientDevice | null = this.gatt;
    const onState = this.connectionListener;
    const onMtu = this.mtuListener;
    this.gatt = null;
    this.connectionListener = null;
    this.mtuListener = null;
    if (g === null) {
      return;
    }
    try {
      if (onState !== null) {
        g.off('BLEConnectionStateChange', onState);
      }
      if (onMtu !== null) {
        g.off('BLEMtuChange', onMtu);
      }
    } catch (e) {
      console.warn('[BLE] 清理监听失败: ' + (e as BusinessError).code);
    }
    try {
      g.disconnect();
    } catch (e) {
      console.warn('[BLE] 关闭连接异常: ' + (e as BusinessError).code);
    }
    try {
      g.close();
    } catch (e) {
      console.warn('[BLE] 释放连接异常: ' + (e as BusinessError).code);
    }
  }

  /** 0.5s 起，逐次加长，最多 5s 一次 */
  private scheduleReconnect(): void {
    if (!this.starting) {
      return;
    }
    if (this.reconnectTimer !== -1) {
      return;
    }
    this.reconnectAttempts++;
    let delay: number = 500 * this.reconnectAttempts;
    if (delay > 5000) {
      delay = 5000;
    }
    const epoch: number = this.connectionEpoch;
    this.reconnectTimer = setTimeout(() => {
      if (epoch !== this.connectionEpoch) return;
      this.reconnectTimer = -1;
      if (!this.starting || this.gatt !== null || this.scanning) {
        return;
      }
      if (this.savedAddress.length > 0 &&
        !(this.discoveredByScan && this.directTimeoutStreak >= SCAN_FALLBACK_AFTER_TIMEOUTS)) {
        this.connectTo(this.savedAddress);
      } else {
        this.directTimeoutStreak = 0;
        this.startScan();
        if (this.scanning && this.savedAddress.length > 0) {
          this.scanFallbackTimer = setTimeout(() => {
            this.scanFallbackTimer = -1;
            if (this.starting && this.scanning && this.gatt === null) {
              this.stopScan();
              this.scheduleReconnect();
            }
          }, SCAN_FALLBACK_MS);
        }
      }
    }, delay);
  }

  // ---------------------------------------------------------------- 写

  private resetWrites(): void {
    this.connectionEpoch++;
    this.hasService = false;
    this.hasTextService = false;
    this.attPayload = DEFAULT_ATT_PAYLOAD;
    this.lastWriteAt = 0;
    this.navQueued = this.latestNav !== null;
    this.cruiseQueued = this.latestCruise !== undefined;
    this.textQueue = [];
    this.writeInFlight = false;
    if (this.pumpTimer !== -1) {
      clearTimeout(this.pumpTimer);
      this.pumpTimer = -1;
    }
    if (this.mtuWaitTimer !== -1) {
      clearTimeout(this.mtuWaitTimer);
      this.mtuWaitTimer = -1;
    }
  }

  private pump(): void {
    const client = this.gatt;
    const hasText: boolean = this.hasTextService && this.textQueue.length > 0;
    if (client === null || !this.connected || !this.hasService || this.writeInFlight ||
      this.pumpTimer !== -1 || this.mtuWaitTimer !== -1 ||
      (!this.navQueued && !this.cruiseQueued && !hasText)) {
      return;
    }
    const now: number = monotonicMs();
    const wait: number = now >= 0 && this.lastWriteAt > 0 ? WRITE_GAP_MS - (now - this.lastWriteAt) : 0;
    if (wait > 0) {
      this.pumpTimer = setTimeout(() => {
        this.pumpTimer = -1;
        this.pump();
      }, wait);
      return;
    }
    if (this.navQueued || this.cruiseQueued) {
      const navFresh = this.navObservedMs >= 0 && now >= this.navObservedMs &&
        now - this.navObservedMs < NAV_REPLAY_MS;
      const navigation = this.navQueued && navFresh ? this.latestNav : null;
      const cruise = this.latestCruise;
      this.navQueued = false;
      this.cruiseQueued = false;
      if (navigation !== null || cruise !== undefined) {
        // Keep route, terminal event, timestamp and lane arrays identical across retries.
        const navigationJson: string | null = navigation === null ? null : buildSnapshot(navigation);
        this.lastWriteAt = now >= 0 ? now : 0;
        this.writeInFlight = true;
        this.writeFrame(client, this.connectionEpoch, navigationJson, this.attPayload);
        return;
      }
    }
    if (this.hasTextService && this.textQueue.length > 0) {
      const packet: Uint8Array | undefined = this.textQueue.shift();
      if (packet !== undefined && packet.length > 0) {
        this.lastWriteAt = now >= 0 ? now : 0;
        this.writeInFlight = true;
        this.writeTextPacket(client, this.connectionEpoch, packet, this.attPayload);
      }
    }
  }

  private snapshot(navigation: string | null, cruise: CruiseTelemetry | undefined, nowMs: number): string {
    let raw: string = '';
    if (navigation !== null) {
      if (cruise === undefined) {
        raw = navigation;
      } else {
        const packet = JSON.parse(navigation) as Record<string, Object>;
        appendCruise(packet, cruise, nowMs);
        raw = JSON.stringify(packet);
      }
    } else {
      raw = cruise !== undefined ? buildCruiseSnapshot(cruise, nowMs) : '';
    }
    return raw.length > 0 ? enforceFrameBudget(raw) : '';
  }

  private bytesForAttempt(navigation: string | null, chunkSize: number, retries: number): Uint8Array {
    const now = monotonicMs();
    const cruise = now < 0 && this.latestCruise !== undefined ? new CruiseTelemetry() : this.latestCruise;
    this.cruiseQueued = false;
    const bytes = this.encoder.encodeInto(this.snapshot(navigation, cruise, now));
    if (bytes.length <= chunkSize) return bytes;
    // A fragmented object is immutable once transmission starts. Budget the remaining fragment
    // gaps and possible retries conservatively; an atomic write uses its actual attempt time.
    const gaps = Math.ceil(bytes.length / chunkSize) - 1;
    const allowance = gaps * CHUNK_GAP_MS + (RETRY_MAX - retries) * 60;
    return this.encoder.encodeInto(this.snapshot(navigation, cruise, now + allowance));
  }

  private waitMs(ms: number): Promise<void> {
    return new Promise<void>((resolve) => {
      setTimeout(() => resolve(), ms);
    });
  }

  private async writeFrame(client: ble.GattClientDevice, epoch: number, navigation: string | null,
    chunkSize: number): Promise<void> {
    let retries: number = 0;
    try {
      if (epoch !== this.connectionEpoch || client !== this.gatt || !this.connected) return;
      let bytes = this.bytesForAttempt(navigation, chunkSize, retries);
      for (let offset: number = 0; offset < bytes.length;) {
        if (epoch !== this.connectionEpoch || !this.connected || client !== this.gatt) {
          return;
        }
        const end: number = Math.min(offset + chunkSize, bytes.length);
        const characteristic: ble.BLECharacteristic = {
          serviceUuid: SERVICE_UUID,
          characteristicUuid: CHAR_UUID,
          characteristicValue: bytes.slice(offset, end).buffer as ArrayBuffer,
          descriptors: []
        };
        try {
          this.watch(epoch, WRITE_TIMEOUT_MS, 'write_timeout');
          await client.writeCharacteristicValue(characteristic, ble.GattWriteType.WRITE_NO_RESPONSE);
          if (epoch !== this.connectionEpoch || client !== this.gatt) return;
          this.cancelWatch();
          offset = end;
          if (offset < bytes.length) {
            await this.waitMs(CHUNK_GAP_MS);
          }
        } catch (e) {
          const err = e as BusinessError;
          if (epoch !== this.connectionEpoch || client !== this.gatt) {
            return;
          }
          this.cancelWatch();
          if (err.code === 2901003 || retries >= RETRY_MAX) {
            this.recover('write_error', err.code);
            return;
          }
          retries++;
          await this.waitMs(60);
          if (offset === 0 && bytes.length <= chunkSize) {
            if (epoch !== this.connectionEpoch || client !== this.gatt || !this.connected) return;
            bytes = this.bytesForAttempt(navigation, chunkSize, retries);
            if (bytes.length === 0) return;
          }
        }
      }
      if (epoch === this.connectionEpoch && client === this.gatt && this.connected) {
        this.completedNoResponseFrames++;
      }
    } finally {
      if (epoch === this.connectionEpoch && client === this.gatt) {
        this.writeInFlight = false;
        const doneAt: number = monotonicMs();
        this.lastWriteAt = doneAt >= 0 ? doneAt : 0;
        this.pump();
      }
    }
  }

  private async writeTextPacket(client: ble.GattClientDevice, epoch: number, bytes: Uint8Array,
    chunkSize: number): Promise<void> {
    let retries: number = 0;
    try {
      if (epoch !== this.connectionEpoch || client !== this.gatt || !this.connected || !this.hasTextService) {
        return;
      }
      for (let offset: number = 0; offset < bytes.length;) {
        if (epoch !== this.connectionEpoch || !this.connected || client !== this.gatt || !this.hasTextService) {
          return;
        }
        const end: number = Math.min(offset + chunkSize, bytes.length);
        const characteristic: ble.BLECharacteristic = {
          serviceUuid: SERVICE_UUID,
          characteristicUuid: TEXT_CHAR_UUID,
          characteristicValue: bytes.slice(offset, end).buffer as ArrayBuffer,
          descriptors: []
        };
        try {
          this.watch(epoch, WRITE_TIMEOUT_MS, 'write_timeout');
          await client.writeCharacteristicValue(characteristic, ble.GattWriteType.WRITE_NO_RESPONSE);
          if (epoch !== this.connectionEpoch || client !== this.gatt) return;
          this.cancelWatch();
          offset = end;
          if (offset < bytes.length) {
            await this.waitMs(CHUNK_GAP_MS);
          }
        } catch (e) {
          const err = e as BusinessError;
          if (epoch !== this.connectionEpoch || client !== this.gatt) {
            return;
          }
          this.cancelWatch();
          if (err.code === 2901003) {
            this.recover('write_error', err.code);
            return;
          }
          if (retries >= TEXT_RETRY_MAX) {
            // Non-critical text bitmap packet: drop this packet without tearing down the live link.
            return;
          }
          retries++;
          await this.waitMs(60);
        }
      }
    } finally {
      if (epoch === this.connectionEpoch && client === this.gatt) {
        this.writeInFlight = false;
        const doneAt: number = monotonicMs();
        this.lastWriteAt = doneAt >= 0 ? doneAt : 0;
        this.pump();
      }
    }
  }

  // ---------------------------------------------------------------- 其它

  private clearTimers(): void {
    if (this.pumpTimer !== -1) {
      clearTimeout(this.pumpTimer);
      this.pumpTimer = -1;
    }
    if (this.reconnectTimer !== -1) {
      clearTimeout(this.reconnectTimer);
      this.reconnectTimer = -1;
    }
    if (this.mtuWaitTimer !== -1) {
      clearTimeout(this.mtuWaitTimer);
      this.mtuWaitTimer = -1;
    }
    if (this.scanFallbackTimer !== -1) {
      clearTimeout(this.scanFallbackTimer);
      this.scanFallbackTimer = -1;
    }
  }

  private emit(connected: boolean, text: string): void {
    const l: BleStateListener | null = this.listener;
    if (l !== null) {
      l(connected, text);
    }
  }
}
