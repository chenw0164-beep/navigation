import { monotonicMs } from '../navi/NativeCruiseLocation';
export { monotonicMs };

/**
 * 导航状态 + BLE JSON 快照（v2 协议）
 *
 * 协议必须与 Android 版 / ESP32 固件完全一致，键名一个都不能改：
 *   v, ts, clock, nav_active, arrived, arrival_event, amap_connected,
 *   road, next_road, dist_m, time_s, eta, spd, next_m, act, lights,
 *   tl_s, tl_status, spd_limit, spd_limit_d, cam_n, cam_d,
 *   lane_n, lane_arrow, lane_opt, lane_rec_dir, lane_cur, msg
 */
export class NaviModel {
  navActive: boolean = false;
  arrived: boolean = false;
  navigationEnded: boolean = false;
  arrivalEventMs: number = 0;
  amapConnected: boolean = false;

  road: string = '-';
  nextRoad: string = '-';
  remainMeters: number = -1;   // dist_m  剩余全程距离(米)
  totalMeters: number = -1;    // total_m 路线总距离(米)，-1=未知
  trafficBar: string = '';     // tbar    全程路况条（最多24段，0=未知 1=畅通 2=缓行 3=拥堵 4=严重拥堵）
  remainSeconds: number = -1;  // time_s  剩余时间(秒)
  eta: string = '-';           // eta     预计到达 HH:mm

  speed: number = -1;          // spd     当前车速 km/h，-1=无
  nextMeters: number = -1;     // next_m  距下一动作(米)
  act: number = -1;            // act     转向码（高德 IconType）
  lights: number = -1;         // lights  红绿灯个数
  tlSeconds: number = -1;      // tl_s    红绿灯倒计时
  tlStatus: number = -1;       // tl_status

  speedLimit: number = -1;     // spd_limit 当前限速，-1=无
  speedLimitDist: number = -1; // spd_limit_d
  camCount: number = 0;        // cam_n
  camDist: number = -1;        // cam_d

  laneArrows: number[] = [];   // lane_arrow
  laneOpt: number[] = [];      // lane_opt
  laneRecDir: number[] = [];   // lane_rec_dir
  laneCur: number = -1;        // lane_cur
  msg: string = '';            // msg

  /** 拷贝一份，避免渲染线程读到半更新状态 */
  clone(): NaviModel {
    const m = new NaviModel();
    m.navActive = this.navActive;
    m.arrived = this.arrived;
    m.navigationEnded = this.navigationEnded;
    m.arrivalEventMs = this.arrivalEventMs;
    m.amapConnected = this.amapConnected;
    m.road = this.road;
    m.nextRoad = this.nextRoad;
    m.remainMeters = this.remainMeters;
    m.totalMeters = this.totalMeters;
    m.trafficBar = this.trafficBar;
    m.remainSeconds = this.remainSeconds;
    m.eta = this.eta;
    m.speed = this.speed;
    m.nextMeters = this.nextMeters;
    m.act = this.act;
    m.lights = this.lights;
    m.tlSeconds = this.tlSeconds;
    m.tlStatus = this.tlStatus;
    m.speedLimit = this.speedLimit;
    m.speedLimitDist = this.speedLimitDist;
    m.camCount = this.camCount;
    m.camDist = this.camDist;
    m.laneArrows = this.laneArrows.slice();
    m.laneOpt = this.laneOpt.slice();
    m.laneRecDir = this.laneRecDir.slice();
    m.laneCur = this.laneCur;
    m.msg = this.msg;
    return m;
  }
}

/** 限长，ESP32 一行只放得下这么多字 */
export function limitChars(s: string, max: number): string {
  if (!s || s.length === 0) {
    return '-';
  }
  return s.length <= max ? s : s.substring(0, max);
}

/** HH:mm */
export function nowClock(): string {
  const d = new Date();
  const hh = d.getHours() < 10 ? '0' + d.getHours() : '' + d.getHours();
  const mm = d.getMinutes() < 10 ? '0' + d.getMinutes() : '' + d.getMinutes();
  return hh + ':' + mm;
}

/** 秒数 -> HH:mm（预计到达） */
export function etaFrom(remainSeconds: number): string {
  if (remainSeconds <= 0) {
    return '-';
  }
  const t = new Date(Date.now() + remainSeconds * 1000);
  const hh = t.getHours() < 10 ? '0' + t.getHours() : '' + t.getHours();
  const mm = t.getMinutes() < 10 ? '0' + t.getMinutes() : '' + t.getMinutes();
  return hh + ':' + mm;
}

