import { BleClient, BleDeviceItem } from '../ble/BleClient';
import { TextAreaSync, TITLE_AREA_SPEC } from '../ble/NaviTextRenderer';
import { NaviModel, etaFrom, buildSnapshot, CruiseTelemetry, monotonicMs,
  isHighSpeedRoad, isRampOrExitRoadType, shouldApplySmallRoadDefaultLimit } from '../model/NaviState';
import { common, abilityAccessCtrl, Permissions } from '@kit.AbilityKit';
import { preferences } from '@kit.ArkData';
import { KeyboardAvoidMode } from '@ohos.arkui.UIContext';
import { BusinessError, pasteboard } from '@kit.BasicServicesKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { clearUserAmapKey, isValidAmapKey, loadEffectiveAmapKey, loadSavedAmapKey, maskAmapKey,
  normalizeAmapKey, saveUserAmapKey } from '../navi/AmapKeyConfig';
import { RoadLimitContext, RouteCandidateInfo, RoutePreviewState, RouteProfile, RouteTrafficSegment, RouteTrafficSlice,
  SdkRelay, formatBriefDistance, haversineMeters, trafficStatusColorHex } from '../navi/SdkRelay';
import { NavigationRoadMap, RoadMapViewport } from '../navi/NavigationRoadMap';
import { NaviLatLng } from '@amap/amap_lbs_navi';
import { geoLocationManager } from '@kit.LocationKit';
import { CoordinateConverter, CoordType, DPoint } from '@amap/amap_lbs_location';
import { DestinationCandidate, searchDestinations, suggestDestinations } from '../navi/DestinationSearch';
import { loadRecentDestinations, rememberRecentDestination } from '../navi/RecentDestinations';
import { searchSystemDestinations } from '../navi/SystemDestinationSearch';
import { CruiseGpsFix, NativeCruiseLocation } from '../navi/NativeCruiseLocation';
import { PilotDirectionHint, PilotRouteSyncAck, TrafficPilotLocalClient } from '../navi/TrafficPilotLocalClient';
import { TrafficPilotSharedFile } from '../navi/TrafficPilotSharedFile';
import { RouteSyncCoord, TrafficPilotRouteSync } from '../navi/TrafficPilotRouteSync';
import { picker } from '@kit.CoreFileKit';
import { isLocalPilotDocument, PilotFileAccess, reactivatePilotFile, rememberPilotFile, releasePilotFile,
  resumePilotFile, SavedPilotFile } from '../navi/PilotFileBinding';
import { reactivatePilotRouteFile, rememberPilotRouteFile, releasePilotRouteFile,
  resumePilotRouteFile } from '../navi/PilotRouteBinding';
import { backgroundTaskManager } from '@kit.BackgroundTasksKit';
import { wantAgent, WantAgent, bundleManager } from '@kit.AbilityKit';

interface MenuItem {
  title: string;
  symbol: Resource;
}

const MENUS: MenuItem[] = [
  { title: '导航', symbol: $r('sys.symbol.location_north_up_right') },
  { title: '红绿灯', symbol: $r('sys.symbol.trafficlight') },
  { title: '设备', symbol: $r('sys.symbol.nearby_devices') },
  { title: '状态', symbol: $r('sys.symbol.waveform_path_ecg_square') },
  { title: '测试', symbol: $r('sys.symbol.wrench_and_screwdriver') }
];

const PILOT_DIRECTIONS: string[] = ['自动匹配', '左转', '直行', '右转', '掉头'];
const PILOT_DIRECTION_OPTIONS: SelectOption[] = PILOT_DIRECTIONS.map((value: string): SelectOption => ({ value: value }));
const ROUTE_PROFILE_STORE: string = 'navigation_route_profile';
const ROUTE_PROFILE_KEY: string = 'route_profile_v1';
const STANDBY_TITLE_TEXT: string = 'Navigation';

interface RouteProfileOption {
  value: RouteProfile;
  label: string;
}

const ROUTE_PROFILE_OPTIONS: RouteProfileOption[] = [
  { value: 'drive', label: '驾车' },
  { value: 'motor', label: '摩托车' },
  { value: 'motor_avoid_highway', label: '摩托避高速' }
];

@Entry
@Component
struct Index {
  @State bleText: string = '未连接';
  @State connected: boolean = false;
  @State bleActive: boolean = false;
  @State scanning: boolean = false;
  @State devices: Array<BleDeviceItem> = [];
  @State navActive: boolean = false;
  @State relaying: boolean = false;
  @State lastJson: string = '';
  @State frameCount: number = 0;
  @State appIdText: string = '';
  @State amapKeyInput: string = '';
  @State amapKeyActive: string = '';
  @State amapKeyFromUser: boolean = false;
  @State amapKeyVersion: number = 0;
  @State amapKeyFeedback: string = '';
  @State activeMenu: number = 0;
  @State destinationPickerOpen: boolean = false;
  @State navigationWide: boolean = false;
  @State navigationHeight: number = 560;
  @State mapSpeedLimit: number = -1;
  @State routeMode: string = 'idle';
  @State routeProfile: RouteProfile = 'drive';
  @State mapRoute: NaviLatLng[] = [];
  @State mapRouteSegments: RouteTrafficSegment[] = [];
  @State mapPosition: NaviLatLng | null = null;
  @State mapBearing: number = 0;
  @State mapGuidance: string = '';
  @State routePreviewStatus: string = 'idle';
  @State routePreviewCandidates: RouteCandidateInfo[] = [];
  @State routePreviewSelected: number = 0;
  @State routePreviewMessage: string = '';
  @State searchOrigin: NaviLatLng | null = null;
  private searchOriginRequest: number = 0;
  private previewRequestId: number = 0;
  private routePreviewTrigger: ((place: DestinationCandidate | null) => void) | null = null;
  private searchOriginTrigger: (() => void) | null = null;
  private roadMapViewport: RoadMapViewport = new RoadMapViewport();
  @State destText: string = '';
  @State searchCity: string = '';
  @State searchResults: DestinationCandidate[] = [];
  @State recentDestinations: DestinationCandidate[] = [];
  @State selectedPlace: DestinationCandidate | null = null;
  @State searchMessage: string = '';
  @State offerSystemSearch: boolean = false;
  @State searching: boolean = false;
  private searchRevision: number = 0;
  private suggestionTimer: number = -1;
  private previousKeyboardMode: KeyboardAvoidMode | undefined = undefined;
  @State sdkStatus: string = '未启动';
  @State pilotPairCode: string = '';
  @State pilotEnabled: boolean = false;
  @State pilotState: string = '未连接';
  @State pilotDirection: number = 0;
  @State pilotFileEnabled: boolean = false;
  @State pilotFilePicking: boolean = false;
  @State pilotFileState: string = '未选择共享文件';
  @State pilotFileSaved: boolean = false;
  @State pilotFileMemory: string = '';
  @State pilotRouteBound: boolean = false;
  @State pilotRouteSaved: boolean = false;
  @State pilotRoutePicking: boolean = false;
  @State pilotRouteState: string = '未绑定路线同步文件（选填：绑定后向红绿灯领航喂入高德路线）';
  @State pilotRouteAck: string = '';
  @State navigationLightText: string = '设置桥接';
  @State navigationLightSeconds: number = -1;
  @State navigationLightColor: string = '#9AAAC2';
  @State navigationLightDir: number = 0;
  private lightDisplayTimer: number = -1;
  @State pageVisible: boolean = false;

  private ble: BleClient = BleClient.getInstance();
  private sdk: SdkRelay | null = null;
  @State simTimer: number = -1;
  private liveTimer: number = -1;
  private location: NativeCruiseLocation = new NativeCruiseLocation();
  private trafficPilot: TrafficPilotLocalClient = new TrafficPilotLocalClient();
  @State private gpsSubscribed: boolean = false;
  @State private gpsSatelliteSummary: string = '等待卫星状态';
  private lastCruisePublishMs: number = -1;
  private gpsTenths: number = -1;
  private gpsObservedMs: number = 0;
  private lastRealLimitKph: number = -1;
  private lastRealLimitRoad: string = '';
  private lastRealLimitMs: number = -1;
  private pageActive: boolean = false;
  private pilotFile: TrafficPilotSharedFile = new TrafficPilotSharedFile();
  private pilotRouteSync: TrafficPilotRouteSync = new TrafficPilotRouteSync();
  private routePickerSession: number = 0;
  private filePumpTimer: number = -1;
  private pilotHttpPumpTimer: number = -1;
  private filePickerSession: number = 0;
  private textAreas: TextAreaSync = new TextAreaSync();
  private titleRetryTimer: number = -1;
  private backgroundMode: number = 0; // 1 Bluetooth, 2 location, 3 both.
  private backgroundTaskId: number = -1;
  private backgroundRevision: number = 0;
  private backgroundSuspended: boolean = false;
  private suspendReason: number = -1;
  private cancelledByUser: boolean = false;
  private backgroundRejectedMode: number = -1;
  private backgroundWork: Promise<void> | null = null;
  private backgroundDirty: boolean = false;
  private preparingSimulation: boolean = false;
  private routeHealthTimer: number = -1;
  private endNoticeTimer: number = -1;
  private endNoticeUntilMs: number = 0;
  @State backgroundCancelled: boolean = false;
  @State cruiseActive: boolean = false;
  @State changingMode: boolean = false;
  @State cruiseSpeed: string = '--';
  @State cruiseSpeedSource: string = '';
  @State cruiseLimit: string = '--';
  @State cruiseLimitDefault: boolean = false;
  @State cruiseAlert: string = '';
  @State cruiseCongestion: string = '';
  @State backgroundStatus: string = '未启动';
  @State backgroundPermissionStatus: string = '';
  @StorageProp('appInBackground') appInBackground: boolean = false;
  @StorageProp('appLifecycleTick') @Watch('onAppLifecycleChange') appLifecycleTick: number = 0;


  aboutToAppear(): void {
    this.pageActive = true;
    this.pageVisible = true;
    this.observeBackgroundTask();
    this.location.setSatelliteListener((summary: string) => { this.gpsSatelliteSummary = summary; });
    try {
      const flag: number = bundleManager.BundleFlag.GET_BUNDLE_INFO_WITH_SIGNATURE_INFO;
      const info = bundleManager.getBundleInfoForSelfSync(flag);
      this.appIdText = info.signatureInfo.appId;
      console.info('[APPID] ' + this.appIdText);
      console.info('[SHA256] ' + info.signatureInfo.fingerprint);
    } catch (e) {
      console.error('[APPID] 读取失败');
    }
    const ctx = getContext(this) as common.UIAbilityContext;
    this.refreshAmapKeyState(ctx);
    this.recentDestinations = loadRecentDestinations(ctx);
    this.routeProfile = this.loadRouteProfile(ctx);
    this.sdk = new SdkRelay(ctx, this.ble);
    this.sdk.setRouteProfile(this.routeProfile);
    this.searchOriginTrigger = (): void => {
      this.refreshSearchOrigin();
    };
    this.routePreviewTrigger = (place: DestinationCandidate | null): void => {
      if (place === null) {
        this.previewRequestId++;
        this.sdk?.clearRoutePreview(true);
      } else {
        this.triggerDestinationPreview(place);
      }
    };
    this.sdk.setNavTextListener((road: string, nextRoad: string, active: boolean) => {
      this.syncNavTextBitmaps(road, nextRoad, active);
    });
    this.sdk.setDestinationStartedListener((place: DestinationCandidate) => {
      this.recentDestinations = rememberRecentDestination(ctx, place);
    });
    this.sdk.setRouteMapListener((route: NaviLatLng[]) => { this.mapRoute = route; });
    this.sdk.setRouteSegmentsListener((segments: RouteTrafficSegment[]) => { this.mapRouteSegments = segments; });
    this.sdk.setRoutePreviewListener((state: RoutePreviewState) => {
      this.routePreviewStatus = state.status;
      this.routePreviewCandidates = state.candidates;
      this.routePreviewSelected = state.selectedIndex;
      this.routePreviewMessage = state.message;
      const origin: NaviLatLng | null = this.sdk?.getLastKnownOrigin() ?? null;
      if (origin !== null) {
        this.searchOrigin = origin;
      }
    });
    this.sdk.setMapPositionListener((point: NaviLatLng | null, bearing: number) => {
      this.mapPosition = point;
      this.mapBearing = bearing;
      if (point !== null) {
        this.searchOrigin = point;
      }
    });
    this.sdk.setMapSpeedLimitListener((limit: number) => { this.mapSpeedLimit = limit; });
    this.sdk.setMapGuidanceListener((summary: string) => { this.mapGuidance = summary; });
    this.sdk.setCruiseUpdateListener(() => {
      if (this.pageActive && this.cruiseActive) {
        this.publishLiveCruise();
      }
    });
    this.sdk.setCruiseAlertListener((alert: string, congestion: string) => {
      this.cruiseAlert = alert;
      this.cruiseCongestion = congestion;
    });
    this.sdk.setPilotDirectionHintListener(() => {
      if (!this.pageActive || this.pilotDirection !== 0) return;
      this.refreshNavigationLight();
      if (this.canRelayPilotFile() || this.canRelayPilotHttp()) {
        this.publishLiveCruise();
      }
    });
    this.sdk.setRouteSyncListener((points: RouteSyncCoord[], active: boolean, reason: string) => {
      if (!this.pageActive) return;
      this.pilotRouteSync.syncRoute(points, active, reason);
    });
    this.sdk.setStateListener((text: string) => {
      this.sdkStatus = text;
      this.updateNavigationEndNotice(text);
      const wasNavigating = this.routeMode === 'navigation';
      this.routeMode = this.sdk?.getMode() ?? 'idle';
      if (wasNavigating && this.routeMode === 'idle' && !this.changingMode) {
        this.endLiveTracking();
      }
      this.refreshNavigationLight();
      this.navActive = this.sdk?.isRunning() === true &&
        (this.routeMode === 'navigation' || this.routeMode === 'simulation');
      this.syncRouteHealthTimer();
      this.relaying = this.connected && (this.navActive || this.cruiseActive || this.canRelayPilotFile() || this.canRelayPilotHttp());
      this.syncBackgroundTask();
    });
    this.sdk.setNavigationFailureListener(() => {
      if (this.pageActive && !this.cruiseActive) {
        this.endLiveTracking();
        this.navActive = false;
        this.relaying = this.canRelayPilotFile() || this.canRelayPilotHttp();
        this.syncBackgroundTask();
      }
    });
    this.ble.setListener((connected: boolean, text: string) => {
      this.connected = connected;
      this.bleActive = this.ble.isActive();
      this.bleText = text;
      if (connected) {
        this.scanning = false;
        this.devices = [];
        this.textAreas.reset();
        this.sendStandbyTitleBitmap();
        this.relaying = this.navActive || this.cruiseActive || this.canRelayPilotFile() || this.canRelayPilotHttp();
        if (this.canRelayPilotFile()) this.pilotFile.nudge();
        if (this.canRelayPilotHttp()) this.trafficPilot.nudge();
        if (this.liveTimer !== -1 || this.canRelayPilotFile() || this.canRelayPilotHttp()) {
          this.publishLiveCruise();
        }
      } else {
        this.cancelTitleRetry();
        this.textAreas.reset();
        this.relaying = false;
      }
      this.syncBackgroundTask();
    });
    this.ble.setDeviceListener((list: Array<BleDeviceItem>) => {
      this.devices = list;
    });
    this.restorePilotFile(false);
    this.restorePilotRouteFile(false);
    this.refreshSearchOrigin();
  }

