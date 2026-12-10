// Regression tests for Navigation HarmonyOS 1.3.33 (2026-12-07 road-test fixes):
// 1. FFE1 500B budget compaction keeps nav_active=1, tbar, and 6 lanes (never strips tbar or drops to cruise_only heartbeat)
// 2. Real-time TMC enable (setTrafficStatusUpdateEnabled), engine getTrafficStatuses fallback, and segment-first map emission
// 3. Stationary/slow-traffic navigation keepalive + system GNSS fallback speed preventing ESP32 30s freeze/timeout
// 4. Road-class / road-name / speed-aware guard preventing false 40 km/h speed limit on highways & expressways
// 5. Stationary red-light direction stability (no 5s flip-flop while stopped) & early turn-lane >350m guard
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

function loadEts(relPaths, extraGlobals = {}) {
  const ctx = vm.createContext(Object.assign({
    console: { info() {}, warn() {}, error() {} },
    hilog: { info() {}, warn() {}, error() {} },
  }, extraGlobals));
  for (const rel of relPaths) {
    const src = fs.readFileSync(path.join(etsRoot, rel), 'utf8')
      .replace(/^import [\s\S]*?;\r?\n/gm, '')
      .replace(/^export\s+\{[^}]*\}\s+from\s+[^;]+;\r?\n?/gm, '')
      .replace(/^export /gm, '');
    vm.runInContext(stripTypeScriptTypes(src, { mode: 'transform' }), ctx);
  }
  return ctx;
}

function setupSdk({ engineTrafficStatuses = null, steps = null } = {}) {
  let mono = 20000;
  let wallNow = Date.now();
  const logs = [];
  const models = [];
  const listenerOrder = [];
  const tmcCalls = [];
  const engineTrafficQueries = [];

  const LaneAction = {
    LANE_ACTION_NULL: 255,
    LANE_ACTION_AHEAD: 0,
    LANE_ACTION_LEFT: 1,
    LANE_ACTION_AHEAD_LEFT: 2,
    LANE_ACTION_RIGHT: 3,
    LANE_ACTION_AHEAD_RIGHT: 4,
    LANE_ACTION_LU_TURN: 5,
  };

  const mainPath = {
    getLabels: () => '推荐',
    getAllLength: () => 43789,
    getAllTime: () => 3600,
    getTrafficLightCount: () => 12,
    getLightList: () => List.from([new Point(22.92, 113.62)]),
    getAllCameras: () => null,
    getTollCost: () => 25,
    getCoordList: () => List.from([new Point(22.90, 113.60), new Point(22.95, 113.65), new Point(23.00, 113.70)]),
    getTrafficStatuses: () => null, // Force engine fallback check!
    getSteps: () => steps ? List.from(steps) : null,
  };

  const engine = {
    listeners: [],
    pathsMap: new Map([[12, mainPath]]),
    selectedRouteId: 12,
    addAMapNaviListener(l) { this.listeners.push(l); },
    removeAMapNaviListener(l) { this.listeners = this.listeners.filter(x => x !== l); },
    setIsUseInnerVoice() {},
    setCameraInfoUpdateEnabled() {},
    setTrafficStatusUpdateEnabled(v) { tmcCalls.push(v); },
    setShowCalculateRouteErrorDialog() {},
    setMultipleRouteNaviMode() {},
    setCarInfo() {},
    stopNavi() {},
    stopAimlessMode() {},
    removeAimlessModeListener() {},
    calculateDriveRouteForPoi() { return true; },
    getNaviPaths() { return this.pathsMap; },
    getNaviPath() { return this.pathsMap.get(this.selectedRouteId) ?? null; },
    getTrafficStatuses(startPos, dist) {
      engineTrafficQueries.push({ startPos, dist });
      return engineTrafficStatuses ? List.from(engineTrafficStatuses.map(t => ({
        getStatus: () => t.status,
        getTrafficFineStatus: () => t.fine ?? 0,
        getLength: () => t.length,
      }))) : null;
    },
    selectRouteId(id) { this.selectedRouteId = id; return true; },
    startNavi() { return true; },
  };

  const RealDate = Date;
  class FakeDate extends RealDate {
    constructor(...args) { super(...(args.length ? args : [wallNow])); }
    static now() { return wallNow; }
  }

  const ctx = loadEts(['model/NaviState.ets', 'navi/TrafficPilotLocalClient.ets', 'navi/SdkRelay.ets'], {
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
    NaviType: { GPS: 0, EMULATOR: 1 }, NaviLatLng: Point,
    NaviPoi: class { constructor(n, c, id) { this.name = n; this.coordinate = c; this.id = id; } },
    DPoint: Point,
    CoordinateConverter: class { from() { return this; } coord(p) { this.p = p; return this; } convert() { return this.p; } },
    CoordType: { GPS: 6 },
    TransportType: { Drive: 1 },
    PathPlanningStrategy: { DRIVING_MULTIPLE_ROUTES_DEFAULT: 10 },
    PathPlanningErrCode: {},
    geoLocationManager: {
      isLocationEnabled: () => true,
      LocatingPriority: { PRIORITY_ACCURACY: 1, PRIORITY_LOCATING_SPEED: 2 },
      getLastLocation: () => ({ latitude: 22.90, longitude: 113.60, timeStamp: wallNow }),
      getCurrentLocation: () => Promise.resolve({ latitude: 22.90, longitude: 113.60, timeStamp: wallNow }),
    },
    monotonicMs: () => mono,
    etaFrom: () => '17:21',
  });

  const exports = vm.runInContext(
    '({ SdkRelay, NaviModel, CruiseTelemetry, buildSnapshot, appendCruise, enforceFrameBudget, utf8ByteLength, TrafficPilotLocalPolicy, resolveAutoPilotDirection, isHighSpeedRoad, isRampOrExitRoadType, shouldApplySmallRoadDefaultLimit })',
    ctx
  );
  const relay = new exports.SdkRelay({ getApplicationContext() { return this; } }, { push(m) { models.push(m); } });
  relay.setRouteSegmentsListener(segs => { if (segs.length > 0) listenerOrder.push('segments'); });
  relay.setRouteMapListener(pts => { if (pts.length > 0) listenerOrder.push('points'); });
  const mainListener = () => engine.listeners.find(l => l.onInitNaviSuccess);

  return {
    ...exports, engine, relay, logs, models, listenerOrder, tmcCalls, engineTrafficQueries,
    mainListener,
    initOk: () => mainListener().onInitNaviSuccess(),
    advance: ms => { mono += ms; wallNow += ms; },
    now: () => mono,
    wallNow: () => wallNow,
  };
}

