// Regression tests for 1.3.32:
// 1. Official AMap 11.2.1 calculateDriveRouteForPoi -> getNaviPaths -> selectRouteId -> startNavi flow
// 2. Yaw reroute, multi-path route switch (onSelectRouteId / onUpdateNaviPath), and off-route watchdog
// 3. Navigation-mode traffic light direction fixes (RIGHT_FRONT/LEFT_FRONT, segment-change stale lane clear,
//    off-route & stale-guidance fallback, right-edge lane straight fallback, and PilotMatch diagnostics)
const { test } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const { stripTypeScriptTypes } = require('node:module');

const etsRoot = path.resolve(__dirname, '../harmony/entry/src/main/ets');
const recordTemplate = JSON.parse(fs.readFileSync(path.resolve(__dirname,
  '../release/redgreen-pilot-v6-harmony-1.3.0-20261201/verification/synthetic-fixtures/valid.json'), 'utf8'));
const wall = recordTemplate.sent_wall_ms;
const flush = () => new Promise(resolve => setImmediate(resolve));

class List extends Array {
  add(v) { this.push(v); }
}

class Point {
  constructor(lat, lon) { this.latitude = lat; this.longitude = lon; }
  getLatitude() { return this.latitude; }
  getLongitude() { return this.longitude; }
}

function makePath({ label = '', length = 5000, time = 420, lights = 4, toll = 0, coords = [], trafficStatuses = null, cameras = null, lightList = null }) {
  return {
    getLabels: () => label,
    getAllLength: () => length,
    getAllTime: () => time,
    getTrafficLightCount: () => lights,
    getLightList: () => lightList ? List.from(lightList.map(([la, lo]) => new Point(la, lo))) : null,
    getAllCameras: () => cameras ? List.from(cameras) : null,
    getTollCost: () => toll,
    getCoordList: () => List.from(coords.map(([la, lo]) => new Point(la, lo))),
    getTrafficStatuses: () => trafficStatuses ? List.from(trafficStatuses.map(t => ({
      getStatus: () => t.status,
      getTrafficFineStatus: () => t.fine ?? 0,
      getLength: () => t.length
    }))) : null,
    getSteps: () => null,
  };
}

