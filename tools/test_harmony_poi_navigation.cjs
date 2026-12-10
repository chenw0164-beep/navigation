// Exercise the production route orchestration with deterministic SDK callbacks.
const { test } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const { stripTypeScriptTypes } = require('node:module');
const file = path.join(__dirname, '../harmony/entry/src/main/ets/navi/SdkRelay.ets');
const production = fs.readFileSync(file, 'utf8').replace(/^import [\s\S]*?;\r?\n/gm, '').replace(/^export /gm, '');
const place = { name: 'Example', id: 'B0000TEST1', address: '', latitude: 22, longitude: 113 };
const flush = () => new Promise(resolve => setImmediate(resolve));

function dispatch(engine, event) {
  for (const listener of [...engine.listeners]) listener[event]?.();
}

function setup() {
  const engine = {
    plans: [], starts: [], listeners: [], releases: 0, failSubmit: false, failStart: false,
    addAMapNaviListener(listener) { this.listeners.push(listener); },
    removeAMapNaviListener(listener) { this.listeners = this.listeners.filter(item => item !== listener); },
    setIsUseInnerVoice() {}, stopNavi() {}, stopAimlessMode() {},
    removeAimlessModeListener() {}, activePath: null, getNaviPath() { return this.activePath; },
    independentCalculateRoute(from, to, via, strategy, transport, obs) {
      this.plans.push({ from, to, obs, strategy, transport });
      return !this.failSubmit;
    },
    startNaviWithPath(type, group) { this.starts.push({ type, group }); return !this.failStart; }
  };
  let fix = () => Promise.resolve({ latitude: 21.9, longitude: 112.8, timeStamp: Date.now() });
  let clock = 0;
  let mono = 10000;
  const healthLog = [];
  const models = [];
  const timers = new Map();
  class Point {
    constructor(lat, lon) { this.latitude = lat; this.longitude = lon; }
    getLatitude() { return this.latitude; }
    getLongitude() { return this.longitude; }
  }
  let converted = 0;
  class Converter {
    from(type) { assert.equal(type, 6); return this; }
    coord(point) { this.point = point; return this; }
    convert() { converted++; return new Point(this.point.latitude + 0.01, this.point.longitude + 0.01); }
  }
  class Poi {
    constructor(name, coordinate, id) { this.name = name; this.coordinate = coordinate; this.id = id; }
  }
  const ctx = vm.createContext({
    console: { info() {}, error() {}, warn() {} },
    hilog: { info(_domain, tag, format, ...args) { healthLog.push({ tag, format, args }); } },
    setTimeout(fn) { const id = ++clock; timers.set(id, fn); return id; },
    clearTimeout(id) { timers.delete(id); },
    LaneAction: {}, AMapPrivacyAgreeStatus: {}, AMapPrivacyInfoStatus: {}, AMapPrivacyShowStatus: {},
    AppInfo: { setApiKey() {} }, initializeDestinationSearch() {}, NaviSetting: { updatePrivacyShow() {}, updatePrivacyAgree() {} },
    AMapNaviFactory: { getAMapNaviInstance: () => engine, destroyAMapNaviInstance: () => { engine.releases++; } },
    NaviModel: class {}, NaviType: { GPS: 0, EMULATOR: 1 }, NaviLatLng: Point, NaviPoi: Poi,
    monotonicMs: () => mono, etaFrom: () => '',
    DPoint: Point, CoordinateConverter: Converter, CoordType: { GPS: 6 },
    TransportType: { Drive: 1 }, PathPlanningStrategy: { DRIVING_MULTIPLE_ROUTES_DEFAULT: 7 },
    PathPlanningErrCode: { ERROR_ENDPOINT: 6 },
    geoLocationManager: { isLocationEnabled: () => true, LocatingPriority: { PRIORITY_ACCURACY: 1 }, getCurrentLocation: () => fix() },
  });
  vm.runInContext(stripTypeScriptTypes(production, { mode: 'transform' }), ctx);
  const SdkRelay = vm.runInContext('SdkRelay', ctx);
  const relay = new SdkRelay({ getApplicationContext() { return this; } }, { push(model) { models.push(model); } });
  let failures = 0;
  const messages = [];
  relay.setNavigationFailureListener(() => failures++);
  relay.setStateListener(text => messages.push(text));
  return { engine, relay, messages, timers, healthLog, models, time: ms => { mono = ms; },
    initOk: () => engine.listeners.findLast(l => l.onInitNaviSuccess).onInitNaviSuccess(),
    setFix(fn) { fix = fn; }, converted: () => converted, failures: () => failures };
}
function group(path = null) { return { destroyed: 0, getMainPath() { return path; }, destroy() { this.destroyed++; } }; }

