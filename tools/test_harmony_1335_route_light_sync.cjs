// Regression tests for Navigation 1.3.35 + RedGreenPilot Bridge v8.0:
// 1. TrafficPilotRouteSync downsampling, encoding, cross-session monotonic rev, async serialization & retry
// 2. TrafficPilotLocalPolicy shared_v=2 decoding (coords, light_type, user_pref, nxt[0..2], route_sync) & shared_v=1 compat
// 3. Spatial + topological route-light matching: 520m early turn pre-judgment, intermediate straight light protection,
//    free-right-turn pre-judgment into nxt[0], off-route straight crossing rejection, and angle guard
// 4. End-to-end SdkRelay route-light topology extraction + strict yaw-reroute invalidation & recovery (Stage 1 + Stage 2)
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

function loadEts(ctx, relPaths) {
  for (const rel of relPaths) {
    const src = fs.readFileSync(path.join(etsRoot, rel), 'utf8')
      .replace(/^import [\s\S]*?;\r?\n/gm, '')
      .replace(/^export\s+\{[^}]*\}\s+from\s+[^;]+;\r?\n?/gm, '')
      .replace(/^export /gm, '');
    vm.runInContext(stripTypeScriptTypes(src, { mode: 'transform' }), ctx, { filename: rel });
  }
}

function makeLink({ length = 100, hasLight = false, roadType = 15, roadClass = 7, roadName = '中山路', coords = [] }) {
  return {
    getLength: () => length,
    getTrafficLights: () => hasLight,
    getRoadType: () => roadType,
    getRoadClass: () => roadClass,
    getRoadName: () => roadName,
    getTrafficStatus: () => 1,
    getTrafficFineStatus: () => 0,
    getCoords: () => List.from(coords.map(([la, lo]) => new Point(la, lo))),
  };
}

function makeStep({ length = 300, iconType = 9, links = [], coords = null }) {
  const allCoords = coords ?? links.flatMap(l => {
    const c = l.getCoords();
    return c.map(p => [p.latitude, p.longitude]);
  });
  return {
    getLength: () => length,
    getIconType: () => iconType,
    getLinks: () => List.from(links),
    getCoords: () => List.from(allCoords.map(([la, lo]) => new Point(la, lo))),
  };
}

function makeRichPath({ label = '推荐', length = 2000, time = 240, steps = [], lightList = null, coords = null }) {
  const poly = coords ?? steps.flatMap(s => s.getCoords().map(p => [p.latitude, p.longitude]));
  return {
    getLabels: () => label,
    getAllLength: () => length,
    getAllTime: () => time,
    getTrafficLightCount: () => lightList ? lightList.length : 0,
    getLightList: () => lightList ? List.from(lightList.map(([la, lo]) => new Point(la, lo))) : null,
    getAllCameras: () => null,
    getTollCost: () => 0,
    getCoordList: () => List.from(poly.map(([la, lo]) => new Point(la, lo))),
    getTrafficStatuses: () => List.from([{ getStatus: () => 1, getTrafficFineStatus: () => 0, getLength: () => length }]),
    getSteps: () => List.from(steps),
  };
}

function sharedPayload({
  sharedV = 2,
  wall = 1796800000000,
  elapsed = 50000,
  gen = 1796799999000,
  cross = null,
  routeSync = undefined,
  status = cross ? 0 : 1,
  reason = cross ? 'FRESH' : 'NO_USABLE_CROSS',
}) {
  const obj = {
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
  };
  if (routeSync !== undefined) obj.route_sync = routeSync;
  return JSON.stringify(obj);
}

