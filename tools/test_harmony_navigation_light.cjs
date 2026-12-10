// Exercise the navigation tab's production display and both source policies on a controlled clock.
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const { stripTypeScriptTypes } = require('node:module');
const test = require('node:test');

const root = path.resolve(__dirname, '..');
const ets = path.join(root, 'harmony/entry/src/main/ets');
const recordTemplate = JSON.parse(fs.readFileSync(path.join(root,
  'release/redgreen-pilot-v6-harmony-1.3.0-20261201/verification/synthetic-fixtures/valid.json'), 'utf8'));
const wall = recordTemplate.sent_wall_ms;
const origin = 20000;
const pageSource = fs.readFileSync(path.join(ets, 'pages/Index.ets'), 'utf8');
const start = pageSource.indexOf('  onPageShow()');
const end = pageSource.indexOf('  private desiredBackgroundMode()', start);
assert.ok(start >= 0 && end > start, 'navigation light display methods must exist');

function phase(dir, cur, endMs, next = 0, nextEndMs = 0) {
  return { dir, cur, next, cur_end_ms: wall + endMs, next_end_ms: nextEndMs ? wall + nextEndMs : 0 };
}

function harness(globals = {}) {
  let now = origin;
  let nextId = 0;
  const pending = new Map();
  const ctx = vm.createContext({
    ...globals,
    monotonicMs: () => now,
    setTimeout(fn, delay) {
      assert.ok(Number.isFinite(delay) && delay > 0);
      const id = ++nextId;
      pending.set(id, { fn, at: now + delay });
      return id;
    },
    clearTimeout(id) { pending.delete(id); },
  });
  function compile(src) {
    return vm.runInContext(stripTypeScriptTypes(src, { mode: 'transform' }), ctx);
  }
  for (const file of ['model/NaviState.ets', 'navi/TrafficPilotLocalClient.ets', 'navi/TrafficPilotSharedFile.ets']) {
    const source = fs.readFileSync(path.join(ets, file), 'utf8')
      .replace(/^import [^\n]*\n/gm, '').replace(/^export \{ monotonicMs \};\r?$/gm, '').replace(/^export /gm, '');
    compile(source);
  }
  const page = compile('class NavigationPage {' + pageSource.slice(start, end) + '}\nnew NavigationPage()');
  const file = compile('new TrafficPilotSharedFile()');
  const local = compile('new TrafficPilotLocalClient()');
  const State = compile('SharedPilotResult');
  const Cruise = compile('CruiseTelemetry');
  const wire = compile('buildCruiseSnapshot');
  let simulation = false;
  Object.assign(page, {
    pageActive: true, pageVisible: true, activeMenu: 0, lightDisplayTimer: -1, simTimer: -1,
    liveTimer: -1, navActive: false, cruiseActive: false, connected: false,
    sdk: { isSimulation: () => simulation }, pilotDirection: 2, pilotFileEnabled: false, pilotEnabled: false,
    pilotFile: file, trafficPilot: local,
    ble: new Proxy({}, { get() { assert.fail('the phone display must not access the BLE transport'); } }),
  });
  function receive(phases, source = 'file') {
    const payload = { ...recordTemplate, cross: { ...recordTemplate.cross, phases } };
    if (source === 'file') {
      file.uri = 'file://docs/storage/Users/currentUser/Download/fixture.json';
      page.pilotFileEnabled = true;
      assert.equal(file.policy.acceptSharedFile(JSON.stringify(payload), wall, now), State.VALID);
    } else {
      local.pairCode = 'a'.repeat(64);
      page.pilotEnabled = true;
      const packet = { v: 1, sdk_status: 0, source_last_req_ms: payload.source_last_req_ms,
        sent_elapsed_ms: payload.sent_elapsed_ms, sent_wall_ms: wall, cross: { ...payload.cross, lat_e7: 1, lon_e7: 1 } };
      assert.ok(local.policy.accept(JSON.stringify(packet), 0, now, 0));
    }
    page.refreshNavigationLight();
  }
  function advance(ms) {
    // Run a delayed timer at the current monotonic time, including across app suspension.
    now = origin + ms;
    for (const [id, task] of [...pending]) {
      if (task.at <= now) { pending.delete(id); task.fn(); }
    }
  }
  function expect(text, seconds = -1) {
    assert.equal(page.navigationLightText, text);
    assert.equal(page.navigationLightSeconds, seconds);
  }
  function expectWire(status, seconds) {
    const snapshot = new Cruise();
    page.applyPilotSource(snapshot, now);
    const packet = JSON.parse(wire(snapshot, now));
    assert.equal(packet.tl_s, seconds);
    assert.equal(packet.tl_status, status);
    assert.equal(packet.tl_dir, page.pilotDirection);
  }
  return { page, receive, advance, expect, expectWire, pending, simulation: enabled => { simulation = enabled; } };
}