// Deadlines use the elapsed clock, including time spent with the screen off.
export class CruiseTelemetry {
  speedTenths: number = -1;
  speedUntilMs: number = 0;
  limitKph: number = -1;
  limitUntilMs: number = 0;
  cameraDist: number = -1;
  cameraUntilMs: number = 0;
  lightDirection: number = 0;
  lightStatus: number = -1;
  lightSeconds: number = -1;
  lightObservedMs: number = 0;
  lightUntilMs: number = 0;
  // Local display boundary; the on-wire fields retain their existing meaning.
  lightNextChangeMs: number = 0;
}

function remaining(deadline: number, now: number, maximum: number): number {
  return Number.isFinite(deadline) && Number.isFinite(now) ?
    Math.min(maximum, Math.max(0, Math.floor(deadline - now))) : 0;
}

export function appendCruise(obj: Record<string, Object>, sample: CruiseTelemetry, now: number): void {
  const speedTtl: number = remaining(sample.speedUntilMs, now, 3000);
  const speedValid: boolean = speedTtl > 0 && Number.isInteger(sample.speedTenths) &&
    sample.speedTenths >= 0 && sample.speedTenths <= 2000;
  const limitTtl: number = remaining(sample.limitUntilMs, now, 5000);
  const limitValid: boolean = limitTtl > 0 && Number.isInteger(sample.limitKph) &&
    sample.limitKph > 0 && sample.limitKph <= 200;
  obj['cr_spd'] = speedValid ? sample.speedTenths : -1;
  obj['cr_ttl_ms'] = speedValid ? speedTtl : 0;
  obj['cr_lim'] = limitValid ? sample.limitKph : -1;
  obj['cr_lim_ttl_ms'] = limitValid ? limitTtl : 0;
  const camTtl: number = remaining(sample.cameraUntilMs, now, 5000);
  const camValid: boolean = camTtl > 0 && Number.isInteger(sample.cameraDist) &&
    sample.cameraDist > 0 && sample.cameraDist <= 500;
  obj['cr_cam'] = camValid ? sample.cameraDist : 0;
  if (camValid) {
    obj['cr_cam_ttl'] = camTtl;
  }

  const lampTtl: number = remaining(sample.lightUntilMs, now, 5000);
  const elapsed: number = now - sample.lightObservedMs;
  // lightSeconds === 0 explicitly represents a live color-only small-road lamp (no countdown);
  // a timed countdown (lightSeconds > 0) decaying to <= 0 is still strictly invalidated.
  const colorOnly: boolean = sample.lightSeconds === 0;
  const seconds: number = colorOnly ? 0 : (sample.lightSeconds - Math.floor(elapsed / 1000));
  const lampValid: boolean = lampTtl > 0 && elapsed >= 0 && Number.isInteger(seconds) &&
    (colorOnly ? seconds === 0 : (seconds > 0 && seconds <= 999)) &&
    Number.isInteger(sample.lightDirection) &&
    sample.lightDirection >= 1 && sample.lightDirection <= 4 &&
    (sample.lightStatus === 2 || sample.lightStatus === 4 || sample.lightStatus === 8);
  // Explicit invalidation keeps expired lamp data out of the receiver's legacy cache.
  obj['tl_src'] = 2;
  obj['tl_dir'] = lampValid ? sample.lightDirection : 0;
  obj['tl_status'] = lampValid ? sample.lightStatus : -1;
  obj['tl_s'] = lampValid ? seconds : -1;
  obj['tl_ttl_ms'] = lampValid ? lampTtl : 0;
}

export function buildCruiseSnapshot(sample: CruiseTelemetry, now: number): string {
  // The receiver handles this as a heartbeat; it must not contain nav_active or road.
  const obj: Record<string, Object> = { 'v': 2, 'status': 'cruise_only', 'clock': nowClock() };
  appendCruise(obj, sample, now);
  return JSON.stringify(obj);
}

export const MAX_FFE1_BYTES: number = 500;

