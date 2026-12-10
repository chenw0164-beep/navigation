// Regression tests for HarmonyOS 1.3.19 route total distance (total_m) emission and reset semantics.
const { test } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const { stripTypeScriptTypes } = require('node:module');

const etsRoot = path.join(__dirname, '../harmony/entry/src/main/ets');
const flush = () => new Promise(resolve => setImmediate(resolve));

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

function routeProgressFixture(initialPath) {
  let mono = 10000;
  let currentPath = initialPath;
  const models = [];
  const plans = [];

  class Point {
    constructor(lat, lon) { this.latitude = lat; this.longitude = lon; }
    getLatitude() { return this.latitude; }
    getLongitude() { return this.longitude; }
  }

  const engine = {
    listeners: [],
    addAMapNaviListener(l) { this.listeners.push(l); },
    removeAMapNaviListener(l) { this.listeners = this.listeners.filter(x => x !== l); },
    setIsUseInnerVoice() {},
    stopNavi() {},
    stopAimlessMode() {},
    removeAimlessModeListener() {},
    getNaviPath() { return currentPath; },
    independentCalculateRoute(from, to, via, strategy, transport, obs) {
      plans.push({ obs });
      return true;
    },
    startNaviWithPath() { return true; },
  };

  const ctx = loadEts(['model/NaviState.ets', 'navi/SdkRelay.ets'], {
    setTimeout() { return 1; },
    clearTimeout() {},
    monotonicMs: () => mono,
    LaneAction: { LANE_ACTION_NULL: 255 },
    AMapCarInfo: class {},
    AMapPrivacyAgreeStatus: {},
    AMapPrivacyInfoStatus: {},
    AMapPrivacyShowStatus: {},
    AppInfo: { setApiKey() {} },
    initializeDestinationSearch() {},
    NaviSetting: { updatePrivacyShow() {}, updatePrivacyAgree() {} },
    AMapNaviFactory: { getAMapNaviInstance: () => engine, destroyAMapNaviInstance() {} },
    NaviType: { GPS: 0, EMULATOR: 1 },
    NaviLatLng: Point,
    NaviPoi: class { constructor(n, c, id) { this.name = n; this.coordinate = c; this.id = id; } },
    DPoint: Point,
    CoordType: { GPS: 6 },
    CoordinateConverter: class { from() { return this; } coord(p) { this.p = p; return this; } convert() { return this.p; } },
    TransportType: { Drive: 1 },
    PathPlanningStrategy: { DRIVING_MULTIPLE_ROUTES_DEFAULT: 10 },
    PathPlanningErrCode: {},
    geoLocationManager: {
      isLocationEnabled: () => true,
      LocatingPriority: { PRIORITY_ACCURACY: 1 },
      getCurrentLocation: () => Promise.resolve({ latitude: 22.9, longitude: 113.6, timeStamp: Date.now() }),
    },
  });

  const SdkRelay = vm.runInContext('SdkRelay', ctx);
  const NaviModel = vm.runInContext('NaviModel', ctx);
  const buildSnapshot = vm.runInContext('buildSnapshot', ctx);
  const enforceFrameBudget = vm.runInContext('enforceFrameBudget', ctx);
  const utf8ByteLength = vm.runInContext('utf8ByteLength', ctx);

  const relay = new SdkRelay({ getApplicationContext() { return this; } }, { push(m) { models.push(m); } });
  return {
    relay, engine, plans, models, NaviModel, buildSnapshot, enforceFrameBudget, utf8ByteLength,
    setNow: ms => { mono = ms; },
    setPath: p => { currentPath = p; },
    initOk: () => engine.listeners.find(l => l.onInitNaviSuccess).onInitNaviSuccess(),
  };
}

