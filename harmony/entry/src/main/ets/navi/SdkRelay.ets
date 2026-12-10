import { common } from '@kit.AbilityKit';
import { image } from '@kit.ImageKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import ArrayList from '@ohos.util.ArrayList';
import HashMap from '@ohos.util.HashMap';
import { geoLocationManager } from '@kit.LocationKit';
import { AMapLocation, CoordinateConverter, CoordType, DPoint } from '@amap/amap_lbs_location';
import { DestinationCandidate, initializeDestinationSearch } from './DestinationSearch';
import { CruiseGpsFix } from './NativeCruiseLocation';
import {
  AMapNaviFactory,
  IAMapNavi,
  IAMapNaviListener,
  INaviInfo,
  InnerNaviInfo,
  MapsInitializer,
  AMapNaviPath,
  AMapNaviStep,
  AMapNaviLink,
  AMapTrafficStatus,
  AMapCalcRouteResult,
  IAMapCalcRouteResult,
  AMapNaviPathGroup,
  AMapNaviIndependentRouteListener,
  AMapCarInfo,
  IAMapNaviLocation,
  IAMapLaneInfo,
  AMapLaneInfo,
  IAMapNaviCameraInfo,
  AMapNaviCameraInfo,
  CameraType,
  CarEnterCameraStatus,
  LaneAction,
  NaviType,
  NaviTTSType,
  NaviSetting,
  NaviLatLng,
  NaviPoi,
  TransportType,
  PathPlanningErrCode,
  PathPlanningStrategy,
  IAimlessModeListener,
  IAMapNaviTrafficFacilityInfo,
  AimLessModeStat,
  IAimLessModeCongestionInfo
} from '@amap/amap_lbs_navi';
import { AppInfo, AMapPrivacyAgreeStatus, AMapPrivacyInfoStatus, AMapPrivacyShowStatus } from '@amap/amap_lbs_common';
import { BleClient } from '../ble/BleClient';
import { PilotDirectionHint, UpcomingRouteLight } from './TrafficPilotLocalClient';
import { RouteSyncCoord } from './TrafficPilotRouteSync';
import { NaviModel, etaFrom, monotonicMs } from '../model/NaviState';
import { getActiveAmapKey, loadEffectiveAmapKey, setActiveAmapKey } from './AmapKeyConfig';

/** 单元测试兜底占位（真实运行期均由 AmapKeyConfig 读取用户手动输入的 Key） */
export const AMAP_SDK_KEY: string = 'TEST_AMAP_SDK_KEY';

function resolveSdkApiKey(ctx: common.UIAbilityContext): string {
  if (typeof getActiveAmapKey === 'function') {
    const active: string = getActiveAmapKey();
    if (active.length > 0) return active;
  }
  if (typeof loadEffectiveAmapKey === 'function') {
    return loadEffectiveAmapKey(ctx);
  }
  return AMAP_SDK_KEY;
}

export type RouteProfile = 'drive' | 'motor' | 'motor_avoid_highway';

export interface RouteTrafficSlice {
  status: number;
  lengthMeters: number;
  ratio: number;
}

export interface RouteTrafficSummary {
  label: string;
  color: string;
  smoothMeters: number;
  slowMeters: number;
  jamMeters: number;
  veryJamMeters: number;
  unknownMeters: number;
  slices: RouteTrafficSlice[];
}

export interface RouteTrafficSegment {
  status: number;
  points: NaviLatLng[];
}

export interface RouteCandidateInfo {
  index: number;
  routeId: number;
  label: string;
  distanceMeters: number;
  distanceText: string;
  durationSeconds: number;
  durationText: string;
  lightCount: number;
  tollCost: number;
  traffic: RouteTrafficSummary;
  points: NaviLatLng[];
  segments: RouteTrafficSegment[];
}

export type RoutePreviewStatus = 'idle' | 'loading' | 'ready' | 'error';

export interface RoutePreviewState {
  status: RoutePreviewStatus;
  destination: DestinationCandidate | null;
  candidates: RouteCandidateInfo[];
  selectedIndex: number;
  message: string;
}

export interface RoadLimitContext {
  roadName: string;
  roadClass: number;
  roadType: number;
}

export interface RouteTrafficLightNode {
  stepIndex: number;
  linkIndex: number;
  routeDistFromStartM: number;
  lat: number;
  lon: number;
  approachAngle: number;
  turnDirection: number;
  isStepEnd: boolean;
}

const ROUTE_ID_BASE: number = 12;
const MAX_ROUTE_CANDIDATES: number = 3;
const MAX_TRAFFIC_SLICES: number = 24;
const OFF_ROUTE_ON_METERS: number = 35;
const OFF_ROUTE_TRIGGER_METERS: number = 55;
const OFF_ROUTE_HARD_DIST_METERS: number = 90;
const OFF_ROUTE_HINT_MS: number = 1800;
const OFF_ROUTE_HINT_MOVED_METERS: number = 25;
const OFF_ROUTE_RECALC_MS: number = 2500;
const OFF_ROUTE_RECALC_MOVED_METERS: number = 28;
const OFF_ROUTE_SLOW_DIST_METERS: number = 75;
const OFF_ROUTE_SLOW_MS: number = 6000;
const OFF_ROUTE_SLOW_MOVED_METERS: number = 15;
const OFF_ROUTE_RECALC_COOLDOWN_MS: number = 6000;
const OFF_ROUTE_FAIL_COOLDOWN_MS: number = 12000;
const REROUTE_STAGE1_TIMEOUT_MS: number = 3500;
const REROUTE_HARD_TIMEOUT_MS: number = 12000;
const HARD_REPLAN_ANNOUNCE_DELAY_MS: number = 550;
const HARD_REPLAN_SPEAK_SUPPRESS_MS: number = 2200;
const HARD_REPLAN_SPEAK_RESUME_AFTER_START_MS: number = 400;
const STALE_RECALC_ORIGIN_METERS: number = 80;
const EXTRA_GPS_SILENCE_MS: number = 8000;
const GUIDANCE_HINT_STALE_MS: number = 5000;
const STATIONARY_GUIDANCE_HINT_STALE_MS: number = 120000;
const NAV_KEEPALIVE_GAP_MS: number = 2000;

interface EnginePathEntry {
  routeId: number;
  path: AMapNaviPath;
}

export function emptyRoutePreview(): RoutePreviewState {
  return { status: 'idle', destination: null, candidates: [], selectedIndex: 0, message: '' };
}

export function haversineMeters(lat1: number, lon1: number, lat2: number, lon2: number): number {
  if (!Number.isFinite(lat1) || !Number.isFinite(lon1) || !Number.isFinite(lat2) || !Number.isFinite(lon2) ||
    Math.abs(lat1) > 90 || Math.abs(lat2) > 90 || Math.abs(lon1) > 180 || Math.abs(lon2) > 180 ||
    (lat1 === 0 && lon1 === 0) || (lat2 === 0 && lon2 === 0)) {
    return -1;
  }
  const rad: number = Math.PI / 180;
  const dLat: number = (lat2 - lat1) * rad;
  const dLon: number = (lon2 - lon1) * rad;
  const sinLat: number = Math.sin(dLat / 2);
  const sinLon: number = Math.sin(dLon / 2);
  const a: number = sinLat * sinLat + Math.cos(lat1 * rad) * Math.cos(lat2 * rad) * sinLon * sinLon;
  const c: number = 2 * Math.atan2(Math.sqrt(a), Math.sqrt(Math.max(0, 1 - a)));
  return Math.round(6371000 * c);
}

export function formatBriefDistance(meters: number): string {
  if (!Number.isFinite(meters) || meters < 0) return '';
  if (meters < 1000) return Math.round(meters) + ' 米';
  if (meters < 100000) return (meters / 1000).toFixed(1) + ' 公里';
  return Math.round(meters / 1000) + ' 公里';
}

export function formatDuration(seconds: number): string {
  if (!Number.isFinite(seconds) || seconds <= 0) return '--';
  const mins: number = Math.max(1, Math.round(seconds / 60));
  if (mins < 60) return mins + ' 分钟';
  const hours: number = Math.floor(mins / 60);
  const rem: number = mins % 60;
  return rem === 0 ? hours + ' 小时' : hours + ' 小时 ' + rem + ' 分';
}

export function normalizeTrafficStatus(status: number, fineStatus: number = 0): number {
  if (status === 1 || status === 2 || status === 3 || status === 4) return status;
  if (fineStatus >= 100 && fineStatus < 200) return 1;
  if (fineStatus >= 200 && fineStatus < 300) return 2;
  if (fineStatus >= 300 && fineStatus < 350) return 3;
  if (fineStatus >= 350 && fineStatus < 400) return 4;
  return 0;
}

export function trafficStatusColorHex(status: number): string {
  if (status === 1) return '#22C55E';
  if (status === 2) return '#F59E0B';
  if (status === 3) return '#EF4444';
  if (status === 4) return '#B91C1C';
  return '#3B82F6';
}

export function summarizeRouteTraffic(rawSlices: RouteTrafficSlice[]): RouteTrafficSummary {
  let smoothMeters: number = 0;
  let slowMeters: number = 0;
  let jamMeters: number = 0;
  let veryJamMeters: number = 0;
  let unknownMeters: number = 0;
  const merged: RouteTrafficSlice[] = [];
  for (let i = 0; i < rawSlices.length; i++) {
    const item: RouteTrafficSlice = rawSlices[i];
    if (!Number.isFinite(item.lengthMeters) || item.lengthMeters <= 0) continue;
    const status: number = normalizeTrafficStatus(item.status);
    const len: number = item.lengthMeters;
    if (status === 1) smoothMeters += len;
    else if (status === 2) slowMeters += len;
    else if (status === 3) jamMeters += len;
    else if (status === 4) veryJamMeters += len;
    else unknownMeters += len;
    const prev: RouteTrafficSlice | undefined = merged.length > 0 ? merged[merged.length - 1] : undefined;
    if (prev && prev.status === status) {
      prev.lengthMeters += len;
    } else {
      merged.push({ status: status, lengthMeters: len, ratio: 0 });
    }
  }
  const total: number = smoothMeters + slowMeters + jamMeters + veryJamMeters + unknownMeters;
  let slices: RouteTrafficSlice[] = [];
  if (total > 0) {
    if (merged.length <= MAX_TRAFFIC_SLICES) {
      slices = merged.map((s: RouteTrafficSlice): RouteTrafficSlice => ({
        status: s.status,
        lengthMeters: s.lengthMeters,
        ratio: s.lengthMeters / total
      }));
    } else {
      const bucketLen: number = total / MAX_TRAFFIC_SLICES;
      let cursor: number = 0;
      let idx: number = 0;
      let consumedInSeg: number = 0;
      for (let b = 0; b < MAX_TRAFFIC_SLICES && idx < merged.length; b++) {
        let remain: number = bucketLen;
        let worst: number = 0;
        let maxLen: number = 0;
        let dominant: number = merged[idx].status;
        while (remain > 1e-6 && idx < merged.length) {
          const avail: number = merged[idx].lengthMeters - consumedInSeg;
          const take: number = Math.min(avail, remain);
          if (merged[idx].status > worst) worst = merged[idx].status;
          if (take > maxLen) {
            maxLen = take;
            dominant = merged[idx].status;
          }
          consumedInSeg += take;
          remain -= take;
          cursor += take;
          if (consumedInSeg >= merged[idx].lengthMeters - 1e-6) {
            idx++;
            consumedInSeg = 0;
          }
        }
        const chosenStatus: number = worst >= 3 ? worst : dominant;
        const prevSlice: RouteTrafficSlice | undefined = slices.length > 0 ? slices[slices.length - 1] : undefined;
        if (prevSlice && prevSlice.status === chosenStatus) {
          prevSlice.lengthMeters += bucketLen;
          prevSlice.ratio = prevSlice.lengthMeters / total;
        } else {
          slices.push({ status: chosenStatus, lengthMeters: bucketLen, ratio: bucketLen / total });
        }
      }
      if (cursor <= 0 && slices.length === 0) {
        slices.push({ status: 0, lengthMeters: total, ratio: 1 });
      }
    }
  }
  const known: number = smoothMeters + slowMeters + jamMeters + veryJamMeters;
  let label: string = '路况未知';
  let color: string = '#94A3B8';
  if (known > 0) {
    if (veryJamMeters > 0) {
      label = '严重拥堵 ' + formatBriefDistance(veryJamMeters);
      color = '#F87171';
    } else if (jamMeters > 0) {
      label = '拥堵 ' + formatBriefDistance(jamMeters);
      color = '#F87171';
    } else if (slowMeters > 0) {
      label = '缓行 ' + formatBriefDistance(slowMeters);
      color = '#FBBF24';
    } else {
      label = '全线畅通';
      color = '#4ADE80';
    }
  }
  return {
    label: label,
    color: color,
    smoothMeters: Math.round(smoothMeters),
    slowMeters: Math.round(slowMeters),
    jamMeters: Math.round(jamMeters),
    veryJamMeters: Math.round(veryJamMeters),
    unknownMeters: Math.round(unknownMeters),
    slices: slices
  };
}

/** 将全程真实路况切片按等距压缩为固定槽位数字串（供接收端顶部进度弧按路况分色，保留短段拥堵/缓行瓶颈） */
export function encodeRouteTrafficBar(rawSlices: RouteTrafficSlice[], slots: number = MAX_TRAFFIC_SLICES): string {
  const count: number = Math.max(1, Math.min(MAX_TRAFFIC_SLICES, Math.floor(slots)));
  let total: number = 0;
  let hasKnown: boolean = false;
  const valid: RouteTrafficSlice[] = [];
  for (let i = 0; i < rawSlices.length; i++) {
    const s: RouteTrafficSlice = rawSlices[i];
    if (!Number.isFinite(s.lengthMeters) || s.lengthMeters <= 0) continue;
    const st: number = s.status >= 1 && s.status <= 4 ? Math.floor(s.status) : 0;
    if (st >= 1 && st <= 4) hasKnown = true;
    total += s.lengthMeters;
    valid.push({ status: st, lengthMeters: s.lengthMeters, ratio: 0 });
  }
  if (total <= 0 || !hasKnown || valid.length === 0) return '';

  const bucketLen: number = total / count;
  let idx: number = 0;
  let consumedInSeg: number = 0;
  const chars: string[] = [];
  for (let b = 0; b < count; b++) {
    let remain: number = bucketLen;
    let len0: number = 0;
    let len1: number = 0;
    let len2: number = 0;
    let len3: number = 0;
    let len4: number = 0;
    while (remain > 1e-6 && idx < valid.length) {
      const seg: RouteTrafficSlice = valid[idx];
      const avail: number = seg.lengthMeters - consumedInSeg;
      const take: number = Math.min(avail, remain);
      if (seg.status === 1) len1 += take;
      else if (seg.status === 2) len2 += take;
      else if (seg.status === 3) len3 += take;
      else if (seg.status === 4) len4 += take;
      else len0 += take;
      consumedInSeg += take;
      remain -= take;
      if (consumedInSeg >= seg.lengthMeters - 1e-6) {
        idx++;
        consumedInSeg = 0;
      }
    }
    let ch: string = '0';
    if (len4 >= bucketLen * 0.20) {
      ch = '4';
    } else if (len3 + len4 >= bucketLen * 0.25) {
      ch = len4 > len3 ? '4' : '3';
    } else if (len2 + len3 + len4 >= bucketLen * 0.25) {
      ch = (len3 + len4) > len2 ? '3' : '2';
    } else if (len1 > 0) {
      ch = '1';
    } else if (len0 > 0) {
      ch = '0';
    }
    chars.push(ch);
  }
  const result: string = chars.join('');
  return /[1-4]/.test(result) ? result : '';
}

export function buildRouteTrafficSegments(points: NaviLatLng[], rawSlices: RouteTrafficSlice[]): RouteTrafficSegment[] {
  if (points.length < 2 || rawSlices.length === 0) return [];
  const validSlices: RouteTrafficSlice[] = [];
  let totalSliceLen: number = 0;
  for (let i = 0; i < rawSlices.length; i++) {
    const s = rawSlices[i];
    if (!Number.isFinite(s.lengthMeters) || s.lengthMeters <= 0) continue;
    const status: number = normalizeTrafficStatus(s.status);
    totalSliceLen += s.lengthMeters;
    const prev = validSlices.length > 0 ? validSlices[validSlices.length - 1] : undefined;
    if (prev && prev.status === status) prev.lengthMeters += s.lengthMeters;
    else validSlices.push({ status: status, lengthMeters: s.lengthMeters, ratio: 0 });
  }
  if (totalSliceLen <= 0 || validSlices.length === 0) return [];

  const cumDist: number[] = [0];
  for (let i = 1; i < points.length; i++) {
    const d: number = haversineMeters(points[i - 1].latitude, points[i - 1].longitude,
      points[i].latitude, points[i].longitude);
    cumDist.push(cumDist[i - 1] + (d > 0 ? d : 0));
  }
  const totalGeo: number = cumDist[cumDist.length - 1];
  if (totalGeo <= 0) {
    return [{ status: validSlices[0].status, points: points.slice() }];
  }

  const segments: RouteTrafficSegment[] = [];
  let sliceIdx: number = 0;
  let sliceEndGeo: number = (validSlices[0].lengthMeters / totalSliceLen) * totalGeo;
  let curStatus: number = validSlices[0].status;
  let curPoints: NaviLatLng[] = [points[0]];

  for (let i = 1; i < points.length; i++) {
    const distAtPoint: number = cumDist[i];
    while (sliceIdx + 1 < validSlices.length && distAtPoint > sliceEndGeo) {
      curPoints.push(points[i]);
      if (curPoints.length >= 2) {
        segments.push({ status: curStatus, points: curPoints });
      }
      sliceIdx++;
      sliceEndGeo += (validSlices[sliceIdx].lengthMeters / totalSliceLen) * totalGeo;
      curStatus = validSlices[sliceIdx].status;
      curPoints = [points[i]];
    }
    const last = curPoints[curPoints.length - 1];
    if (last !== points[i]) curPoints.push(points[i]);
  }
  if (curPoints.length >= 2) {
    segments.push({ status: curStatus, points: curPoints });
  }
  return segments;
}

/** 车道方向位（与固件一致：1=直行 2=左 4=右，可叠加） */
const LANE_AHEAD: number = 1;
const LANE_LEFT: number = 2;
const LANE_RIGHT: number = 4;
const MAX_LANES: number = 6;
const MAX_CLOCK_SKEW_MS: number = 500;
const CRUISE_ALERT_TTL_MS: number = 8000;
const CRUISE_CONGESTION_TTL_MS: number = 15000;

class NavigationRunHealth {
  publicCount: number = 0;
  innerCount: number = 0;
  positionCount: number = 0;
  submitted: number = 0;
  distanceChanges: number = 0;
  lastDistance: number = -1;
  lastGuidanceMs: number = -1;
  lastPublicMs: number = -1;
  lastPositionMs: number = -1;
  lastReportMs: number = -1;
  lastEmulatorCue: string = '';
  lastWasInner: boolean = false;
}

/** Initialize the map renderer before creating a MapView; routing is owned by SdkRelay. */
export function initializeRoadMap(ctx: common.UIAbilityContext): boolean {
  const apiKey: string = resolveSdkApiKey(ctx);
  if (apiKey.length === 0) {
    return false;
  }
  MapsInitializer.updatePrivacyShow(AMapPrivacyShowStatus.DidShow, AMapPrivacyInfoStatus.DidContain, ctx);
  MapsInitializer.updatePrivacyAgree(AMapPrivacyAgreeStatus.DidAgree, ctx);
  MapsInitializer.setApiKey(apiKey);
  MapsInitializer.initialize(ctx.getApplicationContext());
  return true;
}


/**
 * SDK 中继：高德鸿蒙导航 SDK 直接算路 + 导航，回调里取导航信息推给 ESP32。
 * 字段：转向/剩余距离/剩余时间/当前道路/下一道路/车速(定位回调)/限速/电子眼/车道/红绿灯数。
 */
export class SdkRelay {
  private navi: IAMapNavi | null = null;
  private ble: BleClient;
  private ctx: common.UIAbilityContext;
  private stateCb: ((text: string) => void) | null = null;
  private running: boolean = false;
  private inited: boolean = false;
  private lastPushMs: number = -1;
  private health: NavigationRunHealth = new NavigationRunHealth();
  private routeObserver: IAMapNaviListener | null = null;
  private lastArrivalId: number = 0;
  private sdkReady: boolean = false;
  private disposed: boolean = false;
  private routeSession: number = 0;
  private routeTimer: number = -1;
  private onReady: (() => void) | null = null;
  private activeGroup: AMapNaviPathGroup | null = null;
  private activeRouteOwned: boolean = false;
  private activeDestination: DestinationCandidate | null = null;
  private navigationFailureCb: (() => void) | null = null;
  private destinationStartedCb: ((place: DestinationCandidate) => void) | null = null;
  private wantType: number = 0;
  private mode: string = 'idle';
  private pendingCalcKind: string = 'none';
  private pendingCalcSession: number = 0;
  private pendingCalcSelected: DestinationCandidate | null = null;
  private routeMapListener: ((points: NaviLatLng[]) => void) | null = null;
  private routeSegmentsListener: ((segments: RouteTrafficSegment[]) => void) | null = null;
  private routePreviewListener: ((state: RoutePreviewState) => void) | null = null;
  private mapPositionListener: ((position: NaviLatLng | null, bearing: number) => void) | null = null;
  private mapGuidanceListener: ((summary: string) => void) | null = null;
  private mapSpeedLimitListener: ((speedKmh: number) => void) | null = null;
  private navTextListener: ((road: string, nextRoad: string, active: boolean) => void) | null = null;
  private cruiseUpdateListener: (() => void) | null = null;
  private cruiseAlertListener: ((alert: string, congestion: string) => void) | null = null;
  private pilotDirectionHintListener: (() => void) | null = null;
  private routePoints: NaviLatLng[] = [];
  private routeSegments: RouteTrafficSegment[] = [];
  private routePointsSig: string = '';
  private routeSegmentsSig: string = '';
  private routeTrafficBar: string = '';
  private routeTotalMeters: number = -1;
  private tripCompletedMeters: number = 0;
  private segmentBaseTotalMeters: number = -1;
  private lastKnownRemainMeters: number = -1;
  private cachedPathSteps: AMapNaviStep[] = [];
  private currentRoadName: string = '';
  private currentRoadClass: number = -1;
  private currentRoadType: number = -1;
  private lastNavModel: NaviModel | null = null;
  private fallbackSpeedKmh: number = -1;
  private fallbackSpeedUntilMs: number = 0;
  private lastKnownOrigin: NaviLatLng | null = null;
  private previewGroup: AMapNaviPathGroup | null = null;
  private previewEngineReady: boolean = false;
  private previewSession: number = 0;
  private previewTimer: number = -1;
  private onPreviewReady: (() => void) | null = null;
  private previewDestination: DestinationCandidate | null = null;
  private previewProfile: RouteProfile = 'drive';
  private previewState: RoutePreviewState = emptyRoutePreview();
  private mapPosition: NaviLatLng | null = null;
  private mapBearing: number = 0;
  private mapGuidance: string = '';
  private limitObservedMs: number = 0;
  private limitUntilMs: number = 0;
  // 高德巡航实时数据（3s 车速租约、电子眼/道路设施提醒与拥堵提醒）
  private amapCruiseSpeedTenths: number = -1;
  private amapCruiseSpeedUntilMs: number = 0;
  private cruiseCamDist: number = -1;
  private cruiseCamUntilMs: number = 0;
  private cruiseCamLat: number = 0;
  private cruiseCamLon: number = 0;
  private cruiseCamMinDist: number = -1;
  private cruiseAlertText: string = '';
  private cruiseAlertUntilMs: number = 0;
  private cruiseCongestionText: string = '';
  private cruiseCongestionUntilMs: number = 0;
  // 定位/车速
  private speedKmh: number = -1;
  private speedUntilMs: number = 0;
  private locTick: number = 0;
  private manTick: number = 0;
  private curLat: number = 0;
  private curLng: number = 0;

  // 限速
  private limitKmh: number = -1;

  // 算路车型偏好（默认驾车，支持切换摩托车/摩托避高速）
  private routeProfile: RouteProfile = 'drive';
  private customCarInfoApplied: boolean = false;

