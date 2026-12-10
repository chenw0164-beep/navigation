// Regression tests for Stage 1 HarmonyOS fixes:
// lane protocol mapping, navigation road speed-limit persistence vs cruise lease,
// motorcycle route profiles, FFE2 bitmap renderer/chunking, FFE1 500B budget,
// async MTU wait, FFE2 BLE channel priority, and scan fallback on repeated timeouts.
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

function sdkFixture() {
  const carInfos = [];
  const plans = [];
  const models = [];
  const textEvents = [];
  let mono = 10000;
  class AMapCarInfo {
    setCarType(t) { this.carType = t; }
    setRestriction(r) { this.restriction = r; }
  }
  const engine = {
    listeners: [],
    addAMapNaviListener(l) { this.listeners.push(l); },
    removeAMapNaviListener(l) { this.listeners = this.listeners.filter(x => x !== l); },
    setIsUseInnerVoice() {}, stopNavi() {}, stopAimlessMode() {}, removeAimlessModeListener() {},
    getNaviPath() { return null; },
    setCarInfo(info) { carInfos.push(info); },
    independentCalculateRoute(from, to, via, strategy, transport, obs) {
      plans.push({ from, to, strategy, transport, obs });
      return true;
    },
    startNaviWithPath() { return true; }
  };
  class Point {
    constructor(lat, lon) { this.latitude = lat; this.longitude = lon; }
    getLatitude() { return this.latitude; }
    getLongitude() { return this.longitude; }
  }
  const LaneAction = {
    LANE_ACTION_NULL: 255,
    LANE_ACTION_AHEAD: 0,
    LANE_ACTION_LEFT: 1,
    LANE_ACTION_AHEAD_LEFT: 2,
    LANE_ACTION_RIGHT: 3,
    LANE_ACTION_AHEAD_RIGHT: 4,
    LANE_ACTION_LU_TURN: 5,
    LANE_ACTION_LEFT_RIGHT: 6,
    LANE_ACTION_AHEAD_LEFT_RIGHT: 7,
    LANE_ACTION_RU_TURN: 8,
    LANE_ACTION_AHEAD_LU_TURN: 9,
    LANE_ACTION_AHEAD_RU_TURN: 10,
    LANE_ACTION_LEFT_LU_TURN: 11,
    LANE_ACTION_RIGHT_RU_TURN: 12,
    LANE_ACTION_LEFT_IN_AHEAD: 13,
    LANE_ACTION_LEFT_IN_LEFT_LU_TURN: 14,
    LANE_ACTION_AHEAD_LEFT_LU_TURN: 16,
    LANE_ACTION_RIGHT_RU_TURN_EX: 17,
    LANE_ACTION_LEFT_RU_TURN: 18,
    LANE_ACTION_AHEAD_RIGHT_RU_TURN: 19,
    LANE_ACTION_LEFT_LU_TURN_EX: 20,
    LANE_ACTION_BUS: 21,
    LANE_ACTION_EMPTY: 22,
    LANE_ACTION_VARIABLE: 23,
  };
  const ctx = loadEts(['model/NaviState.ets', 'navi/SdkRelay.ets'], {
    setTimeout(fn) { return 1; }, clearTimeout() {},
    monotonicMs: () => mono,
    LaneAction, AMapCarInfo,
    AMapPrivacyAgreeStatus: {}, AMapPrivacyInfoStatus: {}, AMapPrivacyShowStatus: {},
    AppInfo: { setApiKey() {} }, initializeDestinationSearch() {},
    NaviSetting: { updatePrivacyShow() {}, updatePrivacyAgree() {} },
    AMapNaviFactory: { getAMapNaviInstance: () => engine, destroyAMapNaviInstance() {} },
    NaviType: { GPS: 0, EMULATOR: 1 }, NaviLatLng: Point,
    NaviPoi: class { constructor(n, c, id) { this.name = n; this.coordinate = c; this.id = id; } },
    DPoint: Point, CoordType: { GPS: 6 },
    CoordinateConverter: class { from() { return this; } coord(p) { this.p = p; return this; } convert() { return this.p; } },
    TransportType: { Drive: 1 },
    PathPlanningStrategy: {
      DRIVING_MULTIPLE_ROUTES_DEFAULT: 10,
      MOTOR_MULTIPLE_DEFAULT: 21,
      MOTOR_MULTIPLE_AVOID_HIGHWAY: 22,
    },
    PathPlanningErrCode: {},
    geoLocationManager: {
      isLocationEnabled: () => true,
      LocatingPriority: { PRIORITY_ACCURACY: 1 },
      getCurrentLocation: () => Promise.resolve({ latitude: 22.9, longitude: 113.6, timeStamp: Date.now() })
    }
  });
  const SdkRelay = vm.runInContext('SdkRelay', ctx);
  const relay = new SdkRelay({ getApplicationContext() { return this; } }, { push(m) { models.push(m); } });
  relay.setNavTextListener((road, nextRoad, active) => textEvents.push({ road, nextRoad, active }));
  return {
    relay, engine, carInfos, plans, models, textEvents,
    setNow: ms => { mono = ms; },
    initOk: () => engine.listeners.find(l => l.onInitNaviSuccess).onInitNaviSuccess(),
    group: () => ({ getMainPath() { return null; }, destroy() {} }),
  };
}

