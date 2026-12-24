// Regression tests for HarmonyOS 1.3.17 merged cruise-in-navigation UI and AMap cruise data integration.
const { test } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const { stripTypeScriptTypes } = require('node:module');

const etsRoot = path.join(__dirname, '../harmony/entry/src/main/ets');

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

function cruiseSdkFixture() {
  let mono = 10000;
  const detectedModes = [];
  const aimlessModes = [];
  const aimlessListeners = [];
  const positions = [];
  const speedLimits = [];
  const alerts = [];
  let updateTicks = 0;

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
    stopAimlessMode() { aimlessModes.push('stop'); },
    setCruiseDetectedMode(flag) { detectedModes.push(flag); },
    addAimlessModeListener(l) { aimlessListeners.push(l); },
    removeAimlessModeListener(l) {
      const idx = aimlessListeners.indexOf(l);
      if (idx >= 0) aimlessListeners.splice(idx, 1);
    },
    startAimlessMode(mode) { aimlessModes.push(mode); },
    getNaviPath() { return null; },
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
    geoLocationManager: { isLocationEnabled: () => true },
  });

  const SdkRelay = vm.runInContext('SdkRelay', ctx);
  const relay = new SdkRelay({ getApplicationContext() { return this; } }, { push() {} });
  relay.setMapPositionListener((p, bearing) => positions.push(p ? [p.latitude, p.longitude, bearing] : null));
  relay.setMapSpeedLimitListener(limit => speedLimits.push(limit));
  relay.setCruiseAlertListener((alert, congestion) => alerts.push({ alert, congestion }));
  relay.setCruiseUpdateListener(() => { updateTicks++; });

  return {
    relay, engine, detectedModes, aimlessModes, aimlessListeners, positions, speedLimits, alerts,
    getUpdateTicks: () => updateTicks,
    setNow: ms => { mono = ms; },
  };
}

test('SdkRelay cruise mode enables AMap camera+facility detection, updates GCJ-02 map position/bearing, and enforces 3s GPS speed lease', () => {
  const f = cruiseSdkFixture();
  assert.equal(f.relay.startCruise(), true);
  assert.deepEqual(f.detectedModes, [3]);
  assert.deepEqual(f.aimlessModes, ['stop', 3]);
  assert.equal(f.aimlessListeners.length, 1);

  const mainListener = f.engine.listeners[0];
  // Valid AMap GPS fix with missing bearing falls back to roadBearing
  mainListener.onLocationChange({
    coord: { latitude: 22.9312, longitude: 113.6789 },
    bearing: -1,
    roadBearing: 142,
    speed: 54.6,
    accuracy: 9,
    locationType: 0,
    time: Date.now() - 200,
  });
  assert.deepEqual(f.positions.at(-1), [22.9312, 113.6789, 142]);
  assert.equal(f.relay.getAmapCruiseSpeedTenths(10000), 546);
  assert.equal(f.relay.getAmapCruiseSpeedUntil(10000), 12800);
  assert.equal(f.getUpdateTicks(), 1);

  // Network fix updates map position but must not overwrite or extend real GPS cruise speed
  f.setNow(12000);
  mainListener.onLocationChange({
    coord: { latitude: 22.9315, longitude: 113.6795 },
    bearing: 148,
    roadBearing: 148,
    speed: 88,
    accuracy: 25,
    locationType: 1,
    time: Date.now(),
  });
  assert.deepEqual(f.positions.at(-1), [22.9315, 113.6795, 148]);
  assert.equal(f.relay.getAmapCruiseSpeedTenths(12000), 546);
  assert.equal(f.getUpdateTicks(), 1);

  // Original 3s lease expires cleanly at 12800ms
  f.setNow(12800);
  assert.equal(f.relay.getAmapCruiseSpeedTenths(12800), -1);
  assert.equal(f.relay.getAmapCruiseSpeedUntil(12800), 0);

  // Stale or coarse GPS fix is ignored
  mainListener.onLocationChange({
    coord: { latitude: 22.94, longitude: 113.68 },
    bearing: 90,
    speed: 62,
    accuracy: 80,
    locationType: 0,
    time: Date.now(),
  });
  assert.equal(f.relay.getAmapCruiseSpeedTenths(12800), -1);
});

