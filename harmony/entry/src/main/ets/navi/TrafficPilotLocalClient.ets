import { http } from '@kit.NetworkKit';
import { CruiseTelemetry } from '../model/NaviState';
import { monotonicMs } from './NativeCruiseLocation';

const ENDPOINT: string = 'http://127.0.0.1:18765/v1/traffic-pilot';
const AGE_HEADER: string = 'x-traffic-pilot-age-ms';
const MAX_PAYLOAD_BYTES: number = 4096;
const MAX_SOURCE_AGE_MS: number = 5000;
const MAX_LIVE_CONTINUATION_MS: number = 180000;
const MAX_ROUND_TRIP_MS: number = 2000;
const MAX_PHASE_MS: number = 900000;
const MAX_EPOCH_MS: number = 253402300799999;
const SUCCESS_INTERVAL_MS: number = 900;
const FAILURE_INTERVAL_MS: number = 1500;
const RECENT_GENERATIONS: number = 128;
const WRITER_REASONS: string[] = ['FRESH', 'SAME_SOURCE_EXPIRED', 'SOURCE_EXPIRED', 'SDK_ERROR',
  'NO_USABLE_CROSS', 'BAD_SOURCE', 'SOURCE_REGRESSED', 'CLOCK_INVALID', 'BASELINE', 'STOP', 'PERSIST_ERROR'];

export interface UpcomingRouteLight {
  distAlongRouteM: number;
  lat: number;
  lon: number;
  approachAngle: number; // 0..359 deg compass bearing entering this light (-1 if unknown)
  turnDirection: number; // 1=left, 2=straight, 3=right, 4=u-turn
  isStepEnd: boolean;
}

export interface PilotDirectionHint {
  navigating: boolean;
  laneDirection: number;     // 0=none/ambiguous, 1=left, 2=straight, 3=right, 4=u-turn
  maneuverDirection: number; // 0=none, 1=left, 2=straight, 3=right, 4=u-turn
  nextMeters: number;        // remaining distance to next maneuver (-1 if unknown)
  upcomingLights?: UpcomingRouteLight[];
}

export interface PilotRouteSyncAck {
  rev: number;
  pts: number;
  ok: boolean;
}

function pilotGeoDistMeters(lat1: number, lon1: number, lat2: number, lon2: number): number {
  const cosLat: number = Math.cos(((lat1 + lat2) * 0.5) * Math.PI / 180);
  const dx: number = (lon2 - lon1) * 111320 * cosLat;
  const dy: number = (lat2 - lat1) * 111320;
  return Math.round(Math.sqrt(dx * dx + dy * dy));
}

function pilotAngleDiffDeg(a: number, b: number): number {
  const diff: number = Math.abs(((a % 360) + 360) % 360 - ((b % 360) + 360) % 360);
  return diff > 180 ? 360 - diff : diff;
}

/** Resolve target traffic-light direction (1=left, 2=straight, 3=right, 4=u-turn) for auto mode. */
export function resolveAutoPilotDirection(hint: PilotDirectionHint | undefined, crossDistM: number): number {
  if (hint === undefined || !hint.navigating) {
    return 2;
  }
  const laneDir: number = hint.laneDirection;
  const manDir: number = hint.maneuverDirection;
  const nextM: number = hint.nextMeters;
  if (laneDir >= 1 && laneDir <= 4) {
    // Do not apply an early turn-lane cue to a closer intermediate straight intersection (>180m before the turn).
    if (laneDir !== 2 && nextM >= 0) {
      if (crossDistM >= 0 && nextM > crossDistM + 180) {
        return 2;
      }
      if (crossDistM < 0 && nextM > 350) {
        return 2;
      }
    }
    return laneDir;
  }
  if (manDir >= 1 && manDir <= 4) {
    if (manDir === 2) {
      return 2;
    }
    if (crossDistM >= 0 && nextM >= 0) {
      return nextM <= crossDistM + 120 ? manDir : 2;
    }
    if (nextM >= 0) {
      return nextM <= 300 ? manDir : 2;
    }
    return manDir;
  }
  return 2;
}

class PilotPhase {
  direction: number = 0;
  currentCode: number = 0;
  nextCode: number = 0;
  currentEndWallMs: number = 0;
  nextEndWallMs: number = 0;
}

class PilotCrossing {
  hasCoords: boolean = false;
  lat: number = 0;
  lon: number = 0;
  crossDistM: number = -1;
  inAngle: number = -1;
  lightType: number = 0;
  userPref: number = 0;
  limitKph: number = -1;
  phases: PilotPhase[] = [];
}

class PilotPacket {
  sentElapsedMs: number = -1;
  sentWallMs: number = -1;
  status: number = -1;
  generation: number = 0;
  hasCrossing: boolean = false;
  deadlineWallMs: number = 0;
  ageAtPublishMs: number = 0;
  publishedWallMs: number = 0;
  writerReason: string = 'UNKNOWN';
  crossDistM: number = -1;
  limitKph: number = -1;
  phases: PilotPhase[] = [];
  crossings: PilotCrossing[] = [];
  routeSyncAck: PilotRouteSyncAck | null = null;
}

class MonotonicPhase {
  direction: number = 0;
  currentCode: number = 0;
  nextCode: number = 0;
  currentEndMs: number = -1;
  nextEndMs: number = -1;
}

class MonotonicCrossing {
  hasCoords: boolean = false;
  lat: number = 0;
  lon: number = 0;
  crossDistM: number = -1;
  inAngle: number = -1;
  lightType: number = 0;
  userPref: number = 0;
  limitKph: number = -1;
  phases: MonotonicPhase[] = [];
}

interface MatchedRouteCrossing {
  crossing: MonotonicCrossing;
  crossIdx: number;
  light: UpcomingRouteLight;
  mode: string;
  errorMetric: number;
}

function inIntegerRange(input: Object, low: number, high: number): boolean {
  return typeof input === 'number' && Number.isSafeInteger(input) && input >= low && input <= high;
}

function record(value: Object): Record<string, Object> | null {
  return value !== null && typeof value === 'object' && !Array.isArray(value) ?
    value as Record<string, Object> : null;
}

