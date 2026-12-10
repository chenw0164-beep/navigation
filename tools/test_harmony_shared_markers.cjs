// Run with Node 24+ against the production ArkTS and archived Android writer records.
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const { stripTypeScriptTypes } = require('node:module');
const test = require('node:test');

const project = path.resolve(__dirname, '..');
const fixtures = path.join(project, 'release/redgreen-pilot-v6-harmony-1.3.0-20261201/verification/synthetic-fixtures');
const sdk = vm.createContext({});
function loadArkTS(file, context = sdk) {
  const source = fs.readFileSync(path.join(project, 'harmony/entry/src/main/ets', file), 'utf8')
    .replace(/^import [^\n]*\n/gm, '').replace(/^export /gm, '');
  vm.runInContext(stripTypeScriptTypes(source, { mode: 'transform' }), context);
}
loadArkTS('navi/TrafficPilotLocalClient.ets');
const Policy = vm.runInContext('TrafficPilotLocalPolicy', sdk);
const State = vm.runInContext('SharedPilotResult', sdk);
const get = (file) => fs.readFileSync(path.join(fixtures, file), 'utf8');
const valid = JSON.parse(get('valid.json'));
const marker = JSON.parse(get('stopped_marker.json'));
const at = valid.published_wall_ms;
const cold = { ...marker, sent_elapsed_ms: -1, sent_wall_ms: 0, source_last_req_ms: 0 };

function sharedMarker(sample, publishedMs, reason = 'SOURCE_REGRESSED') {
  return { ...sample, published_wall_ms: publishedMs, sdk_status: reason === 'SAME_SOURCE_EXPIRED' ? 1 : 2,
    writer_reason: reason, cross: null, source_age_at_publish_ms: -1, source_deadline_wall_ms: 0 };
}

test('v7.1/v7.7 live SAME_SOURCE_EXPIRED and SOURCE_REGRESSED continue an active crossing up to 180s without moving phases', () => {
  const p = new Policy();
  const notes = [];
  const publish = (packet, t) => p.acceptSharedFile(JSON.stringify(packet), at + t, 20000 + t,
    (_stamp, changed, reason) => notes.push([changed, reason]));
  const sample = (t) => {
    const s = { speedTenths: 0, lightSeconds: -1, limitKph: -1, lightUntilMs: 0 };
    p.applyTo(s, 20000 + t, 2);
    return [s.speedTenths, s.lightSeconds, s.limitKph, s.lightUntilMs];
  };
  const fresh = { ...valid, writer_reason: 'FRESH', cross: { ...valid.cross, phases: [
    { dir: 2, cur: 1, next: 3, cur_end_ms: at + 210600, next_end_ms: at + 213600 }] } };
  const next = { ...fresh, source_last_req_ms: fresh.source_last_req_ms + 4700,
    sent_elapsed_ms: fresh.sent_elapsed_ms + 4700, sent_wall_ms: at + 4700,
    published_wall_ms: at + 4700, source_deadline_wall_ms: at + 9700 };
  assert.equal(publish(fresh, 0), State.VALID);
  assert.deepEqual(sample(0), [0, 211, 60, 25000]);
  assert.deepEqual(sample(3000), [0, 208, 60, 25000]);
  // Fresh SOURCE_REGRESSED publication advances the 5s liveness window without moving cur_end_ms.
  assert.equal(publish(sharedMarker(fresh, at + 3500), 3500), State.REGRESSION_IGNORED);
  assert.deepEqual(sample(3500), [0, 208, 60, 28500]);
  // Re-reading the same unmodified publication must not churn or extend the lease.
  assert.equal(publish(sharedMarker(fresh, at + 3500), 3950), State.REGRESSION_IGNORED);
  assert.deepEqual(sample(3950), [0, 207, 60, 28500]);
  // New server sample resets the 180s continuation ceiling to 24700 + 180000 = 204700.
  assert.equal(publish(next, 4700), State.VALID);
  assert.deepEqual(sample(4700), [0, 206, 60, 29700]);
  // Fresh FRESH re-publish at t=8700 bridges across the 5.0s mark (t=9750) cleanly.
  const nextTick4 = { ...next, published_wall_ms: at + 8700, source_age_at_publish_ms: 4000 };
  assert.equal(publish(nextTick4, 8700), State.VALID);
  assert.deepEqual(sample(8700), [0, 202, 60, 33700]);
  assert.equal(publish(nextTick4, 9750), State.VALID);
  assert.deepEqual(sample(9750), [0, 201, 60, 33700]);
  // Live SAME_SOURCE_EXPIRED and SOURCE_REGRESSED heartbeats continue smoothly across 25s..180s.
  assert.equal(publish(sharedMarker(next, at + 10000, 'SAME_SOURCE_EXPIRED'), 10000), State.VALID);
  assert.deepEqual(sample(10000), [0, 201, 60, 35000]);
  assert.equal(publish(sharedMarker(next, at + 14000, 'SOURCE_REGRESSED'), 14000), State.REGRESSION_IGNORED);
  assert.deepEqual(sample(14000), [0, 197, 60, 39000]);
  assert.equal(publish(sharedMarker(next, at + 120000, 'SAME_SOURCE_EXPIRED'), 120000), State.VALID);
  assert.deepEqual(sample(120000), [0, 91, 60, 145000]);
  // Approaching 180s cap (t=184700): lease is strictly clamped at 204700.
  assert.equal(publish(sharedMarker(next, at + 181000, 'SAME_SOURCE_EXPIRED'), 181000), State.VALID);
  assert.deepEqual(sample(181000), [0, 30, 60, 204700]);
  assert.equal(publish(sharedMarker(next, at + 184700, 'SAME_SOURCE_EXPIRED'), 184700), State.EXPIRED);
  assert.deepEqual(sample(184700), [0, -1, -1, 0]);
  assert.equal(publish({ ...next, published_wall_ms: at + 184800 }, 184800), State.EXPIRED);
  assert.deepEqual(notes.slice(0, 7), [[true, 'FRESH'], [true, 'SOURCE_REGRESSED'], [false, 'SOURCE_REGRESSED'],
    [true, 'FRESH'], [true, 'FRESH'], [false, 'FRESH'], [true, 'SAME_SOURCE_EXPIRED']]);

  // An unseen SOURCE_REGRESSED marker before FRESH must NOT blacklist that generation.
  const race = new Policy();
  assert.equal(race.acceptSharedFile(JSON.stringify(sharedMarker(next, at + 5200, 'SOURCE_REGRESSED')),
    at + 5200, 25200), State.WAITING);
  assert.equal(race.acceptSharedFile(JSON.stringify({ ...next, published_wall_ms: at + 6200,
    source_age_at_publish_ms: 1500 }), at + 6200, 26200), State.VALID);
  const raceSnap = { lightSeconds: -1, limitKph: -1 };
  race.applyTo(raceSnap, 26200, 2);
  assert.deepEqual([raceSnap.lightSeconds, raceSnap.limitKph, raceSnap.lightStatus], [205, 60, 2]);

  // If the Android writer stops publishing (frozen file), continuation strictly expires in 5s.
  const frozen = new Policy();
  assert.equal(frozen.acceptSharedFile(JSON.stringify(fresh), at, 20000), State.VALID);
  assert.equal(frozen.acceptSharedFile(JSON.stringify(sharedMarker(fresh, at + 4000, 'SAME_SOURCE_EXPIRED')),
    at + 4000, 24000), State.VALID);
  assert.equal(frozen.hasFreshSource(28999), true);
  assert.equal(frozen.acceptSharedFile(JSON.stringify(sharedMarker(fresh, at + 4000, 'SAME_SOURCE_EXPIRED')),
    at + 9000, 29000), State.EXPIRED);
  assert.equal(frozen.hasFreshSource(29000), false);
});