  aboutToDisappear(): void {
    this.pageActive = false;
    this.searchOriginRequest++;
    this.previewRequestId++;
    this.clearNavigationEndNotice();
    this.syncRouteHealthTimer();
    this.pageVisible = false;
    this.refreshNavigationLight();
    this.cancelSearchWork();
    this.filePickerSession++;
    this.routePickerSession++;
    this.pilotFilePicking = false;
    this.pilotRoutePicking = false;
    this.stopPilotFile(false);
    this.releasePilotAccess(false);
    this.pilotRouteSync.unbind();
    releasePilotRouteFile(getContext(this) as common.UIAbilityContext, false).catch(() => {});
    this.cancelPilotHttpPump();
    this.cancelTitleRetry();
    this.trafficPilot.stop();
    this.pilotEnabled = false;
    this.pilotState = '未连接';
    this.pilotPairCode = '';
    this.stopSimLoop();
    this.endLiveTracking();
    this.sdk?.dispose();
    this.syncBackgroundTask();
    this.stopObservingBackgroundTask();
    this.ble.stop();
  }

  private onAppLifecycleChange(): void {
    if (!this.pageActive) {
      return;
    }
    if (this.appInBackground) {
      // Entering lockscreen/background: flush a fresh traffic-light frame immediately so the
      // receiver starts the transition with a full lease and confirm the continuous task is active.
      if (this.canRelayPilotFile()) this.pilotFile.nudge();
      if (this.canRelayPilotHttp()) this.trafficPilot.nudge();
      if (this.connected && (this.liveTimer !== -1 || this.canRelayPilotFile() || this.canRelayPilotHttp())) {
        this.publishLiveCruise();
      }
      if (this.desiredBackgroundMode() > 0) {
        this.syncBackgroundTask();
      }
    } else {
      if (this.pilotFileEnabled) this.pilotFile.nudge();
      if (this.pilotEnabled) this.trafficPilot.nudge();
      this.refreshNavigationLight();
      if (this.connected && (this.liveTimer !== -1 || this.canRelayPilotFile() || this.canRelayPilotHttp())) {
        this.publishLiveCruise();
      }
    }
  }

  private async ensurePermission(needsLocation: boolean): Promise<boolean> {
    try {
      const ctx = getContext(this) as common.UIAbilityContext;
      const perms: Permissions[] = needsLocation ?
        ['ohos.permission.APPROXIMATELY_LOCATION', 'ohos.permission.LOCATION'] :
        ['ohos.permission.ACCESS_BLUETOOTH'];
      const manager = abilityAccessCtrl.createAtManager();
      const result = await manager.requestPermissionsFromUser(ctx, perms);
      const allowed: boolean = result.authResults.length === perms.length &&
        result.authResults.every((status: number) => status === 0);
      if (!allowed) {
        if (needsLocation) { this.sdkStatus = '请在系统权限中允许精确定位'; }
        else { this.bleText = '请允许蓝牙'; }
      }
      return allowed;
    } catch (e) {
      const err = e as BusinessError;
      if (needsLocation) { this.sdkStatus = '定位权限申请失败（' + err.code + '）'; }
      else { this.bleText = '蓝牙权限申请失败（' + err.code + '）'; }
      return false;
    }
  }

  private async openBackgroundLocation(): Promise<void> {
    if (!(await this.ensurePermission(true))) {
      return;
    }
    try {
      const ctx = getContext(this) as common.UIAbilityContext;
      const manager = abilityAccessCtrl.createAtManager();
      const result = await manager.requestPermissionOnSetting(ctx, ['ohos.permission.LOCATION_IN_BACKGROUND']);
      this.backgroundPermissionStatus = result.length > 0 && result[0] === 0 ?
        '已允许后台定位' : '请在系统应用权限中允许后台定位';
    } catch (e) {
      this.backgroundPermissionStatus = '请在系统应用权限中检查后台定位';
    }
  }

  private canRelayPilotFile(): boolean {
    return this.pageActive && this.pilotFileEnabled && this.connected &&
      this.simTimer === -1 && !this.preparingSimulation && this.sdk?.isSimulation() !== true;
  }

  onPageShow(): void {
    if (this.endNoticeUntilMs > 0 && monotonicMs() >= this.endNoticeUntilMs) this.clearNavigationEndNotice();
    const returning = !this.pageVisible;
    this.pageVisible = true;
    if (returning && this.liveTimer >= 0) this.location.refresh();
    this.refreshNavigationLight();
    // A request made in the background may be rejected. Retry on the next foreground visit,
    // once and only for a live session. Respect the user's notification cancellation.
    if (returning && !this.cancelledByUser && (this.backgroundCancelled || this.backgroundRejectedMode > 0) &&
      this.desiredBackgroundMode() > 0) {
      this.backgroundCancelled = false;
      this.backgroundRejectedMode = -1;
      this.syncBackgroundTask();
    }
  }

  onPageHide(): void {
    if (this.destinationPickerOpen) this.closePlaceSearch();
    this.pageVisible = false;
    this.refreshNavigationLight();
  }

  private currentLiveSpeedKmh(now: number): number {
    if (this.gpsTenths >= 0 && this.gpsObservedMs <= now && now - this.gpsObservedMs < 3000) {
      return Math.round(this.gpsTenths) / 10;
    }
    return -1;
  }

  private applyPilotSource(sample: CruiseTelemetry, now: number): void {
    const liveSpeedKmh: number = this.currentLiveSpeedKmh(now);
    const hint: PilotDirectionHint | undefined =
      this.pilotDirection === 0 && this.sdk !== null ? this.sdk.getPilotDirectionHint(liveSpeedKmh) : undefined;
    if (this.pilotFileEnabled) {
      this.pilotFile.applyTo(sample, now, this.pilotDirection, hint);
    } else if (this.pilotEnabled) {
      this.trafficPilot.applyTo(sample, now, this.pilotDirection, hint);
    }
  }

  private refreshNavigationLight(): void {
    if (this.lightDisplayTimer !== -1) {
      clearTimeout(this.lightDisplayTimer);
      this.lightDisplayTimer = -1;
    }
    let seconds: number = -1;
    let text: string = '暂无有效灯态';
    let color: string = '#9AAAC2';
    let dir: number = this.pilotDirection;
    if (this.pageActive && this.pageVisible && this.activeMenu === 0) {
      if (this.simTimer !== -1 || this.preparingSimulation || this.sdk?.isSimulation() === true) {
        text = '模拟模式';
      } else if (!this.pilotFileEnabled && !this.pilotEnabled) {
        text = this.pilotFileSaved ? '已关闭' : '设置桥接';
      } else {
        const now: number = monotonicMs();
        const sample = new CruiseTelemetry();
        this.applyPilotSource(sample, now);
        if ((sample.lightSeconds > 0 && sample.lightNextChangeMs > now) ||
          (sample.lightSeconds === 0 && sample.lightUntilMs > now &&
            (sample.lightStatus === 2 || sample.lightStatus === 4 || sample.lightStatus === 8))) {
          seconds = sample.lightSeconds;
          if (sample.lightDirection >= 1 && sample.lightDirection <= 4) {
            dir = sample.lightDirection;
          }
          switch (sample.lightStatus) {
            case 2: text = sample.lightSeconds === 0 ? '红灯（无读秒）' : '红灯'; color = '#FF787C'; break;
            case 4: text = sample.lightSeconds === 0 ? '绿灯（无读秒）' : '绿灯'; color = '#56DCA0'; break;
            case 8: text = sample.lightSeconds === 0 ? '黄灯（无读秒）' : '黄灯'; color = '#F6C65A'; break;
          }
          // Re-read the original phase/lease after each boundary, including after suspend.
          this.lightDisplayTimer = setTimeout(() => this.refreshNavigationLight(), sample.lightNextChangeMs - now);
        } else if (this.pilotFileEnabled && this.pilotFile.isWriterStalled(Date.now())) {
          text = '领航已停止写入 · 点此检查/唤醒';
          color = '#F6C65A';
        }
      }
    }
    if (this.navigationLightText !== text) { this.navigationLightText = text; }
    if (this.navigationLightSeconds !== seconds) { this.navigationLightSeconds = seconds; }
    if (this.navigationLightColor !== color) { this.navigationLightColor = color; }
    if (this.navigationLightDir !== dir) { this.navigationLightDir = dir; }
  }

  private desiredBackgroundMode(): number {
    if (!this.pageActive || this.simTimer !== -1) {
      return 0;
    }
    const mode: string = this.sdk?.getMode() ?? 'idle';
    // Keep the existing Bluetooth task through recovery of an established
    // session. Initial scans and an explicitly stopped link do not qualify.
    const retainingBluetooth: boolean = this.backgroundMode % 2 === 1 && this.ble.isRecovering();
    const link = this.connected || retainingBluetooth;
    // SDK simulation sends actual route frames to the connected ESP32. It uses no continuous GNSS.
    if (this.preparingSimulation || mode === 'simulation') return link ? 1 : 0;
    if (this.sdk?.isSimulation() === true) return 0; // Route calculation test only.
    const gpsNavigation = mode === 'navigation' && this.sdk?.isRunning() === true;
    // A rider-requested cruise still needs background time while GNSS is being re-subscribed.
    const location = this.cruiseActive || this.location.isTracking() || gpsNavigation;
    const bluetooth = link && (mode === 'navigation' || location || this.pilotFileEnabled || this.pilotEnabled === true);
    return (location ? 2 : 0) + (bluetooth ? 1 : 0);
  }

  private describeBackgroundTask(): void {
    if (this.backgroundMode === 0) {
      this.backgroundStatus = (this.sdk?.getMode() === 'simulation' && !this.connected) ?
        '模拟导航未连接接收端，熄屏时可能暂停' : '未启动';
    } else if (this.backgroundSuspended) {
      this.backgroundStatus = '后台任务已被系统暂停（原因 ' + this.suspendReason + '）';
    } else if (this.backgroundTaskId < 0) {
      this.backgroundStatus = '任务请求已受理，系统未返回任务编号';
    } else if (this.backgroundMode === 3) {
      this.backgroundStatus = '定位和蓝牙长时任务运行中';
    } else {
      this.backgroundStatus = this.backgroundMode === 2 ? '定位长时任务运行中' : '蓝牙长时任务运行中';
    }
  }

  private logBackgroundEvent(event: string, mode: number, reason: number = 0, detail: number = -1): void {
    hilog.info(0x0001, 'RouteBg', 'event=%{public}s mode=%{public}d reason=%{public}d detail=%{public}d',
      event, mode, reason, detail);
  }

  private onBackgroundCancel = (info: backgroundTaskManager.ContinuousTaskCancelInfo): void => {
    if (this.backgroundTaskId < 0 || info.id !== this.backgroundTaskId) {
      return;
    }
    this.backgroundRevision++;
    this.logBackgroundEvent('cancel', this.backgroundMode, info.reason, info.detailedReason ?? -1);
    this.backgroundTaskId = -1;
    this.backgroundMode = 0;
    this.backgroundSuspended = false;
    this.backgroundCancelled = true;
    const byUser: boolean = info.reason === backgroundTaskManager.ContinuousTaskCancelReason.USER_CANCEL ||
      info.reason === backgroundTaskManager.ContinuousTaskCancelReason.USER_CANCEL_REMOVE_NOTIFICATION;
    this.cancelledByUser = byUser;
    this.backgroundStatus = byUser ? '已手动停止后台任务' : '系统已取消后台任务（原因 ' + (info.detailedReason ?? info.reason) + '）';
  };

  private onBackgroundSuspend = (info: backgroundTaskManager.ContinuousTaskSuspendInfo): void => {
    if (this.backgroundTaskId >= 0 && info.continuousTaskId === this.backgroundTaskId) {
      this.backgroundSuspended = info.suspendState;
      this.suspendReason = info.suspendReason;
      this.logBackgroundEvent(info.suspendState ? 'suspend' : 'resume', this.backgroundMode, info.suspendReason);
      this.describeBackgroundTask();
    }
  };

  private onBackgroundActive = (info: backgroundTaskManager.ContinuousTaskActiveInfo): void => {
    if (this.backgroundTaskId >= 0 && info.id === this.backgroundTaskId) {
      this.backgroundSuspended = false;
      this.suspendReason = -1;
      this.logBackgroundEvent('active', this.backgroundMode);
      this.describeBackgroundTask();
      if (this.pilotFileEnabled) {
        this.pilotFile.nudge();
      }
      if (this.pilotEnabled) {
        this.trafficPilot.nudge();
      }
      if (this.liveTimer >= 0) {
        this.location.refresh();
      }
      if (this.connected && (this.pilotFileEnabled || this.pilotEnabled || this.cruiseActive)) {
        this.publishLiveCruise();
      }
    }
  };

  private observeBackgroundTask(): void {
    try {
      backgroundTaskManager.on('continuousTaskCancel', this.onBackgroundCancel);
      backgroundTaskManager.on('continuousTaskSuspend', this.onBackgroundSuspend);
      backgroundTaskManager.on('continuousTaskActive', this.onBackgroundActive);
    } catch (_) {
      this.backgroundStatus = '系统后台任务状态监听不可用';
    }
  }

  private stopObservingBackgroundTask(): void {
    try { backgroundTaskManager.off('continuousTaskCancel', this.onBackgroundCancel); } catch (_) { }
    try { backgroundTaskManager.off('continuousTaskSuspend', this.onBackgroundSuspend); } catch (_) { }
    try { backgroundTaskManager.off('continuousTaskActive', this.onBackgroundActive); } catch (_) { }
  }

  private allowBackgroundOnUserAction(): void {
    this.backgroundCancelled = false;
    this.cancelledByUser = false;
    this.backgroundRejectedMode = -1;
  }