function setupOfficialSdk() {
  let mono = 20000;
  let wallNow = Date.now();
  const logs = [];
  const models = [];
  const states = [];
  const previews = [];
  const shapes = [];
  const segments = [];
  const hints = [];
  const remembered = [];
  const LaneAction = {
    LANE_ACTION_NULL: 255,
    LANE_ACTION_AHEAD: 0,
    LANE_ACTION_LEFT: 1,
    LANE_ACTION_AHEAD_LEFT: 2,
    LANE_ACTION_RIGHT: 3,
    LANE_ACTION_AHEAD_RIGHT: 4,
    LANE_ACTION_LU_TURN: 5,
  };

  const engine = {
    listeners: [],
    aimlessListeners: [],
    calcCalls: [],
    independentCalls: [],
    selectCalls: [],
    startNaviCalls: [],
    startWithPathCalls: [],
    reCalcCalls: [],
    stopNaviCalls: 0,
    stopAimlessCalls: 0,
    multiModes: [],
    errorDialogShown: true,
    failCalcSubmit: false,
    failStartNavi: false,
    failReCalc: false,
    pathsMap: new Map(),
    selectedRouteId: 12,
    addAMapNaviListener(l) { this.listeners.push(l); },
    removeAMapNaviListener(l) { this.listeners = this.listeners.filter(x => x !== l); },
    setIsUseInnerVoice() {},
    setCameraInfoUpdateEnabled() {},
    setShowCalculateRouteErrorDialog(v) { this.errorDialogShown = v; },
    setMultipleRouteNaviMode(v) { this.multiModes.push(v); },
    setCarInfo() {},
    setCruiseDetectedMode() {},
    addAimlessModeListener(l) { this.aimlessListeners.push(l); },
    removeAimlessModeListener(l) { this.aimlessListeners = this.aimlessListeners.filter(x => x !== l); },
    startAimlessMode() {},
    stopAimlessMode() { this.stopAimlessCalls++; },
    stopNavi() { this.stopNaviCalls++; },
    calculateDriveRouteForPoi(from, to, way, strategy) {
      this.calcCalls.push({ from, to, way, strategy });
      return !this.failCalcSubmit;
    },
    independentCalculateRoute(from, to, via, strategy, transport, obs) {
      this.independentCalls.push({ from, to, strategy, transport, obs });
      return true;
    },
    getNaviPaths() { return this.pathsMap; },
    getNaviPath() { return this.pathsMap.get(this.selectedRouteId) ?? [...this.pathsMap.values()][0] ?? null; },
    selectRouteId(id) {
      this.selectCalls.push(id);
      if (this.pathsMap.has(id)) {
        this.selectedRouteId = id;
        return true;
      }
      return false;
    },
    startNavi(type) {
      this.startNaviCalls.push({ type, routeId: this.selectedRouteId });
      return !this.failStartNavi;
    },
    startNaviWithPath(type, group) {
      this.startWithPathCalls.push({ type, group });
      return true;
    },
    reCalculateRoute(strategy) {
      this.reCalcCalls.push(strategy);
      return !this.failReCalc;
    },
  };

  class Converter {
    from() { return this; }
    coord(p) { this.p = p; return this; }
    convert() { return new Point(this.p.latitude, this.p.longitude); }
  }
  class Poi {
    constructor(name, coordinate, id) { this.name = name; this.coordinate = coordinate; this.id = id; }
  }

  const RealDate = Date;
  class FakeDate extends RealDate {
    constructor(...args) { super(...(args.length ? args : [wallNow])); }
    static now() { return wallNow; }
  }

  const ctx = vm.createContext({
    console: { info() {}, warn() {}, error() {} },
    hilog: {
      info(_d, tag, fmt, ...args) { logs.push({ level: 'I', tag, fmt, args }); },
      warn(_d, tag, fmt, ...args) { logs.push({ level: 'W', tag, fmt, args }); },
      error(_d, tag, fmt, ...args) { logs.push({ level: 'E', tag, fmt, args }); },
    },
    setTimeout: () => 1,
    clearTimeout() {},
    Date: FakeDate,
    LaneAction,
    AMapCarInfo: class { setCarType() {} setRestriction() {} },
    AMapPrivacyAgreeStatus: {}, AMapPrivacyInfoStatus: {}, AMapPrivacyShowStatus: {},
    AppInfo: { setApiKey() {} }, initializeDestinationSearch() {},
    NaviSetting: { updatePrivacyShow() {}, updatePrivacyAgree() {} },
    AMapNaviFactory: { getAMapNaviInstance: () => engine, destroyAMapNaviInstance() {} },
    NaviType: { GPS: 0, EMULATOR: 1 }, NaviLatLng: Point, NaviPoi: Poi,
    DPoint: Point, CoordinateConverter: Converter, CoordType: { GPS: 6 },
    TransportType: { Drive: 1 },
    PathPlanningStrategy: {
      DRIVING_MULTIPLE_ROUTES_DEFAULT: 10,
      MOTOR_MULTIPLE_DEFAULT: 21,
      MOTOR_MULTIPLE_AVOID_HIGHWAY: 22,
    },
    PathPlanningErrCode: { ERROR_CONNECTION: 2, ERROR_ENDPOINT: 6 },
    geoLocationManager: {
      isLocationEnabled: () => true,
      LocatingPriority: { PRIORITY_ACCURACY: 1, PRIORITY_LOCATING_SPEED: 2 },
      getLastLocation: () => ({ latitude: 22.9000, longitude: 113.6000, timeStamp: wallNow }),
      getCurrentLocation: () => Promise.resolve({ latitude: 22.9000, longitude: 113.6000, timeStamp: wallNow }),
    },
    monotonicMs: () => mono,
    etaFrom: () => '08:30',
  });

  for (const rel of ['model/NaviState.ets', 'navi/TrafficPilotLocalClient.ets', 'navi/SdkRelay.ets']) {
    const src = fs.readFileSync(path.join(etsRoot, rel), 'utf8')
      .replace(/^import [\s\S]*?;\r?\n/gm, '')
      .replace(/^export\s+\{[^}]*\}\s+from\s+[^;]+;\r?\n?/gm, '')
      .replace(/^export /gm, '');
    vm.runInContext(stripTypeScriptTypes(src, { mode: 'transform' }), ctx);
  }

  const exports = vm.runInContext('({ SdkRelay, TrafficPilotLocalPolicy, CruiseTelemetry, resolveAutoPilotDirection })', ctx);
  const relay = new exports.SdkRelay({ getApplicationContext() { return this; } }, { push(m) { models.push(m); } });
  relay.setStateListener(s => states.push(s));
  relay.setRoutePreviewListener(p => previews.push(p));
  relay.setRouteMapListener(pts => shapes.push(Array.from(pts, p => [p.latitude, p.longitude])));
  relay.setRouteSegmentsListener(segs => segments.push(segs));
  relay.setPilotDirectionHintListener(() => hints.push(relay.getPilotDirectionHint()));
  relay.setDestinationStartedListener(p => remembered.push(p));

  const mainListener = () => engine.listeners.find(l => l.onInitNaviSuccess);

  return {
    ...exports, engine, relay, logs, models, states, previews, shapes, segments, hints, remembered,
    mainListener,
    initOk: () => mainListener().onInitNaviSuccess(),
    advance: ms => { mono += ms; wallNow += ms; },
    now: () => mono,
    wallNow: () => wallNow,
  };
}

