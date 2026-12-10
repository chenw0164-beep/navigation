import { common } from '@kit.AbilityKit';
import { BusinessError } from '@kit.BasicServicesKit';
import { geoLocationManager } from '@kit.LocationKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { CoordinateConverter, CoordType, DPoint } from '@amap/amap_lbs_location';
import type { DestinationCandidate, DestinationSearchResult } from './DestinationSearch';

const LOOKUP_LIMIT: number = 5;
const TIME_LIMIT_MS: number = 6000;

function empty(message: string, code: number | null = null): DestinationSearchResult {
  return { candidates: [], message: message, code: code, usedSystemService: true };
}

function valid(latitude: number, longitude: number): boolean {
  return Number.isFinite(latitude) && Number.isFinite(longitude) && Math.abs(latitude) <= 90 &&
    Math.abs(longitude) <= 180 && (latitude !== 0 || longitude !== 0);
}

function matchAddress(ctx: common.UIAbilityContext, item: geoLocationManager.GeoAddress): DestinationCandidate | null {
  const latitude = item.latitude ?? Number.NaN;
  const longitude = item.longitude ?? Number.NaN;
  if (!valid(latitude, longitude)) return null;
  const place = (item.placeName ?? '').trim();
  const administrative = [item.countryName, item.administrativeArea, item.subAdministrativeArea, item.locality,
    item.subLocality].map((v: string | undefined): string => (v ?? '').trim()).filter((v: string): boolean => v.length > 0);
  const adminText = administrative.join('');
  const addressParts = [item.roadName, item.subRoadName, item.premises].map((v: string | undefined): string =>
    (v ?? '').trim()).filter((v: string): boolean => v.length > 0);
  const detail = (item.descriptions ?? []).map((v: string): string => v.trim()).find((v: string): boolean =>
    v.length > 0 && !adminText.includes(v));
  const address = detail ?? (adminText + addressParts.join(''));
  // Geocoders may return only a city or district centroid for an unknown business.
  // Never label that coordinate with the caller's search text.
  const isAdministrative = (text: string): boolean => text.length === 0 || adminText.includes(text) ||
    (/(?:省|自治区|行政区|自治州|自治县|市|区|县|镇|乡|街道)$/.test(text) &&
      !/(?:超市|校区|景区|小区|服务区|园区)$/.test(text));
  const namedPlace: boolean = !isAdministrative(place) && !addressParts.some((part: string): boolean => part === place);
  const hasPremises: boolean = (item.premises ?? '').trim().length > 0 || /[0-9〇一二三四五六七八九十]+(?:号|弄|栋|幢|座)/.test(address);
  // Some providers fill only the full formatted address. Keep its specific remainder, not a street centroid.
  let residual: string = detail ?? '';
  for (const part of administrative.concat(addressParts)) residual = residual.replace(part, '');
  residual = residual.replace(/[\s,，·-]/g, '');
  const detailedPlace: boolean = residual.length > 1 && !isAdministrative(residual) && !/(路|街|巷|道)$/.test(residual);
  if (!namedPlace && !hasPremises && !detailedPlace) return null;
  const title = namedPlace ? place : address;
  if (title.length === 0) return null;

  // Location Kit returns WGS-84, whereas the navigation SDK expects AMap coordinates.
  const point = new CoordinateConverter(ctx).from(CoordType.GPS).coord(new DPoint(latitude, longitude)).convert();
  if (!point || !valid(point.getLatitude(), point.getLongitude())) return null;
  return { id: '', name: title, address: address === title ? '' : address,
    latitude: point.getLatitude(), longitude: point.getLongitude(), source: 'system' };
}

export async function searchSystemDestinations(ctx: common.UIAbilityContext, keyword: string): Promise<DestinationSearchResult> {
  const text: string = keyword.trim();
  if (text.length === 0) return empty('请输入地点名称或完整地址');
  let timer: number = -1;
  try {
    if (!geoLocationManager.isGeocoderAvailable()) return empty('此设备的系统地址服务不可用');
    const request: geoLocationManager.GeoCodeRequest = { description: text, locale: 'zh', country: 'CN', maxItems: LOOKUP_LIMIT };
    const timeout = new Promise<geoLocationManager.GeoAddress[]>((_resolve, reject) => {
      timer = setTimeout(() => reject(new Error('lookup timeout')), TIME_LIMIT_MS);
    });
    const places = await Promise.race([geoLocationManager.getAddressesFromLocationName(request), timeout]);
    const candidates: DestinationCandidate[] = [];
    const seen = new Set<string>();
    for (const result of places) {
      const row = matchAddress(ctx, result);
      if (row === null) continue;
      const key = row.name + '|' + row.latitude + '|' + row.longitude;
      if (seen.has(key)) continue;
      seen.add(key);
      candidates.push(row);
      if (candidates.length === LOOKUP_LIMIT) break;
    }
    hilog.info(0x0001, 'DestinationSearch', 'system raw=%{public}d usable=%{public}d', places.length, candidates.length);
    return { candidates: candidates, code: null, usedSystemService: true, message: candidates.length > 0 ?
      '系统地址匹配，请选择目的地' : '系统未匹配到具体地点，可输入城市、街道或门牌号重试' };
  } catch (e) {
    const err = e as BusinessError;
    const code = Number.isFinite(err.code) ? err.code : null;
    hilog.info(0x0001, 'DestinationSearch', 'system error=%{public}d', code ?? -1);
    if (err.message === 'lookup timeout') return empty('系统地址匹配超时，请重试');
    if (code === 3301400) return empty('系统未匹配到具体地点，请输入更完整的地址', code);
    return empty('系统地址服务暂时不可用，请稍后重试', code);
  } finally {
    if (timer !== -1) clearTimeout(timer);
  }
}