function decodeCrossingObject(cross: Record<string, Object>, shared: boolean, sharedVersion: number,
  isNext: boolean): PilotCrossing | null {
  if (!inIntegerRange(cross['dist_m'], 0, 10000) ||
    !inIntegerRange(cross['in_angle'], -1, 360) || !Array.isArray(cross['phases'])) {
    return null;
  }
  const out = new PilotCrossing();
  if (shared && sharedVersion === 1) {
    if (cross['lon_e7'] !== undefined || cross['lat_e7'] !== undefined) {
      return null; // Shared v1 deliberately contains no coordinates.
    }
  } else if (shared && sharedVersion === 2) {
    const lonRaw = cross['lon_e7'];
    const latRaw = cross['lat_e7'];
    if (lonRaw !== undefined || latRaw !== undefined) {
      if (!inIntegerRange(lonRaw, -1800000000, 1800000000) ||
        !inIntegerRange(latRaw, -900000000, 900000000)) {
        return null;
      }
      const lonE7 = lonRaw as number;
      const latE7 = latRaw as number;
      if (lonE7 !== 0 || latE7 !== 0) {
        out.hasCoords = true;
        out.lon = lonE7 / 1e7;
        out.lat = latE7 / 1e7;
      }
    }
    const ltRaw = cross['light_type'];
    if (ltRaw !== undefined) {
      if (!inIntegerRange(ltRaw, 0, 100)) return null;
      out.lightType = ltRaw as number;
    }
    const prefRaw = cross['user_pref'];
    if (prefRaw !== undefined) {
      if (!inIntegerRange(prefRaw, 0, 10)) return null;
      out.userPref = prefRaw as number;
    }
  } else {
    if (!inIntegerRange(cross['lon_e7'], -1800000000, 1800000000) ||
      !inIntegerRange(cross['lat_e7'], -900000000, 900000000) ||
      (cross['lon_e7'] === 0 && cross['lat_e7'] === 0)) {
      return null;
    }
    out.hasCoords = true;
    out.lon = (cross['lon_e7'] as number) / 1e7;
    out.lat = (cross['lat_e7'] as number) / 1e7;
  }
  out.crossDistM = cross['dist_m'] as number;
  out.inAngle = cross['in_angle'] as number;
  const speed = cross['spd_limit_kph'];
  if (speed !== undefined && !inIntegerRange(speed, -2147483648, 2147483647)) {
    return null;
  }
  out.limitKph = inIntegerRange(speed, 1, 200) ? speed as number : -1;
  const rawPhases = cross['phases'] as Object[];
  if (rawPhases.length > 4 || (isNext ? rawPhases.length === 0 : (rawPhases.length === 0 && out.limitKph < 0))) {
    return null;
  }
  const directions: Set<number> = new Set<number>();
  for (const value of rawPhases) {
    const row = record(value);
    if (row === null || !inIntegerRange(row['dir'], 1, 4) || !inIntegerRange(row['cur'], 0, 4) ||
      !inIntegerRange(row['next'], 0, 4) || !inIntegerRange(row['cur_end_ms'], 0, MAX_EPOCH_MS) ||
      !inIntegerRange(row['next_end_ms'], 0, MAX_EPOCH_MS)) {
      return null;
    }
    const phase = new PilotPhase();
    phase.direction = row['dir'] as number;
    if (directions.has(phase.direction)) {
      return null;
    }
    directions.add(phase.direction);
    phase.currentCode = row['cur'] as number;
    phase.nextCode = row['next'] as number;
    phase.currentEndWallMs = row['cur_end_ms'] as number;
    phase.nextEndWallMs = row['next_end_ms'] as number;
    out.phases.push(phase);
  }
  return out;
}

function decode(payload: string, shared: boolean = false): PilotPacket | null {
  if (payload.length === 0 || payload.length > MAX_PAYLOAD_BYTES) {
    return null;
  }
  try {
    const root = record(JSON.parse(payload) as Object);
    const sharedVersion: number = root !== null && (root['shared_v'] === 1 || root['shared_v'] === 2) ?
      root['shared_v'] as number : 0;
    if (root === null || root['v'] !== 1 ||
      !inIntegerRange(root['source_last_req_ms'], 0, Number.MAX_SAFE_INTEGER) ||
      root['cross'] === undefined || (shared && sharedVersion === 0) ||
      (!shared && root['shared_v'] !== undefined)) {
      return null;
    }

    const marker: boolean = shared && root['cross'] === null;
    const cold: boolean = marker && root['source_last_req_ms'] === 0;
    if (cold) {
      // Before the first source sample, the Android writer has no clock anchor.
      if (root['sent_elapsed_ms'] !== -1 || root['sent_wall_ms'] !== 0) {
        return null;
      }
    } else if (!inIntegerRange(root['sent_elapsed_ms'], 0, Number.MAX_SAFE_INTEGER) ||
      !inIntegerRange(root['sent_wall_ms'], 1, MAX_EPOCH_MS)) {
      return null;
    }
    if (marker) {
      // SDK errors, including -1, are Android int values. Only the no-data
      // marker may carry the negative age sentinel and an empty deadline.
      if (!inIntegerRange(root['sdk_status'], -2147483648, 2147483647) || root['sdk_status'] === 0 ||
        root['source_age_at_publish_ms'] !== -1 || root['source_deadline_wall_ms'] !== 0) {
        return null;
      }
    } else if (!inIntegerRange(root['sdk_status'], 0, 100)) {
      return null;
    }
    const packet = new PilotPacket();
    packet.sentElapsedMs = root['sent_elapsed_ms'] as number;
    packet.sentWallMs = root['sent_wall_ms'] as number;
    packet.status = root['sdk_status'] as number;
    packet.generation = root['source_last_req_ms'] as number;
    if (shared) {
      if (!inIntegerRange(root['source_deadline_wall_ms'], 0, MAX_EPOCH_MS) ||
        (!marker && !inIntegerRange(root['source_age_at_publish_ms'], 0, Number.MAX_SAFE_INTEGER)) ||
        !inIntegerRange(root['published_wall_ms'], 1, MAX_EPOCH_MS)) {
        return null;
      }
      packet.deadlineWallMs = root['source_deadline_wall_ms'] as number;
      packet.ageAtPublishMs = root['source_age_at_publish_ms'] as number;
      packet.publishedWallMs = root['published_wall_ms'] as number;
      const reason = root['writer_reason'];
      if (typeof reason === 'string' && WRITER_REASONS.includes(reason as string)) {
        packet.writerReason = reason as string;
      }
      if (sharedVersion === 2 && root['route_sync'] !== undefined && root['route_sync'] !== null) {
        const rs = record(root['route_sync']);
        if (rs !== null && inIntegerRange(rs['rev'], 0, Number.MAX_SAFE_INTEGER) &&
          inIntegerRange(rs['pts'], 0, 2000) && (rs['ok'] === 0 || rs['ok'] === 1)) {
          packet.routeSyncAck = {
            rev: rs['rev'] as number,
            pts: rs['pts'] as number,
            ok: rs['ok'] === 1
          };
        }
      }
    }
    if (root['cross'] === null) {
      return packet;
    }

    const cross = record(root['cross']);
    if (cross === null) {
      return null;
    }
    const primary: PilotCrossing | null = decodeCrossingObject(cross, shared, sharedVersion, false);
    if (primary === null) {
      return null;
    }
    packet.crossDistM = primary.crossDistM;
    packet.limitKph = primary.limitKph;
    packet.phases = primary.phases;
    packet.crossings.push(primary);
    if (shared && sharedVersion === 2 && cross['nxt'] !== undefined) {
      if (!Array.isArray(cross['nxt'])) {
        return null;
      }
      const rawNext = cross['nxt'] as Object[];
      if (rawNext.length > 3) {
        return null;
      }
      for (const item of rawNext) {
        const row = record(item);
        if (row === null) return null;
        const parsedNext: PilotCrossing | null = decodeCrossingObject(row, true, 2, true);
        if (parsedNext === null) return null;
        packet.crossings.push(parsedNext);
      }
    }
    packet.hasCrossing = true;
    return packet;
  } catch (_) {
    return null;
  }
}

