// Regression tests for Navigation 1.3.37 + 1.75" firmware 1.5.13-hud-175:
// End-to-end color-only small-road traffic light (curState > 0 && curEndTime == 0 -> tl_s == 0):
// 1) HarmonyOS TrafficPilotLocalPolicy -> NaviState.appendCruise / buildSnapshot / buildCruiseSnapshot
//    emits tl_src=2, tl_dir=1..4, tl_status=2|4|8, tl_s=0, tl_ttl_ms=1..5000 for explicit color-only lamps.
// 2) Timed countdowns (lightSeconds > 0) decaying to <= 0 are STILL strictly invalidated (tl_s=-1)
//    and NEVER mis-encoded as color-only tl_s=0!
// 3) Color-only lamps expire cleanly at lightUntilMs and survive enforceFrameBudget() L1/L1a/L2 degradation.
// 4) 1.75" receiver (amapnavi175/) supports tl_s==0 across policy, pilotActive wake/page switch,
//    navigation drawLight(), cruise updateCruise(), and standalone updateTraffic(), rendering "--" not "0".
const { test } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const { stripTypeScriptTypes } = require('node:module');

const root = path.resolve(__dirname, '..');
const etsRoot = path.join(root, 'harmony/entry/src/main/ets');

function loadEts(ctx, relPaths) {
  for (const rel of relPaths) {
    const src = fs.readFileSync(path.join(etsRoot, rel), 'utf8')
      .replace(/^import [\s\S]*?;\r?\n/gm, '')
      .replace(/^export\s+\{[^}]*\}\s+from\s+[^;]+;\r?\n?/gm, '')
      .replace(/^export /gm, '');
    vm.runInContext(stripTypeScriptTypes(src, { mode: 'transform' }), ctx, { filename: rel });
  }
}