  private syncBackgroundTask(): Promise<void> {
    this.backgroundDirty = true;
    if (this.backgroundWork === null) {
      // Publish the shared promise before reconciliation can complete synchronously.
      this.backgroundWork = Promise.resolve().then(() => this.applyBackgroundTask());
    }
    return this.backgroundWork;
  }

  private async applyBackgroundTask(): Promise<void> {
    try {
      do {
        this.backgroundDirty = false;
        const wanted: number = this.desiredBackgroundMode();
        if (wanted === 0 && this.backgroundMode === 0 && !this.backgroundCancelled && this.backgroundRejectedMode < 0) {
          this.describeBackgroundTask();
        }
        if (wanted === this.backgroundMode ||
          (wanted > 0 && (this.backgroundCancelled || wanted === this.backgroundRejectedMode))) {
          continue;
        }
        const ctx = getContext(this) as common.UIAbilityContext;
        try {
          if (wanted === 0) {
            const id: number = this.backgroundTaskId;
            // Programmatic stop must not be mistaken for user cancellation.
            this.backgroundTaskId = -1;
            this.backgroundMode = 0;
            this.backgroundSuspended = false;
            if (id >= 0) {
              await backgroundTaskManager.stopBackgroundRunning(ctx, id);
            } else {
              await backgroundTaskManager.stopBackgroundRunning(ctx);
            }
            this.logBackgroundEvent('stop', 0);
            this.describeBackgroundTask();
            continue;
          }

          const modes: string[] = [];
          if (wanted >= 2) {
            modes.push('location');
          }
          if (wanted % 2 === 1) {
            modes.push('bluetoothInteraction');
          }
          const revision: number = this.backgroundRevision;
          let notification: backgroundTaskManager.ContinuousTaskNotification;
          if (this.backgroundMode === 0) {
            const info: wantAgent.WantAgentInfo = {
              wants: [{ bundleName: 'com.baojifu.amapnavi', abilityName: 'EntryAbility' }],
              actionType: wantAgent.OperationType.START_ABILITY,
              requestCode: 0,
              actionFlags: [wantAgent.WantAgentFlags.UPDATE_PRESENT_FLAG]
            };
            const agent: WantAgent = await wantAgent.getWantAgent(info);
            if (!this.pageActive || this.backgroundCancelled || this.desiredBackgroundMode() !== wanted) {
              continue;
            }
            notification = await backgroundTaskManager.startBackgroundRunning(ctx, modes, agent);
            this.backgroundSuspended = false;
          } else {
            notification = await backgroundTaskManager.updateBackgroundRunning(ctx, modes);
          }
          if (revision !== this.backgroundRevision) {
            // The associated task was canceled while the request was in flight.
            continue;
          }
          this.backgroundMode = wanted;
          this.backgroundTaskId = notification.continuousTaskId ?? this.backgroundTaskId;
          if (this.backgroundTaskId < 0) {
            try {
              const tasks = await backgroundTaskManager.getAllContinuousTasks(ctx, true);
              const tracked = tasks.find((task: backgroundTaskManager.ContinuousTaskInfo): boolean =>
                task.notificationId === notification.notificationId && task.abilityName === 'EntryAbility');
              if (revision === this.backgroundRevision && tracked !== undefined) {
                this.backgroundTaskId = tracked.continuousTaskId;
                this.backgroundSuspended = tracked.suspendState;
              }
            } catch (_) {
              // The request succeeded, but without a task ID events cannot be attributed.
            }
          }
          this.backgroundRejectedMode = -1;
          this.logBackgroundEvent('granted', wanted);
          this.describeBackgroundTask();
        } catch (e) {
          if (this.backgroundCancelled) {
            continue;
          }
          const err = e as BusinessError;
          this.backgroundRejectedMode = wanted;
          this.logBackgroundEvent('rejected', wanted, err.code);
          this.backgroundStatus = '后台任务状态未更新，请检查系统授权 (' + err.code + ')';
        }
      } while (this.backgroundDirty);
    } finally {
      this.backgroundWork = null;
    }
  }

  private startLiveTracking(): boolean {
    if (this.liveTimer >= 0) {
      this.location.refresh();
      this.gpsSubscribed = this.location.isTracking();
      return this.gpsSubscribed;
    }
    this.gpsSubscribed = this.location.start((tenthsKph: number, observedMs: number) => {
      const availabilityChanged = (this.gpsTenths >= 0) !== (tenthsKph >= 0);
      const tracking = this.location.isTracking();
      if (tracking && !this.gpsSubscribed && !this.cancelledByUser && this.backgroundRejectedMode > 0) {
        this.backgroundRejectedMode = -1;
      }
      this.gpsSubscribed = tracking;
      this.gpsTenths = tenthsKph;
      this.gpsObservedMs = observedMs;
      this.sdk?.updateFallbackSpeed(tenthsKph, observedMs);
      const now = monotonicMs();
      if (this.liveTimer >= 0 && (availabilityChanged ||
        (tenthsKph >= 0 && now - this.lastCruisePublishMs >= 750))) {
        this.publishLiveCruise();
      }
      this.syncBackgroundTask();
    }, (fix: CruiseGpsFix) => {
      this.sdk?.updateSystemGnss(fix);
    });
    // Publish independent lamp/limit updates even if no GNSS fix is available.
    this.liveTimer = setInterval(() => {
      const now = monotonicMs();
      const pilotFileLive: boolean = this.pageActive && this.pilotFileEnabled &&
        this.simTimer === -1 && !this.preparingSimulation && this.sdk?.isSimulation() !== true;
      if (pilotFileLive) {
        const remain: number = this.pilotFile.remainingLeaseMs(now);
        if (remain > 0 && remain <= 2500) {
          this.pilotFile.nudge();
        } else if (remain === 0) {
          this.pilotFile.nudgeIfIdle(now, 900);
        }
      }
      if (this.lastCruisePublishMs < 0 || now < this.lastCruisePublishMs ||
        now - this.lastCruisePublishMs >= 750) this.publishLiveCruise();
      if (this.routeMode === 'navigation' && this.navActive && this.sdk !== null) {
        this.sdk.refreshNavigationKeepalive(this.currentLiveSpeedKmh(now));
      }
    }, 1000);
    if (this.canRelayPilotFile() || this.pilotEnabled) {
      this.publishLiveCruise();
    }
    return this.gpsSubscribed;
  }

  private syncRouteHealthTimer(): void {
    // An independent sample still records when the SDK stops producing callbacks while JS remains active.
    if (this.pageActive && this.navActive) {
      if (this.routeHealthTimer === -1) {
        this.routeHealthTimer = setInterval(() => this.sdk?.reportNavigationHealth(), 10000);
      }
    } else if (this.routeHealthTimer !== -1) {
      clearInterval(this.routeHealthTimer);
      this.routeHealthTimer = -1;
    }
  }

  private publishLiveCruise(): void {
    const now: number = monotonicMs();
    this.lastCruisePublishMs = now;
    const snapshot = new CruiseTelemetry();
    let source: string = '';
    const amapTenths: number = this.sdk !== null ? this.sdk.getAmapCruiseSpeedTenths(now) : -1;
    if (amapTenths >= 0 && this.sdk !== null) {
      snapshot.speedTenths = amapTenths;
      snapshot.speedUntilMs = this.sdk.getAmapCruiseSpeedUntil(now);
      source = '高德地图';
    } else if (this.gpsTenths >= 0 && this.gpsObservedMs <= now && now - this.gpsObservedMs < 3000) {
      snapshot.speedTenths = this.gpsTenths;
      snapshot.speedUntilMs = this.gpsObservedMs + 3000;
      source = '系统 GNSS';
    }
    if (this.sdk !== null) {
      snapshot.limitKph = this.sdk.getCruiseLimit(now);
      snapshot.limitUntilMs = now + this.sdk.getCruiseLimitTtl(now);
      snapshot.cameraDist = this.sdk.getCruiseCameraDist(now);
      snapshot.cameraUntilMs = this.sdk.getCruiseCameraUntil(now);
      this.cruiseAlert = this.sdk.getCruiseAlert(now);
      this.cruiseCongestion = this.sdk.getCruiseCongestion(now);
    } else {
      this.cruiseAlert = '';
      this.cruiseCongestion = '';
    }
    if (this.canRelayPilotFile()) {
      const remain: number = this.pilotFile.remainingLeaseMs(now);
      if (remain > 0 && remain <= 2500) {
        this.pilotFile.nudge();
      } else if (remain === 0) {
        this.pilotFile.nudgeIfIdle(now, 900);
      }
    }
    if (this.canRelayPilotFile() || this.pilotEnabled) {
      this.applyPilotSource(snapshot, now);
    }
    const hasNavRealLimit: boolean = this.routeMode === 'navigation' &&
      this.mapSpeedLimit >= 1 && this.mapSpeedLimit <= 200;
    const roadCtx: RoadLimitContext = this.sdk !== null ? this.sdk.getCurrentRoadContext() :
      { roadName: '', roadClass: -1, roadType: -1 };
    const activeRealLimit: number = hasNavRealLimit ? this.mapSpeedLimit :
      (snapshot.limitKph >= 1 && snapshot.limitKph <= 200 ? snapshot.limitKph : -1);
    if (activeRealLimit > 0) {
      this.lastRealLimitKph = activeRealLimit;
      this.lastRealLimitRoad = roadCtx.roadName;
      this.lastRealLimitMs = now;
    } else if (roadCtx.roadName.length > 0 && this.lastRealLimitRoad.length > 0 &&
      roadCtx.roadName !== this.lastRealLimitRoad) {
      this.lastRealLimitKph = -1;
      this.lastRealLimitRoad = '';
      this.lastRealLimitMs = -1;
    } else if (isRampOrExitRoadType(roadCtx.roadType)) {
      this.lastRealLimitKph = -1;
      this.lastRealLimitRoad = '';
      this.lastRealLimitMs = -1;
    }
    // 同高速/快速路主线进入无信号灯段时延续本路已确认的高速限速，直到换路、进匝道或收到新限速。
    if (snapshot.limitKph <= 0 && !hasNavRealLimit && this.routeMode === 'navigation' &&
      roadCtx.roadName.length > 0 && roadCtx.roadName === this.lastRealLimitRoad &&
      this.lastRealLimitKph >= 60 && isHighSpeedRoad(roadCtx.roadName, roadCtx.roadClass) &&
      !isRampOrExitRoadType(roadCtx.roadType)) {
      snapshot.limitKph = this.lastRealLimitKph;
      snapshot.limitUntilMs = now + 5000;
    }
    const recentHighLimitKph: number = this.lastRealLimitKph >= 80 && this.lastRealLimitMs >= 0 &&
      now >= this.lastRealLimitMs && now - this.lastRealLimitMs <= 60000 ? this.lastRealLimitKph : -1;
    const onRoadSession: boolean = this.cruiseActive || this.routeMode === 'navigation' ||
      snapshot.lightSeconds > 0;
    let usingDefaultLimit: boolean = false;
    if (snapshot.limitKph <= 0 && !hasNavRealLimit && onRoadSession &&
      shouldApplySmallRoadDefaultLimit(roadCtx.roadName, roadCtx.roadClass, snapshot.speedTenths, recentHighLimitKph)) {
      // Unmarked small roads without AMap or TrafficPilot speed-limit data default to 40 km/h
      // until a fresh real road speed limit arrives.
      snapshot.limitKph = 40;
      snapshot.limitUntilMs = now + 5000;
      usingDefaultLimit = true;
    }
    this.cruiseSpeed = snapshot.speedTenths >= 0 ? (snapshot.speedTenths / 10).toFixed(1) + ' km/h' : '--';
    this.cruiseSpeedSource = source;
    this.cruiseLimit = snapshot.limitKph > 0 ? snapshot.limitKph + ' km/h' : '--';
    this.cruiseLimitDefault = usingDefaultLimit;
    this.ble.pushCruise(snapshot);
  }

  private endLiveTracking(): void {
    const wasTracking: boolean = this.liveTimer !== -1;
    if (wasTracking) {
      clearInterval(this.liveTimer);
      this.liveTimer = -1;
    }
    this.location.stop();
    this.gpsSubscribed = false;
    this.lastCruisePublishMs = -1;
    this.gpsTenths = -1;
    this.gpsObservedMs = 0;
    this.sdk?.updateFallbackSpeed(-1, 0);
    this.lastRealLimitKph = -1;
    this.lastRealLimitRoad = '';
    this.lastRealLimitMs = -1;
    this.cruiseActive = false;
    this.cruiseSpeed = '--';
    this.cruiseSpeedSource = '';
    this.cruiseLimit = '--';
    this.cruiseLimitDefault = false;
    this.cruiseAlert = '';
    this.cruiseCongestion = '';
    this.ble.clearCruise();
    if (wasTracking) {
      this.ble.pushCruise(new CruiseTelemetry());
    }
  }

  private async onEsp32Button(): Promise<void> {
    if (this.scanning) {
      this.ble.endScan();
      this.scanning = false;
      this.bleActive = this.ble.isActive();
      return;
    }
    if (this.connected || this.ble.isActive()) {
      this.ble.disconnect();
      this.bleActive = false;
      return;
    }
    const ok: boolean = await this.ensurePermission(false);
    if (!ok) {
      return;
    }
    this.allowBackgroundOnUserAction();
    this.scanning = true;
    this.devices = [];
    this.ble.beginScan();
    this.bleActive = this.ble.isActive();
  }

  private editDestination(text: string): void {
    if (this.destText === text) { return; }
    this.destText = text;
    this.resetPlaceSearch();
    this.queueSuggestions();
  }

  private editCity(city: string): void {
    if (this.searchCity === city) { return; }
    this.searchCity = city;
    this.resetPlaceSearch();
    this.queueSuggestions();
  }

  private cancelSearchWork(): void {
    if (this.suggestionTimer !== -1) clearTimeout(this.suggestionTimer);
    this.suggestionTimer = -1;
    this.searchRevision++;
    this.searching = false;
  }

  private closePlaceSearch(): void {
    this.cancelSearchWork();
    this.destinationPickerOpen = false;
    const ui = this.getUIContext();
    ui.getFocusController().clearFocus();
    if (this.previousKeyboardMode !== undefined) {
      ui.setKeyboardAvoidMode(this.previousKeyboardMode);
      this.previousKeyboardMode = undefined;
    }
  }

  private queueSuggestions(): void {
    const keyword = this.destText.trim();
    if (!this.destinationPickerOpen || !this.pageVisible || !keyword.length) return;
    const revision = this.searchRevision;
    const city = this.searchCity.trim();
    this.suggestionTimer = setTimeout(() => {
      this.suggestionTimer = -1;
      this.loadSuggestions(keyword, city, revision);
    }, 300);
  }

