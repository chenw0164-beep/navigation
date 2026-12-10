import { hilog } from '@kit.PerformanceAnalysisKit';
import { geoLocationManager } from '@kit.LocationKit';
import { BusinessError, systemDateTime } from '@kit.BasicServicesKit';

// STARTUP includes suspend/deep-sleep time. Do not fall back to Date.now():
// phase freshness must not survive a wall-clock adjustment or phone sleep.
export function monotonicMs(): number {
  try {
    const value: number = systemDateTime.getUptime(systemDateTime.TimeType.STARTUP, false);
    return Number.isFinite(value) && value >= 0 ? Math.floor(value) : -1;
  } catch (_) {
    return -1;
  }
}

const SPEED_TTL_MS: number = 3000;
const RETRY_MIN_MS: number = 2000;
const RETRY_MAX_MS: number = 30000;
const FIRST_FIX_WINDOW_MS: number = 45000;
const MAX_FIX_WINDOW_MS: number = 120000;
const ACTIVE_ACQUISITION_WINDOW_MS: number = 180000;

export interface CruiseGpsFix {
  latitude: number;
  longitude: number;
  altitude: number;
  accuracy: number;
  speedMps: number;
  direction: number;
  timeStamp: number;
  timeSinceBoot: number;
  observedMs: number;
}

/** The session owns its switch observer; each position subscription has a separate generation. */
export class NativeCruiseLocation {
  private callback: ((tenthsKph: number, observedMs: number) => void) | undefined = undefined;
  private fixCallback: ((fix: CruiseGpsFix) => void) | undefined = undefined;
  private session: number = 0;
  private generation: number = 0;
  private locationListener: ((location: geoLocationManager.Location) => void) | undefined = undefined;
  private errorListener: ((error: geoLocationManager.LocationError) => void) | undefined = undefined;
  private satelliteObserver: ((status: geoLocationManager.SatelliteStatusInfo) => void) | undefined = undefined;
  private satelliteListener: ((summary: string) => void) | undefined = undefined;
  private visibleSatellites: number = -1;
  private usedSatellites: number = -1;
  private lastSkyStatusMs: number = -1;
  private bestVisible: number = 0;
  private bestUsed: number = 0;
  private lastSkyGainMs: number = -1;
  private lastNetworkMs: number = -1;
  private lastNetworkStamp: number = -1;
  private acquiringSinceMs: number = -1;
  private switchListener: ((enabled: boolean) => void) | undefined = undefined;
  private workTimer: number = -1;
  private expiryTimer: number = -1;
  private retryMs: number = RETRY_MIN_MS;
  private fixWindowMs: number = FIRST_FIX_WINDOW_MS;
  private permissionBlocked: boolean = false;
  private sessionStartMs: number = -1;
  private newestGpsMs: number = -1;
  private goodFixes: number = 0;
  private lastFixLogMs: number = -1;
  private receivedPoints: number = 0;
  private satellitePoints: number = 0;
  private lastResult: string = 'no_callback';
  private lastRejectLogMs: number = -1;
  private lastEvent: string = '';

  start(onSpeed: (tenthsKph: number, observedMs: number) => void, onFix?: (fix: CruiseGpsFix) => void): boolean {
    const existing = this.callback !== undefined;
    this.callback = onSpeed;
    this.fixCallback = onFix;
    if (!existing) {
      this.session++;
      this.sessionStartMs = monotonicMs();
      this.newestGpsMs = -1;
      this.goodFixes = 0;
      this.lastFixLogMs = -1;
      this.lastEvent = '';
      this.permissionBlocked = false;
      this.retryMs = RETRY_MIN_MS;
      this.fixWindowMs = FIRST_FIX_WINDOW_MS;
      this.subscribe();
    }
    return this.isTracking();
  }

  /** A foreground visit or an explicit permission grant can retry a previously denied session. */
  refresh(): void {
    if (this.callback === undefined || this.locationListener !== undefined) return;
    this.permissionBlocked = false;
    this.subscribe();
  }

  isTracking(): boolean {
    try {
      return this.locationListener !== undefined && geoLocationManager.isLocationEnabled();
    } catch (_) {
      return false;
    }
  }

  getSatelliteSummary(): string {
    if (this.visibleSatellites < 0) return '等待卫星状态';
    const visible = '可见 ' + this.visibleSatellites + ' 颗';
    return this.usedSatellites >= 0 ? visible + '，参与定位 ' + this.usedSatellites + ' 颗' : visible;
  }

  setSatelliteListener(listener: (summary: string) => void): void {
    this.satelliteListener = listener;
    listener(this.getSatelliteSummary());
  }

  private setSatelliteCounts(visible: number, used: number): void {
    if (visible === this.visibleSatellites && used === this.usedSatellites) return;
    this.visibleSatellites = visible;
    this.usedSatellites = used;
    this.satelliteListener?.(this.getSatelliteSummary());
  }