  // 车道（laneArrows 为固件 0..23 动作码；laneOpt 为推荐位 0/1；laneRec 为子方向位掩码 1/2/4）
  private laneArrows: number[] = [];
  private laneOpt: number[] = [];
  private laneCount: number = 0;
  private laneRec: number[] = [];
  private lanePilotDir: number = 0;
  private lastNavIcon: number = -1;
  private lastSegRemainDis: number = -1;
  private lastSegIndex: number = -1;
  private laneUpdatedSegIndex: number = -1;
  private lastPilotHintSig: string = '';
  private reroutingInFlight: boolean = false;
  private offRouteActive: boolean = false;
  private lastOffRouteCheckMs: number = -1;
  private lastOffRouteSource: string = '';
  private offRouteSinceMs: number = -1;
  private offRouteAnchorLat: number = 0;
  private offRouteAnchorLon: number = 0;
  private offRouteStartChanges: number = -1;
  private lastRerouteTriggerMs: number = -1;
  private extraGpsActive: boolean = false;
  private lastSystemGnssMs: number = -1;
  private lastSystemGcj: NaviLatLng | null = null;
  private lastMovingBearing: number = -1;
  private lastOffRouteLogMs: number = -1;
  private rerouteStage1Ms: number = -1;
  private rerouteWatchdogStage1: boolean = false;
  private rerouteHardActive: boolean = false;
  private rerouteHardStartMs: number = -1;
  private reroutePendingOrigin: NaviLatLng | null = null;
  private rerouteTimer: number = -1;
  private lastRerouteFailed: boolean = false;
  private staleOriginHardReplanTried: boolean = false;
  private suppressHardReplanStartSpeech: boolean = false;
  private hardReplanRerouteSpoken: boolean = false;
  private hardReplanAnnouncePending: boolean = false;
  private hardReplanAnnounceTimer: number = -1;
  private hardReplanSpeakTimer: number = -1;

  // 电子眼（仅跟踪前方 <=500m 有效限速摄像头，经过后立刻清除）
  private cams: AMapNaviCameraInfo[] = [];
  private camDist: number = -1;
  private camCount: number = 0;
  private camLimit: number = -1;
  private camLimitDist: number = -1;
  private navCamUntilMs: number = 0;
  private navCamLat: number = 0;
  private navCamLon: number = 0;
  private navCamMinDist: number = -1;

  // 红绿灯
  private lights: NaviLatLng[] = [];
  private lightDist: number = -1;
  private lightCount: number = -1;
  private routeLightNodes: RouteTrafficLightNode[] = [];
  private stepEndDistances: number[] = [];
  private routePointsCumDist: number[] = [];
  private lastRouteSyncDistM: number = 0;
  private routeSyncListener: ((points: RouteSyncCoord[], active: boolean, reason: string) => void) | null = null;

  /** SDK LaneAction -> 固件 0..23 动作码与子方向位掩码（按 SDK 常量构造，避免枚举偏移） */
  private static laneCodeMap: Map<number, number> = new Map<number, number>();
  private static laneDirMaskMap: Map<number, number> = new Map<number, number>();

  private static registerLane(sdkValue: number | undefined, wireCode: number, dirMask: number): void {
    if (typeof sdkValue === 'number' && Number.isFinite(sdkValue)) {
      SdkRelay.laneCodeMap.set(sdkValue, wireCode);
      SdkRelay.laneDirMaskMap.set(sdkValue, dirMask);
    }
  }

  private static buildLaneMap(): void {
    if (SdkRelay.laneCodeMap.size > 0) {
      return;
    }
    SdkRelay.registerLane(LaneAction.LANE_ACTION_AHEAD, 0, LANE_AHEAD);
    SdkRelay.registerLane(LaneAction.LANE_ACTION_LEFT, 1, LANE_LEFT);
    SdkRelay.registerLane(LaneAction.LANE_ACTION_AHEAD_LEFT, 2, LANE_AHEAD | LANE_LEFT);
    SdkRelay.registerLane(LaneAction.LANE_ACTION_RIGHT, 3, LANE_RIGHT);
    SdkRelay.registerLane(LaneAction.LANE_ACTION_AHEAD_RIGHT, 4, LANE_AHEAD | LANE_RIGHT);
    SdkRelay.registerLane(LaneAction.LANE_ACTION_LU_TURN, 5, LANE_LEFT);
    SdkRelay.registerLane(LaneAction.LANE_ACTION_LEFT_RIGHT, 6, LANE_LEFT | LANE_RIGHT);
    SdkRelay.registerLane(LaneAction.LANE_ACTION_AHEAD_LEFT_RIGHT, 7, LANE_AHEAD | LANE_LEFT | LANE_RIGHT);
    SdkRelay.registerLane(LaneAction.LANE_ACTION_RU_TURN, 8, LANE_RIGHT);
    SdkRelay.registerLane(LaneAction.LANE_ACTION_AHEAD_LU_TURN, 9, LANE_AHEAD | LANE_LEFT);
    SdkRelay.registerLane(LaneAction.LANE_ACTION_AHEAD_RU_TURN, 10, LANE_AHEAD | LANE_RIGHT);
    SdkRelay.registerLane(LaneAction.LANE_ACTION_LEFT_LU_TURN, 11, LANE_LEFT);
    SdkRelay.registerLane(LaneAction.LANE_ACTION_RIGHT_RU_TURN, 12, LANE_RIGHT);
    SdkRelay.registerLane(LaneAction.LANE_ACTION_LEFT_IN_AHEAD, 13, LANE_AHEAD);
    SdkRelay.registerLane(LaneAction.LANE_ACTION_LEFT_IN_LEFT_LU_TURN, 14, LANE_LEFT);
    SdkRelay.registerLane(LaneAction.LANE_ACTION_AHEAD_LEFT_LU_TURN, 16, LANE_AHEAD | LANE_LEFT);
    SdkRelay.registerLane(LaneAction.LANE_ACTION_RIGHT_RU_TURN_EX, 17, LANE_LEFT | LANE_RIGHT);
    SdkRelay.registerLane(LaneAction.LANE_ACTION_LEFT_RU_TURN, 18, LANE_LEFT | LANE_RIGHT);
    SdkRelay.registerLane(LaneAction.LANE_ACTION_AHEAD_RIGHT_RU_TURN, 19, LANE_AHEAD | LANE_LEFT | LANE_RIGHT);
    SdkRelay.registerLane(LaneAction.LANE_ACTION_LEFT_LU_TURN_EX, 20, LANE_LEFT | LANE_RIGHT);
    SdkRelay.registerLane(LaneAction.LANE_ACTION_BUS, 21, 0);
    SdkRelay.registerLane(LaneAction.LANE_ACTION_EMPTY, 22, 0);
    SdkRelay.registerLane(LaneAction.LANE_ACTION_VARIABLE, 23, 0);
  }

  private static isNullLaneAction(raw: number): boolean {
    const sdkNull: number | undefined = LaneAction.LANE_ACTION_NULL;
    return !Number.isFinite(raw) || raw < 0 || raw === 255 || (typeof sdkNull === 'number' && raw === sdkNull);
  }

  private static toWireLaneCode(raw: number): number {
    if (SdkRelay.isNullLaneAction(raw)) return -1;
    const hit: number | undefined = SdkRelay.laneCodeMap.get(raw);
    if (hit !== undefined) return hit;
    return raw >= 0 && raw <= 23 ? Math.floor(raw) : -1;
  }

  private static defaultDirMaskForWireCode(code: number): number {
    switch (code) {
      case 0:
      case 13:
        return LANE_AHEAD;
      case 1:
      case 5:
      case 11:
      case 14:
        return LANE_LEFT;
      case 2:
      case 9:
      case 16:
        return LANE_AHEAD | LANE_LEFT;
      case 3:
      case 8:
      case 12:
        return LANE_RIGHT;
      case 4:
      case 10:
        return LANE_AHEAD | LANE_RIGHT;
      case 6:
      case 17:
      case 18:
      case 20:
        return LANE_LEFT | LANE_RIGHT;
      case 7:
      case 19:
        return LANE_AHEAD | LANE_LEFT | LANE_RIGHT;
      default:
        return 0;
    }
  }

  private static toLaneDirMask(raw: number): number {
    if (SdkRelay.isNullLaneAction(raw)) return 0;
    const hit: number | undefined = SdkRelay.laneDirMaskMap.get(raw);
    if (hit !== undefined) return hit;
    return SdkRelay.defaultDirMaskForWireCode(raw);
  }

  /** Map AMap maneuver IconType to traffic-light direction (1=left, 2=straight, 3=right, 4=u-turn, 0=unknown). */
  static maneuverToPilotDirection(icon: number): number {
    if (!Number.isFinite(icon)) return 0;
    switch (Math.floor(icon)) {
      case 2: // LEFT
      case 6: // LEFT_BACK
        return 1;
      case 4: // LEFT_FRONT (靠左行驶/分岔，按主行直行灯匹配)
      case 5: // RIGHT_FRONT (靠右行驶/主辅路分岔，非右转，按直行灯匹配)
      case 9: // STRAIGHT
        return 2;
      case 3: // RIGHT
      case 7: // RIGHT_BACK
        return 3;
      case 8:  // LEFT_TURN_AROUND
      case 19: // RIGHT_TURN_AROUND
        return 4;
      default:
        return 0;
    }
  }

  /** Bitmask of traffic-light directions (bit0=left(1), bit1=straight(2), bit2=right(3), bit3=u-turn(4)) for wire code. */
  private static lanePilotMaskForWireCode(wireCode: number): number {
    switch (wireCode) {
      case 0:  // AHEAD
      case 13: // LEFT_IN_AHEAD
        return 2; // straight
      case 1:  // LEFT
        return 1; // left
      case 3:  // RIGHT
        return 4; // right
      case 5:  // LU_TURN
      case 8:  // RU_TURN
        return 8; // u-turn
      case 2:  // AHEAD_LEFT
        return 1 | 2;
      case 4:  // AHEAD_RIGHT
        return 2 | 4;
      case 6:  // LEFT_RIGHT
        return 1 | 4;
      case 7:  // AHEAD_LEFT_RIGHT
        return 1 | 2 | 4;
      case 9:  // AHEAD_LU_TURN
        return 2 | 8;
      case 10: // AHEAD_RU_TURN
        return 2 | 8;
      case 11: // LEFT_LU_TURN
      case 14: // LEFT_IN_LEFT_LU_TURN
      case 20: // LEFT_LU_TURN_EX
        return 1 | 8;
      case 12: // RIGHT_RU_TURN
      case 17: // RIGHT_RU_TURN_EX
        return 4 | 8;
      case 16: // AHEAD_LEFT_LU_TURN
        return 1 | 2 | 8;
      case 18: // LEFT_RU_TURN
        return 1 | 4 | 8;
      case 19: // AHEAD_RIGHT_RU_TURN
        return 2 | 4 | 8;
      default:
        return 0;
    }
  }

  private static singleDirectionFromBitmask(mask: number): number {
    if (mask === 1) return 1;
    if (mask === 2) return 2;
    if (mask === 4) return 3;
    if (mask === 8) return 4;
    return 0;
  }

  /** Derive exact recommended traffic-light direction (1..4, or 0 if unavailable/ambiguous) from AMap frontLane. */
  static resolveLanePilotDirection(frontLane: Int32Array | number[], fallbackDir: number): number {
    SdkRelay.buildLaneMap();
    let intersection: number = 0x0F;
    let union: number = 0;
    for (let i = 0; i < frontLane.length && i < MAX_LANES; i++) {
      const raw: number = frontLane[i];
      if (SdkRelay.isNullLaneAction(raw)) continue;
      const wireCode: number = SdkRelay.toWireLaneCode(raw);
      if (wireCode < 0) continue;
      const mask: number = SdkRelay.lanePilotMaskForWireCode(wireCode);
      if (mask === 0) continue;
      intersection &= mask;
      union |= mask;
    }
    if (union === 0) return 0;
    const singleIntersection: number = SdkRelay.singleDirectionFromBitmask(intersection);
    if (singleIntersection > 0) return singleIntersection;
    const singleUnion: number = SdkRelay.singleDirectionFromBitmask(union);
    if (singleUnion > 0) return singleUnion;
    const fallbackBit: number = fallbackDir >= 1 && fallbackDir <= 4 ? (1 << (fallbackDir - 1)) : 0;
    if (fallbackBit !== 0 && (intersection & fallbackBit) !== 0) return fallbackDir;
    if (fallbackBit !== 0 && (union & fallbackBit) !== 0) return fallbackDir;
    // Compound left+u-turn lane with no maneuver icon defaults to left; right+u-turn defaults to right.
    if (intersection === (1 | 8)) return 1;
    if (intersection === (4 | 8)) return 3;
    return 0;
  }

  private listener: SdkListener | null = null;

  private static describeFacilityType(type: number): string {
    switch (type) {
      case 4: return '测速拍照';
      case 5: return '违章拍照';
      case 12:
      case 19:
      case 20: return '铁路道口';
      case 14: return '事故易发';
      case 18: return '前方学校';
      case 22:
      case 23:
      case 24:
      case 25: return '急弯路段';
      case 28: return '监控拍照';
      case 29: return '专用道拍照';
      case 58: return '前方隧道';
      case 92: return '闯红灯拍照';
      case 93: return '应急车道拍照';
      case 101: return '车道违章拍照';
      case 102: return '超速违章拍照';
      default: return '道路设施';
    }
  }

  private static isSpeedCameraType(type: number): boolean {
    if (!Number.isFinite(type)) return false;
    try {
      if (type === CameraType.SPEED || type === CameraType.FLOWSPEED ||
        type === CameraType.INTERVALVELOCITYSTART || type === CameraType.INTERVALVELOCITYEND) {
        return true;
      }
    } catch (_) {
      // Fallback numeric values in host unit-test VMs that omit CameraType mock.
    }
    return type === 0 || type === 8 || type === 9 || type === 10;
  }

  private static isSpeedCameraInfo(cam: IAMapNaviCameraInfo): boolean {
    const rawSpd: number = cam.cameraSpeed;
    if (Number.isFinite(rawSpd) && rawSpd >= 1 && rawSpd <= 200) {
      return true;
    }
    return SdkRelay.isSpeedCameraType(cam.cameraType);
  }

  private static isCruiseSpeedCamera(item: IAMapNaviTrafficFacilityInfo): boolean {
    if (Number.isFinite(item.limitSpeed) && item.limitSpeed >= 1 && item.limitSpeed <= 200) {
      return true;
    }
    return item.type === 4 || item.type === 102;
  }

  private static passAwareCameraTtlMs(distMeters: number, speedKph: number, maxTtlMs: number = 4000): number {
    if (Number.isFinite(speedKph) && speedKph > 5 && Number.isFinite(distMeters) && distMeters > 0) {
      const etaMs: number = Math.round((distMeters / (speedKph / 3.6)) * 1000);
      return Math.max(700, Math.min(maxTtlMs, etaMs));
    }
    return maxTtlMs;
  }

  private clearNavCamera(): void {
    this.camCount = 0;
    this.camDist = -1;
    this.camLimit = -1;
    this.camLimitDist = -1;
    this.navCamUntilMs = 0;
    this.navCamLat = 0;
    this.navCamLon = 0;
    this.navCamMinDist = -1;
  }

  private clearCruiseCamera(): void {
    this.cruiseCamDist = -1;
    this.cruiseCamUntilMs = 0;
    this.cruiseCamLat = 0;
    this.cruiseCamLon = 0;
    this.cruiseCamMinDist = -1;
  }

  private checkCameraPassed(lat: number, lon: number, now: number): void {
    if (this.mode === 'cruise') {
      if (this.cruiseCamDist > 0 && now < this.cruiseCamUntilMs &&
        this.validPoint(this.cruiseCamLat, this.cruiseCamLon)) {
        const dGeo: number = SdkRelay.distMeters(lat, lon, this.cruiseCamLat, this.cruiseCamLon);
        if (this.cruiseCamMinDist < 0 || dGeo < this.cruiseCamMinDist) {
          this.cruiseCamMinDist = dGeo;
        }
        if (dGeo <= 20 || (this.cruiseCamMinDist <= 80 && dGeo > this.cruiseCamMinDist + 20)) {
          this.clearCruiseCamera();
        }
      }
      return;
    }
    if (this.camCount > 0 && now < this.navCamUntilMs &&
      this.validPoint(this.navCamLat, this.navCamLon)) {
      const dGeo: number = SdkRelay.distMeters(lat, lon, this.navCamLat, this.navCamLon);
      if (this.navCamMinDist < 0 || dGeo < this.navCamMinDist) {
        this.navCamMinDist = dGeo;
      }
      if (dGeo <= 20 || (this.navCamMinDist <= 80 && dGeo > this.navCamMinDist + 20)) {
        this.clearNavCamera();
      }
    }
  }

  private updateCruiseFacilityAlert(infos: IAMapNaviTrafficFacilityInfo[] | null | undefined, cameraOnly: boolean): void {
    if (!this.running || this.mode !== 'cruise') return;
    const now: number = monotonicMs();
    if (!infos || infos.length === 0) {
      if (cameraOnly && this.cruiseCamDist > 0) {
        this.clearCruiseCamera();
        this.cruiseUpdateListener?.();
      }
      return;
    }
    let best: IAMapNaviTrafficFacilityInfo | null = null;
    let bestSpeedCam: IAMapNaviTrafficFacilityInfo | null = null;
    for (let i = 0; i < infos.length; i++) {
      const item: IAMapNaviTrafficFacilityInfo | null | undefined = infos[i];
      if (!item || !Number.isFinite(item.distance) || item.distance < 0 || item.distance > 3000) continue;
      if (best === null || item.distance < best.distance) {
        best = item;
      }
      if (item.distance > 0 && item.distance <= 500 && SdkRelay.isCruiseSpeedCamera(item)) {
        if (bestSpeedCam === null || item.distance < bestSpeedCam.distance) {
          bestSpeedCam = item;
        }
      }
    }
    const hadCruiseCam: boolean = this.cruiseCamDist > 0;
    if (bestSpeedCam !== null && now >= 0) {
      const dist: number = Math.round(bestSpeedCam.distance);
      const speedKph: number = this.amapCruiseSpeedTenths >= 0 && now < this.amapCruiseSpeedUntilMs ?
        this.amapCruiseSpeedTenths / 10 : this.speedKmh;
      const lat: number = Number.isFinite(bestSpeedCam.lat) ? bestSpeedCam.lat : 0;
      const lon: number = Number.isFinite(bestSpeedCam.lon) ? bestSpeedCam.lon : 0;
      const sameCoord: boolean = this.validPoint(lat, lon) && this.validPoint(this.cruiseCamLat, this.cruiseCamLon) &&
        SdkRelay.distMeters(lat, lon, this.cruiseCamLat, this.cruiseCamLon) <= 30;
      this.cruiseCamDist = dist;
      this.cruiseCamUntilMs = now + SdkRelay.passAwareCameraTtlMs(dist, speedKph, 4000);
      if (this.validPoint(lat, lon)) {
        this.cruiseCamLat = lat;
        this.cruiseCamLon = lon;
        this.cruiseCamMinDist = sameCoord ? this.cruiseCamMinDist : -1;
      } else {
        this.cruiseCamLat = 0;
        this.cruiseCamLon = 0;
        this.cruiseCamMinDist = -1;
      }
      this.cruiseUpdateListener?.();
    } else if (cameraOnly && hadCruiseCam) {
      this.clearCruiseCamera();
      this.cruiseUpdateListener?.();
    }
    if (best === null) return;
    const rawLabel: string = SdkRelay.describeFacilityType(best.type);
    const label: string = cameraOnly && rawLabel === '道路设施' ? '电子眼' : rawLabel;
    let text: string = '前方 ' + this.formatDistance(best.distance) + ' · ' + label;
    if (Number.isFinite(best.limitSpeed) && best.limitSpeed >= 1 && best.limitSpeed <= 200) {
      text += '（限速 ' + Math.round(best.limitSpeed) + '）';
    }
    this.cruiseAlertText = text;
    this.cruiseAlertUntilMs = now >= 0 ? now + CRUISE_ALERT_TTL_MS : 0;
    this.cruiseAlertListener?.(this.getCruiseAlert(now), this.getCruiseCongestion(now));
  }

  private updateCruiseCongestion(info: IAimLessModeCongestionInfo | null | undefined): void {
    if (!this.running || this.mode !== 'cruise') return;
    const now: number = monotonicMs();
    if (!info) {
      this.cruiseCongestionText = '';
      this.cruiseCongestionUntilMs = 0;
      this.cruiseAlertListener?.(this.getCruiseAlert(now), '');
      return;
    }
    const length: number = info.length;
    const etaTime: number = info.etaTime;
    const hasLength: boolean = Number.isFinite(length) && length > 0;
    const hasEta: boolean = Number.isFinite(etaTime) && etaTime > 0;
    if (!hasLength && !hasEta) {
      this.cruiseCongestionText = '';
      this.cruiseCongestionUntilMs = 0;
      this.cruiseAlertListener?.(this.getCruiseAlert(now), '');
      return;
    }
    const road: string = info.roadName && info.roadName.trim().length > 0 ? info.roadName.trim() : '前方路段';
    const parts: string[] = [road + '拥堵'];
    if (hasLength) parts.push(this.formatDistance(length));
    if (hasEta) parts.push('约 ' + Math.max(1, Math.ceil(etaTime / 60)) + ' 分钟');
    this.cruiseCongestionText = parts.join(' · ');
    this.cruiseCongestionUntilMs = now >= 0 ? now + CRUISE_CONGESTION_TTL_MS : 0;
    this.cruiseAlertListener?.(this.getCruiseAlert(now), this.getCruiseCongestion(now));
  }

  private clearCruiseData(): void {
    this.amapCruiseSpeedTenths = -1;
    this.amapCruiseSpeedUntilMs = 0;
    this.clearCruiseCamera();
    this.cruiseAlertText = '';
    this.cruiseAlertUntilMs = 0;
    this.cruiseCongestionText = '';
    this.cruiseCongestionUntilMs = 0;
    this.cruiseAlertListener?.('', '');
  }

  /** 自由巡航监听器：接入高德电子眼、道路设施与前方拥堵提醒（绝不把前方设施限速写入当前路段 cr_lim） */
  private cruise: IAimlessModeListener = {
    onUpdateTrafficFacility: (infos: IAMapNaviTrafficFacilityInfo[]) => {
      for (let i = 0; i < infos.length; i++) {
        const f: IAMapNaviTrafficFacilityInfo = infos[i];
        console.info('[CRUISE] 设施 type=' + f.type + ' dist=' + f.distance +
          ' limit=' + f.limitSpeed + ' lat=' + f.lat + ' lon=' + f.lon);
        // A facility/camera ahead is not the current road's speed limit.
        // Never renew the independent cruise road-limit lease from it.
      }
      this.updateCruiseFacilityAlert(infos, false);
    },
    onUpdateAimlessModeElecCameraInfo: (cameraInfo: IAMapNaviTrafficFacilityInfo[]) => {
      console.info('[CRUISE] 电子眼 ' + cameraInfo.length + ' 个');
      for (let i = 0; i < cameraInfo.length; i++) {
        const f: IAMapNaviTrafficFacilityInfo = cameraInfo[i];
        console.info('[CRUISE] 眼 type=' + f.type + ' dist=' + f.distance + ' limit=' + f.limitSpeed);
      }
      this.updateCruiseFacilityAlert(cameraInfo, true);
    },
    updateAimlessModeStatistics: (stat: AimLessModeStat) => {
      console.info('[CRUISE] 统计 里程=' + stat.totalLength + ' 拥堵=' + stat.totalTrafficLength);
    },
    updateAimlessModeCongestionInfo: (info: IAimLessModeCongestionInfo) => {
      console.info('[CRUISE] 拥堵信息回调');
      this.updateCruiseCongestion(info);
    }
  };

  constructor(ctx: common.UIAbilityContext, ble: BleClient) {
    this.ctx = ctx;
    this.ble = ble;
    SdkRelay.buildLaneMap();
  }

  setStateListener(cb: (text: string) => void): void {
    this.stateCb = cb;
  }

  setNavigationFailureListener(cb: () => void): void {
    this.navigationFailureCb = cb;
  }

  setDestinationStartedListener(cb: (place: DestinationCandidate) => void): void {
    this.destinationStartedCb = cb;
  }

  setRouteMapListener(cb: (points: NaviLatLng[]) => void): void {
    this.routeMapListener = cb;
    cb(this.routePoints);
  }

  setRouteSegmentsListener(cb: (segments: RouteTrafficSegment[]) => void): void {
    this.routeSegmentsListener = cb;
    cb(this.routeSegments);
  }

  setRoutePreviewListener(cb: (state: RoutePreviewState) => void): void {
    this.routePreviewListener = cb;
    cb(this.previewState);
  }

  getLastKnownOrigin(): NaviLatLng | null {
    return this.lastKnownOrigin;
  }

  setMapPositionListener(cb: (position: NaviLatLng | null, bearing: number) => void): void {
    this.mapPositionListener = cb;
    cb(this.mapPosition, this.mapBearing);
  }

  setMapGuidanceListener(cb: (summary: string) => void): void {
    this.mapGuidanceListener = cb;
    cb(this.mapGuidance);
  }

  setMapSpeedLimitListener(cb: (speedKmh: number) => void): void {
    this.mapSpeedLimitListener = cb;
    cb(this.limitKmh);
  }