test('HarmonyOS 1.3.37 wire framing emits tl_s=0 for explicit color-only lights while still invalidating expired timed countdowns', () => {
  const wall = 1796860000000;
  let mono = 50000;
  const ctx = vm.createContext({
    monotonicMs: () => mono,
    hilog: { info() {}, warn() {}, error() {} },
  });
  loadEts(ctx, ['model/NaviState.ets', 'navi/TrafficPilotLocalClient.ets']);

  const Policy = vm.runInContext('TrafficPilotLocalPolicy', ctx);
  const Cruise = vm.runInContext('CruiseTelemetry', ctx);
  const NaviModel = vm.runInContext('NaviModel', ctx);
  const buildCruiseSnapshot = vm.runInContext('buildCruiseSnapshot', ctx);
  const buildSnapshot = vm.runInContext('buildSnapshot', ctx);
  const enforceFrameBudget = vm.runInContext('enforceFrameBudget', ctx);

  // 1) Color-only red/green/yellow small-road light from shared file -> tl_s=0 in both cruise and nav frames
  const cases = [
    { dir: 1, cur: 1, expectedStatus: 2 }, // left red
    { dir: 2, cur: 2, expectedStatus: 4 }, // straight green
    { dir: 3, cur: 3, expectedStatus: 8 }, // right yellow
  ];
  for (let i = 0; i < cases.length; i++) {
    const c = cases[i];
    const policy = new Policy();
    const pkt = JSON.stringify({
      v: 1, shared_v: 2, sent_elapsed_ms: 1000 + i * 1000, sent_wall_ms: wall,
      published_wall_ms: wall, source_age_at_publish_ms: 0, source_deadline_wall_ms: wall + 5000,
      sdk_status: 0, source_last_req_ms: 200 + i, writer_reason: 'FRESH',
      cross: {
        dist_m: 85, in_angle: 0, spd_limit_kph: -1,
        phases: [{ dir: c.dir, cur: c.cur, next: 0, cur_end_ms: 0, next_end_ms: 0 }],
      },
    });
    assert.equal(policy.acceptSharedFile(pkt, wall, mono), ctx.SharedPilotResult.VALID);
    const sample = new Cruise();
    policy.applyTo(sample, mono, c.dir);
    assert.equal(sample.lightSeconds, 0);

    // Cruise snapshot at t=0 and t=+4999ms keeps tl_s=0 with shrinking TTL
    const cruise0 = JSON.parse(buildCruiseSnapshot(sample, mono));
    assert.equal(cruise0.tl_src, 2);
    assert.equal(cruise0.tl_dir, c.dir);
    assert.equal(cruise0.tl_status, c.expectedStatus);
    assert.equal(cruise0.tl_s, 0);
    assert.equal(cruise0.tl_ttl_ms, 5000);

    const cruise4999 = JSON.parse(buildCruiseSnapshot(sample, mono + 4999));
    assert.equal(cruise4999.tl_s, 0);
    assert.equal(cruise4999.tl_status, c.expectedStatus);
    assert.equal(cruise4999.tl_ttl_ms, 1);

    // Exact expiry at +5000ms clears strictly to tl_s=-1
    const cruise5000 = JSON.parse(buildCruiseSnapshot(sample, mono + 5000));
    assert.equal(cruise5000.tl_src, 2);
    assert.equal(cruise5000.tl_dir, 0);
    assert.equal(cruise5000.tl_status, -1);
    assert.equal(cruise5000.tl_s, -1);
    assert.equal(cruise5000.tl_ttl_ms, 0);

    // Full nav snapshot + enforceFrameBudget L2 degradation preserves tl_s=0
    const nav = new NaviModel();
    nav.navActive = true;
    nav.road = '小路';
    nav.nextRoad = '支路';
    nav.laneArrows = new Array(180).fill(0); // force L2 fallback
    const navRaw = buildSnapshot(nav, sample, mono + 1000);
    const navParsed = JSON.parse(navRaw);
    assert.equal(navParsed.tl_s, 0);
    assert.equal(navParsed.tl_status, c.expectedStatus);
    const navBudgeted = JSON.parse(enforceFrameBudget(navRaw));
    assert.equal(navBudgeted.tl_src, 2);
    assert.equal(navBudgeted.tl_dir, c.dir);
    assert.equal(navBudgeted.tl_status, c.expectedStatus);
    assert.equal(navBudgeted.tl_s, 0);
    assert.equal(navBudgeted.tl_ttl_ms, 4000);
  }

  // 2) CRITICAL SAFETY INVARIANT: a timed countdown (lightSeconds=2) reaching 0 after 2000ms
  //    MUST STILL be invalidated to tl_s=-1 (NEVER treated as color-only tl_s=0!)
  const timedSample = new Cruise();
  timedSample.lightDirection = 2;
  timedSample.lightStatus = 2;
  timedSample.lightSeconds = 2;
  timedSample.lightObservedMs = mono;
  timedSample.lightUntilMs = mono + 5000;

  const at1999 = JSON.parse(buildCruiseSnapshot(timedSample, mono + 1999));
  assert.equal(at1999.tl_s, 1);
  assert.equal(at1999.tl_status, 2);

  const at2000 = JSON.parse(buildCruiseSnapshot(timedSample, mono + 2000));
  assert.equal(at2000.tl_src, 2);
  assert.equal(at2000.tl_dir, 0);
  assert.equal(at2000.tl_status, -1);
  assert.equal(at2000.tl_s, -1, 'timed countdown hitting 0 MUST invalidate, never turn into color-only 0');
  assert.equal(at2000.tl_ttl_ms, 0);

  // 3) Invalid color-only sample (bad status / missing TTL / negative elapsed) is rejected
  const badStatus = new Cruise();
  badStatus.lightDirection = 2;
  badStatus.lightStatus = 7;
  badStatus.lightSeconds = 0;
  badStatus.lightObservedMs = mono;
  badStatus.lightUntilMs = mono + 5000;
  assert.equal(JSON.parse(buildCruiseSnapshot(badStatus, mono)).tl_s, -1);

  const badClock = new Cruise();
  badClock.lightDirection = 2;
  badClock.lightStatus = 4;
  badClock.lightSeconds = 0;
  badClock.lightObservedMs = mono + 100;
  badClock.lightUntilMs = mono + 5000;
  assert.equal(JSON.parse(buildCruiseSnapshot(badClock, mono)).tl_s, -1);
});

