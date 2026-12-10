const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const { stripTypeScriptTypes } = require('node:module');

const root = path.resolve(__dirname, '..');
const etsRoot = path.join(root, 'harmony/entry/src/main/ets');

function loadModuleInto(ctx, relPath) {
  let raw = fs.readFileSync(path.join(etsRoot, relPath), 'utf8');
  raw = raw.replace(/^import[\s\S]*?;\r?\n/gm, '');
  raw = raw.replace(/^export\s+\{[^}]*\};?\r?\n?/gm, '');
  raw = raw.replace(/^export\s+(?=(?:const|let|var|function|class|interface|type|enum)\b)/gm, '');
  vm.runInContext(stripTypeScriptTypes(raw, { mode: 'transform' }), ctx, { filename: relPath });
}

function makeFakePreferences() {
  const stores = new Map();
  return {
    stores,
    getPreferencesSync(_ctx, opts) {
      const name = opts.name;
      if (!stores.has(name)) {
        const data = new Map();
        stores.set(name, {
          data,
          flushes: 0,
          getSync(k, defVal) { return data.has(k) ? data.get(k) : defVal; },
          putSync(k, v) { data.set(k, v); },
          deleteSync(k) { data.delete(k); },
          flushSync() { this.flushes++; },
        });
      }
      return stores.get(name);
    },
  };
}

function setupAmapKeyEnv() {
  const prefs = makeFakePreferences();
  const calls = {
    mapSetKey: [],
    mapInit: 0,
    appInfoSetKey: [],
    searchInit: [],
    naviGetInstance: [],
    naviDestroy: 0,
  };
  const ctx = vm.createContext({
    console: { info() {}, warn() {}, error() {} },
    hilog: { info() {}, warn() {}, error() {} },
    preferences: prefs,
    setTimeout: () => 1,
    clearTimeout() {},
    geoLocationManager: { isLocationEnabled: () => false },
    AMapPrivacyShowStatus: { DidShow: 1 },
    AMapPrivacyInfoStatus: { DidContain: 1 },
    AMapPrivacyAgreeStatus: { DidAgree: 1 },
    NaviSetting: { updatePrivacyShow() {}, updatePrivacyAgree() {} },
    MapsInitializer: {
      updatePrivacyShow() {},
      updatePrivacyAgree() {},
      setApiKey(k) { calls.mapSetKey.push(k); },
      initialize() { calls.mapInit++; },
    },
    AppInfo: { setApiKey(k) { calls.appInfoSetKey.push(k); } },
    initializeDestinationSearch(_c, k) { calls.searchInit.push(k); },
    AMapNaviFactory: {
      getAMapNaviInstance(_c, k) {
        calls.naviGetInstance.push(k);
        return {
          setUseInnerVoice() {},
          setCameraInfoUpdateEnabled() {},
          setTrafficStatusUpdateEnabled() {},
          setShowCalculateRouteErrorDialog() {},
          addAMapNaviListener() {},
          removeAMapNaviListener() {},
          stopNavi() {},
          stopSpeak() {},
        };
      },
      destroyAMapNaviInstance() { calls.naviDestroy++; },
    },
    NaviType: { GPS: 1, EMULATOR: 2 },
    NaviTTSType: { NAVI_START_TEXT: 1, NAVI_END_TEXT: 2 },
    NaviPoi: class { constructor(n, c, i) { this.n = n; this.c = c; this.i = i; } },
    NaviLatLng: class { constructor(lat, lon) { this.latitude = lat; this.longitude = lon; } },
    PathPlanningStrategy: {},
    PathPlanningErrCode: {},
    LaneAction: new Proxy({}, { get: (_t, k) => String(k) }),
    IconType: {},
    RoadClass: {},
    RouteType: {},
    TrafficLightStatus: {},
  });
  loadModuleInto(ctx, 'model/NaviState.ets');
  loadModuleInto(ctx, 'navi/TrafficPilotLocalClient.ets');
  loadModuleInto(ctx, 'navi/TrafficPilotRouteSync.ets');
  loadModuleInto(ctx, 'navi/AmapKeyConfig.ets');
  loadModuleInto(ctx, 'navi/SdkRelay.ets');
  return { ctx, prefs, calls };
}

