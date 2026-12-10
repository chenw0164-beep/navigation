// Regression tests for 1.3.34:
// 1. NativeCruiseLocation emits full CruiseGpsFix (raw WGS-84 + true GPS heading) for SdkRelay
// 2. SdkRelay.updateSystemGnss() feeds clean satellite GNSS (with true GPS bearing, bypassing AMap's
//    compass overwrite) via setIsUseExtraGPSData(true) + setExtraGPSData(1, loc) and auto-reverts on silence/stop
// 3. Exact 2026-12-08 road-test freeze reproduction: AMap onLocationChange stays pinned on old polyline
//    (next_m=0, distance_changes frozen) while un-snapped GNSS drives off-route -> Stage 1 reCalculateRoute
//    -> premature unchanged onSelectRouteId/onUpdateNaviPath ignored -> Stage 2 Hard Replan (stopNavi +
//    calculateDriveRouteForPoi -> selectRouteId + startNavi) without ending navigation or BLE nav-end!
// 4. Stage 2 failure & 12s timeout recovery, native yaw hang escalation, and far off-route (>=140m) detection
const { test } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const { stripTypeScriptTypes } = require('node:module');

const etsRoot = path.resolve(__dirname, '../harmony/entry/src/main/ets');
const flush = () => new Promise(resolve => setImmediate(resolve));

class List extends Array {
  add(v) { this.push(v); }
}

class Point {
  constructor(lat, lon) { this.latitude = lat; this.longitude = lon; }
  getLatitude() { return this.latitude; }
  getLongitude() { return this.longitude; }
}

