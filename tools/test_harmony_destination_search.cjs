const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const { stripTypeScriptTypes } = require('node:module');
const test = require('node:test');

const file = path.resolve(__dirname, '../harmony/entry/src/main/ets/navi/DestinationSearch.ets');
const source = stripTypeScriptTypes(fs.readFileSync(file, 'utf8')
  .replace(/^import .*;\r?$/gm, '').replace(/^export /gm, ''));

function fixture() {
  const requests = [];
  const tips = [];
  const log = [];
  const geocodes = [];
  const init = [];
  const timers = new Map();
  let nextTimer = 0;
  class AMapException extends Error {
    static CODE_AMAP_SUCCESS = 1000;
    static CODE_AMAP_INVALID_USER_KEY = 1001;
    static CODE_AMAP_CLIENT_NETWORK_EXCEPTION = 1806;
  }
  class PoiQuery {
    constructor(keyword, type, city) { Object.assign(this, { keyword, type, city }); }
    setPageNum(n) { this.page = n; }
    setPageSize(n) { this.limit = n; }
  }
  class PoiSearch {
    constructor(ctx, query) { this.query = query; }
    setOnPoiSearchListener(listener) { this.listener = listener; }
    searchPOIAsyn() { requests.push(this); }
  }
  class InputtipsQuery {
    constructor(keyword, city) { Object.assign(this, { keyword, city }); }
    setCityLimit(limit) { this.cityLimit = limit; }
  }
  class Inputtips {
    constructor(ctx, listener, query) { Object.assign(this, { query, listener }); }
    requestInputtipsAsyn() { tips.push(this); }
  }
  const hilog = { info(_domain, _tag, _format, ...args) { log.push(args); } };
  const empty = { candidates: [], code: null, message: '没有找到可导航的地点' };
  const system = { lookup: async () => empty };
  const ServiceSettings = { updatePrivacyShow(show, info, ctx) { init.push(['show', show, info, ctx]); },
    updatePrivacyAgree(agree, ctx) { init.push(['agree', agree, ctx]); }, getInstance() { return { setApiKey(key) { init.push(['key', key]); } }; } };
  const ctx = vm.createContext({ AMapException, PoiQuery, PoiSearch, Inputtips, InputtipsQuery, hilog, ServiceSettings,
    AMapPrivacyShowStatus: { DidShow: 1 }, AMapPrivacyInfoStatus: { DidContain: 1 }, AMapPrivacyAgreeStatus: { DidAgree: 1 },
    searchSystemDestinations(ctx, address) { geocodes.push(address); return system.lookup(); },
    setTimeout(fn) { timers.set(++nextTimer, fn); return nextTimer; },
    clearTimeout(id) { timers.delete(id); } });
  vm.runInContext(source + '\nglobalThis.search = searchDestinations; globalThis.suggest = suggestDestinations; globalThis.initSearch = initializeDestinationSearch;', ctx, { filename: file });
  return { search: (keyword, city) => ctx.search({}, keyword, city), suggest: (text, city) => ctx.suggest({}, text, city),
    requests, tips, log, timers, geocodes, system, init, initSearch: ctx.initSearch };
}

function poi(id, title, lat, lon, snippet = '', province = '') {
  return { getPoiId: () => id, getTitle: () => title, getSnippet: () => snippet, getProvinceName: () => province,
    getAdName: () => undefined, getCityName: () => undefined,
    getLatLonPoint: () => lat === null ? undefined : { getLatitude: () => lat, getLongitude: () => lon } };
}

test('dedicated search SDK receives the application key through its own public initialization', () => {
  const f = fixture();
  const context = {};
  f.initSearch(context, 'fixture-key');
  assert.deepEqual(f.init, [['show', 1, 1, context], ['agree', 1, context], ['key', 'fixture-key']]);
  assert.equal(f.log.length, 0);
});

