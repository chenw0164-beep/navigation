// Run production page policy with a controllable Harmony continuous-task service.
const { test } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const { stripTypeScriptTypes } = require('node:module');

const src = fs.readFileSync(path.resolve(__dirname, '../harmony/entry/src/main/ets/pages/Index.ets'), 'utf8');
function slice(first, next) {
  const a = src.indexOf(first), b = src.indexOf(next, a + first.length);
  assert.ok(a >= 0 && b > a, first);
  return src.slice(a, b);
}
const body = [
  slice('  onPageShow()', '  private applyPilotSource('),
  slice('  private desiredBackgroundMode()', '  private startLiveTracking()'),
  slice('  private async startNavi(', '  private async toggleCruise('),
  slice('  private syncRouteHealthTimer()', '  private publishLiveCruise('),
].join('\n');
const pageScript = stripTypeScriptTypes('class Page {' + body + '}');
const flush = () => new Promise(resolve => setImmediate(resolve));

function fixture() {
  const events = [], tasks = [], timers = new Map();
  let pendingGrant, waitForGrant = false, id = 0;
  const runtime = {
    ContinuousTaskCancelReason: { USER_CANCEL: 1, USER_CANCEL_REMOVE_NOTIFICATION: 3 },
    startBackgroundRunning: async (_, modes) => {
      tasks.push(['start', ...modes]);
      if (waitForGrant) await new Promise(resolve => { pendingGrant = resolve; });
      return { continuousTaskId: 77 };
    },
    stopBackgroundRunning: async (_, taskId) => { tasks.push(['stop', taskId]); },
    updateBackgroundRunning: async (_, modes) => { tasks.push(['update', ...modes]); return { continuousTaskId: 77 }; },
  };
  const ctx = vm.createContext({
    getContext: () => ({}), CruiseTelemetry: class {}, backgroundTaskManager: runtime,
    wantAgent: { OperationType: { START_ABILITY: 1 }, WantAgentFlags: { UPDATE_PRESENT_FLAG: 1 }, getWantAgent: async () => ({}) },
    hilog: { info: (_, __, ___, ...v) => events.push(v) },
    setInterval(fn, ms) { timers.set(++id, [fn, ms]); return id; }, clearInterval(t) { timers.delete(t); },
  });
  vm.runInContext(pageScript, ctx);
  const page = vm.runInContext('new Page()', ctx);
  const st = { mode: 'idle', running: false, tracking: false, recovering: false, sampling: 0, startTracking: 0 };
  Object.assign(page, {
    pageActive: true, pageVisible: true, simTimer: -1, connected: true, navActive: false,
    pilotFileEnabled: false, backgroundMode: 0, backgroundTaskId: -1, backgroundRevision: 0,
    backgroundSuspended: false, backgroundCancelled: false, cancelledByUser: false, suspendReason: -1,
    preparingSimulation: false, backgroundRejectedMode: -1, backgroundWork: null, backgroundDirty: false,
    backgroundStatus: '', routeHealthTimer: -1, changingMode: false,
    selectedPlace: { id: 'test' }, syncCalls: 0,
    location: { isTracking: () => st.tracking },
    ble: { isRecovering: () => st.recovering, clearCruise() {}, pushCruise() {} },
    sdk: {
      getMode: () => st.mode, isSimulation: () => st.mode === 'simulation' || st.mode === 'route-test',
      isRunning: () => st.running,
      stop: () => { st.mode = 'idle'; page.syncBackgroundTask(); },
      startTo: (dest, simulate) => {
        assert.equal(dest.id, 'test'); st.mode = simulate ? 'simulation' : 'navigation';
        events.push(['route-start', st.mode]); return true;
      },
      reportNavigationHealth() { st.sampling++; },
    },
    ensurePermission: async () => true, refreshNavigationLight() {}, stopSimLoop() {},
    startLiveTracking() { st.startTracking++; st.tracking = true; page.syncBackgroundTask(); },
    endLiveTracking() { st.tracking = false; },
  });
  return { page, st, tasks, events, timers, pause: () => { waitForGrant = true; }, grant: () => pendingGrant() };
}

