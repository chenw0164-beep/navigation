// Exercise production ArkTS against a deterministic GATT and monotonic clock.
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const test = require('node:test');
const { stripTypeScriptTypes } = require('node:module');

const flush = () => new Promise(resolve => setImmediate(resolve));
const service = '0000ffe0-0000-1000-8000-00805f9b34fb';
const characteristic = '0000ffe1-0000-1000-8000-00805f9b34fb';
const target = [{ deviceId: 'test-device', deviceName: 'NaviRelay-175' }];
const discovery = () => Promise.resolve([{ serviceUuid: service, characteristics: [{ characteristicUuid: characteristic }] }]);
const pending = () => new Promise(() => {});

function fixture() {
  let now = 10000, nextId = 0, scan;
  const timers = new Map(), clients = [], transitions = [], events = [];
  const fx = { clients, transitions, events, scanFilters: [], service: discovery, onWrite: () => Promise.resolve() };
  const setTimer = (fn, delay) => {
    timers.set(++nextId, { fn, when: now + delay });
    return nextId;
  };
  const api = {
    GattWriteType: { WRITE_NO_RESPONSE: 1 },
    ScanDuty: { SCAN_MODE_LOW_LATENCY: 0 }, MatchMode: { MATCH_MODE_AGGRESSIVE: 0 },
    on(_key, fn) { scan = fn; },
    off(_key, fn) { if (scan === fn) scan = undefined; },
    stopBLEScan() {}, startBLEScan(filters) { fx.scanFilters.push(filters); },
    createGattClientDevice() {
      const g = {
        callbacks: {}, closes: 0, writes: [], serviceCalls: 0,
        on(key, fn) { this.callbacks[key] = fn; }, off(key) { delete this.callbacks[key]; },
        connect() {}, disconnect() {}, close() { this.closes++; },
        getServices() { this.serviceCalls++; return fx.service(this); },
        setBLEMtuSize(n) { this.callbacks.BLEMtuChange(n); },
        writeCharacteristicValue(c, type) {
          assert.equal(type, 1);
          this.writes.push(Buffer.from(c.characteristicValue));
          return fx.onWrite(this);
        }
      };
      clients.push(g);
      return g;
    }
  };
  const ctx = vm.createContext({
    console: { info() {}, warn() {}, error() {} },
    hilog: { info(_domain, _tag, message, ...args) { events.push([message, ...args]); },
      warn(_domain, _tag, message, ...args) { events.push([message, ...args]); } },
    util: { TextEncoder: class { encodeInto(str) { return Uint8Array.from(Buffer.from(str)); } } },
    monotonicMs: () => now, ble: api,
    constant: { ProfileConnectionState: { STATE_CONNECTED: 2, STATE_DISCONNECTED: 0 } },
    setTimeout: setTimer, clearTimeout: id => timers.delete(id)
  });
  for (const file of ['model/NaviState.ets', 'ble/BleClient.ets']) {
    const src = fs.readFileSync(path.join(__dirname, '../harmony/entry/src/main/ets', file), 'utf8')
      .replace(/^import [^\n]*\n/gm, '').replace(/^export\s+\{[^}]*\}\s+from\s+[^;]+;$/gm, '').replace(/^export /gm, '');
    vm.runInContext(stripTypeScriptTypes(src, { mode: 'transform' }), ctx);
  }
  const { Client, Nav, Cruise } = vm.runInContext('({ Client: BleClient, Nav: NaviModel, Cruise: CruiseTelemetry })',ctx);
  const client = new Client();
  client.setListener((ready, text) => transitions.push({ ready, recovering: client.isRecovering(), text }));
  return Object.assign(fx, { client, Nav, Cruise, now: () => now, scan: () => scan,
    setTimer, clearTimer: id => timers.delete(id),
    connect: g => g.callbacks.BLEConnectionStateChange({state: 2}),
    drop: g => g.callbacks.BLEConnectionStateChange({state: 0}),
    async step(ms) {
      await flush();
      const end = now + ms;
      while (true) {
        const due = [...timers].sort((a, b) => a[1].when - b[1].when)[0];
        if (!due || due[1].when > end) break;
        const [id, t] = due; timers.delete(id); now = t.when; t.fn(); await flush();
      }
      now = end; await flush();
    }
  });
}

