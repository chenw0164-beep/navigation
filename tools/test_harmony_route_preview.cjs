// Regression tests for destination distance, live traffic, candidate route preview, and map traffic overlays.
const { test } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const { stripTypeScriptTypes } = require('node:module');

const etsRoot = path.resolve(__dirname, '../harmony/entry/src/main/ets');
const sdkSource = fs.readFileSync(path.join(etsRoot, 'navi/SdkRelay.ets'), 'utf8')
  .replace(/^import [\s\S]*?;\r?\n/gm, '')
  .replace(/^export /gm, '');
const mapRaw = fs.readFileSync(path.join(etsRoot, 'navi/NavigationRoadMap.ets'), 'utf8');
const mapBody = mapRaw.slice(0, mapRaw.indexOf('  build() {'))
  .replace(/^import [\s\S]*?;\r?\n/gm, '')
  .replace(/@Component\s+export struct /, 'class ')
  .replace(/^export class /gm, 'class ')
  .replace(/@Prop @Watch\('[^']+'\) /g, '')
  .replace(/@(State|Prop) /g, '') + '\n}';
const indexSource = fs.readFileSync(path.join(etsRoot, 'pages/Index.ets'), 'utf8');

const flush = () => new Promise(resolve => setImmediate(resolve));

class List extends Array {
  add(v) { this.push(v); }
}

class Point {
  constructor(lat, lon) { this.latitude = lat; this.longitude = lon; }
  getLatitude() { return this.latitude; }
  getLongitude() { return this.longitude; }
}

function setupSdk() {
  const engine = {
    plans: [], starts: [], listeners: [], releases: 0, failSubmit: false, failStart: false,
    addAMapNaviListener(listener) { this.listeners.push(listener); },
    removeAMapNaviListener(listener) { this.listeners = this.listeners.filter(item => item !== listener); },
    setIsUseInnerVoice() {}, stopNavi() {}, stopAimlessMode() {},
    removeAimlessModeListener() {}, setCarInfo() {},
    activePath: null, getNaviPath() { return this.activePath; },
    independentCalculateRoute(from, to, via, strategy, transport, obs) {
      this.plans.push({ from, to, obs, strategy, transport });
      return !this.failSubmit;
    },
    startNaviWithPath(type, group) { this.starts.push({ type, group }); return !this.failStart; },
  };
  let fix = () => Promise.resolve({ latitude: 23.0200, longitude: 113.7500, timeStamp: Date.now() });
  let clock = 0;
  let mono = 10000;
  const timers = new Map();
  class Converter {
    from() { return this; }
    coord(point) { this.point = point; return this; }
    convert() { return new Point(this.point.latitude, this.point.longitude); }
  }
  class Poi {
    constructor(name, coordinate, id) { this.name = name; this.coordinate = coordinate; this.id = id; }
  }
  const ctx = vm.createContext({
    console: { info() {}, error() {}, warn() {} },
    hilog: { info() {}, warn() {}, error() {} },
    setTimeout(fn) { const id = ++clock; timers.set(id, fn); return id; },
    clearTimeout(id) { timers.delete(id); },
    LaneAction: {}, AMapPrivacyAgreeStatus: {}, AMapPrivacyInfoStatus: {}, AMapPrivacyShowStatus: {},
    AppInfo: { setApiKey() {} }, initializeDestinationSearch() {},
    NaviSetting: { updatePrivacyShow() {}, updatePrivacyAgree() {} },
    AMapNaviFactory: { getAMapNaviInstance: () => engine, destroyAMapNaviInstance: () => { engine.releases++; } },
    AMapCarInfo: class { setCarType() {} setRestriction() {} },
    NaviModel: class {}, NaviType: { GPS: 0, EMULATOR: 1 }, NaviLatLng: Point, NaviPoi: Poi,
    monotonicMs: () => mono, etaFrom: () => '',
    DPoint: Point, CoordinateConverter: Converter, CoordType: { GPS: 6 },
    TransportType: { Drive: 1 },
    PathPlanningStrategy: { DRIVING_MULTIPLE_ROUTES_DEFAULT: 10, MOTOR_MULTIPLE_DEFAULT: 10, MOTOR_MULTIPLE_AVOID_HIGHWAY: 12 },
    PathPlanningErrCode: { ERROR_CONNECTION: 2, ERROR_ENDPOINT: 6 },
    geoLocationManager: {
      isLocationEnabled: () => true,
      LocatingPriority: { PRIORITY_ACCURACY: 1, PRIORITY_LOCATING_SPEED: 2 },
      getLastLocation: () => { throw new Error('no cached'); },
      getCurrentLocation: () => fix()
    },
  });
  vm.runInContext(stripTypeScriptTypes(sdkSource, { mode: 'transform' }), ctx);
  const exports = vm.runInContext(`({
    SdkRelay, haversineMeters, formatBriefDistance, formatDuration,
    normalizeTrafficStatus, trafficStatusColorHex, summarizeRouteTraffic,
    encodeRouteTrafficBar, buildRouteTrafficSegments
  })`, ctx);
  const models = [];
  const relay = new exports.SdkRelay({ getApplicationContext() { return this; } }, { push(m) { models.push(m); } });
  const previews = [];
  const activeSegments = [];
  const states = [];
  relay.setRoutePreviewListener(state => previews.push(state));
  relay.setRouteSegmentsListener(segs => activeSegments.push(segs));
  relay.setStateListener(s => states.push(s));
  return {
    ...exports, engine, relay, models, previews, activeSegments, states, timers,
    initOk: () => engine.listeners.findLast(l => l.onInitNaviSuccess).onInitNaviSuccess(),
    setFix(fn) { fix = fn; }
  };
}

function makePath({ label, length, time, lights = 5, toll = 0, coords = [], trafficStatuses = null, steps = null }) {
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
    getSteps: () => steps ? List.from(steps.map(links => ({
      getLinks: () => List.from(links.map(lk => ({
        getTrafficStatus: () => lk.status,
        getTrafficFineStatus: () => lk.fine ?? 0,
        getLength: () => lk.length,
        getCoords: () => List.from(lk.coords.map(([la, lo]) => new Point(la, lo)))
      }))),
      getCoords: () => null
    }))) : null,
  };
}

