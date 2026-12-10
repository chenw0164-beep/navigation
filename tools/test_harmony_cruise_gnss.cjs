const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const { stripTypeScriptTypes } = require('node:module');
const test = require('node:test');

const file = path.resolve(__dirname, '../harmony/entry/src/main/ets/navi/NativeCruiseLocation.ets');
const production = stripTypeScriptTypes(fs.readFileSync(file, 'utf8')
  .replace(/^import .*;\r?$/gm, '').replace(/^export /gm, ''));

function fixture() {
  let now = 10000, id = 0;
  const timers = new Map(), logs = [], samples = [], attempts = [];
  const observers = { locationError: new Set(), locationEnabledChange: new Set(), satelliteStatusChange: new Set(), points: new Set() };
  const geo = {
    enabled: true, failCode: 0, switchObserverUnavailable: false, skyUnavailable: false,
    SatelliteAdditionalInfo: { SATELLITES_ADDITIONAL_INFO_USED_IN_FIX: 4 },
    UserActivityScenario: { NAVIGATION: 1 }, LocationSourceType: { GNSS: 1, NETWORK: 2, INDOOR: 3, RTK: 4 },
    LocationError: { LOCATING_FAILED_LOCATION_PERMISSION_DENIED: -2, LOCATING_FAILED_BACKGROUND_PERMISSION_DENIED: -3,
      LOCATING_FAILED_LOCATION_SWITCH_OFF: -4, LOCATING_FAILED_INTERNET_ACCESS_FAILURE: -5 },
    isLocationEnabled() { return this.enabled; },
    onLocationChange(req, cb) {
      assert.deepEqual([req.interval, req.locationScenario], [1, 1]);
      attempts.push(now); if (this.failCode) throw { code: this.failCode };
      observers.points.add(cb);
    },
    offLocationChange(cb) { observers.points.delete(cb); },
    on(type, cb) {
      if (type === 'locationEnabledChange' && this.switchObserverUnavailable) throw { code: 3301000 };
      if (type === 'satelliteStatusChange' && this.skyUnavailable) throw { code: 801 };
      observers[type].add(cb);
    },
    off(type, cb) { observers[type].delete(cb); },
  };
  const ctx = vm.createContext({ geoLocationManager: geo,
    systemDateTime: { TimeType: { STARTUP: 1 }, getUptime: () => now },
    hilog: { info: (_domain, tag, format, ...args) => logs.push([tag, format, ...args]) },
    setTimeout(fn, delay) { const task = ++id; timers.set(task, { fn, at: now + delay }); return task; },
    clearTimeout(task) { timers.delete(task); } });
  const tracker = vm.runInContext(production + '\nnew NativeCruiseLocation()', ctx, { filename: file });
  function advance(ms) {
    const end = now + ms;
    while (timers.size) {
      const [task, event] = [...timers.entries()].sort((a, b) => a[1].at - b[1].at)[0];
      if (event.at > end) break;
      now = event.at; timers.delete(task); event.fn();
    }
    now = end;
  }
  const point = (fields = {}) => ({ sourceType: 1, timeSinceBoot: now * 1000000, speed: 5, accuracy: 10,
    speedAccuracy: 1, ...fields });
  const send = (fields) => { for (const cb of [...observers.points]) cb(point(fields)); };
  const error = code => { for (const cb of [...observers.locationError]) cb(code); };
  const sky = (count, flags) => { for (const cb of [...observers.satelliteStatusChange]) cb({
    satellitesNumber: count, satelliteAdditionalInfo: flags }); };
  const setSwitch = enabled => {
    geo.enabled = enabled;
    for (const cb of [...observers.locationEnabledChange]) cb(enabled);
  };
  return { tracker, geo, timers, logs, samples, attempts, observers, advance, send, error, sky, point, setSwitch,
    now: () => now, start: () => tracker.start((v, t) => samples.push([v, t])) };
}

test('switch-off startup and loss are recoverable; only a live requested session can attach', () => {
  const f = fixture();
  f.geo.enabled = false;
  assert.equal(f.start(), false);
  f.advance(90000);
  assert.equal(f.attempts.length, 0);
  f.setSwitch(true);
  assert.equal(f.tracker.isTracking(), true);
  f.send({ speed: 0 });
  assert.deepEqual(f.samples.at(-1), [0, f.now()]);
  const oldPosition = [...f.observers.points][0];
  const oldError = [...f.observers.locationError][0];
  const oldSwitch = [...f.observers.locationEnabledChange][0];
  f.setSwitch(false);
  assert.equal(f.tracker.isTracking(), false);
  assert.equal(f.samples.at(-1)[0], -1);
  f.setSwitch(true);
  oldError(-2); oldPosition(f.point()); oldSwitch(false);
  assert.equal(f.tracker.isTracking(), true);
  assert.equal(f.samples.at(-1)[0], -1);
  f.advance(1); f.send();
  assert.equal(f.samples.at(-1)[0], 180);
  f.tracker.stop();
  oldSwitch(true); oldPosition(f.point()); oldError(-1); f.tracker.refresh(); f.advance(200000);
  assert.equal(f.timers.size, 0); assert.equal(f.attempts.length, 2);
  assert.equal(f.samples.at(-1)[0], -1);
});