function ageHeader(value: Object): number {
  try {
    const raw: Object = typeof value === 'string' ? JSON.parse(value) as Object : value;
    const fields = record(raw);
    if (fields === null) {
      return -1;
    }
    let age: number = -1;
    for (const name of Object.keys(fields)) {
      if (name.toLowerCase() !== AGE_HEADER) {
        continue;
      }
      const field = fields[name];
      if (age !== -1 || typeof field !== 'string' || !/^[0-9]{1,4}$/.test(field)) {
        return -1;
      }
      age = Number(field);
    }
    return age >= 0 && age <= MAX_SOURCE_AGE_MS ? age : -1;
  } catch (_) {
    return -1;
  }
}

function wireStatus(sdkCode: number): number {
  if (sdkCode === 1) {
    return 2;
  }
  if (sdkCode === 2) {
    return 4;
  }
  return sdkCode === 3 || sdkCode === 4 ? 8 : -1;
}

export enum SharedPilotResult { INVALID, WAITING, EXPIRED, VALID, OUT_OF_ORDER, REGRESSION_IGNORED }

/** Typed, bounded view of the Android bridge result on HarmonyOS's own clock. */
export class TrafficPilotLocalPolicy {
  private seenGenerations: number[] = [];
  private lastSentElapsedMs: number = -1;
  private latestSharedPublicationMs: number = 0;
  private highestGeneration: number = 0;
  private lastSentWallMs: number = 0;
  private activeGeneration: number = 0;
  private activeSentWallMs: number = 0;
  private sourceUntilMs: number = 0;
  private continuationUntilMs: number = 0;
  private crossDistM: number = -1;
  private limitKph: number = -1;
  private phases: MonotonicPhase[] = [];
  private crossings: MonotonicCrossing[] = [];
  private routeSyncAck: PilotRouteSyncAck | null = null;
  private lastMatchMode: string = 'none';
  private lastMatchedCrossDistM: number = -1;
  private lastMatchedInAngle: number = -1;
  private lastMatchedRouteDistM: number = -1;
  private lastMatchedCrossIdx: number = -1;

  accept(payload: string, reportedAgeMs: number, receivedAtMs: number, roundTripMs: number): boolean {
    const packet = decode(payload);
    return packet !== null && this.acceptPacket(packet, reportedAgeMs, receivedAtMs, roundTripMs);
  }

  acceptSharedFile(payload: string, wallNowMs: number, receivedAtMs: number,
    onPublication?: (publishedWallMs: number, sourceChanged: boolean, writerReason: string) => void): SharedPilotResult {
    const packet = decode(payload, true);
    if (packet === null || !Number.isSafeInteger(wallNowMs) || wallNowMs < 1 ||
      !Number.isSafeInteger(receivedAtMs) || receivedAtMs < 0) {
      return SharedPilotResult.INVALID;
    }
    const previousDeadline = this.sourceUntilMs;
    const previousAnchor = this.lastSentElapsedMs;
    const result = this.acceptSharedPacket(packet, wallNowMs, receivedAtMs);
    if (result !== SharedPilotResult.INVALID && result !== SharedPilotResult.OUT_OF_ORDER) {
      this.latestSharedPublicationMs = packet.publishedWallMs;
      if (onPublication !== undefined) {
        const changed = previousDeadline !== this.sourceUntilMs ||
          (result === SharedPilotResult.VALID && previousAnchor !== this.lastSentElapsedMs);
        onPublication(packet.publishedWallMs, changed, packet.writerReason);
      }
    }
    return result;
  }

