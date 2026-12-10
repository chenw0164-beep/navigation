// Verify the phone end notice and FFE1 terminal format without starting an SDK or a device.
const { test } = require('node:test');
const assert = require('node:assert/strict');
const { readFileSync } = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const { stripTypeScriptTypes } = require('node:module');
const root = path.resolve(__dirname, '../harmony/entry/src/main/ets');
const view = readFileSync(path.join(root, 'pages/Index.ets'), 'utf8').replace(/\r\n/g, '\n');
const methods = view.slice(view.indexOf('  private clearNavigationEndNotice('), view.indexOf('  @Builder\n  mapActions()', view.indexOf('  private clearNavigationEndNotice(')));
const model = readFileSync(path.join(root, 'model/NaviState.ets'), 'utf8').replace(/^import .*;[\r]?$/gm, '').replace(/^export /gm, '');
test('normal arrival and manual end have distinct backward-compatible terminal wire flags', () => {
  const ctx = vm.createContext({ monotonicMs: () => 100 });
  vm.runInContext(stripTypeScriptTypes(model) + '\nthis.M=NaviModel; this.encode=buildSnapshot;', ctx);
  const end = new ctx.M();
  end.arrived = true; end.arrivalEventMs = 1234567891; end.act = 15;
  const actual = JSON.parse(ctx.encode(end.clone()));
  assert.equal(actual.nav_active, 0); assert.equal(actual.arrived, 1);
  assert.equal(actual.arrival_event, end.arrivalEventMs); assert.ok(!('nav_end' in actual));
  const stop = new ctx.M(); stop.navigationEnded = true;
  assert.equal(JSON.parse(ctx.encode(stop.clone())).nav_end, 1);
  assert.equal(JSON.parse(ctx.encode(stop.clone())).arrived, 0);
  assert.ok(!('nav_end' in JSON.parse(ctx.encode(new ctx.M()))));
});

test('phone end notice closes at 3000 ms and obsolete timer cannot clear a later notice', () => {
  assert.match(methods, /updateNavigationEndNotice/);
  let now = 4000, id = 0;
  const timers = new Map();
  const ctx = vm.createContext({
    setTimeout(fn, delay) { timers.set(++id, {fn, delay}); return id; },
    clearTimeout(key) { timers.delete(key); }, monotonicMs: () => now
  });
  const page = vm.runInContext(stripTypeScriptTypes('class Page {' + methods + '}') + '\nnew Page()', ctx);
  Object.assign(page, { sdkStatus: '到达目的地', endNoticeTimer: -1, endNoticeUntilMs: 0, destinationPickerOpen: true });
  page.updateNavigationEndNotice(page.sdkStatus);
  const first = timers.get(page.endNoticeTimer);
  assert.equal(first.delay, 3000); assert.equal(page.endNoticeUntilMs, 7000);
  assert.equal(page.destinationPickerOpen, false);
  now += 1000; page.sdkStatus = '正在规划'; page.updateNavigationEndNotice(page.sdkStatus);
  page.sdkStatus = '导航结束'; page.updateNavigationEndNotice(page.sdkStatus);
  const second = timers.get(page.endNoticeTimer); first.fn();
  assert.equal(page.sdkStatus, '导航结束');
  now += 3000; second.fn();
  assert.equal(page.sdkStatus, '已停止（SDK）'); assert.equal(page.endNoticeTimer, -1);
});