  private async loadSuggestions(keyword: string, city: string, revision: number): Promise<void> {
    if (!this.pageActive || !this.destinationPickerOpen || revision !== this.searchRevision || !this.sdk?.init()) return;
    try {
      const result = await suggestDestinations(getContext(this) as common.UIAbilityContext, keyword, city);
      if (this.pageActive && this.destinationPickerOpen && revision === this.searchRevision) {
        this.searchResults = result.candidates.slice(0, 8);
        this.searchMessage = result.candidates.length === 0 ? result.message : '';
        this.offerSystemSearch = result.candidates.length === 0;
      }
    } catch (_) {
      if (this.pageActive && this.destinationPickerOpen && revision === this.searchRevision) {
        this.searchMessage = '地点联想暂时不可用，可点搜索重试';
      }
    }
  }

  private showingRecentDestinations(): boolean {
    return this.recentDestinations.length > 0 && (this.destText.trim().length === 0 ||
      (this.selectedPlace !== null && this.destText === this.selectedPlace.name));
  }

  private openPlaceSearch(): void {
    if (this.destinationPickerOpen || this.changingMode || this.routeMode === 'navigation' || this.routeMode === 'simulation') return;
    const ui = this.getUIContext();
    this.previousKeyboardMode = ui.getKeyboardAvoidMode();
    ui.setKeyboardAvoidMode(KeyboardAvoidMode.RESIZE);
    this.destinationPickerOpen = true;
    this.searchOriginTrigger?.();
    if (!this.selectedPlace && !this.searchResults.length) this.queueSuggestions();
  }

  private resetPlaceSearch(): void {
    this.cancelSearchWork();
    this.selectedPlace = null;
    this.searchResults = [];
    this.searchMessage = '';
    this.offerSystemSearch = false;
    this.searching = false;
    this.routePreviewTrigger?.(null);
  }

  private async searchPlaces(systemOnly: boolean = false): Promise<void> {
    const keyword: string = this.destText.trim();
    if (!this.pageActive || this.searching || this.changingMode || keyword.length === 0) { return; }
    this.getUIContext().getFocusController().clearFocus();
    this.cancelSearchWork();
    const revision: number = this.searchRevision;
    this.searchResults = [];
    this.selectedPlace = null;
    this.searchMessage = '';
    this.offerSystemSearch = false;
    if (!systemOnly && (this.sdk === null || !this.sdk.init())) {
      this.searchMessage = this.amapKeyActive.length === 0 ?
        '未配置高德 API Key，请前往「设备」页填写' : '高德 SDK 初始化失败，请稍后重试';
      this.offerSystemSearch = true;
      return;
    }
    this.searching = true;
    try {
      const ctx = getContext(this) as common.UIAbilityContext;
      const city = this.searchCity.trim();
      const addressQuery = city.length > 0 && !/^\d+$/.test(city) && !keyword.includes(city) ? city + keyword : keyword;
      const result = systemOnly ? await searchSystemDestinations(ctx, addressQuery) : await searchDestinations(ctx, keyword, city);
      if (this.pageActive && revision === this.searchRevision) {
        this.searchResults = result.candidates.slice(0, 8);
        this.searchMessage = result.message;
        this.offerSystemSearch = !systemOnly && result.candidates.length === 0 && result.usedSystemService !== true;
      }
    } catch (_) {
      if (this.pageActive && revision === this.searchRevision) {
        this.searchMessage = '目的地搜索失败，请重试';
        this.offerSystemSearch = !systemOnly;
      }
    } finally {
      if (revision === this.searchRevision) { this.searching = false; }
    }
  }

  private choosePlace(place: DestinationCandidate): void {
    this.closePlaceSearch();
    this.destText = place.name;
    this.selectedPlace = place;
    this.searchResults = [];
    this.searchMessage = '';
    this.offerSystemSearch = false;
    this.searching = false;
    this.destinationPickerOpen = false;
    this.routePreviewTrigger?.(place);
  }

  onBackPress(): boolean {
    if (this.activeMenu !== 0 || !this.destinationPickerOpen) { return false; }
    this.closePlaceSearch();
    return true;
  }

  private async startNavi(simulate: boolean = false): Promise<void> {
    const destination = this.selectedPlace;
    if (this.changingMode || this.sdk === null) {
      return;
    }
    if (destination === null) {
      this.openPlaceSearch();
      this.getUIContext().getFocusController().requestFocus('navigation-destination');
      return;
    }
    this.changingMode = true;
    try {
      if (!(await this.ensurePermission(true)) || !this.pageActive) {
        return;
      }
      this.allowBackgroundOnUserAction();
      this.preparingSimulation = simulate;
      this.stopSimLoop();
      this.endLiveTracking();
      const usePreview: boolean = this.routePreviewStatus === 'ready' && this.sdk.hasReadyPreviewFor(destination);
      if (!usePreview) {
        this.sdk.stop();
      }
      if (simulate) {
        this.ble.clearCruise();
        this.ble.pushCruise(new CruiseTelemetry());
        await this.syncBackgroundTask();
        if (!this.pageActive) return;
      } else {
        this.startLiveTracking();
      }
      const requested: boolean = usePreview ?
        (this.sdk.startPreviewedRoute(simulate) || this.sdk.startTo(destination, simulate)) :
        this.sdk.startTo(destination, simulate);
      if (!requested) { this.endLiveTracking(); }
    } finally {
      this.preparingSimulation = false;
      await this.syncBackgroundTask();
      this.changingMode = false;
    }
  }

  private async toggleCruise(): Promise<void> {
    if (this.changingMode || this.sdk === null) {
      return;
    }
    if (this.cruiseActive) {
      await this.stopNavi();
      return;
    }
    this.changingMode = true;
    try {
      if (!(await this.ensurePermission(true)) || !this.pageActive) {
        return;
      }
      this.allowBackgroundOnUserAction();
      this.stopSimLoop();
      this.endLiveTracking();
      this.sdk.stop();
      this.startLiveTracking();
      this.cruiseActive = true;
      this.relaying = this.connected;
      if (!this.sdk.startCruise()) {
        this.sdkStatus = '高德巡航未就绪（使用系统 GNSS 兜底测速）';
      }
      this.publishLiveCruise();
      await this.syncBackgroundTask();
    } finally {
      this.changingMode = false;
    }
  }

  private async stopNavi(): Promise<void> {
    if (this.changingMode) {
      return;
    }
    this.changingMode = true;
    try {
      this.stopSimLoop();
      this.endLiveTracking();
      this.sdk?.stop('user_end');
      await this.syncBackgroundTask();
      this.navActive = false;
      this.relaying = this.canRelayPilotFile() || this.canRelayPilotHttp();
      if (this.canRelayPilotFile() || this.canRelayPilotHttp()) {
        this.publishLiveCruise();
      }
    } finally {
      this.changingMode = false;
    }
  }

  private canRelayPilotHttp(): boolean {
    return this.pageActive && this.pilotEnabled && this.connected &&
      this.simTimer === -1 && !this.preparingSimulation && this.sdk?.isSimulation() !== true;
  }

  private cancelPilotHttpPump(): void {
    if (this.pilotHttpPumpTimer !== -1) {
      clearInterval(this.pilotHttpPumpTimer);
      this.pilotHttpPumpTimer = -1;
    }
  }

  private cancelTitleRetry(): void {
    if (this.titleRetryTimer !== -1) {
      clearTimeout(this.titleRetryTimer);
      this.titleRetryTimer = -1;
    }
  }

  private loadRouteProfile(ctx: common.UIAbilityContext): RouteProfile {
    try {
      const store = preferences.getPreferencesSync(ctx, { name: ROUTE_PROFILE_STORE });
      const raw = store.getSync(ROUTE_PROFILE_KEY, 'drive');
      if (raw === 'motor' || raw === 'motor_avoid_highway' || raw === 'drive') {
        return raw;
      }
    } catch (_) { /* Default to drive if preferences are unavailable. */ }
    return 'drive';
  }

  private selectRouteProfile(profile: RouteProfile): void {
    if (this.routeProfile === profile) return;
    this.routeProfile = profile;
    this.sdk?.setRouteProfile(profile);
    try {
      const ctx = getContext(this) as common.UIAbilityContext;
      const store = preferences.getPreferencesSync(ctx, { name: ROUTE_PROFILE_STORE });
      store.putSync(ROUTE_PROFILE_KEY, profile);
      store.flushSync();
    } catch (_) { /* Keep the in-memory preference for this session. */ }
    if (this.selectedPlace !== null && this.routeMode !== 'navigation' && this.routeMode !== 'simulation') {
      this.triggerDestinationPreview(this.selectedPlace);
    }
  }

  private async refreshSearchOrigin(): Promise<void> {
    const existing: NaviLatLng | null = this.mapPosition ?? this.sdk?.getLastKnownOrigin() ?? null;
    if (existing !== null) {
      this.searchOrigin = existing;
      return;
    }
    if (!this.pageActive) return;
    const request: number = ++this.searchOriginRequest;
    try {
      const ctx = getContext(this) as common.UIAbilityContext;
      const granted = abilityAccessCtrl.createAtManager();
      const token: number = ctx.applicationInfo.accessTokenId;
      if ((granted.checkAccessTokenSync(token, 'ohos.permission.LOCATION') !== 0 &&
        granted.checkAccessTokenSync(token, 'ohos.permission.APPROXIMATELY_LOCATION') !== 0) ||
        !geoLocationManager.isLocationEnabled()) {
        return;
      }
      let fix: geoLocationManager.Location | undefined;
      try { fix = geoLocationManager.getLastLocation(); } catch (_) { /* No cached fix. */ }
      const validCached: boolean = !!fix && !fix.isFromMock && Number.isFinite(fix.latitude) &&
        Number.isFinite(fix.longitude) && (fix.latitude !== 0 || fix.longitude !== 0) &&
        Number.isFinite(fix.timeStamp) && Math.abs(Date.now() - fix.timeStamp) <= 120000;
      if (!validCached) {
        const options: geoLocationManager.SingleLocationRequest = {
          locatingPriority: geoLocationManager.LocatingPriority.PRIORITY_LOCATING_SPEED,
          locatingTimeoutMs: 6000
        };
        fix = await geoLocationManager.getCurrentLocation(options);
      }
      if (!this.pageActive || request !== this.searchOriginRequest || !fix || fix.isFromMock ||
        !Number.isFinite(fix.latitude) || !Number.isFinite(fix.longitude) ||
        (fix.latitude === 0 && fix.longitude === 0)) {
        return;
      }
      const converted = new CoordinateConverter(ctx).from(CoordType.GPS)
        .coord(new DPoint(fix.latitude, fix.longitude)).convert();
      if (converted && Number.isFinite(converted.getLatitude()) && Number.isFinite(converted.getLongitude()) &&
        (converted.getLatitude() !== 0 || converted.getLongitude() !== 0)) {
        this.searchOrigin = new NaviLatLng(converted.getLatitude(), converted.getLongitude());
      }
    } catch (_) { /* Distance stays omitted when no real origin fix is available. */ }
  }

  private placeDistanceText(place: DestinationCandidate | null): string {
    if (place === null || this.searchOrigin === null || place.latitude === null || place.longitude === null) {
      return '';
    }
    const meters: number = haversineMeters(
      this.searchOrigin.latitude, this.searchOrigin.longitude, place.latitude, place.longitude);
    return meters >= 0 ? formatBriefDistance(meters) : '';
  }

  private sameDestination(a: DestinationCandidate | null, b: DestinationCandidate | null): boolean {
    if (a === null || b === null) return false;
    if (a.id.trim().length > 0 && b.id.trim().length > 0) return a.id.trim() === b.id.trim();
    return a.name === b.name && a.latitude === b.latitude && a.longitude === b.longitude;
  }

  private async triggerDestinationPreview(place: DestinationCandidate): Promise<void> {
    if (!this.pageActive || this.sdk === null || this.routeMode === 'navigation' || this.routeMode === 'simulation') {
      return;
    }
    const reqId: number = ++this.previewRequestId;
    this.routePreviewStatus = 'loading';
    this.routePreviewCandidates = [];
    this.routePreviewSelected = 0;
    this.routePreviewMessage = '正在获取定位并规划候选路线…';
    const allowed: boolean = await this.ensurePermission(true);
    // Note: @State wraps selectedPlace in an ArkUI Proxy, so compare by value instead of reference identity.
    if (!this.pageActive || reqId !== this.previewRequestId || !this.sameDestination(this.selectedPlace, place) ||
      this.routeMode === 'navigation' || this.routeMode === 'simulation') {
      return;
    }
    if (!allowed) {
      this.routePreviewStatus = 'error';
      this.routePreviewCandidates = [];
      this.routePreviewSelected = 0;
      this.routePreviewMessage = '需要定位权限以规划候选路线与实时路况';
      return;
    }
    this.refreshSearchOrigin();
    this.sdk.previewTo(place, this.searchOrigin);
  }

  private clearSelectedPlace(): void {
    this.previewRequestId++;
    this.destText = '';
    this.selectedPlace = null;
    this.searchResults = [];
    this.searchMessage = '';
    this.offerSystemSearch = false;
    this.sdk?.clearRoutePreview(true);
  }

  private selectedPreviewCandidate(): RouteCandidateInfo | null {
    if (this.routePreviewCandidates.length === 0) return null;
    const idx: number = this.routePreviewSelected >= 0 && this.routePreviewSelected < this.routePreviewCandidates.length ?
      this.routePreviewSelected : 0;
    return this.routePreviewCandidates[idx];
  }

  private routeDetailText(route: RouteCandidateInfo): string {
    const parts: string[] = [route.distanceText, route.durationText];
    if (route.lightCount >= 0) parts.push('红绿灯 ' + route.lightCount + ' 个');
    if (route.tollCost > 0) parts.push('过路费约 ¥' + route.tollCost);
    parts.push(route.traffic.label);
    return parts.join(' · ');
  }

  private sendStandbyTitleBitmap(): void {
    this.cancelTitleRetry();
    if (!this.ble.hasTextChannel()) return;
    const now: number = monotonicMs();
    const packets: Array<Uint8Array> = this.textAreas.buildAreaUpdate(TITLE_AREA_SPEC, STANDBY_TITLE_TEXT, now, true);
    if (packets.length > 0) {
      this.ble.pushTextPackets(packets);
      // One delayed resend protects against packet loss during initial GATT link ramp-up.
      this.titleRetryTimer = setTimeout(() => {
        this.titleRetryTimer = -1;
        if (this.pageActive && this.ble.hasTextChannel()) {
          const retryPackets: Array<Uint8Array> =
            this.textAreas.buildAreaUpdate(TITLE_AREA_SPEC, STANDBY_TITLE_TEXT, monotonicMs(), true);
          this.ble.pushTextPackets(retryPackets);
        }
      }, 2000);
    }
  }