  private acceptSharedPacket(packet: PilotPacket, wallNowMs: number, receivedAtMs: number): SharedPilotResult {
    const sincePublish: number = wallNowMs - packet.publishedWallMs;
    if (sincePublish < 0 || packet.publishedWallMs < packet.sentWallMs) {
      return SharedPilotResult.INVALID;
    }
    // A document provider can return an earlier revision. In particular an old
    // stop marker or expired generation must not revoke a more recent sample.
    // Cold markers have no elapsed anchor; their publication time still orders them.
    if (packet.publishedWallMs < this.latestSharedPublicationMs &&
      (packet.sentElapsedMs <= this.lastSentElapsedMs || this.hasFreshSource(receivedAtMs))) {
      return SharedPilotResult.OUT_OF_ORDER;
    }
    let clockReset: boolean = false;
    if (packet.generation > 0 && packet.sentElapsedMs < this.lastSentElapsedMs) {
      // After a device reboot or Android/Anco container restart, elapsedRealtime resets
      // below the previous boot's anchor. Recover cleanly when publication wall time
      // advances and either a brand-new unseen crossing arrives or an idle clear/baseline
      // marker re-anchors the writer clock without revoking an active lamp.
      const newBootCrossing: boolean = packet.hasCrossing &&
        packet.publishedWallMs > this.latestSharedPublicationMs &&
        packet.generation > this.highestGeneration &&
        !this.seenGenerations.includes(packet.generation) &&
        packet.sentWallMs >= this.lastSentWallMs;
      const idleBootMarker: boolean = !packet.hasCrossing && !this.hasFreshSource(receivedAtMs) &&
        packet.publishedWallMs > this.latestSharedPublicationMs &&
        packet.generation >= this.highestGeneration &&
        (packet.writerReason === 'BASELINE' || packet.writerReason === 'STOP' ||
          packet.writerReason === 'NO_USABLE_CROSS' || packet.writerReason === 'SDK_ERROR');
      if (!newBootCrossing && !idleBootMarker) {
        return SharedPilotResult.OUT_OF_ORDER;
      }
      clockReset = true;
    }
    const sameObservation: boolean = packet.generation > 0 && packet.generation === this.activeGeneration &&
      packet.sentElapsedMs === this.lastSentElapsedMs && packet.sentWallMs === this.activeSentWallMs;
    if (packet.routeSyncAck !== null) {
      this.routeSyncAck = packet.routeSyncAck;
    }
    if (!packet.hasCrossing) {
      // Writer v7.1 emits SAME_SOURCE_EXPIRED (status=1) and SOURCE_REGRESSED (status=2)
      // only when nativeGetLightInfo() just returned sdkStatus==0 with a usable crossing
      // on the same cached request. Continue that already-proven crossing only while file
      // publications remain fresh (<5s), within the 25s cap, and without altering phase deadlines.
      const regression: boolean = packet.writerReason === 'SOURCE_REGRESSED' && packet.status === 2 && packet.generation > 0;
      const sameExpired: boolean = packet.writerReason === 'SAME_SOURCE_EXPIRED' && packet.status === 1 && packet.generation > 0;
      if (sameObservation && regression &&
        this.continueActiveObservation(packet.publishedWallMs, receivedAtMs, sincePublish)) {
        return SharedPilotResult.REGRESSION_IGNORED;
      }
      if (sameObservation && sameExpired &&
        this.continueActiveObservation(packet.publishedWallMs, receivedAtMs, sincePublish)) {
        return SharedPilotResult.VALID;
      }
      const pastWallDeadline: boolean = wallNowMs - packet.sentWallMs >= MAX_SOURCE_AGE_MS;
      const expired = packet.generation > 0 && (packet.writerReason === 'SAME_SOURCE_EXPIRED' ||
        packet.writerReason === 'SOURCE_EXPIRED' || (regression && (pastWallDeadline || sameObservation)));
      this.expire();
      // Do not blacklist an unseen generation on a transient SOURCE_REGRESSED marker (cross=null):
      // if a subsequent FRESH record for that generation arrives within 5s, accept it cleanly.
      if (!regression || sameObservation || pastWallDeadline) {
        this.remember(packet.generation);
        this.highestGeneration = Math.max(this.highestGeneration, packet.generation);
        this.lastSentWallMs = Math.max(this.lastSentWallMs, packet.sentWallMs);
        this.lastSentElapsedMs = clockReset ? packet.sentElapsedMs :
          Math.max(this.lastSentElapsedMs, packet.sentElapsedMs);
      }
      return expired ? SharedPilotResult.EXPIRED : SharedPilotResult.WAITING;
    }
    if (packet.status !== 0 || packet.generation <= 0 ||
      packet.deadlineWallMs !== packet.sentWallMs + MAX_SOURCE_AGE_MS || !this.phasesValid(packet)) {
      return SharedPilotResult.INVALID;
    }
    const age: number = Math.max(wallNowMs - packet.sentWallMs, packet.ageAtPublishMs + sincePublish);
    if (age >= MAX_SOURCE_AGE_MS || wallNowMs >= packet.deadlineWallMs) {
      if (sameObservation && packet.writerReason === 'FRESH' &&
        this.continueActiveObservation(packet.publishedWallMs, receivedAtMs, sincePublish)) {
        return SharedPilotResult.VALID;
      }
      this.expire();
      this.remember(packet.generation);
      this.highestGeneration = Math.max(this.highestGeneration, packet.generation);
      this.lastSentWallMs = Math.max(this.lastSentWallMs, packet.sentWallMs);
      this.lastSentElapsedMs = clockReset ? packet.sentElapsedMs :
        Math.max(this.lastSentElapsedMs, packet.sentElapsedMs);
      return SharedPilotResult.EXPIRED;
    }
    const savedElapsed: number = this.lastSentElapsedMs;
    if (clockReset) {
      this.lastSentElapsedMs = -1;
    }
    if (!this.acceptPacket(packet, age, receivedAtMs, 0)) {
      this.lastSentElapsedMs = savedElapsed;
      return SharedPilotResult.INVALID;
    }
    if (sameObservation && packet.writerReason === 'FRESH') {
      this.continueActiveObservation(packet.publishedWallMs, receivedAtMs, sincePublish);
    }
    return this.hasFreshSource(receivedAtMs) ? SharedPilotResult.VALID : SharedPilotResult.EXPIRED;
  }

