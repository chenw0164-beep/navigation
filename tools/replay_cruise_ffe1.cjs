// node tools/replay_cruise_ffe1.cjs [report.json]
// Requires Node 24+, a native C++ compiler (WSL on Windows), and ArduinoJson
// headers at ARDUINOJSON_INCLUDE or in the user's Arduino libraries.
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const vm = require('node:vm');
const { execFileSync } = require('node:child_process');
const { stripTypeScriptTypes } = require('node:module');

const root = path.resolve(__dirname, '..');
const firmware = path.join(root, 'amapnavi185');
const ets = path.join(root, 'harmony/entry/src/main/ets');
const windows = process.platform === 'win32';
const ctx = vm.createContext({});
for (const file of ['model/NaviState.ets', 'navi/TrafficPilotLocalClient.ets']) {
  const source = fs.readFileSync(path.join(ets, file), 'utf8').replace(/^import .*$/gm, '')
    .replace(/^export \{ monotonicMs \};$/gm, '').replace(/^export /gm, '');
  vm.runInContext(stripTypeScriptTypes(source, { mode: 'transform' }), ctx);
}
const Policy = vm.runInContext('TrafficPilotLocalPolicy', ctx);
const Telemetry = vm.runInContext('CruiseTelemetry', ctx);
const serialize = vm.runInContext('buildCruiseSnapshot', ctx);

function linuxPath(filename) {
  return windows ? execFileSync('wsl', ['--exec', 'wslpath', '-a', filename], {encoding:'utf8'}).trim() : filename;
}
function run(program, args, options = {}) {
  return windows ? execFileSync('wsl', ['--exec', program, ...args], options) : execFileSync(program, args, options);
}
function build(temp) {
  const sketch = fs.readFileSync(path.join(firmware, 'amapnavi185.ino'), 'utf8');
  const parser = sketch.match(/^static bool parseNavJson\([\s\S]*?^}/m);
  assert.ok(parser, 'receiver parseNavJson not found');
  fs.writeFileSync(path.join(temp, 'parseNavJson.inc'), parser[0]);
  const render = fs.readFileSync(path.join(firmware, 'ui_round.cpp'), 'utf8')
    .match(/^static TextSlot s_cruiseSpeed,[\s\S]*?^}/m);
  assert.ok(render?.[0].includes('static void updateCruise('), 'receiver updateCruise not found');
  fs.writeFileSync(path.join(temp, 'updateCruise.inc'), render[0]);
  fs.writeFileSync(path.join(temp, 'Arduino.h'), '#pragma once\n#include <string>\nusing String = std::string;\n');
  const library = process.env.ARDUINOJSON_INCLUDE || path.join(os.homedir(), 'Documents/Arduino/libraries/ArduinoJson/src');
  assert.ok(fs.existsSync(path.join(library, 'ArduinoJson.h')), 'set ARDUINOJSON_INCLUDE to ArduinoJson/src');
  const binary = linuxPath(path.join(temp, 'replay'));
  run('c++', ['-std=c++17', '-Wno-deprecated-declarations', '-I' + linuxPath(temp), '-I' + linuxPath(firmware),
    '-I' + linuxPath(library), linuxPath(path.join(firmware, 'tests/ffe1_cruise_replay.cpp')), '-o', binary]);
  return binary;
}

const fixture = JSON.parse(fs.readFileSync(path.join(root,
  'release/redgreen-pilot-v6-harmony-1.3.0-20261201/verification/synthetic-fixtures/valid.json'), 'utf8'));