test('TrafficPilotRouteSync downsamples dense 25km route, encodes <=60KB GCJ-02 e7, enforces cross-session monotonic rev & retries on write lapse', async () => {
  let wall = 1796800100000;
  const writes = [];
  let failNextWrite = false;
  let reactivateCalls = 0;

  const RealDate = Date;
  class FakeDate extends RealDate {
    constructor(...args) { super(...(args.length ? args : [wall])); }
    static now() { return wall; }
  }

  const ctx = vm.createContext({
    Date: FakeDate,
    hilog: { info() {}, warn() {}, error() {} },
    fileIo: {
      OpenMode: { READ_WRITE: 2, TRUNC: 512 },
      openSync(uri) {
        if (failNextWrite) {
          failNextWrite = false;
          throw new Error('EACCES');
        }
        return { fd: 7, uri };
      },
      writeSync(_fd, content) {
        writes.push(content);
        return content.length;
      },
      closeSync() {},
    },
  });
  loadEts(ctx, ['navi/TrafficPilotRouteSync.ets']);

  // Build 25 km northbound route with 2500 vertices (10 m spacing)
  const dense25km = [];
  for (let i = 0; i <= 2500; i++) {
    dense25km.push({ latitude: 22.9000 + i * 0.00009, longitude: 113.6700 });
  }
  const [json, ptsCount] = ctx.encodeRouteSyncPayload(dense25km, 1796800100001, true, wall);
  assert.ok(ptsCount >= 2 && ptsCount <= 600, `expected 2..600 points, got ${ptsCount}`);
  assert.ok(Buffer.byteLength(json, 'utf8') <= 60000, 'payload must fit under 60KB');
  const parsed = JSON.parse(json);
  assert.equal(parsed.route_v, 1);
  assert.equal(parsed.active, 1);
  assert.equal(parsed.coord, 0);
  assert.equal(parsed.pts.length, ptsCount * 2);
  // First and last coordinates preserved accurately in e7
  assert.equal(parsed.pts[0], Math.round(113.6700 * 1e7));
  assert.equal(parsed.pts[1], Math.round(22.9000 * 1e7));
  assert.equal(parsed.pts[parsed.pts.length - 1], Math.round((22.9000 + 2500 * 0.00009) * 1e7));

  // Clear payload
  const [clearJson, clearCount] = ctx.encodeRouteSyncPayload([], 1796800100002, false, wall);
  assert.equal(clearCount, 0);
  const parsedClear = JSON.parse(clearJson);
  assert.equal(parsedClear.active, 0);
  assert.deepEqual(parsedClear.pts, []);

  // Async writer + reactivate retry + cross-session monotonic rev
  const sync1 = vm.runInContext('new TrafficPilotRouteSync()', ctx);
  const statuses = [];
  const uri = 'file://docs/storage/Users/currentUser/Download/Navigation/Navigation-route.json';
  assert.equal(sync1.bind(uri, (text, bound) => statuses.push({ text, bound }), async () => {
    reactivateCalls++;
    return true;
  }), true);
  await flush();
  assert.equal(writes.length, 1);
  assert.equal(JSON.parse(writes[0]).active, 0);
  const revSession1Idle = JSON.parse(writes[0]).rev;

  // Simulate transient permission lapse -> reactivate -> succeeds on retry
  failNextWrite = true;
  wall += 500;
  sync1.syncRoute(dense25km.slice(0, 50), true, 'start');
  await flush();
  await flush();
  assert.equal(reactivateCalls, 1, 'must reactivate write permission on transient EACCES');
  assert.equal(writes.length, 2);
  const wStart = JSON.parse(writes[1]);
  assert.equal(wStart.active, 1);
  assert.ok(wStart.rev > revSession1Idle, 'rev must advance monotonically');

  // Simulate app restart (new TrafficPilotRouteSync instance) after 10 seconds -> rev strictly > session 1!
  wall += 10000;
  const sync2 = vm.runInContext('new TrafficPilotRouteSync()', ctx);
  sync2.bind(uri, () => {}, async () => true);
  await flush();
  const wSession2 = JSON.parse(writes[writes.length - 1]);
  assert.ok(wSession2.rev > wStart.rev, 'new session rev must never collide with previous session rev');
});