test('SdkRelay sends firmware LaneAction wire codes (0..23), exact frontLane recommendations, caps at 6 lanes, and clears on hide', async () => {
  const s = sdkFixture();
  const dest = { id: 'P1', name: '厚街万达', address: '', latitude: 22.95, longitude: 113.68 };
  s.relay.startTo(dest, false);
  s.initOk(); await flush();
  s.plans[0].obs.onIndependentCalculateSuccess(s.group());

  // 7 lanes: straight(0), left(1), straight+left(2), right(3), straight+right(4), u-turn(5), extra(0)
  // Recommended: lane 0 straight(0), lane 2 straight(0), lane 4 straight(0); others 255 (not recommended)
  s.relay.handleLane({
    laneCount: 7,
    backgroundLane: new Int32Array([0, 1, 2, 3, 4, 5, 0]),
    frontLane: new Int32Array([0, 255, 0, 255, 0, 255, 0]),
  });
  s.setNow(11000);
  s.relay.handleNaviInfo({
    mIcon: 9, mRouteRemainDis: 1500, mRouteRemainTime: 120, mSegRemainDis: 300,
    mCurRoadName: '环莞快速路', mNextRoadName: '厚街大道'
  });

  const frame = s.models.at(-1);
  assert.deepEqual(Array.from(frame.laneArrows), [0, 1, 2, 3, 4, 5]);
  assert.deepEqual(Array.from(frame.laneOpt), [1, 0, 1, 0, 1, 0]);
  assert.deepEqual(Array.from(frame.laneRecDir), [1, 0, 1, 0, 1, 0]);
  assert.deepEqual(s.textEvents.at(-1), { road: '环莞快速路', nextRoad: '厚街大道', active: true });

  s.relay.handleHideLane();
  s.setNow(12000);
  s.relay.handleNaviInfo({
    mIcon: 9, mRouteRemainDis: 1200, mRouteRemainTime: 100, mSegRemainDis: 150,
    mCurRoadName: '环莞快速路', mNextRoadName: '厚街大道'
  });
  const afterHide = s.models.at(-1);
  assert.deepEqual(Array.from(afterHide.laneArrows), []);
  assert.deepEqual(Array.from(afterHide.laneOpt), []);
  assert.deepEqual(Array.from(afterHide.laneRecDir), []);

  s.relay.stop('user_end');
  assert.deepEqual(s.textEvents.at(-1), { road: '', nextRoad: '', active: false });
});

test('SdkRelay derives exact pilot direction hints from frontLane and maneuver icons and notifies immediately on change', async () => {
  const s = sdkFixture();
  const hintEvents = [];
  s.relay.setPilotDirectionHintListener(() => hintEvents.push(s.relay.getPilotDirectionHint()));
  const dest = { id: 'P2', name: '厚街大道', address: '', latitude: 22.95, longitude: 113.68 };
  s.relay.startTo(dest, false);
  s.initOk(); await flush();
  s.plans[0].obs.onIndependentCalculateSuccess(s.group());

  // 3 lanes: [Left, Straight+Left, Straight]; route goes Left -> frontLane=[1, 1, 255]
  s.setNow(11000);
  s.relay.handleNaviInfo({
    mIcon: 2, mRouteRemainDis: 1200, mRouteRemainTime: 90, mSegRemainDis: 140,
    mCurRoadName: '莞太路', mNextRoadName: '厚街大道'
  });
  s.relay.handleLane({
    laneCount: 3,
    backgroundLane: new Int32Array([1, 2, 0]),
    frontLane: new Int32Array([1, 1, 255]),
  });
  assert.deepEqual({ ...s.relay.getPilotDirectionHint() }, {
    navigating: true, laneDirection: 1, maneuverDirection: 1, nextMeters: 140
  });

  // Compound lane [LEFT_LU_TURN(11)] with U-turn icon(8) resolves cleanly to U-turn(4).
  s.relay.handleManeuver(8);
  s.relay.handleLane({
    laneCount: 2,
    backgroundLane: new Int32Array([11, 0]),
    frontLane: new Int32Array([11, 255]),
  });
  assert.equal(s.relay.getPilotDirectionHint().laneDirection, 4);
  assert.equal(s.relay.getPilotDirectionHint().maneuverDirection, 4);

  // Passing intersection clears lane hint while retaining maneuver hint until next update.
  s.relay.handleHideLane();
  assert.equal(s.relay.getPilotDirectionHint().laneDirection, 0);

  // Stopping navigation resets hint to non-navigating.
  s.relay.stop('user_end');
  assert.deepEqual({ ...s.relay.getPilotDirectionHint() }, {
    navigating: false, laneDirection: 0, maneuverDirection: 0, nextMeters: -1
  });
  assert.ok(hintEvents.length >= 4);
});