  setNavTextListener(cb: (road: string, nextRoad: string, active: boolean) => void): void {
    this.navTextListener = cb;
  }

  setCruiseUpdateListener(cb: () => void): void {
    this.cruiseUpdateListener = cb;
  }

  setCruiseAlertListener(cb: (alert: string, congestion: string) => void): void {
    this.cruiseAlertListener = cb;
    const now: number = monotonicMs();
    cb(this.getCruiseAlert(now), this.getCruiseCongestion(now));
  }

  setPilotDirectionHintListener(cb: (() => void) | null): void {
    this.pilotDirectionHintListener = cb;
  }

  setRouteSyncListener(cb: ((points: RouteSyncCoord[], active: boolean, reason: string) => void) | null): void {
    this.routeSyncListener = cb;
  }

  getPilotDirectionHint(fallbackSpeedKmh: number = -1): PilotDirectionHint {
    const navigating: boolean = this.running && this.mode === 'navigation' &&
      !this.offRouteActive && !this.reroutingInFlight;
    if (!navigating) {
      return { navigating: false, laneDirection: 0, maneuverDirection: 0, nextMeters: -1 };
    }
    const now: number = monotonicMs();
    const liveSpeed: number = now >= 0 && now < this.speedUntilMs && this.speedKmh >= 0 ?
      this.speedKmh : fallbackSpeedKmh;
    const stationary: boolean = Number.isFinite(liveSpeed) && liveSpeed >= 0 && liveSpeed < 8;
    const staleWindowMs: number = stationary ? STATIONARY_GUIDANCE_HINT_STALE_MS : GUIDANCE_HINT_STALE_MS;
    if (now >= 0 && this.health.lastGuidanceMs >= 0 && now - this.health.lastGuidanceMs > staleWindowMs) {
      return { navigating: false, laneDirection: 0, maneuverDirection: 0, nextMeters: -1 };
    }
    const upcoming: UpcomingRouteLight[] = this.getUpcomingRouteLights();
    const hint: PilotDirectionHint = {
      navigating: true,
      laneDirection: this.lanePilotDir,
      maneuverDirection: SdkRelay.maneuverToPilotDirection(this.lastNavIcon),
      nextMeters: this.lastSegRemainDis
    };
    if (upcoming.length > 0) {
      hint.upcomingLights = upcoming;
    }
    return hint;
  }

  getRouteLightNodeCount(): number {
    return this.routeLightNodes.length;
  }

  getCurrentRoadContext(): RoadLimitContext {
    return {
      roadName: this.currentRoadName,
      roadClass: this.currentRoadClass,
      roadType: this.currentRoadType
    };
  }

  updateFallbackSpeed(tenthsKph: number, observedMs: number): void {
    if (tenthsKph >= 0 && tenthsKph <= 2000 && Number.isFinite(observedMs) && observedMs >= 0) {
      this.fallbackSpeedKmh = Math.round(tenthsKph) / 10;
      this.fallbackSpeedUntilMs = observedMs + 3000;
    } else {
      this.fallbackSpeedKmh = -1;
      this.fallbackSpeedUntilMs = 0;
    }
  }

  private setExtraGpsMode(enable: boolean): void {
    if (this.extraGpsActive === enable) return;
    if (this.navi === null) {
      this.extraGpsActive = false;
      return;
    }
    try {
      this.navi.setIsUseExtraGPSData(enable);
      this.extraGpsActive = enable;
      hilog.info(0x0001, 'SdkRelay', 'extra_gps=%{public}d mode=%{public}s', enable ? 1 : 0, this.mode);
    } catch (_) {
      this.extraGpsActive = false;
    }
  }

  private convertWgsToGcj(lat: number, lon: number): NaviLatLng | null {
    if (!this.validPoint(lat, lon)) return null;
    try {
      const point = new CoordinateConverter(this.ctx).from(CoordType.GPS)
        .coord(new DPoint(lat, lon)).convert();
      if (point && this.validPoint(point.getLatitude(), point.getLongitude())) {
        return new NaviLatLng(point.getLatitude(), point.getLongitude());
      }
    } catch (_) {
      // Fall back cleanly if CoordinateConverter is unavailable.
    }
    return null;
  }

  /**
   * 接入系统 GNSS（未贴路真实卫星坐标与真实航向）：
   * 1. 绕过高德鸿蒙 SDK 11.2.1 InternalLocation 用手机罗盘覆盖 GPS 航向及后台限制的缺陷，
   *    以真实卫星坐标+真实行驶航向持续驱动高德导航引擎，避免偏航检测失效与路线卡死；
   * 2. 以未贴路真实 GCJ-02 坐标独立驱动偏航看门狗，彻底打破高德贴路坐标自循环盲区。
   */
  updateSystemGnss(fix: CruiseGpsFix): void {
    if (!this.validPoint(fix.latitude, fix.longitude)) return;
    if (!Number.isFinite(fix.accuracy) || fix.accuracy < 0 || fix.accuracy > 50) return;
    if (!Number.isFinite(fix.speedMps) || fix.speedMps < 0 || fix.speedMps > 200 / 3.6) return;
    const now: number = monotonicMs();
    if (now < 0) return;
    this.lastSystemGnssMs = now;
    this.updateFallbackSpeed(Math.round(fix.speedMps * 36), fix.observedMs);
    const hasDir: boolean = Number.isFinite(fix.direction) && fix.direction >= 0 && fix.direction <= 360;
    if (fix.speedMps >= 0.6 && hasDir) {
      this.lastMovingBearing = fix.direction % 360;
    }
    const gcj: NaviLatLng | null = this.convertWgsToGcj(fix.latitude, fix.longitude);
    if (gcj !== null) {
      this.lastSystemGcj = gcj;
      this.lastKnownOrigin = gcj;
    }
    if (!this.running || this.mode !== 'navigation' || this.navi === null) {
      return;
    }
    const heading: number = fix.speedMps >= 0.6 && hasDir ? (fix.direction % 360) :
      (this.lastMovingBearing >= 0 ? this.lastMovingBearing : (hasDir ? (fix.direction % 360) : -1));
    this.setExtraGpsMode(true);
    if (this.extraGpsActive) {
      try {
        const amapLoc: AMapLocation = {
          latitude: fix.latitude,
          longitude: fix.longitude,
          altitude: Number.isFinite(fix.altitude) ? fix.altitude : 0,
          accuracy: fix.accuracy,
          speed: fix.speedMps,
          timeStamp: Number.isFinite(fix.timeStamp) && fix.timeStamp > 0 ? fix.timeStamp : Date.now(),
          direction: heading >= 0 ? heading : 0,
          timeSinceBoot: Number.isFinite(fix.timeSinceBoot) ? fix.timeSinceBoot : 0,
          isOffset: false,
          provider: 'gps',
          bearing: heading >= 0 ? heading : undefined
        };
        this.navi.setExtraGPSData(1, amapLoc);
      } catch (_) {
        this.setExtraGpsMode(false);
      }
    }
    if (gcj !== null) {
      this.checkOffRoute(gcj.latitude, gcj.longitude, now, 'gnss');
    }
  }

  private static copyNavModel(src: NaviModel): NaviModel {
    const m = new NaviModel();
    m.navActive = src.navActive;
    m.arrived = src.arrived;
    m.navigationEnded = src.navigationEnded;
    m.arrivalEventMs = src.arrivalEventMs;
    m.amapConnected = src.amapConnected;
    m.road = src.road;
    m.nextRoad = src.nextRoad;
    m.remainMeters = src.remainMeters;
    m.totalMeters = src.totalMeters;
    m.trafficBar = src.trafficBar;
    m.remainSeconds = src.remainSeconds;
    m.eta = src.eta;
    m.speed = src.speed;
    m.nextMeters = src.nextMeters;
    m.act = src.act;
    m.lights = src.lights;
    m.tlSeconds = src.tlSeconds;
    m.tlStatus = src.tlStatus;
    m.speedLimit = src.speedLimit;
    m.speedLimitDist = src.speedLimitDist;
    m.camCount = src.camCount;
    m.camDist = src.camDist;
    m.laneArrows = src.laneArrows ? src.laneArrows.slice() : [];
    m.laneOpt = src.laneOpt ? src.laneOpt.slice() : [];
    m.laneRecDir = src.laneRecDir ? src.laneRecDir.slice() : [];
    m.laneCur = src.laneCur;
    m.msg = src.msg;
    return m;
  }

  /**
   * 导航静止/缓行时若高德 SDK 暂时静默超过 2 秒，沿用最新真实路线帧并叠加实时系统 GNSS 车速，
   * 避免接收端 30 秒超时或画面停留在停车前的旧车速（绝不伪造里程或转向变化）。
   */
  refreshNavigationKeepalive(fallbackSpeedKmh: number = -1): boolean {
    const now: number = monotonicMs();
    if (now >= 0 && this.running && this.mode === 'navigation') {
      if (this.extraGpsActive && this.lastSystemGnssMs >= 0 && now - this.lastSystemGnssMs > EXTRA_GPS_SILENCE_MS) {
        this.setExtraGpsMode(false);
      }
      this.checkPendingRerouteTimeout(now);
    }
    if (!this.running || this.mode !== 'navigation' || this.reroutingInFlight || this.lastNavModel === null) {
      return false;
    }
    if (now < 0 || (this.lastPushMs >= 0 && now - this.lastPushMs < NAV_KEEPALIVE_GAP_MS)) {
      return false;
    }
    const m: NaviModel = SdkRelay.copyNavModel(this.lastNavModel);
    const freshAmapSpeed: number = now < this.speedUntilMs && this.speedKmh >= 0 ? this.speedKmh : -1;
    const freshFallback: number = now < this.fallbackSpeedUntilMs && this.fallbackSpeedKmh >= 0 ?
      this.fallbackSpeedKmh : -1;
    const validFallback: number = Number.isFinite(fallbackSpeedKmh) && fallbackSpeedKmh >= 0 && fallbackSpeedKmh <= 200 ?
      Math.round(fallbackSpeedKmh * 10) / 10 : freshFallback;
    m.speed = freshAmapSpeed >= 0 ? freshAmapSpeed : validFallback;
    m.trafficBar = this.routeTrafficBar;
    m.totalMeters = this.routeTotalMeters;
    m.speedLimit = this.limitKmh >= 1 && this.limitKmh <= 200 ? this.limitKmh : -1;
    if (this.laneCount > 0 && this.laneArrows.length > 0) {
      m.laneArrows = this.laneArrows.slice();
      m.laneOpt = this.laneOpt.slice();
      m.laneRecDir = this.laneRec.slice();
      m.laneCur = -1;
    } else {
      m.laneArrows = [];
      m.laneOpt = [];
      m.laneRecDir = [];
      m.laneCur = -1;
    }
    if (this.camCount > 0 && this.camDist > 0 && this.camDist <= 500 && now < this.navCamUntilMs) {
      m.camCount = this.camCount;
      m.camDist = this.camDist;
    } else {
      m.camCount = 0;
      m.camDist = -1;
    }
    this.lastPushMs = now;
    this.ble.push(m);
    return true;
  }

  private notifyPilotDirectionHintIfChanged(): void {
    const hint: PilotDirectionHint = this.getPilotDirectionHint();
    const distBucket: number = hint.nextMeters < 0 ? -1 : (hint.nextMeters <= 320 ? Math.floor(hint.nextMeters / 40) : 9);
    const up0: UpcomingRouteLight | undefined = hint.upcomingLights !== undefined && hint.upcomingLights.length > 0 ?
      hint.upcomingLights[0] : undefined;
    const upSig: string = up0 !== undefined ?
      (up0.turnDirection + '@' + Math.floor(up0.distAlongRouteM / 60)) : 'none';
    const sig: string = (hint.navigating ? '1' : '0') + ':' + hint.laneDirection + ':' +
      hint.maneuverDirection + ':' + distBucket + ':' + upSig;
    if (sig !== this.lastPilotHintSig) {
      this.lastPilotHintSig = sig;
      this.pilotDirectionHintListener?.();
    }
  }

  private setRoadLimit(speedKmh: number): void {
    if (this.limitKmh === speedKmh) return;
    this.limitKmh = speedKmh;
    this.mapSpeedLimitListener?.(speedKmh);
  }

  private clearRoadLimit(): void {
    this.limitObservedMs = this.limitUntilMs = 0;
    this.setRoadLimit(-1);
  }

  private clearMapRoute(): void {
    this.routePoints = [];
    this.routeSegments = [];
    this.routePointsSig = '';
    this.routeSegmentsSig = '';
    this.routeTrafficBar = '';
    this.routeTotalMeters = -1;
    this.tripCompletedMeters = 0;
    this.segmentBaseTotalMeters = -1;
    this.lastKnownRemainMeters = -1;
    this.cachedPathSteps = [];
    this.routeLightNodes = [];
    this.stepEndDistances = [];
    this.routePointsCumDist = [];
    this.lastRouteSyncDistM = 0;
    this.currentRoadName = '';
    this.currentRoadClass = -1;
    this.currentRoadType = -1;
    this.lastNavModel = null;
    this.mapPosition = null;
    this.mapBearing = 0;
    this.mapGuidance = '';
    this.routeSegmentsListener?.(this.routeSegments);
    this.routeMapListener?.(this.routePoints);
    this.mapPositionListener?.(null, 0);
    this.mapGuidanceListener?.('');
  }

  private appendRouteCoords(points: NaviLatLng[], coords: ArrayList<NaviLatLng> | null): void {
    if (!coords) return;
    for (let i = 0; i < coords.length; i++) {
      const p = coords[i];
      if (!p || !this.validPoint(p.latitude, p.longitude)) continue;
      const prev = points[points.length - 1];
      if (!prev || prev.latitude !== p.latitude || prev.longitude !== p.longitude) {
        points.push(new NaviLatLng(p.latitude, p.longitude));
      }
    }
  }

  private extractPathPoints(path: AMapNaviPath): NaviLatLng[] {
    const points: NaviLatLng[] = [];
    try {
      this.appendRouteCoords(points, path.getCoordList());
      if (points.length < 2) {
        points.length = 0;
        const steps: ArrayList<AMapNaviStep> | null = path.getSteps();
        if (steps !== null) {
          for (let i = 0; i < steps.length; i++) {
            this.appendRouteCoords(points, steps[i].getCoords());
          }
        }
      }
    } catch (_) {
      points.length = 0;
    }
    return points.length >= 2 ? points : [];
  }

  private extractPathTraffic(path: AMapNaviPath, points: NaviLatLng[], allowEngineFallback: boolean = false,
    completedPrefixMeters: number = 0): [RouteTrafficSummary, RouteTrafficSegment[], string] {
    const rawSlices: RouteTrafficSlice[] = [];
    const linkSegments: RouteTrafficSegment[] = [];
    const readStatusList = (statuses: ArrayList<AMapTrafficStatus> | null): void => {
      if (statuses === null || statuses.length <= 0) return;
      for (let i = 0; i < statuses.length; i++) {
        const item: AMapTrafficStatus = statuses[i];
        const len: number = item.getLength();
        if (!Number.isFinite(len) || len <= 0) continue;
        let fine: number = 0;
        try { fine = item.getTrafficFineStatus(); } catch (_) { fine = 0; }
        const st: number = normalizeTrafficStatus(item.getStatus(), fine);
        rawSlices.push({ status: st, lengthMeters: len, ratio: 0 });
      }
    };
    try {
      readStatusList(path.getTrafficStatuses());
    } catch (_) { /* SDK path may omit getTrafficStatuses in test doubles. */ }
    if (allowEngineFallback && rawSlices.length === 0 && this.navi !== null) {
      try {
        let queryDist: number = 0;
        try {
          const pathLen: number = path.getAllLength();
          if (Number.isFinite(pathLen) && pathLen > 0) queryDist = Math.round(pathLen);
        } catch (_) { queryDist = 0; }
        if (queryDist > 0) {
          readStatusList(this.navi.getTrafficStatuses(0, queryDist));
        }
      } catch (_) { /* Engine getTrafficStatuses fallback is optional. */ }
    }

    try {
      const steps: ArrayList<AMapNaviStep> | null = path.getSteps();
      if (steps !== null) {
        const collectSlicesFromLinks: boolean = rawSlices.length === 0;
        for (let s = 0; s < steps.length; s++) {
          const links: ArrayList<AMapNaviLink> | null = steps[s].getLinks();
          if (links === null) continue;
          for (let l = 0; l < links.length; l++) {
            const link: AMapNaviLink = links[l];
            let fine: number = 0;
            try { fine = link.getTrafficFineStatus(); } catch (_) { fine = 0; }
            const st: number = normalizeTrafficStatus(link.getTrafficStatus(), fine);
            if (collectSlicesFromLinks) {
              const linkLen: number = link.getLength();
              if (Number.isFinite(linkLen) && linkLen > 0) {
                rawSlices.push({ status: st, lengthMeters: linkLen, ratio: 0 });
              }
            }
            const linkCoords: NaviLatLng[] = [];
            this.appendRouteCoords(linkCoords, link.getCoords());
            if (linkCoords.length >= 2) {
              const prevSeg: RouteTrafficSegment | undefined =
                linkSegments.length > 0 ? linkSegments[linkSegments.length - 1] : undefined;
              if (prevSeg && prevSeg.status === st) {
                for (let k = 0; k < linkCoords.length; k++) {
                  const pt: NaviLatLng = linkCoords[k];
                  const last: NaviLatLng = prevSeg.points[prevSeg.points.length - 1];
                  if (last.latitude !== pt.latitude || last.longitude !== pt.longitude) {
                    prevSeg.points.push(pt);
                  }
                }
              } else {
                const segPts: NaviLatLng[] = [];
                if (prevSeg && prevSeg.points.length > 0) {
                  const joinPt: NaviLatLng = prevSeg.points[prevSeg.points.length - 1];
                  if (joinPt.latitude !== linkCoords[0].latitude || joinPt.longitude !== linkCoords[0].longitude) {
                    segPts.push(joinPt);
                  }
                }
                for (let k = 0; k < linkCoords.length; k++) segPts.push(linkCoords[k]);
                if (segPts.length >= 2) {
                  linkSegments.push({ status: st, points: segPts });
                }
              }
            }
          }
        }
      }
    } catch (_) { /* Fallback cleanly when links are unavailable. */ }

    const summary: RouteTrafficSummary = summarizeRouteTraffic(rawSlices);
    let barSlices: RouteTrafficSlice[] = rawSlices;
    if (completedPrefixMeters > 0 && rawSlices.length > 0) {
      const prefixSlice: RouteTrafficSlice = { status: 0, lengthMeters: completedPrefixMeters, ratio: 0 };
      barSlices = [prefixSlice].concat(rawSlices);
    }
    const trafficBar: string = encodeRouteTrafficBar(barSlices);
    const hasKnownLinkStatus: boolean = linkSegments.some((seg: RouteTrafficSegment): boolean => seg.status !== 0);
    const segments: RouteTrafficSegment[] = hasKnownLinkStatus ? linkSegments :
      (rawSlices.length > 0 ? buildRouteTrafficSegments(points, rawSlices) : []);
    return [summary, segments, trafficBar];
  }

  private buildRouteCandidate(path: AMapNaviPath, index: number, routeId: number = ROUTE_ID_BASE + index): RouteCandidateInfo {
    let dist: number = -1;
    let dur: number = -1;
    let lightCount: number = -1;
    let tollCost: number = 0;
    let rawLabel: string = '';
    try {
      const len: number = path.getAllLength();
      if (Number.isFinite(len) && len > 0) dist = Math.round(len);
    } catch (_) { }
    try {
      const tm: number = path.getAllTime();
      if (Number.isFinite(tm) && tm > 0) dur = Math.round(tm);
    } catch (_) { }
    try {
      const lc: number = path.getTrafficLightCount();
      if (Number.isFinite(lc) && lc >= 0) lightCount = Math.round(lc);
    } catch (_) { }
    if (lightCount < 0) {
      try {
        const list = path.getLightList();
        if (list !== null) lightCount = list.length;
      } catch (_) { }
    }
    try {
      const toll: number = path.getTollCost();
      if (Number.isFinite(toll) && toll > 0) tollCost = Math.round(toll);
    } catch (_) { }
    try {
      const lb: string | null = path.getLabels();
      if (lb && lb.trim().length > 0) {
        const first: string = lb.split(',')[0].trim();
        if (first.length > 0) rawLabel = first;
      }
    } catch (_) { }
    const points: NaviLatLng[] = this.extractPathPoints(path);
    const trafficTuple: [RouteTrafficSummary, RouteTrafficSegment[], string] = this.extractPathTraffic(path, points);
    return {
      index: index,
      routeId: routeId,
      label: rawLabel.length > 0 ? rawLabel : (index === 0 ? '推荐方案' : '备选方案 ' + (index + 1)),
      distanceMeters: dist,
      distanceText: dist > 0 ? formatBriefDistance(dist) : '--',
      durationSeconds: dur,
      durationText: formatDuration(dur),
      lightCount: lightCount,
      tollCost: tollCost,
      traffic: trafficTuple[0],
      points: points,
      segments: trafficTuple[1]
    };
  }

  private extractEngineCandidates(): [RouteCandidateInfo[], number] {
    const entries: EnginePathEntry[] = [];
    if (this.navi !== null) {
      try {
        const paths: HashMap<number, AMapNaviPath> | null = this.navi.getNaviPaths();
        if (paths !== null && paths !== undefined) {
          paths.forEach((value?: AMapNaviPath, key?: number): void => {
            if (value !== undefined && value !== null && key !== undefined && Number.isFinite(key)) {
              entries.push({ routeId: Math.floor(key), path: value });
            }
          });
        }
      } catch (_) { /* Fall back to getNaviPath() when getNaviPaths() is unavailable. */ }
      entries.sort((a: EnginePathEntry, b: EnginePathEntry): number => a.routeId - b.routeId);
      if (entries.length === 0) {
        let single: AMapNaviPath | null = null;
        try { single = this.navi.getNaviPath(); } catch (_) { single = null; }
        if (single !== null) {
          entries.push({ routeId: ROUTE_ID_BASE, path: single });
        }
      }
    }
    const limited: EnginePathEntry[] = entries.slice(0, MAX_ROUTE_CANDIDATES);
    const candidates: RouteCandidateInfo[] = [];
    let mainPath: AMapNaviPath | null = null;
    try { mainPath = this.navi?.getNaviPath() ?? null; } catch (_) { mainPath = null; }
    let selectedIndex: number = 0;
    for (let i = 0; i < limited.length; i++) {
      const item: EnginePathEntry = limited[i];
      candidates.push(this.buildRouteCandidate(item.path, i, item.routeId));
      if (mainPath !== null && item.path === mainPath) {
        selectedIndex = i;
      }
    }
    return [candidates, selectedIndex];
  }

  private extractGroupCandidates(group: AMapNaviPathGroup): [RouteCandidateInfo[], number] {
    const candidates: RouteCandidateInfo[] = [];
    let count: number = 0;
    try {
      const rawCount: number = group.getPathCount();
      if (Number.isFinite(rawCount) && rawCount > 0) {
        count = Math.min(MAX_ROUTE_CANDIDATES, Math.floor(rawCount));
      }
    } catch (_) { count = 0; }

    for (let i = 0; i < count; i++) {
      let path: AMapNaviPath | null = null;
      try { path = group.getPath(i); } catch (_) { path = null; }
      if (path === null) {
        try { path = group.getPath(ROUTE_ID_BASE + i); } catch (_) { path = null; }
      }
      if (path !== null) {
        candidates.push(this.buildRouteCandidate(path, candidates.length));
      }
    }
    if (candidates.length === 0) {
      let mainPath: AMapNaviPath | null = null;
      try { mainPath = group.getMainPath(); } catch (_) { mainPath = null; }
      if (mainPath !== null) {
        candidates.push(this.buildRouteCandidate(mainPath, 0));
      }
    }
    let selectedIndex: number = 0;
    try {
      const rawMain: number = group.getMainPathIndex();
      if (Number.isFinite(rawMain)) {
        const normalized: number = rawMain >= ROUTE_ID_BASE ? rawMain - ROUTE_ID_BASE : rawMain;
        if (normalized >= 0 && normalized < candidates.length) {
          selectedIndex = normalized;
        }
      }
    } catch (_) { selectedIndex = 0; }
    return [candidates, selectedIndex];
  }

  private static pointsSignature(points: NaviLatLng[]): string {
    const n: number = points.length;
    if (n === 0) return '';
    const first: NaviLatLng = points[0];
    const mid: NaviLatLng = points[n >> 1];
    const last: NaviLatLng = points[n - 1];
    return n + ':' + first.latitude.toFixed(5) + ',' + first.longitude.toFixed(5) + '|' +
      mid.latitude.toFixed(5) + ',' + mid.longitude.toFixed(5) + '|' +
      last.latitude.toFixed(5) + ',' + last.longitude.toFixed(5);
  }