test('AmapKeyConfig has empty public default, validates/masks keys, and persists via preferences', () => {
  const { ctx, prefs } = setupAmapKeyEnv();
  const defKey = vm.runInContext('DEFAULT_COMPILED_AMAP_KEY', ctx);
  assert.equal(defKey, '', 'public repo must ship with empty DEFAULT_COMPILED_AMAP_KEY');

  assert.equal(ctx.normalizeAmapKey('  YOUR_AMAP_HARMONYOS_API_KEY \n'), '');
  assert.equal(ctx.isValidAmapKey('YOUR_AMAP_HARMONYOS_API_KEY'), false);
  assert.equal(ctx.isValidAmapKey('short123'), false);
  assert.equal(ctx.isValidAmapKey('bad key with 中文'), false);

  const sampleKey = 'a1b2c3d4e5f60718293a4b5c6d7e8f90';
  assert.equal(ctx.isValidAmapKey(`  ${sampleKey}\r\n`), true);
  assert.equal(ctx.maskAmapKey(sampleKey), 'a1b2****8f90');
  assert.equal(ctx.maskAmapKey(''), '未配置');

  const fakeCtx = {};
  assert.equal(ctx.loadEffectiveAmapKey(fakeCtx), '');
  assert.equal(ctx.getActiveAmapKey(), '');

  assert.equal(ctx.saveUserAmapKey(fakeCtx, 'invalid'), false);
  assert.equal(ctx.saveUserAmapKey(fakeCtx, ` ${sampleKey}\n`), true);
  assert.equal(ctx.getActiveAmapKey(), sampleKey);
  assert.equal(ctx.loadSavedAmapKey(fakeCtx), sampleKey);
  assert.equal(ctx.loadEffectiveAmapKey(fakeCtx), sampleKey);
  assert.equal(prefs.stores.get('amap_key_config').flushes, 1);

  // User key takes priority over any compiled default key
  const altKey = 'ffffffffffffffff1111111111111111';
  assert.equal(ctx.resolveEffectiveAmapKey(sampleKey, altKey), sampleKey);
  assert.equal(ctx.resolveEffectiveAmapKey('', altKey), altKey);

  // Clearing removes persisted key and resets active key
  assert.equal(ctx.clearUserAmapKey(fakeCtx), '');
  assert.equal(ctx.getActiveAmapKey(), '');
  assert.equal(ctx.loadSavedAmapKey(fakeCtx), '');
});

test('SdkRelay and initializeRoadMap defer cleanly without key, then activate immediately on user key save', () => {
  const { ctx, calls } = setupAmapKeyEnv();
  const fakeCtx = { getApplicationContext() { return this; } };
  const fakeBle = { sendNav() {}, sendClear() {} };
  const SdkRelay = vm.runInContext('SdkRelay', ctx);
  const relay = new SdkRelay(fakeCtx, fakeBle);
  const states = [];
  relay.setStateListener((s) => states.push(s));

  // 1) Unconfigured key: map init returns false and SdkRelay.init emits clear prompt
  assert.equal(ctx.initializeRoadMap(fakeCtx), false);
  assert.equal(calls.mapInit, 0);
  assert.equal(relay.init(), false);
  assert.equal(calls.naviGetInstance.length, 0);
  assert.ok(states.at(-1).includes('未配置高德 API Key'));

  // 2) User enters key in UI -> saveUserAmapKey + reapplyApiKey -> map & navi activate immediately
  const key1 = '1234567890abcdef1234567890abcdef';
  assert.equal(ctx.saveUserAmapKey(fakeCtx, key1), true);
  assert.equal(relay.reapplyApiKey(key1), true);
  assert.equal(ctx.initializeRoadMap(fakeCtx), true);
  assert.equal(calls.mapInit, 1);
  assert.equal(calls.mapSetKey.at(-1), key1);

  assert.equal(relay.init(), true);
  assert.equal(calls.appInfoSetKey.at(-1), key1);
  assert.equal(calls.searchInit.at(-1), key1);
  assert.equal(calls.naviGetInstance.at(-1), key1);

  // 3) Active navigation blocks mid-ride key swap
  relay.running = true;
  relay.mode = 'navigation';
  const key2 = 'fedcba0987654321fedcba0987654321';
  assert.equal(relay.reapplyApiKey(key2), false);

  // 4) Idle state allows switching to a new key and destroys old engine cleanly
  relay.running = false;
  relay.mode = 'idle';
  assert.equal(relay.reapplyApiKey(key2), true);
  assert.equal(calls.naviDestroy, 1);
  assert.equal(relay.init(), true);
  assert.equal(calls.naviGetInstance.at(-1), key2);
});

test('Index.ets and NavigationRoadMap.ets wire manual AMap Key UI, AppID copy, and deferred map mount', () => {
  const indexSrc = fs.readFileSync(path.join(etsRoot, 'pages/Index.ets'), 'utf8');
  const mapSrc = fs.readFileSync(path.join(etsRoot, 'navi/NavigationRoadMap.ets'), 'utf8');

  assert.match(indexSrc, /Text\('高德 API Key'\)/);
  assert.match(indexSrc, /Button\('复制 AppID'\)/);
  assert.match(indexSrc, /Button\('保存并应用'\)/);
  assert.match(indexSrc, /Button\('去填写 Key'\)/);
  assert.match(indexSrc, /apiKeyVersion:\s*this\.amapKeyVersion/);
  assert.match(mapSrc, /@Watch\('onApiKeyVersionChange'\)\s*apiKeyVersion:\s*number/);
  assert.match(mapSrc, /if\s*\(ready\s*===\s*false\)/);
});