test('official AMap 11.2.1 previewTo -> selectPreviewRoute -> startPreviewedRoute uses calculateDriveRouteForPoi + selectRouteId + startNavi without premature stopNavi', async () => {
  const s = setupOfficialSdk();
  const dest = { id: 'B0OFF1', name: '松山湖站', address: '松山湖', latitude: 22.9500, longitude: 113.6500 };

  // Start from cruise mode to ensure preview + start stops aimless cruise WITHOUT calling stopNavi()!
  assert.equal(s.relay.startCruise(), true);
  assert.equal(s.engine.errorDialogShown, false, 'SDK error toast dialog must be suppressed');
  const stopNaviBefore = s.engine.stopNaviCalls;

  assert.equal(s.relay.previewTo(dest), true);
  s.initOk();
  await flush();

  assert.equal(s.engine.calcCalls.length, 1, 'preview must use official calculateDriveRouteForPoi');
  assert.equal(s.engine.independentCalls.length, 0, 'preview must NOT use independentCalculateRoute on AMap 11.2.1');

  const p12 = makePath({
    label: '推荐', length: 9000, time: 720, lights: 6,
    coords: [[22.900, 113.600], [22.925, 113.625], [22.950, 113.650]],
    trafficStatuses: [{ status: 1, length: 9000 }],
  });
  const p13 = makePath({
    label: '备选快路', length: 9800, time: 660, lights: 4,
    coords: [[22.900, 113.600], [22.920, 113.640], [22.950, 113.650]],
    trafficStatuses: [{ status: 1, length: 6000 }, { status: 2, length: 3800 }],
  });
  s.engine.pathsMap.set(12, p12);
  s.engine.pathsMap.set(13, p13);
  s.mainListener().onCalculateRouteSuccess({ errorCode: 0, calcRouteType: 0 });

  const ready = s.previews.at(-1);
  assert.equal(ready.status, 'ready');
  assert.equal(ready.candidates.length, 2);
  assert.equal(ready.candidates[0].routeId, 12);
  assert.equal(ready.candidates[1].routeId, 13);
  assert.equal(s.relay.hasReadyPreviewFor(dest), true);

  // Switch to candidate #1 (routeId=13)
  assert.equal(s.relay.selectPreviewRoute(1), true);
  assert.equal(s.engine.selectedRouteId, 13);

  // Start real GPS navigation directly from engine preview
  assert.equal(s.relay.startPreviewedRoute(false), true);
  assert.equal(s.engine.stopNaviCalls, stopNaviBefore, 'must NOT call stopNavi() before startNavi() when transitioning from cruise/idle');
  assert.equal(s.engine.stopAimlessCalls >= 2, true, 'must stop aimless cruise before starting navigation');
  assert.equal(s.engine.startNaviCalls.length, 1);
  assert.deepEqual(s.engine.startNaviCalls[0], { type: 0, routeId: 13 });
  assert.equal(s.engine.startWithPathCalls.length, 0);
  assert.equal(s.engine.multiModes.at(-1), false, 'GPS navigation uses single-route mode so backup routes do not suppress yaw reroute');
  assert.deepEqual(s.remembered, [dest]);

  // Speed limit callbacks work with activeRouteOwned (even though activeGroup is null!)
  const routeObs = s.engine.listeners.find(l => l.onUpdateNaviSpeedLimitSection && !l.onInitNaviSuccess);
  routeObs.onUpdateNaviSpeedLimitSection(70);
  assert.equal(s.relay.getCruiseLimit(s.now()), 70);

  // Stopping navigation calls stopNavi() cleanly
  s.relay.stop('user_end');
  assert.equal(s.engine.stopNaviCalls, stopNaviBefore + 1);
});