  private acceptPacket(packet: PilotPacket, reportedAgeMs: number, receivedAtMs: number,
    roundTripMs: number): boolean {
    if (!Number.isSafeInteger(receivedAtMs) || receivedAtMs < 0 ||
      !Number.isSafeInteger(reportedAgeMs) || reportedAgeMs < 0 ||
      !Number.isSafeInteger(roundTripMs) || roundTripMs < 0 || roundTripMs > MAX_ROUND_TRIP_MS ||
      packet.sentElapsedMs < this.lastSentElapsedMs) {
      return false;
    }
    const ageMs: number = reportedAgeMs + roundTripMs;
    if (ageMs >= MAX_SOURCE_AGE_MS || ageMs > receivedAtMs) {
      this.expire();
      return true;
    }
    if (packet.status !== 0 || !packet.hasCrossing || packet.generation <= 0) {
      this.lastSentElapsedMs = packet.sentElapsedMs;
      this.expire();
      return true;
    }

    // The remote monotonic timestamp is used only to order deliveries. Device
    // boot clocks can differ across the Android container and HarmonyOS.
    // The original cached payload age plus RTT rebases it conservatively.
    const anchorMs: number = receivedAtMs - ageMs;
    const monoCrossings: MonotonicCrossing[] = [];
    for (const rawCross of packet.crossings) {
      const cPhases: MonotonicPhase[] = [];
      for (const value of rawCross.phases) {
        const currentDelta = value.currentEndWallMs - packet.sentWallMs;
        const nextDelta = value.nextEndWallMs - packet.sentWallMs;
        if ((value.currentEndWallMs > 0 && currentDelta > MAX_PHASE_MS) ||
          (value.nextEndWallMs > 0 && nextDelta > 2 * MAX_PHASE_MS) ||
          (value.currentEndWallMs > 0 && value.nextEndWallMs > 0 &&
            value.nextEndWallMs <= value.currentEndWallMs)) {
          return false;
        }
        const phase = new MonotonicPhase();
        phase.direction = value.direction;
        phase.currentCode = value.currentCode;
        phase.nextCode = value.nextCode;
        phase.currentEndMs = value.currentEndWallMs === 0 ? -1 : anchorMs + currentDelta;
        phase.nextEndMs = value.nextEndWallMs === 0 ? -1 : anchorMs + nextDelta;
        cPhases.push(phase);
      }
      const mc = new MonotonicCrossing();
      mc.hasCoords = rawCross.hasCoords;
      mc.lat = rawCross.lat;
      mc.lon = rawCross.lon;
      mc.crossDistM = rawCross.crossDistM;
      mc.inAngle = rawCross.inAngle;
      mc.lightType = rawCross.lightType;
      mc.userPref = rawCross.userPref;
      mc.limitKph = rawCross.limitKph;
      mc.phases = cPhases;
      monoCrossings.push(mc);
    }
    if (monoCrossings.length === 0) {
      return false;
    }
    const phases: MonotonicPhase[] = monoCrossings[0].phases;

    // A repeated vendor lastReqTime can never renew its lease. Keep the
    // recent generation history across SDK clears and UI mode switches.
    if (this.seenGenerations.includes(packet.generation) || packet.sentElapsedMs === this.lastSentElapsedMs) {
      return true;
    }
    const syntheticRenewal: boolean = this.activeGeneration > 0 &&
      packet.generation === this.activeGeneration + 1 &&
      this.continuationUntilMs > 0 && this.samePayload(packet.limitKph, phases);
    this.lastSentElapsedMs = packet.sentElapsedMs;
    this.activeGeneration = packet.generation;
    this.activeSentWallMs = packet.sentWallMs;
    this.highestGeneration = Math.max(this.highestGeneration, packet.generation);
    this.lastSentWallMs = Math.max(this.lastSentWallMs, packet.sentWallMs);
    this.remember(packet.generation);
    this.sourceUntilMs = anchorMs + MAX_SOURCE_AGE_MS;
    if (!syntheticRenewal) {
      this.continuationUntilMs = anchorMs + MAX_LIVE_CONTINUATION_MS;
    }
    this.crossDistM = packet.crossDistM;
    this.limitKph = packet.limitKph;
    this.phases = phases;
    this.crossings = monoCrossings;
    return true;
  }

  private samePayload(limitKph: number, phases: MonotonicPhase[]): boolean {
    if (this.limitKph !== limitKph || this.phases.length !== phases.length) {
      return false;
    }
    for (let i = 0; i < phases.length; i++) {
      const a = this.phases[i];
      const b = phases[i];
      if (a.direction !== b.direction || a.currentCode !== b.currentCode || a.nextCode !== b.nextCode) {
        return false;
      }
      if ((a.currentEndMs === -1) !== (b.currentEndMs === -1) ||
        (a.currentEndMs !== -1 && Math.abs(a.currentEndMs - b.currentEndMs) > 1500)) {
        return false;
      }
      if ((a.nextEndMs === -1) !== (b.nextEndMs === -1) ||
        (a.nextEndMs !== -1 && Math.abs(a.nextEndMs - b.nextEndMs) > 1500)) {
        return false;
      }
    }
    return true;
  }

  private phasesValid(packet: PilotPacket): boolean {
    for (const crossing of packet.crossings) {
      for (const value of crossing.phases) {
        const currentDelta = value.currentEndWallMs - packet.sentWallMs;
        const nextDelta = value.nextEndWallMs - packet.sentWallMs;
        if ((value.currentEndWallMs > 0 && currentDelta > MAX_PHASE_MS) ||
          (value.nextEndWallMs > 0 && nextDelta > 2 * MAX_PHASE_MS) ||
          (value.currentEndWallMs > 0 && value.nextEndWallMs > 0 &&
            value.nextEndWallMs <= value.currentEndWallMs)) {
          return false;
        }
      }
    }
    return true;
  }

  private hasLivePayload(nowMs: number): boolean {
    if (this.limitKph > 0) {
      return true;
    }
    for (const phase of this.phases) {
      if (this.isPhaseLive(phase, nowMs)) {
        return true;
      }
    }
    return false;
  }

  private continueActiveObservation(publishedWallMs: number, receivedAtMs: number, sincePublish: number): boolean {
    if (sincePublish < 0 || sincePublish >= MAX_SOURCE_AGE_MS ||
      receivedAtMs >= this.continuationUntilMs || !this.hasLivePayload(receivedAtMs)) {
      return false;
    }
    if (publishedWallMs > this.latestSharedPublicationMs) {
      const nextDeadline: number = Math.min(this.continuationUntilMs,
        receivedAtMs - sincePublish + MAX_SOURCE_AGE_MS);
      if (nextDeadline > this.sourceUntilMs) {
        this.sourceUntilMs = nextDeadline;
      }
    }
    return this.hasFreshSource(receivedAtMs);
  }