  private static segmentsSignature(segments: RouteTrafficSegment[]): string {
    if (segments.length === 0) return '';
    const parts: string[] = [];
    for (let i = 0; i < segments.length; i++) {
      const s: RouteTrafficSegment = segments[i];
      const p0: NaviLatLng | undefined = s.points[0];
      parts.push(s.status + ':' + s.points.length + ':' + (p0 ? p0.latitude.toFixed(4) : ''));
    }
    return parts.join('|');
  }

  private updateMapRoute(group: AMapNaviPathGroup | null = null, completedPrefixMeters: number = 0,
    commitTotalMeters: boolean = true): number {
    if (!this.running || (this.mode !== 'navigation' && this.mode !== 'simulation')) return -1;
    let points: NaviLatLng[] = [];
    let segments: RouteTrafficSegment[] = [];
    let trafficBar: string = '';
    let totalLength: number = -1;
    const nextSteps: AMapNaviStep[] = [];
    try {
      const path: AMapNaviPath | null = group?.getMainPath() ?? this.navi?.getNaviPath() ?? null;
      if (path !== null) {
        try {
          const rawLength: number = path.getAllLength();
          if (Number.isFinite(rawLength) && rawLength > 0) {
            totalLength = Math.round(rawLength);
          }
        } catch (_) {
          // Test doubles or partial SDK paths may omit getAllLength().
        }
        try {
          const steps: ArrayList<AMapNaviStep> | null = path.getSteps();
          if (steps !== null) {
            for (let s = 0; s < steps.length; s++) {
              nextSteps.push(steps[s]);
            }
          }
        } catch (_) {
          nextSteps.length = 0;
        }
        points = this.extractPathPoints(path);
        const trafficTuple = this.extractPathTraffic(path, points, true, completedPrefixMeters);
        segments = trafficTuple[1];
        trafficBar = trafficTuple[2];
      }
    } catch (_) {
      // Route geometry is presentation data. A missing shape must not stop SDK guidance.
      points = [];
      segments = [];
      trafficBar = '';
      nextSteps.length = 0;
    }
    this.cachedPathSteps = nextSteps;
    if (commitTotalMeters && totalLength > 0) {
      if (completedPrefixMeters <= 0 && this.segmentBaseTotalMeters <= 0) {
        this.segmentBaseTotalMeters = totalLength;
        this.lastKnownRemainMeters = totalLength;
      }
      this.routeTotalMeters = completedPrefixMeters > 0 ? (completedPrefixMeters + totalLength) : totalLength;
    }
    const nextPoints: NaviLatLng[] = points.length >= 2 ? points : [];
    const nextPointsSig: string = SdkRelay.pointsSignature(nextPoints);
    const nextSegmentsSig: string = SdkRelay.segmentsSignature(segments);
    this.routeTrafficBar = trafficBar;
    if (nextSegmentsSig !== this.routeSegmentsSig || this.routeSegments.length === 0) {
      this.routeSegments = segments;
      this.routeSegmentsSig = nextSegmentsSig;
      this.routeSegmentsListener?.(this.routeSegments);
    }
    if (nextPointsSig !== this.routePointsSig || this.routePoints.length === 0) {
      this.routePoints = nextPoints;
      this.routePointsSig = nextPointsSig;
      this.routeMapListener?.(this.routePoints);
    }
    this.rebuildRouteLightNodes(nextSteps, this.routePoints, this.extractPathLightCoords(group));
    return totalLength;
  }

  private extractPathLightCoords(group: AMapNaviPathGroup | null = null): NaviLatLng[] {
    const out: NaviLatLng[] = [];
    try {
      const path: AMapNaviPath | null = group?.getMainPath() ?? this.navi?.getNaviPath() ?? null;
      const list = path !== null ? path.getLightList() : null;
      if (list !== null) {
        for (let i = 0; i < list.length; i++) {
          const p: NaviLatLng = list[i];
          if (p !== null && this.validPoint(p.latitude, p.longitude)) {
            out.push(p);
          }
        }
      }
    } catch (_) { /* Optional on partial test doubles. */ }
    return out;
  }

  static bearingDegrees(lat1: number, lon1: number, lat2: number, lon2: number): number {
    const cosLat: number = Math.cos(((lat1 + lat2) * 0.5) * Math.PI / 180);
    const dx: number = (lon2 - lon1) * 111320 * cosLat;
    const dy: number = (lat2 - lat1) * 111320;
    if (dx * dx + dy * dy < 0.25) return -1;
    const deg: number = Math.atan2(dx, dy) * 180 / Math.PI;
    return Math.round(((deg % 360) + 360) % 360) % 360;
  }

  static turnDirectionFromAngles(inAngle: number, outAngle: number): number {
    if (inAngle < 0 || outAngle < 0) return 2;
    const delta: number = ((outAngle - inAngle + 540) % 360) - 180;
    const absDelta: number = Math.abs(delta);
    if (absDelta >= 135) return 4;
    if (delta <= -38) return 1;
    if (delta >= 38) return 3;
    return 2;
  }

  private static buildCumDistances(points: NaviLatLng[]): number[] {
    const cum: number[] = [];
    if (points.length === 0) return cum;
    cum.push(0);
    let total: number = 0;
    for (let i = 1; i < points.length; i++) {
      total += SdkRelay.distMeters(points[i - 1].latitude, points[i - 1].longitude,
        points[i].latitude, points[i].longitude);
      cum.push(total);
    }
    return cum;
  }

  private static samplePointAtCumDist(points: NaviLatLng[], cum: number[], targetDist: number): NaviLatLng | null {
    if (points.length === 0 || cum.length !== points.length) return null;
    if (targetDist <= 0) return points[0];
    const lastIdx: number = points.length - 1;
    if (targetDist >= cum[lastIdx]) return points[lastIdx];
    for (let i = 1; i <= lastIdx; i++) {
      if (cum[i] >= targetDist) {
        const segLen: number = cum[i] - cum[i - 1];
        if (segLen <= 0.1) return points[i];
        const t: number = (targetDist - cum[i - 1]) / segLen;
        return new NaviLatLng(
          points[i - 1].latitude + (points[i].latitude - points[i - 1].latitude) * t,
          points[i - 1].longitude + (points[i].longitude - points[i - 1].longitude) * t
        );
      }
    }
    return points[lastIdx];
  }

  private static projectOntoPolylineDist(lat: number, lon: number, points: NaviLatLng[], cum: number[]): number {
    if (points.length < 2 || cum.length !== points.length) return -1;
    const cosLat: number = Math.cos(lat * Math.PI / 180);
    const mPerDegLat: number = 111320;
    const mPerDegLon: number = 111320 * cosLat;
    let bestSq: number = Number.POSITIVE_INFINITY;
    let bestDist: number = -1;
    for (let i = 0; i < points.length - 1; i++) {
      const a: NaviLatLng = points[i];
      const b: NaviLatLng = points[i + 1];
      const ax: number = (a.longitude - lon) * mPerDegLon;
      const ay: number = (a.latitude - lat) * mPerDegLat;
      const bx: number = (b.longitude - lon) * mPerDegLon;
      const by: number = (b.latitude - lat) * mPerDegLat;
      const dx: number = bx - ax;
      const dy: number = by - ay;
      const lenSq: number = dx * dx + dy * dy;
      let t: number = 0;
      if (lenSq > 1e-6) {
        t = -(ax * dx + ay * dy) / lenSq;
        if (t < 0) t = 0;
        else if (t > 1) t = 1;
      }
      const px: number = ax + t * dx;
      const py: number = ay + t * dy;
      const dSq: number = px * px + py * py;
      if (dSq < bestSq) {
        bestSq = dSq;
        bestDist = cum[i] + (cum[i + 1] - cum[i]) * t;
      }
    }
    return bestDist >= 0 ? Math.round(bestDist) : -1;
  }

  private rebuildRouteLightNodes(steps: AMapNaviStep[], points: NaviLatLng[], lightList: NaviLatLng[]): void {
    this.routePointsCumDist = SdkRelay.buildCumDistances(points);
    const stepEnds: number[] = [];
    const nodes: RouteTrafficLightNode[] = [];
    const totalGeomLen: number = this.routePointsCumDist.length > 0 ?
      this.routePointsCumDist[this.routePointsCumDist.length - 1] : 0;

    let cumStepM: number = 0;
    let foundLinkLevelLights: boolean = false;
    for (let s = 0; s < steps.length; s++) {
      const step: AMapNaviStep = steps[s];
      let stepLen: number = 0;
      try {
        const rawLen: number = step.getLength();
        if (Number.isFinite(rawLen) && rawLen > 0) stepLen = Math.round(rawLen);
      } catch (_) { stepLen = 0; }
      let stepIcon: number = -1;
      try {
        const rawIcon: number = step.getIconType();
        if (Number.isFinite(rawIcon)) stepIcon = Math.floor(rawIcon);
      } catch (_) { stepIcon = -1; }
      let links: ArrayList<AMapNaviLink> | null = null;
      try { links = step.getLinks(); } catch (_) { links = null; }
      let linksSum: number = 0;
      if (links !== null && links.length > 0) {
        for (let l = 0; l < links.length; l++) {
          let ll: number = 0;
          try {
            const rl: number = links[l].getLength();
            if (Number.isFinite(rl) && rl > 0) ll = Math.round(rl);
          } catch (_) { ll = 0; }
          linksSum += ll;
        }
      }
      const effectiveStepLen: number = stepLen > 0 ? stepLen : linksSum;
      const stepEndM: number = cumStepM + effectiveStepLen;
      stepEnds.push(stepEndM);

      if (links !== null && links.length > 0) {
        let linkCumM: number = cumStepM;
        for (let l = 0; l < links.length; l++) {
          const link: AMapNaviLink = links[l];
          let linkLen: number = 0;
          try {
            const rl: number = link.getLength();
            if (Number.isFinite(rl) && rl > 0) linkLen = Math.round(rl);
          } catch (_) { linkLen = 0; }
          linkCumM += linkLen;
          let hasLight: boolean = false;
          try { hasLight = link.getTrafficLights() === true; } catch (_) { hasLight = false; }
          if (!hasLight) continue;
          foundLinkLevelLights = true;
          const linkCoords: NaviLatLng[] = [];
          try { this.appendRouteCoords(linkCoords, link.getCoords()); } catch (_) { }
          let lightPt: NaviLatLng | null = linkCoords.length > 0 ? linkCoords[linkCoords.length - 1] : null;
          if (lightPt === null && points.length >= 2) {
            lightPt = SdkRelay.samplePointAtCumDist(points, this.routePointsCumDist, linkCumM);
          }
          if (lightPt === null) continue;
          const isStepEnd: boolean = (l === links.length - 1) || (stepEndM - linkCumM <= 45);
          const geomDist: number = points.length >= 2 ?
            SdkRelay.projectOntoPolylineDist(lightPt.latitude, lightPt.longitude, points, this.routePointsCumDist) : -1;
          let inAngle: number = -1;
          let outAngle: number = -1;
          if (geomDist >= 0 && points.length >= 2) {
            const pBefore = SdkRelay.samplePointAtCumDist(points, this.routePointsCumDist, Math.max(0, geomDist - 30));
            const pAfter = SdkRelay.samplePointAtCumDist(points, this.routePointsCumDist, Math.min(totalGeomLen, geomDist + 50));
            if (pBefore !== null) inAngle = SdkRelay.bearingDegrees(pBefore.latitude, pBefore.longitude, lightPt.latitude, lightPt.longitude);
            if (pAfter !== null) outAngle = SdkRelay.bearingDegrees(lightPt.latitude, lightPt.longitude, pAfter.latitude, pAfter.longitude);
          } else if (linkCoords.length >= 2) {
            const prevPt: NaviLatLng = linkCoords[Math.max(0, linkCoords.length - 2)];
            inAngle = SdkRelay.bearingDegrees(prevPt.latitude, prevPt.longitude, lightPt.latitude, lightPt.longitude);
          }
          let roadType: number = -1;
          try {
            const rt: number = link.getRoadType();
            if (Number.isFinite(rt)) roadType = Math.floor(rt);
          } catch (_) { roadType = -1; }
          const geoDir: number = SdkRelay.turnDirectionFromAngles(inAngle, outAngle);
          const stepDir: number = SdkRelay.maneuverToPilotDirection(stepIcon);
          let turnDir: number = 2;
          if (roadType === 11 || roadType === 12) {
            turnDir = 3;
          } else if (roadType === 13 || roadType === 14) {
            turnDir = 1;
          } else if (isStepEnd) {
            if (stepDir === 4) turnDir = 4;
            else if (geoDir === 1 || geoDir === 3 || geoDir === 4) turnDir = geoDir;
            else if (stepDir === 1 || stepDir === 3) turnDir = stepDir;
            else turnDir = 2;
          } else {
            const delta: number = (inAngle >= 0 && outAngle >= 0) ? Math.abs(((outAngle - inAngle + 540) % 360) - 180) : 0;
            turnDir = delta >= 50 ? geoDir : 2;
          }
          nodes.push({
            stepIndex: s,
            linkIndex: l,
            routeDistFromStartM: linkCumM,
            lat: lightPt.latitude,
            lon: lightPt.longitude,
            approachAngle: inAngle,
            turnDirection: turnDir,
            isStepEnd: isStepEnd
          });
        }
      }
      cumStepM = stepEndM;
    }

    if (!foundLinkLevelLights && lightList.length > 0 && points.length >= 2) {
      for (let i = 0; i < lightList.length; i++) {
        const lp: NaviLatLng = lightList[i];
        const d: number = SdkRelay.projectOntoPolylineDist(lp.latitude, lp.longitude, points, this.routePointsCumDist);
        if (d < 0) continue;
        const pBefore = SdkRelay.samplePointAtCumDist(points, this.routePointsCumDist, Math.max(0, d - 30));
        const pAfter = SdkRelay.samplePointAtCumDist(points, this.routePointsCumDist, Math.min(totalGeomLen, d + 50));
        const inAngle: number = pBefore !== null ?
          SdkRelay.bearingDegrees(pBefore.latitude, pBefore.longitude, lp.latitude, lp.longitude) : -1;
        const outAngle: number = pAfter !== null ?
          SdkRelay.bearingDegrees(lp.latitude, lp.longitude, pAfter.latitude, pAfter.longitude) : -1;
        const geoDir: number = SdkRelay.turnDirectionFromAngles(inAngle, outAngle);
        let mappedStep: number = -1;
        let isEnd: boolean = geoDir !== 2;
        for (let s = 0; s < stepEnds.length; s++) {
          if (d <= stepEnds[s] + 25) {
            mappedStep = s;
            if (Math.abs(stepEnds[s] - d) <= 45) isEnd = true;
            break;
          }
        }
        nodes.push({
          stepIndex: mappedStep,
          linkIndex: -1,
          routeDistFromStartM: d,
          lat: lp.latitude,
          lon: lp.longitude,
          approachAngle: inAngle,
          turnDirection: geoDir,
          isStepEnd: isEnd
        });
      }
    }

    nodes.sort((a: RouteTrafficLightNode, b: RouteTrafficLightNode): number => a.routeDistFromStartM - b.routeDistFromStartM);
    const deduped: RouteTrafficLightNode[] = [];
    for (let i = 0; i < nodes.length; i++) {
      const cur: RouteTrafficLightNode = nodes[i];
      const prev: RouteTrafficLightNode | undefined = deduped.length > 0 ? deduped[deduped.length - 1] : undefined;
      if (prev && Math.abs(cur.routeDistFromStartM - prev.routeDistFromStartM) <= 20) {
        if (cur.isStepEnd && !prev.isStepEnd) {
          deduped[deduped.length - 1] = cur;
        }
        continue;
      }
      deduped.push(cur);
    }
    this.stepEndDistances = stepEnds;
    this.routeLightNodes = deduped;
  }

  private computeCurrentRouteDistM(): number {
    if (this.lastSegIndex >= 0 && this.lastSegIndex < this.stepEndDistances.length && this.lastSegRemainDis >= 0) {
      const endD: number = this.stepEndDistances[this.lastSegIndex];
      const startD: number = this.lastSegIndex > 0 ? this.stepEndDistances[this.lastSegIndex - 1] : 0;
      return Math.max(startD, Math.min(endD, endD - this.lastSegRemainDis));
    }
    const pos: NaviLatLng | null = this.lastSystemGcj ??
      (this.validPoint(this.curLat, this.curLng) ? new NaviLatLng(this.curLat, this.curLng) : null);
    if (pos !== null && this.routePoints.length >= 2 && this.routePointsCumDist.length === this.routePoints.length) {
      return SdkRelay.projectOntoPolylineDist(pos.latitude, pos.longitude, this.routePoints, this.routePointsCumDist);
    }
    return -1;
  }

  private getUpcomingRouteLights(): UpcomingRouteLight[] {
    if (!this.running || this.mode !== 'navigation' || this.offRouteActive || this.reroutingInFlight ||
      this.routeLightNodes.length === 0) {
      return [];
    }
    const curD: number = this.computeCurrentRouteDistM();
    if (curD < 0) return [];
    const liveManDir: number = SdkRelay.maneuverToPilotDirection(this.lastNavIcon);
    const out: UpcomingRouteLight[] = [];
    for (let i = 0; i < this.routeLightNodes.length; i++) {
      const n: RouteTrafficLightNode = this.routeLightNodes[i];
      const relM: number = n.routeDistFromStartM - curD;
      if (relM < -25) continue;
      if (relM > 1600) break;
      let dir: number = n.turnDirection;
      if (n.isStepEnd && n.stepIndex >= 0 && n.stepIndex === this.lastSegIndex &&
        liveManDir >= 1 && liveManDir <= 4) {
        dir = liveManDir;
      }
      out.push({
        distAlongRouteM: Math.max(0, Math.round(relM)),
        lat: n.lat,
        lon: n.lon,
        approachAngle: n.approachAngle,
        turnDirection: dir,
        isStepEnd: n.isStepEnd
      });
      if (out.length >= 6) break;
    }
    return out;
  }

  private emitRouteSync(active: boolean, reason: string, startDistM: number = 0): void {
    if (this.routeSyncListener === null) return;
    if (!active || !this.running || this.mode !== 'navigation' ||
      this.reroutingInFlight || this.offRouteActive || this.routePoints.length < 2) {
      this.lastRouteSyncDistM = 0;
      this.routeSyncListener([], false, reason);
      return;
    }
    const sliceStartM: number = Math.max(0, startDistM - 60);
    let startIdx: number = 0;
    if (sliceStartM > 0 && this.routePointsCumDist.length === this.routePoints.length) {
      for (let i = 0; i < this.routePointsCumDist.length; i++) {
        if (this.routePointsCumDist[i] >= sliceStartM) {
          startIdx = Math.max(0, i - 1);
          break;
        }
      }
    }
    const forward: RouteSyncCoord[] = [];
    const fromIdx: number = startIdx > 0 && this.routePoints.length - startIdx >= 2 ? startIdx : 0;
    for (let i = fromIdx; i < this.routePoints.length; i++) {
      forward.push({ latitude: this.routePoints[i].latitude, longitude: this.routePoints[i].longitude });
    }
    this.lastRouteSyncDistM = startDistM;
    this.routeSyncListener(forward, true, reason);
  }

  private refreshCurrentLinkMeta(info: INaviInfo): void {
    const roadName: string = info.mCurRoadName ? info.mCurRoadName.trim() : '';
    if (roadName.length > 0 && roadName !== '-') {
      this.currentRoadName = roadName;
    }
    const segIdx: number = typeof info.mCurSegIndex === 'number' && Number.isFinite(info.mCurSegIndex) ?
      Math.floor(info.mCurSegIndex) : -1;
    const linkIdx: number = typeof info.mCurLinkIndex === 'number' && Number.isFinite(info.mCurLinkIndex) ?
      Math.floor(info.mCurLinkIndex) : -1;
    if (segIdx < 0 || segIdx >= this.cachedPathSteps.length || linkIdx < 0) {
      return;
    }
    try {
      const links: ArrayList<AMapNaviLink> | null = this.cachedPathSteps[segIdx].getLinks();
      if (links === null || linkIdx >= links.length) return;
      const link: AMapNaviLink = links[linkIdx];
      try {
        const cls: number = link.getRoadClass();
        if (Number.isFinite(cls) && cls >= 0) {
          this.currentRoadClass = Math.floor(cls);
        }
      } catch (_) { }
      try {
        const rType: number = link.getRoadType();
        if (Number.isFinite(rType) && rType >= 0) {
          this.currentRoadType = Math.floor(rType);
        }
      } catch (_) { }
      try {
        const linkRoad: string | null = link.getRoadName();
        if ((roadName.length === 0 || roadName === '-') && linkRoad && linkRoad.trim().length > 0) {
          this.currentRoadName = linkRoad.trim();
        }
      } catch (_) { }
    } catch (_) {
      // Optional link metadata when test doubles omit step links.
    }
  }

  private updateMapPosition(point: NaviLatLng, bearing: number): void {
    this.mapPosition = new NaviLatLng(point.latitude, point.longitude);
    if (Number.isFinite(bearing) && bearing >= 0) this.mapBearing = bearing % 360;
    this.mapPositionListener?.(this.mapPosition, this.mapBearing);
  }

  private formatDistance(meters: number): string {
    return meters >= 1000 ? (meters / 1000).toFixed(1) + ' 公里' : Math.round(meters) + ' 米';
  }

  private updateMapGuidance(info: INaviInfo): void {
    const parts: string[] = [];
    const next = info.mNextRoadName?.trim();
    if (next && next !== '-') {
      const distance = info.mSegRemainDis;
      const prefix = Number.isFinite(distance) && distance > 0 ? this.formatDistance(distance) + '后进入' : '下一道路：';
      parts.push(prefix + next);
    }
    if (Number.isFinite(info.mRouteRemainDis) && info.mRouteRemainDis >= 0) {
      parts.push('剩余 ' + this.formatDistance(info.mRouteRemainDis));
    }
    if (Number.isFinite(info.mRouteRemainTime) && info.mRouteRemainTime >= 0) {
      parts.push(Math.ceil(info.mRouteRemainTime / 60) + ' 分钟');
    }
    const text = parts.join(' · ');
    if (this.mapGuidance !== text) {
      this.mapGuidance = text;
      this.mapGuidanceListener?.(text);
    }
  }

  private emit(text: string): void {
    if (this.stateCb !== null) {
      this.stateCb(text);
    }
  }

  /** Observation only: polling health must never create a guidance frame or location fix. */
  reportNavigationHealth(): void {
    if (this.running) this.logNavigationHealth('sample');
  }

  private logNavigationHealth(event: string): void {
    if (this.mode !== 'navigation' && this.mode !== 'simulation') return;
    const now: number = monotonicMs();
    if (now < 0) return;
    const h = this.health;
    if (event === 'sample' && h.lastReportMs >= 0 && now - h.lastReportMs < 10000) return;
    h.lastReportMs = now;
    hilog.info(0x0001, 'NavRun', 'event=%{public}s mode=%{public}s session=%{public}d public=%{public}d inner=%{public}d positions=%{public}d submitted=%{public}d distance_changes=%{public}d guidance_age_ms=%{public}d position_age_ms=%{public}d',
      event, this.mode === 'simulation' ? 'simulation' : 'gps', this.routeSession,
      h.publicCount, h.innerCount, h.positionCount, h.submitted, h.distanceChanges,
      h.lastGuidanceMs < 0 ? -1 : now - h.lastGuidanceMs, h.lastPositionMs < 0 ? -1 : now - h.lastPositionMs);
  }

  init(): boolean {
    if (this.disposed) return false;
    if (this.inited) {
      return true;
    }
    const apiKey: string = resolveSdkApiKey(this.ctx);
    if (apiKey.length === 0) {
      this.emit('未配置高德 API Key，请前往「设备」页填写');
      return false;
    }
    try {
      NaviSetting.updatePrivacyShow(AMapPrivacyShowStatus.DidShow, AMapPrivacyInfoStatus.DidContain, this.ctx);
      NaviSetting.updatePrivacyAgree(AMapPrivacyAgreeStatus.DidAgree, this.ctx);
      AppInfo.setApiKey(apiKey);
      initializeDestinationSearch(this.ctx, apiKey);
      this.navi = AMapNaviFactory.getAMapNaviInstance(this.ctx.getApplicationContext(), apiKey);
      if (this.navi === null) {
        this.emit('SDK 实例为空');
        return false;
      }
      try {
        this.navi.setUseInnerVoice(true, true);
      } catch (_) {
        try { this.navi.setIsUseInnerVoice(true); } catch (_2) { }
      }
      try { this.navi.setCameraInfoUpdateEnabled(true); } catch (_) { }
      try { this.navi.setTrafficStatusUpdateEnabled(true); } catch (_) { }
      try { this.navi.setShowCalculateRouteErrorDialog(false); } catch (_) { }
      this.listener = new SdkListener(this);
      this.inited = true;
      this.navi.addAMapNaviListener(this.listener);
      if (!this.inited) return false;
      console.info('[SDK] 初始化完成');
      return true;
    } catch (e) {
      this.releaseEngine();
      console.error('[SDK] 初始化异常');
      this.emit('SDK 初始化异常');
      return false;
    }
  }

