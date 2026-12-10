import { common } from '@kit.AbilityKit';
import { BusinessError } from '@kit.BasicServicesKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import ArrayList from '@ohos.util.ArrayList';
import { AMapPrivacyAgreeStatus, AMapPrivacyInfoStatus, AMapPrivacyShowStatus } from '@amap/amap_lbs_common';
import { AMapException, Inputtips, InputtipsListener, InputtipsQuery, LatLonPoint, OnPoiSearchListener, PoiItem, PoiQuery, PoiResult, PoiSearch, ServiceSettings, Tip } from '@amap/amap_lbs_search';
import { searchSystemDestinations } from './SystemDestinationSearch';

export interface DestinationCandidate {
  id: string;
  name: string;
  address: string;
  latitude: number | null;
  longitude: number | null;
  source?: string;
}

export interface DestinationSearchResult {
  candidates: DestinationCandidate[];
  message: string;
  code: number | null;
  usedSystemService?: boolean;
}

const MAX_CANDIDATES: number = 8;
const SEARCH_TIMEOUT_MS: number = 12000;
const SUGGEST_TIMEOUT_MS: number = 3500;
const TIP_FILL_TIMEOUT_MS: number = 900;
let suggestionGeneration: number = 0;

/** Called as part of the app's agreed AMap SDK initialization. */
export function initializeDestinationSearch(ctx: common.UIAbilityContext, key: string): void {
  ServiceSettings.updatePrivacyShow(AMapPrivacyShowStatus.DidShow, AMapPrivacyInfoStatus.DidContain, ctx);
  ServiceSettings.updatePrivacyAgree(AMapPrivacyAgreeStatus.DidAgree, ctx);
  ServiceSettings.getInstance().setApiKey(key);
}

function searchFailure(code: number | null, message: string): DestinationSearchResult {
  return { candidates: [], code: code, message: code === null ? message : message + '（' + code + '）' };
}

function sdkFailure(code: number | null): DestinationSearchResult {
  if (code === AMapException.CODE_AMAP_INVALID_USER_KEY || code === AMapException.CODE_AMAP_USERKEY_PLAT_NOMATCH ||
    code === AMapException.CODE_AMAP_INVALID_USER_SCODE || code === AMapException.CODE_AMAP_USER_KEY_RECYCLED ||
    code === AMapException.CODE_AMAP_INSUFFICIENT_PRIVILEGES) {
    return searchFailure(code, '高德搜索鉴权失败，请检查本应用的鸿蒙 Key 和服务授权');
  }
  if (code === AMapException.CODE_AMAP_CLIENT_SOCKET_TIMEOUT_EXCEPTION) {
    return searchFailure(code, '高德搜索超时，请重试');
  }
  if (code === AMapException.CODE_AMAP_CLIENT_NETWORK_EXCEPTION || code === AMapException.CODE_AMAP_CLIENT_UNKNOWHOST_EXCEPTION) {
    return searchFailure(code, '无法连接高德搜索服务，请检查网络');
  }
  return searchFailure(code, '高德搜索失败，请重试');
}

function addCandidate(rows: DestinationCandidate[], seen: Set<string>, rawId: string | null | undefined,
  rawName: string | null | undefined, address: string, point: LatLonPoint | undefined): void {
  const id: string = (rawId ?? '').trim();
  const name: string = (rawName ?? '').trim();
  const lat: number = point?.getLatitude() ?? Number.NaN;
  const lon: number = point?.getLongitude() ?? Number.NaN;
  const hasPoint: boolean = Number.isFinite(lat) && Math.abs(lat) <= 90 &&
    Number.isFinite(lon) && Math.abs(lon) <= 180 && (lat !== 0 || lon !== 0);
  if (name.length === 0 || (!hasPoint && id.length === 0)) {
    return;
  }
  const key: string = id.length > 0 ? 'id:' + id : 'point:' + lat + ',' + lon + ',' + name;
  if (!seen.has(key)) {
    seen.add(key);
    rows.push({ id: id, name: name, address: address, latitude: hasPoint ? lat : null, longitude: hasPoint ? lon : null });
  }
}