test('foreground simulation acquires one Bluetooth task before planning; stop releases and never starts GNSS', async () => {
  const f = fixture(), p = f.page;
  f.pause();
  const launch = p.startNavi(true);
  await flush();
  const joining = p.syncBackgroundTask();
  let finished = false; joining.then(() => { finished = true; });
  await flush();
  assert.equal(finished, false);
  assert.equal(f.st.mode, 'idle');
  assert.equal(p.preparingSimulation, true);
  assert.deepEqual(f.tasks, [['start', 'bluetoothInteraction']]);
  f.grant(); await Promise.all([launch, joining]);
  assert.equal(f.st.mode, 'simulation'); assert.equal(f.st.startTracking, 0);
  assert.equal(p.backgroundMode, 1); assert.equal(p.preparingSimulation, false);
  p.onPageHide(); assert.equal(p.desiredBackgroundMode(), 1);
  p.connected = false; f.st.recovering = true;
  await p.syncBackgroundTask(); assert.equal(f.tasks.length, 1);
  f.st.recovering = false;
  await p.syncBackgroundTask(); assert.deepEqual(f.tasks.at(-1), ['stop', 77]);
  assert.match(p.backgroundStatus, /未连接接收端/);
  f.st.mode = 'idle';
  await p.syncBackgroundTask(); assert.equal(p.backgroundStatus, '未启动');
});

test('GPS, simulation, selected file, route calculation and demonstration request only resources they use', async () => {
  const f = fixture(), p = f.page;
  await p.startNavi(false);
  assert.equal(f.st.startTracking, 1);
  assert.deepEqual(f.tasks, [['start', 'location', 'bluetoothInteraction']]);
  p.connected = false; await p.syncBackgroundTask();
  assert.deepEqual(f.tasks.at(-1), ['update', 'location']);
  f.st.tracking = false;
  assert.equal(p.desiredBackgroundMode(), 0);
  f.st.running = true; assert.equal(p.desiredBackgroundMode(), 2); // SDK GPS navigation also uses real location.
  f.st.running = false;
  p.connected = true; assert.equal(p.desiredBackgroundMode(), 1);
  f.st.mode = 'simulation'; f.st.tracking = true;
  assert.equal(p.desiredBackgroundMode(), 1);
  p.connected = false; assert.equal(p.desiredBackgroundMode(), 0);
  f.st.recovering = true; p.backgroundMode = 0; assert.equal(p.desiredBackgroundMode(), 0);
  p.connected = true; f.st.mode = 'route-test'; p.pilotFileEnabled = true;
  assert.equal(p.desiredBackgroundMode(), 0);
  f.st.mode = 'idle'; f.st.tracking = false; assert.equal(p.desiredBackgroundMode(), 1);
  p.simTimer = 12; assert.equal(p.desiredBackgroundMode(), 0);
  p.simTimer = -1; p.pageActive = false; assert.equal(p.desiredBackgroundMode(), 0);
});

test('a late system grant during destruction is stopped and cannot start the SDK route', async () => {
  const f = fixture(), p = f.page;
  f.pause(); const launch = p.startNavi(true);
  await flush(); p.pageActive = false; const closing = p.syncBackgroundTask();
  f.grant(); await Promise.all([launch, closing]);
  assert.equal(f.st.mode, 'idle');
  assert.equal(p.backgroundMode, 0); assert.equal(p.preparingSimulation, false);
  assert.deepEqual(f.tasks, [['start', 'bluetoothInteraction'], ['stop', 77]]);
});

test('manual notification cancellation is respected; system cancellations retry only on a foreground return', async () => {
  const f = fixture(), p = f.page;
  f.st.mode = 'simulation'; await p.syncBackgroundTask(); p.onPageHide();
  p.onBackgroundCancel({ id: 77, reason: 1 });
  await p.syncBackgroundTask(); p.onPageShow(); await flush();
  assert.equal(p.cancelledByUser, true); assert.equal(f.tasks.length, 1);
  p.allowBackgroundOnUserAction(); await p.syncBackgroundTask(); p.onPageHide();
  p.onBackgroundCancel({ id: 77, reason: 2, detailedReason: 9 });
  assert.match(p.backgroundStatus, /原因 9/);
  await p.syncBackgroundTask(); assert.equal(f.tasks.length, 2);
  p.onPageShow(); await flush(); p.onPageShow(); await flush();
  assert.equal(f.tasks.length, 3); assert.equal(p.backgroundMode, 1);
  p.onBackgroundSuspend({ continuousTaskId: 77, suspendState: true, suspendReason: 14 });
  assert.match(p.backgroundStatus, /暂停.*14/);
  p.onBackgroundActive({ id: 77 }); assert.equal(p.backgroundStatus, '蓝牙长时任务运行中');
});

