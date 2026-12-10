// Regression tests for HarmonyOS 1.3.18 lockscreen traffic-light continuity:
// persisted URI re-activation, transient cross-container IO tolerance,
// zero-latency nudge() on wake/reconnect, and background task resume push.
const { test } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const { stripTypeScriptTypes } = require('node:module');

const etsRoot = path.join(__dirname, '../harmony/entry/src/main/ets');
const recordTemplate = JSON.parse(fs.readFileSync(path.join(
  __dirname, '../release/redgreen-pilot-v6-harmony-1.3.0-20261201/verification/synthetic-fixtures/valid.json'
), 'utf8'));
const URI = 'file://docs/storage/Users/currentUser/Download/Navigation/Navigation-traffic.json';

function loadFiles(relPaths, globals) {
  const ctx = vm.createContext(Object.assign({
    console: { info() {}, warn() {}, error() {} },
    hilog: { info() {}, warn() {}, error() {} },
  }, globals));
  for (const rel of relPaths) {
    const src = fs.readFileSync(path.join(etsRoot, rel), 'utf8')
      .replace(/^import [\s\S]*?;\r?\n/gm, '')
      .replace(/^export\s+\{[^}]*\}\s+from\s+[^;]+;\r?\n?/gm, '')
      .replace(/^export /gm, '');
    vm.runInContext(stripTypeScriptTypes(src, { mode: 'transform' }), ctx);
  }
  return ctx;
}

function makeValidRecord(wall, deltaMs, remainMs = 20000) {
  const sent = wall + deltaMs;
  return JSON.stringify({
    ...recordTemplate,
    source_last_req_ms: recordTemplate.source_last_req_ms + deltaMs,
    sent_elapsed_ms: recordTemplate.sent_elapsed_ms + deltaMs,
    sent_wall_ms: sent,
    published_wall_ms: sent,
    source_deadline_wall_ms: sent + 5000,
    source_age_at_publish_ms: 0,
    cross: {
      ...recordTemplate.cross,
      phases: [{ dir: 2, cur: 1, next: 2, cur_end_ms: sent + remainMs, next_end_ms: sent + remainMs + 25000 }],
    },
  });
}

test('TrafficPilotSharedFile re-activates persisted grant on lockscreen permission lapse without losing live updates', async () => {
  const baseWall = recordTemplate.sent_wall_ms;
  let nowMono = 20000;
  let nowWall = baseWall;
  let payload = makeValidRecord(baseWall, 0, 22000);
  let openMode = 'ok';
  let reactivateCalls = 0;
  let reactivateResult = true;
  let nextTimer = null;
  let nextDelay = -1;
  let offset = 0;
  const statuses = [];
  let sourceChanges = 0;

  const ctx = loadFiles(['model/NaviState.ets', 'navi/TrafficPilotLocalClient.ets', 'navi/TrafficPilotSharedFile.ets'], {
    monotonicMs: () => nowMono,
    Date: { now: () => nowWall },
    util: { TextDecoder: { create: () => ({ decodeToString: b => new TextDecoder().decode(b) }) } },
    setTimeout(fn, ms) { nextTimer = fn; nextDelay = ms; return 1; },
    clearTimeout() { nextTimer = null; },
    fileIo: {
      OpenMode: { READ_ONLY: 0 },
      WhenceType: { SEEK_SET: 0 },
      async open() {
        if (openMode === 'perm_once') {
          openMode = 'ok';
          throw { code: 13900001 };
        }
        if (openMode === 'perm_always') {
          throw { code: 13900001 };
        }
        return { fd: 10 + reactivateCalls };
      },
      async close() {},
      lseek() { offset = 0; },
      async read(_fd, buf) {
        const chunk = Buffer.from(payload).subarray(offset, offset + buf.byteLength);
        new Uint8Array(buf).set(chunk);
        offset += chunk.length;
        return chunk.length;
      },
    },
  });

  const Reader = vm.runInContext('TrafficPilotSharedFile', ctx);
  const CruiseTelemetry = vm.runInContext('CruiseTelemetry', ctx);
  const reader = new Reader();
  const settle = async () => {
    for (let i = 0; i < 40 && !nextTimer; i++) await Promise.resolve();
  };

  assert.equal(reader.start(URI, (text, active) => statuses.push({ text, active }), undefined,
    () => { sourceChanges++; }, async () => { reactivateCalls++; return reactivateResult; }), true);
  await settle();
  assert.equal(sourceChanges, 1);

  // Lockscreen revokes temporary URI grant: reader reactivates persisted policy and reads the newer file seamlessly
  nowMono += 1000; nowWall += 1000;
  payload = makeValidRecord(baseWall, 1000, 18000);
  openMode = 'perm_once';
  const fn1 = nextTimer; nextTimer = null; fn1();
  await settle();
  assert.equal(reactivateCalls, 1);
  assert.equal(sourceChanges, 2);
  const sample = new CruiseTelemetry();
  reader.applyTo(sample, nowMono, 2);
  assert.equal(sample.lightSeconds, 18);
  assert.equal(statuses.at(-1).active, true);

  // If reactivation also fails while an open FD exists, fall back cleanly to the open FD instead of stopping
  nowMono += 1000; nowWall += 1000;
  payload = makeValidRecord(baseWall, 2000, 17000);
  openMode = 'perm_always';
  reactivateResult = false;
  const fn2 = nextTimer; nextTimer = null; fn2();
  await settle();
  assert.equal(reactivateCalls, 2);
  assert.equal(statuses.at(-1).active, true);
  assert.match(statuses.at(-1).text, /系统暂不允许重开/);
  reader.stop();
});

