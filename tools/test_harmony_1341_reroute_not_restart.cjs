// Regression tests for Navigation 1.3.41 (2026-12-10 road-test fixes):
// 1) Exact 2026-12-10 07:31:45..07:31:48 reproduction: Stage 2 Hard Replan after stale_recalc_origin (347m)
//    MUST NOT be treated or announced as "restarting navigation":
//    - Suppresses AMap SDK automatic NAVI_START_TEXT ("开始导航，全程1.2公里...") and NAVI_END_TEXT ("导航结束")
//      via stopSpeak() before/after startNavi() + onGetNavigationTextAndType interception.
//    - Plays custom TTS "已为您重新规划路线" exactly once, then resumes normal turn-by-turn voice via startSpeak().
//    - Defers intermediate select_route:0 (1611m) & update_path callbacks while pendingCalcKind==='reroute'/rerouteHardActive,
//      committing the final 1163m route ONCE atomically while preserving tripCompletedMeters & routeTotalMeters.
//    - Never emits BLE navigationEnded, never re-triggers destinationStartedCb, never logs a new NavRun start.
//    - Re-applies setIsUseExtraGPSData(true) across stopNavi+startNavi when extra GPS was active.
// 2) Fallback path when AMap drops NAVI_START_TEXT natively before callback: 550ms announce + 2200ms startSpeak().
// 3) Real user-initiated startTo() clears speech suppression and calls startSpeak() so real navigation always speaks.
// 4) Exact 2026-12-10 07:12:13..07:12:19 slow-traffic off-route reproduction: dist>=75m + frozen + moved>=15m + 6s
//    triggers Stage 1 recalc in 6s instead of 12s, while stationary drift (moved<15m) still does not false-trigger.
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

function makePath({ length = 8351, time = 900, lights = 6, coords = [], trafficStatuses = null }) {
  return {
    getLabels: () => '',
    getAllLength: () => length,
    getAllTime: () => time,
    getTrafficLightCount: () => lights,
    getLightList: () => null,
    getAllCameras: () => null,
    getTollCost: () => 0,
    getCoordList: () => List.from(coords.map(([la, lo]) => new Point(la, lo))),
    getTrafficStatuses: () => trafficStatuses ? List.from(trafficStatuses.map(t => ({
      getStatus: () => t.status,
      getTrafficFineStatus: () => 0,
      getLength: () => t.length
    }))) : null,
    getSteps: () => null,
  };
}