test('a switch that cannot emit notifications is checked at a low frequency while disabled', () => {
  const f = fixture(); f.geo.enabled = false; f.geo.switchObserverUnavailable = true;
  f.start(); f.advance(30001); assert.equal(f.attempts.length, 0);
  f.geo.enabled = true; f.advance(30000);
  assert.equal(f.tracker.isTracking(), true); assert.equal(f.attempts.length, 1);
});

test('transient registration failures back off; duplicate starts never create parallel subscriptions', () => {
  const f = fixture(); f.geo.failCode = 3301000;
  assert.equal(f.start(), false);
  f.start(); f.advance(1999); assert.deepEqual(f.attempts, [10000]);
  f.advance(1); f.advance(4000); f.advance(8000); f.advance(16000); f.advance(30000);
  assert.deepEqual(f.attempts, [10000, 12000, 16000, 24000, 40000, 70000]);
  f.geo.failCode = 0; f.advance(30000);
  assert.equal(f.tracker.isTracking(), true); assert.equal(f.observers.points.size, 1);
  f.send(); f.error(-1); assert.equal(f.tracker.isTracking(), false);
  f.advance(2000); assert.equal(f.tracker.isTracking(), true);
  f.send(); assert.equal(f.samples.at(-1)[0], 180);
});

test('permission denial waits for an explicit foreground/grant check, including background permission errors', () => {
  const f = fixture(); f.geo.failCode = 201;
  assert.equal(f.start(), false); f.advance(160000); f.start(); f.setSwitch(true);
  assert.equal(f.attempts.length, 1);
  f.geo.failCode = 0; f.tracker.refresh(); assert.equal(f.tracker.isTracking(), true);
  f.error(-3); f.advance(160000);
  assert.equal(f.attempts.length, 2); assert.equal(f.tracker.isTracking(), false);
  f.tracker.refresh(); assert.equal(f.attempts.length, 3); assert.equal(f.tracker.isTracking(), true);
});

test('a silent GNSS stream recovers despite continuous network, stale, mock, and duplicate callbacks', () => {
  const f = fixture(); f.start(); f.send();
  const firstStamp = f.now(), oldPosition = [...f.observers.points][0], oldError = [...f.observers.locationError][0];
  for (let i = 0; i < 44; i++) {
    f.advance(1000); f.send({ sourceType: 2 }); f.send({ timeSinceBoot: firstStamp * 1000000 });
    f.send({ isFromMock: true }); f.send({ timeSinceBoot: (f.now() - 4000) * 1000000 });
  }
  assert.equal(f.attempts.length, 1); assert.equal(f.samples.at(-1)[0], -1);
  f.advance(3000); assert.equal(f.attempts.length, 1);
  for (let i = 0; i < 6; i++) { f.advance(20000); f.send({ sourceType: 2 }); }
  f.advance(15000); assert.equal(f.attempts.length, 2);
  f.advance(5000); oldError(-2); oldPosition(f.point()); assert.equal(f.samples.at(-1)[0], -1);
  assert.equal(f.tracker.isTracking(), true);
  f.advance(84999); assert.equal(f.attempts.length, 2);
  f.advance(4001); assert.equal(f.attempts.length, 3);
  f.send({ speed: 7 }); assert.equal(f.samples.at(-1)[0], 252);
});

test('original three-second deadline, equal speeds at new timestamps, and throttled diagnostics', () => {
  const f = fixture(); f.start(); f.advance(500); const at = f.now();
  f.send({ speed: 0, timeSinceBoot: (at - 200) * 1000000 });
  f.advance(1000); f.send({ speed: 0, sourceType: 4 });
  assert.deepEqual(f.samples.slice(-2), [[0, at - 200], [0, at + 1000]]);
  f.advance(1000); f.send({ speed: 88 }); f.send({ sourceType: 3 });
  f.advance(1999); assert.equal(f.samples.at(-1)[0], 0);
  f.advance(1); assert.equal(f.samples.at(-1)[0], -1);
  for (let i = 0; i < 14; i++) { f.advance(1000); f.send({ speed: 0 }); }
  const fixLogs = f.logs.filter(([, fmt]) => fmt.startsWith('event=fix'));
  assert.equal(fixLogs.length, 2); assert.ok(fixLogs[1][2] > fixLogs[0][2]);
});

