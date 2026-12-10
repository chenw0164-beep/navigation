import { common } from '@kit.AbilityKit';
import { fileShare } from '@kit.CoreFileKit';
import { preferences } from '@kit.ArkData';
import { isLocalPilotDocument, PilotFileAccess, SavedPilotFile } from './PilotFileBinding';

function readWritePolicy(uri: string): fileShare.PolicyInfo[] {
  return [{ uri: uri, operationMode: fileShare.OperationMode.READ_MODE | fileShare.OperationMode.WRITE_MODE }];
}

let pending: Promise<void> = Promise.resolve();

function ordered(job: () => Promise<SavedPilotFile>): Promise<SavedPilotFile> {
  const result = pending.then(job);
  pending = result.then((): void => {}, (): void => {});
  return result;
}

function storeFor(ctx: common.UIAbilityContext): preferences.Preferences {
  return preferences.getPreferencesSync(ctx, { name: 'pilot_route_binding' });
}

function uriIn(store: preferences.Preferences): string {
  const uri = store.getSync('uri', '');
  return typeof uri === 'string' && isLocalPilotDocument(uri) ? uri : '';
}

function save(store: preferences.Preferences, uri: string, enabled: boolean): void {
  store.putSync('uri', uri);
  store.putSync('enabled', enabled);
  store.flushSync();
}

async function revoke(uri: string): Promise<void> {
  try { await fileShare.revokePermission(readWritePolicy(uri)); } catch (_) { /* Grant may already have been revoked. */ }
}

export function rememberPilotRouteFile(ctx: common.UIAbilityContext, uri: string): Promise<SavedPilotFile> {
  return ordered(async (): Promise<SavedPilotFile> => {
    if (!isLocalPilotDocument(uri)) return { uri: '', access: PilotFileAccess.RESELECT };
    const store = storeFor(ctx);
    const old = uriIn(store);
    let persistent = false;
    try {
      await fileShare.persistPermission(readWritePolicy(uri));
      persistent = true;
    } catch (_) {
      try { persistent = (await fileShare.checkPersistentPermission(readWritePolicy(uri)))[0] === true; } catch (_) {}
    }
    try {
      save(store, persistent ? uri : '', persistent);
    } catch (error) {
      if (persistent && old !== uri) await revoke(uri);
      throw error as Error;
    }
    if (old.length > 0 && old !== uri) await revoke(old);
    return { uri: uri, access: persistent ? PilotFileAccess.READY : PilotFileAccess.SESSION_ONLY };
  });
}

export function resumePilotRouteFile(ctx: common.UIAbilityContext, userAction: boolean): Promise<SavedPilotFile> {
  return ordered(async (): Promise<SavedPilotFile> => {
    const store = storeFor(ctx);
    const uri = uriIn(store);
    if (uri.length === 0) return { uri: '', access: PilotFileAccess.NONE };
    if (!userAction && store.getSync('enabled', false) !== true) {
      return { uri: uri, access: PilotFileAccess.PAUSED };
    }
    try {
      const policy = readWritePolicy(uri);
      if ((await fileShare.checkPersistentPermission(policy))[0] !== true) {
        save(store, '', false);
        return { uri: '', access: PilotFileAccess.RESELECT };
      }
      await fileShare.activatePermission(policy);
    } catch (_) {
      save(store, uri, false);
      return { uri: uri, access: PilotFileAccess.RESELECT };
    }
    if (userAction) save(store, uri, true);
    return { uri: uri, access: PilotFileAccess.READY };
  });
}

export function releasePilotRouteFile(ctx: common.UIAbilityContext, disableRestore: boolean): Promise<SavedPilotFile> {
  return ordered(async (): Promise<SavedPilotFile> => {
    const store = storeFor(ctx);
    const uri = uriIn(store);
    if (uri.length === 0) return { uri: '', access: PilotFileAccess.NONE };
    if (disableRestore) save(store, uri, false);
    try { await fileShare.deactivatePermission(readWritePolicy(uri)); } catch (_) {}
    return { uri: uri, access: PilotFileAccess.PAUSED };
  });
}

export function reactivatePilotRouteFile(uri: string): Promise<boolean> {
  const result = pending.then(async (): Promise<boolean> => {
    if (!isLocalPilotDocument(uri)) return false;
    try {
      const policy = readWritePolicy(uri);
      if ((await fileShare.checkPersistentPermission(policy))[0] !== true) {
        return false;
      }
      await fileShare.activatePermission(policy);
      return true;
    } catch (_) {
      return false;
    }
  });
  pending = result.then((): void => {}, (): void => {});
  return result;
}
