const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const { stripTypeScriptTypes } = require('node:module');
const test = require('node:test');

const file = path.resolve(__dirname, '../harmony/entry/src/main/ets/navi/RecentDestinations.ets');
const code = stripTypeScriptTypes(fs.readFileSync(file, 'utf8').replace(/^import .*;\r?$/gm, '').replace(/^export /gm, ''));
const key = 'recent_destinations_v1';
const place = (id, fields = {}) => ({ id: 'POI' + id, name: '地点' + id, address: '地址' + id,
  latitude: 22 + id / 1000, longitude: 113 + id / 1000, ...fields });
const names = rows => Array.from(rows, row => row.name);

function session(disk) {
  let cached;
  const faults = { read: false, flush: false };
  const store = {
    getSync(k, fallback) { assert.equal(k, key); if (faults.read) throw Error(); return disk.value ?? fallback; },
    putSync(k, text) { assert.equal(k, key); cached = text; },
    flushSync() { if (faults.flush) throw Error(); disk.value = cached; },
  };
  const ctx = vm.createContext({ preferences: { getPreferencesSync(_ctx, opts) {
    assert.equal(opts.name, 'navigation_history'); return store;
  } } });
  vm.runInContext(code, ctx, { filename: file });
  return { faults, load: () => ctx.loadRecentDestinations({}), remember: p => ctx.rememberRecentDestination({}, p) };
}

test('five most recently visited destinations survive restart, reusing a POI moves it to first', () => {
  const disk = {}, f = session(disk);
  assert.equal(f.load().length, 0);
  for (let i = 1; i <= 6; i++) f.remember(place(i));
  assert.deepEqual(names(f.load()), ['地点6', '地点5', '地点4', '地点3', '地点2']);
  const rows = f.remember(place(3, { name: '新名称3', address: '', latitude: null, longitude: null }));
  assert.deepEqual(names(rows), ['新名称3', '地点6', '地点5', '地点4', '地点2']);
  assert.deepEqual([rows[0].latitude, rows[0].address], [22.003, '地址3']);
  rows[0].name = '外部修改'; rows.length = 1;
  assert.deepEqual(names(f.load()), names(session(disk).load()));
  assert.equal(f.load()[0].name, '新名称3');
});

test('coordinate-only, ID-only, and missing routes are distinguished; no origin or extraneous fields are written', () => {
  const disk = {}, f = session(disk);
  f.remember(place(1, { id: '', source: 'system', origin: 'PRIVATE_ORIGIN' }));
  const p = f.remember(place(1, { latitude: 22.001001 }));
  assert.equal(p.length, 1); assert.equal(p[0].id, 'POI1'); assert.equal(p[0].source, 'system');
  assert.equal(f.remember(place(2, { id: 'IDONLY', latitude: 0, longitude: 0 }))[0].latitude, null);
  for (const bad of [null, { name: '孤点' }, place(9, { name: '' }),
    place(9, { id: '', latitude: 98 }), place(8, { id: '', longitude: '114' })]) {
    assert.equal(f.remember(bad).length, 2);
  }
  assert.doesNotMatch(disk.value, /PRIVATE_ORIGIN|origin/);
  assert.equal(f.remember(place(99, { name: '地点1', address: '地址1' })).length, 3);
});

test('corrupt and partially corrupt on-device history recovers without preventing new visits', () => {
  for (const raw of ['{', 'null', '{}', 44]) {
    const disk = { value: raw }, f = session(disk);
    assert.equal(f.load().length, 0); f.remember(place(7));
    assert.deepEqual(names(session(disk).load()), ['地点7']);
  }
  const mixed = [null, place(2), false, place(2), { id: 'bad' }, place(1)];
  assert.deepEqual(names(session({ value: JSON.stringify(mixed) }).load()), ['地点2', '地点1']);
});

test('read/flush failures preserve session visits and merge older disk rows before the first successful flush', () => {
  const disk = { value: JSON.stringify([place(2), place(1)]) }, f = session(disk);
  f.faults.read = true; f.remember(place(3)); f.remember(place(4));
  assert.equal(JSON.parse(disk.value).length, 2);
  assert.deepEqual(names(f.load()), ['地点4', '地点3']);
  f.faults.read = false; f.faults.flush = true;
  assert.deepEqual(names(f.load()), ['地点4', '地点3', '地点2', '地点1']);
  f.remember(place(2)); assert.deepEqual(names(session(disk).load()), ['地点2', '地点1']);
  f.faults.flush = false;
  assert.deepEqual(names(f.load()), ['地点2', '地点4', '地点3', '地点1']);
  assert.deepEqual(names(session(disk).load()), names(f.load()));
});