test('simulated road signs persist through same-section progress, zero and rerouting clear them, and old trips cannot update a new trip', async () => {
  const s = setup();
  const signs = [];
  s.relay.setMapSpeedLimitListener(limit => signs.push(limit));
  s.relay.startTo(place, true);
  s.initOk(); await flush();
  s.engine.plans[0].obs.onIndependentCalculateSuccess(group());
  const oldRoute = s.engine.listeners.find(l => l.onInnerNaviInfoUpdate);
  oldRoute.onUpdateNaviSpeedLimitSection(50);
  s.time(25000);
  s.relay.handleNaviInfo({ mRouteRemainDis: 200, mRouteRemainTime: 20, currentSpeed: 35 });
  assert.deepEqual(signs, [-1, 50]);
  assert.equal(s.relay.getCruiseLimit(25000), -1);
  assert.ok(s.models.every(m => m.speedLimit !== 50));
  oldRoute.onUpdateNaviSpeedLimitSection(0);
  oldRoute.onUpdateNaviSpeedLimitSection(60);
  s.relay.handleRecalculatedPath();
  assert.deepEqual(signs, [-1, 50, -1, 60, -1]);
  oldRoute.onUpdateNaviSpeedLimitSection(40);
  s.relay.stop();
  s.relay.startTo(place);
  await flush();
  s.engine.plans[1].obs.onIndependentCalculateSuccess(group());
  oldRoute.onUpdateNaviSpeedLimitSection(90);
  assert.equal(signs.at(-1), -1);
});

test('real guidance keeps the posted sign on the map while ESP observations retain the independent five-second lease', async () => {
  const s = setup();
  const signs = [];
  s.relay.setMapSpeedLimitListener(limit => signs.push(limit));
  s.relay.startTo(place); s.initOk(); await flush();
  s.engine.plans[0].obs.onIndependentCalculateSuccess(group());
  const route = s.engine.listeners.find(l => l.onArriveDestination && !l.onStartNavi);
  route.onUpdateNaviSpeedLimitSection(80);
  assert.equal(s.relay.getCruiseLimit(14999), 80);
  assert.equal(s.relay.getCruiseLimit(15000), -1);
  const replay = [];
  s.relay.setMapSpeedLimitListener(limit => replay.push(limit));
  assert.deepEqual(replay, [80]);
  route.onUpdateNaviSpeedLimitSection(0);
  assert.deepEqual(replay, [80, -1]);
  s.relay.stop();
  route.onUpdateNaviSpeedLimitSection(30);
  assert.deepEqual(replay, [80, -1]);
});

test('missing and invalid bearings retain the latest valid SDK direction; a new session starts at north', async () => {
  const s = setup();
  const directions = [];
  s.relay.setMapPositionListener((_p, bearing) => directions.push(bearing));
  s.relay.startTo(place, true); s.initOk(); await flush();
  s.engine.plans[0].obs.onIndependentCalculateSuccess(group());
  const coord = { latitude: 22.6, longitude: 113.67 };
  for (const bearing of [270, undefined, -1, Number.NaN, 0]) s.relay.handleLocation({ coord, bearing });
  assert.deepEqual(directions.slice(-5), [270, 270, 270, 270, 0]);
  s.relay.handleLocation({ coord, bearing: 90 });
  s.relay.stop();
  assert.equal(directions.at(-1), 0);
});