  private syncNavTextBitmaps(road: string, nextRoad: string, active: boolean, force: boolean = false): void {
    if (!this.ble.hasTextChannel()) return;
    const now: number = monotonicMs();
    const packets: Array<Uint8Array> = active ?
      this.textAreas.buildNavigationAreas(road, nextRoad, now, force) :
      this.textAreas.clearNavigationAreas(now);
    if (packets.length > 0) {
      this.ble.pushTextPackets(packets);
    }
  }

  private togglePilotConnection(): void {
    if (this.pilotFilePicking) return;
    if (this.pilotEnabled) {
      this.cancelPilotHttpPump();
      this.trafficPilot.stop();
      this.pilotEnabled = false;
      this.pilotState = '未连接';
      this.refreshNavigationLight();
      this.relaying = this.connected && (this.navActive || this.cruiseActive || this.canRelayPilotFile());
      if (this.liveTimer !== -1 || this.connected) {
        this.publishLiveCruise();
      }
      this.syncBackgroundTask();
      return;
    }
    const code: string = this.pilotPairCode.trim();
    if (!/^[a-fA-F0-9]{64}$/.test(code)) {
      this.pilotState = '请输入红绿灯领航桥接版的配对码';
      return;
    }
    this.pausePilotReader();
    this.pilotEnabled = this.trafficPilot.start(code, (status: string) => {
      this.pilotState = status;
    }, () => {
      this.refreshNavigationLight();
      if (this.canRelayPilotHttp()) this.publishLiveCruise();
    });
    this.refreshNavigationLight();
    if (this.pilotEnabled) {
      this.pilotPairCode = '';
      this.allowBackgroundOnUserAction();
      this.cancelPilotHttpPump();
      this.pilotHttpPumpTimer = setInterval(() => {
        if (this.liveTimer === -1 && this.canRelayPilotHttp()) this.publishLiveCruise();
      }, 800);
      this.relaying = this.connected && (this.navActive || this.cruiseActive || this.canRelayPilotHttp());
      if (this.canRelayPilotHttp()) this.publishLiveCruise();
      this.syncBackgroundTask();
    }
  }

  private cancelFilePump(): void {
    if (this.filePumpTimer !== -1) {
      clearInterval(this.filePumpTimer);
      this.filePumpTimer = -1;
    }
  }

  private stopPilotFile(updateTransport: boolean): void {
    const wasEnabled: boolean = this.pilotFileEnabled;
    this.pilotFile.stop();
    this.pilotFileEnabled = false;
    this.pilotFileState = '未选择共享文件';
    this.cancelFilePump();
    this.refreshNavigationLight();
    if (wasEnabled && updateTransport) {
      this.relaying = this.connected && (this.navActive || this.cruiseActive);
      this.publishLiveCruise(); // New frame explicitly clears the former file lease.
      this.syncBackgroundTask();
    }
  }

  private releasePilotAccess(disableRestore: boolean): void {
    const session = this.filePickerSession;
    releasePilotFile(getContext(this) as common.UIAbilityContext, disableRestore).catch(() => {
      if (disableRestore && this.pageActive && session === this.filePickerSession) {
        this.pilotFileMemory = '停止状态未能保存';
      }
    });
  }

  private pausePilotReader(): void {
    this.stopPilotFile(true);
    this.releasePilotAccess(true);
    this.pilotFileState = this.pilotFileSaved ? '已关闭红绿灯领航' : '未选择共享文件';
    this.pilotFileMemory = this.pilotFileSaved ? '已记住所选文件，打开开关即可恢复' : '';
  }

  private isPilotBridgeOn(): boolean {
    return this.pilotFileEnabled || this.pilotEnabled;
  }

  private setPilotBridgeEnabled(enabled: boolean): void {
    if (this.pilotFilePicking || this.changingMode) {
      return;
    }
    if (enabled) {
      if (this.isPilotBridgeOn()) {
        return;
      }
      if (this.pilotFileSaved) {
        this.restorePilotFile(true);
      } else {
        this.choosePilotFile();
      }
      return;
    }
    if (this.pilotFileEnabled) {
      this.pausePilotReader();
    }
    if (this.pilotEnabled) {
      this.togglePilotConnection();
    }
  }

  private async startBoundPilotFile(uri: string, userAction: boolean): Promise<void> {
    this.stopPilotFile(false);
    if (userAction) {
      this.cancelPilotHttpPump();
      this.trafficPilot.stop();
      this.pilotEnabled = false;
      this.pilotState = '未连接';
      this.stopSimLoop();
    }
    this.pilotFileEnabled = this.pilotFile.start(uri, (text: string, active: boolean) => {
      this.pilotFileState = text;
      if (!active) {
        this.pilotFileEnabled = false;
        this.cancelFilePump();
        this.releasePilotAccess(true);
        this.pilotFileMemory = '可重新选择原文件或更换文件';
        this.refreshNavigationLight();
        this.relaying = this.connected && (this.navActive || this.cruiseActive);
        this.publishLiveCruise();
        this.syncBackgroundTask();
      } else {
        this.refreshNavigationLight();
      }
    }, () => this.ble.getCompletedNoResponseFrames(), () => {
      this.refreshNavigationLight();
      const ack: PilotRouteSyncAck | null = this.pilotFile.getRouteSyncAck();
      this.pilotRouteAck = ack === null ? '' :
        (ack.ok && ack.pts >= 2 ? ('桥接已注入高德路线 · ' + ack.pts + ' 点 (rev ' + ack.rev + ')') :
          (ack.ok ? ('桥接已清空旧路线 (rev ' + ack.rev + ')') : ('桥接路线注入未生效 (rev ' + ack.rev + ')')));
      if (this.canRelayPilotFile()) this.publishLiveCruise();
    }, () => reactivatePilotFile(uri));
    this.refreshNavigationLight();
    if (this.pilotFileEnabled) {
      if (userAction) this.allowBackgroundOnUserAction();
      this.filePumpTimer = setInterval(() => {
        if (this.liveTimer === -1 && this.canRelayPilotFile()) {
          const now: number = monotonicMs();
          const remain: number = this.pilotFile.remainingLeaseMs(now);
          if (remain > 0 && remain <= 2500) {
            this.pilotFile.nudge();
          } else if (remain === 0) {
            this.pilotFile.nudgeIfIdle(now, 900);
          }
          this.publishLiveCruise();
        }
      }, 800);
      this.relaying = this.connected && (this.navActive || this.cruiseActive || this.canRelayPilotFile());
      if (this.canRelayPilotFile()) this.publishLiveCruise();
    }
    await this.syncBackgroundTask();
  }

  private async restorePilotFile(userAction: boolean): Promise<void> {
    if (!this.pageActive || this.pilotFilePicking || this.pilotFileEnabled || (!userAction && this.pilotEnabled)) return;
    const session = ++this.filePickerSession;
    this.pilotFilePicking = true;
    try {
      const saved = await resumePilotFile(getContext(this) as common.UIAbilityContext, userAction);
      if (!this.pageActive || this.filePickerSession !== session) return;
      this.pilotFileSaved = saved.uri.length > 0;
      if (saved.access === PilotFileAccess.READY) {
        this.pilotFileMemory = '已恢复上次选择的灯态文件';
        await this.startBoundPilotFile(saved.uri, userAction);
      } else if (saved.access === PilotFileAccess.PAUSED) {
        this.pilotFileState = '已关闭红绿灯领航';
        this.pilotFileMemory = '已记住所选文件，打开开关即可恢复';
      } else if (saved.access === PilotFileAccess.RESELECT) {
        this.pilotFileSaved = false;
        this.pilotFileState = '原文件读取授权不可用，请重新选择';
        this.pilotFileMemory = '';
      } else {
        this.pilotFileState = '未选择共享文件';
        this.pilotFileMemory = '';
      }
    } catch (_) {
      if (this.pageActive && this.filePickerSession === session) {
        this.pilotFileState = '无法恢复灯态文件，请重新选择';
      }
    } finally {
      if (this.filePickerSession === session) this.pilotFilePicking = false;
    }
  }

  private async choosePilotFile(): Promise<void> {
    if (this.pilotFilePicking || !this.pageActive || this.changingMode) return;
    this.pilotFilePicking = true;
    const session = ++this.filePickerSession;
    try {
      const ctx = getContext(this) as common.UIAbilityContext;
      const options = new picker.DocumentSelectOptions();
      options.maxSelectNumber = 1;
      options.fileSuffixFilters = ['灯态文件|.json'];
      const choices = await new picker.DocumentViewPicker(ctx).select(options);
      if (!this.pageActive || this.filePickerSession !== session || choices.length !== 1) return;
      if (!isLocalPilotDocument(choices[0])) {
        this.pilotFileMemory = '请选择本机的共享灯态 JSON 文件';
        return;
      }
      let saved: SavedPilotFile;
      try {
        saved = await rememberPilotFile(ctx, choices[0]);
      } catch (_) {
        saved = { uri: choices[0], access: PilotFileAccess.SESSION_ONLY };
      }
      if (!this.pageActive || this.filePickerSession !== session) return;
      this.pilotFileSaved = saved.access === PilotFileAccess.READY;
      this.pilotFileMemory = this.pilotFileSaved ? '已记住此文件，下次启动自动读取' :
        '本次使用临时授权，下次启动需重新选择';
      await this.startBoundPilotFile(saved.uri, true);
    } catch (_) {
      if (this.pageActive && this.filePickerSession === session && !this.pilotFileEnabled) {
        this.pilotFileState = '未授权共享文件，请重新选择';
      }
    } finally {
      if (this.filePickerSession === session) this.pilotFilePicking = false;
    }
  }

  private async restorePilotRouteFile(userAction: boolean): Promise<void> {
    if (!this.pageActive || this.pilotRoutePicking || this.pilotRouteBound) return;
    const session = ++this.routePickerSession;
    this.pilotRoutePicking = true;
    try {
      const saved = await resumePilotRouteFile(getContext(this) as common.UIAbilityContext, userAction);
      if (!this.pageActive || this.routePickerSession !== session) return;
      this.pilotRouteSaved = saved.uri.length > 0;
      if (saved.access === PilotFileAccess.READY) {
        this.bindPilotRouteUri(saved.uri);
      } else if (saved.access === PilotFileAccess.RESELECT) {
        this.pilotRouteSaved = false;
        this.pilotRouteBound = false;
        this.pilotRouteState = '路线文件写入授权不可用，请重新选择 Navigation-route.json';
      }
    } catch (_) {
      if (this.pageActive && this.routePickerSession === session) {
        this.pilotRouteState = '无法恢复路线同步文件，可重新选择';
      }
    } finally {
      if (this.routePickerSession === session) this.pilotRoutePicking = false;
    }
  }

  private bindPilotRouteUri(uri: string): void {
    this.pilotRouteBound = this.pilotRouteSync.bind(uri, (text: string, bound: boolean) => {
      if (!this.pageActive) return;
      this.pilotRouteState = text;
      this.pilotRouteBound = bound;
    }, () => reactivatePilotRouteFile(uri));
  }

  private async choosePilotRouteFile(): Promise<void> {
    if (this.pilotRoutePicking || !this.pageActive || this.changingMode) return;
    this.pilotRoutePicking = true;
    const session = ++this.routePickerSession;
    try {
      const ctx = getContext(this) as common.UIAbilityContext;
      const options = new picker.DocumentSelectOptions();
      options.maxSelectNumber = 1;
      options.fileSuffixFilters = ['高德路线同步文件|.json'];
      const choices = await new picker.DocumentViewPicker(ctx).select(options);
      if (!this.pageActive || this.routePickerSession !== session || choices.length !== 1) return;
      if (!isLocalPilotDocument(choices[0])) {
        this.pilotRouteState = '请选择 Download/Navigation/Navigation-route.json';
        return;
      }
      let saved: SavedPilotFile;
      try {
        saved = await rememberPilotRouteFile(ctx, choices[0]);
      } catch (_) {
        saved = { uri: choices[0], access: PilotFileAccess.SESSION_ONLY };
      }
      if (!this.pageActive || this.routePickerSession !== session) return;
      this.pilotRouteSaved = saved.access === PilotFileAccess.READY;
      this.bindPilotRouteUri(saved.uri);
    } catch (_) {
      if (this.pageActive && this.routePickerSession === session && !this.pilotRouteBound) {
        this.pilotRouteState = '未授权路线同步文件，请重试';
      }
    } finally {
      if (this.routePickerSession === session) this.pilotRoutePicking = false;
    }
  }

  private async startTestRoute(simulate: boolean): Promise<void> {
    if (this.changingMode || this.sdk === null || !this.pageActive) {
      return;
    }
    this.changingMode = true;
    try {
      this.allowBackgroundOnUserAction();
      this.preparingSimulation = simulate;
      this.stopSimLoop();
      this.endLiveTracking();
      this.sdk.stop();
      if (simulate) {
        this.ble.clearCruise();
        this.ble.pushCruise(new CruiseTelemetry());
        await this.syncBackgroundTask();
        if (!this.pageActive) return;
        this.sdk.testRouteEmulator();
      } else {
        this.sdk.testRoute();
      }
    } finally {
      this.preparingSimulation = false;
      await this.syncBackgroundTask();
      this.changingMode = false;
    }
  }

  private sendDemoFrame(): void {
    if (this.liveTimer !== -1 || this.changingMode || this.pilotFileEnabled) {
      return;
    }
    const m = new NaviModel();
    m.navActive = true;
    m.amapConnected = true;
    m.road = '环莞快速路';
    m.nextRoad = '南环立交桥';
    m.remainMeters = 42974;
    m.totalMeters = 52000;
    m.trafficBar = '111111222233334422111111';
    m.remainSeconds = 2865;
    m.eta = etaFrom(m.remainSeconds);
    m.speed = 52;
    m.nextMeters = 1103;
    m.act = 5;
    m.speedLimit = 60;
    m.camCount = 0;
    m.camDist = -1;
    m.laneArrows = [0, 1, 1, 0];
    m.laneOpt = [0, 1, 1, 0];
    m.laneRecDir = [0, 1, 0, 0];
    m.laneCur = 1;
    this.ble.push(m);
    this.syncNavTextBitmaps(m.road, m.nextRoad, true);
    this.frameCount++;
    this.lastJson = buildSnapshot(m);
  }