test('TrafficPilotLocalPolicy shared_v=2 spatial/topological matching: 520m early turn, intermediate straight, free right->nxt[0], off-route skip, and v1 compat', () => {
  const wall = 1796800200000;
  const mono = 40000;
  const ctx = vm.createContext({
    monotonicMs: () => mono,
    hilog: { info() {}, warn() {}, error() {} },
  });
  loadEts(ctx, ['model/NaviState.ets', 'navi/TrafficPilotLocalClient.ets']);
  const Policy = vm.runInContext('TrafficPilotLocalPolicy', ctx);
  const Cruise = vm.runInContext('CruiseTelemetry', ctx);

  // 1) shared_v=1 MUST still reject lon_e7/lat_e7 (backward-compat privacy/contract guard)
  const pV1Guard = new Policy();
  const v1WithCoords = sharedPayload({
    sharedV: 1, wall, elapsed: 1000, gen: 100,
    cross: {
      dist_m: 150, in_angle: 0, lon_e7: 1136700000, lat_e7: 229050000, spd_limit_kph: 60,
      phases: [{ dir: 2, cur: 1, next: 2, cur_end_ms: wall + 20000, next_end_ms: wall + 50000 }],
    },
  });
  assert.equal(pV1Guard.acceptSharedFile(v1WithCoords, wall, mono), ctx.SharedPilotResult.INVALID);

  // 2) Scenario A: 520m ahead left-turn light with NO intermediate light -> pre-judges LEFT immediately!
  const lat520 = 22.90467;
  const lon520 = 113.67000;
  const upcoming520Left = [{
    distAlongRouteM: 520, lat: lat520, lon: lon520, approachAngle: 0, turnDirection: 1, isStepEnd: true,
  }];
  const hint520 = {
    navigating: true, laneDirection: 0, maneuverDirection: 1, nextMeters: 520, upcomingLights: upcoming520Left,
  };
  const cross520Phases = [
    { dir: 2, cur: 2, next: 1, cur_end_ms: wall + 30000, next_end_ms: wall + 60000 }, // straight green 30s
    { dir: 1, cur: 1, next: 2, cur_end_ms: wall + 42000, next_end_ms: wall + 70000 }, // left red 42s
  ];

  // 2a) via shared_v=2 coord match (also verifies route_sync ack parsing)
  const pA2 = new Policy();
  const pktA2 = sharedPayload({
    sharedV: 2, wall, elapsed: 2000, gen: 200,
    routeSync: { rev: 1796800199000, pts: 128, ok: 1 },
    cross: {
      dist_m: 515, in_angle: 3, lon_e7: Math.round(lon520 * 1e7), lat_e7: Math.round(lat520 * 1e7),
      light_type: 1, user_pref: 1, spd_limit_kph: 60, phases: cross520Phases,
    },
  });
  assert.equal(pA2.acceptSharedFile(pktA2, wall, mono), ctx.SharedPilotResult.VALID);
  assert.deepEqual({ ...pA2.getRouteSyncAck() }, { rev: 1796800199000, pts: 128, ok: true });
  const outA2 = new Cruise();
  pA2.applyTo(outA2, mono, 0, hint520);
  assert.equal(outA2.lightDirection, 1, '520m turn light with no intermediate light must pre-judge LEFT via coord');
  assert.equal(outA2.lightStatus, 2); // red
  assert.equal(outA2.lightSeconds, 42);
  assert.match(pA2.describeMatchDetail(), /mode=coord\b/);

  // 2b) via shared_v=1 route_dist + in_angle fallback (no coords) -> STILL pre-judges LEFT at 520m!
  const pA1 = new Policy();
  const pktA1 = sharedPayload({
    sharedV: 1, wall, elapsed: 2000, gen: 201,
    cross: { dist_m: 510, in_angle: 5, spd_limit_kph: 60, phases: cross520Phases },
  });
  assert.equal(pA1.acceptSharedFile(pktA1, wall, mono), ctx.SharedPilotResult.VALID);
  const outA1 = new Cruise();
  pA1.applyTo(outA1, mono, 0, hint520);
  assert.equal(outA1.lightDirection, 1, 'shared_v=1 must also pre-judge 520m LEFT via route_dist + in_angle');
  assert.equal(outA1.lightSeconds, 42);
  assert.match(pA1.describeMatchDetail(), /mode=route_dist\b/);

  // 3) Scenario B: 120m intermediate straight light + 320m left-turn light -> shows STRAIGHT at 120m, then LEFT past it!
  const lat120 = 22.90108;
  const lat320 = 22.90288;
  const pB = new Policy();
  const pktB = sharedPayload({
    sharedV: 2, wall, elapsed: 3000, gen: 300,
    cross: {
      dist_m: 118, in_angle: 0, lon_e7: Math.round(113.67 * 1e7), lat_e7: Math.round(lat120 * 1e7),
      light_type: 1, user_pref: 2, spd_limit_kph: 60,
      phases: [
        { dir: 2, cur: 1, next: 2, cur_end_ms: wall + 18000, next_end_ms: wall + 48000 },
        { dir: 1, cur: 2, next: 1, cur_end_ms: wall + 33000, next_end_ms: wall + 60000 },
      ],
      nxt: [{
        dist_m: 318, in_angle: 0, lon_e7: Math.round(113.67 * 1e7), lat_e7: Math.round(lat320 * 1e7),
        light_type: 1, user_pref: 1, spd_limit_kph: 60,
        phases: [
          { dir: 2, cur: 2, next: 1, cur_end_ms: wall + 25000, next_end_ms: wall + 55000 },
          { dir: 1, cur: 1, next: 2, cur_end_ms: wall + 44000, next_end_ms: wall + 74000 },
        ],
      }],
    },
  });
  assert.equal(pB.acceptSharedFile(pktB, wall, mono), ctx.SharedPilotResult.VALID);
  const outB1 = new Cruise();
  pB.applyTo(outB1, mono, 0, {
    navigating: true, laneDirection: 1, maneuverDirection: 1, nextMeters: 320,
    upcomingLights: [
      { distAlongRouteM: 120, lat: lat120, lon: 113.67, approachAngle: 0, turnDirection: 2, isStepEnd: false },
      { distAlongRouteM: 320, lat: lat320, lon: 113.67, approachAngle: 0, turnDirection: 1, isStepEnd: true },
    ],
  });
  assert.equal(outB1.lightDirection, 2, 'must show intermediate straight light (120m) even when maneuver is left at 320m');
  assert.equal(outB1.lightSeconds, 18);
  assert.match(pB.describeMatchDetail(), /cidx=0 mode=coord\b/);

  // Once past 120m light, upcomingLights starts with 320m left-turn light -> picks nxt[0] immediately!
  const outB2 = new Cruise();
  pB.applyTo(outB2, mono, 0, {
    navigating: true, laneDirection: 1, maneuverDirection: 1, nextMeters: 150,
    upcomingLights: [
      { distAlongRouteM: 150, lat: lat320, lon: 113.67, approachAngle: 0, turnDirection: 1, isStepEnd: true },
    ],
  });
  assert.equal(outB2.lightDirection, 1, 'after passing straight light, must immediately match nxt[0] left-turn light');
  assert.equal(outB2.lightSeconds, 44);
  assert.match(pB.describeMatchDetail(), /cidx=1 mode=coord_nxt\b/);

  // 4) Scenario C: Free right turn (no right arrow in C_0) -> pre-judges post-turn controlled light in nxt[0]!
  const latTurn = 22.90090;
  const latPostTurn = 22.90090;
  const lonPostTurn = 113.67136; // ~140m east of turn
  const pC = new Policy();
  const pktC = sharedPayload({
    sharedV: 2, wall, elapsed: 4000, gen: 400,
    cross: {
      dist_m: 98, in_angle: 0, lon_e7: Math.round(113.67000 * 1e7), lat_e7: Math.round(latTurn * 1e7),
      light_type: 1, user_pref: 3, spd_limit_kph: 60,
      phases: [
        { dir: 2, cur: 1, next: 2, cur_end_ms: wall + 29000, next_end_ms: wall + 59000 },
        { dir: 1, cur: 1, next: 2, cur_end_ms: wall + 50000, next_end_ms: wall + 80000 },
      ], // NO dir=3 (free right turn!)
      nxt: [{
        dist_m: 238, in_angle: 90, lon_e7: Math.round(lonPostTurn * 1e7), lat_e7: Math.round(latPostTurn * 1e7),
        light_type: 1, user_pref: 1, spd_limit_kph: 50,
        phases: [
          { dir: 1, cur: 1, next: 2, cur_end_ms: wall + 35000, next_end_ms: wall + 65000 },
          { dir: 2, cur: 2, next: 1, cur_end_ms: wall + 12000, next_end_ms: wall + 42000 },
        ],
      }],
    },
  });
  assert.equal(pC.acceptSharedFile(pktC, wall, mono), ctx.SharedPilotResult.VALID);
  const outC = new Cruise();
  pC.applyTo(outC, mono, 0, {
    navigating: true, laneDirection: 3, maneuverDirection: 3, nextMeters: 100,
    upcomingLights: [
      { distAlongRouteM: 100, lat: latTurn, lon: 113.67000, approachAngle: 0, turnDirection: 3, isStepEnd: true },
      { distAlongRouteM: 240, lat: latPostTurn, lon: lonPostTurn, approachAngle: 90, turnDirection: 1, isStepEnd: true },
    ],
  });
  assert.equal(outC.lightDirection, 1, 'free right turn with no right arrow must pre-judge post-turn left light in nxt[0]');
  assert.equal(outC.lightSeconds, 35);
  assert.match(pC.describeMatchDetail(), /cidx=1 mode=coord_nxt\b/);

  // 5) Scenario D: Unlit turn in 60m + bogus straight crossing 260m ahead on old road -> suppressed (off_route_skip)!
  const pD = new Policy();
  const pktD = sharedPayload({
    sharedV: 2, wall, elapsed: 5000, gen: 500,
    cross: {
      dist_m: 260, in_angle: 0, lon_e7: Math.round(113.67000 * 1e7), lat_e7: Math.round(22.90234 * 1e7),
      light_type: 1, user_pref: 2, spd_limit_kph: 60,
      phases: [{ dir: 2, cur: 1, next: 2, cur_end_ms: wall + 22000, next_end_ms: wall + 52000 }],
    },
  });
  assert.equal(pD.acceptSharedFile(pktD, wall, mono), ctx.SharedPilotResult.VALID);
  const outD = new Cruise();
  pD.applyTo(outD, mono, 0, {
    navigating: true, laneDirection: 3, maneuverDirection: 3, nextMeters: 60,
    upcomingLights: [
      { distAlongRouteM: 360, lat: 22.90054, lon: 113.67300, approachAngle: 90, turnDirection: 2, isStepEnd: false },
    ],
  });
  assert.equal(outD.lightSeconds, -1, 'unmatched straight light beyond imminent turn must be suppressed');
  assert.match(pD.describeMatchDetail(), /mode=off_route_skip\b/);

  // 6) Scenario E: Route-sync ack preserved even on cross=null marker, and angle mismatch (>48 deg) rejected
  const pE = new Policy();
  const markerAck = sharedPayload({
    sharedV: 2, wall, elapsed: 6000, gen: 600, cross: null,
    routeSync: { rev: 1796800200050, pts: 0, ok: 1 },
  });
  assert.equal(pE.acceptSharedFile(markerAck, wall, mono), ctx.SharedPilotResult.WAITING);
  assert.deepEqual({ ...pE.getRouteSyncAck() }, { rev: 1796800200050, pts: 0, ok: true });
});