test('TrafficPilotSharedFile survives transient cross-container IO errors and stops only after 8 consecutive failures', async () => {
  const baseWall = recordTemplate.sent_wall_ms;
  let nowMono = 20000;
  let nowWall = baseWall;
  let payload = makeValidRecord(baseWall, 0, 25000);
  let failCode = 0;
  let nextTimer = null;
  let offset = 0;
  const statuses = [];

  const ctx = loadFiles(['model/NaviState.ets', 'navi/TrafficPilotLocalClient.ets', 'navi/TrafficPilotSharedFile.ets'], {
    monotonicMs: () => nowMono,
    Date: { now: () => nowWall },
    util: { TextDecoder: { create: () => ({ decodeToString: b => new TextDecoder().decode(b) }) } },
    setTimeout(fn) { nextTimer = fn; return 1; },
    clearTimeout() { nextTimer = null; },
    fileIo: {
      OpenMode: { READ_ONLY: 0 },
      WhenceType: { SEEK_SET: 0 },
      async open() {
        if (failCode !== 0) throw { code: failCode };
        return { fd: 3 };
      },
      async close() {},
      lseek() { offset = 0; },
      async read(_fd, buf) {
        const chunk = Buffer.from(payload).subarray(offset, offset + buf.byteLength);
        new Uint8Array(buf).set(chunk);
        offset += chunk.length;
        return chunk.length;
      },
    },
  });

  const Reader = vm.runInContext('TrafficPilotSharedFile', ctx);
  const reader = new Reader();
  const settle = async () => {
    for (let i = 0; i < 40 && !nextTimer; i++) await Promise.resolve();
  };

  reader.start(URI, (text, active) => statuses.push({ text, active }));
  await settle();

  // 7 transient EBUSY/ENOENT/EBADF errors do NOT kill the bridge
  const transientCodes = [13900014, 13900002, 13900008, 13900015, 13900011, 13900010, 13900042];
  for (let i = 0; i < transientCodes.length; i++) {
    failCode = transientCodes[i];
    const fn = nextTimer; nextTimer = null; fn();
    await settle();
    assert.equal(statuses.at(-1).active, true);
    assert.ok(nextTimer, 'must schedule retry during transient lockscreen IO errors');
  }

  // Next read succeeds -> resets consecutive error counter
  failCode = 0;
  nowMono += 1000; nowWall += 1000;
  payload = makeValidRecord(baseWall, 1000, 15000);
  const okFn = nextTimer; nextTimer = null; okFn();
  await settle();
  assert.equal(statuses.at(-1).text, '共享文件数据有效');

  // 8 consecutive transient failures finally stop and notify the page
  failCode = 13900014;
  for (let i = 1; i <= 8; i++) {
    const fn = nextTimer; nextTimer = null; fn();
    for (let k = 0; k < 30; k++) await Promise.resolve();
  }
  assert.equal(statuses.at(-1).active, false);
  assert.equal(nextTimer, null);
});