  private startSimLoop(): void {
    if (this.simTimer !== -1 || this.liveTimer !== -1 || this.changingMode || this.pilotFileEnabled) {
      return;
    }
    this.simTimer = setInterval(() => this.sendDemoFrame(), 1000);
    this.refreshNavigationLight();
  }

  private stopSimLoop(): void {
    if (this.simTimer !== -1) {
      clearInterval(this.simTimer);
      this.simTimer = -1;
      this.refreshNavigationLight();
    }
  }

  @Builder
  statusLine(label: string, value: string, color: string) {
    Row() {
      Text(label).fontSize(13).fontColor('#94A3B8').width(80)
      Text(value).fontSize(13).fontColor(color).layoutWeight(1)
    }.width('100%').margin({ top: 3 })
  }

  @Builder
  signalPanel() {
    Column({ space: 6 }) {
      Row({ space: 10 }) {
        Column({ space: 2 }) {
          Text('红绿灯领航').fontSize(17).fontWeight(FontWeight.Medium).fontColor('#E2E8F0').width('100%')
          Text(this.isPilotBridgeOn() ? '已开启 · 实时读取并转发到 HUD' : '已关闭 · 停止读取并清零 HUD 显示')
            .fontSize(12).fontColor(this.isPilotBridgeOn() ? '#3DDC84' : '#94A3B8').width('100%')
        }.layoutWeight(1)
        Toggle({ type: ToggleType.Switch, isOn: this.pilotFileEnabled || this.pilotEnabled })
          .selectedColor('#22C55E')
          .switchPointColor('#FFFFFF')
          .enabled(!this.pilotFilePicking && !this.changingMode)
          .onChange((isOn: boolean) => {
            if (isOn !== this.isPilotBridgeOn()) {
              this.setPilotBridgeEnabled(isOn);
            }
          })
      }
      .width('100%').padding(12).borderRadius(12).backgroundColor('#0B1B45')
      .alignItems(VerticalAlign.Center)
      Text('在红绿灯领航开启“写入卓易通下载目录”，然后选择同一份灯态文件。')
        .fontSize(13).fontColor('#94A3B8').width('100%')
      Text(this.pilotFileState).fontSize(13)
        .fontColor(this.pilotFileState.includes('已停止写入') ? '#FBBF24' :
          (this.pilotFileState.includes('数据有效') ? '#3DDC84' : '#93C5FD')).width('100%')
      if (this.pilotFileMemory.length > 0) {
        Text(this.pilotFileMemory).fontSize(13).fontColor('#B7C9DA').width('100%')
      }
      Button(this.pilotFileSaved || this.pilotFileEnabled ? '更换灯态文件' : '选择共享灯态文件')
        .fontSize(14).backgroundColor(this.pilotFileSaved || this.pilotFileEnabled ? '#334967' : '#2563EB')
        .enabled(!this.pilotFilePicking && !this.changingMode)
        .width('100%').constraintSize({ minHeight: 44 })
        .onClick(() => this.choosePilotFile())
      Column({ space: 6 }) {
        Text('高德路线预判同步（桥接 v8）').fontSize(14).fontWeight(FontWeight.Medium).fontColor('#E2E8F0').width('100%')
        Text('选择 Download/Navigation/Navigation-route.json 后，导航规划与偏航重算路线会自动同步给红绿灯领航提前预判前方及转弯后红绿灯。')
          .fontSize(12).fontColor('#94A3B8').width('100%')
        Text(this.pilotRouteState).fontSize(12)
          .fontColor(this.pilotRouteBound ? '#3DDC84' : '#93C5FD').width('100%')
        if (this.pilotRouteAck.length > 0) {
          Text(this.pilotRouteAck).fontSize(12).fontColor('#3DDC84').width('100%')
        }
        Button(this.pilotRouteSaved || this.pilotRouteBound ? '更换路线同步文件' : '选择路线同步文件 (Navigation-route.json)')
          .fontSize(13).backgroundColor(this.pilotRouteSaved || this.pilotRouteBound ? '#334967' : '#0EA5E9')
          .enabled(!this.pilotRoutePicking && !this.changingMode)
          .width('100%').constraintSize({ minHeight: 40 })
          .onClick(() => this.choosePilotRouteFile())
      }.width('100%').padding(10).borderRadius(10).backgroundColor('#0B1B45')
      Text('配对码桥接 · ' + this.pilotState)
        .fontSize(13).fontColor('#94A3B8').width('100%')
      TextInput({ text: this.pilotPairCode, placeholder: '红绿灯领航的本机配对码' })
        .type(InputType.Password).maxLength(64).enabled(!this.pilotEnabled)
        .width('100%').constraintSize({ minHeight: 44 }).fontSize(14)
        .backgroundColor('#0B1B45').fontColor('#E2E8F0').placeholderColor('#9CAAC3')
        .onChange((v: string) => { this.pilotPairCode = v; })
      Select(PILOT_DIRECTION_OPTIONS)
        .width('100%').selected(this.pilotDirection).value(PILOT_DIRECTIONS[this.pilotDirection])
        .onSelect((index: number) => {
          this.pilotDirection = index;
          this.refreshNavigationLight();
          if (this.liveTimer !== -1 || this.canRelayPilotFile() || this.canRelayPilotHttp()) { this.publishLiveCruise(); }
        })
      Button(this.pilotEnabled ? '断开桥接' : '连接桥接')
        .enabled(!this.pilotFilePicking && !this.changingMode)
        .width('100%').constraintSize({ minHeight: 44 })
        .onClick(() => this.togglePilotConnection())
      Column({ space: 4 }) {
        Text('锁屏读秒保活').fontSize(14).fontWeight(FontWeight.Medium).fontColor('#E2E8F0').width('100%')
        this.statusLine('后台保活', this.backgroundStatus,
          this.backgroundStatus.includes('运行中') ? '#3DDC84' : '#FDE68A')
        this.statusLine('文件续权', this.pilotFileEnabled ?
          (this.pilotFileSaved ? '持久授权（锁屏可自动续读）' : '临时授权（建议重选以支持锁屏）') : '未启用文件桥接',
          this.pilotFileEnabled && this.pilotFileSaved ? '#3DDC84' : '#94A3B8')
        if (this.backgroundCancelled) {
          Button('恢复锁屏后台保活').width('100%').height(36).fontSize(13).backgroundColor('#2563EB')
            .onClick(() => {
              this.allowBackgroundOnUserAction();
              this.syncBackgroundTask();
            })
        }
        Text('锁屏持续显示读秒需同时保持：① 已连接 ESP32 且本应用蓝牙/定位长时任务运行；② 鸿蒙设置中「卓易通」应用启动管理设为手动管理（允许后台活动），避免息屏冻结容器；③ 卓易通内「红绿灯领航」已开启不受电池优化限制与后台定位。')
          .fontSize(12).fontColor('#94A3B8').width('100%')
      }.width('100%').padding(10).margin({ top: 4 }).borderRadius(10).backgroundColor('#0B1B45')
    }
    .width('100%').padding(16).borderRadius(16).backgroundColor('#13234A')
  }

  @Builder
  statusPanel() {
    Column({ space: 2 }) {
      Row() {
        Text('运行状态').fontSize(15).fontColor('#E2E8F0').layoutWeight(1)
        Circle({ width: 9, height: 9 }).fill(this.relaying ? '#3DDC84' : '#EF4444')
      }.width('100%')
      this.statusLine('导航数据', this.sdkStatus, '#93C5FD')
      this.statusLine('导航中', this.navActive ? '是' : '否', this.navActive ? '#3DDC84' : '#94A3B8')
      this.statusLine('ESP32', this.bleText, this.connected ? '#3DDC84' : '#F87171')
      this.statusLine('转发', this.relaying ? '实时转发中' : '未转发', this.relaying ? '#3DDC84' : '#94A3B8')
      this.statusLine('实时车速', this.cruiseSpeedSource.length > 0 ?
        this.cruiseSpeed + ' · ' + this.cruiseSpeedSource : this.cruiseSpeed, '#E2E8F0')
      this.statusLine('路段限速', this.cruiseLimit, '#E2E8F0')
      Row() {
        Text('后台运行').fontSize(13).fontColor('#94A3B8').width(80)
        Text(this.backgroundStatus).fontSize(13).fontColor('#FDE68A').layoutWeight(1)
      }.width('100%').margin({ top: 3 })
      if (this.backgroundCancelled) {
        Button('恢复后台运行').height(34).fontSize(13)
          .onClick(() => {
            if (this.desiredBackgroundMode() > 0) {
              this.allowBackgroundOnUserAction();
              this.syncBackgroundTask();
            }
          })
      }
      if (this.backgroundPermissionStatus.length > 0) {
        Text(this.backgroundPermissionStatus).fontSize(12).fontColor('#FDE68A').width('100%')
      }
      Button('后台定位设置').height(34).fontSize(13)
        .enabled(!this.changingMode)
        .onClick(() => this.openBackgroundLocation())
    }
    .width('100%').padding(16).borderRadius(16).backgroundColor('#13234A')
  }

  private refreshAmapKeyState(ctx: common.UIAbilityContext): void {
    const saved: string = loadSavedAmapKey(ctx);
    const effective: string = loadEffectiveAmapKey(ctx);
    this.amapKeyFromUser = saved.length > 0;
    this.amapKeyActive = effective;
    if (saved.length > 0 && this.amapKeyInput.trim().length === 0) {
      this.amapKeyInput = saved;
    }
  }

  private copyAppIdToClipboard(): void {
    const appId: string = this.appIdText.trim();
    if (appId.length === 0) {
      this.amapKeyFeedback = '暂未读取到应用 AppID，请检查签名配置';
      return;
    }
    try {
      const data: pasteboard.PasteData = pasteboard.createData(pasteboard.MIMETYPE_TEXT_PLAIN, appId);
      pasteboard.getSystemPasteboard().setDataSync(data);
      this.amapKeyFeedback = '已复制 AppID，可前往高德开放平台申请 HarmonyOS Key';
    } catch (_) {
      this.amapKeyFeedback = '复制失败，请长按手动选择 AppID';
    }
  }

  private saveAmapKeySetting(): void {
    if (this.changingMode || this.navActive || this.cruiseActive || this.routeMode !== 'idle') {
      this.amapKeyFeedback = '请先停止当前导航或巡航，再修改高德 Key';
      return;
    }
    const cleaned: string = normalizeAmapKey(this.amapKeyInput);
    if (!isValidAmapKey(cleaned)) {
      this.amapKeyFeedback = 'Key 格式无效：请输入高德开放平台申请的 32 位 HarmonyOS Key（16~64 位字母数字）';
      return;
    }
    try {
      const ctx = getContext(this) as common.UIAbilityContext;
      const hadKeyBefore: boolean = this.amapKeyActive.length > 0;
      const saved: boolean = saveUserAmapKey(ctx, cleaned);
      if (!saved) {
        this.amapKeyFeedback = '保存失败，请检查 Key 格式';
        return;
      }
      this.amapKeyInput = cleaned;
      this.amapKeyActive = cleaned;
      this.amapKeyFromUser = true;
      this.sdk?.reapplyApiKey(cleaned);
      this.amapKeyVersion++;
      this.refreshSearchOrigin();
      this.amapKeyFeedback = hadKeyBefore ?
        '已保存新 Key（搜索与导航立即生效；若底图未刷新请重启应用）' :
        '高德 Key 已保存并立即生效，可切回「导航」页使用';
    } catch (_) {
      this.amapKeyFeedback = '保存高德 Key 失败，请重试';
    }
  }

  private clearAmapKeySetting(): void {
    if (this.changingMode || this.navActive || this.cruiseActive || this.routeMode !== 'idle') {
      this.amapKeyFeedback = '请先停止当前导航或巡航，再清除高德 Key';
      return;
    }
    try {
      const ctx = getContext(this) as common.UIAbilityContext;
      const effective: string = clearUserAmapKey(ctx);
      this.amapKeyInput = '';
      this.amapKeyFromUser = false;
      this.amapKeyActive = effective;
      this.sdk?.reapplyApiKey(effective);
      this.amapKeyVersion++;
      this.amapKeyFeedback = effective.length > 0 ?
        '已清除手动 Key，已恢复使用内置默认 Key' :
        '已清除手动 Key，需重新填写后使用地图与导航';
    } catch (_) {
      this.amapKeyFeedback = '清除高德 Key 失败，请重试';
    }
  }

  @Builder
  devicePanel() {
    Column({ space: 12 }) {
      Column({ space: 6 }) {
        Text('ESP32').fontSize(15).fontColor('#E2E8F0').width('100%')
        Button(this.scanning ? '停止扫描' : (this.connected ? '断开连接' : (this.bleActive ? '停止重连' : '扫描设备')))
          .width('100%').height(40)
          .backgroundColor(this.connected || this.bleActive ? '#B91C1C' : '#2563EB')
          .onClick(() => this.onEsp32Button())

        if (this.scanning) {
          Text('搜索 NaviRelay-185 …').fontSize(12).fontColor('#FDE68A')
        } else if (this.connected) {
          Text('已连接').fontSize(12).fontColor('#3DDC84')
        } else if (this.bleActive) {
          Text(this.bleText).fontSize(12).fontColor('#FDE68A')
        } else {
          Text('未连接').fontSize(12).fontColor('#94A3B8')
        }

        ForEach(this.devices, (item: BleDeviceItem) => {
          Row() {
            Text(item.name.length > 0 ? item.name : item.deviceId)
              .fontSize(12).fontColor('#E2E8F0').layoutWeight(1)
            Text(item.rssi + ' dBm').fontSize(11).fontColor('#94A3B8')
          }
          .width('100%').padding(8).borderRadius(6).backgroundColor('#0B1B45')
          .onClick(() => {
            this.allowBackgroundOnUserAction();
            this.ble.connectTo(item.deviceId);
            this.scanning = false;
            this.bleActive = this.ble.isActive();
          })
        }, (item: BleDeviceItem) => item.deviceId)
      }
      .width('100%').padding(16).borderRadius(16).backgroundColor('#13234A')

      Column({ space: 8 }) {
        Row({ space: 8 }) {
          Text('高德 API Key').fontSize(15).fontWeight(FontWeight.Medium).fontColor('#E2E8F0').layoutWeight(1)
          Text(this.amapKeyActive.length > 0 ?
            (this.amapKeyFromUser ? '手动 · ' : '默认 · ') + maskAmapKey(this.amapKeyActive) : '未配置')
            .fontSize(12)
            .fontColor(this.amapKeyActive.length > 0 ? '#6EE7B7' : '#FDE68A')
            .padding({ left: 8, right: 8, top: 3, bottom: 3 })
            .borderRadius(999)
            .backgroundColor(this.amapKeyActive.length > 0 ? '#133829' : '#3A2B14')
        }.width('100%')

        Text('在「高德开放平台 → 应用管理 → 添加 Key（HarmonyOS）」填入下方 AppID 后获取 32 位 Key，粘贴到此处保存即可使用。')
          .fontSize(12).fontColor('#94A3B8').width('100%')

        if (this.appIdText.length > 0) {
          Row({ space: 8 }) {
            Column({ space: 2 }) {
              Text('本机 AppID（申请高德 Key 时填写）').fontSize(11).fontColor('#94A3B8').width('100%')
              Text(this.appIdText)
                .fontSize(11).fontColor('#CBD5E1').width('100%')
                .maxLines(2).textOverflow({ overflow: TextOverflow.Ellipsis })
                .copyOption(CopyOptions.LocalDevice)
            }.layoutWeight(1)
            Button('复制 AppID').height(32).fontSize(12).backgroundColor('#1E3A5F')
              .onClick(() => this.copyAppIdToClipboard())
          }.width('100%').padding(10).borderRadius(10).backgroundColor('#0B1B45')
        }

        TextInput({ placeholder: '输入或粘贴高德 HarmonyOS API Key', text: this.amapKeyInput })
          .width('100%').height(42).fontSize(13)
          .fontColor('#F8FAFC').placeholderColor('#64748B')
          .backgroundColor('#0B1B45').borderRadius(10)
          .onChange((value: string) => {
            this.amapKeyInput = value;
          })

        Row({ space: 8 }) {
          Button('保存并应用').layoutWeight(1).height(38).fontSize(14).backgroundColor('#15803D')
            .enabled(!this.changingMode).onClick(() => this.saveAmapKeySetting())
          if (this.amapKeyFromUser) {
            Button('清除 Key').height(38).fontSize(13).backgroundColor('#7F3845')
              .enabled(!this.changingMode).onClick(() => this.clearAmapKeySetting())
          }
        }.width('100%')

        if (this.amapKeyFeedback.length > 0) {
          Text(this.amapKeyFeedback).fontSize(12).fontColor('#FDE68A').width('100%')
        }
      }
      .width('100%').padding(16).borderRadius(16).backgroundColor('#13234A')
    }.width('100%')
  }