  private observeSatellites(generation: number): void {
    const observer = (status: geoLocationManager.SatelliteStatusInfo): void => {
      if (generation !== this.generation || !Number.isSafeInteger(status.satellitesNumber) || status.satellitesNumber < 0) return;
      const count = status.satellitesNumber;
      const flags = status.satelliteAdditionalInfo;
      let used = -1;
      if (flags !== undefined && flags.length === count && flags.every((f: number): boolean => Number.isInteger(f) && f >= 0)) {
        const usedFlag = geoLocationManager.SatelliteAdditionalInfo.SATELLITES_ADDITIONAL_INFO_USED_IN_FIX;
        used = flags.filter((f: number): boolean => (f & usedFlag) !== 0).length;
      }
      this.lastSkyStatusMs = monotonicMs();
      if (count > this.bestVisible || used > this.bestUsed) {
        this.bestVisible = Math.max(this.bestVisible, count);
        this.bestUsed = Math.max(this.bestUsed, used);
        this.lastSkyGainMs = this.lastSkyStatusMs;
      }
      this.setSatelliteCounts(count, used);
    };
    try {
      geoLocationManager.on('satelliteStatusChange', observer);
      this.satelliteObserver = observer;
    } catch (_) { /* Position updates remain available on devices without sky status. */ }
  }

  private watchSwitch(): void {
    if (this.switchListener !== undefined) return;
    const session = this.session;
    const listener = (enabled: boolean): void => {
      if (session !== this.session || this.callback === undefined) return;
      try {
        // Ignore queued notifications for a switch position that has already changed again.
        if (enabled !== geoLocationManager.isLocationEnabled()) return;
      } catch (_) { return; }
      if (!enabled) {
        this.waitForSwitch();
      } else if (!this.permissionBlocked && this.locationListener === undefined) {
        this.subscribe();
      }
    };
    try {
      geoLocationManager.on('locationEnabledChange', listener);
      this.switchListener = listener;
    } catch (_) {
      // A timed switch check also covers systems that cannot register this observer.
    }
  }

  private subscribe(): void {
    if (this.callback === undefined || this.permissionBlocked || this.locationListener !== undefined) return;
    this.clearWork();
    this.watchSwitch();
    try {
      if (!geoLocationManager.isLocationEnabled()) {
        this.waitForSwitch();
        return;
      }
      const generation = ++this.generation;
      this.lastFixLogMs = -1;
      this.receivedPoints = 0;
      this.satellitePoints = 0;
      this.lastResult = 'no_callback';
      this.lastRejectLogMs = -1;
      this.acquiringSinceMs = monotonicMs();
      this.lastNetworkMs = this.lastNetworkStamp = -1;
      this.bestVisible = this.bestUsed = 0;
      this.lastSkyGainMs = -1;
      const locationListener = (point: geoLocationManager.Location): void => {
        if (generation === this.generation) this.readSpeed(point);
      };
      const errorListener = (error: geoLocationManager.LocationError): void => {
        if (generation !== this.generation) return;
        if (error === geoLocationManager.LocationError.LOCATING_FAILED_LOCATION_PERMISSION_DENIED ||
          error === geoLocationManager.LocationError.LOCATING_FAILED_BACKGROUND_PERMISSION_DENIED) {
          this.waitForPermission(error);
        } else if (error === geoLocationManager.LocationError.LOCATING_FAILED_LOCATION_SWITCH_OFF) {
          this.waitForSwitch();
        } else if (error === geoLocationManager.LocationError.LOCATING_FAILED_INTERNET_ACCESS_FAILURE) {
          this.logEvent('network_error', error);
        } else {
          this.retry(error);
        }
      };
      const request: geoLocationManager.ContinuousLocationRequest = {
        interval: 1, locationScenario: geoLocationManager.UserActivityScenario.NAVIGATION
      };
      this.locationListener = locationListener;
      geoLocationManager.onLocationChange(request, locationListener);
      if (generation !== this.generation) return;
      // Even without the optional error observer, silence is detected by the fix timer.
      try {
        this.errorListener = errorListener;
        geoLocationManager.on('locationError', errorListener);
      } catch (_) { this.errorListener = undefined; }
      if (generation !== this.generation) return;
      this.observeSatellites(generation);
      this.logEvent('subscribed');
      this.watchForFix();
      if (this.expiryTimer === -1) this.callback?.(-1, monotonicMs());
    } catch (e) {
      const code = (e as BusinessError).code;
      if (code === 201) this.waitForPermission(code);
      else if (code === 3301100) this.waitForSwitch();
      else this.retry(code);
    }
  }