function makePath({ label = '', length = 8896, time = 720, lights = 8, toll = 0, coords = [], trafficStatuses = null }) {
  return {
    getLabels: () => label,
    getAllLength: () => length,
    getAllTime: () => time,
    getTrafficLightCount: () => lights,
    getLightList: () => null,
    getAllCameras: () => null,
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

function setup1334() {
  let mono = 30000;
  let wallNow = Date.now();
  const logs = [];
  const models = [];
  const states = [];
  const shapes = [];
  const timers = new Map();
  let nextTimerId = 1;
  let geoLocationCb = null;

  const engine = {
    listeners: [],
    aimlessListeners: [],
    calcCalls: [],
    selectCalls: [],
    startNaviCalls: [],
    reCalcCalls: [],
    extraGpsModes: [],
    extraGpsData: [],
    multiModes: [],
    stopNaviCalls: 0,
    failCalcSubmit: false,
    failReCalc: false,
    pathsMap: new Map(),
    selectedRouteId: 12,
    addAMapNaviListener(l) { this.listeners.push(l); },
    removeAMapNaviListener(l) { this.listeners = this.listeners.filter(x => x !== l); },
    setIsUseInnerVoice() {},
    setCameraInfoUpdateEnabled() {},
    setShowCalculateRouteErrorDialog() {},
    setMultipleRouteNaviMode(v) { this.multiModes.push(v); },
    setIsUseExtraGPSData(v) { this.extraGpsModes.push(v); },
    setExtraGPSData(type, loc) { this.extraGpsData.push({ type, loc: { ...loc } }); },
    setCarInfo() {},
    setCruiseDetectedMode() {},
    addAimlessModeListener(l) { this.aimlessListeners.push(l); },
    removeAimlessModeListener(l) { this.aimlessListeners = this.aimlessListeners.filter(x => x !== l); },
    startAimlessMode() {},
    stopAimlessMode() {},
    stopNavi() { this.stopNaviCalls++; },
    calculateDriveRouteForPoi(from, to, way, strategy) {
      this.calcCalls.push({ from, to, way, strategy });
      return !this.failCalcSubmit;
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
      return true;
    },
    reCalculateRoute(strategy) {
      this.reCalcCalls.push(strategy);
      return !this.failReCalc;
    },
  };

  // Simulated WGS-84 -> GCJ-02 offset (+0.0010 lat, +0.0050 lon) to prove raw WGS-84 goes to
  // setExtraGPSData(type=1) while GCJ-02 goes to checkOffRoute & hard replan origin!
  const WGS_TO_GCJ_LAT = 0.0010;
  const WGS_TO_GCJ_LON = 0.0050;
  class Converter {
    from() { return this; }
    coord(p) { this.p = p; return this; }
    convert() { return new Point(this.p.latitude + WGS_TO_GCJ_LAT, this.p.longitude + WGS_TO_GCJ_LON); }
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
    setTimeout: (fn, delay) => {
      const id = nextTimerId++;
      timers.set(id, { fn, fireAt: mono + delay });
      return id;
    },
    clearTimeout: id => { timers.delete(id); },
    Date: FakeDate,
    LaneAction: { LANE_ACTION_NULL: 255, LANE_ACTION_AHEAD: 0, LANE_ACTION_LEFT: 1, LANE_ACTION_RIGHT: 3 },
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
    systemDateTime: {
      TimeType: { STARTUP: 1 },
      getUptime: () => mono,
    },
    geoLocationManager: {
      UserActivityScenario: { NAVIGATION: 1 },
      LocationSourceType: { GNSS: 1, NETWORK: 2, INDOOR: 3, RTK: 4 },
      LocationError: {
        LOCATING_FAILED_LOCATION_PERMISSION_DENIED: 1,
        LOCATING_FAILED_BACKGROUND_PERMISSION_DENIED: 2,
        LOCATING_FAILED_LOCATION_SWITCH_OFF: 3,
        LOCATING_FAILED_INTERNET_ACCESS_FAILURE: 4,
      },
      LocatingPriority: { PRIORITY_ACCURACY: 1, PRIORITY_LOCATING_SPEED: 2 },
      isLocationEnabled: () => true,
      getLastLocation: () => ({ latitude: 22.9000, longitude: 113.6000, timeStamp: wallNow }),
      getCurrentLocation: () => Promise.resolve({ latitude: 22.9000, longitude: 113.6000, timeStamp: wallNow }),
      onLocationChange: (_req, cb) => { geoLocationCb = cb; },
      on: () => {},
      off: (ev) => { if (ev === 'locationChange') geoLocationCb = null; },
    },
    monotonicMs: () => mono,
    etaFrom: () => '07:20',
  });

  for (const rel of [
    'model/NaviState.ets',
    'navi/TrafficPilotLocalClient.ets',
    'navi/NativeCruiseLocation.ets',
    'navi/SdkRelay.ets',
  ]) {
    const src = fs.readFileSync(path.join(etsRoot, rel), 'utf8')
      .replace(/^import [\s\S]*?;\r?\n/gm, '')
      .replace(/^export\s+\{[^}]*\}\s+from\s+[^;]+;\r?\n?/gm, '')
      .replace(/^export /gm, '');
    vm.runInContext(stripTypeScriptTypes(src, { mode: 'transform' }), ctx);
  }

  const exports = vm.runInContext('({ SdkRelay, NativeCruiseLocation })', ctx);
  const relay = new exports.SdkRelay({ getApplicationContext() { return this; } }, { push(m) { models.push(m); } });
  relay.setStateListener(s => states.push(s));
  relay.setRouteMapListener(pts => shapes.push(Array.from(pts, p => [p.latitude, p.longitude])));
  const mainListener = () => engine.listeners.find(l => l.onInitNaviSuccess);

  function advance(ms) {
    mono += ms;
    wallNow += ms;
    // Fire any due simulated timeouts in chronological order
    for (const [id, entry] of [...timers.entries()]) {
      if (entry.fireAt <= mono) {
        timers.delete(id);
        entry.fn();
      }
    }
  }

  return {
    ...exports, engine, relay, logs, models, states, shapes, mainListener,
    WGS_TO_GCJ_LAT, WGS_TO_GCJ_LON,
    emitGeoLocation: loc => geoLocationCb && geoLocationCb(loc),
    initOk: () => mainListener().onInitNaviSuccess(),
    advance,
    now: () => mono,
    wallNow: () => wallNow,
  };
}