test('SdkRelay cruise mode accepts 5s road speed limit and formats AMap camera/facility/congestion alerts without polluting cr_lim', () => {
  const f = cruiseSdkFixture();
  f.relay.startCruise();
  const mainListener = f.engine.listeners[0];
  const cruiseListener = f.aimlessListeners[0];

  // Real road section limit in cruise mode gets 5s lease
  mainListener.onUpdateNaviSpeedLimitSection(60);
  assert.equal(f.speedLimits.at(-1), 60);
  assert.equal(f.relay.getCruiseLimit(14999), 60);
  assert.equal(f.relay.getCruiseLimitTtl(14500), 500);
  assert.equal(f.relay.getCruiseLimit(15000), -1);

  // Ahead electronic camera alert shows nearest camera + speed hint, but NEVER writes/renews cr_lim
  f.setNow(16000);
  cruiseListener.onUpdateAimlessModeElecCameraInfo([
    { type: 4, distance: 650, limitSpeed: 80, lat: 22.93, lon: 113.68 },
    { type: 92, distance: 260, limitSpeed: 50, lat: 22.92, lon: 113.67 },
  ]);
  assert.equal(f.relay.getCruiseLimit(16000), -1, 'camera limitSpeed must never pollute current road cr_lim');
  assert.equal(f.relay.getCruiseAlert(16000), '前方 260 米 · 闯红灯拍照（限速 50）');
  assert.equal(f.relay.getCruiseAlert(23999), '前方 260 米 · 闯红灯拍照（限速 50）');
  assert.equal(f.relay.getCruiseAlert(24000), '');

  // Special road facility alert
  f.setNow(25000);
  cruiseListener.onUpdateTrafficFacility([
    { type: 22, distance: 180, limitSpeed: 0, lat: 22.92, lon: 113.67 },
  ]);
  assert.equal(f.relay.getCruiseAlert(25000), '前方 180 米 · 急弯路段');

  // Ahead congestion alert with 15s TTL
  cruiseListener.updateAimlessModeCongestionInfo({
    roadName: '环莞快速路',
    status: 3,
    length: 1200,
    etaTime: 310,
  });
  assert.equal(f.relay.getCruiseCongestion(25000), '环莞快速路拥堵 · 1.2 公里 · 约 6 分钟');
  assert.equal(f.relay.getCruiseCongestion(39999), '环莞快速路拥堵 · 1.2 公里 · 约 6 分钟');
  assert.equal(f.relay.getCruiseCongestion(40000), '');

  // Road limit zero clears limit; stop clears alerts, position, and speed
  f.setNow(26000);
  mainListener.onUpdateNaviSpeedLimitSection(70);
  assert.equal(f.relay.getCruiseLimit(26000), 70);
  mainListener.onUpdateNaviSpeedLimitSection(0);
  assert.equal(f.relay.getCruiseLimit(26000), -1);

  f.relay.stop();
  assert.equal(f.relay.getCruiseAlert(26000), '');
  assert.equal(f.relay.getCruiseCongestion(26000), '');
  assert.equal(f.relay.getAmapCruiseSpeedTenths(26000), -1);
  assert.equal(f.positions.at(-1), null);
});