test('continuation clears immediately on NO_USABLE_CROSS, SDK_ERROR, STOP, SOURCE_EXPIRED, or ended phases without limit', () => {
  const noLimit = { ...valid, writer_reason: 'FRESH', cross: { ...valid.cross, spd_limit_kph: -1,
    phases: [{ dir: 2, cur: 1, next: 2, cur_end_ms: at + 3000, next_end_ms: at + 6000 }] } };
  const p = new Policy();
  assert.equal(p.acceptSharedFile(JSON.stringify(noLimit), at, 20000), State.VALID);
  assert.equal(p.acceptSharedFile(JSON.stringify(sharedMarker(noLimit, at + 5000, 'SAME_SOURCE_EXPIRED')),
    at + 5000, 25000), State.VALID);
  assert.equal(p.acceptSharedFile(JSON.stringify(sharedMarker(noLimit, at + 6000, 'SAME_SOURCE_EXPIRED')),
    at + 6000, 26000), State.EXPIRED);
  assert.equal(p.hasFreshSource(26000), false);

  for (const [reason, status, expected] of [
    ['NO_USABLE_CROSS', -1, State.WAITING],
    ['SDK_ERROR', 5, State.WAITING],
    ['STOP', 2, State.WAITING],
    ['BASELINE', 2, State.WAITING],
    ['SOURCE_EXPIRED', 1, State.EXPIRED],
  ]) {
    const q = new Policy();
    assert.equal(q.acceptSharedFile(JSON.stringify({ ...valid, writer_reason: 'FRESH' }), at, 20000), State.VALID);
    assert.equal(q.acceptSharedFile(JSON.stringify(sharedMarker(valid, at + 5000, 'SAME_SOURCE_EXPIRED')),
      at + 5000, 25000), State.VALID);
    const clearPacket = { ...sharedMarker(valid, at + 6000, reason), sdk_status: status };
    assert.equal(q.acceptSharedFile(JSON.stringify(clearPacket), at + 6000, 26000), expected, reason);
    assert.equal(q.hasFreshSource(26000), false, reason);
  }
});

test('regression requires both original clocks, a proven active generation, and an unexpired phase', () => {
  const m = sharedMarker(valid, at + 100);
  for (const altered of [{ source_last_req_ms: valid.source_last_req_ms + 1 },
    { sent_elapsed_ms: valid.sent_elapsed_ms + 1 }, { sent_wall_ms: valid.sent_wall_ms + 1 },
    { sdk_status: -1 }, { writer_reason: 'STOP' }, { writer_reason: 'NO_USABLE_CROSS' },
    { writer_reason: 'SDK_ERROR' }, { writer_reason: 'SOURCE_EXPIRED' }, { writer_reason: 'SAME_SOURCE_EXPIRED' }]) {
    const p = new Policy();
    assert.equal(p.acceptSharedFile(JSON.stringify(valid), at, 20000), State.VALID);
    const actual = p.acceptSharedFile(JSON.stringify({ ...m, ...altered }), at + 100, 20100);
    assert.ok(actual === State.WAITING || actual === State.EXPIRED);
    assert.equal(p.hasFreshSource(20100), false);
    p.acceptSharedFile(JSON.stringify({ ...m, published_wall_ms: at + 105 }), at + 105, 20105);
    p.acceptSharedFile(JSON.stringify({ ...valid, published_wall_ms: at + 120 }), at + 120, 20120);
    assert.equal(p.hasFreshSource(20120), false);
  }
  const p = new Policy();
  assert.equal(p.acceptSharedFile(JSON.stringify(m), at + 100, 20100), State.WAITING);
  const short = { ...valid, source_last_req_ms: valid.source_last_req_ms + 1000,
    sent_elapsed_ms: valid.sent_elapsed_ms + 1000, sent_wall_ms: at + 1000,
    published_wall_ms: at + 1000, source_deadline_wall_ms: at + 6000,
    cross: { ...valid.cross, phases: [{ dir: 2, cur: 1, next: 2, cur_end_ms: at + 1500, next_end_ms: at + 2000 }] } };
  assert.equal(p.acceptSharedFile(JSON.stringify(short), at + 1000, 21000), State.VALID);
  for (const [t, expected] of [[1499, 2], [1500, 4], [2000, -1]]) {
    assert.equal(p.acceptSharedFile(JSON.stringify(sharedMarker(short, at + t)), at + t, 20000 + t), State.REGRESSION_IGNORED);
    const snapshot = { lightStatus: -1 };
    p.applyTo(snapshot, 20000 + t, 2);
    assert.equal(snapshot.lightStatus, expected);
  }
  const changed = { ...valid, source_last_req_ms: valid.source_last_req_ms + 2500, sent_elapsed_ms: valid.sent_elapsed_ms + 2500,
    sent_wall_ms: at + 2500, published_wall_ms: at + 2500, source_deadline_wall_ms: at + 7500,
    cross: { ...valid.cross, spd_limit_kph: 40, phases: [{ dir: 1, cur: 3, next: 1, cur_end_ms: at + 4300, next_end_ms: at + 7200 }] } };
  assert.equal(p.acceptSharedFile(JSON.stringify(changed), at + 2500, 22500), State.VALID);
  assert.equal(p.acceptSharedFile(JSON.stringify(sharedMarker(short, at + 2700)), at + 2700, 22700), State.OUT_OF_ORDER);
  const oldDirection = { lightStatus: -1, limitKph: -1 };
  p.applyTo(oldDirection, 22700, 2);
  assert.deepEqual([oldDirection.lightStatus, oldDirection.limitKph], [-1, 40]);
});

