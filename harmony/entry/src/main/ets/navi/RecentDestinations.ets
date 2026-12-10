import { common } from '@kit.AbilityKit';
import { preferences } from '@kit.ArkData';
import type { DestinationCandidate } from './DestinationSearch';

const MAX_RECENT: number = 5;
const STORE_NAME: string = 'navigation_history';
const STORE_KEY: string = 'recent_destinations_v1';
let recent: DestinationCandidate[] = [];
let loaded: boolean = false;
let pendingWrite: boolean = false;

function clean(row: DestinationCandidate): DestinationCandidate | null {
  if (!row || typeof row !== 'object' || typeof row.name !== 'string') return null;
  const name = row.name.trim();
  const id = typeof row.id === 'string' ? row.id.trim() : '';
  const lat = row.latitude;
  const lon = row.longitude;
  const point = typeof lat === 'number' && Number.isFinite(lat) && Math.abs(lat) <= 90 &&
    typeof lon === 'number' && Number.isFinite(lon) && Math.abs(lon) <= 180 && (lat !== 0 || lon !== 0);
  if (name.length === 0 || (!point && id.length === 0)) return null;
  return { id: id, name: name, address: typeof row.address === 'string' ? row.address.trim() : '',
    latitude: point ? lat : null, longitude: point ? lon : null,
    source: typeof row.source === 'string' ? row.source : undefined };
}

function samePlace(a: DestinationCandidate, b: DestinationCandidate): boolean {
  if (a.id && b.id) return a.id === b.id;
  return a.latitude !== null && a.longitude !== null && b.latitude !== null && b.longitude !== null &&
    Math.abs(a.latitude - b.latitude) <= 0.00001 && Math.abs(a.longitude - b.longitude) <= 0.00001 &&
    (a.name === b.name || (a.address.length > 0 && a.address === b.address));
}

/** Rows arrive in most-recent-first order. Repeated places retain any useful older route fields. */
function mergeRows(rows: DestinationCandidate[]): DestinationCandidate[] {
  const kept: DestinationCandidate[] = [];
  for (const item of rows) {
    const row = clean(item);
    if (row === null) continue;
    const match = kept.find((other: DestinationCandidate): boolean => samePlace(other, row));
    if (match !== undefined) {
      if (!match.id) match.id = row.id;
      if (!match.address) match.address = row.address;
      if (!match.source) match.source = row.source;
      if (match.latitude === null) {
        match.latitude = row.latitude;
        match.longitude = row.longitude;
      }
    } else if (kept.length < MAX_RECENT) {
      kept.push(row);
    }
  }
  return kept;
}

function decode(raw: preferences.ValueType): DestinationCandidate[] {
  if (typeof raw !== 'string') return [];
  try {
    const rows = JSON.parse(raw) as DestinationCandidate[];
    return Array.isArray(rows) ? rows : [];
  } catch (_) { return []; }
}

function sync(ctx: common.UIAbilityContext): void {
  if (loaded && !pendingWrite) return;
  try {
    const store = preferences.getPreferencesSync(ctx, { name: STORE_NAME });
    if (!loaded) {
      // When the store was unavailable on startup, keep session visits ahead of the recovered history.
      recent = mergeRows(recent.concat(decode(store.getSync(STORE_KEY, '[]'))));
      loaded = true;
    }
    if (pendingWrite) {
      store.putSync(STORE_KEY, JSON.stringify(recent));
      store.flushSync();
      pendingWrite = false;
    }
  } catch (_) { /* Keep this session's order and retry on the next load or visit. */ }
}

export function loadRecentDestinations(ctx: common.UIAbilityContext): DestinationCandidate[] {
  sync(ctx);
  return mergeRows(recent);
}

export function rememberRecentDestination(ctx: common.UIAbilityContext, place: DestinationCandidate): DestinationCandidate[] {
  const newest = clean(place);
  if (newest !== null) {
    recent = mergeRows([newest].concat(recent));
    pendingWrite = true;
  }
  return loadRecentDestinations(ctx);
}