test('nudge() triggers immediate poll in idle-wait and in-flight states for both shared-file and loopback clients', async () => {
  let openCount = 0;
  let releaseRead = null;
  const scheduled = [];
  const ctx = loadFiles(['model/NaviState.ets', 'navi/TrafficPilotLocalClient.ets', 'navi/TrafficPilotSharedFile.ets'], {
    monotonicMs: () => 20000,
    Date: { now: () => recordTemplate.sent_wall_ms },
    util: { TextDecoder: { create: () => ({ decodeToString: b => new TextDecoder().decode(b) }) } },
    setTimeout(fn, ms) { scheduled.push({ fn, ms }); return scheduled.length; },
    clearTimeout() {},
    fileIo: {
      OpenMode: { READ_ONLY: 0 },
      WhenceType: { SEEK_SET: 0 },
      async open() { openCount++; return { fd: 5 }; },
      async close() {},
      lseek() {},
      async read() {
        if (releaseRead) await new Promise(r => { releaseRead = r; });
        return 0;
      },
    },
    http: {
      RequestMethod: { GET: 0 },
      HttpDataType: { STRING: 0 },
      createHttp: () => ({
        async request() { return { responseCode: 204, header: {}, result: '' }; },
        destroy() {},
      }),
    },
  });

  // 1. Shared file nudge while waiting & while in-flight
  const Reader = vm.runInContext('TrafficPilotSharedFile', ctx);
  const reader = new Reader();
  reader.start(URI, () => {});
  for (let i = 0; i < 30; i++) await Promise.resolve();
  assert.equal(openCount, 1);
  assert.equal(scheduled.at(-1).ms, 450);

  // Nudge while idle-waiting fires immediately without waiting 450ms
  releaseRead = true;
  reader.nudge();
  for (let i = 0; i < 10; i++) await Promise.resolve();
  assert.equal(openCount, 2);

  // Nudge while in-flight queues a 0ms follow-up poll
  reader.nudge();
  const unlock = releaseRead;
  releaseRead = null;
  unlock();
  for (let i = 0; i < 30; i++) await Promise.resolve();
  assert.equal(scheduled.at(-1).ms, 0);
  reader.stop();

  // 2. Loopback client nudge while waiting
  const Local = vm.runInContext('TrafficPilotLocalClient', ctx);
  const local = new Local();
  const before = scheduled.length;
  local.start('a'.repeat(64), () => {});
  for (let i = 0; i < 30; i++) await Promise.resolve();
  assert.equal(scheduled.length, before + 1);
  local.nudge();
  for (let i = 0; i < 30; i++) await Promise.resolve();
  assert.equal(scheduled.length, before + 2);
  local.stop();
});

test('PilotFileBinding.reactivatePilotFile verifies persisted grant and activates cleanly', async () => {
  const grants = new Set([URI]);
  const calls = [];
  const ctx = loadFiles(['navi/PilotFileBinding.ets'], {
    preferences: { getPreferencesSync: () => ({ getSync: () => '', putSync() {}, flushSync() {} }) },
    fileShare: {
      OperationMode: { READ_MODE: 1 },
      async checkPersistentPermission(items) { calls.push('check'); return [grants.has(items[0].uri)]; },
      async activatePermission(items) { calls.push('activate'); if (!grants.has(items[0].uri)) throw new Error('denied'); },
    },
  });
  const reactivatePilotFile = vm.runInContext('reactivatePilotFile', ctx);
  assert.equal(await reactivatePilotFile(URI), true);
  assert.deepEqual(calls, ['check', 'activate']);

  grants.clear();
  assert.equal(await reactivatePilotFile(URI), false);
  assert.equal(await reactivatePilotFile('file://media/other'), false);
});