test('all archived Android writer samples keep their original valid/invalid light classification', () => {
  const samples = JSON.parse(get('manifest.json')).cases;
  for (const sample of samples) {
    const parser = new Policy();
    const status = parser.acceptSharedFile(get(sample.file), sample.read_wall_ms, 20000);
    assert.equal(status === State.VALID, sample.expected_valid, sample.file);
    assert.equal(parser.hasFreshSource(20000), sample.expected_valid, sample.file);
  }
});

test('cold start, stopped service, no crossing and SDK exception clear light/limit immediately', () => {
  for (const cleared of [cold, marker, JSON.parse(get('sdk_error.json')),
    { ...cold, sdk_status: -1 }, { ...marker, sdk_status: -1 }, { ...marker, sdk_status: 1 }]) {
    const parser = new Policy();
    const publications = [];
    const note = (stamp) => publications.push(stamp);
    assert.equal(parser.acceptSharedFile(JSON.stringify(valid), at, 20000, note), State.VALID);
    assert.equal(parser.acceptSharedFile(JSON.stringify(cleared), cleared.published_wall_ms, 20010, note), State.WAITING);
    const sample = { limitKph: -1, lightStatus: -1 };
    parser.applyTo(sample, 20010, 2);
    assert.deepEqual(sample, { limitKph: -1, lightStatus: -1 });
    assert.equal(parser.hasFreshSource(20010), false);
    assert.deepEqual(publications, [at, cleared.published_wall_ms]);
    assert.notEqual(parser.acceptSharedFile(JSON.stringify(valid), at + 30, 20030), State.VALID);
    const next = { ...valid, sent_elapsed_ms: cleared.sent_elapsed_ms + 20000, source_last_req_ms: cleared.source_last_req_ms + 20000,
      sent_wall_ms: at + 11000, published_wall_ms: at + 11000, source_deadline_wall_ms: at + 16000 };
    assert.equal(parser.acceptSharedFile(JSON.stringify(next), at + 11000, 40000), State.VALID);
  }
});

test('partial, future, contradictory or malformed records do not supply or extend lights', () => {
  const cases = [
    '{', { ...cold, sent_elapsed_ms: 0 }, { ...cold, sent_wall_ms: at },
    { ...marker, source_last_req_ms: 0 }, { ...marker, source_age_at_publish_ms: 0 },
    { ...marker, source_deadline_wall_ms: at }, { ...marker, sdk_status: 0 },
    { ...marker, sent_wall_ms: at + 20 }, { ...marker, published_wall_ms: at + 101 },
    { ...valid, cross: null }, { ...valid, sdk_status: 1 }, { ...valid, source_last_req_ms: 0 },
    { ...valid, source_age_at_publish_ms: -1 }, { ...valid, published_wall_ms: at + 101 },
    { ...marker, sdk_status: '-1' }, { ...marker, sdk_status: 2147483648 }
  ];
  for (const part of cases) {
    const bytes = typeof part === 'string' ? part : JSON.stringify(part);
    for (const primed of [false, true]) {
      const p = new Policy();
      if (primed) assert.equal(p.acceptSharedFile(JSON.stringify(valid), at, 20000), State.VALID);
      assert.equal(p.acceptSharedFile(bytes, at + 100, 20100, () => assert.fail('malformed publication')), State.INVALID, bytes);
      assert.equal(p.hasFreshSource(25000), false);
    }
  }
});

test('shared sentinel grammar cannot be used on the original loopback transport', () => {
  const p = new Policy();
  assert.equal(p.accept(JSON.stringify(cold), 0, 20000, 1), false);
  const { shared_v, source_age_at_publish_ms, source_deadline_wall_ms, published_wall_ms, ...wire } = valid;
  wire.cross = { ...wire.cross, lon_e7: 10000000, lat_e7: 10000000 };
  assert.equal(p.accept(JSON.stringify(wire), 0, 20000, 1), true);
  assert.equal(p.hasFreshSource(20050), true);
  const invalid = { ...wire, sdk_status: 2, cross: null };
  assert.equal(p.accept(JSON.stringify(invalid), 0, 20100, 1), true);
  assert.equal(p.hasFreshSource(20100), false);
});

test('an older clear or expired generation cannot revoke a current lamp; a new clear still wins', () => {
  const p = new Policy();
  const later = { ...valid, source_last_req_ms: valid.source_last_req_ms + 4100,
    sent_elapsed_ms: valid.sent_elapsed_ms + 4100, sent_wall_ms: at + 4100,
    published_wall_ms: at + 4100, source_deadline_wall_ms: at + 9100 };
  assert.equal(p.acceptSharedFile(JSON.stringify(later), at + 4500, 24500), State.VALID);
  const stale = [marker, cold, valid, { ...marker, published_wall_ms: at + 5100 }];
  for (const packet of stale) {
    assert.equal(p.acceptSharedFile(JSON.stringify(packet), at + 5200, 25200,
      () => assert.fail('obsolete publication notified the relay')), State.OUT_OF_ORDER);
    assert.equal(p.hasFreshSource(25200), true);
  }
  const newerClear = { ...cold, published_wall_ms: at + 5400 };
  const changes = [];
  const note = (_time, changed) => changes.push(changed);
  assert.equal(p.acceptSharedFile(JSON.stringify(newerClear), at + 5400, 25400, note), State.WAITING);
  assert.equal(p.hasFreshSource(25400), false);
  assert.equal(p.acceptSharedFile(JSON.stringify(newerClear), at + 5500, 25500, note), State.WAITING);
  assert.deepEqual(changes, [true, false]);
  assert.equal(p.acceptSharedFile(JSON.stringify(later), at + 5500, 25500, note), State.OUT_OF_ORDER);
  assert.equal(p.hasFreshSource(25500), false);
});