async function ready(f) {
  f.client.beginScan();
  const listener = f.scan();
  listener(target);
  f.connect(f.clients[0]); await f.step(700);
  assert.equal(f.client.isConnected(), true);
  return listener;
}

test('duplicate scan delivery, duplicate link-up, and rediscover do not tear down the ready link', async () => {
  const f = fixture();
  f.client.beginScan();
  const listener = f.scan();
  listener(target);
  const g = f.clients[0];
  f.connect(g); f.connect(g);
  assert.equal(f.client.isConnected(), false);
  assert.equal(f.client.isRecovering(), false);
  await f.step(700);
  assert.equal(f.client.isConnected(), true);
  listener(target); f.client.connectTo(target[0].deviceId); f.client.beginScan(); f.client.endScan();
  assert.equal(g.serviceCalls, 1);
  assert.equal(g.closes, 0);
  assert.equal(f.clients.length, 1);
  assert.equal(f.transitions.filter(x => x.ready).length, 1);
});

test('stopping scanning detaches old callbacks even during a subsequent scan', async () => {
  const f = fixture(), c = f.client;
  c.beginScan(); const old = f.scan(); c.endScan(); old(target);
  c.beginScan(); old(target); assert.equal(f.clients.length, 0);
  f.scan()(target); const g = f.clients[0], late = g.callbacks.BLEConnectionStateChange;
  c.endScan(); late({ state: 2 }); await f.step(20000);
  assert.equal(c.isConnected(), false); assert.equal(c.isRecovering(), false); assert.equal(f.clients.length, 1);
});

test('discovery timeout closes exactly one stalled client; late discovery is ignored', async () => {
  const f = fixture(); let release;
  f.service = () => new Promise(r => { release = r; });
  f.client.start('test-device'); f.connect(f.clients[0]); await f.step(8000);
  assert.equal(f.clients[0].closes, 1); assert.equal(f.client.isConnected(), false);
  await f.step(500); assert.equal(f.clients.length, 2);
  release(await discovery()); await flush();
  assert.equal(f.client.isConnected(), false);
  f.service = discovery; f.connect(f.clients[1]); await f.step(700);
  assert.equal(f.client.isConnected(), true); assert.equal(f.clients[1].closes, 0);
});

test('absent FFE1 exhausts service retries; repeated failed connections use one capped retry', async () => {
  const f = fixture(); f.service = async () => [];
  f.client.start('test-device'); f.connect(f.clients[0]); await f.step(4700);
  assert.equal(f.clients[0].serviceCalls, 6); assert.equal(f.clients[0].closes, 1);
  assert.equal(f.client.isConnected(), false);
  for (const delay of [500,1000,1500,2000,2500,3000,3500,4000,4500,5000,5000]) {
    const n = f.clients.length;
    await f.step(delay-1); assert.equal(f.clients.length,n);
    await f.step(1); assert.equal(f.clients.length,n+1);
    await f.step(15000); assert.equal(f.clients.at(-1).closes,1);
  }
  f.client.disconnect(); await f.step(30000);
  assert.equal(f.clients.length,12);
});

test('a session retains recovery intent after actual link loss but explicit stop cancels it', async () => {
  const f = fixture(); await ready(f);
  const g = f.clients[0], oldState = g.callbacks.BLEConnectionStateChange;
  f.drop(g);
  assert.deepEqual(f.transitions.at(-1),{ready:false,recovering:true,text:'蓝牙已断开，正在重连'});
  await f.step(500); oldState({state:2}); assert.equal(f.client.isConnected(),false);
  f.connect(f.clients[1]); await f.step(700); assert.equal(f.client.isConnected(),true);
  f.drop(f.clients[1]); f.client.disconnect(); assert.equal(f.transitions.at(-1).recovering,false);
  await f.step(9000); assert.equal(f.clients.length,2);
});