test('selected POI survives cold initialization; convert real origin exactly once and start the returned route', async () => {
  const s = setup();
  assert.equal(s.relay.startTo(place), true);
  assert.equal(s.engine.plans.length, 0);
  s.initOk(); await flush();
  const { from, to, obs, transport } = s.engine.plans[0];
  assert.equal(transport, 1); assert.equal(s.converted(), 1);
  assert.equal(from.coordinate.latitude, 21.91); assert.equal(from.coordinate.longitude, 112.81);
  assert.equal(to.id, place.id); assert.equal(to.name, place.name);
  assert.equal(to.coordinate.latitude, place.latitude); assert.equal(to.coordinate.longitude, place.longitude);
  const real = group(); obs.onIndependentCalculateSuccess(real);
  assert.equal(s.engine.starts.length, 1); assert.equal(s.engine.starts[0].group, real);
  assert.equal(s.engine.starts[0].type, 0); assert.equal(s.relay.isRunning(), true);
  s.relay.stop(); assert.equal(real.destroyed, 1);
});

test('invalid or absent destination is not submitted; ID-only POI and coordinate-only POI are usable', async () => {
  const s = setup();
  assert.equal(s.relay.startTo({ ...place, id: '', latitude: NaN, longitude: null }), false);
  assert.equal(s.relay.startTo({ ...place, latitude: null, longitude: null }), true);
  s.initOk(); await flush(); assert.equal(s.engine.plans[0].to.coordinate, null);
  assert.equal(s.relay.startTo({ ...place, id: '' }), true);
  await flush(); assert.equal(s.engine.plans[1].to.id, null);
});

test('stop or replacement while locating discards the earlier GPS result', async () => {
  const s = setup(); let resolveFix;
  s.setFix(() => new Promise(resolve => { resolveFix = resolve; }));
  s.relay.startTo(place); s.initOk(); await flush(); s.relay.testRoute();
  resolveFix({ latitude: 24, longitude: 111, timeStamp: Date.now() }); await flush();
  assert.equal(s.engine.plans.length, 1);
  const testGroup = group(); s.engine.plans[0].obs.onIndependentCalculateSuccess(testGroup);
  assert.equal(testGroup.destroyed, 1); assert.equal(s.engine.starts.length, 0);
});

test('late test and simulation results cannot start or stop an intervening real route', async () => {
  const s = setup(); s.relay.testRouteEmulator(); s.initOk();
  const old = s.engine.plans[0].obs;
  s.relay.startTo(place); await flush();
  const stale = group(); old.onIndependentCalculateSuccess(stale); old.onIndependentCalculateFail({getErrorCode: () => 6});
  assert.equal(stale.destroyed, 1); assert.equal(s.engine.starts.length, 0); assert.equal(s.failures(), 0);
  const real = group(); s.engine.plans[1].obs.onIndependentCalculateSuccess(real);
  assert.deepEqual(s.engine.starts, [{type: 0, group: real}]);
});

test('destination history receives the original candidate once after an accepted GPS start', async () => {
  const s = setup(), remembered = [];
  const selected = { ...place, address:'完整地址', source:'system' };
  s.relay.setDestinationStartedListener(p => {
    assert.equal(s.relay.isRunning(),true);
    assert.equal(s.engine.starts.length,1);
    remembered.push(p);
  });
  s.relay.startTo(selected); s.initOk(); await flush();
  assert.equal(remembered.length,0);
  const observer=s.engine.plans[0].obs, route=group();
  observer.onIndependentCalculateSuccess(route);
  s.relay.handleStartNavi(0); s.relay.handleRecalculatedPath(); observer.onIndependentCalculateSuccess(route);
  assert.equal(remembered.length,1);
  assert.equal(remembered[0],selected);
  assert.equal(remembered[0].address,'完整地址');
});