test('a file poll delivers a newly proven lamp or clear without waiting for the next cruise tick', async () => {
  let now = 20100;
  let payload = valid;
  let nextPoll;
  const ctx = vm.createContext({
    hilog: { info() {} }, monotonicMs: () => now, Date: { now: () => at + now - 20000 },
    util: { TextDecoder: { create: () => ({ decodeToString: bytes => new TextDecoder().decode(bytes) }) } },
    setTimeout: fn => { nextPoll = fn; return 1; }, clearTimeout: () => { nextPoll = undefined; },
    fileIo: { OpenMode: { READ_ONLY: 0 }, WhenceType: { SEEK_SET: 0 }, open: async () => ({ fd: 9 }),
      close: async () => {}, lseek() { this.offset = 0; }, async read(_fd, buffer) {
        const part = Buffer.from(JSON.stringify(payload)).subarray(this.offset, this.offset + buffer.byteLength);
        new Uint8Array(buffer).set(part); this.offset += part.length; return part.length;
      } }
  });
  loadArkTS('navi/TrafficPilotLocalClient.ets', ctx);
  loadArkTS('navi/TrafficPilotSharedFile.ets', ctx);
  const reader = vm.runInContext('new TrafficPilotSharedFile()', ctx);
  const updates = [];
  const onChange = () => {
    const sample = { lightStatus: -1, limitKph: -1 };
    reader.applyTo(sample, now, 2);
    updates.push([now, sample.lightStatus, sample.lightUntilMs || 0]);
  };
  const settle = async () => {
    for (let i = 0; i < 40 && !nextPoll; i++) await Promise.resolve();
    assert.equal(typeof nextPoll, 'function');
  };
  const poll = async (when, record) => {
    now = when; payload = record;
    const fn = nextPoll; nextPoll = undefined; fn(); await settle();
  };
  assert.ok(reader.start('file://docs/storage/Users/currentUser/Download/test.json', () => {}, undefined, onChange));
  await settle();
  await poll(22400, { ...valid, published_wall_ms: at + 2010, source_age_at_publish_ms: 2010 });
  const fresh = { ...valid, source_last_req_ms: valid.source_last_req_ms + 4100,
    sent_elapsed_ms: valid.sent_elapsed_ms + 4100, sent_wall_ms: at + 4100,
    published_wall_ms: at + 4100, source_deadline_wall_ms: at + 9100 };
  // Cruise sends at t=4300 and 5300. The old lease ends at 5000; B is ready at 4750.
  await poll(24750, fresh);
  await poll(25050, fresh);
  await poll(25100, marker);
  await poll(25450, { ...cold, published_wall_ms: at + 5400 });
  await poll(25800, { ...cold, published_wall_ms: at + 5700 });
  await poll(25900, fresh);
  assert.deepEqual(updates, [[20100, 2, 25000], [24750, 2, 29100], [25450, -1, 0]]);
  reader.stop();
});

test('automatic BLE recovery retains only an existing Bluetooth task for a live user session', () => {
  const src = fs.readFileSync(path.join(project, 'harmony/entry/src/main/ets/pages/Index.ets'), 'utf8');
  const begin = src.indexOf('  private canRelayPilotFile()');
  const end = src.indexOf('  private describeBackgroundTask()', begin);
  assert.ok(begin !== -1 && end > begin);
  const ctx = vm.createContext({});
  vm.runInContext(stripTypeScriptTypes('class BackgroundPolicy {' + src.slice(begin, end) + '}', {mode: 'transform'}), ctx);
  const page = vm.runInContext('new BackgroundPolicy()', ctx);
  let recovering = true;
  let tracking = false;
  let simulation = false;
  Object.assign(page, { pageActive: true, simTimer: -1, connected: false, pilotFileEnabled: true, backgroundMode: 1,
    location: { isTracking: () => tracking }, sdk: { getMode: () => 'idle', isSimulation: () => simulation },
    ble: { isRecovering: () => recovering } });
  assert.equal(page.desiredBackgroundMode(), 1);
  assert.equal(page.canRelayPilotFile(), false);
  page.backgroundMode = 0;
  assert.equal(page.desiredBackgroundMode(), 0);
  page.backgroundMode = 3; tracking = true;
  assert.equal(page.desiredBackgroundMode(), 3);
  recovering = false;
  assert.equal(page.desiredBackgroundMode(), 2);
  page.connected = true;
  assert.equal(page.desiredBackgroundMode(), 3);
  assert.equal(page.canRelayPilotFile(), true);
  tracking = false; page.pilotFileEnabled = false;
  assert.equal(page.desiredBackgroundMode(), 0);
  simulation = true; tracking = true; page.pilotFileEnabled = true;
  assert.equal(page.desiredBackgroundMode(), 0);
  assert.equal(page.canRelayPilotFile(), false);
});