  private readSpeed(point: geoLocationManager.Location): void {
    this.receivedPoints++;
    const now = monotonicMs();
    const observed = Math.floor(point.timeSinceBoot / 1000000);
    const age = now - observed;
    if (this.lastSkyStatusMs >= 0 && now - this.lastSkyStatusMs > FIRST_FIX_WINDOW_MS) this.setSatelliteCounts(-1, -1);
    if (typeof point.sourceType !== 'number' || (point.sourceType !== geoLocationManager.LocationSourceType.GNSS &&
      point.sourceType !== geoLocationManager.LocationSourceType.RTK)) {
      const network = point.sourceType === geoLocationManager.LocationSourceType.NETWORK;
      if (network && point.isFromMock !== true && Number.isSafeInteger(observed) && observed > this.lastNetworkStamp &&
        observed > 0 && age >= 0 && age < FIRST_FIX_WINDOW_MS) {
        this.lastNetworkStamp = observed;
        this.lastNetworkMs = observed;
      }
      this.rejectPoint(network ? 'network' : 'non_satellite', now);
      return;
    }
    this.satellitePoints++;
    if (!Number.isSafeInteger(observed) || observed <= 0 || now < 0) { this.rejectPoint('invalid_clock', now); return; }
    if (age < 0) { this.rejectPoint('future', now); return; }
    if (age >= SPEED_TTL_MS) { this.rejectPoint('too_old', now); return; }
    if (observed < this.sessionStartMs) { this.rejectPoint('before_session', now); return; }
    if (observed <= this.newestGpsMs) { this.rejectPoint('duplicate_or_older', now); return; }
    const accuracy = point.speedAccuracy;
    if (point.isFromMock === true) { this.rejectPoint('mock', now); return; }
    if (!Number.isFinite(point.speed) || point.speed < 0 || point.speed > 200 / 3.6) {
      this.rejectPoint('speed', now); return;
    }
    if (!Number.isFinite(point.accuracy) || point.accuracy < 0 || point.accuracy > 50) {
      this.rejectPoint('position_accuracy', now); return;
    }
    if (accuracy !== undefined && (!Number.isFinite(accuracy) || accuracy < 0 || accuracy > 3)) {
      this.rejectPoint('speed_accuracy', now); return;
    }
    this.lastResult = 'accepted';
    this.newestGpsMs = observed;
    this.acquiringSinceMs = now;
    this.retryMs = RETRY_MIN_MS;
    this.fixWindowMs = FIRST_FIX_WINDOW_MS;
    this.watchForFix();
    if (this.expiryTimer !== -1) clearTimeout(this.expiryTimer);
    const generation = this.generation;
    const expiry: number = setTimeout(() => {
      if (generation !== this.generation || this.expiryTimer !== expiry) return;
      this.expiryTimer = -1;
      this.callback?.(-1, monotonicMs());
    }, SPEED_TTL_MS - age);
    this.expiryTimer = expiry;
    this.goodFixes++;
    if (this.lastFixLogMs < 0 || now - this.lastFixLogMs >= 10000) {
      this.lastFixLogMs = now;
      hilog.info(0x0001, 'CruiseGps', 'event=fix count=%{public}d age_ms=%{public}d', this.goodFixes, age);
    }
    if (this.fixCallback !== undefined && Number.isFinite(point.latitude) && Number.isFinite(point.longitude) &&
      Math.abs(point.latitude) <= 90 && Math.abs(point.longitude) <= 180 &&
      (point.latitude !== 0 || point.longitude !== 0)) {
      this.fixCallback({
        latitude: point.latitude,
        longitude: point.longitude,
        altitude: Number.isFinite(point.altitude) ? point.altitude : 0,
        accuracy: point.accuracy,
        speedMps: point.speed,
        direction: Number.isFinite(point.direction) && point.direction >= 0 && point.direction <= 360 ?
          point.direction : -1,
        timeStamp: Number.isFinite(point.timeStamp) && point.timeStamp > 0 ? point.timeStamp : Date.now(),
        timeSinceBoot: Number.isFinite(point.timeSinceBoot) ? point.timeSinceBoot : 0,
        observedMs: observed
      });
    }
    this.callback?.(Math.round(point.speed * 36), observed);
  }

  private rejectPoint(reason: string, now: number): void {
    this.lastResult = reason;
    if (this.expiryTimer !== -1 || (this.lastRejectLogMs >= 0 && now - this.lastRejectLogMs < 10000)) return;
    this.lastRejectLogMs = Math.max(0, now);
    this.logPointCounts('rejected');
  }

  private logPointCounts(event: string): void {
    hilog.info(0x0001, 'CruiseGps', 'event=%{public}s received=%{public}d satellite=%{public}d last_result=%{public}s',
      event, this.receivedPoints, this.satellitePoints, this.lastResult);
  }