test('Issue #3 & #4: merged nav + cruise + 6 lanes + camera + 24-slot tbar fits <=500B without stripping tbar or freezing HUD to cruise_only', () => {
  const ctx = loadEts(['model/NaviState.ets'], { monotonicMs: () => 10000 });
  const { NaviModel, CruiseTelemetry, buildSnapshot, enforceFrameBudget, utf8ByteLength } = vm.runInContext(
    '({ NaviModel, CruiseTelemetry, buildSnapshot, enforceFrameBudget, utf8ByteLength })', ctx
  );

  for (const laneCount of [0, 2, 3, 4, 6]) {
    for (const hasCam of [false, true]) {
      const m = new NaviModel();
      m.navActive = true;
      m.amapConnected = true;
      m.road = '广深沿江高速公路主线';
      m.nextRoad = '虎门大桥南沙方向出口';
      m.remainMeters = 43789;
      m.totalMeters = 43789;
      m.trafficBar = '111111112222333344221111';
      m.remainSeconds = 3600;
      m.eta = '17:21';
      m.speed = 87.64312894726562;
      m.nextMeters = 16377;
      m.act = 9;
      m.lights = 12;
      m.speedLimit = 120;
      m.camCount = hasCam ? 1 : 0;
      m.camDist = hasCam ? 320 : -1;
      const twoDigitCodes = [16, 17, 18, 19, 20, 21];
      m.laneArrows = twoDigitCodes.slice(0, laneCount);
      m.laneOpt = new Array(laneCount).fill(1);
      m.laneRecDir = new Array(laneCount).fill(1);

      const cruise = new CruiseTelemetry();
      cruise.speedTenths = 876;
      cruise.speedUntilMs = 13000;
      cruise.limitKph = 120;
      cruise.limitUntilMs = 15000;
      cruise.cameraDist = hasCam ? 320 : -1;
      cruise.cameraUntilMs = hasCam ? 14000 : 0;
      cruise.lightDirection = 2;
      cruise.lightStatus = 2;
      cruise.lightSeconds = 25;
      cruise.lightObservedMs = 10000;
      cruise.lightUntilMs = 15000;

      const raw = buildSnapshot(m, cruise, 10000);
      const wire = enforceFrameBudget(raw);
      const bytes = utf8ByteLength(wire);
      assert.ok(bytes <= 500, `lanes=${laneCount} cam=${hasCam} wire=${bytes}B must fit <=500B`);
      const parsed = JSON.parse(wire);
      assert.equal(parsed.nav_active, 1, `lanes=${laneCount} cam=${hasCam} must NOT degrade to cruise_only heartbeat`);
      assert.equal(parsed.status, undefined, 'must not become cruise_only heartbeat');
      assert.equal(parsed.tbar, '111111112222333344221111', `lanes=${laneCount} cam=${hasCam} must preserve full 24-slot tbar`);
      assert.equal(parsed.total_m, 43789);
      assert.equal(parsed.dist_m, 43789);
      assert.equal(parsed.spd, 87.6);
      assert.equal(parsed.spd_limit, 120);
      assert.equal(parsed.tl_s, 25);
      if (laneCount > 0) {
        assert.deepEqual(parsed.lane_arrow, twoDigitCodes.slice(0, laneCount));
        assert.deepEqual(parsed.lane_opt, new Array(laneCount).fill(1));
        assert.deepEqual(parsed.lane_rec_dir, new Array(laneCount).fill(1));
      } else {
        assert.equal(parsed.lane_arrow, undefined);
      }
    }
  }
});

