const assert = require('node:assert/strict');
const { readFileSync } = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const { test } = require('node:test');
const { stripTypeScriptTypes } = require('node:module');

const file = path.resolve(__dirname, '../harmony/entry/src/main/ets/pages/Index.ets');
const source = readFileSync(file, 'utf8');
const edit = source.indexOf('  private editDestination(');
const end = source.indexOf('  private async startNavi(', edit);
assert.ok(edit >= 0 && end > edit);
const methods = stripTypeScriptTypes('class SearchPanel {' + source.slice(edit, end) + '}');
function panel() {
  const pending = [];
  const timers = new Map();
  let lastId = 0;
  const ctx = vm.createContext({
    setTimeout: fn => { timers.set(++lastId, fn); return lastId; },
    clearTimeout: id => timers.delete(id),
    suggestDestinations: (_, keyword, city) => new Promise(resolve => pending.push({ keyword, city, resolve, hint: true })),
    KeyboardAvoidMode: { RESIZE: 1 },
    getContext: () => ({}),
    searchDestinations: (_, keyword) => new Promise(resolve => pending.push({ keyword, resolve })),
    searchSystemDestinations: (_, keyword) => new Promise(resolve => pending.push({ keyword, resolve, system: true })),
  });
  const editor = vm.runInContext(methods + '\nnew SearchPanel()', ctx);
  Object.assign(editor, { pageActive: true, changingMode: false, searching: false, searchRevision: 0, suggestionTimer: -1, pageVisible: true, activeMenu: 0, destinationPickerOpen: true, searchCity: '',
    getUIContext: () => ({ getFocusController: () => ({ clearFocus() {} }) }),
    sdk: { init: () => true }, destText: '', selectedPlace: null, recentDestinations: [] });
  return { editor, pending, fire() {
    const jobs = [...timers.values()]; timers.clear(); for (const fn of jobs) fn();
  } };
}
const place = name => ({ id: name, name, address: '', latitude: null, longitude: null });

test('an AMap provider error offers a separate system lookup with the chosen city', async () => {
  const { editor, pending } = panel();
  editor.editDestination('万达广场');
  editor.editCity('东莞');
  const first = editor.searchPlaces();
  pending[0].resolve({ candidates: [], message: '高德搜索鉴权失败（1008）', code: 1008 });
  await first;
  assert.equal(editor.offerSystemSearch, true);
  assert.equal(pending.length, 1);
  const second = editor.searchPlaces(true);
  assert.equal(pending[1].system, true);
  assert.equal(pending[1].keyword, '东莞万达广场');
  pending[1].resolve({ candidates: [place('万达广场')], message: '系统地址匹配，请选择目的地', usedSystemService: true });
  await second;
  assert.equal(editor.offerSystemSearch, false);
  assert.match(editor.searchMessage, /系统地址/);
});

test('editing a keyword invalidates an older network response while the next search is pending', async () => {
  const { editor, pending } = panel();
  editor.editDestination('A');
  const old = editor.searchPlaces();
  editor.editDestination('B');
  const current = editor.searchPlaces();
  pending[0].resolve({ candidates: [place('A')], message: '' });
  await old;
  assert.equal(editor.searching, true);
  assert.equal(editor.searchResults.length, 0);
  pending[1].resolve({ candidates: [place('B')], message: '' });
  await current;
  assert.equal(editor.searchResults[0].name, 'B');
  assert.equal(editor.searching, false);
});

test('choosing a place survives a tab change, and editing its name clears its route target', async () => {
  const { editor, pending } = panel();
  editor.editDestination('公园');
  const request = editor.searchPlaces();
  editor.activeMenu = 3;
  const target = place('东湖公园');
  pending[0].resolve({ candidates: [target], message: '' });
  await request;
  editor.activeMenu = 0;
  editor.choosePlace(editor.searchResults[0]);
  assert.equal(editor.selectedPlace, target);
  assert.equal(editor.destText, target.name);
  assert.equal(editor.searchResults.length, 0);
  editor.editDestination('东湖公园南门');
  assert.equal(editor.selectedPlace, null);
});

test('typing replaces the pending hint request, preserves provider order and shows up to eight actual places', async () => {
  const { editor, pending, fire } = panel();
  editor.editDestination('东'); editor.editDestination('东莞'); editor.editCity('广东');
  fire();
  assert.deepEqual(pending.map(p => [p.keyword, p.city, p.hint]), [['东莞', '广东', true]]);
  const candidates = Array.from({ length: 10 }, (_, i) => ({ ...place('地点' + i), latitude: 23, longitude: 113 + i / 100 }));
  pending[0].resolve({ candidates, message: '' });
  await new Promise(resolve => setImmediate(resolve));
  assert.deepEqual([...editor.searchResults], candidates.slice(0, 8));
  editor.choosePlace(editor.searchResults[7]);
  assert.equal(editor.selectedPlace, candidates[7]);
  assert.equal(editor.destinationPickerOpen, false);
});

test('an obsolete hint cannot supersede a submitted search or reopen a closed panel', async () => {
  const { editor, pending, fire } = panel();
  editor.editDestination('东莞'); fire();
  const submitted = editor.searchPlaces();
  pending[1].resolve({ candidates: [place('原生搜索')], message: '' });
  await submitted;
  pending[0].resolve({ candidates: [place('旧联想')], message: '' });
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(editor.searchResults[0].name, '原生搜索');
  editor.editDestination('虎门'); fire();
  editor.closePlaceSearch();
  pending[2].resolve({ candidates: [place('迟到的结果')], message: '' });
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(editor.searchResults.length, 0);
  assert.equal(editor.destinationPickerOpen, false);
  editor.editDestination(''); fire();
  assert.equal(pending.length, 3);
});

test('the suggestion list resizes above the input method and restores the previous mode on close', () => {
  const { editor } = panel();
  let mode = 2;
  editor.destinationPickerOpen = false;
  editor.searchResults = [];
  editor.getUIContext = () => ({
    getKeyboardAvoidMode: () => mode,
    setKeyboardAvoidMode: v => { mode = v; },
    getFocusController: () => ({ clearFocus() {} })
  });
  editor.openPlaceSearch();
  assert.equal(mode, 1);
  editor.openPlaceSearch();
  editor.closePlaceSearch();
  assert.equal(mode, 2);
  editor.routeMode = 'simulation';
  editor.openPlaceSearch();
  assert.equal(editor.destinationPickerOpen, false);
});

test('the picker shows recent destinations on open or clear, and reuses a saved route target offline', async () => {
  const { editor, pending, fire } = panel();
  const target = { ...place('公园南门'), address: '公园路8号', latitude: 23.02, longitude: 113.85 };
  assert.equal(editor.showingRecentDestinations(), false);
  editor.recentDestinations = [target];
  assert.equal(editor.showingRecentDestinations(), true);
  editor.choosePlace(target);
  assert.equal(editor.selectedPlace, target);
  assert.equal(editor.showingRecentDestinations(), true);
  editor.destinationPickerOpen = true;
  editor.editDestination('东莞');
  assert.equal(editor.showingRecentDestinations(), false);
  fire();
  editor.editDestination('');
  pending[0].resolve({ candidates: [place('旧搜索结果')], message: '' });
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(editor.showingRecentDestinations(), true);
  assert.equal(editor.searchResults.length, 0);
  assert.equal(editor.recentDestinations[0], target);
});