test('real navigation persists posted road speed limit beyond 5s while cruise cr_lim keeps its 5s lease', async () => {
  const s = sdkFixture();
  const dest = { id: 'P2', name: '目的地', address: '', latitude: 22.95, longitude: 113.68 };
  s.relay.startTo(dest, false);
  s.initOk(); await flush();
  s.plans[0].obs.onIndependentCalculateSuccess(s.group());

  const routeObs = s.engine.listeners.find(l => l.onUpdateNaviSpeedLimitSection && !l.onStartNavi);
  routeObs.onUpdateNaviSpeedLimitSection(80);
  assert.equal(s.relay.getCruiseLimit(14999), 80);
  assert.equal(s.relay.getCruiseLimit(15000), -1);

  // 20 seconds later on the same road section: nav spd_limit stays 80 while cruise lease has expired.
  s.setNow(30000);
  s.relay.handleNaviInfo({ mIcon: 9, mRouteRemainDis: 5000, mRouteRemainTime: 300, mSegRemainDis: 500 });
  assert.equal(s.models.at(-1).speedLimit, 80);
  assert.equal(s.relay.getCruiseLimit(30000), -1);

  // SDK clears posted limit on leaving the section (speed=0) or rerouting.
  routeObs.onUpdateNaviSpeedLimitSection(0);
  s.setNow(31000);
  s.relay.handleNaviInfo({ mIcon: 9, mRouteRemainDis: 4800, mRouteRemainTime: 290, mSegRemainDis: 400 });
  assert.equal(s.models.at(-1).speedLimit, -1);
});

test('motorcycle route profiles select MOTOR strategies and carType 11, and restore drive cleanly', async () => {
  const s = sdkFixture();
  const dest = { id: 'P3', name: '山路', address: '', latitude: 23.01, longitude: 113.71 };
  s.relay.setRouteProfile('motor');
  s.relay.startTo(dest, false);
  s.initOk(); await flush();
  assert.equal(s.plans[0].strategy, 21);
  assert.equal(s.plans[0].transport, 1);
  assert.equal(s.carInfos[0].carType, '11');

  s.relay.setRouteProfile('motor_avoid_highway');
  s.relay.startTo(dest, false);
  await flush();
  assert.equal(s.plans[1].strategy, 22);
  assert.equal(s.carInfos[1].carType, '11');

  s.relay.setRouteProfile('drive');
  s.relay.startTo(dest, false);
  await flush();
  assert.equal(s.plans[2].strategy, 10);
  assert.equal(s.carInfos[2].carType, '0');
});

test('real navigation tolerates small negative GPS wall-clock skew up to 500ms without dropping fixes', async () => {
  const s = sdkFixture();
  const dest = { id: 'P4', name: '测试', address: '', latitude: 23.0, longitude: 113.7 };
  s.relay.startTo(dest, false);
  s.initOk(); await flush();
  s.plans[0].obs.onIndependentCalculateSuccess(s.group());

  // 250ms ahead of phone wall clock: accepted and clamped to age=0
  s.setNow(15000);
  s.relay.handleLocation({
    coord: { latitude: 22.92, longitude: 113.62 },
    bearing: 90, speed: 46, accuracy: 8, locationType: 0, time: Date.now() + 250
  });
  s.relay.handleNaviInfo({ mIcon: 9, mRouteRemainDis: 900, mRouteRemainTime: 80, mSegRemainDis: 200 });
  assert.equal(s.models.at(-1).speed, 46);

  // 800ms ahead of phone wall clock: rejected (speed stays previous or expires)
  s.setNow(19000);
  s.relay.handleLocation({
    coord: { latitude: 22.93, longitude: 113.63 },
    bearing: 90, speed: 77, accuracy: 8, locationType: 0, time: Date.now() + 800
  });
  s.relay.handleNaviInfo({ mIcon: 9, mRouteRemainDis: 800, mRouteRemainTime: 70, mSegRemainDis: 150 });
  assert.equal(s.models.at(-1).speed, -1);
});