test('NativeCruiseLocation emits full CruiseGpsFix (raw WGS-84 + true GPS direction) and stops cleanly', () => {
  const s = setup1334();
  const loc = new s.NativeCruiseLocation();
  const speeds = [];
  const fixes = [];
  assert.equal(loc.start((t, ms) => speeds.push({ t, ms }), f => fixes.push(f)), true);

  s.advance(100);
  s.emitGeoLocation({
    latitude: 22.9012, longitude: 113.6034, altitude: 25, accuracy: 6,
    speed: 15.0, direction: 123.5, sourceType: 1, isFromMock: false,
    timeStamp: s.wallNow(), timeSinceBoot: (s.now() - 20) * 1000000
  });
  assert.equal(speeds.length, 2); // initial -1 callback + valid 540 callback
  assert.equal(speeds.at(-1).t, 540); // 15 m/s = 54.0 km/h
  assert.equal(fixes.length, 1);
  assert.equal(fixes[0].latitude, 22.9012);
  assert.equal(fixes[0].longitude, 113.6034);
  assert.equal(fixes[0].speedMps, 15.0);
  assert.equal(fixes[0].direction, 123.5);

  // Inaccurate (>50m) fix is rejected from both speed and CruiseGpsFix
  s.advance(1000);
  s.emitGeoLocation({
    latitude: 22.9013, longitude: 113.6035, altitude: 25, accuracy: 80,
    speed: 15.0, direction: 123.5, sourceType: 1, isFromMock: false,
    timeStamp: s.wallNow(), timeSinceBoot: (s.now() - 20) * 1000000
  });
  assert.equal(fixes.length, 1);

  loc.stop();
  s.advance(1000);
  s.emitGeoLocation({
    latitude: 22.9014, longitude: 113.6036, altitude: 25, accuracy: 5,
    speed: 12.0, direction: 90, sourceType: 1, isFromMock: false,
    timeStamp: s.wallNow(), timeSinceBoot: (s.now() - 20) * 1000000
  });
  assert.equal(fixes.length, 1);
});

test('updateSystemGnss feeds WGS-84 + true GPS heading in navigation only, preserves moving bearing at red lights, and auto-reverts on silence/stop', async () => {
  const s = setup1334();
  const dest = { id: 'B0GPS1', name: '松山湖', address: '', latitude: 22.9500, longitude: 113.6500 };
  s.engine.pathsMap.set(12, makePath({ coords: [[22.901, 113.605], [22.950, 113.650]] }));

  // 1) Cruise mode must NEVER enable extra GPS mode
  s.relay.startCruise();
  s.relay.updateSystemGnss({
    latitude: 22.900, longitude: 113.600, altitude: 10, accuracy: 5,
    speedMps: 12, direction: 88, timeStamp: s.wallNow(), timeSinceBoot: 1, observedMs: s.now()
  });
  assert.equal(s.engine.extraGpsModes.length, 0);
  assert.equal(s.engine.extraGpsData.length, 0);

  // 2) Simulation mode must NEVER enable extra GPS mode
  s.relay.startTo(dest, true);
  s.initOk();
  await flush();
  s.mainListener().onCalculateRouteSuccess({ errorCode: 0, calcRouteType: 0 });
  s.relay.updateSystemGnss({
    latitude: 22.900, longitude: 113.600, altitude: 10, accuracy: 5,
    speedMps: 12, direction: 88, timeStamp: s.wallNow(), timeSinceBoot: 1, observedMs: s.now()
  });
  assert.equal(s.engine.extraGpsModes.length, 0);
  assert.equal(s.engine.extraGpsData.length, 0);
  s.relay.stop('switch');

  // 3) Real GPS navigation: feeds WGS-84 (type=1), provider='gps', speed in m/s, true GPS heading!
  s.relay.startTo(dest, false);
  await flush();
  s.mainListener().onCalculateRouteSuccess({ errorCode: 0, calcRouteType: 0 });

  s.advance(1000);
  s.relay.updateSystemGnss({
    latitude: 22.900, longitude: 113.600, altitude: 18, accuracy: 4.5,
    speedMps: 16.5, direction: 215.0, timeStamp: s.wallNow(), timeSinceBoot: 100, observedMs: s.now()
  });
  assert.deepEqual(s.engine.extraGpsModes, [true]);
  assert.equal(s.engine.extraGpsData.length, 1);
  assert.equal(s.engine.extraGpsData[0].type, 1, 'must pass type=1 (WGS-84) to setExtraGPSData');
  assert.equal(s.engine.extraGpsData[0].loc.provider, 'gps');
  assert.equal(s.engine.extraGpsData[0].loc.latitude, 22.900);
  assert.equal(s.engine.extraGpsData[0].loc.longitude, 113.600);
  assert.equal(s.engine.extraGpsData[0].loc.speed, 16.5);
  assert.equal(s.engine.extraGpsData[0].loc.direction, 215.0);
  assert.equal(s.engine.extraGpsData[0].loc.bearing, 215.0);
  assert.equal(s.engine.extraGpsData[0].loc.isOffset, false);

  // 4) Stopped at red light (speed=0, noisy direction=12): preserves last valid moving heading 215!
  s.advance(1000);
  s.relay.updateSystemGnss({
    latitude: 22.900, longitude: 113.600, altitude: 18, accuracy: 5,
    speedMps: 0.0, direction: 12.0, timeStamp: s.wallNow(), timeSinceBoot: 200, observedMs: s.now()
  });
  assert.equal(s.engine.extraGpsData.at(-1).loc.direction, 215.0);
  assert.equal(s.engine.extraGpsData.at(-1).loc.bearing, 215.0);

  // 5) GNSS silent for >8s (tunnel): refreshNavigationKeepalive reverts extra GPS back to false
  s.advance(9000);
  s.relay.refreshNavigationKeepalive(-1);
  assert.deepEqual(s.engine.extraGpsModes, [true, false]);

  // 6) GNSS recovers after tunnel -> re-enables; stop() reverts cleanly to false
  s.advance(1000);
  s.relay.updateSystemGnss({
    latitude: 22.901, longitude: 113.600, altitude: 18, accuracy: 5,
    speedMps: 14.0, direction: 10.0, timeStamp: s.wallNow(), timeSinceBoot: 300, observedMs: s.now()
  });
  assert.deepEqual(s.engine.extraGpsModes, [true, false, true]);
  s.relay.stop('user_end');
  assert.deepEqual(s.engine.extraGpsModes, [true, false, true, false]);
});