function makeGroup(paths, { acceptBaseId = true, mainIndex = 0 } = {}) {
  const g = {
    destroyed: 0,
    selectedCalls: [],
    selectedIdx: mainIndex,
    getPathCount: () => paths.length,
    getPath: i => paths[i] ?? null,
    getMainPath: () => paths[g.selectedIdx] ?? paths[0] ?? null,
    getMainPathIndex: () => g.selectedIdx,
    selectRouteWithIndex(id) {
      this.selectedCalls.push(id);
      if (id >= 12) {
        if (!acceptBaseId) return false;
        const idx = id - 12;
        if (idx >= 0 && idx < paths.length) { this.selectedIdx = idx; return true; }
        return false;
      }
      if (id >= 0 && id < paths.length) { this.selectedIdx = id; return true; }
      return false;
    },
    destroy() { this.destroyed++; }
  };
  return g;
}

function setupMap() {
  const calls = [];
  const trafficCalls = [];
  const map = {
    setOnMapLoadedListener(fn) { this.loaded = fn; },
    setOnMapTouchListener(fn) { this.touch = fn; },
    getUiSettings: () => undefined,
    setPointToCenter() {},
    setMapType() {},
    setTrafficEnabled(v) { trafficCalls.push(v); this.trafficOn = v; },
    moveCamera(camera) { this.camera = camera; calls.push(['camera', camera]); },
    getCameraPosition() { return this.camera; },
    addPolyline(opts) {
      const line = { points: opts.points, width: opts.width, color: opts.color, zIndex: opts.zIndex,
        removed: false, remove() { this.removed = true; }, setPoints(pts) { this.points = pts.points; } };
      calls.push(['line', line]);
      return line;
    },
    addMarker(opts) {
      const marker = { point: opts.point, remove() { this.removed = true; }, setToTop() {},
        setPosition(p) { this.point = p; }, setRotateAngle() {}, setFlat() {} };
      calls.push(['marker', marker]);
      return marker;
    },
  };
  class LatLng { constructor(latitude, longitude) { this.latitude = latitude; this.longitude = longitude; } }
  class CameraPosition { constructor(target, zoom, tilt, bearing) { Object.assign(this, { target, zoom, tilt, bearing }); } }
  class ArrayList { points = []; add(p) { this.points.push(p); } get length() { return this.points.length; } }
  class PolylineOptions {
    addAll(list) { this.points = list.points; return this; }
    setWidth(v) { this.width = v; return this; }
    setColor(c) { this.color = c; return this; }
    setZIndex(z) { this.zIndex = z; return this; }
  }
  class MarkerOptions {
    setPosition(p) { this.point = p; return this; }
    setTitle() { return this; }
    setZIndex() { return this; }
    setIcon() { return this; }
    setAnchor() { return this; }
    setFlat() { return this; }
  }
  const manager = { registerMapViewCreatedCallback(fn) { this.callback = fn; }, unregisterMapViewCreatedCallback() {} };
  const ctx = vm.createContext({
    ArrayList, LatLng, CameraPosition, PolylineOptions, MarkerOptions,
    window: { findWindow: () => ({ getWindowProperties: () => ({ windowRect: { width: 1260, height: 2844 } }) }) },
    getContext: () => ({ applicationInfo: { accessTokenId: 1 } }),
    initializeRoadMap() {},
    abilityAccessCtrl: { createAtManager: () => ({ checkAccessTokenSync: () => -1 }) },
    geoLocationManager: { isLocationEnabled: () => false },
    CoordType: { GPS: 0 }, DPoint: LatLng,
    CoordinateConverter: class { from() { return this; } coord() { return this; } convert() { return null; } },
    MapViewManager: { getInstance: () => manager },
    MapType: { MAP_TYPE_NORMAL: 1 },
    TouchType: { Down: 0, Move: 1, Up: 2, Cancel: 3 },
    monotonicMs: () => 100000,
    setTimeout: () => 1, clearTimeout() {},
    hilog: { info() {} },
    LatLngBounds: { builder: () => ({ points: [], include(p) { this.points.push(p); }, build() { return this.points; } }) },
    CameraUpdateFactory: { newLatLngBounds: b => ({ bounds: b }), newLatLngZoom: (p, z) => ({ p, z }), newLatLng: p => ({ p }), newCameraPosition: c => c },
    BitmapDescriptorFactory: { fromRawfilePathSync: () => ({ getWidth: () => 32, getHeight: () => 32 }) },
  });
  const page = vm.runInContext(stripTypeScriptTypes(mapBody) + '\nnew NavigationRoadMap()', ctx);
  page.getUIContext = () => ({ vp2px: vp => vp * 3, getWindowName: () => 'main', getComponentUtils: () => ({ getRectangleById: () => ({ size: { width: 1000, height: 1800 }, windowOffset: { x: 0, y: 0 } }) }) });
  page.aboutToAppear();
  const fakeView = { onCreate() {}, onResume() {}, onPause() {}, onDestroy() {}, getMapAsync(fn) { fn(map); } };
  manager.callback(fakeView, page.surfaceName);
  return { page, calls, trafficCalls, map };
}