test('FFE2 renderer encodes 2-bit grayscale masks, 24B little-endian NB packets, 480B chunks, clear packets and 3s refresh', () => {
  const ctx = loadEts(['ble/NaviTextRenderer.ets']);
  const {
    rgbaTo2BitMask, encodeAreaPackets, encodeClearPacket, fitTextToWidth, TextAreaSync,
    ROAD_AREA_SPEC, NEXT_ROAD_AREA_SPEC, FFE2_AREA_ROAD, FFE2_AREA_NEXT_ROAD, FFE2_FLAG_LAST, FFE2_FLAG_CLEAR
  } = vm.runInContext(
    '({ rgbaTo2BitMask, encodeAreaPackets, encodeClearPacket, fitTextToWidth, TextAreaSync, ROAD_AREA_SPEC, NEXT_ROAD_AREA_SPEC, FFE2_AREA_ROAD, FFE2_AREA_NEXT_ROAD, FFE2_FLAG_LAST, FFE2_FLAG_CLEAR })',
    ctx
  );

  // 8x2 source RGBA downsampled 2x to 4x1 output: alphas [0, 85, 170, 255] -> levels [0, 1, 2, 3] -> 0b00_01_10_11 = 0x1B
  const rgba = new Uint8ClampedArray(8 * 2 * 4);
  const alphas = [0, 85, 170, 255];
  for (let ox = 0; ox < 4; ox++) {
    for (let dy = 0; dy < 2; dy++) {
      for (let dx = 0; dx < 2; dx++) {
        const idx = ((dy * 8) + (ox * 2 + dx)) * 4;
        rgba[idx + 3] = alphas[ox];
      }
    }
  }
  const bmp = rgbaTo2BitMask(rgba, 8, 2, 4, 1);
  assert.equal(bmp.width, 4);
  assert.equal(bmp.height, 1);
  assert.equal(bmp.mask.length, 1);
  assert.equal(bmp.mask[0], 0x1B);

  // Multi-chunk packet check: 230x22 -> bpr=58, total=1276B -> 3 chunks (480, 480, 316)
  const bigMask = new Uint8Array(58 * 22);
  bigMask.fill(0xAA);
  const packets = encodeAreaPackets(ROAD_AREA_SPEC, { width: 230, height: 22, mask: bigMask, isEmpty: () => false });
  assert.equal(packets.length, 3);
  const view0 = new DataView(packets[0].buffer, packets[0].byteOffset, packets[0].byteLength);
  assert.equal(packets[0][0], 0x4E); // 'N'
  assert.equal(packets[0][1], 0x42); // 'B'
  assert.equal(packets[0][2], 2);    // 2bpp
  assert.equal(packets[0][3], 1);    // text
  assert.equal(packets[0][4], FFE2_AREA_ROAD);
  assert.equal(packets[0][5], 0);
  assert.equal(view0.getUint16(10, true), 230);
  assert.equal(view0.getUint16(12, true), 22);
  assert.equal(view0.getUint16(18, true), 0);
  assert.equal(view0.getUint16(20, true), 3);
  assert.equal(view0.getUint16(22, true), 480);
  assert.equal(packets[0].length, 504);

  const view2 = new DataView(packets[2].buffer, packets[2].byteOffset, packets[2].byteLength);
  assert.equal(packets[2][5], FFE2_FLAG_LAST);
  assert.equal(view2.getUint16(18, true), 2);
  assert.equal(view2.getUint16(22, true), 316);
  assert.equal(packets[2].length, 340);

  // Clear packet check
  const clr = encodeClearPacket(FFE2_AREA_NEXT_ROAD);
  assert.equal(clr.length, 24);
  assert.equal(clr[4], FFE2_AREA_NEXT_ROAD);
  assert.equal(clr[5], FFE2_FLAG_LAST | FFE2_FLAG_CLEAR);

  // Surrogate-safe width fitting
  const fitted = fitTextToWidth('南环立交桥出口', 50, s => Array.from(s).length * 10);
  assert.equal(fitted, '南环...');

  // TextAreaSync dedup, 3s refresh, and clear on exit
  const sync = new TextAreaSync((_text, spec) => ({
    width: 8, height: 2, mask: new Uint8Array(4).fill(spec.areaId), isEmpty: () => false
  }));
  assert.equal(sync.buildNavigationAreas('环莞快速路', '厚街大道', 1000).length, 2);
  assert.equal(sync.buildNavigationAreas('环莞快速路', '厚街大道', 2500).length, 0);
  assert.equal(sync.buildNavigationAreas('环莞快速路', '厚街大道', 4000).length, 2);
  const cleared = sync.clearNavigationAreas(4500);
  assert.equal(cleared.length, 2);
  assert.equal(cleared[0][5], FFE2_FLAG_LAST | FFE2_FLAG_CLEAR);
  assert.equal(cleared[1][5], FFE2_FLAG_LAST | FFE2_FLAG_CLEAR);
  assert.equal(sync.clearNavigationAreas(4600).length, 0);
});