test('2026-12-08 freeze reproduction: pinned AMap onLocationChange + off-route GNSS triggers Stage 1 -> ignores unchanged update_path -> escalates to Stage 2 Hard Replan without exiting navigation', async () => {
  const s = setup1334();
  const dest = { id: 'B0FREEZE', name: '目的地', address: '', latitude: 22.9500, longitude: 113.6050 };
  const oldRoute = makePath({
    length: 8896, time: 720,
    coords: [[22.9010, 113.6050], [22.9250, 113.6050], [22.9500, 113.6050]],
    trafficStatuses: [{ status: 1, length: 8896 }],
  });
  const newRoute = makePath({
    length: 4124, time: 390,
    coords: [[22.9080, 113.6075], [22.9300, 113.6065], [22.9500, 113.6050]],
    trafficStatuses: [{ status: 1, length: 2500 }, { status: 2, length: 1624 }],
  });
  s.engine.pathsMap.set(12, oldRoute);

  s.relay.startTo(dest, false);
  s.initOk();
  await flush();
  s.mainListener().onCalculateRouteSuccess({ errorCode: 0, calcRouteType: 0 });
  assert.equal(s.relay.isRunning(), true);
  assert.equal(s.engine.multiModes.at(-1), false);

  // Initial guidance ticks once then freezes at next_m=0, mRouteRemainDis=3917 (exact 2026-12-08 06:57:49 state!)
  s.mainListener().onNaviInfoUpdate({
    mIcon: 3, mRouteRemainDis: 3917, mRouteRemainTime: 350, mSegRemainDis: 0, mCurSegIndex: 1,
    mCurRoadName: '旧路', mNextRoadName: '卡死路口'
  });

  const calcCountBefore = s.engine.calcCalls.length;
  const stopCountBefore = s.engine.stopNaviCalls;
  const startCountBefore = s.engine.startNaviCalls.length;

  // Drive ~256m EAST of the old polyline (GCJ lon 113.6075 vs route lon 113.6050) for 13 seconds,
  // while AMap onLocationChange stays PINNED ON THE OLD ROUTE (22.9050, 113.6050) & mRouteRemainDis stays FROZEN!
  for (let sec = 0; sec <= 12; sec++) {
    s.advance(1000);
    // Pinned map-matched SDK callback on old route!
    s.mainListener().onLocationChange({
      coord: { latitude: 22.9050, longitude: 113.6050 },
      bearing: 0, speed: 65, accuracy: 8, locationType: 0, time: s.wallNow()
    });
    s.mainListener().onNaviInfoUpdate({
      mIcon: 3, mRouteRemainDis: 3917, mRouteRemainTime: 350, mSegRemainDis: 0, mCurSegIndex: 1,
      mCurRoadName: '旧路', mNextRoadName: '卡死路口'
    });
    // Real un-snapped satellite GNSS 256m east (WGS lon 113.6025 -> GCJ lon 113.6075), moving north ~20m/s
    s.relay.updateSystemGnss({
      latitude: 22.9040 + sec * 0.00018, longitude: 113.6025, altitude: 20, accuracy: 5,
      speedMps: 18.0, direction: 5.0, timeStamp: s.wallNow(), timeSinceBoot: sec * 1000, observedMs: s.now()
    });

    if (sec === 3) {
      assert.equal(s.relay.getPilotDirectionHint().navigating, false, 'stale turn hint must neutralize by 3s off-route');
    }
    if (sec === 6) {
      assert.equal(s.engine.reCalcCalls.length, 1, 'Stage 1 reCalculateRoute must fire at 6s off-route via GNSS');
      // Simulate AMap emitting premature select_route:12 + update_path carrying UNCHANGED old route (as in 06:56:59 log!)
      s.mainListener().onSelectRouteId(12);
      s.mainListener().onUpdateNaviPath();
      assert.equal(s.relay.getPilotDirectionHint().navigating, false, 'unchanged update_path must NOT clear reroutingInFlight');
    }
  }

  // At sec=12 (6s after Stage 1 with no new route), Stage 2 Hard Replan must fire automatically!
  assert.equal(s.engine.stopNaviCalls, stopCountBefore + 1, 'Stage 2 must reset stuck native navi via stopNavi()');
  assert.equal(s.engine.calcCalls.length, calcCountBefore + 1, 'Stage 2 must call calculateDriveRouteForPoi from live GCJ origin');
  assert.equal(s.engine.calcCalls.at(-1).to.id, dest.id);
  // Origin passed to calculateDriveRouteForPoi must be converted GCJ-02 (lon 113.6075), NOT raw WGS-84 (113.6025)!
  assert.ok(Math.abs(s.engine.calcCalls.at(-1).from.coordinate.longitude - 113.6075) < 1e-6);
  // Navigation session MUST stay alive throughout hard replan (no UI exit, no BLE navigationEnded)!
  assert.equal(s.relay.isRunning(), true);
  assert.equal(s.relay.getMode(), 'navigation');
  assert.equal(s.models.some(m => m.navigationEnded), false, 'hard replan must NEVER emit BLE navigationEnded');

  // Engine returns brand-new route (routeId=14, 4124m)
  s.engine.pathsMap.clear();
  s.engine.pathsMap.set(14, newRoute);
  s.mainListener().onCalculateRouteSuccess({ errorCode: 0, calcRouteType: 0 });

  assert.equal(s.engine.selectCalls.at(-1), 14, 'hard replan must select new routeId');
  assert.equal(s.engine.startNaviCalls.length, startCountBefore + 1, 'hard replan must restart startNavi(GPS)');
  assert.equal(s.engine.startNaviCalls.at(-1).routeId, 14);
  assert.deepEqual(s.shapes.at(-1), [[22.9080, 113.6075], [22.9300, 113.6065], [22.9500, 113.6050]]);

  // Next guidance update carries new route length + traffic bar and restores active pilot hint!
  s.advance(1000);
  s.mainListener().onNaviInfoUpdate({
    mIcon: 9, mRouteRemainDis: 4100, mRouteRemainTime: 385, mSegRemainDis: 320, mCurSegIndex: 0,
    mCurRoadName: '新规划路', mNextRoadName: '目的地'
  });
  // 1.3.36: post-yaw totalMeters preserves completed trip distance (8896 - 3917 = 4979m) + new remaining 4124m = 9103m
  assert.equal(s.models.at(-1).totalMeters, 9103);
  assert.match(s.models.at(-1).trafficBar, /2/);
  assert.equal(s.relay.getPilotDirectionHint().navigating, true);
  assert.ok(s.logs.some(l => l.tag === 'SdkRelay' && l.fmt.includes('hard_replan_ok')));
});

