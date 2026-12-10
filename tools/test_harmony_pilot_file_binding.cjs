const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const { stripTypeScriptTypes } = require('node:module');
const { test } = require('node:test');

const relative = '../harmony/entry/src/main/ets/';
const code = file => fs.readFileSync(path.join(__dirname, relative, file), 'utf8');
const binding = stripTypeScriptTypes(code('navi/PilotFileBinding.ets').replace(/^import [\s\S]*?;\r?\n/gm, '').replace(/^export /gm, ''), { mode: 'transform' });
const page = code('pages/Index.ets');
const begin = page.indexOf('  private async restorePilotFile(');
const end = page.indexOf('  private async startTestRoute(', begin);
assert.ok(begin >= 0 && end > begin);
const pageMethods = stripTypeScriptTypes('class Page {' + page.slice(begin, end) + '}');
const first = 'file://docs/storage/Users/currentUser/兼容应用数据/Download/Navigation/Navigation-traffic.json';
const other = first.replace('/Download/', '/Other/');
const nextTurn = () => new Promise(resolve => setImmediate(resolve));

function environment(system = { data: new Map(), grants: new Set() }) {
  const calls = [];
  const setup = { reject: '', block: null };
  const store = {
    getSync(k, def) {return system.data.has(k) ? system.data.get(k) : def;},
    putSync(k, val) {system.data.set(k, val);},
    flushSync() { calls.push('flush'); }
  };
  const policy = items => {
    assert.equal(items.length, 1);
    assert.equal(items[0].operationMode, 1);
    return items[0].uri;
  };
  const fsGrant = {
    OperationMode: { READ_MODE:1, WRITE_MODE:2 },
    async persistPermission(items) {
      const uri=policy(items);calls.push('persist '+uri);
      if (setup.block) await setup.block;
      if (setup.reject==='persist') throw new Error('temporary grant only');
      system.grants.add(uri);
    },
    async checkPersistentPermission(items) {
      const uri=policy(items);calls.push('check '+uri);return [system.grants.has(uri)];
    },
    async activatePermission(items) {
      const uri=policy(items);calls.push('activate '+uri);
      if (setup.reject==='activate' || !system.grants.has(uri)) throw new Error('grant revoked');
    },
    async deactivatePermission(items) { calls.push('deactivate '+policy(items)); },
    async revokePermission(items) {
      const uri=policy(items);calls.push('revoke '+uri);system.grants.delete(uri);
    }
  };
  const ctx=vm.createContext({ preferences:{ getPreferencesSync:()=>store }, fileShare:fsGrant,
    getContext:()=>({}), picker:{ DocumentSelectOptions:class {}, DocumentViewPicker:class {select(){return Promise.resolve([]);}} }});
  const api=vm.runInContext(binding + '\n({rememberPilotFile,resumePilotFile,releasePilotFile,PilotFileAccess})',ctx);
  const ctor=vm.runInContext(pageMethods+'\nPage',ctx);
  return { ...api, ctx, ctor, calls, setup, system };
}

test('cold start restores only the chosen, persisted read grant, including across a new JS process', async () => {
  const a=environment();
  assert.equal((await a.resumePilotFile({},false)).access,a.PilotFileAccess.NONE);
  assert.equal((await a.rememberPilotFile({},first)).access,a.PilotFileAccess.READY);
  await a.releasePilotFile({},false);
  const b=environment(a.system);
  const restore=await b.resumePilotFile({},false);
  assert.equal(restore.uri,first);
  assert.equal(restore.access,b.PilotFileAccess.READY);
  assert.deepEqual(b.calls,['check '+first,'activate '+first]);
});

test('user stop or a failed reopen stays paused across restart, manual continue reuses that URI', async () => {
  const a=environment();
  await a.rememberPilotFile({},first);
  await a.releasePilotFile({},true);
  const b=environment(a.system);
  assert.equal((await b.resumePilotFile({},false)).access,b.PilotFileAccess.PAUSED);
  assert.deepEqual(b.calls,[]);
  assert.equal((await b.resumePilotFile({},true)).access,b.PilotFileAccess.READY);
  assert.equal(b.system.data.get('enabled'),true);
  b.setup.reject='activate';
  assert.equal((await b.resumePilotFile({},false)).access,b.PilotFileAccess.RESELECT);
  const c=environment(b.system);
  assert.equal((await c.resumePilotFile({},false)).access,c.PilotFileAccess.PAUSED);
  assert.deepEqual(c.calls,[]);
});

test('temporary or revoked grants never substitute another file and do not auto-retry on every start', async () => {
  const a=environment();await a.rememberPilotFile({},first);
  a.setup.reject='persist';
  assert.equal((await a.rememberPilotFile({},other)).access,a.PilotFileAccess.SESSION_ONLY);
  assert.deepEqual([...a.system.grants],[]);
  assert.equal((await a.resumePilotFile({},false)).access,a.PilotFileAccess.NONE);
  a.setup.reject='';await a.rememberPilotFile({},first);a.system.grants.clear();
  assert.equal((await a.resumePilotFile({},false)).access,a.PilotFileAccess.RESELECT);
  const b=environment(a.system);
  assert.equal((await b.resumePilotFile({},false)).access,b.PilotFileAccess.NONE);
  assert.deepEqual(b.calls,[]);
  const before=b.calls.length;
  assert.equal((await b.rememberPilotFile({},'file://media/library/1')).access,b.PilotFileAccess.RESELECT);
  assert.equal(b.calls.length,before);
});