test('nationwide public SDK query returns routable POIs, coordinates stay in latitude/longitude order', async () => {
  const f = fixture();
  const result = f.search('  人民公园  ');
  const req = f.requests[0];
  assert.deepEqual([req.query.keyword, req.query.city, req.query.page, req.query.limit], ['人民公园', '', 1, 8]);
  req.listener.onPoiSearched({ getPois: () => [
    poi('A', '公园', 23, 113, '东门路'), poi('A', 'duplicate', 23, 113),
    poi('', '坐标点', 23.1, 113.2), poi('', '坐标点', 23.1, 113.2),
    poi('ID_ONLY', '没有坐标的入口', null, null, '', '广东省'),
    poi('', '坏数据', 200, -10), poi('', '零点', 0, 0), poi('X', '  ', 23, 113),
    ...Array.from({ length: 20 }, (_, i) => poi('B' + i, '附属入口', 24, 113))
  ] }, 1000);
  const found = await result;
  assert.equal(found.code, 1000);
  assert.equal(found.candidates.length, 8);
  assert.deepEqual(Array.from(found.candidates, row => row.name).slice(0, 3), ['公园', '坐标点', '没有坐标的入口']);
  assert.deepEqual([found.candidates[0].latitude, found.candidates[0].longitude], [23, 113]);
  assert.equal(found.candidates[0].address, '东门路');
  assert.deepEqual([found.candidates[2].id, found.candidates[2].address, found.candidates[2].latitude], ['ID_ONLY', '广东省', null]);
  assert.equal(f.timers.size, 0);
});

test('blank query is local, emptiness and SDK failures are distinguishable', async () => {
  const f = fixture();
  assert.equal((await f.search('   ')).code, null);
  assert.equal(f.requests.length, 0);
  for (const [code, message] of [[1000, '没有找到'], [1001, '鉴权失败'], [1806, '网络'], [1732, '1732']]) {
    const pending = f.search('地点');
    f.requests.at(-1).listener.onPoiSearched({ getPois: () => [], getSearchSuggestionCitys: () => undefined }, code);
    if (code === 1000) f.tips.at(-1).listener.onGetInputtips([], 1000);
    const result = await pending;
    assert.equal(result.code, code === 1000 ? null : code);
    assert.ok(result.message.includes(message));
    assert.equal(result.candidates.length, 0);
  }
  assert.equal(f.tips.length, 1);
  assert.deepEqual(f.geocodes, ['地点']);
});

test('empty POIs fall back to routable input tips and log only stage, status and counts', async () => {
  const f = fixture();
  const pending = f.search('东莞厚街万达广场');
  const page = { getPois: () => [poi('', '不可导航', null, null)], getSearchSuggestionCitys: () => [{ getCityCode: () => '0769' }] };
  f.requests[0].listener.onPoiSearched(page, 1000);
  f.requests[0].listener.onPoiSearched(page, 1000);
  assert.equal(f.tips.length, 1);
  assert.equal(f.tips[0].query.city, '0769');
  assert.equal(f.tips[0].query.cityLimit, false);
  const tip = (id, name, hasPoint) => ({ getPoiID: () => id, getName: () => name,
    getPoint: () => hasPoint ? { getLatitude: () => 22.95, getLongitude: () => 113.67 } : undefined,
    getAddress: () => '商场路', getDistrict: () => '广东省东莞市' });
  f.tips[0].listener.onGetInputtips([tip(undefined, '关键词提示', false), tip('P', '厚街万达', true), tip('P', '重复', true)], 1000);
  const result = await pending;
  assert.equal(result.candidates.length, 1);
  assert.equal(result.candidates[0].id, 'P');
  assert.equal(result.candidates[0].address, '广东省东莞市 商场路');
  assert.deepEqual(f.log, [['poi', 1000, 1, 0], ['tips', 1000, 3, 1]]);
  assert.equal(f.geocodes.length, 0);
});

test('explicit city is forwarded, empty SDK results trigger one independently timed system lookup', async () => {
  const f = fixture();
  let resolveAddress;
  f.system.lookup = () => new Promise(resolve => { resolveAddress = resolve; });
  const pending = f.search('地铁南站', ' 东莞市 ');
  assert.equal(f.requests[0].query.city, '东莞市');
  f.requests[0].listener.onPoiSearched({ getPois: () => [], getSearchSuggestionCitys: () => undefined }, 1000);
  assert.equal(f.tips[0].query.city, '东莞市');
  f.tips[0].listener.onGetInputtips([], 1000);
  f.tips[0].listener.onGetInputtips([], 1000);
  assert.deepEqual(f.geocodes, ['东莞市 地铁南站']);
  assert.equal(f.timers.size, 0);
  resolveAddress({ candidates: [{ id: '', name: '地铁南站', address: '东莞市地铁南站', latitude: 22.8, longitude: 113.7, source: 'system' }], message: '系统地址匹配，请选择目的地', code: null });
  const row = await pending;
  assert.equal(row.candidates[0].source, 'system');
  assert.equal(row.code, null);
});