test('distance, duration, and traffic summary helpers handle real ranges and bucket >24 slices', () => {
  const s = setupSdk();
  assert.equal(s.haversineMeters(0, 0, 23, 113), -1);
  assert.equal(s.haversineMeters(NaN, 113, 23, 113), -1);
  const d = s.haversineMeters(23.0200, 113.7500, 23.0290, 113.7500);
  assert.ok(d > 950 && d < 1050, `expected ~1000m, got ${d}`);
  assert.equal(s.formatBriefDistance(450), '450 米');
  assert.equal(s.formatBriefDistance(3250), '3.3 公里');
  assert.equal(s.formatBriefDistance(128400), '128 公里');
  assert.equal(s.formatDuration(45), '1 分钟');
  assert.equal(s.formatDuration(1380), '23 分钟');
  assert.equal(s.formatDuration(4500), '1 小时 15 分');
  assert.equal(s.formatDuration(7200), '2 小时');

  assert.equal(s.normalizeTrafficStatus(0, 220), 2);
  assert.equal(s.normalizeTrafficStatus(0, 310), 3);
  assert.equal(s.normalizeTrafficStatus(4, 0), 4);

  assert.equal(s.summarizeRouteTraffic([]).label, '路况未知');
  const smooth = s.summarizeRouteTraffic([{ status: 1, lengthMeters: 5000, ratio: 0 }]);
  assert.equal(smooth.label, '全线畅通');
  assert.equal(smooth.color, '#4ADE80');

  const jam = s.summarizeRouteTraffic([
    { status: 1, lengthMeters: 3000, ratio: 0 },
    { status: 2, lengthMeters: 400, ratio: 0 },
    { status: 3, lengthMeters: 1200, ratio: 0 },
  ]);
  assert.equal(jam.label, '拥堵 1.2 公里');
  assert.equal(jam.color, '#F87171');

  const veryJam = s.summarizeRouteTraffic([
    { status: 1, lengthMeters: 2000, ratio: 0 },
    { status: 4, lengthMeters: 600, ratio: 0 },
  ]);
  assert.equal(veryJam.label, '严重拥堵 600 米');

  const many = Array.from({ length: 40 }, (_, i) => ({ status: (i % 3) + 1, lengthMeters: 100, ratio: 0 }));
  const compressed = s.summarizeRouteTraffic(many);
  assert.ok(compressed.slices.length <= 24);
  const ratioSum = compressed.slices.reduce((acc, sl) => acc + sl.ratio, 0);
  assert.ok(Math.abs(ratioSum - 1) < 0.02);

  const pts = [new Point(23.0, 113.0), new Point(23.01, 113.0), new Point(23.02, 113.0), new Point(23.03, 113.0)];
  const segs = s.buildRouteTrafficSegments(pts, [
    { status: 1, lengthMeters: 1000, ratio: 0 },
    { status: 3, lengthMeters: 2000, ratio: 0 },
  ]);
  assert.equal(segs.length, 2);
  assert.equal(segs[0].status, 1);
  assert.equal(segs[1].status, 3);
  assert.ok(segs[0].points.length >= 2 && segs[1].points.length >= 2);
});