test('file replacement commits the new selection before teardown and new-page activation', async () => {
  const a=environment();await a.rememberPilotFile({},first);a.calls.length=0;
  let unblock;
  a.setup.block=new Promise(resolve=>{unblock=resolve;});
  const select=a.rememberPilotFile({},other);
  const release=a.releasePilotFile({},false);
  const reopen=a.resumePilotFile({},false);
  await nextTurn();assert.deepEqual(a.calls,['persist '+other]);unblock();
  await select;await release;assert.equal((await reopen).uri,other);
  assert.deepEqual(a.calls,['persist '+other,'flush','revoke '+first,'deactivate '+other,'check '+other,'activate '+other]);
});

test('cancelled picker preserves a working reader and a destroyed page ignores an old asynchronous restore', async () => {
  const a=environment();await a.rememberPilotFile({},first);
  const obj=new a.ctor();Object.assign(obj,{pageActive:true,pilotFilePicking:false,filePickerSession:0,changingMode:false,
    pilotEnabled:false,pilotFileEnabled:true,pilotFileState:'connected'});
  await obj.choosePilotFile();assert.equal(obj.pilotFileState,'connected');assert.equal(obj.pilotFileEnabled,true);
  let opened=false;obj.pilotFileEnabled=false;obj.startBoundPilotFile=()=>{opened=true;};
  let unblock;const gate=new Promise(resolve=>{unblock=resolve;});
  a.setup.block=gate;
  const replace=a.rememberPilotFile({},other);const restoring=obj.restorePilotFile(false);
  obj.pageActive=false;obj.filePickerSession++;unblock();await replace;await restoring;
  assert.equal(opened,false);
});

test('background restoration starts reading without running the foreground user-action path',async()=>{
  const a=environment();await a.rememberPilotFile({},first);
  const obj=new a.ctor();Object.assign(obj,{pageActive:true,pilotFilePicking:false,filePickerSession:0,pilotEnabled:false,pilotFileEnabled:false});
  const starts=[];obj.startBoundPilotFile=async(uri,manual)=>{starts.push([uri,manual]);};
  await obj.restorePilotFile(false);
  assert.deepEqual(starts,[[first,false]]);
  assert.equal(obj.pilotFileSaved,true);assert.equal(obj.pilotFilePicking,false);
});

test('master toggle opens saved file or picker when turned on and pauses file/http bridge when turned off', () => {
  const toggleBegin = page.indexOf('  private isPilotBridgeOn(');
  const toggleEnd = page.indexOf('  private async startBoundPilotFile(', toggleBegin);
  assert.ok(toggleBegin >= 0 && toggleEnd > toggleBegin);
  const ctx = vm.createContext({});
  const Ctor = vm.runInContext(stripTypeScriptTypes('class ToggleHost {' + page.slice(toggleBegin, toggleEnd) + '}\nToggleHost', { mode: 'transform' }), ctx);
  const host = new Ctor();
  const actions = [];
  Object.assign(host, {
    pilotFileEnabled: false, pilotEnabled: false, pilotFileSaved: false,
    pilotFilePicking: false, changingMode: false,
    restorePilotFile: manual => actions.push(['restore', manual]),
    choosePilotFile: () => actions.push(['choose']),
    pausePilotReader: () => { host.pilotFileEnabled = false; actions.push(['pause']); },
    togglePilotConnection: () => { host.pilotEnabled = false; actions.push(['disconnectHttp']); },
  });
  // Turning on without saved file launches document picker.
  host.setPilotBridgeEnabled(true);
  assert.deepEqual(actions, [['choose']]);
  // Turning on with saved file restores saved file directly as a user action.
  actions.length = 0; host.pilotFileSaved = true;
  host.setPilotBridgeEnabled(true);
  assert.deepEqual(actions, [['restore', true]]);
  // Turning on when already active is a no-op.
  actions.length = 0; host.pilotFileEnabled = true;
  host.setPilotBridgeEnabled(true);
  assert.deepEqual(actions, []);
  // Turning off pauses file reader immediately.
  host.setPilotBridgeEnabled(false);
  assert.deepEqual(actions, [['pause']]);
  assert.equal(host.isPilotBridgeOn(), false);
  // Turning off also disconnects HTTP pair-code bridge if active.
  actions.length = 0; host.pilotEnabled = true;
  host.setPilotBridgeEnabled(false);
  assert.deepEqual(actions, [['disconnectHttp']]);
  assert.equal(host.isPilotBridgeOn(), false);
  // Busy picker/mode switch ignores toggle changes.
  actions.length = 0; host.pilotFilePicking = true;
  host.setPilotBridgeEnabled(true);
  assert.deepEqual(actions, []);
});