test('a missing write callback retires the client; its late completion cannot finish a new frame', async () => {
  const f = fixture(); await ready(f); let finish;
  f.onWrite = () => new Promise(r => { finish=r; });
  const v = new f.Cruise(); v.speedTenths = 123; v.speedUntilMs = f.now()+3000;
  f.client.pushCruise(v); assert.equal(f.clients[0].writes.length,1);
  await f.step(2500); assert.equal(f.clients[0].closes,1);
  assert.equal(f.client.getCompletedNoResponseFrames(),0); assert.equal(f.client.isRecovering(),true);
  const later = new f.Cruise(); later.speedTenths = 234; later.speedUntilMs = f.now()+3000;
  f.client.pushCruise(later);
  await f.step(500); f.onWrite=()=>Promise.resolve(); f.connect(f.clients[1]);
  await f.step(700);
  assert.equal(JSON.parse(f.clients[1].writes[0]).cr_spd,234);
  assert.equal(f.client.getCompletedNoResponseFrames(),1);
  finish(); await f.step(1000); assert.equal(f.client.getCompletedNoResponseFrames(),1);
});

test('reconnect never replays expired navigation or extends cruise speed and lamp deadlines', async () => {
  const f = fixture(); await ready(f);
  const v = new f.Cruise(); v.speedTenths = 20; v.speedUntilMs=f.now()+1000;
  v.lightSeconds=6; v.lightStatus=2; v.lightDirection=2; v.lightObservedMs=f.now(); v.lightUntilMs=f.now()+1000;
  const n=new f.Nav(); n.navActive=true; n.road='旧路';
  f.client.pushCruise(v); f.client.push(n); await f.step(500);
  f.drop(f.clients[0]);
  await f.step(4200); f.connect(f.clients[1]); await f.step(700);
  const packet=JSON.parse(f.clients[1].writes[0]);
  assert.equal(packet.status,'cruise_only'); assert.equal(packet.cr_spd,-1); assert.equal(packet.tl_s,-1);
});

test('terminal write errors reconnect immediately, repeated busy errors exhaust one retry budget', async () => {
  for (const [code,expected] of [[2901003,1],[2901001,5]]) {
    const f=fixture(); await ready(f);
    f.onWrite=async()=>{throw {code};};f.client.pushCruise(new f.Cruise());
    await f.step(240);
    assert.equal(f.clients[0].writes.length,expected); assert.equal(f.clients[0].closes,1);
    assert.equal(f.client.getCompletedNoResponseFrames(),0);
    assert.ok(f.events.some(x=>x.includes('write_error')&&x.includes(code)));
  }
});

function observation(f, tenths, ttl = 3000) {
  const v = new f.Cruise();
  v.speedTenths = tenths;
  v.speedUntilMs = f.now() + ttl;
  return v;
}

test('one ATT write uses actual remaining GPS time; retry uses the latest observation or clears an expired speed', async () => {
  const f = fixture(); await ready(f); const g = f.clients[0];
  let busy = true;
  f.onWrite = async () => { if (busy) { busy = false; throw {code: 2901001}; } };
  f.client.pushCruise(observation(f, 420, 190));
  const first = JSON.parse(g.writes[0]); assert.equal(first.cr_spd,420); assert.equal(first.cr_ttl_ms,190);
  await f.step(20); f.client.pushCruise(observation(f, 80, 1100)); await f.step(40);
  const replacement = JSON.parse(g.writes[1]);
  assert.equal(replacement.cr_spd,80); assert.equal(replacement.cr_ttl_ms,1060);
  await f.step(100); assert.equal(g.writes.length,2); // No duplicate of the coalesced update.
  busy=true; f.client.pushCruise(observation(f,52,25)); await f.step(60);
  assert.equal(JSON.parse(g.writes[2]).cr_ttl_ms,25);
  assert.equal(JSON.parse(g.writes[3]).cr_ttl_ms,0); assert.equal(JSON.parse(g.writes[3]).cr_spd,-1);
});