test('Index.ets wakes traffic-light relay on background resume and lockscreen transition while keeping EntryAbility hooks', () => {
  const indexSrc = fs.readFileSync(path.join(etsRoot, 'pages/Index.ets'), 'utf8');
  const abilitySrc = fs.readFileSync(path.join(etsRoot, 'entryability/EntryAbility.ets'), 'utf8');

  // EntryAbility publishes foreground/background transitions
  assert.match(abilitySrc, /AppStorage\.setOrCreate\('appInBackground',\s*true\)/);
  assert.match(abilitySrc, /AppStorage\.setOrCreate\('appInBackground',\s*false\)/);
  assert.match(abilitySrc, /AppStorage\.setOrCreate\('appLifecycleTick'/);

  // Index wires reactivatePilotFile, 800ms pumps, and lockscreen status card
  assert.match(indexSrc, /\(\)\s*=>\s*reactivatePilotFile\(uri\)/);
  assert.match(indexSrc, /this\.filePumpTimer\s*=\s*setInterval\([\s\S]*?,\s*800\)/);
  assert.match(indexSrc, /this\.pilotHttpPumpTimer\s*=\s*setInterval\([\s\S]*?,\s*800\)/);
  assert.match(indexSrc, /Text\('锁屏读秒保活'\)/);

  // Execute onAppLifecycleChange + onBackgroundActive in VM
  const lifeStart = indexSrc.indexOf('  private onAppLifecycleChange()');
  const lifeEnd = indexSrc.indexOf('  private async ensurePermission(', lifeStart);
  const activeStart = indexSrc.indexOf('  private onBackgroundActive =');
  const activeEnd = indexSrc.indexOf('  private observeBackgroundTask()', activeStart);
  assert.ok(lifeStart > 0 && lifeEnd > lifeStart && activeStart > 0 && activeEnd > activeStart);

  const classJs = stripTypeScriptTypes('class LockPage {\n' +
    indexSrc.slice(lifeStart, lifeEnd) + '\n' +
    indexSrc.slice(activeStart, activeEnd) + '\n}');
  const page = vm.runInNewContext(classJs + '\nnew LockPage()', {});

  const events = [];
  Object.assign(page, {
    pageActive: true,
    appInBackground: true,
    connected: true,
    pilotFileEnabled: true,
    pilotEnabled: false,
    cruiseActive: false,
    liveTimer: -1,
    backgroundTaskId: 88,
    backgroundMode: 1,
    backgroundSuspended: true,
    suspendReason: 14,
    pilotFile: { nudge: () => events.push('file_nudge') },
    trafficPilot: { nudge: () => events.push('http_nudge') },
    location: { refresh: () => events.push('loc_refresh') },
    canRelayPilotFile: () => page.pilotFileEnabled && page.connected,
    canRelayPilotHttp: () => false,
    desiredBackgroundMode: () => 1,
    publishLiveCruise: () => events.push('publish_ble'),
    syncBackgroundTask: () => events.push('sync_bg'),
    refreshNavigationLight: () => events.push('refresh_ui'),
    logBackgroundEvent: (e) => events.push('bg_' + e),
    describeBackgroundTask: () => events.push('describe_bg'),
  });

  // Locking phone flushes fresh traffic light frame and ensures continuous task is running
  page.onAppLifecycleChange();
  assert.deepEqual(events, ['file_nudge', 'publish_ble', 'sync_bg']);

  // Background continuous task resuming from OS suspend immediately nudges file and pushes to ESP32
  events.length = 0;
  page.onBackgroundActive({ id: 88 });
  assert.equal(page.backgroundSuspended, false);
  assert.deepEqual(events, ['bg_active', 'describe_bg', 'file_nudge', 'publish_ble']);
});