test('preview, emulator, invalid destination, calculate and SDK start failures do not enter destination history', async () => {
  const s=setup(), remembered=[]; s.relay.setDestinationStartedListener(p=>remembered.push(p));
  assert.equal(s.relay.startTo({...place,name:''}),false);
  s.relay.testRoute(); s.initOk(); s.engine.plans.at(-1).obs.onIndependentCalculateSuccess(group());
  s.relay.testRouteEmulator(); s.engine.plans.at(-1).obs.onIndependentCalculateSuccess(group());
  s.relay.startTo(place,true); await flush(); s.engine.plans.at(-1).obs.onIndependentCalculateSuccess(group());
  s.relay.startTo(place); await flush();
  s.engine.plans.at(-1).obs.onIndependentCalculateFail({getErrorCode:()=>6});
  s.relay.startTo(place); await flush(); s.engine.failStart=true;
  s.engine.plans.at(-1).obs.onIndependentCalculateSuccess(group());
  s.relay.startTo(place); await flush();
  const cancelled=s.engine.plans.at(-1).obs; s.relay.stop(); cancelled.onIndependentCalculateSuccess(group());
  s.relay.startTo(place); await flush();
  const timeout=s.engine.plans.at(-1).obs; [...s.timers.values()][0](); timeout.onIndependentCalculateSuccess(group());
  assert.deepEqual(remembered,[]);
});

test('a session replaced inside startNaviWithPath cannot record its candidate or cancel its replacement', async () => {
  for (const outcome of ['accepted','denied','exception']) {
    const s=setup(), remembered=[], next={...place,id:'B009',name:'新目的地'};
    s.relay.setDestinationStartedListener(p=>remembered.push(p));
    s.relay.startTo(place); s.initOk(); await flush();
    const old=s.engine.plans[0].obs;
    const originalStart=s.engine.startNaviWithPath;
    s.engine.startNaviWithPath=()=>{
      s.engine.startNaviWithPath=originalStart;
      s.relay.startTo(next);
      if(outcome==='exception') throw new Error('old session');
      return outcome==='accepted';
    };
    old.onIndependentCalculateSuccess(group()); await flush();
    old.onIndependentCalculateSuccess(group());
    assert.equal(s.relay.isRunning(),false); assert.equal(s.failures(),0); assert.deepEqual(remembered,[]);
    s.engine.plans.at(-1).obs.onIndependentCalculateSuccess(group());
    assert.deepEqual(remembered,[next]);
  }
});

test('route failures, missing GPS fix and permission failure unwind the real tracking session', async () => {
  const s = setup(); s.relay.startTo(place); s.initOk(); await flush();
  s.engine.plans[0].obs.onIndependentCalculateFail({ getErrorCode: () => 6 });
  assert.equal(s.failures(), 1); assert.match(s.messages.at(-1), /终点.*6/);
  s.setFix(() => Promise.reject(new Error('location disabled'))); s.relay.startTo(place); await flush();
  assert.equal(s.failures(), 2); assert.match(s.messages.at(-1), /起点/);
  s.setFix(() => Promise.resolve({ latitude: 23, longitude: 113, timeStamp: Date.now() - 60000 }));
  s.relay.startTo(place); await flush(); assert.equal(s.failures(), 3);
  assert.equal(s.engine.plans.length, 1);
});

test('failed or timed-out initialization releases SDK; retry works and disposed callbacks are ignored', async () => {
  const s = setup(); s.relay.startTo(place); const stale = s.engine.listeners[0];
  stale.onInitNaviFailure(); assert.equal(s.engine.releases, 1); assert.equal(s.failures(), 1);
  s.relay.startTo(place); stale.onInitNaviSuccess(); await flush(); assert.equal(s.engine.plans.length, 0);
  const overdue = [...s.timers.values()][0]; overdue();
  assert.equal(s.engine.releases, 2); assert.equal(s.failures(), 2);
  s.relay.startTo(place); s.initOk(); await flush(); const pending = s.engine.plans[0].obs;
  s.relay.dispose(); const discarded = group(); pending.onIndependentCalculateSuccess(discarded);
  assert.equal(discarded.destroyed, 1); assert.equal(s.engine.starts.length, 0);
});

const testShape = [
  { latitude: 21.91, longitude: 112.81 }, { latitude: 21.97, longitude: 112.83 },
  { latitude: 21.97, longitude: 112.83 }, { latitude: 22, longitude: 113 },
];
const coordinates = path => Array.from(path, p => [p.latitude, p.longitude]);

