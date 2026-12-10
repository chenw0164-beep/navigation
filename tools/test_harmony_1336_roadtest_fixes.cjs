// Regression tests for Navigation 1.3.36 (2026-12-09 real road-test fixes):
// 1. Small-road traffic lights:
//    a) CrossTli.inAngle == 0 (unpopulated default from liblight.so) must NOT reject East/South/West roads!
//    b) off_route_skip must NOT suppress small-road lights when running without coords (shared_v=1 / sync=none)
//    c) Color-only small-road lights (curState > 0 && curEndTime == 0, matching RedGreenPilot d.smali) are kept live
//       with lightSeconds = 0 and survive SAME_SOURCE_EXPIRED while waiting at a red light!
//    d) describeMatchDetail logs raw_p diagnostic (dir:cur:endFlag)
// 2. Faster yaw rerouting + stale-origin recalc recovery (reproduces 2026-12-09 07:04 & 07:22:14 341m gap):
//    a) Tightened off-route trigger (55m, 2.5s, 28m moved) triggers Stage 1 in ~3s instead of 15-20s
//    b) If reCalculateRoute returns a stale-origin path >=80m away from live GNSS (07:22:14 341m bug),
//       SdkRelay IMMEDIATELY escalates to Stage 2 triggerHardReplan using live un-snapped GCJ-02 origin!
// 3. Post-yaw progress bar accuracy:
//    a) Driving 7,554m of a 9,170m trip then yaw-rerouting onto a 1,616m path preserves tripCompletedMeters
//       so totalMeters stays 9,170m (remainRatio = 17.6% -> progress stays at 82.4%, NEVER resets to 0%!)
//    b) 24-slot traffic bar (tbar) prepends completed prefix so remaining traffic colors align with the arc!
//    c) Premature unchanged select_route / update_path never double-counts tripCompletedMeters, and stop() resets it.
const { test } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const { stripTypeScriptTypes } = require('node:module');

const etsRoot = path.resolve(__dirname, '../harmony/entry/src/main/ets');
const flush = () => new Promise(resolve => setImmediate(resolve));

class List extends Array { add(v) { this.push(v); } }
class Point {
  constructor(lat, lon) { this.latitude = lat; this.longitude = lon; }
  getLatitude() { return this.latitude; }
  getLongitude() { return this.longitude; }
}

function loadEts(ctx, relPaths) {
  for (const rel of relPaths) {
    const src = fs.readFileSync(path.join(etsRoot, rel), 'utf8')
      .replace(/^import [\s\S]*?;\r?\n/gm, '')
      .replace(/^export\s+\{[^}]*\}\s+from\s+[^;]+;\r?\n?/gm, '')
      .replace(/^export /gm, '');
    vm.runInContext(stripTypeScriptTypes(src, { mode: 'transform' }), ctx, { filename: rel });
  }
}

function makePath({ length = 9170, time = 720, coords = [], trafficStatuses = [{ status: 1, length }] }) {
  return {
    getLabels: () => '推荐',
    getAllLength: () => length,
    getAllTime: () => time,
    getTrafficLightCount: () => 0,
    getLightList: () => null,
    getAllCameras: () => null,
    getTollCost: () => 0,
    getCoordList: () => List.from(coords.map(([la, lo]) => new Point(la, lo))),
    getTrafficStatuses: () => List.from(trafficStatuses.map(t => ({
      getStatus: () => t.status,
      getTrafficFineStatus: () => 0,
      getLength: () => t.length,
    }))),
    getSteps: () => null,
  };
}

function sharedPkt({ sharedV = 2, wall = 1796800000000, elapsed = 40000, gen = 1796799999000, cross, status = 0, reason = 'FRESH' }) {
  return JSON.stringify({
    v: 1,
    shared_v: sharedV,
    sent_elapsed_ms: elapsed,
    sent_wall_ms: wall,
    published_wall_ms: wall,
    source_age_at_publish_ms: cross ? 0 : -1,
    source_deadline_wall_ms: cross ? wall + 5000 : 0,
    sdk_status: status,
    source_last_req_ms: gen,
    writer_reason: reason,
    cross,
  });
}