test('SdkRelay previewTo extracts up to 3 routes, switches selection, and hands off ownership to startPreviewedRoute', async () => {
  const s = setupSdk();
  const dest = { id: 'B0TEST99', name: '东莞南站', address: '塘厦镇', latitude: 22.8100, longitude: 114.0800 };

  // Cold init: previewTo waits for onInitNaviSuccess before requesting route.
  assert.equal(s.relay.previewTo(dest), true);
  assert.equal(s.engine.plans.length, 0);
  assert.equal(s.previews.at(-1).status, 'loading');

  s.initOk();
  await flush();
  assert.equal(s.engine.plans.length, 1);
  assert.ok(s.relay.getLastKnownOrigin() !== null);

  const p0 = makePath({
    label: '推荐,高速优先', length: 18500, time: 1320, lights: 8, toll: 12,
    coords: [[23.02, 113.75], [22.95, 113.85], [22.81, 114.08]],
    steps: [[
      { status: 1, length: 12000, coords: [[23.02, 113.75], [22.95, 113.85]] },
      { status: 2, length: 6500, coords: [[22.95, 113.85], [22.81, 114.08]] },
    ]],
  });
  const p1 = makePath({
    label: '躲避拥堵', length: 21200, time: 1500, lights: 11, toll: 0,
    coords: [[23.02, 113.75], [22.92, 113.90], [22.81, 114.08]],
    trafficStatuses: [{ status: 1, length: 21200 }],
  });
  const p2 = makePath({
    label: '', length: 16800, time: 1680, lights: 16, toll: 0,
    coords: [[23.02, 113.75], [22.90, 113.82], [22.81, 114.08]],
    trafficStatuses: [{ status: 1, length: 12000 }, { status: 3, length: 4800 }],
  });
  const p3 = makePath({ label: '第四条忽略', length: 25000, time: 2000, coords: [[23.02, 113.75], [22.81, 114.08]] });

  const grp = makeGroup([p0, p1, p2, p3], { acceptBaseId: false });
  s.engine.plans[0].obs.onIndependentCalculateSuccess(grp);

  const ready = s.previews.at(-1);
  assert.equal(ready.status, 'ready');
  assert.equal(ready.candidates.length, 3);
  assert.equal(ready.candidates[0].label, '推荐');
  assert.equal(ready.candidates[0].distanceText, '18.5 公里');
  assert.equal(ready.candidates[0].durationText, '22 分钟');
  assert.equal(ready.candidates[0].lightCount, 8);
  assert.equal(ready.candidates[0].tollCost, 12);
  assert.equal(ready.candidates[0].traffic.label, '缓行 6.5 公里');
  assert.equal(ready.candidates[0].segments.length, 2);
  assert.equal(ready.candidates[1].traffic.label, '全线畅通');
  assert.equal(ready.candidates[2].label, '备选方案 3');
  assert.equal(ready.candidates[2].traffic.label, '拥堵 4.8 公里');
  assert.equal(s.relay.hasReadyPreviewFor(dest), true);

  // Switch to candidate #2 (fallback from routeId=13 to index=1 when acceptBaseId is false)
  assert.equal(s.relay.selectPreviewRoute(1), true);
  assert.deepEqual(grp.selectedCalls, [13, 1]);
  assert.equal(s.previews.at(-1).selectedIndex, 1);

  // Changing route profile invalidates hasReadyPreviewFor
  s.relay.setRouteProfile('motor');
  assert.equal(s.relay.hasReadyPreviewFor(dest), false);
  s.relay.setRouteProfile('drive');
  assert.equal(s.relay.hasReadyPreviewFor(dest), true);

  // Launch directly from preview without triggering a second independentCalculateRoute
  assert.equal(s.relay.startPreviewedRoute(false), true);
  assert.equal(s.engine.plans.length, 1);
  assert.equal(s.engine.starts.length, 1);
  assert.equal(s.engine.starts[0].group, grp);
  assert.equal(grp.destroyed, 0, 'handoff must not destroy active route group');
  assert.equal(s.previews.at(-1).status, 'idle');
  assert.ok(s.activeSegments.at(-1).length >= 1, 'active navigation emits traffic-colored segments');

  // Stop navigation destroys the active group cleanly
  s.relay.stop('user_end');
  assert.equal(grp.destroyed, 1);
});

