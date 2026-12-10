// Exercise the production ArkUI map adapter with a recording map SDK.
const assert = require('node:assert/strict');
const { readFileSync } = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const test = require('node:test');
const { stripTypeScriptTypes } = require('node:module');

const source = readFileSync(path.join(__dirname, '../harmony/entry/src/main/ets/navi/NavigationRoadMap.ets'), 'utf8');
const body = source.slice(0, source.indexOf('  build() {')).replace(/^import [\s\S]*?;\r?\n/gm, '')
  .replace(/@Component\s+export struct /, 'class ').replace(/^export class /gm, 'class ').replace(/@Prop @Watch\('[^']+'\) /g, '')
  .replace(/@(State|Prop) /g, '') + '\n}';
const js = stripTypeScriptTypes(body) + '\nnew NavigationRoadMap()';

function fixture() {
  const calls = [];
  const timers = new Map();
  let now = 100000, nextTimer = 0;
  function advance(ms) {
    const end = now + ms;
    for (;;) {
      const next = [...timers].sort((a,b) => a[1].at - b[1].at)[0];
      if (!next || next[1].at > end) break;
      now = next[1].at; timers.delete(next[0]); next[1].fn();
    }
    now = end;
  }
  const geo = { granted: false, enabled: true, last: undefined, current: async () => undefined };
  const geometry = { size: { width: 1260, height: 2500 }, windowOffset: { x: 0, y: 120 } };
  const windowRect = { width: 1260, height: 2844 };
  const map = {
    setOnMapLoadedListener(fn) { this.loaded = fn; },
    setOnMapTouchListener(fn) { this.touch = fn; },
    getUiSettings: () => undefined,
    setPointToCenter(x, y) { this.anchor = [x, y]; calls.push(['anchor', this.anchor]); },
    setMapType() {},
    moveCamera(camera) { this.camera = camera; calls.push(['camera', camera]); },
    getCameraPosition() { return this.camera; },
    addPolyline(opts) {
      const line = { points: opts.points, width: opts.width, remove() { this.removed = true; }, setPoints(points) { this.points = points.points; } };
      calls.push(['line', line]); return line;
    },
    addMarker(opts) {
      const marker = { point: opts.point, opts, remove() { this.removed = true; }, setToTop() { this.top = true; },
        setPosition(p) { this.point = p; }, setRotateAngle(v) { this.angle = v; }, setFlat(v) { this.flat = v; } };
      calls.push(['marker', marker]); return marker;
    },
  };
  class LatLng { constructor(latitude, longitude) { this.latitude = latitude; this.longitude = longitude; } }
  class CameraPosition { constructor(target, zoom, tilt, bearing) { Object.assign(this, { target, zoom, tilt, bearing }); } }
  class ArrayList { points = []; add(p) { this.points.push(p); } get length() { return this.points.length; } }
  class PolylineOptions { addAll(list) { this.points = list.points; return this; }
    setWidth(v) { this.width = v; return this; } setColor() { return this; } setZIndex() { return this; } }
  class MarkerOptions { setPosition(p) { this.point = p; return this; } setTitle() { return this; }
    setZIndex(z) { this.z = z; return this; } setIcon(icon) { this.icon = icon; return this; }
    setAnchor(x, y) { this.anchor = [x, y]; return this; } setFlat() { return this; } }
  const manager = { registerMapViewCreatedCallback(fn) { this.callback = fn; },
    unregisterMapViewCreatedCallback(fn) { assert.equal(fn, this.callback); this.callback = null; } };
  const ctx = vm.createContext({ ArrayList, LatLng, CameraPosition, PolylineOptions, MarkerOptions,
    window: { findWindow: () => ({ getWindowProperties: () => ({ windowRect }) }) },
    getContext: () => ({ applicationInfo: { accessTokenId: 1 } }), initializeRoadMap() { calls.push(['initialize']); },
    abilityAccessCtrl: { createAtManager: () => ({ checkAccessTokenSync: () => geo.granted ? 0 : -1 }) },
    geoLocationManager: { isLocationEnabled: () => geo.enabled, getLastLocation: () => geo.last,
      LocatingPriority: { PRIORITY_LOCATING_SPEED: 1 }, getCurrentLocation: () => geo.current() },
    CoordType: { GPS: 0 }, DPoint: LatLng,
    CoordinateConverter: class { from() { return this; } coord(p) { this.point = p; return this; } convert() {
      return { getLatitude: () => this.point.latitude + 0.001, getLongitude: () => this.point.longitude + 0.002 };
    } },
    MapViewManager: { getInstance: () => manager }, MapType: { MAP_TYPE_NORMAL: 1 }, TouchType: { Down: 0, Move: 1, Up: 2, Cancel: 3 },
    Date: { now: () => now }, monotonicMs: () => now,
    setTimeout(fn, ms) { timers.set(++nextTimer, {at: now + ms, fn}); return nextTimer; },
    clearTimeout(id) { timers.delete(id); }, hilog: { info(_domain, tag, msg) { if (tag === 'RoadFollow') calls.push(['follow', msg, now]); } },
    LatLngBounds: { builder: () => ({ points: [], include(p) { this.points.push(p); }, build() { return this.points; } }) },
    CameraUpdateFactory: { newLatLngBounds: bounds => ({ bounds }), newLatLngZoom: (point, zoom) => ({ point, zoom }),
      newLatLng: point => ({ point }), newCameraPosition: camera => camera },
    BitmapDescriptorFactory: { fromRawfilePathSync: (_, name) => {
      const png = readFileSync(path.join(__dirname, '../harmony/entry/src/main/resources/rawfile', name));
      return { name, getWidth: () => png.readUInt32BE(16), getHeight: () => png.readUInt32BE(20) };
    } },
  });
  const page = vm.runInContext(js, ctx);
  page.getUIContext = () => ({ vp2px: vp => vp * 3.5, getWindowName: () => 'main',
    getComponentUtils: () => ({ getRectangleById: () => geometry }) });
  const views = [];
  function view() {
    const v = { onCreate() { this.created = true; }, onResume() {}, onPause() {}, onDestroy() { this.destroyed = true; },
      getMapAsync(f) { this.ready = f; } };
    views.push(v); return v;
  }
  return { page, calls, map, manager, view, geometry, windowRect, advance, geo, timers };
}

test('navigation tab initializes its base map without a destination, location permission or active navigation', () => {
  const { page, map, calls, manager, view } = fixture(); page.aboutToAppear();
  assert.equal(page.mapMounted, true); assert.equal(calls[0][0], 'initialize');
  const other = view(); manager.callback(other, 'another-map'); assert.equal(other.created, undefined);
  const v = view(); manager.callback(v, page.surfaceName); assert.equal(v.created, true);
  v.ready(map); assert.equal(page.note, ''); assert.equal(page.mapTimer, -1);
  assert.ok(!calls.some(([type]) => type === 'line' || type === 'marker'));
  page.aboutToDisappear(); assert.equal(manager.callback, null); assert.equal(v.destroyed, true);
  v.ready(map); assert.equal(page.map, undefined);
});

test('uses all SDK route points, updates existing vehicle, and does not recenter after a pan', () => {
  const { page, map, calls, manager, view } = fixture(); page.aboutToAppear();
  const v = view(); manager.callback(v, page.surfaceName); v.ready(map);
  page.route = [{latitude: 22.1, longitude: 113.1}, {latitude: 22.11, longitude: 113.15}, {latitude: 22.13, longitude: 113.2}];
  page.onRouteChange(); const line = calls.find(([kind]) => kind === 'line')[1];
  assert.deepEqual(Array.from(line.points, p => p.longitude), [113.1,113.15,113.2]);
  assert.equal(line.width, 31.5);
  page.guidePosition = page.route[0]; page.bearing = 74; page.onPositionChange();
  const vehicle = calls.find(([kind]) => kind === 'marker')[1]; assert.equal(vehicle.angle,-74);
  map.touch({type:1}); const cameraCount = calls.filter(([kind]) => kind === 'camera').length;
  page.guidePosition = page.route[1]; page.onPositionChange();
  assert.equal(vehicle.point.longitude,113.15); assert.equal(calls.filter(([kind]) => kind === 'camera').length,cameraCount);
  page.route=[]; page.guidePosition=null; page.onRouteChange(); page.onPositionChange();
  assert.equal(line.removed,true); assert.equal(vehicle.removed,true);
});

test('hidden tab defers overlays and renders the latest selected destination on resume', () => {
  const { page, map, calls, manager, view } = fixture(); page.aboutToAppear();
  const v = view(); manager.callback(v, page.surfaceName); v.ready(map);
  page.visible=false; page.onVisibilityChange();
  page.destination={name:'测试地点',latitude:21.2,longitude:112.2};page.onDestinationChange();
  assert.equal(calls.filter(([kind])=>kind==='marker').length,0);
  page.visible=true;page.onVisibilityChange();
  assert.equal(calls.filter(([kind])=>kind==='marker').length,1);
  assert.equal(page.endPoint.longitude,112.2);
  page.destination=null;page.onDestinationChange();assert.equal(page.endMarker,undefined);
});

test('panning survives duplicate geometry and tab eviction without any map-loaded callback', () => {
  const a = fixture(); a.page.aboutToAppear();
  const v = a.view(); a.manager.callback(v, a.page.surfaceName); v.ready(a.map);
  const route = [{latitude: 22, longitude: 113}, {latitude: 22.1, longitude: 113.2}];
  a.page.route = route; a.page.onRouteChange();
  a.map.touch({ type: 1 });
  const panned = { point: { latitude: 22.05, longitude: 113.05 }, zoom: 14 };
  a.map.moveCamera(panned);
  const count = a.calls.filter(([kind]) => kind === 'camera').length;
  a.page.route = route.map(p => ({ ...p })); a.page.onRouteChange();
  assert.equal(a.calls.filter(([kind]) => kind === 'camera').length, count);
  a.page.visible = false; a.page.onVisibilityChange(); a.page.aboutToDisappear();
  const b = fixture(); b.page.viewport = a.page.viewport; b.page.route = route;
  b.page.aboutToAppear();
  const v2 = b.view(); b.manager.callback(v2, b.page.surfaceName); v2.ready(b.map);
  assert.equal(b.page.note, '');
  assert.equal(b.page.following, false);
  assert.equal(b.map.camera, panned);
});

test('simulated turns rotate the real map while one upright car stays at the window center', async () => {
  const { page, map, manager, view, calls, geometry, windowRect } = fixture();
  page.aboutToAppear(); const v = view(); manager.callback(v, page.surfaceName); v.ready(map);
  page.simulation = true; page.onSimulationChange();
  for (const [i, heading] of [0, 89, 182, 270, 363].entries()) {
    page.guidePosition = { latitude: 22.8 + i / 100, longitude: 113.25 }; page.onPositionChange();
    page.bearing = heading; page.onBearingChange(); await Promise.resolve();
    assert.equal(map.camera.bearing, heading % 360); assert.equal(map.camera.tilt, 0);
    assert.equal(map.camera.zoom, 16); assert.equal(map.camera.target.latitude, page.guidePosition.latitude);
    assert.equal(page.vehicle.flat, false); assert.equal(page.vehicle.angle, 0);
    assert.deepEqual(map.anchor, [630, 1302]); // Window middle minus map origin, in px.
  }
  assert.equal(calls.filter(([kind]) => kind === 'marker').length, 1);
  assert.equal(page.vehicle.opts.icon.name, 'navigation/route_vehicle_forward.png');
  assert.deepEqual([page.vehicle.opts.icon.getWidth(), page.vehicle.opts.icon.getHeight()], [148, 164]);
  assert.deepEqual(page.vehicle.opts.anchor, [0.5, 0.48]); assert.equal(page.vehicle.top, true);
  assert.equal(page.vehicle.opts.z, 30);
  page.bearing = 210; page.onBearingChange(); await Promise.resolve();
  assert.equal(map.camera.bearing, 3); // A stationary fix should not spin the map.
  page.guidePosition = {latitude: 22.9, longitude: 113.25}; page.bearing = NaN; page.onPositionChange(); await Promise.resolve();
  assert.equal(map.camera.bearing, 3);
  geometry.size = {width: 2200, height: 1000}; geometry.windowOffset = {x: 86, y: 40};
  windowRect.width = 2440; windowRect.height = 1140; page.measureMap();
  assert.deepEqual(map.anchor, [1134, 530]); assert.equal(page.vehicle.angle, 0);
});

test('overview and manual pan detach the simulated camera, and follow restores heading and navigation zoom', async () => {
  const { page, map, manager, view, calls } = fixture();
  page.aboutToAppear(); const v = view(); manager.callback(v, page.surfaceName); v.ready(map);
  page.route = [{latitude: 22.1, longitude: 113.1}, {latitude: 22.2, longitude: 113.3}]; page.onRouteChange();
  page.simulation = true; page.onSimulationChange(); page.guidePosition = page.route[0];
  page.bearing = 75; page.onPositionChange(); await Promise.resolve();
  map.touch({type: 1}); const before = calls.filter(([kind]) => kind === 'camera').length;
  page.guidePosition = page.route[1]; page.bearing = 82; page.onPositionChange(); await Promise.resolve();
  assert.equal(page.vehicle.angle, -82); assert.equal(page.vehicle.flat, true);
  assert.equal(calls.filter(([kind]) => kind === 'camera').length, before);
  page.route = [...page.route, {latitude: 22.3, longitude: 113.4}]; page.onRouteChange();
  assert.equal(calls.filter(([kind]) => kind === 'camera').length, before);
  map.touch({type: 2});
  page.showOverview(); assert.ok(map.camera.bounds); assert.deepEqual(map.anchor, [630, 1250]);
  page.resumeFollow();
  assert.equal(map.camera.zoom, 16); assert.equal(map.camera.bearing, 82);
  assert.deepEqual(map.anchor, [630, 1302]); assert.equal(page.vehicle.flat, false); assert.equal(page.vehicle.angle, 0);
  page.simulation = false; page.onSimulationChange(); await Promise.resolve();
  assert.ok(calls.some(([kind, camera]) => kind === 'camera' && camera.bearing === 0));
  assert.deepEqual(map.anchor, [630, 1250]); assert.equal(page.vehicle.flat, true); assert.equal(page.vehicle.angle, -82);
});

function mounted(options = {}) {
  const f = fixture(); Object.assign(f.page, options);
  f.page.aboutToAppear(); const v = f.view(); f.manager.callback(v, f.page.surfaceName); v.ready(f.map);
  return f;
}
function finger(map, type, id, ids = [id]) {
  map.touch({type, touches: ids.map(n => ({id:n, type: n === id ? type : 1})), changedTouches: [{id,type}]});
}
function pan(map) { finger(map, 0, 1); finger(map, 1, 1); finger(map, 2, 1); }
function frames(f) { return f.calls.filter(([kind]) => kind === 'camera').length; }

for (const simulation of [true, false]) {
  test((simulation ? 'simulation' : 'GPS') + ' returns exactly five seconds after final release to the latest fix', async () => {
    const f = mounted({navigationActive:true, simulation, guidePosition:{latitude:22, longitude:113}, bearing:23});
    const {page,map,advance,timers,calls} = f;
    pan(map); const stale = timers.get(page.returnTimer).fn;
    advance(4000); finger(map,0,1); finger(map,1,1);
    stale(); const before = frames(f);
    finger(map,0,2,[1,2]);
    const multi=[{id:1,type:2},{id:2,type:1}]; map.touch({type:2,touches:multi,changedTouches:multi});
    advance(10000);
    assert.equal(frames(f),before); assert.equal(page.touching,true);
    page.guidePosition = {latitude:22.4,longitude:113.2}; page.bearing = 117;
    page.onPositionChange(); await Promise.resolve();
    finger(map,2,2); advance(4999);
    assert.equal(page.following,false); assert.equal(frames(f),before); advance(1);
    assert.equal(page.following,true); assert.equal(frames(f),before+1);
    assert.equal((map.camera.target ?? map.camera.point).longitude,113.2); assert.equal(map.camera.zoom,16);
    assert.equal(simulation ? map.camera.bearing : page.vehicle.angle, simulation ? 117 : -117);
    assert.deepEqual(map.anchor,[630,1302]);
    const log = calls.filter(([kind]) => kind === 'follow');
    assert.equal(log.at(-1)[1],'event=centered target=vehicle'); assert.equal(log.at(-1)[2] - log.at(-2)[2],5000);
  });
}

test('overview, explicit follow, and cancel respect the same current fix without duplicate or stale callbacks', () => {
  const f=mounted({navigationActive:true,guidePosition:{latitude:22,longitude:113},
    route:[{latitude:22,longitude:113},{latitude:22.5,longitude:113.5}]});
  const {page,map,timers,advance} = f;
  page.previewOverview(); assert.ok(map.camera.bounds); const stale=timers.get(page.returnTimer).fn;
  advance(3000); page.guidePosition={latitude:22.1,longitude:113.2}; page.onPositionChange(); page.resumeFollow();
  assert.equal(map.camera.point.latitude,22.1); const after=frames(f); stale(); advance(6000); assert.equal(frames(f),after);
  page.previewOverview(); finger(map,0,1); finger(map,1,1); advance(6000);
  map.touch({type:3, changedTouches:[], touches:[]}); advance(4999); assert.equal(page.following,false);
  advance(1); assert.equal(map.camera.point.latitude,22.1);
  page.previewOverview(); advance(4999); assert.ok(map.camera.bounds); advance(1);
  assert.equal(map.camera.point.latitude,22.1);
});

test('hidden and destroyed map controllers never move, restored map uses the outstanding release deadline', () => {
  const options={navigationActive:true,guidePosition:{latitude:22,longitude:113}};
  const a=mounted(options); pan(a.map); const stale=a.timers.get(a.page.returnTimer).fn;
  a.advance(1000); a.page.visible=false; a.page.onVisibilityChange(); const count=frames(a);
  a.advance(5000); stale(); assert.equal(frames(a),count); a.page.aboutToDisappear();
  const b=fixture(); Object.assign(b.page,options,{viewport:a.page.viewport}); b.advance(6000);
  b.page.aboutToAppear(); const v=b.view(); b.manager.callback(v,b.page.surfaceName); v.ready(b.map);
  b.advance(0); assert.equal(b.page.following,true);
  assert.equal((b.map.camera.target ?? b.map.camera.point).longitude,113);
  a.map.touch({type:1}); stale(); assert.equal(frames(a),count);
});

test('destination preview returns to the selected place and changing selection invalidates an older deadline', () => {
  const f=mounted(); const {page,map,advance,timers}=f;
  page.destination={id:'a',name:'A',latitude:22,longitude:113}; page.onDestinationChange(); pan(map); advance(5000);
  assert.equal(map.camera.point.longitude,113); pan(map);
  const stale=timers.get(page.returnTimer).fn;
  page.destination={id:'b',name:'B',latitude:22.1,longitude:113.4}; page.onDestinationChange();
  const count=frames(f); stale(); advance(6000); assert.equal(frames(f),count); assert.equal(map.camera.point.longitude,113.4);
  page.navigationActive=true; page.onGuidanceChange(); pan(map);
  const waiting=frames(f); advance(5000); assert.equal(frames(f),waiting);
  page.guidePosition={latitude:22.3,longitude:113.5}; page.onPositionChange(); assert.equal(map.camera.point.longitude,113.5);
});

test('idle recenter uses a fresh converted location and ignores mock, expired and superseded fixes', async () => {
  const f=mounted(); const {page,map,geo,advance}=f;
  function fix(timeStamp, args={}) { return {latitude:22,longitude:113,timeStamp,isFromMock:false,...args}; }
  geo.granted=true; geo.last=fix(100000);
  pan(map); advance(5000); assert.equal(map.camera.point.longitude,113.002);
  for (const invalid of [fix(0),fix(110000,{isFromMock:true}),fix(NaN),fix(110000,{latitude:NaN})]) {
    geo.last=invalid; geo.current=async () => invalid; const count=frames(f);
    pan(map); advance(5000); await Promise.resolve(); assert.equal(frames(f),count);
  }
  let finish; geo.last=undefined; geo.current=() => new Promise(resolve => { finish=resolve; });
  pan(map); advance(5000); assert.ok(finish); finger(map,0,1); finger(map,1,1);
  const count=frames(f); finish(fix(130000)); await Promise.resolve(); assert.equal(frames(f),count);
  finger(map,2,1); advance(5000);
  page.destination={id:'new',name:'new',latitude:23,longitude:114}; page.onDestinationChange();
  finish(fix(135000)); await Promise.resolve(); assert.equal(map.camera.point.longitude,114);
});