test('selected-place simulation plans with the actual origin and selected destination and publishes the chosen SDK shape', async () => {
  const s = setup();
  const shapes = [], positions = [], guidance = [];
  s.relay.setRouteMapListener(points => shapes.push(coordinates(points)));
  s.relay.setMapPositionListener((p, bearing) => positions.push(p ? [p.latitude, p.longitude, bearing] : null));
  s.relay.setMapGuidanceListener(summary => guidance.push(summary));
  assert.equal(s.relay.startTo(place, true), true);
  s.initOk(); await flush();
  const { from, to, obs } = s.engine.plans[0];
  assert.deepEqual([from.coordinate.latitude, from.coordinate.longitude], [21.91, 112.81]);
  assert.equal(to.id, place.id);
  const result = group({ getCoordList: () => testShape });
  obs.onIndependentCalculateSuccess(result);
  assert.equal(s.engine.starts[0].type, 1); assert.equal(s.engine.starts[0].group, result);
  assert.deepEqual(shapes.at(-1), [[21.91, 112.81], [21.97, 112.83], [22, 113]]);
  const listener = s.engine.listeners.find(l => l.onLocationChange);
  listener.onLocationChange({ coord: testShape[1], bearing: 387, speed: 32 });
  assert.deepEqual(positions.at(-1), [21.97, 112.83, 27]);
  assert.equal(s.relay.curLat, 0); // Simulated movement must not enter the real cruise/camera position state.
  listener.onNaviInfoUpdate({ mRouteRemainDis: 1200, mRouteRemainTime: 61, mSegRemainDis: 90, mCurRoadName: null, mNextRoadName: '测试路' });
  assert.match(guidance.at(-1), /90 米后进入测试路.*剩余 1\.2 公里.*2 分钟/);
  assert.match(s.messages.at(-1), /^模拟导航中 /);
  let cached;
  s.relay.setRouteMapListener(p => { cached = coordinates(p); });
  assert.deepEqual(cached, shapes.at(-1));
  dispatch(s.engine, 'onEndEmulatorNavi');
  assert.deepEqual(cached, []); assert.equal(positions.at(-1), null); assert.equal(guidance.at(-1), '');
  assert.equal(s.relay.isRunning(), false); assert.equal(result.destroyed, 1);
});

test('real route replan uses live main path shape, validates current positions, and clears overlays at arrival', async () => {
  const s = setup(); let shape, marker;
  s.relay.setRouteMapListener(p => { shape = coordinates(p); });
  s.relay.setMapPositionListener(p => { marker = p ? [p.latitude, p.longitude] : null; });
  s.relay.startTo(place); s.initOk(); await flush();
  s.engine.plans[0].obs.onIndependentCalculateSuccess(group({ getCoordList: () => testShape }));
  const listener = s.engine.listeners.find(x => x.onCalculateRouteSuccess);
  s.engine.activePath = { getCoordList: () => null, getSteps: () => [{ getCoords: () => testShape.slice(1) }] };
  listener.onCalculateRouteSuccess();
  assert.deepEqual(shape, [[21.97, 112.83], [22, 113]]);
  listener.onLocationChange({ coord: testShape[1], bearing: 45, speed: 10, accuracy: 12, time: Date.now() - 15000, locationType: 0 });
  assert.equal(marker, null);
  listener.onLocationChange({ coord: testShape[1], bearing: 45, speed: 10, accuracy: 12, time: Date.now()-10, locationType: 0 });
  assert.deepEqual(marker, [21.97,112.83]);
  dispatch(s.engine, 'onEndEmulatorNavi'); assert.equal(s.relay.isRunning(), true);
  dispatch(s.engine, 'onArriveDestination');
  assert.deepEqual(shape, []); assert.equal(marker, null); assert.equal(s.relay.isRunning(), false);
  listener.onCalculateRouteSuccess(); assert.deepEqual(shape, []);
});