  /** Route only to a concrete search result. A string argument to the SDK means a POI ID. */
  startTo(dest: DestinationCandidate, simulate: boolean = false): boolean {
    let coordinate: NaviLatLng | null = null;
    if (dest.latitude !== null && dest.longitude !== null &&
      this.validPoint(dest.latitude, dest.longitude)) {
      coordinate = new NaviLatLng(dest.latitude, dest.longitude);
    }
    if (dest.name.trim().length === 0 || (coordinate === null && dest.id.trim().length === 0)) {
      this.emit('目的地无有效位置，请重新选择搜索结果');
      return false;
    }
    return this.plan(simulate ? 'simulation' : 'navigation', new NaviPoi(dest.name, coordinate, dest.id.trim() || null),
      null, simulate ? null : dest);
  }

  testRouteEmulator(): boolean { return this.testPlan('simulation'); }
  testRoute(): boolean { return this.testPlan('route-test'); }

  private testPlan(mode: string): boolean {
    return this.plan(mode, new NaviPoi('测试终点', new NaviLatLng(23.0200, 113.7500), null),
      new NaviPoi('测试起点', new NaviLatLng(22.9100, 113.6700), null));
  }

  private validPoint(lat: number, lon: number): boolean {
    return Number.isFinite(lat) && Number.isFinite(lon) && Math.abs(lat) <= 90 && Math.abs(lon) <= 180 &&
      (lat !== 0 || lon !== 0);
  }

  private plan(mode: string, destination: NaviPoi, testOrigin: NaviPoi | null = null,
    selected: DestinationCandidate | null = null): boolean {
    this.stop();
    if (!this.init() || this.navi === null) return false;
    this.mode = mode;
    this.wantType = mode === 'simulation' ? NaviType.EMULATOR : NaviType.GPS;
    this.activeDestination = selected;
    const session = this.routeSession;
    this.routeTimer = setTimeout(() => {
      if (session !== this.routeSession) return;
      const ready = this.sdkReady;
      this.failPlan(ready ? '算路超时，请检查网络后重试' : '导航初始化超时，请重试');
      if (!ready) this.releaseEngine();
    }, 45000);
    if (this.sdkReady) {
      this.requestPlan(session, destination, testOrigin, selected);
    } else {
      this.onReady = () => { this.requestPlan(session, destination, testOrigin, selected); };
      this.emit('正在初始化高德导航');
    }
    return this.mode !== 'idle';
  }

  private async currentOrigin(): Promise<NaviPoi | null> {
    if (!geoLocationManager.isLocationEnabled()) return null;
    const request: geoLocationManager.SingleLocationRequest = {
      locatingPriority: geoLocationManager.LocatingPriority.PRIORITY_ACCURACY, locatingTimeoutMs: 15000
    };
    const fix: geoLocationManager.Location = await geoLocationManager.getCurrentLocation(request);
    if (fix.isFromMock || !this.validPoint(fix.latitude, fix.longitude) ||
      !Number.isFinite(fix.timeStamp) || Math.abs(Date.now() - fix.timeStamp) > 30000) return null;
    // LocationKit returns WGS-84. Convert the origin once; AMap POI coordinates already use its map datum.
    const point = new CoordinateConverter(this.ctx).from(CoordType.GPS)
      .coord(new DPoint(fix.latitude, fix.longitude)).convert();
    if (!point || !this.validPoint(point.getLatitude(), point.getLongitude())) return null;
    const gcj = new NaviLatLng(point.getLatitude(), point.getLongitude());
    this.lastKnownOrigin = gcj;
    return new NaviPoi('当前位置', gcj, null);
  }

  private convertLocationToOrigin(fix: geoLocationManager.Location | undefined, maxAgeMs: number): NaviPoi | null {
    if (!fix || fix.isFromMock || !this.validPoint(fix.latitude, fix.longitude) ||
      !Number.isFinite(fix.timeStamp) || Math.abs(Date.now() - fix.timeStamp) > maxAgeMs) {
      return null;
    }
    const point = new CoordinateConverter(this.ctx).from(CoordType.GPS)
      .coord(new DPoint(fix.latitude, fix.longitude)).convert();
    if (!point || !this.validPoint(point.getLatitude(), point.getLongitude())) return null;
    const gcj = new NaviLatLng(point.getLatitude(), point.getLongitude());
    this.lastKnownOrigin = gcj;
    return new NaviPoi('当前位置', gcj, null);
  }

  /** 预规划起点获取：优先秒级缓存/网络融合定位，室内也能快速出路线；绝不伪造坐标 */
  private async previewOrigin(hintOrigin: NaviLatLng | null): Promise<NaviPoi | null> {
    if (geoLocationManager.isLocationEnabled()) {
      try {
        const cached: geoLocationManager.Location = geoLocationManager.getLastLocation();
        const poi: NaviPoi | null = this.convertLocationToOrigin(cached, 120000);
        if (poi !== null) return poi;
      } catch (_) { /* No cached fix or mocked environment without getLastLocation. */ }
      try {
        const fastReq: geoLocationManager.SingleLocationRequest = {
          locatingPriority: geoLocationManager.LocatingPriority.PRIORITY_LOCATING_SPEED,
          locatingTimeoutMs: 6000
        };
        const fix: geoLocationManager.Location = await geoLocationManager.getCurrentLocation(fastReq);
        const poi: NaviPoi | null = this.convertLocationToOrigin(fix, 60000);
        if (poi !== null) return poi;
      } catch (_) { /* Fall back to standard accuracy request below. */ }
      try {
        const accurate: NaviPoi | null = await this.currentOrigin();
        if (accurate !== null) return accurate;
      } catch (_) { /* Fall back to previously obtained real GCJ-02 fix if any. */ }
    }
    if (hintOrigin !== null && this.validPoint(hintOrigin.latitude, hintOrigin.longitude)) {
      const gcj = new NaviLatLng(hintOrigin.latitude, hintOrigin.longitude);
      this.lastKnownOrigin = gcj;
      return new NaviPoi('当前位置', gcj, null);
    }
    if (this.lastKnownOrigin !== null && this.validPoint(this.lastKnownOrigin.latitude, this.lastKnownOrigin.longitude)) {
      return new NaviPoi('当前位置', this.lastKnownOrigin, null);
    }
    return null;
  }

  private emitRoutePreview(): void {
    this.routePreviewListener?.(this.previewState);
  }

  private clearPreviewTimeout(): void {
    if (this.previewTimer !== -1) clearTimeout(this.previewTimer);
    this.previewTimer = -1;
    this.onPreviewReady = null;
  }

  private sameDestination(a: DestinationCandidate | null, b: DestinationCandidate | null): boolean {
    if (a === null || b === null) return false;
    if (a.id.trim().length > 0 && b.id.trim().length > 0) return a.id.trim() === b.id.trim();
    return a.name === b.name && a.latitude === b.latitude && a.longitude === b.longitude;
  }

  clearRoutePreview(destroyGroup: boolean = true): void {
    this.previewSession++;
    this.clearPreviewTimeout();
    if (this.pendingCalcKind === 'preview') {
      this.pendingCalcKind = 'none';
      this.pendingCalcSession = 0;
      this.pendingCalcSelected = null;
    }
    if (destroyGroup && this.previewGroup !== null) {
      try { this.previewGroup.destroy(); } catch (_) { }
    }
    this.previewGroup = null;
    this.previewEngineReady = false;
    this.previewDestination = null;
    this.previewState = emptyRoutePreview();
    this.emitRoutePreview();
  }

  hasReadyPreviewFor(dest: DestinationCandidate | null): boolean {
    return (this.previewEngineReady || this.previewGroup !== null) && this.previewState.status === 'ready' &&
      this.previewState.candidates.length > 0 && this.previewProfile === this.routeProfile &&
      this.sameDestination(this.previewDestination, dest);
  }

  private applyGroupRouteSelection(group: AMapNaviPathGroup, candidate: RouteCandidateInfo): boolean {
    let ok: boolean = false;
    try { ok = group.selectRouteWithIndex(candidate.routeId); } catch (_) { ok = false; }
    if (!ok && candidate.index !== candidate.routeId) {
      try { ok = group.selectRouteWithIndex(candidate.index); } catch (_) { ok = false; }
    }
    return ok;
  }

  private applyEngineRouteSelection(candidate: RouteCandidateInfo): boolean {
    if (this.navi === null) return false;
    let ok: boolean = false;
    try { ok = this.navi.selectRouteId(candidate.routeId); } catch (_) { ok = false; }
    const fallbackId: number = ROUTE_ID_BASE + candidate.index;
    if (!ok && fallbackId !== candidate.routeId) {
      try { ok = this.navi.selectRouteId(fallbackId); } catch (_) { ok = false; }
    }
    return ok;
  }

  selectPreviewRoute(index: number): boolean {
    if ((!this.previewEngineReady && this.previewGroup === null) || this.previewState.status !== 'ready') return false;
    if (index < 0 || index >= this.previewState.candidates.length) return false;
    const candidate: RouteCandidateInfo = this.previewState.candidates[index];
    if (this.previewEngineReady) {
      this.applyEngineRouteSelection(candidate);
    } else if (this.previewGroup !== null) {
      this.applyGroupRouteSelection(this.previewGroup, candidate);
    }
    this.previewState = {
      status: 'ready',
      destination: this.previewState.destination,
      candidates: this.previewState.candidates,
      selectedIndex: index,
      message: ''
    };
    this.emitRoutePreview();
    return true;
  }

  private failPreview(session: number, message: string): void {
    if (session !== this.previewSession) return;
    this.clearPreviewTimeout();
    if (this.pendingCalcKind === 'preview' && this.pendingCalcSession === session) {
      this.pendingCalcKind = 'none';
      this.pendingCalcSession = 0;
      this.pendingCalcSelected = null;
    }
    if (this.previewGroup !== null) {
      try { this.previewGroup.destroy(); } catch (_) { }
      this.previewGroup = null;
    }
    this.previewEngineReady = false;
    this.previewState = {
      status: 'error',
      destination: this.previewDestination,
      candidates: [],
      selectedIndex: 0,
      message: message
    };
    this.emitRoutePreview();
  }

  /**
   * 优先使用高德官方主引擎算路（calculateDriveRouteForPoi -> selectRouteId -> startNavi），
   * 确保 AE8 引擎完整绑定导航态与偏航自动重算；仅在测试桩未提供该接口时返回 -1 走旧路径。
   */
  private submitEngineCalc(origin: NaviPoi, dest: NaviPoi, strategy: number): number {
    if (this.navi === null) return 0;
    try {
      return this.navi.calculateDriveRouteForPoi(origin, dest, null, strategy) ? 1 : 0;
    } catch (e) {
      if (e instanceof TypeError) return -1;
      throw e as Error;
    }
  }

  /** 选定目的地后进行多路线预规划（返回候选路线、距离、用时与实时路况，不启动导航也不发 BLE 导航帧） */
  previewTo(dest: DestinationCandidate, hintOrigin: NaviLatLng | null = null): boolean {
    if (this.mode === 'navigation' || this.mode === 'simulation') return false;
    let coordinate: NaviLatLng | null = null;
    if (dest.latitude !== null && dest.longitude !== null &&
      this.validPoint(dest.latitude, dest.longitude)) {
      coordinate = new NaviLatLng(dest.latitude, dest.longitude);
    }
    if (dest.name.trim().length === 0 || (coordinate === null && dest.id.trim().length === 0)) {
      this.clearRoutePreview(true);
      this.previewDestination = dest;
      this.previewState = {
        status: 'error',
        destination: dest,
        candidates: [],
        selectedIndex: 0,
        message: '目的地无有效位置，请重新选择搜索结果'
      };
      this.emitRoutePreview();
      return false;
    }
    this.clearRoutePreview(true);
    if (!this.init() || this.navi === null) {
      this.previewDestination = dest;
      this.previewState = {
        status: 'error',
        destination: dest,
        candidates: [],
        selectedIndex: 0,
        message: '高德导航未就绪，请稍后重试'
      };
      this.emitRoutePreview();
      return false;
    }
    const session: number = ++this.previewSession;
    this.previewDestination = dest;
    this.previewProfile = this.routeProfile;
    this.previewState = {
      status: 'loading',
      destination: dest,
      candidates: [],
      selectedIndex: 0,
      message: '正在规划前往 ' + dest.name + ' 的候选路线与实时路况…'
    };
    this.emitRoutePreview();
    hilog.info(0x0001, 'SdkRelay', 'preview_start session=%{public}d ready=%{public}d profile=%{public}s',
      session, this.sdkReady ? 1 : 0, this.routeProfile);
    const destPoi = new NaviPoi(dest.name, coordinate, dest.id.trim() || null);
    this.previewTimer = setTimeout(() => {
      if (session !== this.previewSession) return;
      this.failPreview(session, this.sdkReady ? '候选路线规划超时，请重试' : '高德导航初始化超时，请重试');
    }, 30000);
    if (this.sdkReady) {
      this.requestPreviewPlan(session, destPoi, hintOrigin);
    } else {
      this.onPreviewReady = () => { this.requestPreviewPlan(session, destPoi, hintOrigin); };
    }
    return true;
  }

  private async requestPreviewPlan(session: number, dest: NaviPoi, hintOrigin: NaviLatLng | null): Promise<void> {
    let origin: NaviPoi | null = null;
    try { origin = await this.previewOrigin(hintOrigin); } catch (_) { origin = null; }
    if (session !== this.previewSession) return;
    if (origin === null) {
      hilog.warn(0x0001, 'SdkRelay', 'preview_no_origin session=%{public}d', session);
      this.failPreview(session, '未取得当前定位，请开启定位后点重新算路');
      return;
    }
    if (this.navi === null || this.mode === 'navigation' || this.mode === 'simulation') return;
    hilog.info(0x0001, 'SdkRelay', 'preview_request session=%{public}d', session);
    const observer: AMapNaviIndependentRouteListener = {
      onIndependentCalculateSuccess: (group: AMapNaviPathGroup) => {
        if (session !== this.previewSession || this.previewTimer === -1 ||
          this.mode === 'navigation' || this.mode === 'simulation') {
          if (group !== this.activeGroup && group !== this.previewGroup) {
            try { group.destroy(); } catch (_) { }
          }
          return;
        }
        this.clearPreviewTimeout();
        const extracted: [RouteCandidateInfo[], number] = this.extractGroupCandidates(group);
        const candidates: RouteCandidateInfo[] = extracted[0];
        const selectedIndex: number = extracted[1];
        hilog.info(0x0001, 'SdkRelay', 'preview_ok session=%{public}d count=%{public}d selected=%{public}d',
          session, candidates.length, selectedIndex);
        if (candidates.length === 0) {
          try { group.destroy(); } catch (_) { }
          this.failPreview(session, '未获取到可用候选路线，请重试');
          return;
        }
        this.previewGroup = group;
        this.previewState = {
          status: 'ready',
          destination: this.previewDestination,
          candidates: candidates,
          selectedIndex: selectedIndex,
          message: ''
        };
        this.emitRoutePreview();
      },
      onIndependentCalculateFail: (result: AMapCalcRouteResult) => {
        if (session === this.previewSession && this.previewTimer !== -1) {
          hilog.warn(0x0001, 'SdkRelay', 'preview_fail session=%{public}d code=%{public}d',
            session, result.getErrorCode());
          this.failPreview(session, this.explainRouteFailure(result.getErrorCode()));
        }
      }
    };
    try {
      this.applyVehicleProfile();
      const strategy: number = this.resolvePlanningStrategy();
      this.pendingCalcKind = 'preview';
      this.pendingCalcSession = session;
      this.pendingCalcSelected = null;
      const engineRes: number = this.submitEngineCalc(origin, dest, strategy);
      if (engineRes >= 0) {
        if (engineRes === 0 && session === this.previewSession && this.previewTimer !== -1) {
          this.pendingCalcKind = 'none';
          this.pendingCalcSession = 0;
          this.failPreview(session, '候选路线请求未受理，请重试');
        }
        return;
      }
      this.pendingCalcKind = 'none';
      this.pendingCalcSession = 0;
      const accepted: boolean = this.navi.independentCalculateRoute(origin, dest, null,
        strategy, TransportType.Drive, observer);
      if (!accepted && session === this.previewSession && this.previewTimer !== -1) {
        this.failPreview(session, '候选路线请求未受理，请重试');
      }
    } catch (_) {
      if (this.pendingCalcKind === 'preview' && this.pendingCalcSession === session) {
        this.pendingCalcKind = 'none';
        this.pendingCalcSession = 0;
      }
      if (session === this.previewSession) this.failPreview(session, '候选路线请求失败，请检查网络并重试');
    }
  }

  /** 直接使用已选中的候选路线启动导航/模拟导航，避免二次算路 */
  startPreviewedRoute(simulate: boolean = false): boolean {
    const useEngine: boolean = this.previewEngineReady;
    const group: AMapNaviPathGroup | null = this.previewGroup;
    if ((!useEngine && group === null) || this.previewState.status !== 'ready' ||
      this.previewState.candidates.length === 0) {
      return false;
    }
    if (!this.init() || this.navi === null) return false;
    const dest: DestinationCandidate | null = this.previewDestination;
    const chosenIndex: number = this.previewState.selectedIndex;
    const chosen: RouteCandidateInfo = this.previewState.candidates[chosenIndex] ?? this.previewState.candidates[0];
    // 移交路线所有权给即将启动的导航会话，避免 stop() 释放已算好的路线
    this.previewEngineReady = false;
    this.previewGroup = null;
    this.clearRoutePreview(false);
    if (useEngine) {
      this.stop('prepare_start', true);
      this.applyEngineRouteSelection(chosen);
      this.mode = simulate ? 'simulation' : 'navigation';
      this.wantType = simulate ? NaviType.EMULATOR : NaviType.GPS;
      this.activeDestination = simulate ? null : dest;
      const session: number = this.routeSession;
      this.startEngineNavigation(session, simulate ? null : dest);
    } else if (group !== null) {
      this.stop();
      this.applyGroupRouteSelection(group, chosen);
      this.mode = simulate ? 'simulation' : 'navigation';
      this.wantType = simulate ? NaviType.EMULATOR : NaviType.GPS;
      this.activeDestination = simulate ? null : dest;
      const session: number = this.routeSession;
      this.useRoute(session, group, simulate ? null : dest);
    }
    if (this.running) {
      if (this.routePoints.length < 2 && chosen.points.length >= 2) {
        this.routePoints = chosen.points.slice();
        this.routePointsSig = SdkRelay.pointsSignature(this.routePoints);
        this.routeMapListener?.(this.routePoints);
      }
      if (this.routeSegments.length === 0 && chosen.segments.length > 0) {
        this.routeSegments = chosen.segments.slice();
        this.routeSegmentsSig = SdkRelay.segmentsSignature(this.routeSegments);
        this.routeSegmentsListener?.(this.routeSegments);
      }
      if (this.routeTotalMeters <= 0 && chosen.distanceMeters > 0) {
        this.routeTotalMeters = chosen.distanceMeters;
      }
      if (this.routeTrafficBar.length === 0 && chosen.traffic.slices.length > 0) {
        this.routeTrafficBar = encodeRouteTrafficBar(chosen.traffic.slices);
      }
    }
    return this.running;
  }

  setRouteProfile(profile: RouteProfile): void {
    this.routeProfile = profile;
  }

  getRouteProfile(): RouteProfile {
    return this.routeProfile;
  }

  private resolvePlanningStrategy(): number {
    if (this.routeProfile === 'motor_avoid_highway') {
      const avoid: number | undefined = PathPlanningStrategy.MOTOR_MULTIPLE_AVOID_HIGHWAY;
      if (typeof avoid === 'number') return avoid;
      const motor: number | undefined = PathPlanningStrategy.MOTOR_MULTIPLE_DEFAULT;
      if (typeof motor === 'number') return motor;
    } else if (this.routeProfile === 'motor') {
      const motor: number | undefined = PathPlanningStrategy.MOTOR_MULTIPLE_DEFAULT;
      if (typeof motor === 'number') return motor;
    }
    return PathPlanningStrategy.DRIVING_MULTIPLE_ROUTES_DEFAULT;
  }

  private applyVehicleProfile(): void {
    if (this.navi === null) return;
    const isMotor: boolean = this.routeProfile !== 'drive';
    if (!isMotor && !this.customCarInfoApplied) return;
    try {
      const carInfo = new AMapCarInfo();
      carInfo.setCarType(isMotor ? '11' : '0');
      carInfo.setRestriction(true);
      this.navi.setCarInfo(carInfo);
      this.customCarInfoApplied = isMotor;
    } catch (_) {
      // Fall back cleanly if the SDK instance does not expose setCarInfo in a test double.
    }
  }

  private async requestPlan(session: number, dest: NaviPoi, testOrigin: NaviPoi | null,
    selected: DestinationCandidate | null): Promise<void> {
    let origin: NaviPoi | null = testOrigin;
    if (origin === null) {
      this.emit('正在获取当前位置');
      try { origin = await this.currentOrigin(); } catch (_) { origin = null; }
      if (session !== this.routeSession) return;
      if (origin === null) {
        this.failPlan('未取得当前起点，请开启精确定位并在有定位信号处重试');
        return;
      }
    }
    if (session !== this.routeSession || this.navi === null) return;
    const observer: AMapNaviIndependentRouteListener = {
      onIndependentCalculateSuccess: (group: AMapNaviPathGroup) => {
        if (session !== this.routeSession || this.routeTimer === -1) {
          if (group !== this.activeGroup) group.destroy();
          return;
        }
        this.useRoute(session, group, selected);
      },
      onIndependentCalculateFail: (result: AMapCalcRouteResult) => {
        if (session === this.routeSession && this.routeTimer !== -1) {
          this.failPlan(this.explainRouteFailure(result.getErrorCode()));
        }
      }
    };
    this.emit(testOrigin === null ? '正在规划前往' + dest.name + '的路线' : '正在规划测试路线');
    try {
      this.applyVehicleProfile();
      const strategy: number = this.resolvePlanningStrategy();
      this.pendingCalcKind = 'direct';
      this.pendingCalcSession = session;
      this.pendingCalcSelected = selected;
      const engineRes: number = this.submitEngineCalc(origin, dest, strategy);
      if (engineRes >= 0) {
        if (engineRes === 0 && session === this.routeSession && this.routeTimer !== -1) {
          this.pendingCalcKind = 'none';
          this.pendingCalcSession = 0;
          this.pendingCalcSelected = null;
          this.failPlan('算路请求未受理，请检查起终点并重试');
        }
        return;
      }
      this.pendingCalcKind = 'none';
      this.pendingCalcSession = 0;
      this.pendingCalcSelected = null;
      const accepted = this.navi.independentCalculateRoute(origin, dest, null,
        strategy, TransportType.Drive, observer);
      if (!accepted && session === this.routeSession && this.routeTimer !== -1) {
        this.failPlan('算路请求未受理，请检查起终点并重试');
      }
    } catch (_) {
      if (this.pendingCalcKind === 'direct' && this.pendingCalcSession === session) {
        this.pendingCalcKind = 'none';
        this.pendingCalcSession = 0;
        this.pendingCalcSelected = null;
      }
      if (session === this.routeSession) this.failPlan('算路请求失败，请检查网络并重试');
    }
  }

  private explainRouteFailure(code: number): string {
    let reason = '算路失败';
    if (code === PathPlanningErrCode.ERROR_CONNECTION) reason = '无法连接高德算路服务，请检查网络';
    if (code === PathPlanningErrCode.ERROR_STARTPOINT || code === PathPlanningErrCode.ERROR_NOROADFORSTARTPOINT) {
      reason = '起点未匹配到可行驶道路，请确认定位并重试';
    }
    if (code === PathPlanningErrCode.ERROR_ENDPOINT || code === PathPlanningErrCode.ERROR_NOROADFORENDPOINT) {
      reason = '终点未匹配到可行驶道路，请改选入口或附近地点';
    }
    if (code === PathPlanningErrCode.INVALID_USER_KEY || code === PathPlanningErrCode.INVALID_USER_SCODE ||
      code === PathPlanningErrCode.USERKEY_PLAT_NOMATCH || code === PathPlanningErrCode.INSUFFICIENT_PRIVILEGES) {
      reason = '高德导航授权失败，请核对鸿蒙应用签名和导航权限';
    }
    if (code === PathPlanningErrCode.OVER_QUOTA) reason = '高德算路服务配额已用尽';
    return reason + '（' + code + '）';
  }

  private failPlan(text: string): void {
    const real = this.mode === 'navigation';
    this.stop('failed');
    this.emit(text);
    if (real && this.navigationFailureCb !== null) this.navigationFailureCb();
  }