test('Issue #1: CrossTli.inAngle==0 matches E/S/W roads, shared_v=1 avoids false off_route_skip, and color-only small-road lights (cur_end_ms==0) stay live', () => {
  const wall = 1796850000000;
  let mono = 40000;
  const ctx = vm.createContext({
    monotonicMs: () => mono,
    hilog: { info() {}, warn() {}, error() {} },
  });
  loadEts(ctx, ['model/NaviState.ets', 'navi/TrafficPilotLocalClient.ets']);
  const Policy = vm.runInContext('TrafficPilotLocalPolicy', ctx);
  const Cruise = vm.runInContext('CruiseTelemetry', ctx);

  // 1a) Eastbound road (approachAngle=90) with real liblight.so default in_angle=0:
  //     MUST match BOTH via coord (shared_v=2) AND via route_dist (shared_v=1)!
  const latE = 22.9018, lonE = 113.6750;
  const eastHint = {
    navigating: true, laneDirection: 0, maneuverDirection: 1, nextMeters: 656,
    upcomingLights: [{ distAlongRouteM: 656, lat: latE, lon: lonE, approachAngle: 90, turnDirection: 1, isStepEnd: true }],
  };
  const pEastCoord = new Policy();
  assert.equal(pEastCoord.acceptSharedFile(sharedPkt({
    sharedV: 2, wall, elapsed: 1000, gen: 101,
    cross: {
      dist_m: 670, in_angle: 0, lon_e7: Math.round(lonE * 1e7), lat_e7: Math.round(latE * 1e7),
      spd_limit_kph: 60,
      phases: [
        { dir: 2, cur: 2, next: 1, cur_end_ms: wall + 20000, next_end_ms: wall + 50000 },
        { dir: 1, cur: 1, next: 2, cur_end_ms: wall + 39000, next_end_ms: wall + 69000 },
      ],
    },
  }), wall, mono), ctx.SharedPilotResult.VALID);
  const outEC = new Cruise();
  pEastCoord.applyTo(outEC, mono, 0, eastHint);
  assert.equal(outEC.lightDirection, 1, 'in_angle=0 must NOT reject eastbound coord match');
  assert.equal(outEC.lightSeconds, 39);
  assert.match(pEastCoord.describeMatchDetail(), /mode=coord\b/);

  // 1b) Reproduces 2026-12-09 07:20:21 (shared_v=1, in_angle=0, next_m=656, cross_d=670 on South/East road!)
  const pEastDist = new Policy();
  assert.equal(pEastDist.acceptSharedFile(sharedPkt({
    sharedV: 1, wall, elapsed: 2000, gen: 102,
    cross: {
      dist_m: 670, in_angle: 0, spd_limit_kph: 60,
      phases: [
        { dir: 2, cur: 2, next: 1, cur_end_ms: wall + 20000, next_end_ms: wall + 50000 },
        { dir: 1, cur: 1, next: 2, cur_end_ms: wall + 39000, next_end_ms: wall + 69000 },
      ],
    },
  }), wall, mono), ctx.SharedPilotResult.VALID);
  const outED = new Cruise();
  pEastDist.applyTo(outED, mono, 0, eastHint);
  assert.equal(outED.lightDirection, 1, 'in_angle=0 must NOT reject eastbound route_dist match');
  assert.equal(outED.lightSeconds, 39);
  assert.match(pEastDist.describeMatchDetail(), /mode=route_dist\b/);

  // 1c) Reproduces 2026-12-09 07:21:11: shared_v=1 (no coords) must NOT falsely trigger off_route_skip!
  const pNoSkip = new Policy();
  assert.equal(pNoSkip.acceptSharedFile(sharedPkt({
    sharedV: 1, wall, elapsed: 3000, gen: 103,
    cross: {
      dist_m: 1648, in_angle: 0, spd_limit_kph: 80,
      phases: [{ dir: 2, cur: 1, next: 2, cur_end_ms: wall + 35000, next_end_ms: wall + 65000 }],
    },
  }), wall, mono), ctx.SharedPilotResult.VALID);
  const outNS = new Cruise();
  pNoSkip.applyTo(outNS, mono, 0, {
    navigating: true, laneDirection: 1, maneuverDirection: 1, nextMeters: 108,
    upcomingLights: [{ distAlongRouteM: 108, lat: 22.90, lon: 113.67, approachAngle: 180, turnDirection: 1, isStepEnd: true }],
  });
  assert.equal(outNS.lightStatus, 2, 'shared_v=1 without coords must NOT falsely hide light via off_route_skip');
  assert.equal(outNS.lightSeconds, 35);

  // 1d) Small-road color-only light (curState=1 red, cur_end_ms=0):
  //     Must be recognized as live (lightSeconds=0, lightStatus=2), keep SAME_SOURCE_EXPIRED alive, and log raw_p!
  const pSmall = new Policy();
  const smallPkt = sharedPkt({
    sharedV: 2, wall, elapsed: 4000, gen: 104,
    cross: {
      dist_m: 68, in_angle: 0, lon_e7: Math.round(lonE * 1e7), lat_e7: Math.round(latE * 1e7),
      spd_limit_kph: -1,
      phases: [{ dir: 2, cur: 1, next: 2, cur_end_ms: 0, next_end_ms: 0 }],
    },
  });
  assert.equal(pSmall.acceptSharedFile(smallPkt, wall, mono), ctx.SharedPilotResult.VALID);
  const outSmall = new Cruise();
  pSmall.applyTo(outSmall, mono, 0, { navigating: false, laneDirection: 0, maneuverDirection: 0, nextMeters: -1 });
  assert.equal(outSmall.lightStatus, 2, 'color-only small-road red light must report red status');
  assert.equal(outSmall.lightDirection, 2);
  assert.equal(outSmall.lightSeconds, 0, 'color-only light must use sentinel lightSeconds=0');
  assert.match(pSmall.describeMatchDetail(), /raw_p=2:1:0\b/);

  // Survives SAME_SOURCE_EXPIRED continuation while stopped at the small-road red light!
  const markerSame = JSON.stringify({
    v: 1, shared_v: 2, sent_elapsed_ms: 4000, sent_wall_ms: wall,
    published_wall_ms: wall + 6000, source_age_at_publish_ms: -1, source_deadline_wall_ms: 0,
    sdk_status: 1, source_last_req_ms: 104, writer_reason: 'SAME_SOURCE_EXPIRED', cross: null,
  });
  assert.equal(pSmall.acceptSharedFile(markerSame, wall + 6000, mono + 6000), ctx.SharedPilotResult.VALID,
    'color-only small-road light must continue across SAME_SOURCE_EXPIRED');
});