test('file diagnostics count advancing publications, sample ordinary polls and log lease transitions immediately', async () => {
  let now = at;
  let mono = 20000;
  let record = JSON.stringify(cold);
  let offset = 0;
  let writes = 31;
  let nextPoll;
  const messages = [];
  const waitForPoll = async () => {
    for (let turn = 0; turn < 30 && !nextPoll; turn++) await Promise.resolve();
    assert.equal(typeof nextPoll, 'function');
  };
  Object.assign(sdk, {
    hilog: { info: (...args) => messages.push(args.slice(3)) },
    monotonicMs: () => mono,
    Date: { now: () => now },
    util: { TextDecoder: { create: () => ({ decodeToString: (bytes) => new TextDecoder().decode(bytes) }) } },
    setTimeout: (fn) => { nextPoll = fn; return 1; },
    clearTimeout: () => { nextPoll = undefined; },
    fileIo: {
      OpenMode: { READ_ONLY: 0 }, WhenceType: { SEEK_SET: 0 },
      open: async () => ({ fd: 9 }), close: async () => {}, lseek: () => { offset = 0; },
      read: async (_fd, buffer) => {
        const available = Buffer.from(record).subarray(offset, offset + buffer.byteLength);
        new Uint8Array(buffer).set(available);
        offset += available.length;
        return available.length;
      }
    }
  });
  loadArkTS('navi/TrafficPilotSharedFile.ets');
  const Reader = vm.runInContext('TrafficPilotSharedFile', sdk);
  const reader = new Reader();
  const uri = 'file://docs/storage/Users/currentUser/Download/test.json';
  const start = () => reader.start(uri, () => {}, () => writes);
  const step = async (dt, payload) => {
    now += dt; mono += dt; record = payload; writes++;
    const poll = nextPoll; nextPoll = undefined; poll();
    await waitForPoll();
  };
  now = cold.published_wall_ms;
  assert.ok(start());
  await waitForPoll();
  assert.deepEqual(messages.at(-1), ['WAITING', String(now), 1, 0, 'UNKNOWN', 'UNKNOWN=1']);
  await step(5000, record);
  assert.equal(messages.length, 1);
  const advanced = { ...cold, published_wall_ms: now + 5000, writer_reason: 'NO_USABLE_CROSS' };
  await step(5000, JSON.stringify(advanced));
  assert.deepEqual(messages.at(-1), ['WAITING', String(now), 2, 2, 'NO_USABLE_CROSS', 'UNKNOWN=1,NO_USABLE_CROSS=1']);
  await step(10000, '{');
  assert.deepEqual(messages.at(-1), ['INVALID', String(advanced.published_wall_ms), 2, 3, 'NO_USABLE_CROSS', 'UNKNOWN=1,NO_USABLE_CROSS=1']);
  await step(10000, '');
  assert.deepEqual(messages.at(-1), ['EMPTY', String(advanced.published_wall_ms), 2, 4, 'NO_USABLE_CROSS', 'UNKNOWN=1,NO_USABLE_CROSS=1']);
  const sparseLogs = messages.length;
  const reasons = ['SDK_ERROR', 'SDK_ERROR', 'SAME_SOURCE_EXPIRED', 'SDK_ERROR', 'NO_USABLE_CROSS'];
  for (const why of reasons) await step(1000, JSON.stringify({ ...cold, published_wall_ms: now + 1000, writer_reason: why }));
  assert.equal(messages.length, sparseLogs);
  await step(5000, JSON.stringify({ ...cold, published_wall_ms: now + 5000, writer_reason: 'NO_USABLE_CROSS' }));
  assert.equal(messages.at(-1).at(-1), 'UNKNOWN=1,NO_USABLE_CROSS=2,SDK_ERROR=2,SAME_SOURCE_EXPIRED=1');
  reader.stop();
  assert.equal(nextPoll, undefined);
  assert.ok(start());
  await waitForPoll();
  assert.deepEqual(messages.at(-1), ['WAITING', String(now), 1, 0, 'NO_USABLE_CROSS', 'NO_USABLE_CROSS=1']);
  const source = { ...valid, writer_reason: 'FRESH', sent_elapsed_ms: mono + 100, sent_wall_ms: now + 100,
    published_wall_ms: now + 100, source_deadline_wall_ms: now + 5100 };
  await step(100, JSON.stringify(source));
  await step(900, JSON.stringify(sharedMarker(source, now + 900)));
  assert.deepEqual(messages.at(-1), ['REGRESSION_IGNORED', String(now), 3, 2, 'SOURCE_REGRESSED',
    'NO_USABLE_CROSS=1,FRESH=1,SOURCE_REGRESSED=1']);
  const kept = messages.length;
  await step(900, JSON.stringify(sharedMarker(source, now + 900)));
  assert.equal(messages.length, kept);
  await step(3200, JSON.stringify(sharedMarker(source, now + 3200, 'SAME_SOURCE_EXPIRED')));
  // Fresh SAME_SOURCE_EXPIRED stays VALID (continued); SOURCE_EXPIRED triggers immediate EXPIRED diagnostic log.
  await step(1000, JSON.stringify({ ...sharedMarker(source, now + 1000, 'SOURCE_EXPIRED'), sdk_status: 1 }));
  assert.deepEqual(messages.at(-1), ['EXPIRED', String(now), 6, 5, 'SOURCE_EXPIRED',
    'NO_USABLE_CROSS=1,FRESH=1,SOURCE_REGRESSED=1,SAME_SOURCE_EXPIRED=1,SOURCE_EXPIRED=1']);
  reader.stop();
});

test('wire diagnostics are optional, bounded to known values and cannot extend the lamp lease', () => {
  for (const why of [undefined, null, 'SDK_ERROR', 'FRESH', 'user supplied text', { note: 'untrusted' }]) {
    const p = new Policy();
    let observed;
    assert.equal(p.acceptSharedFile(JSON.stringify({ ...valid, writer_reason: why }), at, 20000,
      (_t, _changed, reason) => { observed = reason; }), State.VALID);
    assert.equal(observed, ['SDK_ERROR', 'FRESH'].includes(why) ? why : 'UNKNOWN');
    assert.equal(p.acceptSharedFile(JSON.stringify({ ...valid, writer_reason: 'FRESH' }), at + 5000, 25000), State.EXPIRED);
    assert.equal(p.hasFreshSource(25000), false);
    assert.equal(p.acceptSharedFile(JSON.stringify({ ...cold, published_wall_ms: at + 5001, writer_reason: 'FRESH' }),
      at + 5001, 25001), State.WAITING);
    assert.equal(p.hasFreshSource(25001), false);
  }
});