test('enforceFrameBudget strips redundant road text above 500B and degrades extreme frames to bounded heartbeat', () => {
  const ctx = loadEts(['model/NaviState.ets'], { monotonicMs: () => 5000 });
  const { enforceFrameBudget, utf8ByteLength } = vm.runInContext('({ enforceFrameBudget, utf8ByteLength })', ctx);

  const normal = JSON.stringify({ v: 2, nav_active: 1, road: '环莞快速路', next_road: '厚街大道', act: 9 });
  assert.equal(enforceFrameBudget(normal), normal);

  // L1 strip: oversized due to road/next_road/msg -> stripped cleanly while keeping navigation fields
  const l1Input = JSON.stringify({
    v: 2, ts: 1700000000000, clock: '12:00', nav_active: 1, act: 9, dist_m: 1234,
    road: '超长道路名称'.repeat(20), next_road: '下一超长道路'.repeat(20), msg: '语音播报内容'.repeat(20),
    tl_src: 2, tl_dir: 2, tl_status: 2, tl_s: 15, tl_ttl_ms: 4000
  });
  assert.ok(utf8ByteLength(l1Input) > 500);
  const l1Out = enforceFrameBudget(l1Input);
  assert.ok(utf8ByteLength(l1Out) <= 500);
  const l1Obj = JSON.parse(l1Out);
  assert.equal(l1Obj.nav_active, 1);
  assert.equal(l1Obj.road, undefined);
  assert.equal(l1Obj.next_road, undefined);
  assert.equal(l1Obj.msg, undefined);
  assert.equal(l1Obj.tl_s, 15);

  // L2 degrade: still >500B even without road/next_road/msg -> bounded cruise_only without nav_active
  const l2Input = JSON.stringify({
    v: 2, ts: 1700000000000, clock: '12:00', nav_active: 1,
    lane_arrow: new Array(200).fill(0),
    cr_spd: 350, cr_ttl_ms: 2500, cr_lim: 60, cr_lim_ttl_ms: 4500,
    tl_src: 2, tl_dir: 2, tl_status: 4, tl_s: 22, tl_ttl_ms: 3800
  });
  assert.ok(utf8ByteLength(l2Input) > 500);
  const l2Out = enforceFrameBudget(l2Input);
  assert.ok(utf8ByteLength(l2Out) <= 500);
  const l2Obj = JSON.parse(l2Out);
  assert.equal(l2Obj.v, 2);
  assert.equal(l2Obj.status, 'cruise_only');
  assert.equal(l2Obj.nav_active, undefined);
  assert.equal(l2Obj.cr_spd, 350);
  assert.equal(l2Obj.tl_s, 22);
});