test('Index.ets merges cruise into navigation page (5 tabs) and prefers AMap cruise speed over GNSS fallback', () => {
  const indexSrc = fs.readFileSync(path.join(etsRoot, 'pages/Index.ets'), 'utf8');

  // 1. Bottom tabs reduced to 5 without standalone cruise tab/panel
  const menuBlock = indexSrc.slice(indexSrc.indexOf('const MENUS:'), indexSrc.indexOf('];', indexSrc.indexOf('const MENUS:')) + 2);
  const titles = [...menuBlock.matchAll(/title:\s*'([^']+)'/g)].map(m => m[1]);
  assert.deepEqual(titles, ['导航', '红绿灯', '设备', '状态', '测试']);
  assert.equal(indexSrc.includes('cruisePanel()'), false, 'standalone cruisePanel must be removed');

  // 2. Navigation light card points to index 1 (红绿灯) and map follows cruiseActive
  assert.match(indexSrc, /\.onClick\(\(\)\s*=>\s*\{\s*this\.activeMenu\s*=\s*1;\s*\}\)/);
  assert.match(indexSrc, /navigationActive:\s*this\.routeMode\s*===\s*'navigation'\s*\|\|\s*this\.routeMode\s*===\s*'simulation'\s*\|\|\s*this\.cruiseActive/);

  // 3. Execute production publishLiveCruise & endLiveTracking: AMap speed first, GNSS fallback when AMap expires
  const startIdx = indexSrc.indexOf('  private publishLiveCruise()');
  const endIdx = indexSrc.indexOf('  private async onEsp32Button()');
  assert.ok(startIdx > 0 && endIdx > startIdx);
  const classJs = stripTypeScriptTypes('class MergedCruisePage {\n' + indexSrc.slice(startIdx, endIdx) + '\n}');

  let now = 20000;
  let amapSpeed = 524;
  let amapUntil = 22900;
  let amapLimit = 60;
  let amapLimitTtl = 4500;
  let amapAlert = '前方 280 米 · 测速拍照（限速 60）';
  let amapJam = '环莞快速路拥堵 · 1.2 公里 · 约 6 分钟';
  const pushed = [];

  const naviStateCtx = loadEts(['model/NaviState.ets'], { monotonicMs: () => now });
  const naviHelpers = vm.runInContext(
    '({ CruiseTelemetry, isHighSpeedRoad, isRampOrExitRoadType, shouldApplySmallRoadDefaultLimit })',
    naviStateCtx
  );
  const page = vm.runInNewContext(classJs + '\nnew MergedCruisePage()', {
    monotonicMs: () => now,
    CruiseTelemetry: naviHelpers.CruiseTelemetry,
    isHighSpeedRoad: naviHelpers.isHighSpeedRoad,
    isRampOrExitRoadType: naviHelpers.isRampOrExitRoadType,
    shouldApplySmallRoadDefaultLimit: naviHelpers.shouldApplySmallRoadDefaultLimit,
    clearInterval() {},
  });

  Object.assign(page, {
    liveTimer: 1,
    lastCruisePublishMs: -1,
    gpsTenths: 491,
    gpsObservedMs: 19800,
    gpsSubscribed: true,
    lastRealLimitKph: -1,
    lastRealLimitRoad: '',
    lastRealLimitMs: -1,
    cruiseActive: true,
    cruiseSpeed: '--',
    cruiseSpeedSource: '',
    cruiseLimit: '--',
    cruiseAlert: '',
    cruiseCongestion: '',
    pilotEnabled: false,
    canRelayPilotFile: () => false,
    applyPilotSource() {},
    location: { stop() {} },
    ble: { pushCruise: s => pushed.push(s), clearCruise() {} },
    sdk: {
      getAmapCruiseSpeedTenths: t => (t < amapUntil ? amapSpeed : -1),
      getAmapCruiseSpeedUntil: t => (t < amapUntil ? amapUntil : 0),
      getCruiseLimit: () => amapLimit,
      getCruiseLimitTtl: () => amapLimitTtl,
      getCruiseCameraDist: () => -1,
      getCruiseCameraUntil: () => 0,
      getCruiseAlert: () => amapAlert,
      getCruiseCongestion: () => amapJam,
      getCurrentRoadContext: () => ({ roadName: '', roadClass: -1, roadType: -1 }),
      updateFallbackSpeed() {},
    },
  });

  // AMap speed takes precedence over system GNSS
  page.publishLiveCruise();
  assert.equal(pushed.at(-1).speedTenths, 524);
  assert.equal(pushed.at(-1).speedUntilMs, 22900);
  assert.equal(pushed.at(-1).limitKph, 60);
  assert.equal(page.cruiseSpeed, '52.4 km/h');
  assert.equal(page.cruiseSpeedSource, '高德地图');
  assert.equal(page.cruiseLimit, '60 km/h');
  assert.equal(page.cruiseAlert, amapAlert);
  assert.equal(page.cruiseCongestion, amapJam);

  // When AMap speed expires and the road has no speed-limit data (unmarked small road),
  // seamlessly fall back to fresh system GNSS and default small-road speed limit 40 km/h.
  now = 23000;
  page.gpsObservedMs = 22500;
  page.gpsTenths = 491;
  amapLimit = -1;
  amapLimitTtl = 0;
  amapAlert = '';
  amapJam = '';
  page.publishLiveCruise();
  assert.equal(pushed.at(-1).speedTenths, 491);
  assert.equal(pushed.at(-1).speedUntilMs, 25500);
  assert.equal(pushed.at(-1).limitKph, 40);
  assert.equal(pushed.at(-1).limitUntilMs, 28000);
  assert.equal(page.cruiseSpeed, '49.1 km/h');
  assert.equal(page.cruiseSpeedSource, '系统 GNSS');
  assert.equal(page.cruiseLimit, '40 km/h');
  assert.equal(page.cruiseLimitDefault, true);
  assert.equal(page.cruiseAlert, '');
  assert.equal(page.cruiseCongestion, '');

  // As soon as a new real road speed limit arrives (e.g. 80 km/h), immediately switch away from 40.
  now = 24000;
  amapLimit = 80;
  amapLimitTtl = 4800;
  page.publishLiveCruise();
  assert.equal(pushed.at(-1).limitKph, 80);
  assert.equal(page.cruiseLimit, '80 km/h');
  assert.equal(page.cruiseLimitDefault, false);

  // Active navigation on an unmarked small road (mapSpeedLimit <= 0) defaults to 40;
  // active navigation with real mapSpeedLimit=70 does NOT emit default 40.
  page.cruiseActive = false;
  page.routeMode = 'navigation';
  page.mapSpeedLimit = -1;
  amapLimit = -1;
  amapLimitTtl = 0;
  now = 25000;
  page.publishLiveCruise();
  assert.equal(pushed.at(-1).limitKph, 40);
  assert.equal(page.cruiseLimitDefault, true);
  page.mapSpeedLimit = 70;
  now = 26000;
  page.publishLiveCruise();
  assert.equal(pushed.at(-1).limitKph, -1);
  assert.equal(page.cruiseLimitDefault, false);

  // Idle indoor standby (no cruise, no navigation, no live traffic light) stays '--'.
  page.routeMode = 'idle';
  page.mapSpeedLimit = -1;
  now = 27000;
  page.publishLiveCruise();
  assert.equal(pushed.at(-1).limitKph, -1);
  assert.equal(page.cruiseLimit, '--');
  assert.equal(page.cruiseLimitDefault, false);

  // Stopping cruise clears all cruise telemetry and UI state
  page.cruiseActive = true;
  page.endLiveTracking();
  assert.equal(page.cruiseActive, false);
  assert.equal(page.cruiseSpeed, '--');
  assert.equal(page.cruiseSpeedSource, '');
  assert.equal(page.cruiseLimit, '--');
  assert.equal(page.cruiseLimitDefault, false);
  assert.equal(page.cruiseAlert, '');
  assert.equal(page.cruiseCongestion, '');
});