/** 纯算法计算字符串 UTF-8 字节长度（不依赖平台编码器） */
export function utf8ByteLength(text: string): number {
  let bytes: number = 0;
  for (let i: number = 0; i < text.length; i++) {
    const code: number = text.charCodeAt(i);
    if (code < 0x80) {
      bytes += 1;
    } else if (code < 0x800) {
      bytes += 2;
    } else if (code >= 0xD800 && code <= 0xDBFF && i + 1 < text.length) {
      const next: number = text.charCodeAt(i + 1);
      if (next >= 0xDC00 && next <= 0xDFFF) {
        bytes += 4;
        i++;
      } else {
        bytes += 3;
      }
    } else {
      bytes += 3;
    }
  }
  return bytes;
}

function safeIntInRange(value: Object | undefined, min: number, max: number): number | null {
  return typeof value === 'number' && Number.isSafeInteger(value) && value >= min && value <= max ?
    value as number : null;
}

function boundedClock(value: Object | undefined): string {
  if (typeof value !== 'string') return '';
  const chars: string[] = Array.from(value as string);
  return chars.length <= 16 ? (value as string) : chars.slice(0, 16).join('');
}

/**
 * 高德 AMapNaviLink.getRoadClass() 道路等级：
 *   0=高速公路 1=国道 2=省道 3=县道 4=乡公路 5=县乡村内部道路
 *   6=主要大街/城市快速道 7=主要道路 8=次要道路 9=普通道路 10=非导航道路
 */
const HIGH_SPEED_ROAD_NAME_RE: RegExp = /高速|快速|高架|环线|绕城|环城|立交|大桥|隧道|国道|省道|^G\d|^S\d/i;

export function isHighSpeedRoad(roadName: string, roadClass: number): boolean {
  if (roadClass === 0 || roadClass === 1 || roadClass === 2 || roadClass === 6) {
    return true;
  }
  const trimmed: string = roadName.trim();
  return trimmed.length > 0 && HIGH_SPEED_ROAD_NAME_RE.test(trimmed);
}

/** 匝道(6)/匝道与JCT(8)/出口(9)/入口(10)/服务区及复合匝道(5,53,56,58)不延续主路高速限速 */
export function isRampOrExitRoadType(roadType: number): boolean {
  return roadType === 5 || roadType === 6 || roadType === 8 || roadType === 9 ||
    roadType === 10 || roadType === 53 || roadType === 56 || roadType === 58;
}

/**
 * 仅对真正无标牌小路兜底 40 km/h：
 * 高速/快速/国省道/主干道、含高速/快速等关键词的路名、当前车速 >52 km/h、
 * 或刚离开 >=70 km/h 路段且仍以 >=45 km/h 行驶时，一律不误填 40。
 */
export function shouldApplySmallRoadDefaultLimit(
  roadName: string,
  roadClass: number,
  speedTenths: number,
  recentHighLimitKph: number
): boolean {
  if (roadClass === 0 || roadClass === 1 || roadClass === 2 || roadClass === 6 || roadClass === 7) {
    return false;
  }
  if (isHighSpeedRoad(roadName, roadClass)) {
    return false;
  }
  if (Number.isFinite(speedTenths) && speedTenths > 520) {
    return false;
  }
  if (recentHighLimitKph >= 80 && Number.isFinite(speedTenths) && speedTenths >= 500) {
    return false;
  }
  return true;
}

function roundSpeedKmh(speed: number): number {
  if (!Number.isFinite(speed) || speed < 0) return -1;
  return Math.round(speed * 10) / 10;
}

function pruneDefaultNavFields(source: Record<string, Object>, omitTimestamp: boolean): Record<string, Object> {
  const out: Record<string, Object> = {};
  const camZero: boolean = source['cam_n'] === 0 && (source['cam_d'] === -1 || source['cam_d'] === undefined);
  const laneArrObj: Object | undefined = source['lane_arrow'];
  const laneArrLen: number = Array.isArray(laneArrObj) ? (laneArrObj as Object[]).length : 0;
  const lanesEmpty: boolean = (source['lane_n'] === 0 || source['lane_n'] === undefined) && laneArrLen === 0;
  for (const key of Object.keys(source)) {
    const val: Object = source[key];
    if (key === 'arrived' && val === 0) continue;
    if (key === 'arrival_event' && val === 0) continue;
    if (key === 'spd_limit_d' && val === -1) continue;
    if (key === 'spd_limit' && val === -1) continue;
    if (key === 'lights' && val === -1) continue;
    if (key === 'lane_cur' && val === -1) continue;
    if (camZero && (key === 'cam_n' || key === 'cam_d')) continue;
    if (lanesEmpty && (key === 'lane_n' || key === 'lane_arrow' || key === 'lane_opt' || key === 'lane_rec_dir')) {
      continue;
    }
    if (!lanesEmpty && key === 'lane_n' && typeof val === 'number' && val === laneArrLen) {
      continue;
    }
    if (omitTimestamp && key === 'ts') continue;
    if (key === 'spd' && typeof val === 'number' && Number.isFinite(val) && val >= 0) {
      out[key] = roundSpeedKmh(val as number);
      continue;
    }
    out[key] = val;
  }
  return out;
}