test('Issue #4: SdkRelay enables TMC updates, falls back to engine.getTrafficStatuses(), and emits segments before points', async () => {
  const s = setupSdk({
    engineTrafficStatuses: [
      { status: 1, length: 20000 },
      { status: 2, length: 12000 },
      { status: 3, length: 11789 },
    ],
  });
  const dest = { id: 'B0TMC1', name: '深圳湾口岸', address: '', latitude: 23.0, longitude: 113.7 };
  assert.equal(s.relay.startTo(dest, false), true);
  assert.deepEqual(s.tmcCalls, [true], 'init must call setTrafficStatusUpdateEnabled(true)');
  s.initOk();
  await flush();
  s.mainListener().onCalculateRouteSuccess({ errorCode: 0, calcRouteType: 0 });

  assert.equal(s.engineTrafficQueries.length, 1);
  assert.deepEqual(s.engineTrafficQueries[0], { startPos: 0, dist: 43789 });
  assert.deepEqual(s.listenerOrder.slice(0, 2), ['segments', 'points'], 'segments must emit before route points');

  s.mainListener().onNaviInfoUpdate({
    mIcon: 9, mRouteRemainDis: 43000, mRouteRemainTime: 3500, mSegRemainDis: 8000,
    mCurSegIndex: 0, mCurLinkIndex: 0, mCurRoadName: '广深沿江高速', mNextRoadName: '虎门大桥'
  });
  const tbar = s.models.at(-1).trafficBar;
  assert.equal(tbar.length, 24);
  assert.match(tbar, /1/);
  assert.match(tbar, /2/);
  assert.match(tbar, /3/);
});

test('Issue #3B: stationary red-light pause triggers navigation keepalive with fresh system GNSS speed and never freezes ESP32', async () => {
  const s = setupSdk({
    engineTrafficStatuses: [{ status: 1, length: 43789 }],
  });
  const dest = { id: 'B0KA1', name: '厚街', address: '', latitude: 23.0, longitude: 113.7 };
  s.relay.startTo(dest, false);
  s.initOk();
  await flush();
  s.mainListener().onCalculateRouteSuccess({ errorCode: 0, calcRouteType: 0 });

  // Vehicle slows down and stops at red light
  s.mainListener().onLocationChange({
    coord: { latitude: 22.91, longitude: 113.61 },
    bearing: 90, speed: 32.4567, accuracy: 8, locationType: 0, time: s.wallNow()
  });
  s.mainListener().onNaviInfoUpdate({
    mIcon: 2, mRouteRemainDis: 1200, mRouteRemainTime: 90, mSegRemainDis: 66,
    mCurSegIndex: 0, mCurLinkIndex: 0, mCurRoadName: '家具大道', mNextRoadName: '厚街大道'
  });
  assert.equal(s.models.at(-1).speed, 32.5);
  const countBefore = s.models.length;

  // 1s later: gap < 2s -> no duplicate keepalive yet
  s.advance(1000);
  s.relay.updateFallbackSpeed(0, s.now());
  assert.equal(s.relay.refreshNavigationKeepalive(0), false);
  assert.equal(s.models.length, countBefore);

  // 2.5s after last push (AMap silent while car stopped at 0 km/h): keepalive fires before 3s BLE replay limit!
  s.advance(1500);
  s.relay.updateFallbackSpeed(0, s.now());
  assert.equal(s.relay.refreshNavigationKeepalive(0), true);
  assert.equal(s.models.length, countBefore + 1);
  assert.equal(s.models.at(-1).navActive, true);
  assert.equal(s.models.at(-1).remainMeters, 1200);
  assert.equal(s.models.at(-1).trafficBar.length, 24);

  // 2.5s later (total 5s silent > 3s AMap speed lease): keepalive switches HUD speed cleanly to 0 km/h from system GNSS!
  s.advance(2500);
  s.relay.updateFallbackSpeed(0, s.now());
  assert.equal(s.relay.refreshNavigationKeepalive(0), true);
  assert.equal(s.models.at(-1).speed, 0, 'keepalive must update HUD speed to 0 km/h from system GNSS once AMap lease expires');

  // During yaw reroute, keepalive stays silent until new route arrives
  s.mainListener().onReCalculateRouteForYaw();
  s.advance(3000);
  assert.equal(s.relay.refreshNavigationKeepalive(0), false);
});