test('NaviModel clones totalMeters, emits total_m only when positive, and keeps FFE1 JSON <= 500 bytes', () => {
  const f = routeProgressFixture(null);
  const m = new f.NaviModel();
  m.navActive = true;
  m.amapConnected = true;
  m.road = '环莞快速路';
  m.nextRoad = '厚街大道';
  m.remainMeters = 6400;
  m.totalMeters = 12800.4;
  m.remainSeconds = 480;
  m.nextMeters = 280;
  m.act = 9;
  m.speed = 65;
  m.speedLimit = 60;
  m.laneArrows = [0, 1, 2, 3, 4, 5];
  m.laneOpt = [1, 0, 1, 0, 1, 0];
  m.laneRecDir = [1, 0, 1, 0, 4, 0];

  const cloned = m.clone();
  assert.equal(cloned.totalMeters, 12800.4);

  const wire = f.buildSnapshot(cloned);
  const parsed = JSON.parse(wire);
  assert.equal(parsed.total_m, 12800);
  assert.equal(parsed.dist_m, 6400);
  assert.ok(f.utf8ByteLength(wire) <= 500, 'full navigation snapshot with total_m must fit in 500B FFE1 budget');
  assert.equal(f.enforceFrameBudget(wire), wire);

  const idle = new f.NaviModel();
  const idleParsed = JSON.parse(f.buildSnapshot(idle));
  assert.equal(idleParsed.total_m, undefined);
});

test('SdkRelay reads AMapNaviPath.getAllLength(), resets on reroute/stop, and falls back to max remainMeters when unavailable', async () => {
  const path1 = {
    getAllLength: () => 12800,
    getCoordList: () => null,
    getSteps: () => null,
    getAllCameras: () => null,
    getLightList: () => null,
  };
  const f = routeProgressFixture(path1);
  assert.equal(f.relay.startTo({ id: 'poi-1', name: '厚街万达广场', latitude: 22.94, longitude: 113.67 }, false), true);
  f.initOk();
  await flush();
  assert.equal(f.plans.length, 1);

  f.plans[0].obs.onIndependentCalculateSuccess({ getMainPath: () => path1, destroy() {} });
  const mainListener = f.engine.listeners[0];

  // Frame 1: remaining 10200m of 12800m total
  mainListener.onNaviInfoUpdate({
    mIcon: 9, mRouteRemainDis: 10200, mRouteRemainTime: 620, mSegRemainDis: 320,
    mCurRoadName: '环莞快速路', mNextRoadName: '厚街大道',
  });
  assert.equal(f.models.at(-1).totalMeters, 12800);
  assert.equal(JSON.parse(f.buildSnapshot(f.models.at(-1))).total_m, 12800);

  // Frame 2: remaining decreases -> totalMeters stays 12800
  f.setNow(11000);
  mainListener.onNaviInfoUpdate({
    mIcon: 9, mRouteRemainDis: 7600, mRouteRemainTime: 460, mSegRemainDis: 180,
    mCurRoadName: '环莞快速路', mNextRoadName: '厚街大道',
  });
  assert.equal(f.models.at(-1).totalMeters, 12800);

  // 1.3.36: Reroute to a 4200m path preserves completed 5200m (12800 - 7600) + 4200m = 9400m trip total
  f.setPath({
    getAllLength: () => 4200,
    getCoordList: () => null,
    getSteps: () => null,
  });
  f.relay.handleRecalculatedPath();
  f.setNow(12000);
  mainListener.onNaviInfoUpdate({
    mIcon: 2, mRouteRemainDis: 4100, mRouteRemainTime: 240, mSegRemainDis: 150,
    mCurRoadName: '家具大道', mNextRoadName: '莞太路',
  });
  assert.equal(f.models.at(-1).totalMeters, 9400);

  // Reroute to a path without getAllLength() -> preserves completed 5300m (5200 + 100) + max observed remainDis 3500m = 8800m
  f.setPath({
    getCoordList: () => null,
    getSteps: () => null,
  });
  f.relay.handleRecalculatedPath();
  f.setNow(13000);
  mainListener.onNaviInfoUpdate({
    mIcon: 2, mRouteRemainDis: 3500, mRouteRemainTime: 200, mSegRemainDis: 120,
    mCurRoadName: '莞太路', mNextRoadName: '体育路',
  });
  assert.equal(f.models.at(-1).totalMeters, 8800);

  f.setNow(14000);
  mainListener.onNaviInfoUpdate({
    mIcon: 2, mRouteRemainDis: 2900, mRouteRemainTime: 170, mSegRemainDis: 90,
    mCurRoadName: '莞太路', mNextRoadName: '体育路',
  });
  assert.equal(f.models.at(-1).totalMeters, 8800);

  // Stop clears totalMeters
  f.relay.stop('user_end');
  assert.equal(f.models.at(-1).totalMeters, -1);
  assert.equal(JSON.parse(f.buildSnapshot(f.models.at(-1))).total_m, undefined);
});