test('stale preview callbacks are destroyed when preview is cleared or superseded', async () => {
  const s = setupSdk();
  const destA = { id: 'A1', name: '地点A', address: '', latitude: 23.03, longitude: 113.76 };
  const destB = { id: 'B2', name: '地点B', address: '', latitude: 23.05, longitude: 113.79 };

  s.relay.previewTo(destA);
  s.initOk();
  await flush();
  assert.equal(s.engine.plans.length, 1);

  s.relay.previewTo(destB);
  await flush();
  assert.equal(s.engine.plans.length, 2);

  const staleGroup = makeGroup([makePath({ label: '旧方案', length: 2000, time: 180, coords: [[23.02, 113.75], [23.03, 113.76]] })]);
  s.engine.plans[0].obs.onIndependentCalculateSuccess(staleGroup);
  assert.equal(staleGroup.destroyed, 1);
  assert.equal(s.previews.at(-1).status, 'loading');

  const freshGroup = makeGroup([makePath({ label: '新方案', length: 3500, time: 300, coords: [[23.02, 113.75], [23.05, 113.79]] })]);
  s.engine.plans[1].obs.onIndependentCalculateSuccess(freshGroup);
  assert.equal(freshGroup.destroyed, 0);
  assert.equal(s.previews.at(-1).status, 'ready');
  assert.equal(s.previews.at(-1).candidates[0].label, '新方案');

  s.relay.clearRoutePreview(true);
  assert.equal(freshGroup.destroyed, 1);
  assert.equal(s.previews.at(-1).status, 'idle');
});