test('BLE diagnostics count only fully submitted no-response frames in the current connection', async () => {
  const quiet = { warn() {} };
  sdk.util = { TextEncoder };
  sdk.console = quiet;
  sdk.ble = { GattWriteType: { WRITE_NO_RESPONSE: 7 } };
  loadArkTS('ble/BleClient.ets');
  const Client = vm.runInContext('BleClient', sdk);
  const client = new Client();
  client.waitMs = async () => {};
  client.bytesForAttempt = () => new Uint8Array(5);
  let written = 0;
  const gatt = { writeCharacteristicValue: async (_c, type) => { assert.equal(type, 7); written++; } };
  client.gatt = gatt;
  client.connected = true;
  await client.writeFrame(gatt, client.connectionEpoch, null, 2);
  assert.equal(written, 3);
  assert.equal(client.getCompletedNoResponseFrames(), 1);
  gatt.writeCharacteristicValue = async () => { if (++written === 5) throw { code: 2901003 }; };
  await client.writeFrame(gatt, client.connectionEpoch, null, 2);
  assert.equal(client.getCompletedNoResponseFrames(), 1);
  await client.writeFrame(gatt, client.connectionEpoch - 1, null, 2);
  assert.equal(client.getCompletedNoResponseFrames(), 1);
});

test('TrafficPilotSharedFile uses bounded 60ms fast retry on torn/empty reads and resets on valid payload', async () => {
  let now = 20100;
  let raw = JSON.stringify(valid);
  let nextPoll;
  const delays = [];
  const ctx = vm.createContext({
    hilog: { info() {} }, monotonicMs: () => now, Date: { now: () => at + now - 20000 },
    util: { TextDecoder: { create: () => ({ decodeToString: bytes => new TextDecoder().decode(bytes) }) } },
    setTimeout: (fn, ms) => { nextPoll = fn; delays.push(ms); return 1; }, clearTimeout: () => { nextPoll = undefined; },
    fileIo: { OpenMode: { READ_ONLY: 0 }, WhenceType: { SEEK_SET: 0 }, open: async () => ({ fd: 9 }),
      close: async () => {}, lseek() { this.offset = 0; }, async read(_fd, buffer) {
        const part = Buffer.from(raw).subarray(this.offset, this.offset + buffer.byteLength);
        new Uint8Array(buffer).set(part); this.offset += part.length; return part.length;
      } }
  });
  loadArkTS('navi/TrafficPilotLocalClient.ets', ctx);
  loadArkTS('navi/TrafficPilotSharedFile.ets', ctx);
  const reader = vm.runInContext('new TrafficPilotSharedFile()', ctx);
  const settle = async () => {
    for (let i = 0; i < 40 && !nextPoll; i++) await Promise.resolve();
    assert.equal(typeof nextPoll, 'function');
  };
  const step = async (nextRaw) => {
    raw = nextRaw; now += 60;
    const fn = nextPoll; nextPoll = undefined; fn(); await settle();
  };
  assert.ok(reader.start('file://docs/storage/Users/currentUser/Download/test.json', () => {}));
  await settle();           // initial valid -> 450ms
  await step('{');          // 1st torn read ('{') -> 60ms
  await step('');           // 2nd torn read ('') after active pub -> 60ms
  await step('{');          // 3rd consecutive torn read -> capped at 450ms
  await step(JSON.stringify(valid)); // valid -> resets retry budget, 450ms
  await step('{');          // fresh torn read after valid -> 60ms again
  assert.deepEqual(delays, [450, 60, 60, 450, 450, 60]);
  reader.stop();
});

test('v7.7 2s renewal stream stays continuously valid across 179s even with 995ms read lag, recovers from 1s glitch, and honors 180s stuck cap', () => {
  const p = new Policy();
  const baseGen = valid.source_last_req_ms;
  const baseMono = valid.sent_elapsed_ms;
  const makeFresh = (sec, genOffset, anchorSec) => ({
    ...valid,
    writer_reason: 'FRESH',
    source_last_req_ms: baseGen + genOffset,
    sent_elapsed_ms: baseMono + anchorSec * 1000,
    sent_wall_ms: at + anchorSec * 1000,
    published_wall_ms: at + sec * 1000,
    source_age_at_publish_ms: (sec - anchorSec) * 1000,
    source_deadline_wall_ms: at + anchorSec * 1000 + 5000,
    cross: {
      ...valid.cross,
      spd_limit_kph: 60,
      phases: [{ dir: 2, cur: 1, next: 3, cur_end_ms: at + 240000 + (sec % 2), next_end_ms: at + 270000 + (sec % 2) }]
    }
  });
  let genOffset = 0;
  let anchorSec = 0;
  for (let sec = 0; sec < 180; sec++) {
    if (sec > 0 && sec - anchorSec >= 2) {
      genOffset += 1;
      anchorSec = sec;
    }
    const pkt = makeFresh(sec, genOffset, anchorSec);
    // Simulate heavy 995ms cross-container read lag (exact 17:03:38 / 17:04:28 scenario).
    assert.equal(p.acceptSharedFile(JSON.stringify(pkt), at + sec * 1000 + 995, 20000 + sec * 1000 + 995),
      State.VALID, `v7.7 2s renewal must stay VALID at t=${sec}s with 995ms read lag`);
    assert.equal(p.hasFreshSource(20000 + sec * 1000 + 995), true);
  }
  // At t=180s, Bridge v7.7 stops renewing and emits SAME_SOURCE_EXPIRED -> HarmonyOS must expire immediately at 180s!
  const stuckExpired = sharedMarker(makeFresh(179, genOffset, anchorSec), at + 180000, 'SAME_SOURCE_EXPIRED');
  assert.equal(p.acceptSharedFile(JSON.stringify(stuckExpired), at + 180400, 20000 + 180400), State.EXPIRED);
  assert.equal(p.hasFreshSource(20000 + 180400), false);

  // Brief 1s NO_USABLE_CROSS glitch clears immediately and v7.7 reappearing with gen+1 recovers immediately.
  const q = new Policy();
  const initial = makeFresh(0, 0, 0);
  assert.equal(q.acceptSharedFile(JSON.stringify(initial), at + 200, 20200), State.VALID);
  const glitch = { ...sharedMarker(initial, at + 2000, 'NO_USABLE_CROSS'), sdk_status: 1 };
  assert.equal(q.acceptSharedFile(JSON.stringify(glitch), at + 2200, 22200), State.WAITING);
  assert.equal(q.hasFreshSource(22200), false);
  const recovered = makeFresh(3, 1, 3);
  assert.equal(q.acceptSharedFile(JSON.stringify(recovered), at + 3200, 23200), State.VALID);
  assert.equal(q.hasFreshSource(23200), true);
});