test('BleClient waits for async MTU, prioritizes FFE1 over FFE2, drops busy FFE2 without dropping link, and falls back to scan after 3 timeouts', async () => {
  let now = 10000, nextId = 0, scanCb = null, scanStarts = 0;
  const timers = new Map(), clients = [];
  let asyncMtu = true;
  let ffe2Fail = false;

  const api = {
    GattWriteType: { WRITE_NO_RESPONSE: 1 },
    ScanDuty: { SCAN_MODE_LOW_LATENCY: 0 },
    MatchMode: { MATCH_MODE_AGGRESSIVE: 0 },
    on(_k, fn) { scanCb = fn; },
    off(_k, fn) { if (scanCb === fn) scanCb = null; },
    startBLEScan() { scanStarts++; },
    stopBLEScan() {},
    createGattClientDevice() {
      const g = {
        callbacks: {}, writes: [], closes: 0,
        on(k, fn) { this.callbacks[k] = fn; },
        off(k) { delete this.callbacks[k]; },
        connect() {}, disconnect() {}, close() { this.closes++; },
        getServices() {
          return Promise.resolve([{
            serviceUuid: '0000ffe0-0000-1000-8000-00805f9b34fb',
            characteristics: [
              { characteristicUuid: '0000ffe1-0000-1000-8000-00805f9b34fb' },
              { characteristicUuid: '0000ffe2-0000-1000-8000-00805f9b34fb' }
            ]
          }]);
        },
        setBLEMtuSize(n) {
          if (!asyncMtu) this.callbacks.BLEMtuChange(n);
        },
        writeCharacteristicValue(c) {
          this.writes.push({ uuid: c.characteristicUuid, bytes: Buffer.from(c.characteristicValue) });
          if (ffe2Fail && c.characteristicUuid.includes('ffe2')) {
            return Promise.reject({ code: 2901001 });
          }
          return Promise.resolve();
        }
      };
      clients.push(g);
      return g;
    }
  };
  const ctx = loadEts(['model/NaviState.ets', 'ble/BleClient.ets'], {
    util: { TextEncoder: class { encodeInto(s) { return Uint8Array.from(Buffer.from(s)); } } },
    monotonicMs: () => now, ble: api,
    constant: { ProfileConnectionState: { STATE_CONNECTED: 2, STATE_DISCONNECTED: 0 } },
    setTimeout(fn, delay) { const id = ++nextId; timers.set(id, { fn, when: now + delay }); return id; },
    clearTimeout(id) { timers.delete(id); }
  });
  const { BleClient, CruiseTelemetry } = vm.runInContext('({ BleClient, CruiseTelemetry })', ctx);
  const client = new BleClient();

  async function step(ms) {
    await flush();
    const end = now + ms;
    while (true) {
      const due = [...timers].sort((a, b) => a[1].when - b[1].when)[0];
      if (!due || due[1].when > end) break;
      timers.delete(due[0]); now = due[1].when; due[1].fn(); await flush();
    }
    now = end; await flush();
  }

  client.beginScan();
  assert.equal(client.isActive(), true);
  scanCb([{ deviceId: 'dev-1', deviceName: 'NaviRelay-175', rssi: -55 }]);
  const g0 = clients[0];
  g0.callbacks.BLEConnectionStateChange({ state: 2 });
  await step(700);
  assert.equal(client.isConnected(), true);
  assert.equal(client.hasTextChannel(), true);

  // Async MTU wait holds initial writes until BLEMtuChange arrives (avoiding 20B splitting)
  const cruise = new CruiseTelemetry();
  cruise.speedTenths = 300; cruise.speedUntilMs = now + 3000;
  client.pushCruise(cruise);
  client.pushTextPackets([new Uint8Array([0x4E, 0x42, 2, 1, 1, 3, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1, 0, 0, 0])]);
  await step(50);
  assert.equal(g0.writes.length, 0);

  // BLEMtuChange wakes pump immediately: FFE1 goes first in 1 atomic write, then FFE2 after 30ms gap
  g0.callbacks.BLEMtuChange(517);
  await flush();
  assert.equal(g0.writes.length, 1);
  assert.match(g0.writes[0].uuid, /ffe1/i);
  await step(35);
  assert.equal(g0.writes.length, 2);
  assert.match(g0.writes[1].uuid, /ffe2/i);

  // Busy FFE2 error drops the bitmap frame after retries without tearing down the BLE connection
  ffe2Fail = true;
  client.pushTextPackets([new Uint8Array(24).fill(1)]);
  await step(300);
  assert.equal(client.isConnected(), true);
  assert.equal(g0.closes, 0);

  // After link drop and 3 consecutive connect timeouts on a scan-discovered device, fallback triggers a scan
  ffe2Fail = false;
  g0.callbacks.BLEConnectionStateChange({ state: 0 });
  const scansBefore = scanStarts;
  for (let i = 0; i < 3; i++) {
    await step(2000);  // reconnect backoff
    await step(15000); // connect_timeout
  }
  await step(3000); // next reconnect enters scan fallback
  assert.equal(scanStarts, scansBefore + 1);
});
