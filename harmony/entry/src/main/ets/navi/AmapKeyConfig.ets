import { common } from '@kit.AbilityKit';
import { preferences } from '@kit.ArkData';

/**
 * 公开版默认不内置个人高德 Key；用户在 App「设备 → 高德 API Key」中输入后持久化保存。
 * 如个人私用构建希望默认预置 Key，也可仅在本地修改此常量（切勿将个人 Key 提交到公开仓库）。
 */
export const DEFAULT_COMPILED_AMAP_KEY: string = '';

export const AMAP_KEY_STORE: string = 'amap_key_config';
export const AMAP_KEY_FIELD: string = 'api_key_v1';

const PLACEHOLDER_KEYS: string[] = [
  'YOUR_AMAP_HARMONYOS_API_KEY',
  'YOUR_AMAP_KEY',
  'YOUR_API_KEY',
  'REPLACE_WITH_YOUR_AMAP_KEY'
];

let activeKeyCache: string = '';

/** 去除首尾及粘贴带入的空白/换行，并过滤占位字符串 */
export function normalizeAmapKey(raw: string): string {
  const cleaned: string = raw.replace(/\s+/g, '').trim();
  if (cleaned.length === 0) return '';
  const upper: string = cleaned.toUpperCase();
  for (let i = 0; i < PLACEHOLDER_KEYS.length; i++) {
    if (upper === PLACEHOLDER_KEYS[i]) return '';
  }
  return cleaned;
}

/** 校验高德 Key 格式（标准为 32 位十六进制字符串，放宽为 16..64 位字母/数字/下划线/连字符以兼容未来变更） */
export function isValidAmapKey(raw: string): boolean {
  const key: string = normalizeAmapKey(raw);
  if (key.length < 16 || key.length > 64) return false;
  return /^[A-Za-z0-9_-]+$/.test(key);
}

/** 脱敏展示当前已生效 Key（保留前 4 位与后 4 位） */
export function maskAmapKey(raw: string): string {
  const key: string = normalizeAmapKey(raw);
  if (key.length === 0) return '未配置';
  if (key.length <= 8) return '****';
  return key.substring(0, 4) + '****' + key.substring(key.length - 4);
}

/** 优先级：用户手动保存的 Key > 编译默认 Key > 空字符串 */
export function resolveEffectiveAmapKey(
  savedUserKey: string,
  compiledDefaultKey: string = DEFAULT_COMPILED_AMAP_KEY
): string {
  const userKey: string = normalizeAmapKey(savedUserKey);
  if (isValidAmapKey(userKey)) return userKey;
  const fallbackKey: string = normalizeAmapKey(compiledDefaultKey);
  if (isValidAmapKey(fallbackKey)) return fallbackKey;
  return '';
}

export function setActiveAmapKey(raw: string): void {
  const normalized: string = normalizeAmapKey(raw);
  activeKeyCache = isValidAmapKey(normalized) ? normalized : '';
}

export function getActiveAmapKey(): string {
  return activeKeyCache;
}

function storeFor(ctx: common.UIAbilityContext): preferences.Preferences {
  return preferences.getPreferencesSync(ctx, { name: AMAP_KEY_STORE });
}

export function loadSavedAmapKey(ctx: common.UIAbilityContext): string {
  try {
    const store = storeFor(ctx);
    const val = store.getSync(AMAP_KEY_FIELD, '');
    return typeof val === 'string' && isValidAmapKey(val) ? normalizeAmapKey(val) : '';
  } catch (_) {
    return '';
  }
}

export function loadEffectiveAmapKey(
  ctx: common.UIAbilityContext,
  compiledDefaultKey: string = DEFAULT_COMPILED_AMAP_KEY
): string {
  const saved: string = loadSavedAmapKey(ctx);
  const effective: string = resolveEffectiveAmapKey(saved, compiledDefaultKey);
  setActiveAmapKey(effective);
  return effective;
}

export function saveUserAmapKey(ctx: common.UIAbilityContext, raw: string): boolean {
  const cleaned: string = normalizeAmapKey(raw);
  if (!isValidAmapKey(cleaned)) return false;
  const store = storeFor(ctx);
  store.putSync(AMAP_KEY_FIELD, cleaned);
  store.flushSync();
  setActiveAmapKey(cleaned);
  return true;
}

export function clearUserAmapKey(
  ctx: common.UIAbilityContext,
  compiledDefaultKey: string = DEFAULT_COMPILED_AMAP_KEY
): string {
  try {
    const store = storeFor(ctx);
    store.deleteSync(AMAP_KEY_FIELD);
    store.flushSync();
  } catch (_) {
    try {
      const store = storeFor(ctx);
      store.putSync(AMAP_KEY_FIELD, '');
      store.flushSync();
    } catch (_2) { }
  }
  const effective: string = resolveEffectiveAmapKey('', compiledDefaultKey);
  setActiveAmapKey(effective);
  return effective;
}