test('yaw reroute, multi-path route switch (onSelectRouteId/onUpdateNaviPath), and temporary reroute failure keep guidance live and clear stale lanes/hints', async () => {
  const s = setupOfficialSdk();
  const dest = { id: 'B0YAW1', name: '东莞站', address: '', latitude: 22.9400, longitude: 113.6000 };
  const routeA = makePath({
    length: 4400, time: 360,
    coords: [[22.900, 113.600], [22.920, 113.600], [22.940, 113.600]],
    trafficStatuses: [{ status: 1, length: 4400 }],
    lightList: [[22.910, 113.600]],
  });
  const routeB = makePath({
    length: 5100, time: 320,
    coords: [[22.905, 113.605], [22.925, 113.605], [22.940, 113.600]],
    trafficStatuses: [{ status: 1, length: 3000 }, { status: 3, length: 2100 }],
    lightList: [[22.915, 113.605], [22.930, 113.605]],
  });
  s.engine.pathsMap.set(12, routeA);
  s.engine.pathsMap.set(13, routeB);

  s.relay.startTo(dest, false);
  s.initOk();
  await flush();
  s.mainListener().onCalculateRouteSuccess({ errorCode: 0, calcRouteType: 0 });
  assert.equal(s.relay.isRunning(), true);

  // Set active right-turn lane + right-turn maneuver + road speed limit
  const routeObs = s.engine.listeners.find(l => l.onUpdateNaviSpeedLimitSection && !l.onInitNaviSuccess);
  routeObs.onUpdateNaviSpeedLimitSection(60);
  s.mainListener().onNaviInfoUpdate({
    mIcon: 3, mRouteRemainDis: 4000, mRouteRemainTime: 320, mSegRemainDis: 90, mCurSegIndex: 1,
    mCurRoadName: '旧路', mNextRoadName: '右转路'
  });
  s.mainListener().showLaneInfo({
    laneCount: 2,
    backgroundLane: new Int32Array([0, 3]),
    frontLane: new Int32Array([255, 3]),
  });
  assert.deepEqual({ ...s.relay.getPilotDirectionHint() }, {
    navigating: true, laneDirection: 3, maneuverDirection: 3, nextMeters: 90
  });

  // 1) Native SDK triggers yaw reroute -> immediately clears stale lanes, speed limit, and neutralizes light hint!
  s.mainListener().onReCalculateRouteForYaw();
  assert.equal(s.states.at(-1), '已偏航，正在重新规划路线');
  assert.equal(s.relay.getPilotDirectionHint().navigating, false, 'light hint must fall back to cruise-style during reroute');
  assert.equal(s.relay.getCruiseLimit(s.now()), -1);
  assert.ok(s.logs.some(l => l.tag === 'SdkRelay' && l.fmt.includes('reroute_start')));

  // 2) Temporary network failure during reroute must NOT stop navigation
  s.mainListener().onCalculateRouteFailureForResult({ errorCode: 2 });
  assert.equal(s.relay.isRunning(), true);
  assert.ok(s.logs.some(l => l.tag === 'SdkRelay' && l.fmt.includes('reroute_fail')));

  // 3) AE8 multi-path auto-switch fires onSelectRouteId(13) + onUpdateNaviPath() -> switches geometry, total_m, tbar, lights!
  s.engine.selectedRouteId = 13;
  s.mainListener().onSelectRouteId(13);
  s.mainListener().onUpdateNaviPath();
  assert.deepEqual(s.shapes.at(-1), [[22.905, 113.605], [22.925, 113.605], [22.940, 113.600]]);
  s.advance(1000);
  s.mainListener().onNaviInfoUpdate({
    mIcon: 9, mRouteRemainDis: 5000, mRouteRemainTime: 310, mSegRemainDis: 450, mCurSegIndex: 0,
    mCurRoadName: '新路', mNextRoadName: '终点路'
  });
  // 1.3.36: preserves completed 400m from initial route + 5100m new route = 5500m trip total
  assert.equal(s.models.at(-1).totalMeters, 5500);
  assert.equal(s.models.at(-1).laneArrows.length, 0, 'stale lanes from old route must remain cleared');
  assert.match(s.models.at(-1).trafficBar, /3/, 'recalculated route traffic bar must be applied');
  assert.equal(s.relay.getPilotDirectionHint().navigating, true);
  assert.equal(s.relay.getPilotDirectionHint().maneuverDirection, 2);
});