function setup1341() {
  let mono = 60000;
  let wallNow = Date.now();
  const logs = [];
  const models = [];
  const states = [];
  const syncs = [];
  const destStarts = [];
  const timers = new Map();
  let nextTimerId = 1;

  const engine = {
    listeners: [],
    calcCalls: [],
    selectCalls: [],
    startNaviCalls: [],
    reCalcCalls: [],
    extraGpsModes: [],
    innerVoiceCalls: [],
    stopSpeakCalls: 0,
    startSpeakCalls: 0,
    playTtsCalls: [],
    stopNaviCalls: 0,
    pathsMap: new Map(),
    selectedRouteId: 12,
    fireSelectSyncInSelect: false,
    addAMapNaviListener(l) { this.listeners.push(l); },
    removeAMapNaviListener(l) { this.listeners = this.listeners.filter(x => x !== l); },
    setUseInnerVoice(u, cb) { this.innerVoiceCalls.push({ u, cb }); },
    setIsUseInnerVoice(u) { this.innerVoiceCalls.push({ u, cb: false }); },
    stopSpeak() { this.stopSpeakCalls++; },
    startSpeak() { this.startSpeakCalls++; },
    playTTS(text, force) { this.playTtsCalls.push({ text, force }); return true; },
    setCameraInfoUpdateEnabled() {},
    setTrafficStatusUpdateEnabled() {},
    setShowCalculateRouteErrorDialog() {},
    setMultipleRouteNaviMode() {},
    setIsUseExtraGPSData(v) { this.extraGpsModes.push(v); },
    setExtraGPSData() {},
    setCarInfo() {},
    stopNavi() { this.stopNaviCalls++; },
    calculateDriveRouteForPoi(from, to, way, strategy) {
      this.calcCalls.push({ from, to, way, strategy });
      return true;
    },
    getNaviPaths() { return this.pathsMap; },
    getNaviPath() { return this.pathsMap.get(this.selectedRouteId) ?? [...this.pathsMap.values()][0] ?? null; },
    selectRouteId(id) {
      this.selectCalls.push(id);
      if (this.pathsMap.has(id)) {
        this.selectedRouteId = id;
        if (this.fireSelectSyncInSelect) {
          for (const l of this.listeners) {
            if (l.onSelectRouteId) l.onSelectRouteId(0);
            if (l.onUpdateNaviPath) l.onUpdateNaviPath();
          }
        }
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
      return true;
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

  const NaviTTSType = {
    NAVIINFO_TEXT: 1,
    NAVI_START_TEXT: 2,
    NAVI_END_TEXT: 3,
    CUSTOM_TTS_TEXT: 4,
    INTERRUPT_CURRENT: 5,
    NAVI_YAW: 6,
  };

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
    Date,
    LaneAction: { LANE_ACTION_NULL: 255, LANE_ACTION_AHEAD: 0, LANE_ACTION_LEFT: 1, LANE_ACTION_RIGHT: 3 },
    AMapCarInfo: class { setCarType() {} setRestriction() {} },
    AMapPrivacyAgreeStatus: {}, AMapPrivacyInfoStatus: {}, AMapPrivacyShowStatus: {},
    AppInfo: { setApiKey() {} }, initializeDestinationSearch() {},
    NaviSetting: { updatePrivacyShow() {}, updatePrivacyAgree() {} },
    AMapNaviFactory: { getAMapNaviInstance: () => engine, destroyAMapNaviInstance() {} },
    NaviType: { GPS: 0, EMULATOR: 1 },
    NaviTTSType,
    NaviLatLng: Point, NaviPoi: Poi, DPoint: Point,
    CoordinateConverter: Converter, CoordType: { GPS: 6 },
    TransportType: { Drive: 1 },
    PathPlanningStrategy: {
      DRIVING_MULTIPLE_ROUTES_DEFAULT: 10,
      MOTOR_MULTIPLE_DEFAULT: 21,
      MOTOR_MULTIPLE_AVOID_HIGHWAY: 22,
    },
    CameraType: { SPEED: 0 },
    CarEnterCameraStatus: { ENTER: 1 },
    ArrayList: List,
    HashMap: Map,
    PathPlanningErrCode: { ERROR_CONNECTION: 2, ERROR_ENDPOINT: 6 },
    systemDateTime: {
      TimeType: { STARTUP: 1 },
      getUptime: () => mono,
    },
    geoLocationManager: {
      LocatingPriority: { PRIORITY_ACCURACY: 1, PRIORITY_LOCATING_SPEED: 2 },
      isLocationEnabled: () => true,
      getLastLocation: () => ({ latitude: 22.9200, longitude: 113.6000, timeStamp: wallNow }),
      getCurrentLocation: () => Promise.resolve({ latitude: 22.9200, longitude: 113.6000, timeStamp: wallNow }),
    },
    monotonicMs: () => mono,
    etaFrom: () => '07:35',
  });

  for (const rel of ['model/NaviState.ets', 'navi/TrafficPilotLocalClient.ets', 'navi/SdkRelay.ets']) {
    const src = fs.readFileSync(path.join(etsRoot, rel), 'utf8')
      .replace(/^import [\s\S]*?;\r?\n/gm, '')
      .replace(/^export /gm, '');
    vm.runInContext(stripTypeScriptTypes(src, { mode: 'transform' }), ctx, { filename: rel });
  }

  const ble = { push: m => models.push(m) };
  const SdkRelayCtor = vm.runInContext('SdkRelay', ctx);
  const relay = new SdkRelayCtor({ getApplicationContext: () => ({}) }, ble);
  relay.setStateListener(t => states.push(t));
  relay.setDestinationStartedListener(d => destStarts.push(d));
  relay.setRouteSyncListener((pts, active, reason) => syncs.push({ count: pts.length, active, reason }));

  const advance = (ms) => {
    const target = mono + ms;
    while (true) {
      let nextId = null;
      let nextAt = target + 1;
      for (const [id, t] of timers.entries()) {
        if (t.fireAt <= target && t.fireAt < nextAt) {
          nextAt = t.fireAt;
          nextId = id;
        }
      }
      if (nextId === null) break;
      const t = timers.get(nextId);
      timers.delete(nextId);
      mono = t.fireAt;
      wallNow += 1;
      t.fn();
    }
    mono = target;
    wallNow += ms;
  };

  return {
    relay, engine, logs, models, states, syncs, destStarts, NaviTTSType,
    now: () => mono,
    wallNow: () => wallNow,
    advance,
    mainListener: () => engine.listeners[0],
    initOk: () => engine.listeners[0].onInitNaviSuccess(),
  };
}

test('2026-12-10 07:31:45..48 hard_replan suppresses NAVI_START_TEXT, defers premature select_route, and speaks reroute once without restarting nav', async () => {
  const s = setup1341();
  const dest = { id: 'B0DAY10', name: '公司', address: '', latitude: 22.9600, longitude: 113.6000 };
  const routeInit = makePath({
    length: 3839, time: 420, lights: 3,
    coords: [[22.9200, 113.6000], [22.9400, 113.6000], [22.9600, 113.6000]],
    trafficStatuses: [{ status: 1, length: 3839 }],
  });
  const staleRoute = makePath({
    length: 3800, time: 410, lights: 3,
    // 347m west of live car at lon 113.6034
    coords: [[22.9350, 113.6000], [22.9600, 113.6000]],
    trafficStatuses: [{ status: 1, length: 3800 }],
  });
  const intermediateRoute = makePath({
    length: 1611, time: 200, lights: 2,
    coords: [[22.9460, 113.6034], [22.9600, 113.6000]],
    trafficStatuses: [{ status: 1, length: 1611 }],
  });
  const finalRoute = makePath({
    length: 1163, time: 150, lights: 0,
    coords: [[22.9480, 113.6034], [22.9600, 113.6000]],
    trafficStatuses: [{ status: 1, length: 1163 }],
  });

  s.engine.pathsMap.set(12, routeInit);
  s.relay.startTo(dest, false);
  s.initOk();
  await flush();
  s.mainListener().onCalculateRouteSuccess({ errorCode: 0, calcRouteType: 0 });
  assert.equal(s.engine.innerVoiceCalls[0].u, true);
  assert.equal(s.engine.innerVoiceCalls[0].cb, true, 'must enable inner voice with TTS text callback');
  assert.equal(s.destStarts.length, 1);

  // Car travels 2228m along routeInit (remain=1611m)
  s.mainListener().onNaviInfoUpdate({
    mIcon: 9, mRouteRemainDis: 1611, mRouteRemainTime: 180, mSegRemainDis: 104, mCurSegIndex: 0,
    mCurRoadName: '原路', mNextRoadName: '路口'
  });

  // Drive off-route ~347m east (lon 113.6034 vs 113.6000) to trigger Stage 1 -> stale_recalc_origin -> Stage 2
  for (let i = 0; i < 4; i++) {
    s.advance(1000);
    s.relay.updateSystemGnss({
      latitude: 22.9450 + i * 0.00015, longitude: 113.6034, altitude: 15, accuracy: 5,
      speedMps: 14, direction: 0, timeStamp: s.wallNow(), timeSinceBoot: i * 1000, observedMs: s.now()
    });
  }
  assert.equal(s.engine.reCalcCalls.length, 1, 'Stage 1 reCalculateRoute fired');

  // Stage 1 returns a stale-origin route 347m away -> escalates immediately to Stage 2 Hard Replan
  s.engine.pathsMap.clear();
  s.engine.pathsMap.set(13, staleRoute);
  const stopSpeakBeforeHard = s.engine.stopSpeakCalls;
  s.mainListener().onCalculateRouteSuccess({ errorCode: 0, calcRouteType: 12 });
  assert.equal(s.engine.stopNaviCalls, 1);
  assert.ok(s.engine.stopSpeakCalls > stopSpeakBeforeHard, 'triggerHardReplan stops voice before stopNavi');

  // If stopNavi emits NAVI_END_TEXT ("导航结束"), it must be suppressed!
  const stopSpeakBeforeEndTts = s.engine.stopSpeakCalls;
  s.mainListener().onGetNavigationTextAndType('导航结束', s.NaviTTSType.NAVI_END_TEXT);
  assert.equal(s.engine.stopSpeakCalls, stopSpeakBeforeEndTts + 1);

  // Reproduce 07:31:47.702 intermediate select_route:0 (1611m) & update_path BEFORE onCalculateRouteSuccess!
  s.syncs.length = 0;
  s.engine.pathsMap.clear();
  s.engine.pathsMap.set(14, intermediateRoute);
  s.mainListener().onSelectRouteId(0);
  s.mainListener().onUpdateNaviPath();
  assert.equal(s.syncs.length, 0, 'intermediate select_route/update_path during hard replan MUST be deferred');

  // Final route (1163m) arrives; selectRouteId ALSO synchronously emits onSelectRouteId/onUpdateNaviPath
  s.engine.pathsMap.clear();
  s.engine.pathsMap.set(15, finalRoute);
  s.engine.fireSelectSyncInSelect = true;
  const startSpeakBeforeSuccess = s.engine.startSpeakCalls;
  const extraGpsBeforeSuccess = s.engine.extraGpsModes.length;
  s.mainListener().onCalculateRouteSuccess({ errorCode: 0, calcRouteType: 0 });

  assert.equal(s.syncs.length, 1, 'only ONE final route_sync emitted for hard_replan');
  assert.equal(s.syncs[0].reason, 'hard_replan');
  assert.equal(s.destStarts.length, 1, 'hard_replan must NEVER re-trigger destinationStartedCb');
  assert.equal(s.models.some(m => m.navigationEnded), false, 'hard_replan must NEVER emit BLE navigationEnded');
  assert.equal(s.logs.filter(l => l.tag === 'NavRun' && l.args[0] === 'start').length, 1,
    'hard_replan must NOT log a new NavRun start');
  assert.equal(s.engine.extraGpsModes.length, extraGpsBeforeSuccess + 1);
  assert.equal(s.engine.extraGpsModes.at(-1), true, 'extra GPS mode re-affirmed after stopNavi+startNavi');
  assert.equal(s.engine.startSpeakCalls, startSpeakBeforeSuccess, 'voice stays suppressed until NAVI_START_TEXT window passes');

  // 380ms after startNavi, AMap SDK emits NAVI_START_TEXT ("开始导航，全程1.2公里，大约需要4分钟")
  s.advance(380);
  const stopSpeakAtGreeting = s.engine.stopSpeakCalls;
  s.mainListener().onGetNavigationTextAndType('开始导航，全程1.2公里，大约需要4分钟', s.NaviTTSType.NAVI_START_TEXT);
  assert.equal(s.engine.stopSpeakCalls, stopSpeakAtGreeting + 1, 'NAVI_START_TEXT must be immediately killed by stopSpeak()');
  assert.deepEqual(s.engine.playTtsCalls, [{ text: '已为您重新规划路线', force: true }],
    'must announce reroute once instead of starting navigation');

  // 400ms later, normal voice guidance resumes cleanly via startSpeak(), and the 550ms fallback does NOT speak a second time!
  s.advance(450);
  assert.equal(s.engine.startSpeakCalls, startSpeakBeforeSuccess + 1, 'normal turn-by-turn voice resumed via startSpeak()');
  assert.equal(s.engine.playTtsCalls.length, 1, 'reroute announcement must never duplicate');

  // Verify completed trip distance preserved (3839 - 1611 = 2228m) + 1163m = 3391m (NOT reset to 1163m!)
  const hardOkLog = s.logs.find(l => l.tag === 'SdkRelay' && l.fmt.includes('hard_replan_ok'));
  assert.ok(hardOkLog);
  assert.equal(hardOkLog.args[3], 3391);

  // Subsequent normal turn-by-turn TTS passes through un-suppressed
  const stopSpeakBeforeNormal = s.engine.stopSpeakCalls;
  s.mainListener().onGetNavigationTextAndType('前方200米右转', s.NaviTTSType.NAVIINFO_TEXT);
  assert.equal(s.engine.stopSpeakCalls, stopSpeakBeforeNormal);
});

test('Hard replan fallback announces reroute at 550ms and resumes startSpeak at 2200ms when AMap suppresses NAVI_START_TEXT internally; real startTo restores speech', async () => {
  const s = setup1341();
  const dest = { id: 'B0FALL', name: '终点', address: '', latitude: 22.9600, longitude: 113.6000 };
  s.engine.pathsMap.set(12, makePath({
    length: 5000, coords: [[22.9200, 113.6000], [22.9600, 113.6000]],
  }));
  s.relay.startTo(dest, false);
  s.initOk();
  await flush();
  s.mainListener().onCalculateRouteSuccess({ errorCode: 0, calcRouteType: 0 });

  // Trigger Stage 1 -> timeout -> Stage 2 hard replan
  for (let i = 0; i < 4; i++) {
    s.advance(1000);
    s.relay.updateSystemGnss({
      latitude: 22.9300 + i * 0.00015, longitude: 113.6030, altitude: 15, accuracy: 5,
      speedMps: 15, direction: 0, timeStamp: s.wallNow(), timeSinceBoot: i * 1000, observedMs: s.now()
    });
  }
  s.advance(4000); // Stage 1 timeout -> Stage 2
  assert.equal(s.engine.stopNaviCalls, 1);

  s.engine.pathsMap.clear();
  s.engine.pathsMap.set(14, makePath({
    length: 3200, coords: [[22.9305, 113.6030], [22.9600, 113.6000]],
  }));
  const startSpeakBefore = s.engine.startSpeakCalls;
  s.mainListener().onCalculateRouteSuccess({ errorCode: 0, calcRouteType: 0 });
  assert.equal(s.engine.playTtsCalls.length, 0, 'waits 550ms before fallback reroute voice');

  s.advance(550);
  assert.deepEqual(s.engine.playTtsCalls, [{ text: '已为您重新规划路线', force: true }]);
  assert.equal(s.engine.startSpeakCalls, startSpeakBefore);

  s.advance(1700);
  assert.equal(s.engine.startSpeakCalls, startSpeakBefore + 1, 'startSpeak() resumes after 2200ms window');
});

test('2026-12-10 07:12:13..19 slow-traffic off-route triggers Stage 1 in 6s at dist>=75m & moved>=15m while ignoring stationary drift', async () => {
  const s = setup1341();
  const dest = { id: 'B0SLOW', name: '慢速偏航终点', address: '', latitude: 22.9600, longitude: 113.6000 };
  s.engine.pathsMap.set(12, makePath({
    length: 4146, coords: [[22.9200, 113.6000], [22.9600, 113.6000]],
  }));
  s.relay.startTo(dest, false);
  s.initOk();
  await flush();
  s.mainListener().onCalculateRouteSuccess({ errorCode: 0, calcRouteType: 0 });

  // 1) Stationary 80m off-route drift (moved < 15m over 8s) must NOT trigger recalc
  for (let i = 0; i < 8; i++) {
    s.advance(1000);
    s.relay.updateSystemGnss({
      latitude: 22.9300 + i * 0.000005, longitude: 113.60078, altitude: 15, accuracy: 5,
      speedMps: 0.5, direction: 0, timeStamp: s.wallNow(), timeSinceBoot: i * 1000, observedMs: s.now()
    });
  }
  assert.equal(s.engine.reCalcCalls.length, 0, 'stationary GPS drift (<15m) must not trigger slow off-route recalc');

  // 2) Slow city driving (~3m/s) ~80m off-route with remainDis frozen: crosses 15m+ at 6s -> triggers immediately!
  s.relay.updateSystemGnss({
    latitude: 22.9300, longitude: 113.6000, altitude: 15, accuracy: 5,
    speedMps: 3, direction: 0, timeStamp: s.wallNow(), timeSinceBoot: 9000, observedMs: s.now()
  }); // back on route to reset anchor
  for (let i = 0; i < 7; i++) {
    s.advance(1000);
    s.relay.updateSystemGnss({
      latitude: 22.9305 + i * 0.000028, longitude: 113.60078, altitude: 15, accuracy: 5,
      speedMps: 3, direction: 0, timeStamp: s.wallNow(), timeSinceBoot: 10000 + i * 1000, observedMs: s.now()
    });
  }
  assert.equal(s.engine.reCalcCalls.length, 1, 'slow off-route (dist>=75m, moved>=15m, off>=6s, frozen) triggers Stage 1 in 6s');
});