  private remember(generation: number): void {
    if (generation <= 0 || this.seenGenerations.includes(generation)) {
      return;
    }
    this.seenGenerations.push(generation);
    if (this.seenGenerations.length > RECENT_GENERATIONS) {
      this.seenGenerations.shift();
    }
  }

  expire(): void {
    this.sourceUntilMs = 0;
    this.continuationUntilMs = 0;
    this.activeGeneration = 0;
    this.activeSentWallMs = 0;
    this.crossDistM = -1;
    this.limitKph = -1;
    this.phases = [];
    this.crossings = [];
    this.lastMatchMode = 'none';
    this.lastMatchedCrossDistM = -1;
    this.lastMatchedInAngle = -1;
    this.lastMatchedRouteDistM = -1;
    this.lastMatchedCrossIdx = -1;
  }

  /** Clear cross-session ordering anchors when the user explicitly stops/restarts or rebinds the source. */
  resetSession(): void {
    this.seenGenerations = [];
    this.lastSentElapsedMs = -1;
    this.latestSharedPublicationMs = 0;
    this.highestGeneration = 0;
    this.lastSentWallMs = 0;
    this.routeSyncAck = null;
    this.expire();
  }

  getRouteSyncAck(): PilotRouteSyncAck | null {
    return this.routeSyncAck;
  }

  describeMatchDetail(): string {
    const syncPart: string = this.routeSyncAck !== null
      ? ('r' + this.routeSyncAck.rev + '/' + this.routeSyncAck.pts + '/' + (this.routeSyncAck.ok ? 1 : 0))
      : 'none';
    const rawParts: string[] = [];
    for (let i = 0; i < this.phases.length; i++) {
      const p: MonotonicPhase = this.phases[i];
      rawParts.push(p.direction + ':' + p.currentCode + ':' + (p.currentEndMs === -1 ? 0 : 1));
    }
    const rawPhases: string = rawParts.length > 0 ? rawParts.join(',') : 'empty';
    return 'cross_d=' + this.lastMatchedCrossDistM + ' cross_ang=' + this.lastMatchedInAngle +
      ' cidx=' + this.lastMatchedCrossIdx + ' mode=' + this.lastMatchMode +
      ' route_d=' + this.lastMatchedRouteDistM + ' sync=' + syncPart + ' raw_p=' + rawPhases;
  }

  hasFreshSource(nowMs: number): boolean {
    return Number.isSafeInteger(nowMs) && nowMs >= 0 && nowMs < this.sourceUntilMs;
  }

  remainingLeaseMs(nowMs: number): number {
    return this.hasFreshSource(nowMs) ? this.sourceUntilMs - nowMs : 0;
  }

  /** Numeric-only diagnostic summary of currently live phase directions (e.g. "1,2" or "none"). */
  describeLivePhases(nowMs: number): string {
    if (!this.hasFreshSource(nowMs)) {
      return 'expired';
    }
    const dirs: string[] = [];
    for (const candidate of this.phases) {
      if (this.isPhaseLive(candidate, nowMs)) {
        dirs.push(candidate.direction.toString());
      }
    }
    return dirs.length > 0 ? dirs.join(',') : 'none';
  }

  private isPhaseLive(phase: MonotonicPhase, nowMs: number): boolean {
    const curStatus: number = wireStatus(phase.currentCode);
    if (curStatus >= 0) {
      // RedGreenPilot (d.smali) treats curState>0 && curEndTime==0 as a valid color-only small-road light.
      if (phase.currentEndMs === -1) {
        return true;
      }
      if (phase.currentEndMs > nowMs) {
        const seconds: number = Math.ceil((phase.currentEndMs - nowMs) / 1000);
        return seconds >= 1 && seconds <= 900;
      }
    }
    const nextStatus: number = wireStatus(phase.nextCode);
    if (nextStatus >= 0 && phase.currentEndMs !== -1 && phase.currentEndMs <= nowMs) {
      if (phase.nextEndMs === -1) {
        return true;
      }
      if (phase.nextEndMs > nowMs && phase.nextEndMs > phase.currentEndMs) {
        const seconds: number = Math.ceil((phase.nextEndMs - nowMs) / 1000);
        return seconds >= 1 && seconds <= 900;
      }
    }
    return false;
  }

  private livePhaseOn(crossing: MonotonicCrossing, direction: number, nowMs: number): MonotonicPhase | undefined {
    const phase = crossing.phases.find((value: MonotonicPhase): boolean => value.direction === direction);
    return phase !== undefined && this.isPhaseLive(phase, nowMs) ? phase : undefined;
  }

  private selectPhaseOnCrossing(crossing: MonotonicCrossing, targetDir: number, nowMs: number,
    hint?: PilotDirectionHint, allowKeepRightFallback: boolean = true): MonotonicPhase | undefined {
    const exact = this.livePhaseOn(crossing, targetDir, nowMs);
    if (exact !== undefined) {
      return exact;
    }
    if (targetDir === 4) {
      // U-turn without a dedicated U-turn signal follows left-turn, then full-circle straight signal.
      return this.livePhaseOn(crossing, 1, nowMs) ?? this.livePhaseOn(crossing, 2, nowMs);
    }
    if (targetDir === 1) {
      // Left-turn without a dedicated left arrow follows the full-circle straight signal.
      return this.livePhaseOn(crossing, 2, nowMs);
    }
    if (targetDir === 2) {
      // At a T-junction or ramp with no straight phase, follow the sole active direction if unambiguous.
      let sole: MonotonicPhase | undefined = undefined;
      let count: number = 0;
      for (const candidate of crossing.phases) {
        if (this.isPhaseLive(candidate, nowMs)) {
          sole = candidate;
          count++;
        }
      }
      return count === 1 ? sole : undefined;
    }
    if (allowKeepRightFallback && targetDir === 3 && hint !== undefined && hint.navigating &&
      hint.maneuverDirection === 2) {
      return this.livePhaseOn(crossing, 2, nowMs);
    }
    return undefined;
  }