test('off-route watchdog reproduces 2026-12-07 frozen-remainDis deviation: neutralizes light hint at 4s, triggers reCalculateRoute at 10s, falls back when rejected, and never false-triggers on-route or parked', async () => {
  const s = setupOfficialSdk();
  const dest = { id: 'B0WATCH1', name: '厚街万达', address: '', latitude: 22.9300, longitude: 113.6000 };
  const initialRoute = makePath({
    length: 3300, time: 300,
    coords: [[22.9000, 113.6000], [22.9150, 113.6000], [22.9300, 113.6000]],
    trafficStatuses: [{ status: 1, length: 3300 }],
  });
  s.engine.pathsMap.set(12, initialRoute);

  s.relay.startTo(dest, false);
  s.initOk();
  await flush();
  s.mainListener().onCalculateRouteSuccess({ errorCode: 0, calcRouteType: 0 });

  // Active guidance with right-turn hint
  s.mainListener().onNaviInfoUpdate({
    mIcon: 3, mRouteRemainDis: 3000, mRouteRemainTime: 260, mSegRemainDis: 70, mCurSegIndex: 0,
    mCurRoadName: '原路', mNextRoadName: '原右转口'
  });
  assert.equal(s.relay.getPilotDirectionHint().maneuverDirection, 3);

  // 1) Normal on-route driving (0m off route): never triggers watchdog
  for (let i = 0; i < 15; i++) {
    s.advance(1000);
    s.mainListener().onLocationChange({
      coord: { latitude: 22.9010 + i * 0.0002, longitude: 113.6000 },
      bearing: 0, speed: 40, accuracy: 8, locationType: 0, time: s.wallNow()
    });
    s.mainListener().onNaviInfoUpdate({
      mIcon: 3, mRouteRemainDis: 3000 - i * 20, mRouteRemainTime: 250, mSegRemainDis: 70, mCurSegIndex: 0,
      mCurRoadName: '原路', mNextRoadName: '原右转口'
    });
  }
  assert.equal(s.engine.reCalcCalls.length, 0);
  assert.equal(s.relay.getPilotDirectionHint().navigating, true);

  // 2) Stationary 250m off-route (parked in lot): never triggers reCalculateRoute
  for (let i = 0; i < 12; i++) {
    s.advance(1000);
    s.mainListener().onLocationChange({
      coord: { latitude: 22.9050, longitude: 113.6025 }, // ~256m east of 113.6000
      bearing: 0, speed: 0, accuracy: 8, locationType: 0, time: s.wallNow()
    });
  }
  assert.equal(s.engine.reCalcCalls.length, 0, 'parked vehicle off-route must not spam reCalculateRoute');

  // Return to route briefly to reset tracker
  s.advance(1000);
  s.mainListener().onLocationChange({
    coord: { latitude: 22.9050, longitude: 113.6001 }, // ~10m off route
    bearing: 0, speed: 30, accuracy: 8, locationType: 0, time: s.wallNow()
  });

  // 3) Reproduce exact 2026-12-07 06:54:52 road test: drive 250m east on a parallel road while mRouteRemainDis stays FROZEN!
  for (let sec = 0; sec <= 12; sec++) {
    s.advance(1000);
    s.mainListener().onLocationChange({
      coord: { latitude: 22.9050 + sec * 0.00018, longitude: 113.6025 }, // ~256m east, moving ~20m/s north
      bearing: 0, speed: 45, accuracy: 8, locationType: 0, time: s.wallNow()
    });
    // mRouteRemainDis frozen at 2720 just like 06:54:52..07:00:16!
    s.mainListener().onNaviInfoUpdate({
      mIcon: 3, mRouteRemainDis: 2720, mRouteRemainTime: 240, mSegRemainDis: 70, mCurSegIndex: 0,
      mCurRoadName: '原路', mNextRoadName: '原右转口'
    });
    if (sec === 4) {
      assert.equal(s.relay.getPilotDirectionHint().navigating, false,
        'at 4s off-route, stale turn hint must immediately fall back to cruise-style matching');
    }
  }
  assert.equal(s.engine.reCalcCalls.length, 1, 'watchdog must trigger Stage 1 reCalculateRoute once off-route >=6s & >=70m with frozen remainDis');
  assert.ok(s.logs.some(l => l.tag === 'SdkRelay' && l.fmt.includes('yaw_watchdog_recalc')));
  // At sec=12 (6s after Stage 1 at sec=6 with no SDK response), Stage 2 hard replan automatically escalates!
  assert.ok(s.logs.some(l => l.tag === 'SdkRelay' && l.fmt.includes('yaw_watchdog_hard_replan')));
  assert.equal(s.engine.calcCalls.at(-1).to.id, dest.id);

  // If Stage 2 fails, recovery resumes navigation and cooldown prevents rapid spam; after cooldown, rejected Stage 1 falls back directly to hard replan!
  s.mainListener().onCalculateRouteFailureForResult({ errorCode: 2 });
  assert.equal(s.relay.isRunning(), true);
  for (let sec = 13; sec <= 22; sec++) {
    s.advance(1000);
    s.mainListener().onLocationChange({
      coord: { latitude: 22.9050 + sec * 0.00018, longitude: 113.6025 },
      bearing: 0, speed: 45, accuracy: 8, locationType: 0, time: s.wallNow()
    });
  }
  assert.equal(s.engine.reCalcCalls.length, 1, '15s cooldown must prevent rapid reroute spam');

  s.engine.failReCalc = true;
  const calcBefore = s.engine.calcCalls.length;
  for (let sec = 23; sec <= 32; sec++) {
    s.advance(1000);
    s.mainListener().onLocationChange({
      coord: { latitude: 22.9050 + sec * 0.00018, longitude: 113.6025 },
      bearing: 0, speed: 45, accuracy: 8, locationType: 0, time: s.wallNow()
    });
  }
  assert.equal(s.engine.reCalcCalls.length, 2);
  assert.equal(s.engine.calcCalls.length, calcBefore + 1, 'fallback must call calculateDriveRouteForPoi with live position');
  assert.equal(s.engine.calcCalls.at(-1).to.id, dest.id);
});