  private clearPlanTimeout(): void {
    if (this.routeTimer !== -1) clearTimeout(this.routeTimer);
    this.routeTimer = -1;
    this.onReady = null;
  }

  private attachRouteObserver(session: number): void {
    if (this.navi === null) return;
    const observer: IAMapNaviListener = {
      onArriveDestination: (): void => this.handleArrive(session),
      onEndEmulatorNavi: (): void => this.handleEmulatorEnd(session),
      onUpdateNaviSpeedLimitSection: (speed: number): void => this.handleSpeedLimit(speed, session),
      onTrafficStatusUpdate: (): void => {
        if (session === this.routeSession) this.handleTrafficStatusUpdate();
      },
      updateCameraInfo: (infos: IAMapNaviCameraInfo[] | null): void => this.handleCameraInfo(infos, session),
      updateIntervalCameraInfo: (startCam: IAMapNaviCameraInfo | null, endCam: IAMapNaviCameraInfo | null,
        status: number): void => this.handleIntervalCameraInfo(startCam, endCam, status, session)
    };
    if (this.mode === 'simulation') {
      observer.onInnerNaviInfoUpdate = (info: InnerNaviInfo | null): void => {
        if (session === this.routeSession && this.mode === 'simulation') this.handleNaviInfo(info, true);
      };
      observer.onStopNavi = (): void => {
        if (session === this.routeSession && this.running) this.logNavigationHealth('sdk_stop_callback');
      };
    }
    try {
      this.navi.addAMapNaviListener(observer);
      this.routeObserver = observer;
    } catch (_) { /* The primary listener also handles completion when registration is unavailable. */ }
  }

  private startEngineNavigation(session: number, selected: DestinationCandidate | null): void {
    this.clearPlanTimeout();
    if (this.mode === 'route-test') {
      this.emit('固定坐标算路成功（仅测试）');
      return;
    }
    this.activeGroup = null;
    this.activeRouteOwned = true;
    this.clearHardReplanSpeechGuard(true);
    this.attachRouteObserver(session);
    // Single-route mode matches AMap default and prevents hidden backup paths from suppressing yaw rerouting.
    try { this.navi?.setMultipleRouteNaviMode(false); } catch (_) { }
    let started: boolean = false;
    try { started = this.navi?.startNavi(this.wantType) ?? false; } catch (_) { }
    // A synchronous engine callback can cancel or replace this session during startNavi.
    if (session !== this.routeSession || !this.activeRouteOwned) return;
    if (!started) {
      this.failPlan('路线已规划，启动导航失败');
      return;
    }
    this.running = true;
    this.reroutingInFlight = false;
    this.offRouteActive = false;
    this.resetOffRouteTracker();
    this.logNavigationHealth('start');
    hilog.info(0x0001, 'SdkRelay', 'engine_navi_start mode=%{public}s session=%{public}d',
      this.mode === 'simulation' ? 'simulation' : 'gps', session);
    this.updateMapRoute();
    this.loadCameras();
    this.loadLights();
    if (this.mode === 'navigation') {
      this.emitRouteSync(true, 'start', 0);
    } else {
      this.emitRouteSync(false, 'simulation');
    }
    hilog.info(0x0001, 'SdkRelay', 'engine_navi_ready session=%{public}d points=%{public}d total_m=%{public}d traffic_segs=%{public}d tbar_len=%{public}d route_tl=%{public}d',
      session, this.routePoints.length, this.routeTotalMeters,
      this.routeSegments.length, this.routeTrafficBar.length, this.routeLightNodes.length);
    this.emit(this.mode === 'simulation' ? '模拟导航中（非真实巡航）' : '导航中（SDK）');
    if (selected !== null && session === this.routeSession && this.mode === 'navigation' && this.running) {
      try { this.destinationStartedCb?.(selected); } catch (_) {
        hilog.warn(0x0001, 'SdkRelay', 'destination-start listener failed');
      }
    }
  }

  private useRoute(session: number, group: AMapNaviPathGroup, selected: DestinationCandidate | null): void {
    this.clearPlanTimeout();
    if (this.mode === 'route-test') {
      group.destroy();
      this.emit('固定坐标算路成功（仅测试）');
      return;
    }
    this.activeGroup = group;
    this.activeRouteOwned = true;
    this.clearHardReplanSpeechGuard(true);
    this.attachRouteObserver(session);
    let started: boolean = false;
    try { started = this.navi?.startNaviWithPath(this.wantType, group) ?? false; } catch (_) { }
    // A synchronous engine callback can cancel or replace this session during startNaviWithPath.
    if (session !== this.routeSession || this.activeGroup !== group) return;
    if (!started) {
      this.failPlan('路线已规划，启动导航失败');
      return;
    }
    this.running = true;
    this.reroutingInFlight = false;
    this.offRouteActive = false;
    this.resetOffRouteTracker();
    this.logNavigationHealth('start');
    this.updateMapRoute(group);
    this.loadCameras();
    this.loadLights();
    if (this.mode === 'navigation') {
      this.emitRouteSync(true, 'start', 0);
    } else {
      this.emitRouteSync(false, 'simulation');
    }
    this.emit(this.mode === 'simulation' ? '模拟导航中（非真实巡航）' : '导航中（SDK）');
    if (selected !== null && session === this.routeSession && this.mode === 'navigation' && this.running) {
      try { this.destinationStartedCb?.(selected); } catch (_) {
        hilog.warn(0x0001, 'SdkRelay', 'destination-start listener failed');
      }
    }
  }

  /** 运行期切换高德 API Key（仅空闲态允许，自动重建导航引擎并刷新搜索/地图鉴权） */
  reapplyApiKey(newKey: string): boolean {
    if (this.disposed) return false;
    if (this.running || this.mode !== 'idle') {
      return false;
    }
    this.releaseEngine();
    if (typeof setActiveAmapKey === 'function') {
      setActiveAmapKey(newKey);
    }
    if (newKey.length > 0) {
      try {
        MapsInitializer.updatePrivacyShow(AMapPrivacyShowStatus.DidShow, AMapPrivacyInfoStatus.DidContain, this.ctx);
        MapsInitializer.updatePrivacyAgree(AMapPrivacyAgreeStatus.DidAgree, this.ctx);
        MapsInitializer.setApiKey(newKey);
      } catch (_) { }
      try {
        NaviSetting.updatePrivacyShow(AMapPrivacyShowStatus.DidShow, AMapPrivacyInfoStatus.DidContain, this.ctx);
        NaviSetting.updatePrivacyAgree(AMapPrivacyAgreeStatus.DidAgree, this.ctx);
        AppInfo.setApiKey(newKey);
      } catch (_) { }
      try { initializeDestinationSearch(this.ctx, newKey); } catch (_) { }
      this.emit('高德 Key 已更新');
    } else {
      this.emit('未配置高德 API Key，请前往「设备」页填写');
    }
    return true;
  }

  private releaseEngine(): void {
    const engine = this.navi;
    const listener = this.listener;
    this.listener = null;
    this.navi = null;
    this.inited = false;
    this.sdkReady = false;
    if (engine === null) return;
    if (listener !== null) {
      try { engine.removeAMapNaviListener(listener); } catch (_) { }
    }
    try { AMapNaviFactory.destroyAMapNaviInstance(); } catch (_) { }
  }

  dispose(): void {
    this.disposed = true;
    this.stateCb = null;
    this.navigationFailureCb = null;
    this.destinationStartedCb = null;
    this.stop();
    this.routeMapListener = null;
    this.routeSegmentsListener = null;
    this.routePreviewListener = null;
    this.mapPositionListener = null;
    this.mapGuidanceListener = null;
    this.mapSpeedLimitListener = null;
    this.navTextListener = null;
    this.cruiseUpdateListener = null;
    this.cruiseAlertListener = null;
    this.releaseEngine();
  }

  private detachRouteObserver(): void {
    if (this.routeObserver !== null && this.navi !== null) {
      try { this.navi.removeAMapNaviListener(this.routeObserver); } catch (_) { }
    }
    this.routeObserver = null;
  }

  stop(reason: string = 'stop', preserveEngineRoute: boolean = false): void {
    const previousMode = this.mode;
    const activeRoute = this.running && (previousMode === 'navigation' || previousMode === 'simulation');
    const arrived = activeRoute && (reason === 'arrive' || reason === 'emulator_end');
    const manualEnd = activeRoute && reason === 'user_end';
    this.logNavigationHealth(reason);
    this.routeSession++;
    this.clearPlanTimeout();
    this.pendingCalcKind = 'none';
    this.pendingCalcSession = 0;
    this.pendingCalcSelected = null;
    if (this.previewEngineReady || this.previewGroup !== null || this.previewState.status !== 'idle') {
      this.clearRoutePreview(true);
    }
    this.mode = 'idle';
    this.running = false;
    this.activeRouteOwned = false;
    this.activeDestination = null;
    this.reroutingInFlight = false;
    this.offRouteActive = false;
    this.lastRerouteTriggerMs = -1;
    this.clearRerouteTimer();
    this.rerouteStage1Ms = -1;
    this.rerouteWatchdogStage1 = false;
    this.rerouteHardActive = false;
    this.rerouteHardStartMs = -1;
    this.reroutePendingOrigin = null;
    this.lastRerouteFailed = false;
    this.staleOriginHardReplanTried = false;
    this.clearHardReplanSpeechGuard(true);
    this.lastMovingBearing = -1;
    this.setExtraGpsMode(false);
    this.resetOffRouteTracker();
    this.clearMapRoute();
    this.emitRouteSync(false, reason);
    this.detachRouteObserver();
    if (this.navi !== null) {
      if (!preserveEngineRoute || previousMode === 'navigation' || previousMode === 'simulation') {
        try { this.navi.stopNavi(); } catch (e) { }
      }
      if (!preserveEngineRoute || previousMode === 'cruise') {
        try { this.navi.stopAimlessMode(); } catch (e) { }
        try { this.navi.removeAimlessModeListener(this.cruise); } catch (e) { }
      }
    }
    this.health = new NavigationRunHealth();
    if (this.activeGroup !== null) {
      this.activeGroup.destroy();
      this.activeGroup = null;
    }
    this.speedKmh = -1;
    this.speedUntilMs = 0;
    this.clearRoadLimit();
    this.clearCruiseData();
    this.curLat = this.curLng = 0;
    this.lastPushMs = -1;
    this.laneCount = 0;
    this.laneArrows = [];
    this.laneOpt = [];
    this.laneRec = [];
    this.lanePilotDir = 0;
    this.lastNavIcon = -1;
    this.lastSegRemainDis = -1;
    this.lastSegIndex = -1;
    this.laneUpdatedSegIndex = -1;
    this.notifyPilotDirectionHintIfChanged();
    this.clearNavCamera();
    this.lights = [];
    this.lightDist = -1;
    this.lightCount = -1;
    this.cams = [];
    if (previousMode !== 'idle') {
      const m = new NaviModel();
      if (arrived) {
        this.lastArrivalId = Math.max(Date.now(), this.lastArrivalId + 1);
        m.arrived = true;
        m.arrivalEventMs = this.lastArrivalId;
        m.amapConnected = true;
        m.act = 15;
      } else if (manualEnd) {
        m.navigationEnded = true;
      }
      if (this.mode === 'navigation') {
      this.lastNavModel = SdkRelay.copyNavModel(m);
    }
    this.ble.push(m);
      if (activeRoute) {
        this.navTextListener?.('', '', false);
      }
    }
    this.emit(arrived ? '到达目的地' : manualEnd ? '导航结束' : '已停止（SDK）');
  }

  /** 自由巡航（无目的地）：不需要算路，使用高德地图巡航数据（道路匹配定位、GPS 车速、路段限速、电子眼/设施/拥堵） */
  startCruise(): boolean {
    if (!this.init() || this.navi === null) return false;
    this.stop();
    this.mode = 'cruise';
    try {
      // 1=电子眼，2=特殊道路设施，3=电子眼+特殊道路设施
      this.navi.setCruiseDetectedMode(3);
      this.navi.addAimlessModeListener(this.cruise);
      // SDK returns void: true means the start request completed, not a GPS fix.
      this.navi.startAimlessMode(3);
      this.running = true;
      this.emit('高德巡航中（等待定位）');
      return true;
    } catch (e) {
      this.stop();
      this.emit('巡航启动失败');
      return false;
    }
  }

  stopCruise(): void {
    if (this.mode === 'cruise') this.stop();
  }

  isRunning(): boolean { return this.running; }

  getMode(): string { return this.mode; }

  isSimulation(): boolean {
    return this.mode === 'simulation' || this.mode === 'route-test';
  }

  isRealMode(): boolean {
    return this.running && (this.mode === 'cruise' || this.mode === 'navigation');
  }

  getCruiseLimit(now: number): number {
    return (this.mode === 'navigation' || this.mode === 'cruise') && this.running && this.limitKmh >= 1 &&
      this.limitKmh <= 200 && now >= this.limitObservedMs && now < this.limitUntilMs
      ? this.limitKmh : -1;
  }

  getCruiseLimitTtl(now: number): number {
    return this.getCruiseLimit(now) > 0 ? this.limitUntilMs - now : 0;
  }

  getAmapCruiseSpeedTenths(now: number): number {
    return this.mode === 'cruise' && this.running && this.amapCruiseSpeedTenths >= 0 &&
      now >= 0 && now < this.amapCruiseSpeedUntilMs
      ? this.amapCruiseSpeedTenths : -1;
  }

  getAmapCruiseSpeedUntil(now: number): number {
    return this.getAmapCruiseSpeedTenths(now) >= 0 ? this.amapCruiseSpeedUntilMs : 0;
  }

  getCruiseCameraDist(now: number): number {
    return this.mode === 'cruise' && this.running && this.cruiseCamDist > 0 && this.cruiseCamDist <= 500 &&
      now >= 0 && now < this.cruiseCamUntilMs
      ? this.cruiseCamDist : -1;
  }

  getCruiseCameraUntil(now: number): number {
    return this.getCruiseCameraDist(now) > 0 ? this.cruiseCamUntilMs : 0;
  }

  getCruiseAlert(now: number): string {
    return this.mode === 'cruise' && this.running && this.cruiseAlertText.length > 0 &&
      now >= 0 && now < this.cruiseAlertUntilMs
      ? this.cruiseAlertText : '';
  }

  getCruiseCongestion(now: number): string {
    return this.mode === 'cruise' && this.running && this.cruiseCongestionText.length > 0 &&
      now >= 0 && now < this.cruiseCongestionUntilMs
      ? this.cruiseCongestionText : '';
  }

  // ---------------------------------------------------------- 车道
  private parseLane(info: IAMapLaneInfo | null): void {
    if (info === null || info.laneCount <= 0) {
      this.laneCount = 0;
      this.laneArrows = [];
      this.laneOpt = [];
      this.laneRec = [];
      this.lanePilotDir = 0;
      this.notifyPilotDirectionHintIfChanged();
      return;
    }
    const n: number = Math.min(info.laneCount, MAX_LANES);
    const bg: Int32Array | number[] = info.backgroundLane ?? [];
    const fg: Int32Array | number[] = info.frontLane ?? [];
    const arrows: number[] = [];
    const opts: number[] = [];
    const rec: number[] = [];
    for (let i = 0; i < n; i++) {
      const rawBg: number = i < bg.length ? bg[i] : 255;
      const rawFg: number = i < fg.length ? fg[i] : 255;
      let wireCode: number = SdkRelay.toWireLaneCode(rawBg);
      if (wireCode < 0) {
        wireCode = SdkRelay.toWireLaneCode(rawFg);
      }
      if (wireCode < 0) {
        continue;
      }
      const recommended: boolean = !SdkRelay.isNullLaneAction(rawFg);
      arrows.push(wireCode);
      opts.push(recommended ? 1 : 0);
      rec.push(recommended ? SdkRelay.toLaneDirMask(rawFg) : 0);
    }
    this.laneArrows = arrows;
    this.laneOpt = opts;
    this.laneRec = rec;
    this.laneCount = arrows.length;
    this.laneUpdatedSegIndex = this.lastSegIndex;
    this.lanePilotDir = SdkRelay.resolveLanePilotDirection(fg, SdkRelay.maneuverToPilotDirection(this.lastNavIcon));
    this.notifyPilotDirectionHintIfChanged();
    console.info('[SDK] 车道 n=' + this.laneCount + ' arrow=' + arrows.join(',') +
      ' opt=' + opts.join(',') + ' rec=' + rec.join(',') + ' dir=' + this.lanePilotDir);
  }

  // ---------------------------------------------------------- 电子眼
  /** 路线上的红绿灯坐标（SDK 只给“剩下几个灯”和坐标，不给读秒） */
  private loadLights(): void {
    this.lights = [];
    if (this.navi === null) {
      return;
    }
    try {
      const path = this.navi.getNaviPath();
      if (path === null) {
        return;
      }
      const list = path.getLightList();
      if (list === null) {
        return;
      }
      for (let i = 0; i < list.length; i++) {
        const p: NaviLatLng = list[i];
        if (p !== null) {
          this.lights.push(p);
        }
      }
      console.info('[SDK] 红绿灯坐标 ' + this.lights.length + ' 个');
    } catch (e) {
      console.error('[SDK] 取红绿灯异常: ' + JSON.stringify(e));
    }
  }

  private refreshLightAhead(): void {
    if (this.lights.length === 0 || this.curLat === 0) {
      return;
    }
    let best: number = -1;
    for (let i = 0; i < this.lights.length; i++) {
      const p: NaviLatLng = this.lights[i];
      const d: number = SdkRelay.distMeters(this.curLat, this.curLng, p.latitude, p.longitude);
      if (d <= 3000 && (best < 0 || d < best)) {
        best = d;
      }
    }
    this.lightDist = best;
  }

  private loadCameras(): void {
    this.cams = [];
    if (this.navi === null) {
      return;
    }
    try {
      const path = this.navi.getNaviPath();
      if (path === null) {
        return;
      }
      const list = path.getAllCameras();
      if (list === null) {
        return;
      }
      for (let i = 0; i < list.length; i++) {
        const cam: AMapNaviCameraInfo = list[i];
        if (cam !== null) {
          this.cams.push(cam);
        }
      }
      console.info('[SDK] 电子眼 ' + this.cams.length + ' 个');
      for (let k = 0; k < this.cams.length && k < 3; k++) {
        const cc: AMapNaviCameraInfo = this.cams[k];
        console.info('[SDK] cam#' + k + ' type=' + cc.cameraType + ' camSpd=' + cc.cameraSpeed +
          ' dist=' + cc.cameraDistance + ' spdArr=' + cc.speed.join('/') +
          ' avg=' + cc.averageSpeed + ' reason=' + cc.reasonableSpeedInRemainDist);
      }
    } catch (e) {
      console.error('[SDK] 取电子眼异常: ' + JSON.stringify(e));
    }
  }

  private refreshCameraAhead(): void {
    if (this.cams.length === 0 || this.curLat === 0) {
      return;
    }
    let best: number = -1;
    let count: number = 0;
    let limitSpd: number = -1;
    let limitDist: number = -1;
    for (let i = 0; i < this.cams.length; i++) {
      const cam: AMapNaviCameraInfo = this.cams[i];
      const d: number = SdkRelay.distMeters(this.curLat, this.curLng, cam.latitude, cam.longitude);
      if (d <= 5000) {
        count++;
        if (best < 0 || d < best) {
          best = d;
        }
      }
      if (cam.cameraSpeed > 0 && (limitDist < 0 || d < limitDist)) {
        limitSpd = cam.cameraSpeed;
        limitDist = d;
      }
    }
    this.camDist = best;
    this.camCount = count;
    this.camLimit = limitSpd;
    this.camLimitDist = limitDist;
  }

  private static distMeters(lat1: number, lng1: number, lat2: number, lng2: number): number {
    const rad: number = Math.PI / 180;
    const dLat: number = (lat2 - lat1) * rad;
    const dLng: number = (lng2 - lng1) * rad;
    const a: number = Math.sin(dLat / 2) * Math.sin(dLat / 2) +
      Math.cos(lat1 * rad) * Math.cos(lat2 * rad) * Math.sin(dLng / 2) * Math.sin(dLng / 2);
    return Math.round(2 * 6371000 * Math.asin(Math.sqrt(a)));
  }

  /** Local tangent-plane shortest distance (meters) from a GPS point to the active route polyline. */
  static pointToPolylineMeters(lat: number, lon: number, points: NaviLatLng[]): number {
    if (points.length < 2 || !Number.isFinite(lat) || !Number.isFinite(lon)) return -1;
    const cosLat: number = Math.cos(lat * Math.PI / 180);
    const mPerDegLat: number = 111320;
    const mPerDegLon: number = 111320 * cosLat;
    let minSq: number = Number.POSITIVE_INFINITY;
    for (let i = 0; i < points.length - 1; i++) {
      const a: NaviLatLng = points[i];
      const b: NaviLatLng = points[i + 1];
      const ax: number = (a.longitude - lon) * mPerDegLon;
      const ay: number = (a.latitude - lat) * mPerDegLat;
      const bx: number = (b.longitude - lon) * mPerDegLon;
      const by: number = (b.latitude - lat) * mPerDegLat;
      const dx: number = bx - ax;
      const dy: number = by - ay;
      const lenSq: number = dx * dx + dy * dy;
      let t: number = 0;
      if (lenSq > 1e-6) {
        t = -(ax * dx + ay * dy) / lenSq;
        if (t < 0) t = 0;
        else if (t > 1) t = 1;
      }
      const px: number = ax + t * dx;
      const py: number = ay + t * dy;
      const dSq: number = px * px + py * py;
      if (dSq < minSq) minSq = dSq;
    }
    return Number.isFinite(minSq) ? Math.round(Math.sqrt(minSq)) : -1;
  }

  private resetOffRouteTracker(): void {
    this.lastOffRouteCheckMs = -1;
    this.lastOffRouteSource = '';
    this.offRouteSinceMs = -1;
    this.offRouteAnchorLat = 0;
    this.offRouteAnchorLon = 0;
    this.offRouteStartChanges = -1;
    this.lastOffRouteLogMs = -1;
  }

  private clearRerouteTimer(): void {
    if (this.rerouteTimer !== -1) {
      clearTimeout(this.rerouteTimer);
      this.rerouteTimer = -1;
    }
  }

  private armRerouteTimer(delayMs: number): void {
    this.clearRerouteTimer();
    const session: number = this.routeSession;
    this.rerouteTimer = setTimeout(() => {
      this.rerouteTimer = -1;
      if (session !== this.routeSession) return;
      const now: number = monotonicMs();
      if (now >= 0) this.checkPendingRerouteTimeout(now);
    }, delayMs);
  }

  private checkPendingRerouteTimeout(now: number): void {
    if (!this.running || this.mode !== 'navigation') return;
    if (this.rerouteHardActive) {
      if (this.rerouteHardStartMs >= 0 && now - this.rerouteHardStartMs >= REROUTE_HARD_TIMEOUT_MS) {
        this.recoverFromFailedHardReplan('timeout');
      }
      return;
    }
    const stage1Limit: number = this.rerouteWatchdogStage1 ? REROUTE_STAGE1_TIMEOUT_MS : REROUTE_STAGE1_TIMEOUT_MS + 2000;
    if (this.reroutingInFlight && this.rerouteStage1Ms >= 0 &&
      now - this.rerouteStage1Ms >= stage1Limit) {
      this.triggerHardReplan(now, 'stage1_timeout', -1);
    }
  }

  private clearHardReplanSpeechGuard(resumeVoice: boolean): void {
    if (this.hardReplanAnnounceTimer !== -1) {
      clearTimeout(this.hardReplanAnnounceTimer);
      this.hardReplanAnnounceTimer = -1;
    }
    if (this.hardReplanSpeakTimer !== -1) {
      clearTimeout(this.hardReplanSpeakTimer);
      this.hardReplanSpeakTimer = -1;
    }
    const wasSuppressed: boolean = this.suppressHardReplanStartSpeech;
    this.suppressHardReplanStartSpeech = false;
    this.hardReplanRerouteSpoken = false;
    this.hardReplanAnnouncePending = false;
    if (resumeVoice && wasSuppressed && this.navi !== null) {
      try { this.navi.startSpeak(); } catch (_) { }
    }
  }

  private playHardReplanRerouteVoiceOnce(): void {
    if (!this.hardReplanAnnouncePending || this.hardReplanRerouteSpoken || this.navi === null) return;
    this.hardReplanRerouteSpoken = true;
    this.hardReplanAnnouncePending = false;
    if (this.hardReplanAnnounceTimer !== -1) {
      clearTimeout(this.hardReplanAnnounceTimer);
      this.hardReplanAnnounceTimer = -1;
    }
    try { this.navi.playTTS('已为您重新规划路线', true); } catch (_) { }
  }