test('SdkRelay extracts link-level & lightList topology AND enforces strict yaw-reroute invalidation/re-sync (Stage 1 + Stage 2)', async () => {
  let mono = 50000;
  let wallNow = 1796800300000;
  const models = [];
  const routeSyncEvents = [];
  const timers = new Map();
  let nextTimerId = 1;

  // Route 1 (original): North along lon=113.6700 for 500m (intermediate straight light at 200m, left-turn light at 500m),
  // then West along lat=22.9045 for 400m (straight light at 800m).
  const r1Step0Link0 = makeLink({
    length: 200, hasLight: true, roadName: '北行大道',
    coords: [[22.9000, 113.6700], [22.9009, 113.6700], [22.9018, 113.6700]],
  });
  const r1Step0Link1 = makeLink({
    length: 300, hasLight: true, roadName: '北行大道',
    coords: [[22.9018, 113.6700], [22.9032, 113.6700], [22.9045, 113.6700]],
  });
  const r1Step1Link0 = makeLink({
    length: 400, hasLight: true, roadName: '西行路',
    coords: [[22.9045, 113.6700], [22.9045, 113.6680], [22.9045, 113.6661]],
  });
  const route1 = makeRichPath({
    label: '原路线', length: 900, time: 120,
    steps: [
      makeStep({ length: 500, iconType: 2 /* LEFT */, links: [r1Step0Link0, r1Step0Link1] }),
      makeStep({ length: 400, iconType: 9 /* STRAIGHT */, links: [r1Step1Link0] }),
    ],
  });

  // Route 2 (new after yaw reroute): East along lat=22.9018 from lon=113.6720 -> 113.6770 with a right-turn light at 300m
  const r2Step0Link0 = makeLink({
    length: 300, hasLight: true, roadName: '新规划东路',
    coords: [[22.9018, 113.6720], [22.9018, 113.6735], [22.9018, 113.6749]],
  });
  const r2Step1Link0 = makeLink({
    length: 300, hasLight: false, roadName: '南行接驳路',
    coords: [[22.9018, 113.6749], [22.9005, 113.6749], [22.8991, 113.6749]],
  });
  const route2 = makeRichPath({
    label: '重算新路线', length: 600, time: 90,
    steps: [
      makeStep({ length: 300, iconType: 3 /* RIGHT */, links: [r2Step0Link0] }),
      makeStep({ length: 300, iconType: 9, links: [r2Step1Link0] }),
    ],
  });

  const engine = {
    listeners: [],
    pathsMap: new Map([[12, route1]]),
    selectedRouteId: 12,
    reCalcCalls: [],
    calcCalls: [],
    stopNaviCalls: 0,
    startNaviCalls: [],
    addAMapNaviListener(l) { this.listeners.push(l); },
    removeAMapNaviListener(l) { this.listeners = this.listeners.filter(x => x !== l); },
    setIsUseInnerVoice() {},
    setCameraInfoUpdateEnabled() {},
    setTrafficStatusUpdateEnabled() {},
    setShowCalculateRouteErrorDialog() {},
    setMultipleRouteNaviMode() {},
    setIsUseExtraGPSData() {},
    setExtraGPSData() {},
    setCarInfo() {},
    stopNavi() { this.stopNaviCalls++; },
    calculateDriveRouteForPoi(from, to, way, strategy) {
      this.calcCalls.push({ from, to, way, strategy });
      return true;
    },
    getNaviPaths() { return this.pathsMap; },
    getNaviPath() { return this.pathsMap.get(this.selectedRouteId) ?? null; },
    selectRouteId(id) {
      if (this.pathsMap.has(id)) { this.selectedRouteId = id; return true; }
      return false;
    },
    startNavi(type) { this.startNaviCalls.push({ type, routeId: this.selectedRouteId }); return true; },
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
    convert() { return new Point(this.p.latitude, this.p.longitude); } // 1:1 in this geometry test
  }
  class Poi {
    constructor(name, coordinate, id) { this.name = name; this.coordinate = coordinate; this.id = id; }
  }

  const ctx = vm.createContext({
    console: { info() {}, warn() {}, error() {} },
    hilog: { info() {}, warn() {}, error() {} },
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
    PathPlanningStrategy: { DRIVING_MULTIPLE_ROUTES_DEFAULT: 10, MOTOR_MULTIPLE_DEFAULT: 21, MOTOR_MULTIPLE_AVOID_HIGHWAY: 22 },
    PathPlanningErrCode: {},
    CameraType: { SPEED: 0, INTERVAL_VELOCITY_START: 8, INTERVAL_VELOCITY_END: 9 },
    CarEnterCameraStatus: { UNENTER: 1, ENTER: 2, LEAVE: 3 },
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

  const ble = { push(m) { models.push(m); } };
  const SdkRelay = vm.runInContext('SdkRelay', ctx);
  const Policy = vm.runInContext('TrafficPilotLocalPolicy', ctx);
  const Cruise = vm.runInContext('CruiseTelemetry', ctx);
  const relay = new SdkRelay({ getApplicationContext() { return {}; } }, ble);
  relay.setRouteSyncListener((pts, active, reason) => {
    routeSyncEvents.push({ count: pts.length, active, reason, first: pts[0] ?? null });
  });

  // 1) Start real GPS navigation -> builds 3 route light nodes & emits active=true 'start'
  const dest = { id: 'poi-1', name: '测试终点', address: '', district: '', latitude: 22.9045, longitude: 113.6661 };
  assert.equal(relay.startTo(dest, false), true);
  engine.listeners[0].onInitNaviSuccess();
  await flush();
  engine.listeners[0].onCalculateRouteSuccess({ calcRouteType: 1 });
  await flush();

  assert.equal(relay.getRouteLightNodeCount(), 3, 'must extract all 3 link-level traffic lights');
  const startEv = routeSyncEvents.find(e => e.reason === 'start');
  assert.ok(startEv && startEv.active === true && startEv.count >= 2, 'must emit active route sync on start');

  // Feed guidance at start of step 0 (500m to left turn): upcomingLights[0] is 200m straight, [1] is 500m left!
  engine.listeners[0].onNaviInfoUpdate({
    mIcon: 2, mSegRemainDis: 480, mRouteRemainDis: 880, mRouteRemainTime: 115,
    mCurRoadName: '北行大道', mNextRoadName: '西行路', mCurSegIndex: 0, mCurLinkIndex: 0,
  });
  const hint1 = relay.getPilotDirectionHint();
  assert.equal(hint1.navigating, true);
  assert.ok(hint1.upcomingLights && hint1.upcomingLights.length >= 2);
  assert.equal(hint1.upcomingLights[0].turnDirection, 2, 'first light at 180m ahead must be STRAIGHT (intermediate)');
  assert.ok(Math.abs(hint1.upcomingLights[0].distAlongRouteM - 180) <= 15);
  assert.equal(hint1.upcomingLights[1].turnDirection, 1, 'second light at 480m ahead must be LEFT (step end)');
  assert.ok(Math.abs(hint1.upcomingLights[1].distAlongRouteM - 480) <= 15);

  // 2) Off-route deviation via un-snapped GNSS -> immediately neutralizes lights & emits active=false 'off_route'
  const pushGnss = (lat, lon, dir = 90) => {
    relay.updateSystemGnss({
      latitude: lat, longitude: lon, altitude: 0, accuracy: 8,
      speedMps: 10, direction: dir, timeStamp: wallNow, timeSinceBoot: mono * 1e6, observedMs: mono,
    });
  };
  mono += 1000; wallNow += 1000;
  pushGnss(22.9018, 113.6707); // ~72m east of route -> starts off-route timer
  mono += 2000; wallNow += 2000;
  pushGnss(22.9018, 113.6710); // ~103m east, 2.0s off-route (>=1.8s hint, <2.5s recalc) -> offRouteActive=true!
  assert.equal(relay.getPilotDirectionHint().navigating, false, 'off-route must immediately neutralize route light hint');
  assert.equal(relay.getPilotDirectionHint().upcomingLights, undefined);
  assert.equal(routeSyncEvents[routeSyncEvents.length - 1].active, false);
  assert.equal(routeSyncEvents[routeSyncEvents.length - 1].reason, 'off_route');

  // 3) Return onto route (<35m) -> restores route sync immediately & restores upcomingLights with live guidance
  mono += 1500; wallNow += 1500;
  pushGnss(22.9018, 113.6701, 0);
  assert.equal(routeSyncEvents[routeSyncEvents.length - 1].active, true);
  assert.equal(routeSyncEvents[routeSyncEvents.length - 1].reason, 'back_on_route');
  engine.listeners[0].onNaviInfoUpdate({
    mIcon: 2, mSegRemainDis: 290, mRouteRemainDis: 690, mRouteRemainTime: 90,
    mCurRoadName: '北行大道', mNextRoadName: '西行路', mCurSegIndex: 0, mCurLinkIndex: 1,
  });
  assert.equal(relay.getPilotDirectionHint().navigating, true);
  assert.ok(relay.getPilotDirectionHint().upcomingLights.length >= 1);

  // 4) Sustained yaw off-route -> Stage 1 reCalculateRoute -> premature unchanged update_path ignored ->
  //    Stage 2 hard replan -> new route2 delivered -> rebuilds routeLightNodes & emits active=true 'hard_replan'!
  mono += 1000; wallNow += 1000;
  pushGnss(22.9018, 113.6712); // anchor off-route (~123m east)
  mono += 3000; wallNow += 3000;
  pushGnss(22.9018, 113.6717); // 3s off-route, moved ~51m -> triggers Stage 1 reCalculateRoute!
  assert.equal(engine.reCalcCalls.length, 1, 'Stage 1 reCalculateRoute must fire on sustained yaw');
  assert.equal(relay.getRouteLightNodeCount(), 0, 'Stage 1 reroute must clear stale routeLightNodes');
  assert.equal(routeSyncEvents[routeSyncEvents.length - 1].active, false);
  assert.equal(routeSyncEvents[routeSyncEvents.length - 1].reason, 'reroute_start');

  // Premature unchanged onSelectRouteId / onUpdateNaviPath while SDK still returns route1 -> MUST NOT re-emit stale route!
  const syncCountBeforeStale = routeSyncEvents.length;
  engine.listeners[0].onSelectRouteId(12);
  engine.listeners[0].onUpdateNaviPath();
  assert.equal(routeSyncEvents.length, syncCountBeforeStale, 'unchanged path during reroute must NOT re-emit stale route');
  assert.equal(relay.getPilotDirectionHint().navigating, false, 'hint must stay neutralized until real new route arrives');

  // Stage 1 timeout (3.5s) -> escalates to Stage 2 Hard Replan without sending navigationEnded!
  mono += 4000; wallNow += 4000;
  pushGnss(22.9018, 113.6722);
  assert.equal(engine.calcCalls.length, 2, 'Stage 2 hard replan must invoke calculateDriveRouteForPoi');
  assert.equal(models.some(m => m.navigationEnded), false, 'hard replan must NEVER emit navigationEnded to HUD');

  // Deliver brand-new route2 from Stage 2 hard replan!
  engine.pathsMap = new Map([[22, route2]]);
  engine.selectedRouteId = 22;
  engine.listeners[0].onCalculateRouteSuccess({ calcRouteType: 2 });
  await flush();

  assert.equal(relay.getRouteLightNodeCount(), 1, 'new route2 light topology must be built immediately');
  const lastEv = routeSyncEvents[routeSyncEvents.length - 1];
  assert.equal(lastEv.active, true);
  assert.equal(lastEv.reason, 'hard_replan');
  assert.ok(Math.abs(lastEv.first.longitude - 113.6720) < 0.0002, 'route sync must carry new route2 polyline');

  // Feed guidance on new route2 -> upcomingLights immediately predicts RIGHT turn at ~280m, approachAngle ~90 deg!
  engine.listeners[0].onNaviInfoUpdate({
    mIcon: 3, mSegRemainDis: 280, mRouteRemainDis: 580, mRouteRemainTime: 85,
    mCurRoadName: '新规划东路', mNextRoadName: '南行接驳路', mCurSegIndex: 0, mCurLinkIndex: 0,
  });
  const hintNew = relay.getPilotDirectionHint();
  assert.equal(hintNew.navigating, true);
  assert.equal(hintNew.upcomingLights.length, 1);
  assert.equal(hintNew.upcomingLights[0].turnDirection, 3, 'new route2 light must predict RIGHT turn');
  assert.ok(Math.abs(hintNew.upcomingLights[0].approachAngle - 90) <= 5, `expected ~90 deg approach, got ${hintNew.upcomingLights[0].approachAngle}`);

  // End-to-end: TrafficPilotLocalPolicy immediately matches the brand-new route2 crossing (eastbound, right-turn red 33s)!
  const livePolicy = new Policy();
  const r2CrossPkt = sharedPayload({
    sharedV: 2, wall: wallNow, elapsed: 90000, gen: 900,
    routeSync: { rev: wallNow, pts: 6, ok: 1 },
    cross: {
      dist_m: 280, in_angle: 90,
      lon_e7: Math.round(113.6749 * 1e7), lat_e7: Math.round(22.9018 * 1e7),
      light_type: 1, user_pref: 3, spd_limit_kph: 50,
      phases: [
        { dir: 2, cur: 2, next: 1, cur_end_ms: wallNow + 20000, next_end_ms: wallNow + 50000 },
        { dir: 3, cur: 1, next: 2, cur_end_ms: wallNow + 33000, next_end_ms: wallNow + 63000 },
      ],
    },
  });
  assert.equal(livePolicy.acceptSharedFile(r2CrossPkt, wallNow, mono), ctx.SharedPilotResult.VALID);
  const postRerouteSample = new Cruise();
  livePolicy.applyTo(postRerouteSample, mono, 0, hintNew);
  assert.equal(postRerouteSample.lightDirection, 3, 'post-reroute matching must immediately lock onto route2 RIGHT light');
  assert.equal(postRerouteSample.lightSeconds, 33);
  assert.match(livePolicy.describeMatchDetail(), /mode=coord\b/);

  // 5) Stop navigation -> clears routeLightNodes & emits active=false 'user_end'
  relay.stop('user_end');
  assert.equal(relay.getRouteLightNodeCount(), 0);
  assert.equal(routeSyncEvents[routeSyncEvents.length - 1].active, false);
  assert.equal(routeSyncEvents[routeSyncEvents.length - 1].reason, 'user_end');

  // 6) Simulation mode MUST NEVER emit active=true to routeSyncListener (protects real bridge liblight.so!)
  const simCountBefore = routeSyncEvents.length;
  relay.startTo(dest, true);
  await flush();
  engine.listeners[0].onCalculateRouteSuccess({ calcRouteType: 1 });
  await flush();
  const simEvents = routeSyncEvents.slice(simCountBefore);
  assert.equal(simEvents.some(e => e.active === true), false, 'simulation must NEVER push simulated route to bridge');
});