  private selectPhase(nowMs: number, requestedDirection: number, hint?: PilotDirectionHint): MonotonicPhase | undefined {
    const primary: MonotonicCrossing | undefined = this.crossings.length > 0 ? this.crossings[0] : undefined;
    if (primary === undefined) {
      this.lastMatchMode = 'none';
      return undefined;
    }
    this.lastMatchedCrossDistM = primary.crossDistM;
    this.lastMatchedInAngle = primary.inAngle;
    this.lastMatchedRouteDistM = -1;
    this.lastMatchedCrossIdx = 0;
    if (requestedDirection >= 1 && requestedDirection <= 4) {
      this.lastMatchMode = 'manual';
      return this.livePhaseOn(primary, requestedDirection, nowMs);
    }

    const upcoming: UpcomingRouteLight[] | undefined = hint !== undefined && hint.navigating ?
      hint.upcomingLights : undefined;
    if (upcoming !== undefined && upcoming.length > 0) {
      const matched: MatchedRouteCrossing[] = [];
      for (let ci = 0; ci < this.crossings.length; ci++) {
        const c: MonotonicCrossing = this.crossings[ci];
        // Live liblight.so leaves CrossTli.inAngle at 0 on all roads; only treat 1..359 as a populated bearing.
        const hasAngle: boolean = c.inAngle > 0 && c.inAngle < 360;
        let bestCoord: MatchedRouteCrossing | null = null;
        if (c.hasCoords) {
          for (let li = 0; li < upcoming.length; li++) {
            const l: UpcomingRouteLight = upcoming[li];
            const dCoord: number = pilotGeoDistMeters(c.lat, c.lon, l.lat, l.lon);
            if (dCoord > 65) continue;
            if (hasAngle && l.approachAngle >= 0 && pilotAngleDiffDeg(c.inAngle, l.approachAngle) > 48) {
              continue;
            }
            if (bestCoord === null || dCoord < bestCoord.errorMetric) {
              bestCoord = { crossing: c, crossIdx: ci, light: l, mode: 'coord', errorMetric: dCoord };
            }
          }
        }
        if (bestCoord !== null) {
          matched.push(bestCoord);
          continue;
        }
        let bestDist: MatchedRouteCrossing | null = null;
        for (let li = 0; li < upcoming.length; li++) {
          const l: UpcomingRouteLight = upcoming[li];
          const tol: number = Math.max(75, Math.round(l.distAlongRouteM * 0.28));
          const dDist: number = Math.abs(c.crossDistM - l.distAlongRouteM);
          if (dDist > tol) continue;
          if (hasAngle && l.approachAngle >= 0 && pilotAngleDiffDeg(c.inAngle, l.approachAngle) > 45) {
            continue;
          }
          if (c.hasCoords && pilotGeoDistMeters(c.lat, c.lon, l.lat, l.lon) > 140) {
            continue;
          }
          if (bestDist === null || dDist < bestDist.errorMetric) {
            bestDist = { crossing: c, crossIdx: ci, light: l, mode: 'route_dist', errorMetric: dDist };
          }
        }
        if (bestDist !== null) {
          matched.push(bestDist);
        }
      }
      if (matched.length > 0) {
        matched.sort((a: MatchedRouteCrossing, b: MatchedRouteCrossing): number => {
          if (a.light.distAlongRouteM !== b.light.distAlongRouteM) {
            return a.light.distAlongRouteM - b.light.distAlongRouteM;
          }
          if (a.mode !== b.mode) return a.mode === 'coord' ? -1 : 1;
          return a.crossIdx - b.crossIdx;
        });
        for (let i = 0; i < matched.length; i++) {
          const item: MatchedRouteCrossing = matched[i];
          const dir: number = item.light.turnDirection;
          const phase = this.selectPhaseOnCrossing(item.crossing, dir, nowMs, hint, !item.light.isStepEnd);
          if (phase !== undefined) {
            this.lastMatchMode = item.crossIdx > 0 ? (item.mode + '_nxt') : item.mode;
            this.lastMatchedCrossDistM = item.crossing.crossDistM;
            this.lastMatchedInAngle = item.crossing.inAngle;
            this.lastMatchedRouteDistM = item.light.distAlongRouteM;
            this.lastMatchedCrossIdx = item.crossIdx;
            return phase;
          }
        }
        // Matched a real route intersection (e.g. free right turn with no right-turn light) and no nxt light ready yet.
        this.lastMatchMode = 'matched_no_phase';
        this.lastMatchedCrossDistM = matched[0].crossing.crossDistM;
        this.lastMatchedInAngle = matched[0].crossing.inAngle;
        this.lastMatchedRouteDistM = matched[0].light.distAlongRouteM;
        this.lastMatchedCrossIdx = matched[0].crossIdx;
        return undefined;
      }
      // Off-route straight crossing guard: only suppress when coordinates confirm this unmatched crossing is off-route
      // beyond an imminent turn; never hide unmapped small-road lights when running without coordinates (shared_v=1).
      if (primary.hasCoords && hint !== undefined && hint.maneuverDirection !== 0 && hint.maneuverDirection !== 2 &&
        hint.nextMeters >= 0 && primary.crossDistM > hint.nextMeters + 120) {
        this.lastMatchMode = 'off_route_skip';
        return undefined;
      }
    }

    const useSdkPref: boolean = hint !== undefined && hint.navigating &&
      primary.userPref >= 1 && primary.userPref <= 4 &&
      this.routeSyncAck !== null && this.routeSyncAck.ok && this.routeSyncAck.pts >= 2;
    const targetDir: number = useSdkPref ? primary.userPref : resolveAutoPilotDirection(hint, primary.crossDistM);
    this.lastMatchMode = useSdkPref ? 'sdk_pref' : 'fallback';
    return this.selectPhaseOnCrossing(primary, targetDir, nowMs, hint, true);
  }