  /**
   * 偏航硬重算后无缝续接导航，避免高德 SDK 将 stopNavi+startNavi 判定成「重新开始导航」并播报「开始导航，全程…」。
   */
  private restartNaviSilentlyForReroute(announceReroute: boolean): boolean {
    if (this.navi === null) return false;
    this.clearHardReplanSpeechGuard(false);
    const session: number = this.routeSession;
    this.suppressHardReplanStartSpeech = true;
    this.hardReplanRerouteSpoken = false;
    this.hardReplanAnnouncePending = announceReroute;
    try { this.navi.stopSpeak(); } catch (_) { }
    try { this.navi.setCameraInfoUpdateEnabled(true); } catch (_) { }
    try { this.navi.setTrafficStatusUpdateEnabled(true); } catch (_) { }
    if (this.extraGpsActive) {
      try { this.navi.setIsUseExtraGPSData(true); } catch (_) { }
    }
    let started: boolean = false;
    try { started = this.navi.startNavi(this.wantType); } catch (_) { started = false; }
    // startNavi 可能在原生层重置播报开关，同步再停一次自动导航播报以阻断异步 NAVI_START_TEXT
    try { this.navi.stopSpeak(); } catch (_) { }
    if (started && announceReroute) {
      this.hardReplanAnnounceTimer = setTimeout(() => {
        this.hardReplanAnnounceTimer = -1;
        if (session !== this.routeSession || !this.running || this.mode !== 'navigation') return;
        this.playHardReplanRerouteVoiceOnce();
      }, HARD_REPLAN_ANNOUNCE_DELAY_MS);
    } else {
      this.hardReplanAnnouncePending = false;
    }
    this.hardReplanSpeakTimer = setTimeout(() => {
      this.hardReplanSpeakTimer = -1;
      if (session !== this.routeSession) return;
      this.clearHardReplanSpeechGuard(true);
    }, HARD_REPLAN_SPEAK_SUPPRESS_MS);
    return started;
  }

  handleNavigationText(text: string | null, type: number): void {
    const clean: string = text ? text.trim() : '';
    let isStartType: boolean = false;
    try { isStartType = type === NaviTTSType.NAVI_START_TEXT; } catch (_) { }
    const isStartText: boolean = clean.includes('开始导航') || clean.includes('导航开始') ||
      (this.suppressHardReplanStartSpeech && clean.includes('全程') && (clean.includes('公里') || clean.includes('米')));
    const isEndText: boolean = clean.includes('导航结束') || clean.includes('结束导航');
    let isEndType: boolean = false;
    try { isEndType = type === NaviTTSType.NAVI_END_TEXT; } catch (_) { }
    if (this.suppressHardReplanStartSpeech && this.rerouteHardActive && (isEndType || isEndText)) {
      try { this.navi?.stopSpeak(); } catch (_) { }
      hilog.info(0x0001, 'SdkRelay', 'tts_suppress_end session=%{public}d type=%{public}d text=%{public}s',
        this.routeSession, type, clean.slice(0, 32));
      return;
    }
    if (this.suppressHardReplanStartSpeech && (isStartType || isStartText)) {
      try { this.navi?.stopSpeak(); } catch (_) { }
      hilog.info(0x0001, 'SdkRelay', 'tts_suppress_start session=%{public}d type=%{public}d text=%{public}s',
        this.routeSession, type, clean.slice(0, 32));
      this.playHardReplanRerouteVoiceOnce();
      if (this.hardReplanSpeakTimer !== -1) {
        clearTimeout(this.hardReplanSpeakTimer);
      }
      const session: number = this.routeSession;
      this.hardReplanSpeakTimer = setTimeout(() => {
        this.hardReplanSpeakTimer = -1;
        if (session !== this.routeSession) return;
        this.clearHardReplanSpeechGuard(true);
      }, HARD_REPLAN_SPEAK_RESUME_AFTER_START_MS);
      return;
    }
    if (clean.length > 0) {
      hilog.info(0x0001, 'SdkRelay', 'tts_text type=%{public}d text=%{public}s', type, clean.slice(0, 36));
    }
  }

  private recoverFromFailedHardReplan(reason: string): void {
    this.clearRerouteTimer();
    if (this.pendingCalcKind === 'reroute') {
      this.pendingCalcKind = 'none';
      this.pendingCalcSession = 0;
      this.pendingCalcSelected = null;
    }
    this.rerouteHardActive = false;
    this.rerouteHardStartMs = -1;
    this.rerouteStage1Ms = -1;
    this.rerouteWatchdogStage1 = false;
    this.reroutingInFlight = false;
    this.lastRerouteFailed = true;
    const now: number = monotonicMs();
    if (now >= 0) this.lastRerouteTriggerMs = now;
    hilog.warn(0x0001, 'SdkRelay', 'hard_replan_recover session=%{public}d reason=%{public}s',
      this.routeSession, reason);
    if (this.running && this.mode === 'navigation' && this.navi !== null) {
      this.restartNaviSilentlyForReroute(false);
      if (!this.offRouteActive && this.routePoints.length >= 2) {
        if (this.routeLightNodes.length === 0) this.updateMapRoute(null, this.tripCompletedMeters, false);
        const curD: number = this.computeCurrentRouteDistM();
        this.emitRouteSync(true, 'reroute_recover', curD >= 0 ? curD : 0);
      }
    }
    this.notifyPilotDirectionHintIfChanged();
  }

  private triggerHardReplan(now: number, reason: string, distMeters: number): void {
    if (this.navi === null || !this.running || this.mode !== 'navigation' || this.rerouteHardActive) return;
    const originCoord: NaviLatLng | null = this.lastSystemGcj ?? this.reroutePendingOrigin ?? this.lastKnownOrigin;
    const dest: DestinationCandidate | null = this.activeDestination;
    if (dest === null || originCoord === null || !this.validPoint(originCoord.latitude, originCoord.longitude)) {
      this.clearRerouteTimer();
      this.rerouteStage1Ms = -1;
      this.reroutingInFlight = false;
      this.notifyPilotDirectionHintIfChanged();
      return;
    }
    let destCoord: NaviLatLng | null = null;
    if (dest.latitude !== null && dest.longitude !== null && this.validPoint(dest.latitude, dest.longitude)) {
      destCoord = new NaviLatLng(dest.latitude, dest.longitude);
    }
    const poiId: string | null = dest.id.trim().length > 0 ? dest.id.trim() : null;
    if (destCoord === null && poiId === null) {
      this.clearRerouteTimer();
      this.rerouteStage1Ms = -1;
      this.reroutingInFlight = false;
      this.notifyPilotDirectionHintIfChanged();
      return;
    }
    const strategy: number = this.resolvePlanningStrategy();
    this.clearRerouteTimer();
    this.rerouteStage1Ms = -1;
    this.rerouteWatchdogStage1 = false;
    this.rerouteHardActive = true;
    this.rerouteHardStartMs = now;
    this.reroutingInFlight = true;
    this.lastRerouteTriggerMs = now;
    this.pendingCalcKind = 'reroute';
    this.pendingCalcSession = this.routeSession;
    this.pendingCalcSelected = dest;
    this.routeLightNodes = [];
    this.stepEndDistances = [];
    this.emitRouteSync(false, 'reroute_start');
    hilog.warn(0x0001, 'SdkRelay', 'yaw_watchdog_hard_replan session=%{public}d reason=%{public}s dist_m=%{public}d',
      this.routeSession, reason, distMeters);
    this.emit('偏航重算中，正在重新规划路线');
    this.suppressHardReplanStartSpeech = true;
    try { this.navi.stopSpeak(); } catch (_) { }
    try { this.navi.stopNavi(); } catch (_) { }
    let submitted: number = 0;
    try {
      const originPoi = new NaviPoi('当前位置', new NaviLatLng(originCoord.latitude, originCoord.longitude), null);
      const destPoi = new NaviPoi(dest.name, destCoord, poiId);
      this.applyVehicleProfile();
      submitted = this.submitEngineCalc(originPoi, destPoi, strategy);
    } catch (_) {
      submitted = 0;
    }
    if (submitted > 0) {
      this.armRerouteTimer(REROUTE_HARD_TIMEOUT_MS);
    } else {
      this.recoverFromFailedHardReplan('submit_rejected');
    }
  }

  private triggerWatchdogReroute(now: number, distMeters: number, movedMeters: number, lat: number, lon: number): void {
    if (this.navi === null || !this.running || this.mode !== 'navigation') return;
    this.lastRerouteTriggerMs = now;
    this.reroutingInFlight = true;
    this.rerouteStage1Ms = now;
    this.rerouteWatchdogStage1 = true;
    this.reroutePendingOrigin = new NaviLatLng(lat, lon);
    this.lastNavModel = null;
    this.currentRoadClass = -1;
    this.currentRoadType = -1;
    this.clearRoadLimit();
    this.clearNavCamera();
    this.handleHideLane();
    this.lastNavIcon = -1;
    this.lastSegRemainDis = -1;
    this.lastSegIndex = -1;
    this.laneUpdatedSegIndex = -1;
    this.routeLightNodes = [];
    this.stepEndDistances = [];
    this.emitRouteSync(false, 'reroute_start');
    this.notifyPilotDirectionHintIfChanged();
    hilog.warn(0x0001, 'SdkRelay', 'yaw_watchdog_recalc session=%{public}d dist_m=%{public}d moved_m=%{public}d extra_gps=%{public}d',
      this.routeSession, distMeters, movedMeters, this.extraGpsActive ? 1 : 0);
    this.emit('检测到偏航，正在重新规划路线');
    const strategy: number = this.resolvePlanningStrategy();
    let triggered: boolean = false;
    try {
      triggered = this.navi.reCalculateRoute(strategy);
    } catch (_) {
      triggered = false;
    }
    if (triggered) {
      this.armRerouteTimer(REROUTE_STAGE1_TIMEOUT_MS);
    } else {
      this.triggerHardReplan(now, 'recalc_rejected', distMeters);
    }
  }

  private checkOffRoute(lat: number, lon: number, now: number, source: string = 'sdk'): void {
    if (!this.running || this.mode !== 'navigation' || this.routePoints.length < 2) return;
    const sameOrLowerPriority: boolean = !(source === 'gnss' && this.lastOffRouteSource !== 'gnss');
    if (sameOrLowerPriority && this.lastOffRouteCheckMs >= 0 && now - this.lastOffRouteCheckMs < 900) return;
    this.lastOffRouteCheckMs = now;
    this.lastOffRouteSource = source;
    this.checkPendingRerouteTimeout(now);
    const distMeters: number = SdkRelay.pointToPolylineMeters(lat, lon, this.routePoints);
    if (distMeters < 0) return;
    if (distMeters < OFF_ROUTE_ON_METERS) {
      this.offRouteSinceMs = -1;
      this.offRouteAnchorLat = 0;
      this.offRouteAnchorLon = 0;
      this.offRouteStartChanges = -1;
      this.lastOffRouteLogMs = -1;
      this.staleOriginHardReplanTried = false;
      if (this.offRouteActive) {
        this.offRouteActive = false;
        if (this.routeLightNodes.length === 0 && this.routePoints.length >= 2) {
          this.updateMapRoute(null, this.tripCompletedMeters, false);
        }
        this.notifyPilotDirectionHintIfChanged();
        const curD: number = this.computeCurrentRouteDistM();
        this.emitRouteSync(true, 'back_on_route', curD >= 0 ? curD : 0);
      }
      return;
    }
    if (distMeters < OFF_ROUTE_TRIGGER_METERS) {
      return;
    }
    this.reroutePendingOrigin = new NaviLatLng(lat, lon);
    if (this.offRouteSinceMs < 0) {
      this.offRouteSinceMs = now;
      this.offRouteAnchorLat = lat;
      this.offRouteAnchorLon = lon;
      this.offRouteStartChanges = this.health.distanceChanges;
      return;
    }
    const offDurationMs: number = now - this.offRouteSinceMs;
    const movedMeters: number = SdkRelay.distMeters(this.offRouteAnchorLat, this.offRouteAnchorLon, lat, lon);
    const remainFrozen: boolean = this.health.distanceChanges === this.offRouteStartChanges;
    if (this.lastOffRouteLogMs < 0 || now - this.lastOffRouteLogMs >= 5000) {
      this.lastOffRouteLogMs = now;
      hilog.info(0x0001, 'SdkRelay', 'off_route_probe src=%{public}s dist_m=%{public}d moved_m=%{public}d off_ms=%{public}d frozen=%{public}d rerouting=%{public}d extra_gps=%{public}d',
        source, distMeters, movedMeters, offDurationMs, remainFrozen ? 1 : 0,
        this.reroutingInFlight ? 1 : 0, this.extraGpsActive ? 1 : 0);
    }
    if (!this.offRouteActive && (offDurationMs >= OFF_ROUTE_HINT_MS || movedMeters >= OFF_ROUTE_HINT_MOVED_METERS)) {
      this.offRouteActive = true;
      this.emitRouteSync(false, 'off_route');
      this.notifyPilotDirectionHintIfChanged();
    }
    const farOffRoute: boolean = distMeters >= OFF_ROUTE_HARD_DIST_METERS;
    const cooldownLimit: number = this.lastRerouteFailed ? OFF_ROUTE_FAIL_COOLDOWN_MS : OFF_ROUTE_RECALC_COOLDOWN_MS;
    const cooldownReady: boolean = this.lastRerouteTriggerMs < 0 ||
      now - this.lastRerouteTriggerMs >= cooldownLimit;
    const fastOffRouteReady: boolean = offDurationMs >= OFF_ROUTE_RECALC_MS &&
      movedMeters >= OFF_ROUTE_RECALC_MOVED_METERS;
    const slowOffRouteReady: boolean = remainFrozen && distMeters >= OFF_ROUTE_SLOW_DIST_METERS &&
      offDurationMs >= OFF_ROUTE_SLOW_MS && movedMeters >= OFF_ROUTE_SLOW_MOVED_METERS;
    if (!this.reroutingInFlight && !this.rerouteHardActive && (remainFrozen || farOffRoute) && cooldownReady &&
      (fastOffRouteReady || slowOffRouteReady)) {
      this.triggerWatchdogReroute(now, distMeters, movedMeters, lat, lon);
    }
  }

  // ---------------------------------------------------------- 推送
  private pushNaviInfo(info: INaviInfo, now: number, inner: boolean): void {
    if (this.lastPushMs >= 0 && now - this.lastPushMs < 400) {
      return;
    }
    if (this.mode === 'simulation') {
      const h = this.health;
      // The public and main-route callbacks can describe the same SDK observation.
      // Use main-route data only to fill a quiet public stream, and only on a new cue.
      if (inner && h.lastPublicMs >= 0 && now - h.lastPublicMs < 2000) return;
      const cue = [info.pathID, info.mCurSegIndex, info.mCurLinkIndex, info.mCurPointIndex,
        info.mIcon, info.mSegRemainDis, info.mRouteRemainDis, info.mRouteRemainTime].join('/');
      if (cue === h.lastEmulatorCue && (inner || h.lastWasInner)) {
        if (!inner) h.lastWasInner = false;
        return;
      }
      h.lastEmulatorCue = cue;
      h.lastWasInner = inner;
    }
    this.lastPushMs = now;
    this.updateMapGuidance(info);
    this.refreshCurrentLinkMeta(info);
    // Clear stale intersection lanes when advancing onto a new road segment if SDK omitted/delayed hideLaneInfo().
    const curSegIndex: number = typeof info.mCurSegIndex === 'number' && Number.isFinite(info.mCurSegIndex) ?
      Math.floor(info.mCurSegIndex) : -1;
    const segIndexChanged: boolean = this.lastSegIndex >= 0 && curSegIndex >= 0 && curSegIndex !== this.lastSegIndex;
    const passedIntersectionJump: boolean = curSegIndex < 0 && this.lastSegRemainDis >= 0 &&
      this.lastSegRemainDis <= 80 && Number.isFinite(info.mSegRemainDis) &&
      info.mSegRemainDis > this.lastSegRemainDis + 150;
    if ((segIndexChanged || passedIntersectionJump) && (this.laneCount > 0 || this.lanePilotDir !== 0) &&
      (curSegIndex < 0 || this.laneUpdatedSegIndex !== curSegIndex)) {
      this.handleHideLane();
    }
    if (curSegIndex >= 0) {
      this.lastSegIndex = curSegIndex;
    }
    const m = new NaviModel();
    m.navActive = true;
    m.amapConnected = true;
    m.act = info.mIcon;
    this.lastNavIcon = info.mIcon;
    m.remainMeters = info.mRouteRemainDis;
    if (Number.isFinite(info.mRouteRemainDis) && info.mRouteRemainDis >= 0) {
      const remRounded: number = Math.round(info.mRouteRemainDis);
      if (remRounded > 0) {
        if (this.segmentBaseTotalMeters <= 0 || remRounded > this.segmentBaseTotalMeters) {
          this.segmentBaseTotalMeters = remRounded;
        }
        this.lastKnownRemainMeters = remRounded;
      }
      const tripTotal: number = this.segmentBaseTotalMeters > 0 ?
        (this.tripCompletedMeters + this.segmentBaseTotalMeters) : remRounded;
      if (tripTotal > 0) {
        this.routeTotalMeters = Math.max(tripTotal, remRounded);
      }
    }
    m.totalMeters = this.routeTotalMeters;
    m.trafficBar = this.routeTrafficBar;
    m.remainSeconds = info.mRouteRemainTime;
    m.eta = etaFrom(info.mRouteRemainTime);
    m.nextMeters = info.mSegRemainDis;
    this.lastSegRemainDis = Number.isFinite(info.mSegRemainDis) && info.mSegRemainDis >= 0 ?
      Math.round(info.mSegRemainDis) : -1;
    if (this.mode === 'navigation' && !this.reroutingInFlight && !this.offRouteActive &&
      this.routeTotalMeters > 8000) {
      const curD: number = this.computeCurrentRouteDistM();
      if (curD >= 0 && curD - this.lastRouteSyncDistM >= 4000) {
        this.emitRouteSync(true, 'progress', curD);
      }
    }
    this.notifyPilotDirectionHintIfChanged();
    m.road = info.mCurRoadName || '-';
    m.nextRoad = info.mNextRoadName || '-';
    if (now < this.speedUntilMs && this.speedKmh >= 0) {
      m.speed = this.speedKmh;
    } else if (this.mode === 'navigation' && now < this.fallbackSpeedUntilMs && this.fallbackSpeedKmh >= 0) {
      m.speed = this.fallbackSpeedKmh;
    } else {
      m.speed = -1;
    }
    if (info.routeRemainLightCount !== undefined) {
      m.lights = info.routeRemainLightCount;
      this.lightCount = info.routeRemainLightCount;
    }
    // Navigation page speed limit stays active for the posted real road section until SDK clears it
    // (speed=0, route recalculate, or stop). Cruise cr_lim keeps its independent 5-second lease.
    if (this.mode === 'navigation' && this.limitKmh >= 1 && this.limitKmh <= 200) {
      m.speedLimit = this.limitKmh;
    }
    if (this.laneCount > 0 && this.laneArrows.length > 0) {
      m.laneArrows = this.laneArrows.slice();
      m.laneOpt = this.laneOpt.slice();
      m.laneRecDir = this.laneRec.slice();
      m.laneCur = -1;
    }
    if (this.camCount > 0 && this.camDist > 0 && this.camDist <= 500 && now < this.navCamUntilMs) {
      m.camCount = this.camCount;
      m.camDist = this.camDist;
    } else if (this.camCount > 0 && now >= this.navCamUntilMs) {
      this.clearNavCamera();
    }
    if (this.mode === 'navigation') {
      this.lastNavModel = SdkRelay.copyNavModel(m);
    }
    this.ble.push(m);
    this.navTextListener?.(m.road, m.nextRoad, true);
    const h = this.health;
    h.submitted++;
    if (h.lastDistance >= 0 && h.lastDistance !== m.remainMeters) h.distanceChanges++;
    h.lastDistance = m.remainMeters;
    const progressLabel = this.mode === 'simulation' ? '模拟导航中 ' : '导航中 ';
    this.emit(progressLabel + m.road + ' ' + m.remainMeters + 'm ' + m.speed + 'km/h 限' + m.speedLimit +
      ' 道' + this.laneCount + ' 眼' + this.camCount + ' 灯' + this.lightCount + '/' + this.lightDist + 'm');
  }

  handleInitSuccess(listener: SdkListener): void {
    if (listener !== this.listener || this.disposed) return;
    this.sdkReady = true;
    const continuation = this.onReady;
    this.onReady = null;
    const previewContinuation = this.onPreviewReady;
    this.onPreviewReady = null;
    if (continuation !== null) continuation();
    if (previewContinuation !== null) previewContinuation();
    if (continuation === null && previewContinuation === null && this.mode === 'idle') this.emit('高德导航已就绪');
  }

  handleInitFailure(listener: SdkListener): void {
    if (listener !== this.listener || this.disposed) return;
    this.failPreview(this.previewSession, '高德导航初始化失败，请检查网络与应用授权后重试');
    this.failPlan('高德导航初始化失败，请检查网络与应用授权后重试');
    this.releaseEngine();
  }

  handleStartNavi(type: number): void {
    if (this.mode !== 'navigation' && this.mode !== 'simulation') return;
    if (type !== this.wantType || (!this.activeRouteOwned && this.activeGroup === null)) return;
    this.running = true;
  }

  handleNaviInfo(info: INaviInfo | null, inner: boolean = false): void {
    if (!this.running || (this.mode !== 'navigation' && this.mode !== 'simulation')) return;
    const h = this.health;
    if (inner) h.innerCount++; else h.publicCount++;
    const now: number = monotonicMs();
    if (info !== null && now >= 0 && Number.isFinite(info.mRouteRemainDis) && info.mRouteRemainDis >= 0 &&
      Number.isFinite(info.mRouteRemainTime) && info.mRouteRemainTime >= 0 &&
      (!inner || info.mRouteRemainDis > 0 || info.mRouteRemainTime > 0)) {
      h.lastGuidanceMs = now;
      if (!inner) h.lastPublicMs = now;
      this.pushNaviInfo(info, now, inner);
    }
    this.reportNavigationHealth();
  }

  static extractCalcErrorCode(result: IAMapCalcRouteResult | null | undefined, fallback: number = -1): number {
    if (result === null || result === undefined) return fallback;
    if (typeof result.errorCode === 'number' && Number.isFinite(result.errorCode)) {
      return result.errorCode;
    }
    return fallback;
  }

  handleCalculateRouteSuccess(routeResult: IAMapCalcRouteResult | null = null): void {
    if (this.pendingCalcKind === 'preview') {
      const session: number = this.pendingCalcSession;
      this.pendingCalcKind = 'none';
      this.pendingCalcSession = 0;
      this.pendingCalcSelected = null;
      if (session !== this.previewSession || this.previewTimer === -1 ||
        this.mode === 'navigation' || this.mode === 'simulation') {
        return;
      }
      this.clearPreviewTimeout();
      const extracted: [RouteCandidateInfo[], number] = this.extractEngineCandidates();
      const candidates: RouteCandidateInfo[] = extracted[0];
      const selectedIndex: number = extracted[1];
      hilog.info(0x0001, 'SdkRelay', 'preview_ok session=%{public}d count=%{public}d selected=%{public}d engine=1',
        session, candidates.length, selectedIndex);
      if (candidates.length === 0) {
        this.failPreview(session, '未获取到可用候选路线，请重试');
        return;
      }
      this.previewGroup = null;
      this.previewEngineReady = true;
      this.previewState = {
        status: 'ready',
        destination: this.previewDestination,
        candidates: candidates,
        selectedIndex: selectedIndex,
        message: ''
      };
      this.emitRoutePreview();
      return;
    }
    if (this.pendingCalcKind === 'direct') {
      const session: number = this.pendingCalcSession;
      const selected: DestinationCandidate | null = this.pendingCalcSelected;
      this.pendingCalcKind = 'none';
      this.pendingCalcSession = 0;
      this.pendingCalcSelected = null;
      if (session !== this.routeSession || this.routeTimer === -1) {
        return;
      }
      this.startEngineNavigation(session, selected);
      return;
    }
    if (this.pendingCalcKind === 'reroute') {
      const session: number = this.pendingCalcSession;
      this.pendingCalcKind = 'none';
      this.pendingCalcSession = 0;
      this.pendingCalcSelected = null;
      this.clearRerouteTimer();
      if (session !== this.routeSession || !this.running || this.mode !== 'navigation') {
        this.rerouteHardActive = false;
        this.rerouteHardStartMs = -1;
        return;
      }
      // 保持 rerouteHardActive=true 直到 handleRecalculatedPath('hard_replan') 统一提交，
      // 避免 applyEngineRouteSelection / startNavi 同步触发 select_route/update_path 抢跑重复更新。
      const extracted: [RouteCandidateInfo[], number] = this.extractEngineCandidates();
      const candidates: RouteCandidateInfo[] = extracted[0];
      if (candidates.length > 0) {
        this.applyEngineRouteSelection(candidates[0]);
      }
      try { this.navi?.setMultipleRouteNaviMode(false); } catch (_) { }
      const started: boolean = this.restartNaviSilentlyForReroute(true);
      this.handleRecalculatedPath('hard_replan');
      this.emit('已重新规划路线');
      hilog.info(0x0001, 'SdkRelay', 'hard_replan_ok session=%{public}d started=%{public}d points=%{public}d total_m=%{public}d',
        session, started ? 1 : 0, this.routePoints.length, this.routeTotalMeters);
      return;
    }
    const calcType: number = routeResult !== null && routeResult !== undefined &&
      typeof routeResult.calcRouteType === 'number' && Number.isFinite(routeResult.calcRouteType) ?
      routeResult.calcRouteType : 0;
    this.handleRecalculatedPath('calc_success:' + calcType);
  }