test('NavigationRoadMap enables live traffic layer and draws multi-route + traffic-colored polylines', () => {
  const f = setupMap();
  assert.deepEqual(f.trafficCalls, [true]);

  f.page.toggleTraffic();
  assert.deepEqual(f.trafficCalls, [true, false]);
  f.page.toggleTraffic();
  assert.deepEqual(f.trafficCalls, [true, false, true]);

  const cand0 = {
    index: 0, routeId: 12, label: '推荐', distanceMeters: 5000, distanceText: '5.0 公里',
    durationSeconds: 600, durationText: '10 分钟', lightCount: 4, tollCost: 0,
    traffic: { label: '缓行 1.0 公里', color: '#FBBF24', slices: [] },
    points: [new Point(23.0, 113.7), new Point(23.01, 113.71), new Point(23.02, 113.72)],
    segments: [
      { status: 1, points: [new Point(23.0, 113.7), new Point(23.01, 113.71)] },
      { status: 2, points: [new Point(23.01, 113.71), new Point(23.02, 113.72)] },
    ]
  };
  const cand1 = {
    index: 1, routeId: 13, label: '备选方案 2', distanceMeters: 6200, distanceText: '6.2 公里',
    durationSeconds: 720, durationText: '12 分钟', lightCount: 6, tollCost: 0,
    traffic: { label: '全线畅通', color: '#4ADE80', slices: [] },
    points: [new Point(23.0, 113.7), new Point(23.015, 113.705), new Point(23.02, 113.72)],
    segments: [
      { status: 1, points: [new Point(23.0, 113.7), new Point(23.015, 113.705), new Point(23.02, 113.72)] },
    ]
  };

  f.page.candidateRoutes = [cand0, cand1];
  f.page.selectedRouteIndex = 0;
  f.page.onCandidateRoutesChange();

  const firstLines = f.calls.filter(c => c[0] === 'line').map(c => c[1]);
  assert.equal(firstLines.length, 3, '1 unselected candidate polyline + 2 selected traffic segments');
  assert.equal(firstLines[0].color, 0x995A78A0);
  assert.equal(firstLines[0].zIndex, 4);
  assert.equal(firstLines[1].color, 0xFF16A34A);
  assert.equal(firstLines[1].zIndex, 6);
  assert.equal(firstLines[2].color, 0xFFF59E0B);
  assert.equal(firstLines[2].zIndex, 6);

  // Switching selection removes previous overlay polylines and highlights candidate 1
  f.page.selectedRouteIndex = 1;
  f.page.onCandidateRoutesChange();
  assert.ok(firstLines.every(l => l.removed), 'previous overlay lines must be removed on route switch');
  const secondLines = f.calls.filter(c => c[0] === 'line').slice(3).map(c => c[1]);
  assert.equal(secondLines.length, 2, '1 unselected polyline + 1 selected green segment');
  assert.equal(secondLines[0].color, 0x995A78A0);
  assert.equal(secondLines[1].color, 0xFF16A34A);

  // Active navigation with traffic segments
  f.page.candidateRoutes = [];
  f.page.route = [new Point(23.0, 113.7), new Point(23.01, 113.71), new Point(23.02, 113.72)];
  f.page.activeRouteSegments = [
    { status: 1, points: [new Point(23.0, 113.7), new Point(23.01, 113.71)] },
    { status: 3, points: [new Point(23.01, 113.71), new Point(23.02, 113.72)] },
  ];
  f.page.onRouteSegmentsChange();
  const activeLines = f.calls.filter(c => c[0] === 'line').slice(5).map(c => c[1]);
  assert.equal(activeLines.length, 2);
  assert.equal(activeLines[0].color, 0xFF16A34A);
  assert.equal(activeLines[1].color, 0xFFEF4444);
});