test('Issue #2: road-class & road-name & speed guards block false 40 km/h default on highways while preserving genuine small-road 40 default', async () => {
  const stepWithLinks = {
    getLinks: () => List.from([
      { getRoadClass: () => 0, getRoadType: () => 1, getRoadName: () => '广深沿江高速', getTrafficStatus: () => 1, getTrafficFineStatus: () => 0, getLength: () => 5000, getCoords: () => null },
      { getRoadClass: () => 0, getRoadType: () => 6, getRoadName: () => '厚街出口匝道', getTrafficStatus: () => 1, getTrafficFineStatus: () => 0, getLength: () => 400, getCoords: () => null },
      { getRoadClass: () => 9, getRoadType: () => 15, getRoadName: () => '工业北一巷', getTrafficStatus: () => 1, getTrafficFineStatus: () => 0, getLength: () => 300, getCoords: () => null },
    ]),
  };
  const s = setupSdk({ steps: [stepWithLinks] });
  const dest = { id: 'B0SPD1', name: '东莞', address: '', latitude: 23.0, longitude: 113.7 };
  s.relay.startTo(dest, false);
  s.initOk();
  await flush();
  s.mainListener().onCalculateRouteSuccess({ errorCode: 0, calcRouteType: 0 });

  // 1) On highway mainline (roadClass=0, roadType=1)
  s.mainListener().onNaviInfoUpdate({
    mIcon: 9, mRouteRemainDis: 20000, mRouteRemainTime: 900, mSegRemainDis: 5000,
    mCurSegIndex: 0, mCurLinkIndex: 0, mCurRoadName: '广深沿江高速', mNextRoadName: '虎门大桥'
  });
  let ctx = s.relay.getCurrentRoadContext();
  assert.deepEqual({ ...ctx }, { roadName: '广深沿江高速', roadClass: 0, roadType: 1 });
  assert.equal(s.isHighSpeedRoad(ctx.roadName, ctx.roadClass), true);
  assert.equal(s.isRampOrExitRoadType(ctx.roadType), false);
  assert.equal(s.shouldApplySmallRoadDefaultLimit(ctx.roadName, ctx.roadClass, 1050, -1), false);
  // Even stopped in highway traffic jam (0 km/h), highway must NEVER fall back to 40!
  assert.equal(s.shouldApplySmallRoadDefaultLimit(ctx.roadName, ctx.roadClass, 0, -1), false);

  // 2) Highway exit ramp (roadType=6): ramp flag true so mainline 120 isn't blindly held, and roadClass=0 blocks 40
  s.advance(1000);
  s.mainListener().onNaviInfoUpdate({
    mIcon: 5, mRouteRemainDis: 15000, mRouteRemainTime: 700, mSegRemainDis: 400,
    mCurSegIndex: 0, mCurLinkIndex: 1, mCurRoadName: '厚街出口匝道', mNextRoadName: '环莞快速路'
  });
  ctx = s.relay.getCurrentRoadContext();
  assert.equal(s.isRampOrExitRoadType(ctx.roadType), true);
  assert.equal(s.shouldApplySmallRoadDefaultLimit(ctx.roadName, ctx.roadClass, 400, 120), false);

  // 3) Genuine unmarked small road (roadClass=9, local lane, speed 32 km/h): MUST default to 40!
  s.advance(1000);
  s.mainListener().onNaviInfoUpdate({
    mIcon: 9, mRouteRemainDis: 500, mRouteRemainTime: 60, mSegRemainDis: 200,
    mCurSegIndex: 0, mCurLinkIndex: 2, mCurRoadName: '工业北一巷', mNextRoadName: '终点'
  });
  ctx = s.relay.getCurrentRoadContext();
  assert.deepEqual({ ...ctx }, { roadName: '工业北一巷', roadClass: 9, roadType: 15 });
  assert.equal(s.shouldApplySmallRoadDefaultLimit(ctx.roadName, ctx.roadClass, 320, -1), true);

  // 4) Cruise mode (no roadName/roadClass) at 85 km/h or leaving a 80 km/h road at 50 km/h: NEVER default to 40!
  assert.equal(s.shouldApplySmallRoadDefaultLimit('', -1, 850, -1), false);
  assert.equal(s.shouldApplySmallRoadDefaultLimit('', -1, 500, 80), false);
  // Cruise mode on unmarked slow street (35 km/h, no recent high limit): defaults to 40!
  assert.equal(s.shouldApplySmallRoadDefaultLimit('', -1, 350, -1), true);
  // Expressway / national road by name even when roadClass is unknown
  assert.equal(s.shouldApplySmallRoadDefaultLimit('环莞快速路', -1, 300, -1), false);
  assert.equal(s.shouldApplySmallRoadDefaultLimit('G107国道', -1, 400, -1), false);
});