  handleCalculateRouteFailure(errorCode: number, source: string = 'code'): void {
    if (this.pendingCalcKind === 'preview') {
      const session: number = this.pendingCalcSession;
      this.pendingCalcKind = 'none';
      this.pendingCalcSession = 0;
      this.pendingCalcSelected = null;
      if (session === this.previewSession && this.previewTimer !== -1) {
        hilog.warn(0x0001, 'SdkRelay', 'preview_fail session=%{public}d code=%{public}d source=%{public}s',
          session, errorCode, source);
        this.failPreview(session, this.explainRouteFailure(errorCode));
      }
      return;
    }
    if (this.pendingCalcKind === 'direct') {
      const session: number = this.pendingCalcSession;
      this.pendingCalcKind = 'none';
      this.pendingCalcSession = 0;
      this.pendingCalcSelected = null;
      if (session === this.routeSession && this.routeTimer !== -1) {
        this.failPlan(this.explainRouteFailure(errorCode));
      }
      return;
    }
    if (this.pendingCalcKind === 'reroute') {
      hilog.warn(0x0001, 'SdkRelay', 'hard_replan_fail session=%{public}d code=%{public}d source=%{public}s',
        this.routeSession, errorCode, source);
      this.recoverFromFailedHardReplan('code:' + errorCode);
      return;
    }
    if (this.running && (this.mode === 'navigation' || this.mode === 'simulation')) {
      const wasWatchdogStage1: boolean = this.rerouteWatchdogStage1;
      this.clearRerouteTimer();
      this.rerouteStage1Ms = -1;
      this.rerouteWatchdogStage1 = false;
      this.reroutingInFlight = false;
      this.notifyPilotDirectionHintIfChanged();
      hilog.warn(0x0001, 'SdkRelay', 'reroute_fail session=%{public}d code=%{public}d source=%{public}s',
        this.routeSession, errorCode, source);
      if (this.mode === 'navigation' && wasWatchdogStage1) {
        const now: number = monotonicMs();
        if (now >= 0) this.triggerHardReplan(now, 'stage1_fail:' + errorCode, -1);
      } else if (this.mode === 'navigation' && !this.offRouteActive && this.routePoints.length >= 2) {
        if (this.routeLightNodes.length === 0) this.updateMapRoute(null, this.tripCompletedMeters, false);
        const curD: number = this.computeCurrentRouteDistM();
        this.emitRouteSync(true, 'reroute_recover', curD >= 0 ? curD : 0);
        this.notifyPilotDirectionHintIfChanged();
      } else {
        this.lastRerouteFailed = true;
      }
    }
  }

  handleRerouteEvent(reason: string, type: number = -1): void {
    if (!this.running || (this.mode !== 'navigation' && this.mode !== 'simulation')) return;
    const now: number = monotonicMs();
    if (now >= 0) {
      this.lastRerouteTriggerMs = now;
      if (this.mode === 'navigation' && !this.rerouteHardActive) {
        this.rerouteStage1Ms = now;
        this.armRerouteTimer(REROUTE_STAGE1_TIMEOUT_MS + 2000);
      }
    }
    this.reroutingInFlight = true;
    this.lastNavModel = null;
    this.currentRoadClass = -1;
    this.currentRoadType = -1;
    this.clearRoadLimit();
    this.clearNavCamera();
    this.handleHideLane();
    this.lastNavIcon = -1;
    this.lastSegRemainDis = -1;
    this.lastSegIndex = -1;
    this.laneUpdatedSegIndex = -1;
    this.routeLightNodes = [];
    this.stepEndDistances = [];
    this.emitRouteSync(false, 'reroute_start');
    this.notifyPilotDirectionHintIfChanged();
    hilog.info(0x0001, 'SdkRelay', 'reroute_start reason=%{public}s type=%{public}d session=%{public}d',
      reason, type, this.routeSession);
    if (reason === 'yaw' || type === 2) {
      this.emit('已偏航，正在重新规划路线');
    }
  }

  handleSuggestChangePath(newPathId: number, oldPathId: number, saveTime: number): void {
    if (!this.running || this.mode !== 'navigation') return;
    hilog.info(0x0001, 'SdkRelay', 'suggest_change_path new=%{public}d old=%{public}d save_s=%{public}d',
      newPathId, oldPathId, saveTime);
  }

  handleRecalculatedPath(reason: string = 'recalc'): void {
    if (!this.running || (this.mode !== 'navigation' && this.mode !== 'simulation')) return;
    if ((this.pendingCalcKind === 'reroute' || this.rerouteHardActive) && reason !== 'hard_replan') {
      hilog.info(0x0001, 'SdkRelay', 'route_updated_deferred reason=%{public}s session=%{public}d',
        reason, this.routeSession);
      return;
    }
    // The engine publishes the new main path after a yaw, traffic, strategy replan or multi-path switch.
    const prevPointsSig: string = this.routePointsSig;
    const prevSegBase: number = this.segmentBaseTotalMeters;
    const prevRemain: number = this.lastKnownRemainMeters;
    const prevCompleted: number = this.tripCompletedMeters;
    const prevTotalMeters: number = this.routeTotalMeters;
    const prevTrafficBar: string = this.routeTrafficBar;
    const deltaTraveled: number = (prevSegBase > 0 && prevRemain >= 0) ? Math.max(0, prevSegBase - prevRemain) : 0;
    const candidateCompleted: number = prevCompleted + deltaTraveled;
    this.lastNavModel = null;
    this.currentRoadName = '';
    this.currentRoadClass = -1;
    this.currentRoadType = -1;
    this.clearRoadLimit();
    this.clearNavCamera();
    this.handleHideLane();
    this.lastNavIcon = -1;
    this.lastSegRemainDis = -1;
    this.lastSegIndex = -1;
    this.laneUpdatedSegIndex = -1;
    this.routeTrafficBar = '';
    this.routePointsSig = '';
    this.routeSegmentsSig = '';
    const newPathLen: number = this.updateMapRoute(null, candidateCompleted, false);
    this.loadCameras();
    this.loadLights();
    const routeChanged: boolean = (this.routePointsSig.length > 0 && this.routePointsSig !== prevPointsSig) ||
      (newPathLen > 0 && newPathLen !== prevSegBase);
    const prematureSelectOrUpdate: boolean = reason.startsWith('select_route:') || reason === 'update_path';
    const authoritative: boolean = !prematureSelectOrUpdate || routeChanged;
    if (authoritative) {
      // Guard against AMap reCalculateRoute planning from a stale road-snapped origin (e.g. 2026-12-09 07:22:14 341m gap)
      // BEFORE committing tripCompletedMeters or accepting the stale route.
      const liveGcj: NaviLatLng | null = this.lastSystemGcj;
      if (this.mode === 'navigation' && reason !== 'hard_replan' && !this.staleOriginHardReplanTried &&
        liveGcj !== null && this.routePoints.length >= 2) {
        const postDist: number = SdkRelay.pointToPolylineMeters(liveGcj.latitude, liveGcj.longitude, this.routePoints);
        if (postDist >= STALE_RECALC_ORIGIN_METERS) {
          this.staleOriginHardReplanTried = true;
          if (prevTotalMeters > 0) this.routeTotalMeters = prevTotalMeters;
          this.routeTrafficBar = prevTrafficBar;
          const now: number = monotonicMs();
          hilog.warn(0x0001, 'SdkRelay', 'stale_recalc_origin session=%{public}d dist_m=%{public}d reason=%{public}s',
            this.routeSession, postDist, reason);
          if (now >= 0) {
            this.triggerHardReplan(now, 'stale_recalc_origin', postDist);
            this.notifyPilotDirectionHintIfChanged();
            return;
          }
        }
      }
      this.tripCompletedMeters = candidateCompleted;
      if (newPathLen > 0) {
        this.segmentBaseTotalMeters = newPathLen;
        this.lastKnownRemainMeters = newPathLen;
        this.routeTotalMeters = this.tripCompletedMeters + newPathLen;
      } else {
        this.segmentBaseTotalMeters = -1;
        this.lastKnownRemainMeters = -1;
        this.routeTotalMeters = -1;
      }
      this.clearRerouteTimer();
      this.rerouteStage1Ms = -1;
      this.rerouteWatchdogStage1 = false;
      this.rerouteHardActive = false;
      this.rerouteHardStartMs = -1;
      this.reroutingInFlight = false;
      this.offRouteActive = false;
      this.lastRerouteFailed = false;
      this.resetOffRouteTracker();
      if (reason === 'hard_replan') {
        this.staleOriginHardReplanTried = false;
      }
      if (this.mode === 'navigation') {
        this.emitRouteSync(true, reason === 'hard_replan' ? 'hard_replan' : 'reroute_ok', 0);
      }
    } else {
      if (prevTotalMeters > 0) this.routeTotalMeters = prevTotalMeters;
      this.routeTrafficBar = prevTrafficBar;
    }
    this.notifyPilotDirectionHintIfChanged();
    hilog.info(0x0001, 'SdkRelay', 'route_updated reason=%{public}s session=%{public}d points=%{public}d path_m=%{public}d done_m=%{public}d total_m=%{public}d traffic_segs=%{public}d tbar_len=%{public}d route_tl=%{public}d changed=%{public}d',
      reason, this.routeSession, this.routePoints.length, newPathLen, this.tripCompletedMeters, this.routeTotalMeters,
      this.routeSegments.length, this.routeTrafficBar.length, this.routeLightNodes.length, routeChanged ? 1 : 0);
  }

  handleTrafficStatusUpdate(): void {
    if (!this.running || (this.mode !== 'navigation' && this.mode !== 'simulation')) return;
    const prevBar: string = this.routeTrafficBar;
    this.updateMapRoute(null, this.tripCompletedMeters, false);
    if (this.routeTrafficBar !== prevBar) {
      hilog.info(0x0001, 'SdkRelay', 'traffic_updated session=%{public}d traffic_segs=%{public}d tbar_len=%{public}d',
        this.routeSession, this.routeSegments.length, this.routeTrafficBar.length);
    }
  }

  handleLocation(loc: IAMapNaviLocation | null): void {
    if (loc === null || !this.running) return;
    const c: NaviLatLng | null = loc.coord;
    if (c === null || !this.validPoint(c.latitude, c.longitude)) return;
    const now: number = monotonicMs();
    if (now < 0) return;
    if (this.mode === 'simulation') {
      this.health.positionCount++;
      this.health.lastPositionMs = now;
      this.speedKmh = Number.isFinite(loc.speed) && loc.speed >= 0 && loc.speed <= 200 ? loc.speed : -1;
      this.speedUntilMs = now + 3000;
      this.updateMapPosition(c, loc.bearing);
      this.reportNavigationHealth();
      return;
    }
    if (!this.isRealMode()) return;
    const sourceMs = loc.time > 1e12 ? loc.time : loc.time * 1000;
    const rawAge = Date.now() - sourceMs;
    if (!Number.isFinite(rawAge) || rawAge < -MAX_CLOCK_SKEW_MS || rawAge >= 3000) return;
    const age = rawAge < 0 ? 0 : rawAge;
    if (this.mode === 'navigation') {
      if (this.lastSystemGcj === null) {
        this.lastKnownOrigin = new NaviLatLng(c.latitude, c.longitude);
      }
      this.health.positionCount++;
      this.health.lastPositionMs = now - age;
      this.updateMapPosition(c, loc.bearing);
      this.reportNavigationHealth();
      // Only fall back to SDK-matched coordinates for off-route detection when system GNSS is absent (>3s).
      const gnssFresh: boolean = this.lastSystemGnssMs >= 0 && now - this.lastSystemGnssMs <= 3000;
      if (!gnssFresh && (!Number.isFinite(loc.accuracy) || loc.accuracy <= 50)) {
        this.checkOffRoute(c.latitude, c.longitude, now, 'sdk');
      }
    } else if (this.mode === 'cruise') {
      this.lastKnownOrigin = new NaviLatLng(c.latitude, c.longitude);
      const heading: number = Number.isFinite(loc.bearing) && loc.bearing >= 0 ? loc.bearing : loc.roadBearing;
      this.updateMapPosition(c, heading);
    }
    if (loc.locationType !== 0 || !Number.isFinite(loc.accuracy) || loc.accuracy <= 0 || loc.accuracy > 50) return;
    const validSpeed: boolean = Number.isFinite(loc.speed) && loc.speed >= 0 && loc.speed <= 200;
    this.speedKmh = validSpeed ? Math.round(loc.speed * 10) / 10 : -1;
    this.speedUntilMs = now - age + 3000;
    this.curLat = c.latitude;
    this.curLng = c.longitude;
    if (this.mode === 'cruise') {
      if (validSpeed) {
        this.amapCruiseSpeedTenths = Math.round(loc.speed * 10);
        this.amapCruiseSpeedUntilMs = now - age + 3000;
      } else {
        this.amapCruiseSpeedTenths = -1;
        this.amapCruiseSpeedUntilMs = 0;
      }
      if (this.limitKmh >= 1 && this.limitKmh <= 200) {
        this.limitObservedMs = now;
        this.limitUntilMs = now - age + 5000;
      }
      this.checkCameraPassed(c.latitude, c.longitude, now);
      this.emit('高德巡航中 · ' + (validSpeed ? (this.amapCruiseSpeedTenths / 10).toFixed(1) + ' km/h' : '已定位'));
      this.cruiseUpdateListener?.();
      return;
    }
    if (this.limitKmh >= 1 && this.limitKmh <= 200) {
      this.limitObservedMs = now;
      this.limitUntilMs = now - age + 5000;
    }
    this.checkCameraPassed(c.latitude, c.longitude, now);
    this.refreshLightAhead();
  }

  handleLane(laneInfo: IAMapLaneInfo | null) : void {
      this.parseLane(laneInfo);
  }

  handleHideLane() : void {
      this.laneCount = 0;
      this.laneArrows = [];
      this.laneOpt = [];
      this.laneRec = [];
      this.lanePilotDir = 0;
      this.notifyPilotDirectionHintIfChanged();
  }

  private acceptsRouteEnd(session?: number): boolean {
    // An SDK may deliver both terminal callbacks, or deliver an old callback after Stop.
    return this.running && (session === undefined ? this.routeObserver === null : session === this.routeSession);
  }

  handleArrive(session?: number): void {
    if (this.acceptsRouteEnd(session) && (this.mode === 'navigation' || this.mode === 'simulation')) {
      this.stop('arrive');
    }
  }

  handleEmulatorEnd(session?: number): void {
    if (this.acceptsRouteEnd(session) && this.mode === 'simulation') this.stop('emulator_end');
  }

  handleShowTrafficLight() : void {
      console.info('[SDK] onShowTrafficLight 触发');
  }

  handleManeuver(iconType: number) : void {
      this.manTick++;
      if (this.running && this.mode === 'navigation' && Number.isFinite(iconType) && iconType > 0) {
        this.lastNavIcon = iconType;
        this.notifyPilotDirectionHintIfChanged();
      }
      if (this.manTick % 20 === 1) {
        console.info('[SDK] drive监听器回调 iconType=' + iconType);
      }
  }

  handleCameraInfo(infos: IAMapNaviCameraInfo[] | null, session?: number): void {
    if (!this.running || (this.mode !== 'navigation' && this.mode !== 'simulation')) return;
    if (session === undefined ? this.routeObserver !== null : session !== this.routeSession) return;
    const now: number = monotonicMs();
    if (!infos || infos.length === 0 || now < 0) {
      this.clearNavCamera();
      return;
    }
    let bestCam: IAMapNaviCameraInfo | null = null;
    let bestDist: number = -1;
    let bestLimit: number = -1;
    for (let i = 0; i < infos.length; i++) {
      const cam: IAMapNaviCameraInfo | null | undefined = infos[i];
      if (!cam || !SdkRelay.isSpeedCameraInfo(cam)) continue;
      const dist: number = cam.cameraDistance;
      if (!Number.isFinite(dist) || dist <= 0 || dist > 500) continue;
      if (bestDist < 0 || dist < bestDist) {
        bestCam = cam;
        bestDist = dist;
        const spd: number = cam.cameraSpeed;
        bestLimit = Number.isFinite(spd) && spd >= 1 && spd <= 200 ? Math.round(spd) : -1;
      }
    }
    if (bestCam === null || bestDist <= 0) {
      this.clearNavCamera();
      return;
    }
    const roundedDist: number = Math.round(bestDist);
    const lat: number = Number.isFinite(bestCam.latitude) ? bestCam.latitude : 0;
    const lon: number = Number.isFinite(bestCam.longitude) ? bestCam.longitude : 0;
    const sameCoord: boolean = this.validPoint(lat, lon) && this.validPoint(this.navCamLat, this.navCamLon) &&
      SdkRelay.distMeters(lat, lon, this.navCamLat, this.navCamLon) <= 30;
    this.camCount = 1;
    this.camDist = roundedDist;
    this.camLimit = bestLimit;
    this.camLimitDist = roundedDist;
    this.navCamUntilMs = now + SdkRelay.passAwareCameraTtlMs(roundedDist, this.speedKmh, 4000);
    if (this.validPoint(lat, lon)) {
      this.navCamLat = lat;
      this.navCamLon = lon;
      this.navCamMinDist = sameCoord ? this.navCamMinDist : -1;
    } else {
      this.navCamLat = 0;
      this.navCamLon = 0;
      this.navCamMinDist = -1;
    }
  }

  handleIntervalCameraInfo(startCam: IAMapNaviCameraInfo | null, endCam: IAMapNaviCameraInfo | null,
    status: number, session?: number): void {
    if (!this.running || (this.mode !== 'navigation' && this.mode !== 'simulation')) return;
    if (session === undefined ? this.routeObserver !== null : session !== this.routeSession) return;
    let leaveCode: number = 3;
    let enterCode: number = 2;
    let unenterCode: number = 1;
    try {
      leaveCode = CarEnterCameraStatus.LEAVE;
      enterCode = CarEnterCameraStatus.ENTER;
      unenterCode = CarEnterCameraStatus.UNENTER;
    } catch (_) {
      // Fallback numeric values in host unit-test VMs.
    }
    if (status === leaveCode) {
      this.clearNavCamera();
      return;
    }
    let activeCam: IAMapNaviCameraInfo | null = null;
    let dist: number = -1;
    if (status === unenterCode && startCam !== null) {
      dist = startCam.cameraDistance;
      activeCam = startCam;
    } else if (status === enterCode && endCam !== null) {
      const rem: number = endCam.intervalRemainDistance;
      dist = Number.isFinite(rem) && rem > 0 ? rem : endCam.cameraDistance;
      activeCam = endCam;
    }
    const now: number = monotonicMs();
    if (activeCam === null || !Number.isFinite(dist) || dist <= 0 || dist > 500 || now < 0) {
      this.clearNavCamera();
      return;
    }
    const roundedDist: number = Math.round(dist);
    this.camCount = 1;
    this.camDist = roundedDist;
    this.navCamUntilMs = now + SdkRelay.passAwareCameraTtlMs(roundedDist, this.speedKmh, 4000);
    const lat: number = Number.isFinite(activeCam.latitude) ? activeCam.latitude : 0;
    const lon: number = Number.isFinite(activeCam.longitude) ? activeCam.longitude : 0;
    if (this.validPoint(lat, lon)) {
      this.navCamLat = lat;
      this.navCamLon = lon;
    }
  }

  handleSpeedLimit(speed: number, session?: number): void {
    const inRoute: boolean = this.mode === 'navigation' || this.mode === 'simulation';
    const inCruise: boolean = this.mode === 'cruise' && this.running;
    if (!inRoute && !inCruise) return;
    if (inRoute) {
      if (!this.activeRouteOwned && this.activeGroup === null) return;
      if (session === undefined ? this.routeObserver !== null : session !== this.routeSession) return;
    } else if (session !== undefined && session !== this.routeSession) {
      return;
    }
    // This event reports the posted limit when the section changes. The SDK sends zero to hide it.
    if (!Number.isFinite(speed) || Math.floor(speed) !== speed || speed < 1 || speed > 200) {
      if (this.limitKmh !== -1) {
        hilog.info(0x0001, 'SdkRelay', 'speed_limit=-1 mode=%{public}s', this.mode);
      }
      this.clearRoadLimit();
      if (inCruise) this.cruiseUpdateListener?.();
      return;
    }
    if (this.limitKmh !== speed) {
      hilog.info(0x0001, 'SdkRelay', 'speed_limit=%{public}d mode=%{public}s', speed, this.mode);
    }
    this.setRoadLimit(speed);
    // The receiver accepts fresh observations for five seconds and only from real guidance or cruise.
    if (this.mode === 'navigation' || inCruise) {
      const now = monotonicMs();
      this.limitObservedMs = now;
      this.limitUntilMs = now < 0 ? 0 : now + 5000;
      if (inCruise) this.cruiseUpdateListener?.();
    }
  }
}


/** 监听器实现（class 形式，可带 IAMapNaviListener 之外的车速/限速回调） */
class SdkListener implements IAMapNaviListener {
  private host: SdkRelay;
  constructor(host: SdkRelay) {
    this.host = host;
  }
  onInitNaviSuccess(): void {
    this.host.handleInitSuccess(this);
  }
  onInitNaviFailure(): void {
    this.host.handleInitFailure(this);
  }
  onStartNavi(type: number): void {
    this.host.handleStartNavi(type);
  }
  onGetNavigationTextAndType(text: string | null, type: number): void {
    this.host.handleNavigationText(text, type);
  }
  onNaviInfoUpdate(info: INaviInfo): void {
    this.host.handleNaviInfo(info);
  }
  onCalculateRouteSuccess(routeResult: IAMapCalcRouteResult | null): void {
    this.host.handleCalculateRouteSuccess(routeResult);
  }
  onCalculateRouteFailure(errorInfo: number): void {
    this.host.handleCalculateRouteFailure(errorInfo, 'code');
  }
  onCalculateRouteFailureForResult(routeResult: IAMapCalcRouteResult | null): void {
    this.host.handleCalculateRouteFailure(SdkRelay.extractCalcErrorCode(routeResult, -1), 'result');
  }
  onUpdateNaviPath(): void {
    this.host.handleRecalculatedPath('update_path');
  }
  onSelectRouteId(mainIndex: number): void {
    this.host.handleRecalculatedPath('select_route:' + mainIndex);
  }
  onReCalculateRouteForYaw(): void {
    this.host.handleRerouteEvent('yaw', 2);
  }
  onReCalculateRouteForTrafficJam(): void {
    this.host.handleRerouteEvent('traffic_jam', 3);
  }
  onReCalculateRoute(type: number): void {
    this.host.handleRerouteEvent('recalc', type);
  }
  onSuggestChangePath(newPathId: number, oldPathId: number, saveTime: number, _roadName: string | null): void {
    this.host.handleSuggestChangePath(newPathId, oldPathId, saveTime);
  }
  onTrafficStatusUpdate(): void {
    this.host.handleTrafficStatusUpdate();
  }
  onEndEmulatorNavi(): void {
    this.host.handleEmulatorEnd();
  }
  onLocationChange(loc: IAMapNaviLocation | null): void {
    this.host.handleLocation(loc);
  }
  showLaneInfo(laneInfo: IAMapLaneInfo | null): void {
    this.host.handleLane(laneInfo);
  }
  hideLaneInfo(): void {
    this.host.handleHideLane();
  }
  onArriveDestination(): void {
    this.host.handleArrive();
  }
  onUpdateNaviSpeedLimitSection(speed: number): void {
    this.host.handleSpeedLimit(speed);
  }
  updateCameraInfo(infoArray: IAMapNaviCameraInfo[] | null): void {
    this.host.handleCameraInfo(infoArray);
  }
  updateIntervalCameraInfo(startCameraInfo: IAMapNaviCameraInfo | null, endCameraInfo: IAMapNaviCameraInfo | null,
    status: number): void {
    this.host.handleIntervalCameraInfo(startCameraInfo, endCameraInfo, status);
  }
  onShowTrafficLight(): void {
    this.host.handleShowTrafficLight();
  }
  onManeuverInfoUpdate(iconType: number, iconBitmap: image.PixelMap | null): void {
    this.host.handleManeuver(iconType);
  }
}