test('Index.ets integrates search distance badge, routePreviewPanel, candidate switching, and preview handoff', async () => {
  assert.match(indexSource, /this\.placeDistanceText\(place\)/);
  assert.match(indexSource, /@Builder\s+routePreviewPanel\(\)/);
  assert.match(indexSource, /route\.durationText/);
  assert.match(indexSource, /route\.distanceText/);
  assert.match(indexSource, /route\.traffic\.label/);
  assert.match(indexSource, /route\.traffic\.slices/);
  assert.match(indexSource, /selectPreviewRoute\(index\)/);
  assert.match(indexSource, /startPreviewedRoute\(simulate\)/);
  assert.match(indexSource, /candidateRoutes:\s*this\.routePreviewCandidates/);
  assert.match(indexSource, /activeRouteSegments:\s*this\.mapRouteSegments/);

  // Simulate ArkUI @State wrapping selectedPlace in a Proxy: triggerDestinationPreview MUST still call sdk.previewTo!
  const startIdx = indexSource.indexOf('  private sameDestination(');
  const endIdx = indexSource.indexOf('  private selectedPreviewCandidate(', startIdx);
  assert.ok(startIdx > 0 && endIdx > startIdx);
  const snippet = stripTypeScriptTypes('class PreviewHost {\n' + indexSource.slice(startIdx, endIdx) + '\n}');
  const host = vm.runInContext(snippet + '\nnew PreviewHost()', vm.createContext({}));
  const rawPlace = { id: 'B0TESTPROXY', name: '东莞站', address: '石龙镇', latitude: 23.095, longitude: 113.845 };
  const previewCalls = [];
  Object.assign(host, {
    pageActive: true,
    routeMode: 'idle',
    previewRequestId: 0,
    routePreviewStatus: 'idle',
    routePreviewCandidates: [],
    routePreviewSelected: 0,
    routePreviewMessage: '',
    searchOrigin: new Point(22.91, 113.67),
    selectedPlace: new Proxy(rawPlace, {}),
    ensurePermission: async () => true,
    refreshSearchOrigin: () => {},
    sdk: {
      previewTo: (dest, origin) => { previewCalls.push({ dest, origin }); return true; },
      clearRoutePreview: () => {}
    }
  });
  assert.notEqual(host.selectedPlace, rawPlace, 'precondition: ArkUI @State Proxy differs by reference');
  await host.triggerDestinationPreview(rawPlace);
  assert.equal(previewCalls.length, 1, 'triggerDestinationPreview must proceed even when selectedPlace is an ArkUI Proxy');
  assert.equal(previewCalls[0].dest.name, '东莞站');
  assert.equal(previewCalls[0].origin.latitude, 22.91);
});

test('SdkRelay previewOrigin falls back to real GCJ-02 hintOrigin when indoor LocationKit times out', async () => {
  const s = setupSdk();
  s.setFix(() => Promise.reject(new Error('indoor timeout')));
  const dest = { id: 'B0INDOOR', name: '东莞站', address: '', latitude: 23.095, longitude: 113.845 };
  const hint = new Point(22.91, 113.67);
  assert.equal(s.relay.previewTo(dest, hint), true);
  s.initOk();
  await flush();
  await flush();
  assert.equal(s.engine.plans.length, 1, 'preview must use real hintOrigin instead of failing indoors');
  assert.equal(s.engine.plans[0].from.coordinate.latitude, 22.91);
});