test('navigation & cruise show camera badge only for speed-limit cameras ahead and clear immediately after passing', async () => {
  let mono = 20000;
  const models = [];
  const engine = {
    listeners: [],
    aimlessListeners: [],
    cameraEnabled: false,
    addAMapNaviListener(l) { this.listeners.push(l); },
    removeAMapNaviListener(l) { this.listeners = this.listeners.filter(x => x !== l); },
    setIsUseInnerVoice() {},
    setCameraInfoUpdateEnabled(v) { this.cameraEnabled = v; },
    stopNavi() {},
    stopAimlessMode() {},
    setCruiseDetectedMode() {},
    addAimlessModeListener(l) { this.aimlessListeners.push(l); },
    removeAimlessModeListener(l) { this.aimlessListeners = this.aimlessListeners.filter(x => x !== l); },
    startAimlessMode() {},
    independentCalculateRoute(_f, _t, _v, _s, _tr, obs) { this.planObs = obs; return true; },
    startNaviWithPath() { return true; },
    getNaviPath() { return null; },
  };
  class Point {
    constructor(lat, lon) { this.latitude = lat; this.longitude = lon; }
    getLatitude() { return this.latitude; }
    getLongitude() { return this.longitude; }
  }
  const ctx = loadEts(['model/NaviState.ets', 'navi/SdkRelay.ets'], {
    setTimeout() { return 1; }, clearTimeout() {},
    monotonicMs: () => mono,
    LaneAction: { LANE_ACTION_NULL: 255 },
    CameraType: { SPEED: 0, SURVEILLANCE: 1, TRAFFICLIGHT: 2, BREAKRULE: 3, INTERVALVELOCITYSTART: 8, INTERVALVELOCITYEND: 9, FLOWSPEED: 10 },
    CarEnterCameraStatus: { UNKNOWN: 0, UNENTER: 1, ENTER: 2, LEAVE: 3 },
    AMapCarInfo: class { setCarType() {} setRestriction() {} },
    AMapPrivacyAgreeStatus: {}, AMapPrivacyInfoStatus: {}, AMapPrivacyShowStatus: {},
    AppInfo: { setApiKey() {} }, initializeDestinationSearch() {},
    NaviSetting: { updatePrivacyShow() {}, updatePrivacyAgree() {} },
    AMapNaviFactory: { getAMapNaviInstance: () => engine, destroyAMapNaviInstance() {} },
    NaviType: { GPS: 0, EMULATOR: 1 }, NaviLatLng: Point,
    NaviPoi: class { constructor(n, c, id) { this.name = n; this.coordinate = c; this.id = id; } },
    DPoint: Point, CoordType: { GPS: 6 },
    CoordinateConverter: class { from() { return this; } coord(p) { this.p = p; return this; } convert() { return this.p; } },
    TransportType: { Drive: 1 },
    PathPlanningStrategy: { DRIVING_MULTIPLE_ROUTES_DEFAULT: 10 },
    PathPlanningErrCode: {},
    geoLocationManager: { isLocationEnabled: () => true, LocatingPriority: { PRIORITY_ACCURACY: 1 },
      getCurrentLocation: () => Promise.resolve({ latitude: 22.9, longitude: 113.6, timeStamp: Date.now() }) },
  });
  const SdkRelay = vm.runInContext('SdkRelay', ctx);
  const CruiseTelemetry = vm.runInContext('CruiseTelemetry', ctx);
  const buildCruiseSnapshot = vm.runInContext('buildCruiseSnapshot', ctx);
  const relay = new SdkRelay({ getApplicationContext() { return this; } }, { push(m) { models.push(m); } });

  // 1) Navigation mode: only speed-limit cameras (<=500m) show; non-speed cameras ignored; passing clears immediately
  relay.startTo({ id: 'C1', name: '目的地', address: '', latitude: 22.95, longitude: 113.68 }, false);
  engine.listeners[0].onInitNaviSuccess();
  await new Promise(r => setImmediate(r));
  engine.planObs.onIndependentCalculateSuccess({ getMainPath() { return null; }, destroy() {} });
  assert.equal(engine.cameraEnabled, true);
  const routeObs = engine.listeners.find(l => l.updateCameraInfo && !l.onInitNaviSuccess);
  routeObs.onUpdateNaviSpeedLimitSection(60);

  // Non-speed surveillance camera within 200m -> must NOT display camera icon; road limit stays 60
  routeObs.updateCameraInfo([{ cameraType: 1, cameraSpeed: 0, cameraDistance: 200, latitude: 22.91, longitude: 113.61 }]);
  mono += 500;
  relay.handleNaviInfo({ mIcon: 9, mRouteRemainDis: 2000, mRouteRemainTime: 120, mSegRemainDis: 400 });
  assert.equal(models.at(-1).camCount, 0);
  assert.equal(models.at(-1).speedLimit, 60);

  // Speed camera >500m -> not yet shown
  routeObs.updateCameraInfo([{ cameraType: 0, cameraSpeed: 60, cameraDistance: 650, latitude: 22.91, longitude: 113.61 }]);
  mono += 500;
  relay.handleNaviInfo({ mIcon: 9, mRouteRemainDis: 1900, mRouteRemainTime: 115, mSegRemainDis: 350 });
  assert.equal(models.at(-1).camCount, 0);

  // Speed camera enters <=500m -> shown immediately
  routeObs.updateCameraInfo([{ cameraType: 0, cameraSpeed: 60, cameraDistance: 320, latitude: 22.91, longitude: 113.61 }]);
  mono += 500;
  relay.handleNaviInfo({ mIcon: 9, mRouteRemainDis: 1600, mRouteRemainTime: 100, mSegRemainDis: 300 });
  assert.equal(models.at(-1).camCount, 1);
  assert.equal(models.at(-1).camDist, 320);

  // Passing the camera (SDK sends null / empty) -> clears immediately back to road limit 60
  routeObs.updateCameraInfo([]);
  mono += 500;
  relay.handleNaviInfo({ mIcon: 9, mRouteRemainDis: 1250, mRouteRemainTime: 85, mSegRemainDis: 250 });
  assert.equal(models.at(-1).camCount, 0);
  assert.equal(models.at(-1).camDist, -1);
  assert.equal(models.at(-1).speedLimit, 60);

  // 2) Cruise mode: speed camera populates cr_cam / cr_cam_ttl; passing sends cr_cam=0; live GPS keeps road limit alive
  relay.startCruise();
  const mainL = engine.listeners[0];
  const aimlessL = engine.aimlessListeners[0];
  mainL.onUpdateNaviSpeedLimitSection(80);
  mono += 4000;
  // Live AMap GPS keeps the current road section limit (80) alive beyond 5s while on the same section
  mainL.onLocationChange({ coord: { latitude: 22.92, longitude: 113.65 }, bearing: 90, roadBearing: 90,
    speed: 72, accuracy: 8, locationType: 0, time: Date.now() });
  mono += 3000;
  assert.equal(relay.getCruiseLimit(mono), 80);

  // Non-speed facility (sharp curve, limitSpeed=0) does NOT set cruise camera
  aimlessL.onUpdateTrafficFacility([{ type: 22, distance: 180, limitSpeed: 0, lat: 22.921, lon: 113.65 }]);
  assert.equal(relay.getCruiseCameraDist(mono), -1);

  // Speed camera within 500m activates cr_cam & serializes into cruise_only JSON
  aimlessL.onUpdateAimlessModeElecCameraInfo([{ type: 4, distance: 260, limitSpeed: 80, lat: 22.922, lon: 113.65 }]);
  assert.equal(relay.getCruiseCameraDist(mono), 260);
  const snap = new CruiseTelemetry();
  snap.limitKph = relay.getCruiseLimit(mono);
  snap.limitUntilMs = mono + relay.getCruiseLimitTtl(mono);
  snap.cameraDist = relay.getCruiseCameraDist(mono);
  snap.cameraUntilMs = relay.getCruiseCameraUntil(mono);
  const wireActive = JSON.parse(buildCruiseSnapshot(snap, mono));
  assert.equal(wireActive.cr_cam, 260);
  assert.ok(wireActive.cr_cam_ttl > 0 && wireActive.cr_cam_ttl <= 4000);
  assert.equal(wireActive.cr_lim, 80);

  // Passing cruise camera -> SDK emits [] -> clears immediately and emits cr_cam=0
  aimlessL.onUpdateAimlessModeElecCameraInfo([]);
  assert.equal(relay.getCruiseCameraDist(mono), -1);
  snap.cameraDist = relay.getCruiseCameraDist(mono);
  snap.cameraUntilMs = relay.getCruiseCameraUntil(mono);
  const wirePassed = JSON.parse(buildCruiseSnapshot(snap, mono));
  assert.equal(wirePassed.cr_cam, 0);
  assert.equal(wirePassed.cr_cam_ttl, undefined);

  // 3) Static verification on both 1.75" & 1.85" HUD firmware sources:
  //    no 10s sticky camera latch, cruise camera parsed & rendered, progressive overspeed glow wired,
  //    enlarged nav traffic light (46px orb + 40px font), left-edge mid-band trip info, fused nav limit,
  //    non-blocking runtime serial, and FFE2 content-hash dedup.
  for (const fwDir of ['amapnavi175', 'amapnavi185']) {
    const uiSrc = fs.readFileSync(path.join(__dirname, '..', fwDir, 'ui_round.cpp'), 'utf8');
    const inoSrc = fs.readFileSync(path.join(__dirname, '..', fwDir, fwDir + '.ino'), 'utf8');
    const bmpSrc = fs.readFileSync(path.join(__dirname, '..', fwDir, 'navi_bitmap.cpp'), 'utf8');
    const polSrc = fs.readFileSync(path.join(__dirname, '..', fwDir, 'cruise_policy.h'), 'utf8');
    assert.equal(uiSrc.includes('s_camSeenMs'), false, fwDir + ' must not keep 10s camera sticky latch');
    assert.match(uiSrc, /cruiseOverspeedRampStep\(/);
    assert.match(uiSrc, /s_edgeRamp >= 115u/);
    assert.match(uiSrc, /OverspeedLevel >= 165u/);
    assert.match(polSrc, /speedTenths < limitKph \* 11/);
    if (fwDir === 'amapnavi175') {
      assert.match(polSrc, /\(limitKph \* 12 \+ 5\) \/ 10/);
      assert.match(polSrc, /96u \+ \(clamped \* 159u/);
    } else {
      assert.match(polSrc, /\(limitKph \* 3 \+ 1\) \/ 2/);
      assert.match(polSrc, /clamped \* clamped \* 245u/);
    }
    assert.match(uiSrc, /nav\.cruiseCamera/);
    assert.match(uiSrc, /effectiveNavSpeedLimit\(/);
    assert.match(uiSrc, /LIGHT_BAR_CY\s*=\s*255/);
    assert.match(uiSrc, /CRUISE_LIGHT_CY\s*=\s*250/);
    assert.match(uiSrc, /CRUISE_LIGHT_BOX_W\s*=\s*152/);
    assert.match(uiSrc, /CRUISE_LIGHT_BAR_H\s*=\s*56/);
    assert.match(uiSrc, /LIGHT_BOX_W\s*=\s*116/);
    assert.match(uiSrc, /LIGHT_TXT_PX\s*=\s*56/);
    assert.match(uiSrc, /drawPhysicalTrafficLightBar\(/);
    assert.match(uiSrc, /drawTrafficLightModule\(kNavTlStyle,/);
    assert.match(uiSrc, /drawTrafficLightModule\(kCruiseTlStyle,/);
    assert.equal(uiSrc.includes('drawLanes('), false, fwDir + ' nav page removes lane strip in 1.5.9');
    assert.match(uiSrc, /TRIP_X\s*=\s*18/);
    assert.match(uiSrc, /TRIP_Y1\s*=\s*156/);
    assert.match(inoSrc, /"cr_cam"/);
    assert.match(inoSrc, /cruiseOverspeedTargetIntensity\(/);
    assert.match(inoSrc, /effectiveNavSpeedLimit\(/);
    assert.match(inoSrc, /Serial\.setTxTimeoutMs\(0\)/);
    assert.match(bmpSrc, /fnv1aBytes\(/);
  }
});

test('1.3.25 navigation road limit lease renews during real nav, route traffic dedups unchanged redraws, and Index.ets fuses nav limit + enlarged light card', async () => {
  let mono = 30000;
  let routeEmits = 0;
  let segEmits = 0;
  const routePath = {
    getAllLength: () => 4200,
    getCoordList: () => [
      { latitude: 22.90, longitude: 113.60 },
      { latitude: 22.91, longitude: 113.62 },
      { latitude: 22.92, longitude: 113.64 },
    ],
    getTrafficStatuses: () => [
      { getStatus: () => 1, getLength: () => 2200 },
      { getStatus: () => 2, getLength: () => 2000 },
    ],
    getSteps: () => null,
    getAllCameras: () => null,
    getLightList: () => null,
  };
  const engine = {
    listeners: [],
    addAMapNaviListener(l) { this.listeners.push(l); },
    removeAMapNaviListener(l) { this.listeners = this.listeners.filter(x => x !== l); },
    setIsUseInnerVoice() {},
    setCameraInfoUpdateEnabled() {},
    stopNavi() {},
    stopAimlessMode() {},
    removeAimlessModeListener() {},
    independentCalculateRoute(_f, _t, _v, _s, _tr, obs) { this.planObs = obs; return true; },
    startNaviWithPath() { return true; },
    getNaviPath: () => routePath,
  };
  class Point {
    constructor(lat, lon) { this.latitude = lat; this.longitude = lon; }
    getLatitude() { return this.latitude; }
    getLongitude() { return this.longitude; }
  }
  const ctx = loadEts(['model/NaviState.ets', 'navi/SdkRelay.ets'], {
    setTimeout() { return 1; }, clearTimeout() {},
    monotonicMs: () => mono,
    LaneAction: { LANE_ACTION_NULL: 255 },
    CameraType: { SPEED: 0, SURVEILLANCE: 1, TRAFFICLIGHT: 2, BREAKRULE: 3, INTERVALVELOCITYSTART: 8, INTERVALVELOCITYEND: 9, FLOWSPEED: 10 },
    CarEnterCameraStatus: { UNKNOWN: 0, UNENTER: 1, ENTER: 2, LEAVE: 3 },
    AMapCarInfo: class { setCarType() {} setRestriction() {} },
    AMapPrivacyAgreeStatus: {}, AMapPrivacyInfoStatus: {}, AMapPrivacyShowStatus: {},
    AppInfo: { setApiKey() {} }, initializeDestinationSearch() {},
    NaviSetting: { updatePrivacyShow() {}, updatePrivacyAgree() {} },
    AMapNaviFactory: { getAMapNaviInstance: () => engine, destroyAMapNaviInstance() {} },
    NaviType: { GPS: 0, EMULATOR: 1 }, NaviLatLng: Point,
    NaviPoi: class { constructor(n, c, id) { this.name = n; this.coordinate = c; this.id = id; } },
    DPoint: Point, CoordType: { GPS: 6 },
    CoordinateConverter: class { from() { return this; } coord(p) { this.p = p; return this; } convert() { return this.p; } },
    TransportType: { Drive: 1 },
    PathPlanningStrategy: { DRIVING_MULTIPLE_ROUTES_DEFAULT: 10 },
    PathPlanningErrCode: {},
    geoLocationManager: { isLocationEnabled: () => true, LocatingPriority: { PRIORITY_ACCURACY: 1 },
      getCurrentLocation: () => Promise.resolve({ latitude: 22.9, longitude: 113.6, timeStamp: Date.now() }) },
  });
  const SdkRelay = vm.runInContext('SdkRelay', ctx);
  const relay = new SdkRelay({ getApplicationContext() { return this; } }, { push() {} });
  relay.setRouteMapListener(() => { routeEmits++; });
  relay.setRouteSegmentsListener(() => { segEmits++; });
  routeEmits = 0; segEmits = 0;

  relay.startTo({ id: 'N1', name: '目的地', address: '', latitude: 22.92, longitude: 113.64 }, false);
  engine.listeners[0].onInitNaviSuccess();
  await new Promise(r => setImmediate(r));
  engine.planObs.onIndependentCalculateSuccess({ getMainPath: () => routePath, destroy() {} });
  const initRouteEmits = routeEmits;
  const initSegEmits = segEmits;
  assert.ok(initRouteEmits >= 1 && initSegEmits >= 1);

  // Unchanged traffic status update must NOT trigger redundant map route/segment rebuilds
  const routeObs = engine.listeners.find(l => l.onTrafficStatusUpdate && !l.onInitNaviSuccess);
  routeObs.onTrafficStatusUpdate();
  assert.equal(routeEmits, initRouteEmits, 'unchanged route geometry skipped on traffic tick');
  assert.equal(segEmits, initSegEmits, 'unchanged traffic segments skipped on traffic tick');

  // Real navigation GPS renews active road speed limit lease beyond 5s
  routeObs.onUpdateNaviSpeedLimitSection(70);
  mono += 4000;
  engine.listeners[0].onLocationChange({
    coord: { latitude: 22.905, longitude: 113.61 }, bearing: 45, roadBearing: 45,
    speed: 62, accuracy: 8, locationType: 0, time: Date.now(),
  });
  mono += 3500;
  assert.equal(relay.getCruiseLimit(mono), 70, 'active nav GPS renews road speed-limit lease');

  // Index.ets dual-source nav speed limit & enlarged light card
  const indexSrc = fs.readFileSync(path.join(etsRoot, 'pages/Index.ets'), 'utf8');
  assert.match(indexSrc, /navEffectiveSpeedLimitText\(\)/);
  assert.match(indexSrc, /路段限速\(领航\)/);
  assert.match(indexSrc, /Circle\(\{\s*width:\s*28,\s*height:\s*28\s*\}\)/);
  assert.match(indexSrc, /navigationLightSeconds\s*\+\s*' 秒'\)\.fontSize\(34\)/);
});