test('Issue #1: stationary waiting at left-turn red light does not flip-flop direction after 5s, while moving stale guidance still falls back, and early turn lane >350m stays straight', async () => {
  const s = setupSdk();
  const dest = { id: 'B0TL33', name: '目的地', address: '', latitude: 23.0, longitude: 113.7 };
  s.relay.startTo(dest, false);
  s.initOk();
  await flush();
  s.mainListener().onCalculateRouteSuccess({ errorCode: 0, calcRouteType: 0 });

  s.mainListener().onNaviInfoUpdate({
    mIcon: 2, mRouteRemainDis: 800, mRouteRemainTime: 90, mSegRemainDis: 66,
    mCurSegIndex: 0, mCurLinkIndex: 0, mCurRoadName: '厚街大道', mNextRoadName: '左转路'
  });
  s.mainListener().showLaneInfo({
    laneCount: 3,
    backgroundLane: new Int32Array([1, 0, 0]),
    frontLane: new Int32Array([1, 255, 255]),
  });

  // Reproduce 17:32:51..17:33:51: car stopped at red light for 55s while AMap pauses onNaviInfoUpdate!
  s.advance(55000);
  const stationaryHint = s.relay.getPilotDirectionHint(0);
  assert.deepEqual({ ...stationaryHint }, {
    navigating: true, laneDirection: 1, maneuverDirection: 1, nextMeters: 66
  });

  const policy = new s.TrafficPilotLocalPolicy();
  const leftAndStraight = {
    ...recordTemplate,
    cross: {
      ...recordTemplate.cross,
      dist_m: 60,
      phases: [
        { dir: 1, cur: 1, next: 2, cur_end_ms: wall + 22000, next_end_ms: wall + 50000 },
        { dir: 2, cur: 2, next: 1, cur_end_ms: wall + 15000, next_end_ms: wall + 45000 },
      ]
    }
  };
  policy.acceptSharedFile(JSON.stringify(leftAndStraight), wall, s.now());
  const snap = new s.CruiseTelemetry();
  policy.applyTo(snap, s.now(), 0, stationaryHint);
  assert.equal(snap.lightDirection, 1, 'stopped at left-turn red light must stay locked to left arrow (1), not flip to straight (2)');
  assert.equal(snap.lightStatus, 2);

  // If moving at 35 km/h with >5s stale guidance, must still fall back cleanly to non-navigating!
  assert.equal(s.relay.getPilotDirectionHint(35).navigating, false);

  // Early turn-lane cue when crossDistM is unknown (-1) and turn is still 500m away (>350m) stays straight (2)
  assert.equal(s.resolveAutoPilotDirection({ navigating: true, laneDirection: 3, maneuverDirection: 3, nextMeters: 500 }, -1), 2);
  assert.equal(s.resolveAutoPilotDirection({ navigating: true, laneDirection: 3, maneuverDirection: 3, nextMeters: 120 }, -1), 3);
});