test('receiver progress arc traffic bar encodes bottlenecks, fits FFE1 budget, refreshes live, and is wired in 1.75/1.85 firmware', async () => {
  const s = setupSdk();

  // 1) encodeRouteTrafficBar preserves slow/jam/severe bottlenecks and rejects all-unknown data
  assert.equal(s.encodeRouteTrafficBar([]), '');
  assert.equal(s.encodeRouteTrafficBar([{ status: 0, lengthMeters: 5000, ratio: 1 }]), '');
  const bar = s.encodeRouteTrafficBar([
    { status: 1, lengthMeters: 6000, ratio: 0 },
    { status: 2, lengthMeters: 6000, ratio: 0 },
    { status: 3, lengthMeters: 6000, ratio: 0 },
    { status: 4, lengthMeters: 6000, ratio: 0 },
  ], 24);
  assert.equal(bar, '111111222222333333444444');

  // A 300m jam inside a 1000m bucket (30% >= 25%) stays visible as jam ('3')
  const bottleneck = s.encodeRouteTrafficBar([
    { status: 1, lengthMeters: 700, ratio: 0 },
    { status: 3, lengthMeters: 300, ratio: 0 },
  ], 1);
  assert.equal(bottleneck, '3');

  // 2) NaviState buildSnapshot + enforceFrameBudget emit tbar cleanly and strip tbar in L1.5 before L2 heartbeat
  const naviStateSrc = fs.readFileSync(path.join(etsRoot, 'model/NaviState.ets'), 'utf8')
    .replace(/^import [\s\S]*?;\r?\n/gm, '').replace(/^export \{[\s\S]*?\};\r?\n/gm, '').replace(/^export /gm, '');
  const nsCtx = vm.createContext({ monotonicMs: () => 50000 });
  vm.runInContext(stripTypeScriptTypes(naviStateSrc, { mode: 'transform' }), nsCtx);
  const { NaviModel, buildSnapshot, enforceFrameBudget } = vm.runInContext('({ NaviModel, buildSnapshot, enforceFrameBudget })', nsCtx);

  const m = new NaviModel();
  m.navActive = true; m.amapConnected = true; m.remainMeters = 8000; m.totalMeters = 12000;
  m.trafficBar = '111122223333444411111111';
  const snap = JSON.parse(buildSnapshot(m));
  assert.equal(snap.tbar, '111122223333444411111111');
  assert.equal(m.clone().trafficBar, '111122223333444411111111');

  const mUnknown = new NaviModel();
  mUnknown.navActive = true; mUnknown.trafficBar = '00000000';
  assert.equal('tbar' in JSON.parse(buildSnapshot(mUnknown)), false, 'all-unknown tbar must be omitted');

  // Extreme payload where removing road/next_road/msg is still >500B, removing tbar brings it <=500B
  const huge = JSON.stringify({
    v: 2, nav_active: 1, road: '测试', next_road: '测试', msg: 'x',
    tbar: '111122223333444411111111',
    pad: 'a'.repeat(455)
  });
  const budgeted = JSON.parse(enforceFrameBudget(huge));
  assert.equal(budgeted.nav_active, 1, 'L1.5 must preserve nav_active by stripping tbar instead of dropping to heartbeat');
  assert.equal('tbar' in budgeted, false);

  // 3) SdkRelay populates m.trafficBar during navigation and refreshes on onTrafficStatusUpdate
  let activeTraffic = [{ status: 1, length: 6000 }, { status: 2, length: 6000 }];
  const livePath = {
    getAllLength: () => 12000,
    getCoordList: () => List.from([new Point(23.0, 113.7), new Point(23.1, 113.8)]),
    getTrafficStatuses: () => List.from(activeTraffic.map(t => ({
      getStatus: () => t.status, getTrafficFineStatus: () => 0, getLength: () => t.length
    }))),
    getSteps: () => null, getLightList: () => null, getAllCameras: () => null
  };
  s.engine.activePath = livePath;
  const grp = makeGroup([livePath]);
  const dest = { id: 'B0LIVE1', name: '东莞站', address: '', latitude: 23.1, longitude: 113.8 };
  s.relay.startTo(dest, false);
  s.initOk();
  await flush();
  s.engine.plans[0].obs.onIndependentCalculateSuccess(grp);
  s.relay.handleNaviInfo({ mIcon: 9, mRouteRemainDis: 10000, mRouteRemainTime: 600, mSegRemainDis: 300, mCurRoadName: '环莞快速', mNextRoadName: '松山湖大道' });
  assert.equal(s.models.at(-1).trafficBar, '111111111111222222222222');

  // Live traffic deteriorates to jam on second half -> onTrafficStatusUpdate refreshes tbar
  activeTraffic = [{ status: 1, length: 6000 }, { status: 3, length: 6000 }];
  s.engine.listeners.findLast(l => l.onTrafficStatusUpdate).onTrafficStatusUpdate();
  s.relay.handleNaviInfo({ mIcon: 9, mRouteRemainDis: 9000, mRouteRemainTime: 660, mSegRemainDis: 200, mCurRoadName: '环莞快速', mNextRoadName: '松山湖大道' });
  // Note: pushNaviInfo throttles at 400ms; call via direct monotonic clock or verify routeTrafficBar refreshed
  assert.equal(s.relay.routeTrafficBar, '111111111111333333333333');

  // 4) Both 1.75" and 1.85" firmware parse tbar, cache/reset it, and render traffic colors on top arc
  for (const fwDir of ['amapnavi175', 'amapnavi185']) {
    const fwRoot = path.resolve(__dirname, '..', fwDir);
    const ino = fs.readFileSync(path.join(fwRoot, fwDir + '.ino'), 'utf8');
    const hdr = fs.readFileSync(path.join(fwRoot, 'navi_data.h'), 'utf8');
    const ui = fs.readFileSync(path.join(fwRoot, 'ui_round.cpp'), 'utf8');
    assert.match(hdr, /NAVI_MAX_TRAFFIC_BAR\s*=\s*24/);
    assert.match(ino, /doc\.containsKey\("tbar"\)/);
    assert.match(ino, /g_routeTrafficN\s*=\s*0/);
    assert.match(ui, /trafficArcColor565/);
    assert.match(ui, /sampleTrafficArcColor/);
    assert.match(ui, /s_lastArcTrafficSig/);
  }
});