test('four selectable directions map to the receiver colors/counts without BLE, GPS or a route', () => {
  const h = harness();
  h.receive([phase(1, 1, 32000), phase(2, 2, 24000), phase(3, 3, 3000), phase(4, 4, 4000)]);
  const expected = [[1, '红灯', '#FF787C', 2, 32], [2, '绿灯', '#56DCA0', 4, 24],
    [3, '黄灯', '#F6C65A', 8, 3], [4, '黄灯', '#F6C65A', 8, 4]];
  for (const [direction, text, color, status, seconds] of expected) {
    h.page.pilotDirection = direction;
    h.page.refreshNavigationLight();
    h.expect(text, seconds);
    h.expectWire(status, seconds);
    assert.equal(h.page.navigationLightColor, color);
    assert.equal(h.pending.size, 1);
  }
});

test('fractional second, proven next phase, and exact source expiry use original deadlines', () => {
  const h = harness();
  h.page.navActive = true;
  h.receive([phase(2, 1, 1250, 2, 10500)]);
  h.expect('红灯', 2);
  h.advance(249); h.expect('红灯', 2);
  h.advance(250); h.expect('红灯', 1);
  h.advance(1250); h.expect('绿灯', 10); h.expectWire(4, 10);
  h.advance(1500); h.expect('绿灯', 9);
  h.advance(4999); h.expect('绿灯', 6);
  h.advance(5000); h.expect('暂无有效灯态');
  assert.equal(h.pending.size, 0);
});

test('phase end, a missing direction and a speed-limit-only source never display a guessed light', () => {
  const h = harness();
  h.receive([phase(1, 2, 1500)]);
  h.expect('暂无有效灯态');
  h.page.pilotDirection = 1;
  h.page.refreshNavigationLight();
  h.expect('绿灯', 2);
  h.advance(1500); h.expect('暂无有效灯态');
  assert.equal(h.pending.size, 0);
  const limit = harness();
  limit.receive([]);
  limit.expect('暂无有效灯态');
});

test('leaving the page or app cancels the display timer; resume cannot revive expired data', () => {
  const h = harness();
  h.receive([phase(2, 1, 18000)]);
  h.page.activeMenu = 3; h.page.refreshNavigationLight();
  assert.equal(h.pending.size, 0);
  h.advance(1000);
  h.page.activeMenu = 0; h.page.refreshNavigationLight(); h.expect('红灯', 17);
  h.page.onPageHide();
  assert.equal(h.page.navigationLightSeconds, -1);
  assert.equal(h.pending.size, 0);
  h.advance(9000); h.page.onPageShow();
  h.expect('暂无有效灯态');
  assert.equal(h.pending.size, 0);
});

test('loopback shows the same authentic light, hides it for simulation/demo, and clears on source stop', () => {
  const h = harness();
  h.receive([phase(2, 3, 11000)], 'local'); h.expect('黄灯', 11); h.expectWire(8, 11);
  h.simulation(true); h.page.refreshNavigationLight(); h.expect('模拟模式');
  assert.equal(h.pending.size, 0);
  h.simulation(false); h.page.simTimer = 12; h.page.refreshNavigationLight(); h.expect('模拟模式');
  h.page.simTimer = -1; h.page.refreshNavigationLight(); h.expect('黄灯', 11);
  h.page.trafficPilot.stop(); h.page.pilotEnabled = false; h.page.refreshNavigationLight();
  h.expect('设置桥接'); assert.equal(h.pending.size, 0);
  // With a saved bridge file, turning the master switch off displays '已关闭' rather than '设置桥接'.
  h.page.pilotFileSaved = true; h.page.refreshNavigationLight();
  h.expect('已关闭'); assert.equal(h.pending.size, 0);
});

test('successive loopback polls refresh changed phases even if connection text stays the same', async () => {
  const responses = [];
  const http = { RequestMethod: { GET: 0 }, HttpDataType: { STRING: 0 },
    createHttp: () => ({ request: async () => responses.shift(), destroy() {} }) };
  const h = harness({ http });
  const response = (delta, code) => ({ responseCode: 200, header: { 'x-traffic-pilot-age-ms': '0' },
    result: JSON.stringify({ v: 1, sdk_status: 0, source_last_req_ms: recordTemplate.source_last_req_ms + delta,
      sent_elapsed_ms: 1000 + delta, sent_wall_ms: wall + delta,
      cross: { ...recordTemplate.cross, lat_e7: 1, lon_e7: 1, phases: [phase(2, code, 15000 + delta)] } }) });
  responses.push(response(0, 1), response(900, 2), { responseCode: 204 });
  const states = [];
  h.page.pilotEnabled = true;
  h.page.trafficPilot.start('a'.repeat(64), value => states.push(value), () => h.page.refreshNavigationLight());
  const flush = () => new Promise(resolve => setImmediate(resolve));
  await flush(); h.expect('红灯', 15);
  const count = states.length;
  h.advance(900); await flush(); h.expect('绿灯', 15);
  assert.equal(states.length, count);
  h.advance(1800); await flush(); h.expect('暂无有效灯态');
  h.page.trafficPilot.stop();
  assert.equal(h.pending.size, 0);
});