  @Builder
  testPanel() {
    Column({ space: 6 }) {
      Row() {
        Text('测试模式').fontSize(15).fontColor('#E2E8F0').layoutWeight(1)
        Text('帧 ' + this.frameCount).fontSize(11).fontColor('#64748B')
      }.width('100%')
      Row({ space: 8 }) {
        Button('发送演示帧').layoutWeight(1).height(36)
          .backgroundColor('#7C3AED')
          .onClick(() => this.sendDemoFrame())
        Button(this.simTimer === -1 ? '连续发送' : '停止发送').layoutWeight(1).height(36)
          .backgroundColor('#6D28D9')
          .onClick(() => {
            if (this.simTimer === -1) {
              this.startSimLoop();
            } else {
              this.stopSimLoop();
            }
          })
      }
      Row({ space: 8 }) {
        Button(this.sdk?.isSimulation() ? '停止模拟' : '固定路线演示').layoutWeight(1).constraintSize({ minHeight: 44 })
          .enabled(!this.changingMode).onClick(() => {
            if (this.sdk?.isSimulation()) { this.stopNavi(); }
            else { this.startTestRoute(true); }
          })
        Button('测试算路').layoutWeight(1).constraintSize({ minHeight: 44 })
          .enabled(!this.changingMode).onClick(() => this.startTestRoute(false))
      }.width('100%')
      Text(this.sdkStatus).fontSize(14).fontColor('#BDCCE0').width('100%')
      if (this.lastJson.length > 0) {
        Text(this.lastJson).fontSize(9).fontColor('#A7F3D0').width('100%').maxLines(6)
      }
    }
    .width('100%').padding(16).borderRadius(16).backgroundColor('#13234A')
  }

  private pilotDirectionSymbol(): string {
    const dir: number = this.pilotDirection === 0 ? this.navigationLightDir : this.pilotDirection;
    switch (dir) {
      case 1: return '↰';
      case 2: return '↑';
      case 3: return '↱';
      case 4: return '↺';
      default: return '●';
    }
  }

  private pilotDirectionLabel(): string {
    if (this.pilotDirection === 0) {
      if (this.navigationLightSeconds >= 0 && this.navigationLightDir >= 1 && this.navigationLightDir <= 4) {
        return '自动·' + PILOT_DIRECTIONS[this.navigationLightDir];
      }
      return '自动匹配';
    }
    return PILOT_DIRECTIONS[this.pilotDirection];
  }

  private navEffectiveSpeedLimitText(): string {
    if (this.mapSpeedLimit > 0) return this.mapSpeedLimit.toString();
    if (this.routeMode === 'navigation' && this.cruiseLimit !== '--') {
      return this.cruiseLimit.replace(' km/h', '');
    }
    if (this.routeMode === 'navigation') {
      return '40';
    }
    return '—';
  }

  private navSpeedLimitLabel(): string {
    if (this.mapSpeedLimit <= 0 && this.routeMode === 'navigation') {
      if (this.cruiseLimit !== '--' && !this.cruiseLimitDefault) {
        return '路段限速(领航)';
      }
      return '默认限速';
    }
    return '路段限速';
  }

  @Builder
  navigationLightCard() {
    Row({ space: 10 }) {
      Row({ space: 12 }) {
        Stack({ alignContent: Alignment.Center }) {
          Circle({ width: 28, height: 28 }).fill(this.navigationLightColor)
          Text(this.navigationLightSeconds >= 0 ? this.pilotDirectionSymbol() : '•')
            .fontSize(15).fontWeight(FontWeight.Bold).fontColor('#06101B')
        }.width(28).height(28)
        Column({ space: 3 }) {
          Text('红绿灯领航').width('100%').fontSize(15).fontWeight(FontWeight.Medium).fontColor('#F1F5F9')
          Text(this.pilotDirectionLabel() + ' · ' + this.navigationLightText)
            .width('100%').fontSize(13).fontWeight(FontWeight.Medium).fontColor(this.navigationLightColor)
        }.layoutWeight(1)
        if (this.navigationLightSeconds > 0) {
          Text(this.navigationLightSeconds + ' 秒').fontSize(34).fontWeight(FontWeight.Bold)
            .fontColor(this.navigationLightColor).maxLines(1)
        } else if (this.navigationLightSeconds === 0) {
          Text(this.navigationLightText.startsWith('红灯') ? '等待' :
            (this.navigationLightText.startsWith('绿灯') ? '通行' : '注意'))
            .fontSize(24).fontWeight(FontWeight.Bold).fontColor(this.navigationLightColor).maxLines(1)
        }
      }
      .layoutWeight(1).alignItems(VerticalAlign.Center)
      .onClick(() => { this.activeMenu = 1; })
      Toggle({ type: ToggleType.Switch, isOn: this.pilotFileEnabled || this.pilotEnabled })
        .selectedColor('#22C55E')
        .switchPointColor('#FFFFFF')
        .enabled(!this.pilotFilePicking && !this.changingMode)
        .onChange((isOn: boolean) => {
          if (isOn !== this.isPilotBridgeOn()) {
            this.setPilotBridgeEnabled(isOn);
          }
        })
    }
    .width('100%').constraintSize({ minHeight: 68 }).padding({ left: 14, right: 12, top: 8, bottom: 8 })
    .borderRadius(12).backgroundColor('#0D2038').alignItems(VerticalAlign.Center)
  }

  @Builder
  destinationPicker() {
    Column() {
      Row({ space: 6 }) {
        SymbolGlyph($r('sys.symbol.magnifyingglass')).fontSize(21).fontColor(['#9CBFFF'])
        if (this.routeMode === 'navigation' || this.routeMode === 'simulation') {
          Text(this.selectedPlace?.name ?? this.destText).layoutWeight(1).height(44).fontSize(16)
            .fontColor('#F1F5F9').maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
        } else {
          TextInput({ text: this.destText, placeholder: '搜索目的地' })
            .id('navigation-destination').layoutWeight(1).height(44).fontSize(16)
            .backgroundColor('#102139').fontColor('#F1F5F9').placeholderColor('#B4C5DB')
            .enabled(!this.changingMode)
            .enterKeyType(EnterKeyType.Search).onFocus(() => this.openPlaceSearch())
            .onClick(() => this.openPlaceSearch()).onChange((v: string) => this.editDestination(v))
            .onSubmit(() => this.searchPlaces())
        }
        if (this.destinationPickerOpen) {
          Button('收起').fontSize(14).height(36).backgroundColor('#2A405D')
            .onClick(() => this.closePlaceSearch())
        }
      }.width('100%').padding({ left: 12, right: 6, top: 3, bottom: 3 })
      if (this.destinationPickerOpen) {
        Scroll() {
          Column({ space: 4 }) {
            Row({ space: 6 }) {
              TextInput({ text: this.searchCity, placeholder: '城市（选填）' })
                .layoutWeight(1).height(40).fontSize(14)
                .backgroundColor('#172E4A').fontColor('#F1F5F9').placeholderColor('#B4C5DB')
                .enterKeyType(EnterKeyType.Search).onChange((v: string) => this.editCity(v)).onSubmit(() => this.searchPlaces())
              Button(this.searching ? '搜索中…' : '搜索目的地').height(40).fontSize(14).backgroundColor('#2563EB')
                .enabled(!this.searching && !this.changingMode && this.destText.trim().length > 0)
                .onClick(() => this.searchPlaces())
            }.width('100%')
            if (this.searchMessage.length > 0) {
              Text(this.searchMessage).fontSize(13).fontColor('#CAD8EC').width('100%')
            }
            if (this.offerSystemSearch) {
              Button('用系统地址继续搜索').width('100%').height(40)
                .backgroundColor('#334967').enabled(!this.searching && !this.changingMode)
                .onClick(() => this.searchPlaces(true))
            }
            if (this.showingRecentDestinations()) {
              Text('最近导航').width('100%').fontSize(13).fontColor('#B8CAE0')
                .padding({ left: 10, top: 5, bottom: 3 })
            }
            ForEach(this.showingRecentDestinations() ? this.recentDestinations : this.searchResults, (place: DestinationCandidate, index: number) => {
              Row({ space: 8 }) {
                Column({ space: 2 }) {
                  Text(place.name).width('100%').fontSize(15).fontWeight(FontWeight.Medium).fontColor('#F1F5F9')
                    .maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
                  if (place.address.length > 0) {
                    Text(place.address).width('100%').fontSize(12).fontColor('#B8CAE0')
                      .maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
                  }
                }.layoutWeight(1)
                if (this.placeDistanceText(place).length > 0) {
                  Text(this.placeDistanceText(place))
                    .fontSize(12).fontWeight(FontWeight.Medium).fontColor('#7DD3FC').maxLines(1)
                    .padding({ left: 7, right: 7, top: 3, bottom: 3 })
                    .borderRadius(999).backgroundColor('#102642')
                }
              }.id((this.showingRecentDestinations() ? 'recent-destination-' : 'destination-candidate-') + index)
                .width('100%').constraintSize({ minHeight: 44 })
                .alignItems(VerticalAlign.Center).padding({ left: 10, right: 10, top: 5, bottom: 5 })
                .borderRadius(8).backgroundColor('#1B304B').onClick(() => this.choosePlace(place))
            }, (place: DestinationCandidate): string => place.id.length > 0 ? place.id :
              place.name + '|' + place.latitude + '|' + place.longitude)
          }.width('100%').padding({ left: 8, right: 8, bottom: 8 })
        }.width('100%').constraintSize({ maxHeight: Math.max(80, this.navigationHeight - 100) })
          .align(Alignment.Top).scrollBar(BarState.Auto)
      }
    }.width(this.navigationWide ? '52%' : '96%').borderRadius(13).backgroundColor('#102139')
  }