/**
 * 保持 FFE1 JSON 在 500 字节预算内（适配 MTU 517 留余量）：
 *   L0:  <=500B 原样返回
 *   L1:  移除 road/next_road/msg（FFE2 位图已有冗余文字）
 *   L1a: 精简与接收端默认值完全一致的冗余字段（保留 nav_active、tbar、全部车道与巡航/红绿灯）
 *   L1b: 非终态导航帧再省去 ts（仍保留 tbar 与全部车道）
 *   L1c: 仅在仍超限时省去 tbar，仍保留完整导航帧
 *   L2:  极端超长时降级为 cruise_only / traffic_only 心跳包，不含 nav_active/road，保护接收端当前导航页
 */
export function enforceFrameBudget(json: string): string {
  if (json.length === 0 || utf8ByteLength(json) <= MAX_FFE1_BYTES) {
    return json;
  }
  try {
    const parsed = JSON.parse(json) as Record<string, Object>;
    if (parsed === null || typeof parsed !== 'object' || Array.isArray(parsed)) {
      return json;
    }
    const compact: Record<string, Object> = {};
    for (const key of Object.keys(parsed)) {
      if (key !== 'road' && key !== 'next_road' && key !== 'msg') {
        compact[key] = parsed[key];
      }
    }
    const compactText: string = JSON.stringify(compact);
    if (utf8ByteLength(compactText) <= MAX_FFE1_BYTES) {
      return compactText;
    }
    const pruned: Record<string, Object> = pruneDefaultNavFields(compact, false);
    const prunedText: string = JSON.stringify(pruned);
    if (utf8ByteLength(prunedText) <= MAX_FFE1_BYTES) {
      return prunedText;
    }
    const isNonTerminalNav: boolean = pruned['nav_active'] === 1 && pruned['arrived'] !== 1 && pruned['nav_end'] !== 1;
    if (isNonTerminalNav && pruned['ts'] !== undefined) {
      const noTs: Record<string, Object> = pruneDefaultNavFields(compact, true);
      const noTsText: string = JSON.stringify(noTs);
      if (utf8ByteLength(noTsText) <= MAX_FFE1_BYTES) {
        return noTsText;
      }
      if (noTs['tbar'] !== undefined) {
        const noTraffic: Record<string, Object> = {};
        for (const key of Object.keys(noTs)) {
          if (key !== 'tbar') {
            noTraffic[key] = noTs[key];
          }
        }
        const noTrafficText: string = JSON.stringify(noTraffic);
        if (utf8ByteLength(noTrafficText) <= MAX_FFE1_BYTES) {
          return noTrafficText;
        }
      }
    } else if (pruned['tbar'] !== undefined) {
      const noTraffic: Record<string, Object> = {};
      for (const key of Object.keys(pruned)) {
        if (key !== 'tbar') {
          noTraffic[key] = pruned[key];
        }
      }
      const noTrafficText: string = JSON.stringify(noTraffic);
      if (utf8ByteLength(noTrafficText) <= MAX_FFE1_BYTES) {
        return noTrafficText;
      }
    }
    const hasCruise: boolean = parsed['cr_spd'] !== undefined || parsed['cr_ttl_ms'] !== undefined ||
      parsed['cr_lim'] !== undefined || parsed['cr_lim_ttl_ms'] !== undefined;
    const bounded: Record<string, Object> = {
      'v': 2,
      'status': hasCruise ? 'cruise_only' : 'traffic_only',
      'clock': boundedClock(parsed['clock'])
    };
    const ts: number | null = safeIntInRange(parsed['ts'], 0, Number.MAX_SAFE_INTEGER);
    if (ts !== null) {
      bounded['ts'] = ts;
    }
    const srcIsPilot: boolean = safeIntInRange(parsed['tl_src'], 2, 2) === 2;
    const dir: number | null = safeIntInRange(parsed['tl_dir'], 1, 4);
    const sec: number | null = safeIntInRange(parsed['tl_s'], 0, 999);
    const st: number | null = safeIntInRange(parsed['tl_status'], 2, 8);
    const ttl: number | null = safeIntInRange(parsed['tl_ttl_ms'], 1, 5000);
    const validStatus: boolean = st === 2 || st === 4 || st === 8;
    const validPilot: boolean = srcIsPilot && dir !== null && sec !== null && validStatus && ttl !== null;
    bounded['tl_src'] = 2;
    bounded['tl_dir'] = validPilot && dir !== null ? dir : 0;
    bounded['tl_status'] = validPilot && st !== null ? st : -1;
    bounded['tl_s'] = validPilot && sec !== null ? sec : -1;
    bounded['tl_ttl_ms'] = validPilot && ttl !== null ? ttl : 0;

    if (hasCruise) {
      const spd: number | null = safeIntInRange(parsed['cr_spd'], 0, 2000);
      const spdTtl: number | null = safeIntInRange(parsed['cr_ttl_ms'], 1, 3000);
      bounded['cr_spd'] = spd !== null && spdTtl !== null ? spd : -1;
      bounded['cr_ttl_ms'] = spd !== null && spdTtl !== null ? spdTtl : 0;
      const lim: number | null = safeIntInRange(parsed['cr_lim'], 1, 200);
      const limTtl: number | null = safeIntInRange(parsed['cr_lim_ttl_ms'], 1, 5000);
      bounded['cr_lim'] = lim !== null && limTtl !== null ? lim : -1;
      bounded['cr_lim_ttl_ms'] = lim !== null && limTtl !== null ? limTtl : 0;
      const cam: number | null = safeIntInRange(parsed['cr_cam'], 1, 500);
      const camTtl: number | null = safeIntInRange(parsed['cr_cam_ttl'], 1, 5000);
      if (cam !== null && camTtl !== null) {
        bounded['cr_cam'] = cam;
        bounded['cr_cam_ttl'] = camTtl;
      } else if (parsed['cr_cam'] !== undefined) {
        bounded['cr_cam'] = 0;
      }
    }
    return JSON.stringify(bounded);
  } catch (_) {
    return json;
  }
}