test('health sampler stays active while a route is hidden and stops at the session boundary', () => {
  const f = fixture(), p = f.page;
  p.navActive = true; p.syncRouteHealthTimer(); p.onPageHide(); p.syncRouteHealthTimer();
  assert.equal(f.timers.size, 1);
  const [fn, ms] = [...f.timers.values()][0]; assert.equal(ms, 10000);
  fn(); assert.equal(f.st.sampling, 1);
  p.navActive = false; p.syncRouteHealthTimer(); assert.equal(f.timers.size, 0);
});

test('an explicitly active cruise retains its background tasks during a GNSS resubscription gap', async () => {
  const { page: p, st } = fixture();
  st.mode = 'cruise'; st.tracking = false; p.connected = true; p.cruiseActive = true;
  assert.equal(p.desiredBackgroundMode(), 3);
  p.connected = false;
  assert.equal(p.desiredBackgroundMode(), 2);
  p.cruiseActive = false;
  assert.equal(p.desiredBackgroundMode(), 0);
});

test('GPS recovery sends the newest fix immediately and heartbeats cannot renew its original deadline', () => {
  const methods = slice('  private startLiveTracking()', '  private syncRouteHealthTimer()') +
    slice('  private publishLiveCruise()', '  private async onEsp32Button()');
  const classJs = stripTypeScriptTypes('class CruisePage {' + methods + '}');
  let now = 1000, callback, tick, subscribed = false, refreshes = 0;
  const frames = [];
  const naviSrc = fs.readFileSync(path.join(__dirname, '../harmony/entry/src/main/ets/model/NaviState.ets'), 'utf8')
    .replace(/^import [\s\S]*?;\r?\n/gm, '')
    .replace(/^export\s+\{[^}]*\}\s+from\s+[^;]+;\r?\n?/gm, '')
    .replace(/^export /gm, '');
  const naviCtx = vm.createContext({ monotonicMs: () => now });
  vm.runInContext(stripTypeScriptTypes(naviSrc, { mode: 'transform' }), naviCtx);
  const naviHelpers = vm.runInContext(
    '({ CruiseTelemetry, isHighSpeedRoad, isRampOrExitRoadType, shouldApplySmallRoadDefaultLimit })',
    naviCtx
  );
  const p = vm.runInNewContext(classJs + '\nnew CruisePage()', {
    monotonicMs: () => now,
    CruiseTelemetry: naviHelpers.CruiseTelemetry,
    isHighSpeedRoad: naviHelpers.isHighSpeedRoad,
    isRampOrExitRoadType: naviHelpers.isRampOrExitRoadType,
    shouldApplySmallRoadDefaultLimit: naviHelpers.shouldApplySmallRoadDefaultLimit,
    setInterval(fn) { tick = fn; return 1; }, clearInterval() { tick = null; },
  });
  Object.assign(p, {
    liveTimer: -1, gpsTenths: -1, gpsSubscribed: false, lastCruisePublishMs: -1,
    lastRealLimitKph: -1, lastRealLimitRoad: '', lastRealLimitMs: -1,
    sdk: null, syncBackgroundTask() {}, canRelayPilotFile() { return false; },
    location: { start(cb) { callback = cb; return subscribed; }, refresh() { refreshes++; },
      stop() {}, isTracking: () => subscribed },
    ble: { pushCruise: sample => frames.push(sample), clearCruise() {} },
  });
  assert.equal(p.startLiveTracking(), false);
  assert.equal(p.startLiveTracking(), false);
  assert.equal(refreshes, 1);
  tick(); assert.equal(frames.at(-1).speedTenths, -1);
  now += 200; subscribed = true; callback(0, now - 20);
  assert.equal(frames.at(-1).speedTenths, 0);
  assert.equal(frames.at(-1).speedUntilMs, 4180);
  const n = frames.length; tick();
  assert.equal(frames.length, n);
  now = 3500; tick(); assert.equal(frames.at(-1).speedUntilMs, 4180);
  now = 4180; callback(-1, now); assert.equal(frames.at(-1).speedTenths, -1);
  now += 350; callback(321, now);
  assert.equal(frames.at(-1).speedTenths, 321); assert.equal(p.gpsSubscribed, true);
  p.endLiveTracking(); assert.equal(tick, null); assert.equal(p.gpsSubscribed, false);
});