  @Builder
  routePreviewPanel() {
    if (this.selectedPlace !== null && this.routeMode !== 'navigation' && this.routeMode !== 'simulation') {
      Column({ space: 6 }) {
        Row({ space: 6 }) {
          Text(this.selectedPlace.name)
            .fontSize(14).fontWeight(FontWeight.Bold).fontColor('#F8FAFC')
            .layoutWeight(1).maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
          if (this.placeDistanceText(this.selectedPlace).length > 0) {
            Text('距 ' + this.placeDistanceText(this.selectedPlace))
              .fontSize(11).fontColor('#93C5FD').maxLines(1)
          }
          Button('重算').height(26).fontSize(11).backgroundColor('#1E3A5F').fontColor('#E2E8F0')
            .padding({ left: 8, right: 8 })
            .enabled(!this.changingMode)
            .onClick(() => {
              if (this.selectedPlace !== null) this.triggerDestinationPreview(this.selectedPlace);
            })
          Button('清除').height(26).fontSize(11).backgroundColor('#334155').fontColor('#CBD5E1')
            .padding({ left: 8, right: 8 })
            .enabled(!this.changingMode)
            .onClick(() => this.clearSelectedPlace())
        }.width('100%').alignItems(VerticalAlign.Center)

        if (this.routePreviewStatus === 'loading') {
          Text(this.routePreviewMessage.length > 0 ? this.routePreviewMessage : '正在规划候选路线与实时路况…')
            .width('100%').fontSize(12).fontColor('#93C5FD')
        } else if (this.routePreviewStatus === 'error') {
          Row({ space: 8 }) {
            Text(this.routePreviewMessage.length > 0 ? this.routePreviewMessage : '路线规划失败，请重试')
              .layoutWeight(1).fontSize(12).fontColor('#FCA5A5')
              .maxLines(2).textOverflow({ overflow: TextOverflow.Ellipsis })
            Button('重新算路').height(30).fontSize(12).backgroundColor('#2563EB')
              .enabled(!this.changingMode)
              .onClick(() => {
                if (this.selectedPlace !== null) this.triggerDestinationPreview(this.selectedPlace);
              })
          }.width('100%').alignItems(VerticalAlign.Center)
        } else if (this.routePreviewStatus === 'ready' && this.routePreviewCandidates.length > 0) {
          Row({ space: 6 }) {
            ForEach(this.routePreviewCandidates, (route: RouteCandidateInfo, index: number) => {
              Column({ space: 3 }) {
                Text(route.label)
                  .width('100%').fontSize(11).fontWeight(FontWeight.Medium)
                  .fontColor(this.routePreviewSelected === index ? '#7DD3FC' : '#94A3B8')
                  .maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
                Text(route.durationText)
                  .width('100%').fontSize(16).fontWeight(FontWeight.Bold)
                  .fontColor(this.routePreviewSelected === index ? '#FFFFFF' : '#E2E8F0')
                  .maxLines(1)
                Text(route.distanceText)
                  .width('100%').fontSize(12).fontColor('#CBD5E1').maxLines(1)
                Text(route.traffic.label)
                  .width('100%').fontSize(11).fontWeight(FontWeight.Medium)
                  .fontColor(route.traffic.color)
                  .maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
                if (route.traffic.slices.length > 0) {
                  Row() {
                    ForEach(route.traffic.slices, (slice: RouteTrafficSlice, sliceIdx: number) => {
                      Row()
                        .height(5)
                        .layoutWeight(Math.max(1, Math.round(slice.ratio * 100)))
                        .backgroundColor(trafficStatusColorHex(slice.status))
                    }, (slice: RouteTrafficSlice, sliceIdx: number): string =>
                      route.routeId + '-' + sliceIdx + '-' + slice.status + '-' + slice.lengthMeters)
                  }.width('100%').height(5).borderRadius(3).clip(true).backgroundColor('#1E293B')
                }
              }
              .id('route-candidate-' + index)
              .layoutWeight(1)
              .padding({ left: 8, right: 8, top: 7, bottom: 7 })
              .borderRadius(10)
              .backgroundColor(this.routePreviewSelected === index ? '#17345A' : '#0D1E35')
              .border({
                width: this.routePreviewSelected === index ? 1.5 : 1,
                color: this.routePreviewSelected === index ? '#38BDF8' : '#263B57'
              })
              .onClick(() => {
                this.sdk?.selectPreviewRoute(index);
              })
            }, (route: RouteCandidateInfo): string =>
              route.routeId + '|' + route.distanceMeters + '|' + route.durationSeconds + '|' + route.label)
          }.width('100%')

          if (this.selectedPreviewCandidate() !== null) {
            Text(this.routeDetailText(this.selectedPreviewCandidate() as RouteCandidateInfo))
              .width('100%').fontSize(12).fontColor('#CBD9EC')
              .maxLines(2).textOverflow({ overflow: TextOverflow.Ellipsis })
          }
        } else {
          Row({ space: 8 }) {
            Text('已选目的地，点击查看候选路线、距离、用时与实时路况')
              .layoutWeight(1).fontSize(12).fontColor('#94A3B8')
              .maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
            Button('规划路线').height(28).fontSize(12).backgroundColor('#2563EB')
              .enabled(!this.changingMode)
              .onClick(() => {
                if (this.selectedPlace !== null) this.triggerDestinationPreview(this.selectedPlace);
              })
          }.width('100%').alignItems(VerticalAlign.Center)
        }
      }
      .width('100%')
      .padding({ left: 10, right: 10, top: 8, bottom: 8 })
      .borderRadius(12)
      .backgroundColor('#0D2038')
      .border({ width: 1, color: '#223A5A' })
    }
  }

  private clearNavigationEndNotice(): void {
    if (this.endNoticeTimer !== -1) clearTimeout(this.endNoticeTimer);
    this.endNoticeTimer = -1;
    this.endNoticeUntilMs = 0;
    if (this.sdkStatus === '到达目的地' || this.sdkStatus === '导航结束') this.sdkStatus = '已停止（SDK）';
  }

  private updateNavigationEndNotice(status: string): void {
    if (this.endNoticeTimer !== -1) clearTimeout(this.endNoticeTimer);
    this.endNoticeTimer = -1;
    this.endNoticeUntilMs = 0;
    if (status !== '到达目的地' && status !== '导航结束') return;
    this.destinationPickerOpen = false;
    this.endNoticeUntilMs = monotonicMs() + 3000;
    const deadline = this.endNoticeUntilMs;
    this.endNoticeTimer = setTimeout(() => {
      if (this.endNoticeUntilMs === deadline) this.clearNavigationEndNotice();
    }, 3000);
  }

  @Builder
  mapActions() {
    Column({ space: 8 }) {
      if (this.sdkStatus === '到达目的地' || this.sdkStatus === '导航结束') {
        Text(this.sdkStatus).width('100%').fontSize(23).fontWeight(FontWeight.Bold)
          .textAlign(TextAlign.Center).fontColor('#F1F5F9').padding(12)
      } else if (this.routeMode === 'navigation' || this.routeMode === 'simulation') {
        Row({ space: 8 }) {
          Text(this.routeMode === 'simulation' ? '模拟导航' : '高德导航')
            .fontSize(16).fontWeight(FontWeight.Bold).fontColor('#F1F5F9').layoutWeight(1)
          Column({ space: 1 }) {
            Text(this.navSpeedLimitLabel()).fontSize(11).fontColor('#CEE0F0')
            Text(this.navEffectiveSpeedLimitText())
              .fontSize(20).fontWeight(FontWeight.Bold).fontColor('#FFFFFF')
            Text('km/h').fontSize(10).fontColor('#CEE0F0')
          }.padding({ left: 10, right: 10, top: 2, bottom: 2 }).borderRadius(8).backgroundColor('#283C54')
          Button(this.routeMode === 'simulation' ? '停止模拟' : '停止导航')
            .constraintSize({ minHeight: 40 }).fontSize(14).backgroundColor('#7F3845')
            .enabled(!this.changingMode).onClick(() => this.stopNavi())
        }.width('100%')
        Text(this.mapGuidance.length > 0 ? this.mapGuidance : this.sdkStatus)
          .width('100%').maxLines(2).textOverflow({ overflow: TextOverflow.Ellipsis })
          .fontSize(14).fontColor('#CBD9EC')
        this.navigationLightCard()
      } else if (this.cruiseActive) {
        Row({ space: 8 }) {
          Column({ space: 2 }) {
            Text('高德巡航').fontSize(16).fontWeight(FontWeight.Bold).fontColor('#F1F5F9').width('100%')
            Text(this.cruiseSpeedSource.length > 0 ? this.cruiseSpeedSource + '实时数据' :
              (this.gpsSubscribed ? '等待高德定位 · ' + this.gpsSatelliteSummary : '等待定位服务恢复'))
              .fontSize(12).fontColor('#93C5FD').width('100%').maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
          }.layoutWeight(1)
          Column({ space: 1 }) {
            Text(this.cruiseLimitDefault ? '默认限速' : '路段限速').fontSize(11).fontColor('#CEE0F0')
            Text(this.cruiseLimit !== '--' ? this.cruiseLimit.replace(' km/h', '') : '—')
              .fontSize(20).fontWeight(FontWeight.Bold).fontColor('#FFFFFF')
            Text('km/h').fontSize(10).fontColor('#CEE0F0')
          }.padding({ left: 10, right: 10, top: 2, bottom: 2 }).borderRadius(8).backgroundColor('#283C54')
          Button('停止巡航')
            .constraintSize({ minHeight: 40 }).fontSize(14).backgroundColor('#B91C1C')
            .enabled(!this.changingMode).onClick(() => this.toggleCruise())
        }.width('100%')
        Row({ space: 10 }) {
          Text(this.cruiseSpeed !== '--' ? this.cruiseSpeed.replace(' km/h', '') : '--')
            .fontSize(28).fontWeight(FontWeight.Bold).fontColor('#F8FAFC')
          Text('km/h').fontSize(13).fontColor('#94A3B8').margin({ top: 10 })
          Blank()
          Text(this.cruiseSpeedSource.length > 0 ? this.cruiseSpeedSource : '等待测速')
            .fontSize(12).fontColor(this.cruiseSpeedSource === '高德地图' ? '#6EE7B7' : '#CBD9EC')
            .padding({ left: 8, right: 8, top: 3, bottom: 3 })
            .borderRadius(999).backgroundColor(this.cruiseSpeedSource === '高德地图' ? '#133829' : '#1E324D')
        }.width('100%').padding({ left: 12, right: 12, top: 6, bottom: 6 }).borderRadius(10).backgroundColor('#0D2038')
        if (this.cruiseAlert.length > 0) {
          Text(this.cruiseAlert)
            .width('100%').fontSize(13).fontWeight(FontWeight.Medium).fontColor('#FDE68A')
            .padding({ left: 10, right: 10, top: 6, bottom: 6 }).borderRadius(8).backgroundColor('#3A2B14')
            .maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
        }
        if (this.cruiseCongestion.length > 0) {
          Text(this.cruiseCongestion)
            .width('100%').fontSize(13).fontColor('#FCA5A5')
            .padding({ left: 10, right: 10, top: 6, bottom: 6 }).borderRadius(8).backgroundColor('#3B1F26')
            .maxLines(1).textOverflow({ overflow: TextOverflow.Ellipsis })
        }
        if (this.selectedPlace !== null) {
          this.routePreviewPanel()
          Button('按所选路线开始导航').width('100%').height(38).fontSize(14).backgroundColor('#15803D')
            .enabled(!this.changingMode).onClick(() => this.startNavi(false))
        }
        this.navigationLightCard()
      } else {
        if (this.amapKeyActive.length === 0) {
          Row({ space: 8 }) {
            Text('未配置高德 API Key，请先填写后再使用地图与导航')
              .fontSize(12).fontColor('#FDE68A').layoutWeight(1)
            Button('去填写 Key').height(30).fontSize(12).backgroundColor('#B45309')
              .onClick(() => { this.activeMenu = 2; })
          }.width('100%').padding({ left: 10, right: 10, top: 8, bottom: 8 }).borderRadius(10).backgroundColor('#3A2B14')
        }
        this.routePreviewPanel()
        this.navigationLightCard()
        Row({ space: 6 }) {
          ForEach(ROUTE_PROFILE_OPTIONS, (option: RouteProfileOption) => {
            Button(option.label)
              .layoutWeight(1)
              .height(34)
              .fontSize(12)
              .padding({ left: 4, right: 4 })
              .backgroundColor(this.routeProfile === option.value ? '#2563EB' : '#1E324D')
              .fontColor(this.routeProfile === option.value ? '#FFFFFF' : '#CBD9EC')
              .enabled(!this.changingMode)
              .onClick(() => this.selectRouteProfile(option.value))
          }, (option: RouteProfileOption): string => option.value)
        }.width('100%')
        Row({ space: 8 }) {
          Button('开始导航').layoutWeight(1).constraintSize({ minHeight: 44 }).backgroundColor('#15803D')
            .enabled(!this.changingMode).onClick(() => this.startNavi(false))
          Button('高德巡航').layoutWeight(1).constraintSize({ minHeight: 44 }).backgroundColor('#B45309')
            .enabled(!this.changingMode).onClick(() => this.toggleCruise())
          Button('模拟导航').layoutWeight(1).constraintSize({ minHeight: 44 }).backgroundColor('#28518B')
            .enabled(!this.changingMode).onClick(() => this.startNavi(true))
        }.width('100%')
        if (this.sdkStatus !== '未启动' && !this.cruiseActive && this.sdkStatus !== '已停止（SDK）') {
          Text(this.sdkStatus).fontSize(13).fontColor('#FDE68A').width('100%')
        }
      }
    }.width('100%').padding({ left: 12, right: 12, top: 10, bottom: 10 })
  }

  @Builder
  navigationPanel() {
    Stack({ alignContent: Alignment.Top }) {
      NavigationRoadMap({ destination: this.selectedPlace, route: this.mapRoute,
        candidateRoutes: this.routePreviewCandidates, selectedRouteIndex: this.routePreviewSelected,
        activeRouteSegments: this.mapRouteSegments, viewport: this.roadMapViewport,
        guidePosition: this.mapPosition, bearing: this.mapBearing, simulation: this.routeMode === 'simulation',
        navigationActive: this.routeMode === 'navigation' || this.routeMode === 'simulation' || this.cruiseActive,
        topInset: 60, visible: this.pageVisible && this.activeMenu === 0, apiKeyVersion: this.amapKeyVersion })
        .width('100%').height('100%')
      if (!this.destinationPickerOpen) {
        Scroll() {
          this.mapActions()
        }.width(this.navigationWide ? '44%' : '96%')
          .constraintSize({
            maxHeight: (this.selectedPlace !== null && this.routeMode !== 'navigation' && this.routeMode !== 'simulation') ?
              (this.navigationWide ? '74%' : '58%') : (this.navigationWide ? '68%' : '48%')
          })
          .scrollBar(BarState.Auto).borderRadius(14).backgroundColor('#111F32')
          .position({ bottom: 32, right: '2%' })
      }
      this.destinationPicker()
    }.width('100%').height('100%')
      .onAreaChange((_old: Area, size: Area) => {
        const height = Number(size.height);
        if (height > 0 && height !== this.navigationHeight) this.navigationHeight = height;
        const wide: boolean = Number(size.width) >= 520 && Number(size.width) > height;
        if (wide !== this.navigationWide) this.navigationWide = wide;
      })
  }

  @Builder
  menuLabel(menu: MenuItem, index: number) {
    Column({ space: 3 }) {
      SymbolGlyph(menu.symbol).fontSize(21)
        .fontColor([this.activeMenu === index ? '#8FB9FF' : '#9AAAC2'])
      Text(menu.title).fontSize(12).minFontSize(10).maxFontSize(12).maxLines(1)
        .fontWeight(this.activeMenu === index ? FontWeight.Bold : FontWeight.Normal)
        .fontColor(this.activeMenu === index ? '#DCEAFF' : '#B1BFD2')
    }.width('100%').height('100%').justifyContent(FlexAlign.Center)
  }

  build() {
    Tabs({ barPosition: BarPosition.End, index: this.activeMenu }) {
      ForEach(MENUS, (menu: MenuItem, index: number) => {
        TabContent() {
          if (menu.title === '导航') {
            this.navigationPanel()
          } else {
            Scroll() {
              Column() {
                if (menu.title === '红绿灯') {
                  this.signalPanel()
                } else if (menu.title === '设备') {
                  this.devicePanel()
                } else if (menu.title === '状态') {
                  this.statusPanel()
                } else {
                  this.testPanel()
                }
              }.width('100%').padding({ left: 14, right: 14, top: 14, bottom: 20 })
            }.width('100%').height('100%').align(Alignment.Top).scrollBar(BarState.Auto)
          }
        }.tabBar(this.menuLabel(menu, index))
      }, (menu: MenuItem): string => menu.title)
    }.width('100%').height('100%').barMode(BarMode.Fixed).barHeight(64).scrollable(this.activeMenu !== 0)
      .barBackgroundColor('#111F32').backgroundColor('#0B1220')
      .divider({ strokeWidth: 1, color: '#293953' })
      .onChange((index: number) => {
        this.activeMenu = index;
        if (index !== 0 && this.destinationPickerOpen) this.closePlaceSearch();
        this.refreshNavigationLight();
      })
  }
}