test('cancelling while selected-place simulation locates never falls back to a fixed or previous route', async () => {
  const s = setup(); let fix;
  s.setFix(() => new Promise(resolve => { fix = resolve; }));
  s.relay.startTo(place, true); s.initOk(); s.relay.stop();
  fix({ latitude: 25, longitude: 115, timeStamp: Date.now() }); await flush();
  assert.equal(s.engine.plans.length, 0);
  s.setFix(() => Promise.reject(new Error('Indoor location failed')));
  s.relay.startTo(place, true); await flush();
  assert.match(s.messages.at(-1), /未取得当前起点/); assert.equal(s.engine.plans.length, 0);
});

function driveInfo(distance) {
  return { mRouteRemainDis: distance, mRouteRemainTime: 60, mSegRemainDis: 200, mIcon: 5,
    mCurRoadName: 'PRIVATE_ROAD', mNextRoadName: 'PRIVATE_NEXT_ROAD', routeRemainLightCount: 2 };
}

test('a quiet simulator public stream can use new main-route observations; duplicates and old sessions cannot send', async () => {
  const s = setup();
  s.relay.testRouteEmulator(); s.initOk();
  s.engine.plans[0].obs.onIndependentCalculateSuccess(group());
  const main = s.engine.listeners.find(x => x.onInnerNaviInfoUpdate);
  const listener = s.engine.listeners.find(x => x.onNaviInfoUpdate);
  const active = () => s.models.filter(m => m.navActive && !m.arrived);
  main.onInnerNaviInfoUpdate(null);
  main.onInnerNaviInfoUpdate(driveInfo(-1));
  main.onInnerNaviInfoUpdate({ ...driveInfo(0), mRouteRemainTime: 0 });
  assert.equal(active().length, 0);
  main.onInnerNaviInfoUpdate(driveInfo(750));
  s.time(10600); listener.onNaviInfoUpdate(driveInfo(750));
  assert.equal(active().length, 1, 'the delayed public twin must not duplicate the main-route cue');
  s.time(11300); listener.onNaviInfoUpdate(driveInfo(700));
  s.time(12000); main.onInnerNaviInfoUpdate(driveInfo(695));
  assert.equal(active().length, 2, 'regular public updates remain authoritative');
  s.time(14400); main.onInnerNaviInfoUpdate(driveInfo(600));
  s.time(16500); main.onInnerNaviInfoUpdate(driveInfo(600));
  assert.deepEqual(active().map(m => m.remainMeters), [750, 700, 600]);
  s.relay.stop();
  assert.ok(!s.engine.listeners.includes(main));
  s.relay.startTo(place); await flush();
  s.engine.plans[1].obs.onIndependentCalculateSuccess(group());
  main.onInnerNaviInfoUpdate(driveInfo(500));
  main.onStopNavi();
  assert.equal(active().length, 3);
  assert.ok(s.relay.isRunning());
});

test('health sampling distinguishes real distance progress from repeated callbacks, and does not generate BLE frames', () => {
  const s = setup();
  s.relay.testRouteEmulator(); s.initOk();
  s.engine.plans[0].obs.onIndependentCalculateSuccess(group());
  const listener = s.engine.listeners.find(x => x.onNaviInfoUpdate);
  listener.onLocationChange({ coord: testShape[0], bearing: 45, speed: 28 });
  listener.onNaviInfoUpdate(driveInfo(850));
  s.time(11200); listener.onNaviInfoUpdate(driveInfo(850));
  s.time(12400); listener.onNaviInfoUpdate(driveInfo(792));
  const count = s.models.length;
  for (let time = 13000; time <= 30000; time += 1000) {
    s.time(time); s.relay.reportNavigationHealth();
  }
  assert.equal(s.models.length, count);
  assert.equal(s.healthLog.filter(x => x.args[0] === 'sample').length, 2);
  const last = s.healthLog.at(-1);
  assert.equal(last.tag, 'NavRun');
  const [event, mode, session, ordinary, inner, pos, submitted, changes, guidanceAge, posAge] = last.args;
  assert.deepEqual([event,mode,ordinary,inner,pos,submitted,changes,guidanceAge,posAge],
    ['sample','simulation',3,0,1,3,1,17600,20000]);
  assert.ok(session >= 1);
  assert.doesNotMatch(JSON.stringify(s.healthLog), /PRIVATE_ROAD|PRIVATE_NEXT_ROAD/);
  dispatch(s.engine, 'onArriveDestination');
  assert.equal(s.healthLog.at(-1).args[0], 'arrive');
  assert.ok(!s.engine.listeners.some(x => x.onInnerNaviInfoUpdate));
  s.time(60000); s.relay.reportNavigationHealth();
  assert.equal(s.healthLog.at(-1).args[0], 'arrive');
  s.relay.testRouteEmulator();
  s.engine.plans[1].obs.onIndependentCalculateFail({ getErrorCode: () => 6 });
  assert.equal(s.healthLog.at(-1).args[0], 'failed');
  assert.equal(s.healthLog.at(-1).args[6], 0, 'the next run has independent counts');
});