test('Issue #2 & #3: Fast yaw (~3s), immediate hard replan on stale-origin recalc (07:22:14 341m bug), and post-yaw progress bar + tbar alignment', async () => {
  let mono = 60000;
  let wallNow = 1796850100000;
  const models = [];
  const logs = [];
  const timers = new Map();
  let nextTimerId = 1;

  // Initial route: 9,170m northbound along lon=113.6700
  const routeInit = makePath({
    length: 9170, time: 600,
    coords: [[22.9000, 113.6700], [22.9410, 113.6700], [22.9825, 113.6700]],
    trafficStatuses: [{ status: 1, length: 9170 }],
  });
  // Stale-origin route returned by reCalculateRoute (starts back at lon=113.6700, 341m away from live car at lon=113.6733!)
  const routeStaleOrigin = makePath({
    length: 1616, time: 180,
    coords: [[22.9680, 113.6700], [22.9825, 113.6700]],
    trafficStatuses: [{ status: 1, length: 1616 }],
  });
  // True new route from live un-snapped GNSS (lon=113.6733 -> destination), 1,616m with second half jammed (status=3)!
  const routeTrueNew = makePath({
    length: 1616, time: 190,
    coords: [[22.9680, 113.6733], [22.9750, 113.6733], [22.9825, 113.6733]],
    trafficStatuses: [{ status: 1, length: 808 }, { status: 3, length: 808 }],
  });

  const engine = {
    listeners: [],
    pathsMap: new Map([[12, routeInit]]),
    selectedRouteId: 12,
    reCalcCalls: [],
    calcCalls: [],
    addAMapNaviListener(l) { this.listeners.push(l); },
    removeAMapNaviListener(l) { this.listeners = this.listeners.filter(x => x !== l); },
    setIsUseInnerVoice() {}, setCameraInfoUpdateEnabled() {}, setTrafficStatusUpdateEnabled() {},
    setShowCalculateRouteErrorDialog() {}, setMultipleRouteNaviMode() {},
    setIsUseExtraGPSData() {}, setExtraGPSData() {}, setCarInfo() {}, stopNavi() {},
    calculateDriveRouteForPoi(from, to, way, strategy) {
      this.calcCalls.push({ from, to, way, strategy });
      return true;
    },
    getNaviPaths() { return this.pathsMap; },
    getNaviPath() { return this.pathsMap.get(this.selectedRouteId) ?? null; },
    selectRouteId(id) { if (this.pathsMap.has(id)) { this.selectedRouteId = id; return true; } return false; },
    startNavi() { return true; },
    reCalculateRoute(strategy) { this.reCalcCalls.push(strategy); return true; },
  };

  const RealDate = Date;
  class FakeDate extends RealDate {
    constructor(...args) { super(...(args.length ? args : [wallNow])); }
    static now() { return wallNow; }
  }
  class Converter {
    from() { return this; }
    coord(p) { this.p = p; return this; }
    convert() { return new Point(this.p.latitude, this.p.longitude); }
  }
  class Poi { constructor(n, c, i) { this.name = n; this.coordinate = c; this.id = i; } }

  const ctx = vm.createContext({
    console: { info() {}, warn() {}, error() {} },
    hilog: {
      info(_d, tag, fmt, ...args) { logs.push({ tag, fmt, args }); },
      warn(_d, tag, fmt, ...args) { logs.push({ tag, fmt, args }); },
      error(_d, tag, fmt, ...args) { logs.push({ tag, fmt, args }); },
    },
    setTimeout: (fn, delay) => { const id = nextTimerId++; timers.set(id, { fn, fireAt: mono + delay }); return id; },
    clearTimeout: id => { timers.delete(id); },
    Date: FakeDate,
    LaneAction: { LANE_ACTION_NULL: 255, LANE_ACTION_AHEAD: 0 },
    AMapCarInfo: class { setCarType() {} setRestriction() {} },
    AMapPrivacyAgreeStatus: {}, AMapPrivacyInfoStatus: {}, AMapPrivacyShowStatus: {},
    AppInfo: { setApiKey() {} }, initializeDestinationSearch() {},
    NaviSetting: { updatePrivacyShow() {}, updatePrivacyAgree() {} },
    AMapNaviFactory: { getAMapNaviInstance: () => engine, destroyAMapNaviInstance() {} },
    NaviType: { GPS: 0, EMULATOR: 1 }, NaviLatLng: Point, NaviPoi: Poi,
    DPoint: Point, CoordinateConverter: Converter, CoordType: { GPS: 6 },
    TransportType: { Drive: 1 },
    PathPlanningStrategy: { DRIVING_MULTIPLE_ROUTES_DEFAULT: 10 },
    PathPlanningErrCode: {},
    CameraType: { SPEED: 0 }, CarEnterCameraStatus: { UNENTER: 1, ENTER: 2, LEAVE: 3 },
    MapsInitializer: { updatePrivacyShow() {}, updatePrivacyAgree() {}, setApiKey() {}, initialize() {} },
    geoLocationManager: {
      LocatingPriority: { PRIORITY_ACCURACY: 1, PRIORITY_LOCATING_SPEED: 2 },
      isLocationEnabled: () => true,
      getLastLocation: () => ({ latitude: 22.9000, longitude: 113.6700, isFromMock: false, timeStamp: wallNow }),
      getCurrentLocation: async () => ({ latitude: 22.9000, longitude: 113.6700, isFromMock: false, timeStamp: wallNow }),
    },
    monotonicMs: () => mono,
  });
  loadEts(ctx, ['model/NaviState.ets', 'navi/TrafficPilotLocalClient.ets', 'navi/TrafficPilotRouteSync.ets', 'navi/SdkRelay.ets']);

  const SdkRelay = vm.runInContext('SdkRelay', ctx);
  const relay = new SdkRelay({ getApplicationContext() { return {}; } }, { push(m) { models.push(m); } });
  const dest = { id: 'poi-dest', name: '目的地', address: '', district: '', latitude: 22.9825, longitude: 113.6733 };
  relay.startTo(dest, false);
  engine.listeners[0].onInitNaviSuccess();
  await flush();
  engine.listeners[0].onCalculateRouteSuccess({ calcRouteType: 1 });
  await flush();

  // Drive 7,554m along the 9,170m route -> remaining is 1,616m (82.4% progress!)
  engine.listeners[0].onNaviInfoUpdate({
    mIcon: 9, mSegRemainDis: 400, mRouteRemainDis: 1616, mRouteRemainTime: 180,
    mCurRoadName: '北行路', mNextRoadName: '终点路', mCurSegIndex: 0, mCurLinkIndex: 0,
  });
  assert.equal(models.at(-1).totalMeters, 9170);
  assert.equal(models.at(-1).remainMeters, 1616);

  // Deviate 70m east (just past tightened 55m threshold!) and drive ~35m in 3 seconds -> MUST trigger Stage 1 in <=3s!
  const pushGnss = (lat, lon) => {
    relay.updateSystemGnss({
      latitude: lat, longitude: lon, altitude: 0, accuracy: 6,
      speedMps: 10, direction: 0, timeStamp: wallNow, timeSinceBoot: mono * 1e6, observedMs: mono,
    });
  };
  for (let s = 0; s < 4; s++) {
    mono += 1000; wallNow += 1000;
    pushGnss(22.9680 + s * 0.00010, 113.6707); // ~72m east, moving 11m/s north (33m in 3s!)
  }
  assert.equal(engine.reCalcCalls.length, 1, 'tightened watchdog must trigger Stage 1 in ~3s at 72m off-route');

  // Premature unchanged select_route/update_path must NOT double-count progress or clear rerouting
  engine.listeners[0].onSelectRouteId(12);
  engine.listeners[0].onUpdateNaviPath();

  // Reproduce 2026-12-09 07:22:14: car is actually at lon=113.6733 (341m east!), and reCalculateRoute
  // returns a stale-origin path back at lon=113.6700 -> MUST IMMEDIATELY escalate to Stage 2 hard replan!
  mono += 500; wallNow += 500;
  pushGnss(22.9680, 113.6733);
  engine.pathsMap = new Map([[20, routeStaleOrigin]]);
  engine.selectedRouteId = 20;
  const calcsBeforeStale = engine.calcCalls.length;
  engine.listeners[0].onCalculateRouteSuccess({ calcRouteType: 12 });
  assert.equal(engine.calcCalls.length, calcsBeforeStale + 1,
    'stale-origin recalc (>=80m from live GNSS) must immediately trigger Stage 2 hard replan without 15s wait!');
  assert.ok(logs.some(l => l.fmt.includes('stale_recalc_origin')));

  // Stage 2 hard replan delivers the true route from lon=113.6733 (1,616m remaining, second half jammed)!
  engine.pathsMap = new Map([[21, routeTrueNew]]);
  engine.selectedRouteId = 21;
  engine.listeners[0].onCalculateRouteSuccess({ calcRouteType: 2 });
  await flush();

  // Feed first guidance frame on new route -> totalMeters MUST be 7554 + 1616 = 9170 (progress stays 82.4%, NOT 0%!)
  mono += 500; wallNow += 500;
  engine.listeners[0].onNaviInfoUpdate({
    mIcon: 9, mSegRemainDis: 600, mRouteRemainDis: 1616, mRouteRemainTime: 190,
    mCurRoadName: '新路线', mNextRoadName: '终点', mCurSegIndex: 0, mCurLinkIndex: 0,
  });
  const postFrame = models.at(-1);
  assert.equal(postFrame.totalMeters, 9170, 'post-yaw totalMeters must preserve completed 7554m + new 1616m = 9170m');
  assert.equal(postFrame.remainMeters, 1616);
  // 24-slot tbar must have completed prefix ('0') on the already-traveled ~82% slots and live traffic ('1'/'3') on the remaining tail!
  assert.equal(postFrame.trafficBar.length, 24);
  assert.ok(postFrame.trafficBar.startsWith('000000000000'), `expected completed prefix zeros in tbar, got ${postFrame.trafficBar}`);
  assert.ok(postFrame.trafficBar.slice(-4).includes('3'), `expected jammed status '3' at tail of tbar, got ${postFrame.trafficBar}`);

  // Stop resets trip progress for next destination
  relay.stop('user_end');
  engine.pathsMap = new Map([[30, makePath({ length: 2000, coords: [[22.90, 113.67], [22.92, 113.67]] })]]);
  engine.selectedRouteId = 30;
  relay.startTo(dest, false);
  await flush();
  engine.listeners[0].onCalculateRouteSuccess({ calcRouteType: 1 });
  mono += 500; wallNow += 500;
  engine.listeners[0].onNaviInfoUpdate({
    mIcon: 9, mSegRemainDis: 500, mRouteRemainDis: 2000, mRouteRemainTime: 180,
    mCurRoadName: '新行程', mNextRoadName: '终点', mCurSegIndex: 0, mCurLinkIndex: 0,
  });
  assert.equal(models.at(-1).totalMeters, 2000, 'new destination must start fresh with tripCompletedMeters=0');
});