  private watchForFix(): void {
    this.schedule(this.fixWindowMs, () => this.checkForFix());
  }

  private checkForFix(): void {
    const now = monotonicMs();
    const recentNetwork = this.lastNetworkMs >= 0 && now >= this.lastNetworkMs && now - this.lastNetworkMs < FIRST_FIX_WINDOW_MS;
    const recentSky = this.lastSkyStatusMs >= 0 && now >= this.lastSkyStatusMs && now - this.lastSkyStatusMs < FIRST_FIX_WINDOW_MS;
    if (!recentSky) this.setSatelliteCounts(-1, -1);
    const remaining = ACTIVE_ACQUISITION_WINDOW_MS - (now - this.acquiringSinceMs);
    // NAVIGATION supplies network points while acquiring satellites. Allow one continuous
    // three-minute acquisition; real increases in visible/used satellites can finish beyond
    // that window, while unchanged counts or identical network replays cannot extend it.
    const gainingSky = recentSky && this.visibleSatellites > 0 && this.lastSkyGainMs >= 0 &&
      now - this.lastSkyGainMs < FIRST_FIX_WINDOW_MS;
    if (gainingSky || (remaining > 0 && now >= this.acquiringSinceMs && (recentNetwork || (recentSky && this.visibleSatellites > 0)))) {
      this.logPointCounts('acquiring');
      hilog.info(0x0001, 'CruiseGps', 'event=sky visible=%{public}d used=%{public}d', this.visibleSatellites, this.usedSatellites);
      this.schedule(remaining > 0 ? Math.min(FIRST_FIX_WINDOW_MS, remaining) : FIRST_FIX_WINDOW_MS,
        () => this.checkForFix());
      return;
    }
    this.logPointCounts('watchdog');
    this.fixWindowMs = Math.min(MAX_FIX_WINDOW_MS, this.fixWindowMs * 2);
    this.retry(0);
  }

  private retry(reason: number): void {
    this.detachLocation();
    const delay = this.retryMs;
    this.retryMs = Math.min(RETRY_MAX_MS, delay * 2);
    this.logEvent('retry', reason, delay);
    this.schedule(delay, () => this.subscribe());
    this.callback?.(-1, monotonicMs());
  }

  private waitForSwitch(): void {
    this.detachLocation();
    this.logEvent('switch_off');
    if (!this.permissionBlocked) this.schedule(RETRY_MAX_MS, () => this.subscribe());
    this.callback?.(-1, monotonicMs());
  }

  private waitForPermission(reason: number): void {
    this.detachLocation();
    this.permissionBlocked = true;
    this.logEvent('permission', reason);
    this.callback?.(-1, monotonicMs());
  }

  private logEvent(event: string, reason: number = 0, delay: number = 0): void {
    if (event === this.lastEvent && event !== 'retry') return;
    this.lastEvent = event;
    hilog.info(0x0001, 'CruiseGps', 'event=%{public}s reason=%{public}d wait_ms=%{public}d',
      event, Number.isFinite(reason) ? reason : -1, delay);
  }

  private schedule(delay: number, action: () => void): void {
    this.clearWork();
    const session = this.session;
    const timer: number = setTimeout(() => {
      if (this.session !== session || this.workTimer !== timer) return;
      this.workTimer = -1;
      action();
    }, delay);
    this.workTimer = timer;
  }

  private clearWork(): void {
    if (this.workTimer !== -1) clearTimeout(this.workTimer);
    this.workTimer = -1;
  }

  private detachLocation(): void {
    this.generation++;
    this.clearWork();
    if (this.expiryTimer !== -1) clearTimeout(this.expiryTimer);
    this.expiryTimer = -1;
    const locationListener = this.locationListener;
    const errorListener = this.errorListener;
    const satelliteObserver = this.satelliteObserver;
    this.locationListener = undefined;
    this.errorListener = undefined;
    this.satelliteObserver = undefined;
    this.lastSkyStatusMs = -1;
    this.setSatelliteCounts(-1, -1);
    if (locationListener !== undefined) {
      try { geoLocationManager.offLocationChange(locationListener); } catch (_) { }
    }
    if (errorListener !== undefined) {
      try { geoLocationManager.off('locationError', errorListener); } catch (_) { }
    }
    if (satelliteObserver !== undefined) {
      try { geoLocationManager.off('satelliteStatusChange', satelliteObserver); } catch (_) { }
    }
  }

  stop(): void {
    this.session++;
    this.detachLocation();
    const switchListener = this.switchListener;
    this.switchListener = undefined;
    if (switchListener !== undefined) {
      try { geoLocationManager.off('locationEnabledChange', switchListener); } catch (_) { }
    }
    const notify = this.callback;
    this.callback = undefined;
    this.fixCallback = undefined;
    if (notify !== undefined) notify(-1, monotonicMs());
  }
}