test('single-packet retry keeps the original navigation event and sends the queued route only afterwards', async () => {
  const f=fixture(); await ready(f); const g=f.clients[0];
  const original=new f.Nav(); original.road='原'; original.navigationEnded=true;
  f.onWrite=async () => { if (g.writes.length === 1) throw {code:2901001}; };
  f.client.push(original);
  const encoded = JSON.parse(g.writes[0]);
  original.road='改'; original.navigationEnded=false;
  const later=new f.Nav(); later.road='新'; later.navActive=true;
  f.client.push(later); f.client.pushCruise(observation(f,125)); await f.step(60);
  const retry=JSON.parse(g.writes[1]);
  assert.equal(retry.road,'原'); assert.equal(retry.nav_end,1); assert.equal(retry.ts,encoded.ts);
  assert.equal(retry.cr_spd,125); assert.equal(retry.cr_ttl_ms,2940);
  await f.step(30); assert.equal(JSON.parse(g.writes[2]).road,'新'); assert.equal(JSON.parse(g.writes[2]).nav_end,undefined);
});

test('a busy middle ATT fragment cannot splice in a later GPS fix; the second packet carries it separately', async () => {
  const f=fixture(); await ready(f); const g=f.clients[0]; g.callbacks.BLEMtuChange(23);
  const accepted=[]; let attempt=0;
  f.onWrite=async () => {
    if (++attempt===2) throw {code:2901001};
    accepted.push([f.now(),g.writes.at(-1)]);
  };
  const start=f.now(); f.client.pushCruise(observation(f,425)); await f.step(48);
  f.client.pushCruise(observation(f,75)); await f.step(1600);
  const packets=[]; let parts=[];
  for (const [t,chunk] of accepted) {
    parts.push(chunk);
    if (chunk.at(-1) === 125) { packets.push([t,JSON.parse(Buffer.concat(parts))]); parts=[]; }
  }
  assert.equal(parts.length,0); assert.equal(packets.length,2);
  assert.equal(packets[0][1].cr_spd,425); assert.equal(packets[1][1].cr_spd,75);
  assert.ok(packets[0][0] + packets[0][1].cr_ttl_ms <= start+3000);
  assert.ok(packets[1][0] + packets[1][1].cr_ttl_ms <= start+48+3000);
  assert.equal(f.client.getCompletedNoResponseFrames(),2);
});