test('a rejected fix does not mask a good one, and queued timers and switch events cannot cross sessions', () => {
  const f = fixture(); f.start(); f.advance(1000);
  f.send({ isFromMock: true });
  f.send({ speed: 9, timeSinceBoot: (f.now() - 100) * 1000000 });
  assert.equal(f.samples.at(-1)[0], 324);
  const staleTimers = Array.from(f.timers.values(), task => task.fn);
  const oldSwitch = [...f.observers.locationEnabledChange][0];
  f.tracker.stop(); f.advance(1000); f.start(); f.send({ speed: 3 });
  const calls = f.samples.length, attempts = f.attempts.length;
  for (const task of staleTimers) task();
  oldSwitch(false);
  assert.equal(f.samples.length, calls); assert.equal(f.attempts.length, attempts);
  assert.equal(f.samples.at(-1)[0], 108);
  assert.equal(f.tracker.isTracking(), true);
});

test('watchdog distinguishes no callbacks, network-only updates and unusable GNSS without logging positions', () => {
  const f = fixture();
  const diagnostics = event => f.logs.filter(([, , value]) => value === event).map(log => log.slice(3));
  f.start(); f.advance(45000);
  assert.deepEqual(diagnostics('watchdog'), [[0, 0, 'no_callback']]);
  f.advance(2000);
  for (let i = 0; i < 30; i++) { f.send({ sourceType: 2, latitude: 12.34567 }); f.advance(1000); }
  assert.deepEqual(diagnostics('rejected'), [[1, 0, 'network'], [11, 0, 'network'], [21, 0, 'network']]);
  f.advance(60000);
  assert.deepEqual(diagnostics('watchdog').at(-1), [30, 0, 'network']);
  f.advance(4000);
  f.send({ timeSinceBoot: (f.now() + 1) * 1000000 }); f.advance(10000);
  f.send({ timeSinceBoot: (f.now() - 3000) * 1000000 }); f.advance(10000);
  f.send({ speedAccuracy: 3.1, longitude: 76.54321 });
  assert.deepEqual(diagnostics('rejected').slice(-3), [[1, 1, 'future'], [2, 2, 'too_old'], [3, 3, 'speed_accuracy']]);
  f.advance(100000);
  assert.deepEqual(diagnostics('watchdog').at(-1), [3, 3, 'speed_accuracy']);
  assert.doesNotMatch(JSON.stringify(f.logs), /12\.34567|76\.54321|latitude|longitude/);
});

test('satellite gains preserve cold acquisition even beyond three minutes; the first real fix supplies speed', () => {
  const f = fixture(), summaries = [];
  f.tracker.setSatelliteListener(s => summaries.push(s)); f.start();
  assert.deepEqual(summaries, ['等待卫星状态']);
  f.sky(3, [1, 4, 5]); f.sky(3, [2, 5, 4]);
  assert.equal(summaries.at(-1), '可见 3 颗，参与定位 2 颗');
  assert.equal(summaries.length, 2);
  for (let i = 1; i <= 9; i++) {
    f.advance(19500); f.send({ sourceType: 2 }); f.sky(i, Array(i).fill(1));
  }
  f.advance(5500); f.error(-5);
  assert.equal(f.tracker.isTracking(), true); assert.equal(f.attempts.length, 1);
  assert.equal(f.samples.at(-1)[0], -1);
  f.send({ speed: 7, accuracy: 8 });
  assert.equal(f.samples.at(-1)[0], 252);
  const n = f.samples.length; f.sky(4); f.error(-5);
  assert.equal(summaries.at(-1), '可见 4 颗');
  assert.equal(f.samples.length, n);
  const oldSky = [...f.observers.satelliteStatusChange][0];
  f.tracker.stop(); oldSky({ satellitesNumber: 9, satelliteAdditionalInfo: Array(9).fill(4) });
  assert.equal(f.tracker.getSatelliteSummary(), '等待卫星状态');
  assert.equal(f.observers.satelliteStatusChange.size, 0);
});

test('stalled sky counts or a broken sky observer cannot mask dead GNSS or revive a stopped stream', () => {
  const f = fixture(); f.start();
  for (let i = 0; i < 12; i++) { f.sky(8, [4, 4]); f.advance(15000); }
  assert.equal(f.samples.at(-1)[0], -1);
  assert.equal(f.observers.satelliteStatusChange.size, 0);
  assert.equal(f.tracker.getSatelliteSummary(), '等待卫星状态');
  f.geo.skyUnavailable = true;
  f.advance(2000); f.send();
  assert.equal(f.samples.at(-1)[0], 180);
  assert.equal(f.tracker.isTracking(), true);
  f.tracker.stop();
});