test('navigation traffic-light fixes: RIGHT_FRONT/LEFT_FRONT map to straight, segment change clears missed hideLaneInfo, stale guidance falls back, and PilotMatch logs numeric summary', async () => {
  const s = setupOfficialSdk();
  const dest = { id: 'B0TL1', name: '测试终点', address: '', latitude: 22.93, longitude: 113.60 };
  s.engine.pathsMap.set(12, makePath({ length: 3000, time: 240, coords: [[22.90, 113.60], [22.93, 113.60]] }));
  s.relay.startTo(dest, false);
  s.initOk();
  await flush();
  s.mainListener().onCalculateRouteSuccess({ errorCode: 0, calcRouteType: 0 });

  // 1) RIGHT_FRONT (5) and LEFT_FRONT (4) map to straight (2), NOT right (3) or left (1)
  assert.equal(s.SdkRelay.maneuverToPilotDirection(5), 2);
  assert.equal(s.SdkRelay.maneuverToPilotDirection(4), 2);
  assert.equal(s.SdkRelay.maneuverToPilotDirection(3), 3);
  assert.equal(s.SdkRelay.maneuverToPilotDirection(2), 1);
  assert.equal(s.SdkRelay.maneuverToPilotDirection(8), 4);

  // 2) Compound AHEAD_RIGHT lane (4) + RIGHT_FRONT (5) resolves to straight (2) and shows straight light!
  s.mainListener().onNaviInfoUpdate({
    mIcon: 5, mRouteRemainDis: 2500, mRouteRemainTime: 200, mSegRemainDis: 120, mCurSegIndex: 2,
    mCurRoadName: '环莞快速', mNextRoadName: '辅路'
  });
  s.mainListener().showLaneInfo({
    laneCount: 3,
    backgroundLane: new Int32Array([0, 0, 4]),
    frontLane: new Int32Array([255, 255, 4]),
  });
  assert.equal(s.relay.getPilotDirectionHint().laneDirection, 2);
  assert.equal(s.relay.getPilotDirectionHint().maneuverDirection, 2);

  const policy = new s.TrafficPilotLocalPolicy();
  const straightOnly = {
    ...recordTemplate,
    cross: {
      ...recordTemplate.cross,
      dist_m: 100,
      phases: [{ dir: 2, cur: 1, next: 2, cur_end_ms: wall + 25000, next_end_ms: wall + 55000 }]
    }
  };
  policy.acceptSharedFile(JSON.stringify(straightOnly), wall, 20000);
  const snap1 = new s.CruiseTelemetry();
  policy.applyTo(snap1, 20000, 0, s.relay.getPilotDirectionHint());
  assert.equal(snap1.lightDirection, 2);
  assert.equal(snap1.lightStatus, 2);
  assert.equal(snap1.lightSeconds, 25);

  // 3) Single right-edge lane (3) while maneuver is keep-right/straight (maneuverDirection=2)
  //    falls back to straight (2) when no dedicated dir=3 arrow exists!
  const snap2 = new s.CruiseTelemetry();
  policy.applyTo(snap2, 20000, 0, { navigating: true, laneDirection: 3, maneuverDirection: 2, nextMeters: 90 });
  assert.equal(snap2.lightDirection, 2);
  assert.equal(snap2.lightSeconds, 25);

  // Genuine right turn (maneuverDirection=3) without dir=3 still does NOT mislabel straight red light
  const snapRight = new s.CruiseTelemetry();
  policy.applyTo(snapRight, 20000, 0, { navigating: true, laneDirection: 3, maneuverDirection: 3, nextMeters: 90 });
  assert.equal(snapRight.lightSeconds, -1);

  // 4) Missed hideLaneInfo after right turn: when mCurSegIndex advances (2 -> 3), stale lanePilotDir=3 is auto-cleared!
  s.mainListener().showLaneInfo({
    laneCount: 2,
    backgroundLane: new Int32Array([0, 3]),
    frontLane: new Int32Array([255, 3]),
  });
  assert.equal(s.relay.getPilotDirectionHint().laneDirection, 3);
  s.advance(1000);
  s.mainListener().onNaviInfoUpdate({
    mIcon: 9, mRouteRemainDis: 2200, mRouteRemainTime: 180, mSegRemainDis: 500, mCurSegIndex: 3,
    mCurRoadName: '新直行路', mNextRoadName: '下一路口'
  });
  assert.equal(s.relay.getPilotDirectionHint().laneDirection, 0, 'segment advance must clear stale lanePilotDir when hideLaneInfo was missed');

  // 5) Stale guidance (>5s without onNaviInfoUpdate) falls back to non-navigating cruise-style matching
  s.advance(6000);
  assert.equal(s.relay.getPilotDirectionHint().navigating, false, 'stale guidance (>5s) must fall back to cruise-style matching');

  // 6) TrafficPilotSharedFile logs strictly numeric PilotMatch diagnostic when applying live source
  const matchLogs = [];
  const fileCtx = vm.createContext({
    hilog: { info: (_d, tag, fmt, ...args) => { if (tag === 'PilotMatch') matchLogs.push({ fmt, args }); } },
    monotonicMs: () => 20000,
    Date: { now: () => wall },
    setTimeout: () => 1, clearTimeout() {},
  });
  for (const rel of ['model/NaviState.ets', 'navi/TrafficPilotLocalClient.ets', 'navi/TrafficPilotSharedFile.ets']) {
    const src = fs.readFileSync(path.join(etsRoot, rel), 'utf8')
      .replace(/^import [\s\S]*?;\r?\n/gm, '')
      .replace(/^export\s+\{[^}]*\}\s+from\s+[^;]+;\r?\n?/gm, '')
      .replace(/^export /gm, '');
    vm.runInContext(stripTypeScriptTypes(src, { mode: 'transform' }), fileCtx);
  }
  const reader = vm.runInContext('new TrafficPilotSharedFile()', fileCtx);
  const CruiseCtor = vm.runInContext('CruiseTelemetry', fileCtx);
  reader.uri = 'file://docs/storage/Users/currentUser/Download/test.json';
  reader.policy.acceptSharedFile(JSON.stringify(straightOnly), wall, 20000);
  const outSample = new CruiseCtor();
  reader.applyTo(outSample, 20000, 0, { navigating: true, laneDirection: 2, maneuverDirection: 2, nextMeters: 120 });
  assert.equal(outSample.lightSeconds, 25);
  assert.equal(matchLogs.length, 1);
  assert.deepEqual(matchLogs[0].args, [0, 1, 2, 2, 120, '2', 2, 2, 25, 60]);
});