test('production GNSS observations decelerate to zero, expire and recover on an uninterrupted FFE1 link', async () => {
  const f=fixture(); await ready(f);
  let listener;
  const geo={isLocationEnabled:()=>true,UserActivityScenario:{NAVIGATION:1},LocationSourceType:{GNSS:1,NETWORK:2,RTK:4},
    onLocationChange(_req,cb){listener=cb;},offLocationChange(){},on(){},off(){}};
  const source=fs.readFileSync(path.join(__dirname,'../harmony/entry/src/main/ets/navi/NativeCruiseLocation.ets'),'utf8')
    .replace(/^import .*;\r?$/gm,'').replace(/^export /gm,'');
  const tracker=vm.runInNewContext(stripTypeScriptTypes(source)+'\nnew NativeCruiseLocation()',{
    geoLocationManager:geo, systemDateTime:{TimeType:{STARTUP:1},getUptime:f.now},hilog:{info(){}},
    setTimeout:f.setTimer,clearTimeout:f.clearTimer});
  const start=f.now(), frames=[];
  f.onWrite=async g => frames.push([f.now()-start,g.writes.at(-1).toString()]);
  assert.equal(tracker.start((speed,observedAt)=>{
    const v=new f.Cruise(); v.speedTenths=speed; v.speedUntilMs=speed<0?0:observedAt+3000;
    f.client.pushCruise(v);
  }), true);
  function fix(mps,sourceType=1) {
    listener({sourceType,timeSinceBoot:f.now()*1e6,speed:mps,accuracy:4,speedAccuracy:0.3,isFromMock:false});
  }
  fix(15); await f.step(1000); fix(8); await f.step(1000); fix(0); await f.step(1000);
  fix(31,2); await f.step(2000); await f.step(600); fix(5); await f.step(50);
  assert.deepEqual(frames.map(([ms,data])=>[ms,JSON.parse(data).cr_spd,JSON.parse(data).cr_ttl_ms]),
    [[0,-1,0],[30,540,2970],[1000,288,3000],[2000,0,3000],[5000,-1,0],[5600,180,3000]]);
  assert.equal(f.client.isConnected(),true);

  // Optional native renderer integration run on a host with C++ and ArduinoJson.
  const reportPath=process.env.AMAP_GPS_RECEIVER_REPLAY_REPORT;
  if (reportPath) {
    const {withReceiver,run}=require('./replay_cruise_ffe1.cjs');
    const cases=withReceiver(binary=>[true,false].map(deliverInvalidation=>{
      const wire=new Map(frames.filter(([ms])=>deliverInvalidation || ms!==5000));
      const times=[0,30,1000,2000,3000,4750,4975,4999,5000,5025,5599,5600];
      const input=times.map(ms=>String(ms)+(wire.has(ms)?' '+wire.get(ms):'')).join('\n')+'\n';
      const display=run(binary,['--display-speed'],{encoding:'utf8',input}).trim().split(/\r?\n/).map(line=>line.split(' '));
      for(const [msText,value,hint,state] of display) {
        const ms=Number(msText), expected=ms<30?'--':ms<1000?'54':ms<2000?'29':ms<5000?'0':ms<5600?'--':'18';
        assert.deepEqual([value,hint,state],[expected,expected==='--'?'等待定位':'GPS','已连接']);
      }
      return {explicit_invalidation_delivered:deliverInvalidation,rows:display};
    }));
    fs.writeFileSync(reportPath,JSON.stringify({kind:'host_replay',physical_device:false,
      input:'Controlled GNSS platform callbacks in m/s, one ignored network fix',phone_mtu:517,
      receiver:'native ESP32 json_rx_stream + ArduinoJson parseNavJson + updateCruise, recording text slots',
      wire:frames.map(([ms,data])=>({ms,speed_tenths:JSON.parse(data).cr_spd,remaining_ms:JSON.parse(data).cr_ttl_ms})),
      display_columns:['ms','speed_kph','source','connection'],cases},null,2)+'\n');
  }
});

test('BLE target name is unified to NaviRelay-175 across Harmony BleClient, Index UI, and 1.75 firmware', async () => {
  const f = fixture();
  f.client.beginScan();
  assert.deepEqual(JSON.parse(JSON.stringify(f.scanFilters.at(-1))), [{ name: 'NaviRelay-175' }]);
  const listener = f.scan();
  listener([{ deviceId: 'legacy-185', deviceName: 'NaviRelay-185' }]);
  assert.equal(f.clients.length, 0);
  listener([{ deviceId: 'dev-175', deviceName: 'NaviRelay-175' }]);
  assert.equal(f.clients.length, 1);

  const bleSrc = fs.readFileSync(path.join(__dirname, '../harmony/entry/src/main/ets/ble/BleClient.ets'), 'utf8');
  const indexSrc = fs.readFileSync(path.join(__dirname, '../harmony/entry/src/main/ets/pages/Index.ets'), 'utf8');
  const fw175Src = fs.readFileSync(path.join(__dirname, '../amapnavi175/amapnavi175.ino'), 'utf8');
  assert.match(bleSrc, /const TARGET_NAME:\s*string\s*=\s*'NaviRelay-175';/);
  assert.match(indexSrc, /搜索 NaviRelay-175/);
  assert.doesNotMatch(indexSrc, /NaviRelay-185/);
  assert.match(fw175Src, /kDeviceName\s*=\s*"NaviRelay-175";/);
  assert.doesNotMatch(fw175Src, /NaviRelay-185/);
});