function destinations(pois: ArrayList<PoiItem>): DestinationCandidate[] {
  const rows: DestinationCandidate[] = [];
  const seen = new Set<string>();
  for (let i = 0; i < pois.length && rows.length < MAX_CANDIDATES; i++) {
    const poi: PoiItem = pois[i];
    const district = (poi.getAdName() ?? '').trim();
    const city = (poi.getCityName() ?? '').trim();
    const area = city && district && city !== district ? city + district : city || district;
    const street = (poi.getSnippet() ?? '').trim();
    const address: string = area && street && !street.startsWith(area) ? area + ' ' + street :
      street || area || (poi.getProvinceName() ?? '').trim();
    addCandidate(rows, seen, poi.getPoiId(), poi.getTitle(), address, poi.getLatLonPoint());
  }
  return rows;
}

function tipDestinations(tips: ArrayList<Tip>): DestinationCandidate[] {
  const rows: DestinationCandidate[] = [];
  const seen = new Set<string>();
  for (let i = 0; i < tips.length && rows.length < MAX_CANDIDATES; i++) {
    const tip: Tip = tips[i];
    const district = (tip.getDistrict() ?? '').trim();
    const street = (tip.getAddress() ?? '').trim();
    const address = district.length > 0 && street.length > 0 && !street.startsWith(district) ? district + ' ' + street : street || district;
    addCandidate(rows, seen, tip.getPoiID(), tip.getName(), address, tip.getPoint());
  }
  return rows;
}

function stats(stage: string, code: number, raw: number, usable: number): void {
  hilog.info(0x0001, 'DestSearch', 'stage=%{public}s code=%{public}d raw=%{public}d usable=%{public}d',
    stage, code, raw, usable);
}

function appendUniqueMatches(matches: DestinationCandidate[], additions: DestinationCandidate[]): void {
  for (const row of additions) {
    if (matches.length >= MAX_CANDIDATES) return;
    const duplicate = matches.some((other: DestinationCandidate): boolean =>
      (row.id.length > 0 && row.id === other.id) || (row.latitude !== null && row.longitude !== null &&
        row.name === other.name && row.latitude === other.latitude && row.longitude === other.longitude));
    if (!duplicate) matches.push(row);
  }
}

/** As-you-type suggestions keep the provider's input-tip ranking, including one-character queries. */
export function suggestDestinations(ctx: common.UIAbilityContext, keyword: string, city: string = ''): Promise<DestinationSearchResult> {
  return findDestinations(ctx, keyword, city, ++suggestionGeneration);
}

export function searchDestinations(ctx: common.UIAbilityContext, keyword: string, city: string = ''): Promise<DestinationSearchResult> {
  return findDestinations(ctx, keyword, city, 0);
}