test('independent requests keep their own callbacks and a late reply cannot replace a timeout', async () => {
  const f = fixture();
  const slow = f.search('慢');
  const next = f.search('快');
  f.requests[1].listener.onPoiSearched({ getPois: () => [poi('N', '新地点', 22, 113)] }, 1000);
  const onTimeout = f.timers.values().next().value;
  onTimeout();
  f.requests[0].listener.onPoiSearched({ getPois: () => [poi('O', '旧地点', 22, 113)] }, 1000);
  assert.match((await slow).message, /超时/);
  assert.equal((await next).candidates[0].id, 'N');
});

const tip = (id, name, lat = 22, lon = 113) => ({ getPoiID: () => id, getName: () => name,
  getDistrict: () => '', getAddress: () => '', getPoint: () => ({ getLatitude: () => lat, getLongitude: () => lon }) });

test('one-character predictions prefer all eight ranked input tips and never geocode in the background', async () => {
  const f = fixture();
  const pending = f.suggest(' 东 ', ' 东莞 ');
  assert.equal(f.requests.length, 0);
  assert.equal(f.tips[0].query.keyword, '东');
  assert.equal(f.tips[0].query.city, '东莞');
  f.tips[0].listener.onGetInputtips(Array.from({ length: 11 }, (_, i) => tip(String(i), '地点' + i)), 1000);
  const rows = (await pending).candidates;
  assert.deepEqual(Array.from(rows, row => row.id), Array.from({ length: 8 }, (_, i) => String(i)));
  assert.equal(f.requests.length + f.geocodes.length + f.timers.size, 0);
});

test('partial tips retain rank and selectively merge POIs for the exact same query and city', async () => {
  const f = fixture();
  const pending = f.suggest('车站', '东莞');
  f.tips[0].listener.onGetInputtips([tip('T1', '西门'), tip('', '北门')], 1000);
  const request = f.requests[0];
  assert.deepEqual([request.query.keyword, request.query.city], ['车站', '东莞']);
  request.listener.onPoiSearched({ getPois: () => [poi('T1', '西门', 22, 113), poi('B', '北门', 22, 113),
    ...Array.from({ length: 10 }, (_, i) => poi('S' + i, '进站口' + i, 22, 113))] }, 1000);
  assert.deepEqual(Array.from((await pending).candidates, row => row.id), ['T1', '', 'S0', 'S1', 'S2', 'S3', 'S4', 'S5']);
  assert.equal(f.geocodes.length + f.timers.size, 0);
});

test('slow POI fill returns existing tips and late callbacks never leak into a newer prediction', async () => {
  const f = fixture();
  const old = f.suggest('旧');
  const current = f.suggest('新');
  f.tips[0].listener.onGetInputtips([tip('OLD', '旧')], 1000);
  assert.equal((await old).candidates.length, 0);
  assert.equal(f.requests.length, 0);
  f.tips[1].listener.onGetInputtips([tip('NEW', '新')], 1000);
  Array.from(f.timers.values()).at(-1)();
  f.requests[0].listener.onPoiSearched({ getPois: () => [poi('LATE', '慢', 23, 115)] }, 1000);
  assert.deepEqual(Array.from((await current).candidates, row => row.id), ['NEW']);
  assert.equal(f.timers.size + f.geocodes.length, 0);
});

test('no usable tips or POIs is a real empty prediction, native auth errors remain actionable', async () => {
  const f = fixture();
  const pending = f.suggest('空');
  f.tips[0].listener.onGetInputtips([], 1000);
  f.requests[0].listener.onPoiSearched({ getPois: () => [] }, 1000);
  assert.equal((await pending).candidates.length, 0);
  const denied = f.suggest('无权限');
  f.tips[1].listener.onGetInputtips([], 1001);
  assert.match((await denied).message, /鉴权失败/);
  assert.equal(f.geocodes.length + f.timers.size, 0);
  assert.equal(f.requests.length, 1);
});

test('clearing the input invalidates an older partial result even if its POI timer fires next', async () => {
  const f = fixture();
  const old = f.suggest('门');
  f.tips[0].listener.onGetInputtips([tip('O', '旧建议')], 1000);
  const timer = Array.from(f.timers.values()).at(-1);
  assert.equal((await f.suggest('')).candidates.length, 0);
  timer();
  assert.equal((await old).candidates.length, 0);
  assert.equal(f.timers.size, 0);
});