test('a newly submitted navigation cue never extends the speed lifetime or reuses invalid GPS speed', async () => {
  const s = setup(); s.relay.startTo(place); s.initOk(); await flush();
  s.engine.plans[0].obs.onIndependentCalculateSuccess(group());
  const listener = s.engine.listeners.find(x => x.onLocationChange);
  listener.onLocationChange({ coord: testShape[0], bearing: 45, speed: 27, time: Date.now(), locationType: 0, accuracy: 9 });
  listener.onNaviInfoUpdate(driveInfo(1000)); assert.equal(s.models.at(-1).speed, 27);
  s.time(14000);
  listener.onLocationChange({ coord: testShape[0], bearing: 45, speed: 46, time: Date.now()-60000, locationType: 0, accuracy: 9 });
  listener.onNaviInfoUpdate(driveInfo(900)); assert.equal(s.models.at(-1).speed, -1);
  dispatch(s.engine, 'onArriveDestination');
  assert.equal(s.healthLog.at(-1).args[5], 1, 'old GPS positions must not advance the valid observation counter');
});


test('GPS arrival and natural simulation completion each publish one stable terminal event and release their path', async () => {
  for (const simulate of [false, true]) {
    const s = setup();
    s.relay.startTo(place, simulate); s.initOk(); await flush();
    const path = group();
    s.engine.plans[0].obs.onIndependentCalculateSuccess(path);
    const old = s.engine.listeners.at(-1);
    const start = s.models.length;
    dispatch(s.engine, simulate ? 'onEndEmulatorNavi' : 'onArriveDestination');
    old.onArriveDestination();
    old.onEndEmulatorNavi();
    s.relay.stop();
    const terminal = s.models.slice(start);
    assert.equal(terminal.length, 1, 'idle teardown must not displace the queued arrival');
    assert.equal(terminal[0].arrived, true);
    assert.ok(!terminal[0].navActive && !terminal[0].navigationEnded);
    assert.ok(terminal[0].arrivalEventMs > 0);
    assert.equal(path.destroyed, 1);
    s.relay.startTo(place, true); await flush();
    s.engine.plans[1].obs.onIndependentCalculateSuccess(group());
    old.onEndEmulatorNavi();
    assert.equal(s.relay.isRunning(), true, 'old route terminal callback ignored');
    dispatch(s.engine, 'onArriveDestination');
    assert.ok(s.models.at(-1).arrivalEventMs > terminal[0].arrivalEventMs);
  }
});

test('manual stop marks only a running destination session and never announces arrival', async () => {
  const s = setup();
  s.relay.startTo(place, true); s.initOk(); await flush();
  s.engine.plans[0].obs.onIndependentCalculateSuccess(group());
  const old = s.engine.listeners.at(-1);
  s.relay.stop('user_end');
  assert.equal(s.models.at(-1).navigationEnded, true);
  assert.ok(!s.models.at(-1).arrived);
  const count = s.models.length;
  old.onEndEmulatorNavi(); s.relay.stop('user_end');
  assert.equal(s.models.length, count);
});
