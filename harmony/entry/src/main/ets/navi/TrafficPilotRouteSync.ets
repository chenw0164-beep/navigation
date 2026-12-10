import { fileIo } from '@kit.CoreFileKit';
import { hilog } from '@kit.PerformanceAnalysisKit';

const MAX_SYNC_POINTS: number = 600;
const NEAR_HORIZON_METERS: number = 8000;
const NEAR_MIN_STEP_METERS: number = 8;
const FAR_MIN_STEP_METERS: number = 80;
const MAX_ROUTE_SYNC_BYTES: number = 60000;

export interface RouteSyncCoord {
  latitude: number;
  longitude: number;
}

function approxMeters(lat1: number, lon1: number, lat2: number, lon2: number): number {
  const cosLat: number = Math.cos(((lat1 + lat2) * 0.5) * Math.PI / 180);
  const dx: number = (lon2 - lon1) * 111320 * cosLat;
  const dy: number = (lat2 - lat1) * 111320;
  return Math.sqrt(dx * dx + dy * dy);
}

/** Downsample GCJ-02 route polyline into [2..600] e7 integer pairs, keeping high fidelity over the next 8 km. */
export function downsampleRouteForSync(points: RouteSyncCoord[], maxPoints: number = MAX_SYNC_POINTS): number[] {
  if (points.length < 2) return [];
  const cap: number = Math.max(2, Math.min(maxPoints, 2000));
  const valid: RouteSyncCoord[] = [];
  for (let i = 0; i < points.length; i++) {
    const p: RouteSyncCoord = points[i];
    if (!Number.isFinite(p.latitude) || !Number.isFinite(p.longitude) ||
      Math.abs(p.latitude) > 90 || Math.abs(p.longitude) > 180 ||
      (p.latitude === 0 && p.longitude === 0)) {
      continue;
    }
    valid.push(p);
  }
  if (valid.length < 2) return [];

  const picked: RouteSyncCoord[] = [valid[0]];
  let cumDist: number = 0;
  let lastKept: RouteSyncCoord = valid[0];
  let prev: RouteSyncCoord = valid[0];
  for (let i = 1; i < valid.length - 1; i++) {
    const cur: RouteSyncCoord = valid[i];
    cumDist += approxMeters(prev.latitude, prev.longitude, cur.latitude, cur.longitude);
    prev = cur;
    const minStep: number = cumDist <= NEAR_HORIZON_METERS ? NEAR_MIN_STEP_METERS : FAR_MIN_STEP_METERS;
    if (approxMeters(lastKept.latitude, lastKept.longitude, cur.latitude, cur.longitude) >= minStep) {
      picked.push(cur);
      lastKept = cur;
      if (picked.length >= cap - 1) break;
    }
  }
  const end: RouteSyncCoord = valid[valid.length - 1];
  if (picked.length === 1 || approxMeters(lastKept.latitude, lastKept.longitude, end.latitude, end.longitude) >= 1) {
    picked.push(end);
  } else if (picked.length >= 2) {
    picked[picked.length - 1] = end;
  }
  if (picked.length < 2) return [];

  const flat: number[] = [];
  for (let i = 0; i < picked.length; i++) {
    flat.push(Math.round(picked[i].longitude * 1e7));
    flat.push(Math.round(picked[i].latitude * 1e7));
  }
  return flat;
}

export function encodeRouteSyncPayload(points: RouteSyncCoord[], rev: number, active: boolean,
  updatedWallMs: number): [string, number] {
  const safeRev: number = Math.max(0, Math.floor(rev));
  const safeWall: number = Number.isFinite(updatedWallMs) && updatedWallMs > 0 ? Math.floor(updatedWallMs) : 0;
  if (!active || points.length < 2) {
    return ['{"route_v":1,"rev":' + safeRev + ',"active":0,"updated_wall_ms":' + safeWall + ',"coord":0,"pts":[]}', 0];
  }
  let maxPts: number = MAX_SYNC_POINTS;
  while (maxPts >= 2) {
    const flat: number[] = downsampleRouteForSync(points, maxPts);
    if (flat.length < 4) break;
    const json: string = '{"route_v":1,"rev":' + safeRev + ',"active":1,"updated_wall_ms":' + safeWall +
      ',"coord":0,"pts":[' + flat.join(',') + ']}';
    if (json.length <= MAX_ROUTE_SYNC_BYTES) {
      return [json, flat.length >> 1];
    }
    maxPts = Math.floor(maxPts / 2);
  }
  return ['{"route_v":1,"rev":' + safeRev + ',"active":0,"updated_wall_ms":' + safeWall + ',"coord":0,"pts":[]}', 0];
}

interface PendingRouteWrite {
  json: string;
  rev: number;
  active: boolean;
  pts: number;
  reason: string;
}

/**
 * Serialized async writer for Download/Navigation/Navigation-route.json.
 * Coalesces rapid reroute updates without blocking SdkRelay or GNSS callbacks.
 */
export class TrafficPilotRouteSync {
  private uri: string = '';
  private rev: number = 0;
  private active: boolean = false;
  private lastPointCount: number = 0;
  private lastSig: string = '';
  private writing: boolean = false;
  private queued: PendingRouteWrite | null = null;
  private reactivate: (() => Promise<boolean>) | undefined = undefined;
  private listener: ((text: string, bound: boolean) => void) | null = null;
  private lastPoints: RouteSyncCoord[] = [];
  private lastActive: boolean = false;