const wall = fixture.published_wall_ms;
function fresh(t) {
  return { ...fixture, writer_reason:'FRESH', sent_elapsed_ms:fixture.sent_elapsed_ms + t, sent_wall_ms:wall + t,
    published_wall_ms:wall + t, source_deadline_wall_ms:wall + t + 5000, source_last_req_ms:fixture.source_last_req_ms + t,
    cross:{...fixture.cross, spd_limit_kph:60, phases:[{dir:2,cur:1,next:3,cur_end_ms:wall + 63600,next_end_ms:wall + 66600}]} };
}
function regression(sample, at) {
  return { ...sample, sdk_status:2, cross:null, writer_reason:'SOURCE_REGRESSED', published_wall_ms:wall + at,
    source_age_at_publish_ms:-1, source_deadline_wall_ms:0 };
}
const first=fresh(0), second=fresh(4700);
const events = new Map([[0,first],[3500,regression(first,3500)],[4700,second],[5300,regression(second,5300)],
  [8500,regression(second,8500)],[10500,fresh(10500)]]);
const times = [...new Set([...events.keys(),0,1000,2000,3000,3499,4000,4699,5000,5299,6000,7000,8000,9000,
  9699,9700,9999,10000,10200,10501])].sort((a,b)=>a-b);
function replay(binary, legacy) {
  const policy = new Policy();
  const commands = [];
  for (const t of times) {
    const event = events.get(t);
    if (event) {
      policy.acceptSharedFile(JSON.stringify(event), wall + t, 20000 + t);
      // The old shared-file branch unconditionally expired null crossings.
      // Apply only that historical operation; use the same serializer and receiver in both runs.
      if (legacy && event.writer_reason === 'SOURCE_REGRESSED') policy.expire();
    }
    let wire = '';
    if (t % 1000 === 0 || event) {
      const sample = new Telemetry();
      sample.speedTenths = 0; sample.speedUntilMs = 20000 + t + 3000;
      policy.applyTo(sample, 20000 + t, 2);
      wire = ' ' + serialize(sample, 20000 + t);
    }
    commands.push(String(t) + wire);
  }
  const output = run(binary, [], {encoding:'utf8',input:commands.join('\n') + '\n'});
  const rows = output.trim().split(/\r?\n/).map(line => line.split(' ').map(Number));
  assert.equal(rows.length, times.length);
  for (const [i,[t,speed,limit,seconds,status,direction]] of rows.entries()) {
    assert.equal(t,times[i]); assert.equal(speed,0);
    const valid = legacy ? (t < 3500 || (t >= 4700 && t < 5300) || t >= 10500) : (t < 9700 || t >= 10500);
    assert.equal(limit,valid ? 60 : -1); assert.equal(status,valid ? 2 : -1); assert.equal(direction,valid ? 2 : 0);
    if (!valid) assert.equal(seconds,-1);
    else assert.ok(seconds > 0 && Math.abs(seconds - Math.ceil((63600 - t)/1000)) <= 1);
  }
  assert.equal(rows.find(r => r[0] === 3000)[3],61);
  assert.equal(rows.find(r => r[0] === 4700)[3],59);
  return rows;
}

function withReceiver(action) {
  const temp = fs.mkdtempSync(path.join(os.tmpdir(), 'navhud-ffe1-'));
  try {
    return action(build(temp));
  } finally {
    for (const name of ['replay', 'updateCruise.inc', 'parseNavJson.inc', 'Arduino.h']) fs.rmSync(path.join(temp,name), {force:true});
    fs.rmdirSync(temp);
  }
}
module.exports = {withReceiver, run};
if (require.main === module) withReceiver(binary => {
  const report = {kind:'synthetic_replay', physical_device:false, fragment_bytes:20, page:'UI_CRUISE',
    protocol:'SharedPilot v1 → production Harmony CruiseTelemetry/FFE1 → native JSON stream, ArduinoJson and ESP32 policies',
    comparison:'legacy models unconditional invalidation on SOURCE_REGRESSED; fixed uses current shared-file policy',
    columns:['ms','gps_speed_tenths','limit_kph','seconds','lamp_status','direction'],
    legacy:replay(binary,true), fixed:replay(binary,false)};
  const json = JSON.stringify(report,null,2) + '\n';
  if (process.argv[2]) fs.writeFileSync(process.argv[2],json);
  else process.stdout.write(json);
});