test('auto direction mode (pilotDirection=0) matches lane/maneuver, distance-gates far turns, and applies China signal fallbacks', () => {
  const h = harness();
  let hint = { navigating: true, laneDirection: 1, maneuverDirection: 1, nextMeters: 140 };
  h.page.sdk.getPilotDirectionHint = () => hint;
  h.page.pilotDirection = 0;

  // 1) Recommended left lane -> automatically selects left-turn phase (dir=1) and emits tl_dir=1.
  h.receive([phase(1, 1, 25000), phase(2, 2, 18000), phase(3, 3, 5000)]);
  h.expect('红灯', 25);
  assert.equal(h.page.navigationLightDir, 1);
  let snap = { lightStatus: -1, lightDirection: 0, lightSeconds: -1, limitKph: -1, limitUntilMs: 0 };
  h.page.applyPilotSource(snap, origin);
  assert.deepEqual([snap.lightDirection, snap.lightStatus, snap.lightSeconds], [1, 2, 25]);

  // 2) Turn is 600m ahead while current crossing is 120m away (recordTemplate.cross.dist_m=120) ->
  //    distance gate keeps straight (dir=2) at the intermediate intersection!
  hint = { navigating: true, laneDirection: 0, maneuverDirection: 1, nextMeters: 600 };
  h.page.refreshNavigationLight();
  h.expect('绿灯', 18);
  assert.equal(h.page.navigationLightDir, 2);

  // 3) Once approaching the actual turn intersection (nextMeters=150 <= 120+120) -> switches to left (dir=1).
  hint = { navigating: true, laneDirection: 0, maneuverDirection: 1, nextMeters: 150 };
  h.page.refreshNavigationLight();
  h.expect('红灯', 25);
  assert.equal(h.page.navigationLightDir, 1);

  // 4) U-turn without dedicated dir=4 falls back to left (dir=1) per China traffic rules.
  hint = { navigating: true, laneDirection: 4, maneuverDirection: 4, nextMeters: 90 };
  h.page.refreshNavigationLight();
  h.expect('红灯', 25);
  assert.equal(h.page.navigationLightDir, 1);

  // 5) Right turn matches dedicated dir=3 when present, and does NOT mislabel straight red when dir=3 absent.
  hint = { navigating: true, laneDirection: 3, maneuverDirection: 3, nextMeters: 80 };
  h.page.refreshNavigationLight();
  h.expect('黄灯', 5);
  assert.equal(h.page.navigationLightDir, 3);
  const hNoRight = harness();
  hNoRight.page.sdk.getPilotDirectionHint = () => ({ navigating: true, laneDirection: 3, maneuverDirection: 3, nextMeters: 80 });
  hNoRight.page.pilotDirection = 0;
  hNoRight.receive([phase(1, 1, 25000), phase(2, 1, 18000)]);
  hNoRight.expect('暂无有效灯态');

  // 6) Left turn at full-circle intersection (only dir=2 present) falls back to dir=2.
  const hRound = harness();
  hRound.page.sdk.getPilotDirectionHint = () => ({ navigating: true, laneDirection: 1, maneuverDirection: 1, nextMeters: 80 });
  hRound.page.pilotDirection = 0;
  hRound.receive([phase(2, 1, 22000)]);
  hRound.expect('红灯', 22);
  assert.equal(hRound.page.navigationLightDir, 2);

  // 7) Cruise T-junction (navigating=false) with sole active left phase (no dir=2) follows sole phase dir=1.
  const hTee = harness();
  hTee.page.sdk.getPilotDirectionHint = () => ({ navigating: false, laneDirection: 0, maneuverDirection: 0, nextMeters: -1 });
  hTee.page.pilotDirection = 0;
  hTee.receive([phase(1, 2, 16000)]);
  hTee.expect('绿灯', 16);
  assert.equal(hTee.page.navigationLightDir, 1);

  // 8) Phone card direction symbol matches China flowDir (1=↰ left, 2=↑ straight, 3=↱ right, 4=↺ u-turn).
  assert.match(pageSource, /case 1: return '↰';/);
  assert.match(pageSource, /case 2: return '↑';/);
});

test('navigation light card surfaces amber stall alert when container writer stops >=10s and clears on resume', () => {
  let fakeWall = wall + 12000;
  const h = harness({ Date: { now: () => fakeWall } });
  h.page.pilotFileEnabled = true;
  h.page.pilotFile.uri = 'file://docs/storage/Users/currentUser/Download/fixture.json';
  h.page.pilotFile.latestPublicationMs = wall;
  h.page.refreshNavigationLight();
  h.expect('领航已停止写入 · 点此检查/唤醒', -1);
  assert.equal(h.page.navigationLightColor, '#F6C65A');

  // Once writer resumes writing, card immediately clears the stall warning.
  h.page.pilotFile.latestPublicationMs = fakeWall - 500;
  h.page.refreshNavigationLight();
  h.expect('暂无有效灯态', -1);
  assert.equal(h.page.navigationLightColor, '#9AAAC2');
});
