const assert = require('node:assert/strict');
const { readFileSync } = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const { stripTypeScriptTypes } = require('node:module');
const { test } = require('node:test');

const file = path.resolve(__dirname, '../harmony/entry/src/main/ets/navi/SystemDestinationSearch.ets');
const code = stripTypeScriptTypes(readFileSync(file, 'utf8').replace(/^import .*;\r?$/gm, '').replace(/^export /gm, ''));
function harness(items, available = true) {
  const sent = [], converted = [], timers = new Map();
  class DPoint {
    constructor(lat, lon) { this.lat = lat; this.lon = lon; }
    getLatitude() { return this.lat; }
    getLongitude() { return this.lon; }
  }
  class Converter {
    from(type) { assert.equal(type, 'gps'); return this; }
    coord(p) { converted.push([p.lat, p.lon]); this.p = p; return this; }
    convert() { return new DPoint(this.p.lat + 0.005, this.p.lon + 0.006); }
  }
  const ctx = vm.createContext({
    geoLocationManager: { isGeocoderAvailable: () => available, getAddressesFromLocationName(q) {
      sent.push(q);
      return items instanceof Error ? Promise.reject(items) : Promise.resolve(items);
    } },
    CoordinateConverter: Converter, CoordType: { GPS: 'gps' }, DPoint,
    hilog: { info() {} },
    setTimeout(fn, ms) { timers.set(1, { fn, ms }); return 1; }, clearTimeout(id) { timers.delete(id); },
  });
  vm.runInContext(code + '\nglobalThis.lookup = searchSystemDestinations;', ctx);
  return { lookup: text => ctx.lookup({}, text), sent, converted, timers };
}

test('distinguishes real named places and house addresses from broad matching centroids', async () => {
  const fixed = { latitude: 23, longitude: 114, locality: '东莞市', subLocality: '厚街镇' };
  const f = harness([
    { ...fixed, placeName: '厚街镇', descriptions: ['东莞市厚街镇'] },
    { ...fixed, placeName: '厚街大道', roadName: '厚街大道' },
    { ...fixed, placeName: '万达广场', descriptions: ['东莞市厚街镇某路万达广场'] },
    { ...fixed, roadName: '大路', premises: '101号' },
    { ...fixed, descriptions: ['东莞市厚街镇中心公园'] },
    { ...fixed, placeName: '购物超市' },
    { placeName: '坏坐标', latitude: 0, longitude: 0 },
  ]);
  const res = await f.lookup('  购物  ');
  assert.equal(f.sent[0].description, '购物');
  assert.equal(res.message, '系统地址匹配，请选择目的地');
  assert.deepEqual(Array.from(res.candidates, x => x.name), ['万达广场', '东莞市厚街镇大路101号', '东莞市厚街镇中心公园', '购物超市']);
  assert.equal(f.converted.length, 4);
  assert.deepEqual(f.converted[0], [23, 114]);
  for (const row of res.candidates) {
    assert.equal(row.id, '');
    assert.equal(row.source, 'system');
    assert.equal(row.latitude, 23.005);
    assert.equal(row.longitude, 114.006);
  }
  assert.deepEqual([...f.timers], []);
});

test('handles unavailable services, errors and timeout without projecting a location', async () => {
  const f = harness([], false);
  assert.equal((await f.lookup('广场')).candidates.length, 0);
  assert.equal(f.sent.length, 0);
  assert.equal((await harness(Object.assign(new Error('down'), { code: 3301400 })).lookup('街道')).code, 3301400);
  const late = harness(new Promise(() => {}));
  const result = late.lookup('购物');
  const call = late.timers.get(1); assert.equal(call.ms, 6000); call.fn();
  assert.match((await result).message, /超时/);
});