test('Stage 2 hard replan timeout (12s) and native yaw hang (8s) recover cleanly; far off-route (>=140m) triggers even if remainDis ticks', async () => {
  const s = setup1334();
  const dest = { id: 'B0REC1', name: '恢复终点', address: '', latitude: 22.9500, longitude: 113.6050 };
  s.engine.pathsMap.set(12, makePath({
    length: 5000, time: 400,
    coords: [[22.9010, 113.6050], [22.9500, 113.6050]],
  }));

  s.relay.startTo(dest, false);
  s.initOk();
  await flush();
  s.mainListener().onCalculateRouteSuccess({ errorCode: 0, calcRouteType: 0 });

  // 1) Native onReCalculateRouteForYaw followed by temporary ERROR_CONNECTION(2) does NOT call stopNavi()
  const stopBeforeNativeErr = s.engine.stopNaviCalls;
  s.mainListener().onReCalculateRouteForYaw();
  s.mainListener().onCalculateRouteFailureForResult({ errorCode: 2 });
  assert.equal(s.engine.stopNaviCalls, stopBeforeNativeErr, 'native yaw network error must not force stopNavi');
  assert.equal(s.relay.isRunning(), true);

  // 2) Native onReCalculateRouteForYaw that hangs silently for 8s DOES escalate to Stage 2 Hard Replan
  s.advance(1000);
  s.relay.updateSystemGnss({
    latitude: 22.9040, longitude: 113.6025, altitude: 20, accuracy: 5,
    speedMps: 15, direction: 0, timeStamp: s.wallNow(), timeSinceBoot: 100, observedMs: s.now()
  });
  s.mainListener().onReCalculateRouteForYaw();
  const calcBeforeHang = s.engine.calcCalls.length;
  s.advance(8000);
  assert.equal(s.engine.calcCalls.length, calcBeforeHang + 1, '8s silent native yaw hang must escalate to Stage 2');

  // 3) If Stage 2 itself hangs for 12s, recoverFromFailedHardReplan calls startNavi(GPS) so nav stays alive!
  const startBeforeRecover = s.engine.startNaviCalls.length;
  s.advance(12000);
  assert.equal(s.engine.startNaviCalls.length, startBeforeRecover + 1, '12s Stage 2 timeout must resume startNavi');
  assert.equal(s.relay.isRunning(), true);
  assert.ok(s.logs.some(l => l.tag === 'SdkRelay' && l.fmt.includes('hard_replan_recover')));

  // 4) After 15s cooldown, far off-route (>=140m east) triggers watchdog EVEN IF mRouteRemainDis ticks once!
  s.advance(15000);
  const reCalcBeforeFar = s.engine.reCalcCalls.length;
  for (let sec = 0; sec <= 7; sec++) {
    s.advance(1000);
    // Tick mRouteRemainDis slightly so remainFrozen becomes false!
    s.mainListener().onNaviInfoUpdate({
      mIcon: 9, mRouteRemainDis: 4800 - sec * 5, mRouteRemainTime: 380, mSegRemainDis: 200, mCurSegIndex: 0,
      mCurRoadName: '旧路', mNextRoadName: '旧下路口'
    });
    s.relay.updateSystemGnss({
      latitude: 22.9060 + sec * 0.00018, longitude: 113.6020, // GCJ lon 113.6070 -> ~205m east (>=140m!)
      altitude: 20, accuracy: 5, speedMps: 16, direction: 0,
      timeStamp: s.wallNow(), timeSinceBoot: 500 + sec * 1000, observedMs: s.now()
    });
  }
  assert.equal(s.engine.reCalcCalls.length, reCalcBeforeFar + 1, 'far off-route (>=140m) must trigger watchdog even if remainDis ticked');
});