function findDestinations(ctx: common.UIAbilityContext, keyword: string, city: string, generation: number): Promise<DestinationSearchResult> {
  const text: string = keyword.trim();
  const cityPreference: string = city.trim();
  const suggesting = generation !== 0;
  if (text.length === 0) {
    return Promise.resolve(searchFailure(null, '请输入目的地名称'));
  }
  return new Promise<DestinationSearchResult>((resolve) => {
    let settled = false;
    let stage: string = suggesting ? 'tips' : 'poi';
    const matches: DestinationCandidate[] = [];
    let timeout: number = -1;
    let fillTimeout: number = -1;
    const tipResult = (): DestinationSearchResult => {
      return { candidates: matches, code: AMapException.CODE_AMAP_SUCCESS,
        message: matches.length > 0 ? '请选择目的地' : '没有找到可导航的地点' };
    };
    const finish = (result?: DestinationSearchResult): void => {
      if (!settled) {
        settled = true;
        clearTimeout(timeout);
        if (fillTimeout !== -1) clearTimeout(fillTimeout);
        resolve(result === undefined || (suggesting && generation !== suggestionGeneration) ?
          searchFailure(null, '搜索词已更新') : result);
      }
    };
    const accepts = (expectedStage: string): boolean => {
      if (settled || stage !== expectedStage) return false;
      if (suggesting && generation !== suggestionGeneration) {
        finish();
        return false;
      }
      return true;
    };
    timeout = setTimeout(() => {
      stats(stage + '_timeout', -1, 0, 0);
      finish(matches.length > 0 ? tipResult() : searchFailure(null, '高德搜索超时，请重试'));
    }, suggesting ? SUGGEST_TIMEOUT_MS : SEARCH_TIMEOUT_MS);
    const failedRequest = (err: Error): void => {
      const numberCode: number = err instanceof AMapException ? err.getErrorCode() : (err as BusinessError).code;
      finish(matches.length > 0 ? tipResult() : sdkFailure(Number.isFinite(numberCode) ? numberCode : null));
    };
    const requestSystemAddress = (): void => {
      stage = 'system';
      // The system geocoder owns a separate bounded timeout.
      clearTimeout(timeout);
      const namedCity: boolean = cityPreference.length > 0 && !/^\d+$/.test(cityPreference);
      const address: string = namedCity && !text.includes(cityPreference) ? cityPreference + ' ' + text : text;
      searchSystemDestinations(ctx, address).then(finish).catch(() => {
        finish(searchFailure(null, '系统地址查询失败，请换一个详细地址重试'));
      });
    };
    const requestTips = (city: string): void => {
      const tipsListener: InputtipsListener = {
        onGetInputtips: (tips: ArrayList<Tip>, code: number): void => {
          if (!accepts('tips')) {
            return;
          }
          if (code !== AMapException.CODE_AMAP_SUCCESS) {
            stats('tips', code, 0, 0);
            finish(sdkFailure(code));
            return;
          }
          try {
            const rows: DestinationCandidate[] = tips ? tipDestinations(tips) : [];
            stats('tips', code, tips?.length ?? 0, rows.length);
            if (suggesting) {
              appendUniqueMatches(matches, rows);
              if (matches.length === MAX_CANDIDATES) {
                finish(tipResult());
                return;
              }
              stage = 'poi';
              if (matches.length > 0) {
                fillTimeout = setTimeout(() => finish(tipResult()), TIP_FILL_TIMEOUT_MS);
              }
              requestPois();
            } else if (rows.length > 0) {
              finish({ candidates: rows, code: code, message: '请选择目的地' });
            } else {
              requestSystemAddress();
            }
          } catch (_) {
            finish(searchFailure(null, '高德返回的地点提示无法读取，请重试'));
          }
        }
      };
      try {
        const query = new InputtipsQuery(text, city);
        query.setCityLimit(false);
        new Inputtips(ctx, tipsListener, query).requestInputtipsAsyn();
      } catch (err) {
        failedRequest(err as Error);
      }
    };
    const listener: OnPoiSearchListener = {
      onPoiSearched: (page: PoiResult | undefined, code: number): void => {
        if (!accepts('poi')) {
          return;
        }
        if (code !== AMapException.CODE_AMAP_SUCCESS) {
          stats('poi', code, 0, 0);
          finish(matches.length > 0 ? tipResult() : sdkFailure(code));
          return;
        }
        try {
          const pois = page?.getPois();
          const rows: DestinationCandidate[] = pois === undefined ? [] : destinations(pois);
          stats('poi', code, pois?.length ?? 0, rows.length);
          if (suggesting) {
            appendUniqueMatches(matches, rows);
            finish(tipResult());
            return;
          }
          if (rows.length > 0) {
            finish({ candidates: rows, code: code, message: '请选择目的地' });
            return;
          }
          const cities = page?.getSearchSuggestionCitys();
          const suggestedCity: string = cities !== undefined && cities.length === 1 ? (cities[0].getCityCode() ?? '') : '';
          stage = 'tips';
          requestTips(cityPreference || suggestedCity);
        } catch (_) {
          finish(matches.length > 0 ? tipResult() : searchFailure(null, '高德返回的地点数据无法读取，请重试'));
        }
      },
      onPoiItemSearched: (_poi: PoiItem | undefined, _code: number): void => {}
    };
    const requestPois = (): void => {
      try {
        const query = new PoiQuery(text, '', cityPreference);
        query.setPageNum(1);
        query.setPageSize(MAX_CANDIDATES);
        const search = new PoiSearch(ctx, query);
        search.setOnPoiSearchListener(listener);
        search.searchPOIAsyn();
      } catch (err) {
        failedRequest(err as Error);
      }
    };
    if (suggesting) requestTips(cityPreference);
    else requestPois();
  });
}