test('TrafficPilotSharedFile nudgeIfIdle wakes throttled polls and reports stalled writer after 10s', async () => {
  let now = 20000;
  let wall = at;
  let raw = JSON.stringify({ ...valid, published_wall_ms: wall });
  let nextPoll;
  let openCount = 0;
  const reports = [];
  const ctx = vm.createContext({
    hilog: { info() {} }, monotonicMs: () => now, Date: { now: () => wall },
    util: { TextDecoder: { create: () => ({ decodeToString: bytes => new TextDecoder().decode(bytes) }) } },
    setTimeout: fn => { nextPoll = fn; return 1; }, clearTimeout: () => { nextPoll = undefined; },
    fileIo: { OpenMode: { READ_ONLY: 0 }, WhenceType: { SEEK_SET: 0 },
      open: async () => { openCount++; return { fd: 9 }; },
      close: async () => {}, lseek() { this.offset = 0; }, async read(_fd, buffer) {
        const part = Buffer.from(raw).subarray(this.offset, this.offset + buffer.byteLength);
        new Uint8Array(buffer).set(part); this.offset += part.length; return part.length;
      } }
  });
  loadArkTS('navi/TrafficPilotLocalClient.ets', ctx);
  loadArkTS('navi/TrafficPilotSharedFile.ets', ctx);
  const reader = vm.runInContext('new TrafficPilotSharedFile()', ctx);
  const settle = async () => {
    for (let i = 0; i < 40 && !nextPoll; i++) await Promise.resolve();
    assert.equal(typeof nextPoll, 'function');
  };
  assert.ok(reader.start('file://docs/storage/Users/currentUser/Download/test.json', text => reports.push(text)));
  await settle();
  assert.equal(openCount, 1);
  assert.equal(reports.at(-1), '共享文件数据有效');

  // Within 900ms of last poll, nudgeIfIdle is a no-op.
  now += 400; wall += 400;
  reader.nudgeIfIdle(now, 900);
  await settle();
  assert.equal(openCount, 1);

  // If timer was throttled >= 900ms, nudgeIfIdle immediately triggers a poll.
  now += 600; wall += 600;
  reader.nudgeIfIdle(now, 900);
  await settle();
  assert.equal(openCount, 2);

  // Writer stops updating published_wall_ms (e.g. background container frozen): at +6s -> ordinary expired;
  // at +10.5s -> warns user that writer stopped updating.
  now += 5000; wall += 5000;
  reader.nudgeIfIdle(now, 900);
  await settle();
  assert.equal(reports.at(-1), '共享文件数据已过期，等待新灯态');

  now += 5000; wall += 5000;
  reader.nudgeIfIdle(now, 900);
  await settle();
  assert.equal(reports.at(-1), '红绿灯领航已停止写入，请切换唤醒红绿灯领航');
  assert.equal(reader.isWriterStalled(wall), true);
  assert.equal(reader.writerStallSeconds(wall), 11);

  // Also warns on stale WAITING marker (e.g. frozen while on NO_USABLE_CROSS).
  raw = JSON.stringify({ ...cold, published_wall_ms: at, writer_reason: 'NO_USABLE_CROSS' });
  now += 1000; wall += 1000;
  reader.nudgeIfIdle(now, 900);
  await settle();
  assert.equal(reports.at(-1), '红绿灯领航已停止写入，请切换唤醒红绿灯领航');
  assert.equal(reader.isWriterStalled(wall), true);

  // As soon as writer wakes up and writes a fresh publication, status recovers immediately.
  raw = JSON.stringify({
    ...valid,
    source_last_req_ms: valid.source_last_req_ms + 20000,
    sent_elapsed_ms: valid.sent_elapsed_ms + 20000,
    sent_wall_ms: wall,
    published_wall_ms: wall,
    source_deadline_wall_ms: wall + 5000,
    cross: {
      ...valid.cross,
      phases: [{ dir: 2, cur: 1, next: 3, cur_end_ms: wall + 30000, next_end_ms: wall + 60000 }]
    }
  });
  now += 1000; wall += 1000;
  reader.nudgeIfIdle(now, 900);
  await settle();
  assert.equal(reports.at(-1), '共享文件数据有效');
  assert.equal(reader.isWriterStalled(wall), false);
  assert.equal(reader.writerStallSeconds(wall), 0);
  reader.stop();
});