  bind(uri: string, listener: (text: string, bound: boolean) => void,
    reactivate?: () => Promise<boolean>): boolean {
    if (!uri.startsWith('file://docs/storage/Users/currentUser/')) {
      listener('请选择 Navigation-route.json 路线同步文件', false);
      return false;
    }
    this.uri = uri;
    this.listener = listener;
    this.reactivate = reactivate;
    this.lastSig = '';
    this.listener('路线同步已绑定，等待导航路线', true);
    if (this.lastActive && this.lastPoints.length >= 2) {
      this.syncRoute(this.lastPoints, true, 'bind_active');
    } else {
      this.syncRoute([], false, 'bind_idle');
    }
    return true;
  }

  unbind(): void {
    this.uri = '';
    this.queued = null;
    this.reactivate = undefined;
    this.lastSig = '';
    this.lastPointCount = 0;
    const cb = this.listener;
    this.listener = null;
    cb?.('未绑定路线同步文件（仅方向匹配）', false);
  }

  isBound(): boolean {
    return this.uri.length > 0;
  }

  getRev(): number {
    return this.rev;
  }

  getLastPointCount(): number {
    return this.lastPointCount;
  }

  syncRoute(points: RouteSyncCoord[], active: boolean, reason: string = 'route'): void {
    const coords: RouteSyncCoord[] = [];
    for (let i = 0; i < points.length; i++) {
      coords.push({ latitude: points[i].latitude, longitude: points[i].longitude });
    }
    this.lastPoints = coords;
    this.lastActive = active && coords.length >= 2;
    if (this.uri.length === 0) return;

    const first: RouteSyncCoord | undefined = coords[0];
    const mid: RouteSyncCoord | undefined = coords.length > 0 ? coords[coords.length >> 1] : undefined;
    const last: RouteSyncCoord | undefined = coords.length > 0 ? coords[coords.length - 1] : undefined;
    const sig: string = (this.lastActive ? '1:' : '0:') + coords.length + ':' +
      (first ? first.latitude.toFixed(4) + ',' + first.longitude.toFixed(4) : '') + '|' +
      (mid ? mid.latitude.toFixed(4) + ',' + mid.longitude.toFixed(4) : '') + '|' +
      (last ? last.latitude.toFixed(4) + ',' + last.longitude.toFixed(4) : '');
    const forceReasons: boolean = reason === 'reroute_start' || reason === 'reroute_ok' ||
      reason === 'hard_replan' || reason === 'reroute_recover' || reason === 'stop' ||
      reason === 'bind_active' || reason === 'bind_idle';
    if (!forceReasons && sig === this.lastSig) return;
    this.lastSig = sig;
    const nowWallMs: number = Date.now();
    // Seed strictly above any previous app session so LocalBridge never skips rev after Navigation restarts.
    this.rev = Math.max(this.rev + 1, nowWallMs > 0 ? nowWallMs : this.rev + 1);
    this.active = this.lastActive;
    const encoded: [string, number] = encodeRouteSyncPayload(coords, this.rev, this.lastActive, nowWallMs);
    this.lastPointCount = encoded[1];
    this.queued = {
      json: encoded[0],
      rev: this.rev,
      active: this.lastActive,
      pts: encoded[1],
      reason: reason
    };
    if (!this.writing) {
      this.drain();
    }
  }

  private async drain(): Promise<void> {
    if (this.writing) return;
    this.writing = true;
    try {
      while (this.queued !== null && this.uri.length > 0) {
        const job: PendingRouteWrite = this.queued;
        this.queued = null;
        const ok: boolean = await this.writeWithRetry(this.uri, job.json);
        try {
          hilog.info(0x0001, 'PilotRouteSync',
            'event=write rev=%{public}d active=%{public}d pts=%{public}d reason=%{public}s ok=%{public}d',
            job.rev, job.active ? 1 : 0, job.pts, job.reason, ok ? 1 : 0);
        } catch (_) { /* Host test VM without hilog. */ }
        if (this.uri.length > 0 && this.listener !== null) {
          if (ok) {
            this.listener(job.active && job.pts >= 2
              ? ('已同步高德路线 · ' + job.pts + ' 点 (rev ' + job.rev + ')')
              : ('已绑定路线文件（待导航 · rev ' + job.rev + '）'), true);
          } else {
            this.listener('路线文件写入受限，请重新选择 Navigation-route.json', true);
          }
        }
      }
    } finally {
      this.writing = false;
      if (this.queued !== null && this.uri.length > 0) {
        this.drain();
      }
    }
  }

  private async writeWithRetry(uri: string, content: string): Promise<boolean> {
    if (this.writeOnce(uri, content)) return true;
    if (this.reactivate !== undefined) {
      const resumed: boolean = await this.reactivate();
      if (resumed && this.writeOnce(uri, content)) return true;
    }
    return false;
  }

  private writeOnce(uri: string, content: string): boolean {
    let file: fileIo.File | null = null;
    try {
      file = fileIo.openSync(uri, fileIo.OpenMode.READ_WRITE | fileIo.OpenMode.TRUNC);
      fileIo.writeSync(file.fd, content);
      return true;
    } catch (_) {
      return false;
    } finally {
      if (file !== null) {
        try { fileIo.closeSync(file); } catch (_) { /* ignore close error */ }
      }
    }
  }
}