/** 生成 FFE1 上的 JSON 字符串（键名与 Android 版一致） */
export function buildSnapshot(m: NaviModel, cruise?: CruiseTelemetry, now: number = monotonicMs()): string {
  const obj: Record<string, Object> = {
    'v': 2,
    'ts': Date.now(),
    'clock': nowClock(),
    'nav_active': m.navActive ? 1 : 0,
    'arrived': m.arrived ? 1 : 0,
    'arrival_event': m.arrivalEventMs,
    'amap_connected': m.amapConnected ? 1 : 0,
    'road': limitChars(m.road, 11),
    'next_road': limitChars(m.nextRoad, 11),
    'dist_m': m.remainMeters,
    'time_s': m.remainSeconds,
    'eta': m.eta.length > 0 ? m.eta : '-',
    'spd': roundSpeedKmh(m.speed),
    'next_m': m.nextMeters,
    'act': m.act,
    'lights': m.lights,
    'tl_s': m.tlSeconds,
    'tl_status': m.tlStatus,
    'spd_limit': m.speedLimit,
    'spd_limit_d': m.speedLimitDist,
    'cam_n': m.camCount,
    'cam_d': m.camDist,
    'lane_n': m.laneArrows.length,
    'lane_arrow': m.laneArrows,
    'lane_opt': m.laneOpt,
    'lane_rec_dir': m.laneRecDir,
    'lane_cur': m.laneCur,
    'msg': m.msg
  };
  if (Number.isFinite(m.totalMeters) && m.totalMeters > 0) {
    obj['total_m'] = Math.round(m.totalMeters);
  }
  if (m.trafficBar.length > 0 && m.trafficBar.length <= 24 &&
    /^[0-4]+$/.test(m.trafficBar) && /[1-4]/.test(m.trafficBar)) {
    obj['tbar'] = m.trafficBar;
  }
  if (m.navigationEnded) obj['nav_end'] = 1;
  if (cruise !== undefined) {
    appendCruise(obj, cruise, now);
  }
  return JSON.stringify(obj);
}