test('pre-reboot stale sent_elapsed_ms in BASELINE or container restart recovers cleanly and delivers red/yellow/green lights + speed limit', () => {
  // 1) Exact 2026-12-06 11:11 road-test reproduction:
  //    BASELINE/NO_USABLE_CROSS carried a huge pre-reboot sent_elapsed_ms (500,000,000),
  //    then the first real intersection arrived with current-boot sent_elapsed_ms (10,000,000).
  const p = new Policy();
  const oldGen = valid.source_last_req_ms;
  const staleBaseline = {
    ...marker,
    writer_reason: 'BASELINE',
    source_last_req_ms: oldGen,
    sent_elapsed_ms: 500000000,
    sent_wall_ms: at - 60000,
    published_wall_ms: at
  };
  assert.equal(p.acceptSharedFile(JSON.stringify(staleBaseline), at + 100, 20100), State.WAITING);

  // Verify red (1->2), green (2->4), yellow (3->8) + road speed limit all pass immediately after boot-clock drop.
  const phasesCheck = [
    { sdkCur: 1, wire: 2, limit: 60, dt: 1000 },
    { sdkCur: 2, wire: 4, limit: 80, dt: 2000 },
    { sdkCur: 3, wire: 8, limit: 50, dt: 3000 }
  ];
  for (const item of phasesCheck) {
    const tWall = at + item.dt;
    const tMono = 20000 + item.dt;
    const live = {
      ...valid,
      writer_reason: 'FRESH',
      source_last_req_ms: oldGen + item.dt,
      sent_elapsed_ms: 10000000 + item.dt,
      sent_wall_ms: tWall,
      published_wall_ms: tWall,
      source_age_at_publish_ms: 0,
      source_deadline_wall_ms: tWall + 5000,
      cross: {
        dist_m: 120,
        in_angle: 90,
        spd_limit_kph: item.limit,
        phases: [{ dir: 2, cur: item.sdkCur, next: 2, cur_end_ms: tWall + 20000, next_end_ms: tWall + 50000 }]
      }
    };
    assert.equal(p.acceptSharedFile(JSON.stringify(live), tWall + 150, tMono + 150), State.VALID);
    const sample = { lightStatus: -1, lightSeconds: -1, limitKph: -1, limitUntilMs: 0 };
    p.applyTo(sample, tMono + 150, 2);
    assert.equal(sample.lightStatus, item.wire, `sdkCur=${item.sdkCur} must map to wire=${item.wire}`);
    assert.equal(sample.lightSeconds, 20);
    assert.equal(sample.limitKph, item.limit);
  }

  // 2) Active stream -> malformed lower-elapsed packet must NOT clobber anchor; stale marker must STILL be OUT_OF_ORDER.
  const badReset = {
    ...valid,
    writer_reason: 'FRESH',
    source_last_req_ms: oldGen + 9000,
    sent_elapsed_ms: 500,
    sent_wall_ms: at + 9000,
    published_wall_ms: at + 9000,
    source_deadline_wall_ms: at + 999999 // mismatched deadline -> INVALID
  };
  assert.equal(p.acceptSharedFile(JSON.stringify(badReset), at + 9100, 29100), State.INVALID);
  const oldGenMarker = {
    ...marker,
    writer_reason: 'BASELINE',
    source_last_req_ms: oldGen,
    sent_elapsed_ms: 0,
    sent_wall_ms: at - 60000,
    published_wall_ms: at + 9200
  };
  assert.equal(p.acceptSharedFile(JSON.stringify(oldGenMarker), at + 9300, 29300), State.OUT_OF_ORDER);

  // 3) Idle Anco container restart (v7.6 sanitized BASELINE with sent_elapsed_ms=0, then new FRESH at sent_elapsed_ms=12000).
  const idleRebootBaseline = {
    ...marker,
    writer_reason: 'BASELINE',
    source_last_req_ms: oldGen + 3000,
    sent_elapsed_ms: 0,
    sent_wall_ms: at + 3000,
    published_wall_ms: at + 15000
  };
  assert.equal(p.acceptSharedFile(JSON.stringify(idleRebootBaseline), at + 15100, 35100), State.WAITING);
  const postRebootFresh = {
    ...valid,
    writer_reason: 'FRESH',
    source_last_req_ms: oldGen + 16000,
    sent_elapsed_ms: 12000,
    sent_wall_ms: at + 16000,
    published_wall_ms: at + 16000,
    source_age_at_publish_ms: 0,
    source_deadline_wall_ms: at + 21000,
    cross: {
      dist_m: 85,
      in_angle: 0,
      spd_limit_kph: 70,
      phases: [{ dir: 2, cur: 1, next: 2, cur_end_ms: at + 36000, next_end_ms: at + 66000 }]
    }
  };
  assert.equal(p.acceptSharedFile(JSON.stringify(postRebootFresh), at + 16100, 36100), State.VALID);
  const out = { lightStatus: -1, lightSeconds: -1, limitKph: -1, limitUntilMs: 0 };
  p.applyTo(out, 36100, 2);
  assert.deepEqual([out.lightStatus, out.lightSeconds, out.limitKph], [2, 20, 70]);
});

test('TrafficPilotSharedFile stop/start (toggle OFF->ON) resets policy clock anchors cleanly', async () => {
  let now = 20000;
  let wall = at;
  let raw = JSON.stringify({
    ...marker,
    writer_reason: 'BASELINE',
    source_last_req_ms: valid.source_last_req_ms,
    sent_elapsed_ms: 900000000,
    sent_wall_ms: wall,
    published_wall_ms: wall
  });
  let nextPoll;
  const ctx = vm.createContext({
    hilog: { info() {} }, monotonicMs: () => now, Date: { now: () => wall },
    util: { TextDecoder: { create: () => ({ decodeToString: bytes => new TextDecoder().decode(bytes) }) } },
    setTimeout: fn => { nextPoll = fn; return 1; }, clearTimeout: () => { nextPoll = undefined; },
    fileIo: { OpenMode: { READ_ONLY: 0 }, WhenceType: { SEEK_SET: 0 },
      open: async () => ({ fd: 9 }), close: async () => {}, lseek() { this.offset = 0; },
      async read(_fd, buffer) {
        const part = Buffer.from(raw).subarray(this.offset, this.offset + buffer.byteLength);
        new Uint8Array(buffer).set(part); this.offset += part.length; return part.length;
      } }
  });
  loadArkTS('navi/TrafficPilotLocalClient.ets', ctx);
  loadArkTS('navi/TrafficPilotSharedFile.ets', ctx);
  const reader = vm.runInContext('new TrafficPilotSharedFile()', ctx);
  const settle = async () => {
    for (let i = 0; i < 40 && !nextPoll; i++) await Promise.resolve();
    assert.equal(typeof nextPoll, 'function');
  };
  const states = [];
  assert.ok(reader.start('file://docs/storage/Users/currentUser/Download/test.json', t => states.push(t)));
  await settle();
  reader.stop();

  // After toggle OFF->ON, even a file with smaller sent_elapsed_ms and same/older generation than the
  // previous stopped session must be accepted cleanly as VALID.
  now += 2000; wall += 2000;
  raw = JSON.stringify({
    ...valid,
    writer_reason: 'FRESH',
    source_last_req_ms: valid.source_last_req_ms,
    sent_elapsed_ms: 5000,
    sent_wall_ms: wall,
    published_wall_ms: wall,
    source_age_at_publish_ms: 0,
    source_deadline_wall_ms: wall + 5000,
    cross: {
      dist_m: 60,
      in_angle: 0,
      spd_limit_kph: 50,
      phases: [{ dir: 2, cur: 2, next: 3, cur_end_ms: wall + 18000, next_end_ms: wall + 21000 }]
    }
  });
  assert.ok(reader.start('file://docs/storage/Users/currentUser/Download/test.json', t => states.push(t)));
  await settle();
  assert.equal(states.at(-1), '共享文件数据有效');
  const sample = { lightStatus: -1, lightSeconds: -1, limitKph: -1, limitUntilMs: 0 };
  reader.applyTo(sample, now, 2);
  assert.deepEqual([sample.lightStatus, sample.lightSeconds, sample.limitKph], [4, 18, 50]);
  reader.stop();
});