test('1.75" receiver 1.5.13-hud-175 source contract supports color-only tl_s==0 across policy, wake, nav, cruise, and traffic pages', () => {
  const policySrc = fs.readFileSync(path.join(root, 'amapnavi175/traffic_light_policy.h'), 'utf8');
  const uiSrc = fs.readFileSync(path.join(root, 'amapnavi175/ui_round.cpp'), 'utf8');
  const inoSrc = fs.readFileSync(path.join(root, 'amapnavi175/amapnavi175.ino'), 'utf8');

  assert.match(inoSrc, /kFwVersion\s*=\s*"1\.5\.(1[3-9]|[2-9][0-9])-hud-175(-[a-z0-9]+)?"/);
  assert.match(inoSrc, /pilotActive\s*=\s*pilotTrafficLightSeconds\(g_pilotLight,\s*now\)\s*>=\s*0/);
  assert.match(policySrc, /seconds\s*<\s*0\s*\|\|\s*seconds\s*>\s*999/);
  assert.match(policySrc, /if\s*\(sample\.seconds\s*==\s*0\)\s*return\s*0;/);
  assert.match(policySrc, /return\s+seconds\s*>\s*0\s*\?\s*seconds\s*:\s*-1;/);

  // Nav drawLight renders "--" (secShown = -1) when pilot && shown == 0
  assert.match(uiSrc, /stale\s*=\s*shown\s*<\s*0;/);
  assert.match(uiSrc, /secShown\s*=\s*active\s*\?\s*\(\(pilot\s*&&\s*shown\s*==\s*0\)\s*\?\s*-1\s*:\s*shown\)\s*:\s*-1;/);
  // Cruise updateCruise keeps lamp active for seconds >= 0 and renders "--" for seconds == 0
  assert.match(uiSrc, /const\s+bool\s+active\s*=\s*\(seconds\s*>=\s*0\);/);
  assert.match(uiSrc, /const\s+int32_t\s+secShown\s*=\s*\(active\s*&&\s*seconds\s*>\s*0\)\s*\?\s*seconds\s*:\s*-1;/);
  // Standalone updateTraffic draws "--" for seconds == 0 instead of returning early
  assert.match(uiSrc, /if\s*\(seconds\s*<\s*0\)\s*return;/);
  assert.match(uiSrc, /if\s*\(seconds\s*>\s*0\)\s*snprintf\(text,\s*sizeof\(text\),\s*"%d",\s*\(int\)seconds\);/);

  // Receiver standby home screen title pushed over FFE2 area 4 is "Navigation"
  const indexSrc = fs.readFileSync(path.join(etsRoot, 'pages/Index.ets'), 'utf8');
  assert.match(indexSrc, /const\s+STANDBY_TITLE_TEXT:\s*string\s*=\s*'Navigation';/);

  // HarmonyOS app display name & ability label are "Navigation" (bundleName stays com.baojifu.amapnavi)
  const appStrings = JSON.parse(fs.readFileSync(path.join(root, 'harmony/AppScope/resources/base/element/string.json'), 'utf8'));
  const entryStrings = JSON.parse(fs.readFileSync(path.join(root, 'harmony/entry/src/main/resources/base/element/string.json'), 'utf8'));
  assert.equal(appStrings.string.find((s) => s.name === 'app_name')?.value, 'Navigation');
  assert.equal(entryStrings.string.find((s) => s.name === 'EntryAbility_label')?.value, 'Navigation');

  // 1.75" receiver renders enlarged native 40px (52px physical) "Navigation" on splash & standby/traffic without area 4 shrink override, shifts standby 4 rows +25px, and resets standby timer on wake
  assert.match(inoSrc, /naviDrawTextCenter\("Navigation",\s*SCREEN_CX,\s*114,\s*40,/);
  assert.match(uiSrc, /slotDraw\(s_title,\s*"Navigation",\s*SCREEN_CX,\s*58,\s*40,/);
  assert.match(uiSrc, /slotDraw\(s_clock,\s*clock,\s*SCREEN_CX,\s*137,\s*56,/);
  assert.match(uiSrc, /slotDraw\(s_bottom,\s*"手机导航",\s*SCREEN_CX,\s*287,\s*16,/);
  assert.doesNotMatch(uiSrc, /naviBitmapArea\(4\)/);
  const fontSrc = fs.readFileSync(path.join(root, 'amapnavi175/navi_font2bpp.h'), 'utf8');
  assert.match(fontSrc, /\{0x0067,\s*52,\s*5[6-9],\s*naviAA52_0067\}/);
  assert.match(inoSrc, /standbyShouldBlank\(page == UI_STANDBY,\s*connected,\s*g_screenOff,/);
  assert.match(inoSrc, /if\s*\(!off\)\s*\{\s*(?:\/\/[^\n]*\n\s*)?g_lastStandbyMs\s*=\s*millis\(\);/);
});