  applyTo(sample: CruiseTelemetry, nowMs: number, direction: number, hint?: PilotDirectionHint): void {
    if (!this.hasFreshSource(nowMs)) {
      return;
    }
    if (this.limitKph > 0 && (sample.limitKph <= 0 || sample.limitKph > 200 || sample.limitUntilMs <= nowMs)) {
      sample.limitKph = this.limitKph;
      sample.limitUntilMs = this.sourceUntilMs;
    }
    const phase = this.selectPhase(nowMs, direction, hint);
    if (phase === undefined) {
      return;
    }

    let endMs: number = phase.currentEndMs;
    let status: number = wireStatus(phase.currentCode);
    if (status < 0 || (endMs !== -1 && endMs <= nowMs)) {
      if (phase.currentEndMs === -1 || wireStatus(phase.nextCode) < 0) {
        return;
      }
      if (phase.nextEndMs !== -1 && (phase.nextEndMs <= nowMs || phase.nextEndMs <= phase.currentEndMs)) {
        return;
      }
      endMs = phase.nextEndMs;
      status = wireStatus(phase.nextCode);
    }
    if (endMs === -1) {
      // Valid color-only small-road light (no countdown seconds); lightSeconds=0 signals color-only to phone UI.
      sample.lightDirection = phase.direction;
      sample.lightStatus = status;
      sample.lightSeconds = 0;
      sample.lightObservedMs = nowMs;
      sample.lightUntilMs = this.sourceUntilMs;
      sample.lightNextChangeMs = this.sourceUntilMs;
      return;
    }
    const seconds: number = Math.ceil((endMs - nowMs) / 1000);
    if (seconds < 1 || seconds > 900) {
      return;
    }

    sample.lightDirection = phase.direction;
    sample.lightStatus = status;
    sample.lightSeconds = seconds;
    sample.lightObservedMs = nowMs;
    sample.lightUntilMs = Math.min(this.sourceUntilMs, endMs);
    sample.lightNextChangeMs = Math.min(sample.lightUntilMs, endMs - (seconds - 1) * 1000);
  }
}

export class TrafficPilotLocalClient {
  private policy: TrafficPilotLocalPolicy = new TrafficPilotLocalPolicy();
  private request: http.HttpRequest | null = null;
  private timer: number = -1;
  private epoch: number = 0;
  private pairCode: string = '';
  private callback: ((text: string) => void) | null = null;
  private onSample: (() => void) | undefined = undefined;
  private lastStatus: string = '';
  private pendingNudge: boolean = false;

  start(pairCode: string, onState: (text: string) => void, onSample?: () => void): boolean {
    const code = pairCode.trim().toLowerCase();
    if (!/^[0-9a-f]{64}$/.test(code)) {
      this.stop();
      onState('请输入红绿灯领航显示的 64 位配对码');
      return false;
    }
    this.stop();
    this.callback = onState;
    this.onSample = onSample;
    this.pairCode = code;
    this.pendingNudge = false;
    this.publish('正在连接本机红绿灯领航');
    this.poll(this.epoch);
    return true;
  }

  stop(): void {
    this.epoch++;
    this.pairCode = '';
    this.callback = null;
    this.onSample = undefined;
    this.lastStatus = '';
    this.pendingNudge = false;
    if (this.timer !== -1) {
      clearTimeout(this.timer);
      this.timer = -1;
    }
    const request = this.request;
    this.request = null;
    if (request !== null) {
      this.destroy(request);
    }
    this.policy.resetSession();
  }

  /** Immediately poll on lockscreen wake, background task resume, or BLE reconnect. */
  nudge(): void {
    if (this.pairCode.length === 0 || this.callback === null) {
      return;
    }
    if (this.request !== null) {
      this.pendingNudge = true;
      return;
    }
    if (this.timer !== -1) {
      clearTimeout(this.timer);
      this.timer = -1;
    }
    this.poll(this.epoch);
  }

  applyTo(sample: CruiseTelemetry, nowMs: number, direction: number, hint?: PilotDirectionHint): void {
    if (this.pairCode.length > 0) {
      this.policy.applyTo(sample, nowMs, direction, hint);
    }
  }

  private publish(text: string): void {
    const callback = this.callback;
    if (callback !== null && this.lastStatus !== text) {
      this.lastStatus = text;
      callback(text);
    }
  }

  private destroy(request: http.HttpRequest): void {
    try {
      request.destroy();
    } catch (_) {
      // No callback or retry depends on a destroyed request.
    }
  }

  private async poll(epoch: number): Promise<void> {
    if (this.epoch !== epoch || this.pairCode.length === 0 || this.request !== null) {
      return;
    }
    let nextMs: number = FAILURE_INTERVAL_MS;
    let req: http.HttpRequest | null = null;
    try {
      const startMs = monotonicMs();
      if (startMs < 0) {
        throw new Error('elapsed clock unavailable');
      }
      req = http.createHttp();
      this.request = req;
      const headers: Record<string, string> = {
        'Authorization': 'Bearer ' + this.pairCode,
        'Accept': 'application/json',
        'Cache-Control': 'no-store'
      };
      const response = await req.request(ENDPOINT, {
        method: http.RequestMethod.GET,
        usingProxy: false,
        maxRedirects: 0,
        usingCache: false,
        expectDataType: http.HttpDataType.STRING,
        connectTimeout: 500,
        readTimeout: 1200,
        maxLimit: MAX_PAYLOAD_BYTES,
        header: headers
      });
      if (this.epoch !== epoch) {
        return;
      }
      const receivedMs: number = monotonicMs();
      if (response.responseCode === 401) {
        this.policy.expire();
        this.pairCode = '';
        this.publish('红绿灯领航配对码未通过');
      } else if (response.responseCode === 204) {
        this.policy.expire();
        nextMs = SUCCESS_INTERVAL_MS;
        this.publish('已连接红绿灯领航，等待有效数据');
      } else if (response.responseCode === 200 && typeof response.result === 'string' &&
        this.policy.accept(response.result, ageHeader(response.header), receivedMs, receivedMs - startMs)) {
        nextMs = SUCCESS_INTERVAL_MS;
        this.publish(this.policy.hasFreshSource(receivedMs) ? '已连接红绿灯领航' : '已连接红绿灯领航，等待有效数据');
      } else {
        this.policy.expire();
        this.publish('红绿灯领航未返回可用数据');
      }
    } catch (_) {
      if (this.epoch === epoch) {
        this.policy.expire();
        this.publish('无法连接本机红绿灯领航');
      }
    } finally {
      if (req !== null && this.request === req) {
        this.request = null;
        this.destroy(req);
      }
      if (this.epoch === epoch) { this.onSample?.(); }
      if (this.epoch === epoch && this.pairCode.length > 0) {
        const immediate: boolean = this.pendingNudge;
        this.pendingNudge = false;
        this.timer = setTimeout(() => {
          this.timer = -1;
          this.poll(epoch);
        }, immediate ? 0 : nextMs);
      }
    }
  }
}
