import { abilityAccessCtrl, common } from '@kit.AbilityKit';
import { geoLocationManager } from '@kit.LocationKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { window } from '@kit.ArkUI';
import ArrayList from '@ohos.util.ArrayList';
import { CoordinateConverter, CoordType, DPoint } from '@amap/amap_lbs_location';
import { AMap, BitmapDescriptorFactory, CameraPosition, CameraUpdateFactory, LatLng, LatLngBounds, MapType,
  MapView, MapViewComponent, MapViewManager, MapViewStyle, Marker, MarkerOptions, NaviLatLng,
  Polyline, PolylineOptions } from '@amap/amap_lbs_navi';
import { DestinationCandidate } from './DestinationSearch';
import { initializeRoadMap, RouteCandidateInfo, RouteTrafficSegment } from './SdkRelay';
import { monotonicMs } from './NativeCruiseLocation';

let nextRoadMap = 0;
const RETURN_DELAY_MS: number = 5000;

function followClock(): number {
  const uptime = monotonicMs();
  return uptime >= 0 ? uptime : Date.now();
}

function pointAt(lat: number | null, lon: number | null): LatLng | undefined {
  if (lat === null || lon === null || !Number.isFinite(lat) || !Number.isFinite(lon) ||
    Math.abs(lat) > 90 || Math.abs(lon) > 180 || (lat === 0 && lon === 0)) return undefined;
  return new LatLng(lat, lon);
}

function sameShape(a: NaviLatLng[], b: NaviLatLng[]): boolean {
  if (a === b) return true;
  if (a.length !== b.length) return false;
  return a.every((point: NaviLatLng, i: number): boolean =>
    point.latitude === b[i].latitude && point.longitude === b[i].longitude);
}

/** Page-owned memory across tab eviction; not persisted or shared between page instances. */
export class RoadMapViewport {
  camera: CameraPosition | undefined = undefined;
  route: NaviLatLng[] = [];
  destination: string = '';
  following: boolean = true;
  simulation: boolean = false;
  navigationActive: boolean = false;
  returnAt: number = 0;
}

/** Owns one map surface. SdkRelay owns the navigation engine and supplies GCJ-02 route and position. */
@Component
export struct NavigationRoadMap {
  @Prop @Watch('onDestinationChange') destination: DestinationCandidate | null = null;
  @Prop @Watch('onRouteChange') route: NaviLatLng[] = [];
  @Prop @Watch('onCandidateRoutesChange') candidateRoutes: RouteCandidateInfo[] = [];
  @Prop @Watch('onCandidateRoutesChange') selectedRouteIndex: number = 0;
  @Prop @Watch('onRouteSegmentsChange') activeRouteSegments: RouteTrafficSegment[] = [];
  @Prop @Watch('onPositionChange') guidePosition: NaviLatLng | null = null;
  @Prop @Watch('onBearingChange') bearing: number = 0;
  @Prop @Watch('onSimulationChange') simulation: boolean = false;
  @Prop @Watch('onGuidanceChange') navigationActive: boolean = false;
  @Prop topInset: number = 0;
  @Prop @Watch('onVisibilityChange') visible: boolean = true;
  @Prop @Watch('onApiKeyVersionChange') apiKeyVersion: number = 0;
  viewport: RoadMapViewport = new RoadMapViewport();

  @State private mapMounted: boolean = false;
  @State private note: string = '正在加载路网';
  @State private following: boolean = true;
  @State private trafficEnabled: boolean = true;
  private readonly surfaceName: string = 'nav_hud_map_' + (++nextRoadMap);
  private view: MapView | undefined = undefined;
  private map: AMap | undefined = undefined;
  private routeLine: Polyline | undefined = undefined;
  private overlayLines: Polyline[] = [];
  private endMarker: Marker | undefined = undefined;
  private vehicle: Marker | undefined = undefined;
  private routeBounds: LatLngBounds | undefined = undefined;
  private drawnRoute: NaviLatLng[] = [];
  private drawnCandidateSig: string = '';
  private drawnActiveSegSig: string = '';
  private drawnDestination: string = '';
  private endPoint: LatLng | undefined = undefined;
  private alive: boolean = false;
  private initialCamera: boolean = true;
  private mapTimer: number = -1;
  private locationRequest: number = 0;
  private returnTimer: number = -1;
  private returnGeneration: number = 0;
  private returnAt: number = 0;
  private touching: boolean = false;
  private fingers: Set<number> = new Set<number>();
  private followZoomPending: boolean = true;
  private vehicleUpdatePending: boolean = false;
  private headingPoint: LatLng | undefined = undefined;
  private simulationHeading: number = 0;
  private hasSimulationHeading: boolean = false;
  private mapWidth: number = 0;
  private mapHeight: number = 0;
  private windowCenterX: number = 0;
  private windowCenterY: number = 0;
  private anchorX: number = -1;
  private anchorY: number = -1;

  aboutToAppear(): void {
    this.alive = true;
    this.tryMountMap();
  }

  private onApiKeyVersionChange(): void {
    if (!this.alive) return;
    this.tryMountMap();
  }

  private tryMountMap(): void {
    if (this.mapMounted || !this.alive) return;
    const ctx = getContext(this) as common.UIAbilityContext;
    try {
      const ready: boolean = initializeRoadMap(ctx);
      if (ready === false) {
        this.note = '未配置高德 API Key，请前往「设备」页填写';
        return;
      }
      this.note = '正在加载路网';
      MapViewManager.getInstance().registerMapViewCreatedCallback(this.mapCreated);
      this.mapMounted = true;
      this.cancelMapTimer();
      this.mapTimer = setTimeout(() => {
        if (this.alive && !this.map) this.note = '地图未就绪，请检查高德 Key、网络和地图服务授权';
      }, 12000);
    } catch (_) {
      this.note = '地图初始化失败';
    }
  }

  aboutToDisappear(): void {
    this.suspendReturn();
    this.rememberCamera();
    this.alive = false;
    this.locationRequest++;
    this.cancelMapTimer();
    MapViewManager.getInstance().unregisterMapViewCreatedCallback(this.mapCreated);
    const view = this.view;
    this.map = undefined;
    this.view = undefined;
    this.routeLine = undefined;
    this.overlayLines = [];
    this.drawnCandidateSig = '';
    this.drawnActiveSegSig = '';
    this.endMarker = undefined;
    this.vehicle = undefined;
    this.routeBounds = undefined;
    this.endPoint = undefined;
    if (view !== undefined) view.onDestroy();
  }

  private cancelMapTimer(): void {
    if (this.mapTimer !== -1) clearTimeout(this.mapTimer);
    this.mapTimer = -1;
  }

  private mapCreated = (view?: MapView, name?: string): void => {
    if (!this.alive || !view || (name ?? view.getMapViewName()) !== this.surfaceName || this.view === view) return;
    this.view = view;
    try {
      view.onCreate();
      view.getMapAsync((map: AMap): void => {
        if (!this.alive || this.view !== view) return;
        this.anchorX = -1;
        this.anchorY = -1;
        this.measureMap();
        this.map = map;
        this.note = '';
        this.cancelMapTimer();
        hilog.info(0x0001, 'RoadMap', 'map controller ready');
        map.setOnMapLoadedListener(() => {
          if (!this.alive || this.map !== map) return;
          hilog.info(0x0001, 'RoadMap', 'basemap loaded');
        });
        map.setOnMapTouchListener((event: TouchEvent): void => {
          if (this.alive && this.visible && this.map === map) this.onMapTouch(event);
        });
        map.setMapType(MapType.MAP_TYPE_NORMAL);
        try { map.setTrafficEnabled(this.trafficEnabled); } catch (_) { }
        map.getUiSettings()?.setZoomControlsEnabled(false);
        map.getUiSettings()?.setScaleControlsEnabled(true);
        if (this.visible) {
          view.onResume();
          this.redraw(true);
          this.centerOnRecentLocation();
        } else {
          view.onPause();
        }
      });
    } catch (_) { this.note = '地图初始化失败'; }
  };

  private onVisibilityChange(): void {
    if (!this.view) return;
    if (this.visible) {
      this.view.onResume();
      this.redraw(false);
      this.centerOnRecentLocation();
    } else {
      this.suspendReturn();
      this.rememberCamera();
      this.locationRequest++;
      this.view.onPause();
    }
  }

  private rememberCamera(): void {
    if (!this.map) return;
    const camera = this.map.getCameraPosition();
    if (!camera) return;
    this.viewport.camera = camera;
    this.viewport.following = this.following;
    this.viewport.route = this.drawnRoute;
    this.viewport.destination = this.drawnDestination;
    this.viewport.simulation = this.simulation;
    this.viewport.navigationActive = this.navigationActive;
    this.viewport.returnAt = this.returnAt;
  }

  private destinationKey(): string {
    return this.destination ? this.destination.id + '|' + this.destination.latitude + '|' + this.destination.longitude : '';
  }

  private redraw(newMap: boolean): void {
    const previous = this.viewport.camera;
    const sameScene = previous !== undefined && this.viewport.simulation === this.simulation &&
      this.viewport.navigationActive === this.navigationActive && this.viewport.destination === this.destinationKey() &&
      (sameShape(this.viewport.route, this.route) || this.navigationActive);
    if (sameScene) {
      this.following = this.viewport.following;
      this.returnAt = this.viewport.returnAt;
      this.initialCamera = false;
      this.followZoomPending = false;
      this.applyCameraAnchor((this.simulation || this.navigationActive) && this.following && this.guidePosition !== null);
      if (newMap) this.map?.moveCamera(CameraUpdateFactory.newCameraPosition(previous));
    } else {
      this.cancelReturn();
      this.following = !this.touching;
      this.initialCamera = true;
      this.followZoomPending = true;
    }
    this.drawRoute(!sameScene);
    this.drawDestination(false);
    this.drawVehicle(!sameScene);
    if (this.initialCamera && !this.guidePosition) this.showOverview();
    if (!this.following && this.returnAt > 0) this.scheduleReturn();
  }

  private usableFix(fix: geoLocationManager.Location | undefined): boolean {
    return !!fix && !fix.isFromMock && Number.isFinite(fix.timeStamp) && Math.abs(Date.now() - fix.timeStamp) <= 60000 &&
      pointAt(fix.latitude, fix.longitude) !== undefined;
  }

  private async centerOnRecentLocation(automatic: boolean = false): Promise<void> {
    if (!this.alive || !this.visible || !this.map || this.touching || !this.initialCamera || this.guidePosition ||
      this.routeBounds || this.destination || this.navigationActive || this.simulation) return;
    const ctx = getContext(this) as common.UIAbilityContext;
    const request = ++this.locationRequest;
    try {
      const granted = abilityAccessCtrl.createAtManager();
      const token = ctx.applicationInfo.accessTokenId;
      if ((granted.checkAccessTokenSync(token, 'ohos.permission.LOCATION') !== 0 &&
        granted.checkAccessTokenSync(token, 'ohos.permission.APPROXIMATELY_LOCATION') !== 0) ||
        !geoLocationManager.isLocationEnabled()) return;
      let fix: geoLocationManager.Location | undefined;
      try { fix = geoLocationManager.getLastLocation(); } catch (_) { /* No cached fix. */ }
      if (!this.usableFix(fix)) {
        const options: geoLocationManager.SingleLocationRequest = {
          locatingPriority: geoLocationManager.LocatingPriority.PRIORITY_LOCATING_SPEED, locatingTimeoutMs: 7000
        };
        fix = await geoLocationManager.getCurrentLocation(options);
      }
      if (!this.alive || !this.visible || this.touching || request !== this.locationRequest || !this.initialCamera ||
        this.guidePosition || this.routeBounds || this.destination || this.navigationActive || this.simulation ||
        !this.map || !fix || !this.usableFix(fix)) return;
      const converted = new CoordinateConverter(ctx).from(CoordType.GPS)
        .coord(new DPoint(fix.latitude, fix.longitude)).convert();
      if (!converted) return;
      const center = pointAt(converted.getLatitude(), converted.getLongitude());
      if (center) {
        this.map.moveCamera(CameraUpdateFactory.newLatLngZoom(center, 15));
        this.initialCamera = false;
        if (automatic) hilog.info(0x0001, 'RoadFollow', 'event=centered target=location');
      }
    } catch (_) { /* The SDK's default base map is usable without a location fix. */ }
  }

  private onRouteChange(): void {
    if (this.visible) this.drawRoute(true);
  }

  private onCandidateRoutesChange(): void {
    if (this.visible) this.drawRoute(true);
  }

  private onRouteSegmentsChange(): void {
    if (this.visible) this.drawRoute(false);
  }

  private toggleTraffic(): void {
    this.trafficEnabled = !this.trafficEnabled;
    if (this.map) {
      try { this.map.setTrafficEnabled(this.trafficEnabled); } catch (_) { }
    }
  }

  private trafficPolylineColor(status: number): number {
    if (status === 1) return 0xFF16A34A;
    if (status === 2) return 0xFFF59E0B;
    if (status === 3) return 0xFFEF4444;
    if (status === 4) return 0xFF991B1B;
    return 0xFF166DEA;
  }

  private clearOverlayLines(): void {
    for (let i = 0; i < this.overlayLines.length; i++) {
      this.overlayLines[i].remove();
    }
    this.overlayLines = [];
  }

  private candidateSignature(): string {
    if (this.candidateRoutes.length === 0) return '';
    const parts: string[] = [String(this.selectedRouteIndex)];
    for (let i = 0; i < this.candidateRoutes.length; i++) {
      const c: RouteCandidateInfo = this.candidateRoutes[i];
      parts.push(c.routeId + ':' + c.distanceMeters + ':' + c.durationSeconds + ':' + c.points.length + ':' + c.segments.length);
    }
    return parts.join('|');
  }

  private segmentSignature(segments: RouteTrafficSegment[]): string {
    if (segments.length === 0) return '';
    const parts: string[] = [];
    for (let i = 0; i < segments.length; i++) {
      const s: RouteTrafficSegment = segments[i];
      const first: NaviLatLng | undefined = s.points[0];
      parts.push(s.status + ':' + s.points.length + ':' + (first ? first.latitude.toFixed(4) : ''));
    }
    return parts.join('|');
  }

  private addColoredPolyline(coords: NaviLatLng[], color: number, width: number, zIndex: number,
    collected: LatLng[]): number {
    if (!this.map) return 0;
    const pts = new ArrayList<LatLng>();
    for (let i = 0; i < coords.length; i++) {
      const p = pointAt(coords[i].latitude, coords[i].longitude);
      if (p) {
        pts.add(p);
        collected.push(p);
      }
    }
    if (pts.length < 2) return 0;
    const line = this.map.addPolyline(new PolylineOptions().addAll(pts).setColor(color).setWidth(width).setZIndex(zIndex));
    if (line) this.overlayLines.push(line);
    return pts.length;
  }

  private drawRoute(fit: boolean): void {
    if (!this.map) return;

    // 1) 目的地候选路线预览模式（待机或巡航未启动路线导航时）：同时绘制所有候选方案，选中方案置顶并按真实路况分色
    if (this.candidateRoutes.length > 0 && this.route.length === 0) {
      const sig: string = this.candidateSignature();
      if (sig === this.drawnCandidateSig && this.overlayLines.length > 0) return;
      const previousSig: string = this.drawnCandidateSig;
      this.drawnCandidateSig = sig;
      this.drawnActiveSegSig = '';
      this.drawnRoute = [];
      this.routeLine?.remove();
      this.routeLine = undefined;
      this.clearOverlayLines();

      const collected: LatLng[] = [];
      const mainWidth: number = Math.max(16, this.getUIContext().vp2px(9));
      const altWidth: number = Math.max(10, this.getUIContext().vp2px(6));
      const selIdx: number = this.selectedRouteIndex >= 0 && this.selectedRouteIndex < this.candidateRoutes.length ?
        this.selectedRouteIndex : 0;
      let totalPoints: number = 0;

      for (let i = 0; i < this.candidateRoutes.length; i++) {
        if (i === selIdx) continue;
        totalPoints += this.addColoredPolyline(this.candidateRoutes[i].points, 0x995A78A0, altWidth, 4, collected);
      }
      const selected: RouteCandidateInfo = this.candidateRoutes[selIdx];
      if (selected.segments.length > 0) {
        for (let s = 0; s < selected.segments.length; s++) {
          const seg: RouteTrafficSegment = selected.segments[s];
          totalPoints += this.addColoredPolyline(seg.points, this.trafficPolylineColor(seg.status), mainWidth, 6, collected);
        }
      } else {
        totalPoints += this.addColoredPolyline(selected.points, 0xFF166DEA, mainWidth, 6, collected);
      }
      if (totalPoints < 2 || collected.length < 2) {
        this.routeBounds = undefined;
        return;
      }
      const bounds = LatLngBounds.builder();
      for (let i = 0; i < collected.length; i++) bounds.include(collected[i]);
      this.routeBounds = bounds.build();
      if (fit && sig !== previousSig && !this.touching && !this.guidePosition) {
        this.showOverview();
      }
      hilog.info(0x0001, 'RoadMap', 'candidate routes=%{public}d selected=%{public}d', this.candidateRoutes.length, selIdx);
      return;
    }

    this.drawnCandidateSig = '';

    // 2) 导航中且带真实路况分段：按路况分色绘制当前主路线
    if (this.activeRouteSegments.length > 0 && this.route.length >= 2) {
      const segSig: string = this.segmentSignature(this.activeRouteSegments);
      if (segSig === this.drawnActiveSegSig && this.overlayLines.length > 0) return;
      const changed: boolean = segSig !== this.drawnActiveSegSig;
      this.drawnActiveSegSig = segSig;
      this.drawnRoute = this.route;
      this.routeLine?.remove();
      this.routeLine = undefined;
      this.clearOverlayLines();

      const collected: LatLng[] = [];
      const mainWidth: number = Math.max(16, this.getUIContext().vp2px(9));
      let totalPoints: number = 0;
      for (let s = 0; s < this.activeRouteSegments.length; s++) {
        const seg: RouteTrafficSegment = this.activeRouteSegments[s];
        totalPoints += this.addColoredPolyline(seg.points, this.trafficPolylineColor(seg.status), mainWidth, 5, collected);
      }
      if (totalPoints < 2 || collected.length < 2) {
        this.routeBounds = undefined;
        return;
      }
      const bounds = LatLngBounds.builder();
      for (let i = 0; i < collected.length; i++) bounds.include(collected[i]);
      this.routeBounds = bounds.build();
      if (fit && changed && this.following && !this.touching && !this.guidePosition) {
        this.showOverview();
      }
      return;
    }

    // 3) 默认单路线绘制路径（保持既有行为与单测完全一致）
    this.drawnActiveSegSig = '';
    this.clearOverlayLines();
    const changed = !sameShape(this.drawnRoute, this.route);
    if (!changed && this.routeLine) return;
    this.drawnRoute = this.route;
    const points = new ArrayList<LatLng>();
    const bounds = LatLngBounds.builder();
    for (const coordinate of this.route) {
      const p = pointAt(coordinate.latitude, coordinate.longitude);
      if (p) { points.add(p); bounds.include(p); }
    }
    if (points.length < 2) {
      this.routeLine?.remove();
      this.routeLine = undefined;
      this.routeBounds = undefined;
      return;
    }
    if (this.routeLine) this.routeLine.setPoints(points);
    else this.routeLine = this.map.addPolyline(new PolylineOptions().addAll(points).setColor(0xFF166DEA)
      .setWidth(Math.max(16, this.getUIContext().vp2px(9))).setZIndex(5));
    this.routeBounds = bounds.build();
    if (fit && changed && this.following && !this.touching && !this.guidePosition) {
      this.showOverview();
    }
    hilog.info(0x0001, 'RoadMap', 'route shape points=%{public}d', points.length);
  }

  private onDestinationChange(): void {
    this.cancelReturn();
    this.locationRequest++;
    if (this.navigationActive || this.simulation) {
      if (this.visible) this.drawDestination(false);
      if (this.visible && !this.following && !this.touching) this.armReturn();
      return;
    }
    this.following = !this.touching;
    if (this.visible) {
      this.drawDestination(true);
      if (!this.destination && this.following) {
        this.initialCamera = true;
        this.centerOnRecentLocation();
      }
    }
  }

  private drawDestination(center: boolean): void {
    if (!this.map) return;
    this.endMarker?.remove();
    this.endMarker = undefined;
    const destination = this.destination;
    this.drawnDestination = this.destinationKey();
    this.endPoint = destination ? pointAt(destination.latitude, destination.longitude) : undefined;
    if (this.endPoint && destination) {
      this.endMarker = this.map.addMarker(new MarkerOptions().setPosition(this.endPoint)
        .setTitle(destination.name).setZIndex(8));
      if (center && !this.touching && !this.routeBounds && !this.guidePosition) this.showOverview();
    }
  }

  private onPositionChange(): void {
    if (!this.visible) return;
    if (this.simulation) this.scheduleVehicleUpdate();
    else this.drawVehicle();
  }

  private onBearingChange(): void {
    if (!this.visible) return;
    if (this.simulation) this.scheduleVehicleUpdate();
    else if (this.vehicle && Number.isFinite(this.bearing)) this.vehicle.setRotateAngle(-this.bearing);
  }

  private scheduleVehicleUpdate(): void {
    // The SDK delivers one fix, but ArkUI updates the coordinate and bearing props separately.
    if (this.vehicleUpdatePending) return;
    this.vehicleUpdatePending = true;
    Promise.resolve().then(() => {
      this.vehicleUpdatePending = false;
      if (this.alive && this.visible) this.drawVehicle();
    });
  }

  private onSimulationChange(): void {
    this.headingPoint = undefined;
    this.hasSimulationHeading = false;
    this.simulationHeading = 0;
    this.followZoomPending = true;
    if (this.simulation) {
      this.following = !this.touching;
    } else if (this.map && this.following && !this.touching) {
      this.applyCameraAnchor(false);
      const camera = this.map.getCameraPosition();
      if (camera && camera.bearing !== 0) {
        this.map.moveCamera(CameraUpdateFactory.newCameraPosition(new CameraPosition(camera.target, camera.zoom, 0, 0)));
      }
    }
    if (this.visible) this.scheduleVehicleUpdate();
  }

  private onGuidanceChange(): void {
    this.cancelReturn();
    this.locationRequest++;
    this.following = !this.touching;
    this.followZoomPending = true;
    if (this.visible) this.scheduleVehicleUpdate();
  }

  private measureMap(): void {
    const ui = this.getUIContext();
    try {
      const rect = ui.getComponentUtils().getRectangleById(this.surfaceName);
      if (rect.size.width <= 0 || rect.size.height <= 0) return;
      this.mapWidth = rect.size.width;
      this.mapHeight = rect.size.height;
      this.windowCenterX = this.mapWidth / 2;
      this.windowCenterY = this.mapHeight / 2;
      const name = ui.getWindowName();
      if (name) {
        const bounds = window.findWindow(name).getWindowProperties().windowRect;
        const x = bounds.width / 2 - rect.windowOffset.x;
        const y = bounds.height / 2 - rect.windowOffset.y;
        if (x >= 0 && x < this.mapWidth && y >= 0 && y < this.mapHeight) {
          this.windowCenterX = x;
          this.windowCenterY = y;
        }
      }
    } catch (_) { /* Fall back to the center of the map surface until the window is attached. */ }
    if (this.map && this.visible && !this.touching && (this.simulation || this.navigationActive) &&
      this.following && this.guidePosition) {
      if (this.applyCameraAnchor(true)) this.drawVehicle(false);
    }
  }

  private applyCameraAnchor(windowCenter: boolean): boolean {
    if (!this.map || this.mapWidth <= 0 || this.mapHeight <= 0) return false;
    const x = Math.round(windowCenter ? this.windowCenterX : this.mapWidth / 2);
    const y = Math.round(windowCenter ? this.windowCenterY : this.mapHeight / 2);
    if (x === this.anchorX && y === this.anchorY) return false;
    this.map.setPointToCenter(x, y);
    this.anchorX = x;
    this.anchorY = y;
    return true;
  }

  private updateSimulationHeading(point: LatLng): void {
    const previous = this.headingPoint;
    if (this.hasSimulationHeading && previous?.latitude === point.latitude && previous?.longitude === point.longitude) return;
    this.headingPoint = point;
    if (Number.isFinite(this.bearing) && this.bearing >= 0) {
      this.simulationHeading = this.bearing % 360;
      this.hasSimulationHeading = true;
    }
  }

  private leaveFollow(): void {
    this.following = false;
    if (this.simulation && this.vehicle) {
      this.vehicle.setFlat(true);
      this.vehicle.setRotateAngle(-this.simulationHeading);
    }
  }

  private onMapTouch(event: TouchEvent): void {
    if (event.type === TouchType.Down || event.type === TouchType.Move) {
      if (!this.touching) {
        this.cancelReturn();
        this.locationRequest++;
      }
      this.touching = true;
      const touches = event.touches ?? [];
      const changed = event.changedTouches ?? [];
      for (const finger of touches) {
        if (finger.type !== TouchType.Up && finger.type !== TouchType.Cancel) this.fingers.add(finger.id);
      }
      for (const finger of changed) {
        if (finger.type !== TouchType.Up && finger.type !== TouchType.Cancel) this.fingers.add(finger.id);
      }
      if (event.type === TouchType.Move && this.following) {
        this.leaveFollow();
        this.initialCamera = false;
      }
      return;
    }
    if (!this.touching || (event.type !== TouchType.Up && event.type !== TouchType.Cancel)) return;
    if (event.type === TouchType.Cancel) {
      this.fingers.clear();
    } else {
      const changed = event.changedTouches ?? [];
      const touches = event.touches ?? [];
      const lifted = changed.filter((finger: TouchObject): boolean => finger.type === TouchType.Up);
      const released = lifted.length > 0 ? lifted : touches.filter((finger: TouchObject): boolean => finger.type === TouchType.Up);
      for (const finger of released) this.fingers.delete(finger.id);
      if (released.length === 0 && (touches.length === 0 || this.fingers.size === 1)) this.fingers.clear();
    }
    if (this.fingers.size > 0) return;
    this.touching = false;
    if (!this.following) this.armReturn();
    else if (this.guidePosition) this.drawVehicle(false);
    else if (this.initialCamera) this.centerOnRecentLocation();
  }

  private cancelReturn(keepDeadline: boolean = false): void {
    this.returnGeneration++;
    if (this.returnTimer !== -1) clearTimeout(this.returnTimer);
    this.returnTimer = -1;
    if (!keepDeadline) this.returnAt = 0;
  }

  private suspendReturn(): void {
    if (this.touching && !this.following) this.returnAt = followClock() + RETURN_DELAY_MS;
    this.touching = false;
    this.fingers.clear();
    this.cancelReturn(true);
  }

  private armReturn(): void {
    if (!this.alive || !this.map || !this.visible || this.touching || this.following) return;
    this.returnAt = followClock() + RETURN_DELAY_MS;
    hilog.info(0x0001, 'RoadFollow', 'event=armed delay_ms=5000');
    this.scheduleReturn();
  }

  private scheduleReturn(): void {
    this.cancelReturn(true);
    const generation = this.returnGeneration;
    this.returnTimer = setTimeout(() => {
      if (generation !== this.returnGeneration || !this.alive || !this.map || !this.visible ||
        this.touching || this.following) return;
      this.resumeFollow(true);
    }, Math.min(RETURN_DELAY_MS, Math.max(0, this.returnAt - followClock())));
  }

  private resumeFollow(automatic: boolean = false): void {
    this.cancelReturn();
    if (!this.alive || !this.map || !this.visible || this.touching) return;
    this.following = true;
    this.followZoomPending = true;
    if (this.navigationActive || this.simulation || this.guidePosition) {
      this.drawVehicle();
      if (automatic && this.guidePosition && pointAt(this.guidePosition.latitude, this.guidePosition.longitude)) {
        hilog.info(0x0001, 'RoadFollow', 'event=centered target=vehicle');
      }
    } else if (this.endPoint) {
      this.applyCameraAnchor(false);
      this.map.moveCamera(CameraUpdateFactory.newLatLngZoom(this.endPoint, 16));
      if (automatic) hilog.info(0x0001, 'RoadFollow', 'event=centered target=destination');
    } else {
      this.initialCamera = true;
      this.centerOnRecentLocation(automatic);
    }
  }

  private previewOverview(): void {
    this.leaveFollow();
    this.showOverview();
    this.armReturn();
  }

  private drawVehicle(applyInitialZoom: boolean = true): void {
    if (!this.map) return;
    const coordinate = this.guidePosition;
    const point = coordinate ? pointAt(coordinate.latitude, coordinate.longitude) : undefined;
    if (!point) {
      this.vehicle?.remove();
      this.vehicle = undefined;
      this.followZoomPending = true;
      this.headingPoint = undefined;
      this.hasSimulationHeading = false;
      this.simulationHeading = 0;
      return;
    }
    const first = this.vehicle === undefined;
    if (!this.vehicle) {
      const ctx = getContext(this) as common.UIAbilityContext;
      const arrow = BitmapDescriptorFactory.fromRawfilePathSync(ctx, 'navigation/route_vehicle_forward.png');
      const icon = arrow ?? BitmapDescriptorFactory.defaultMarker(BitmapDescriptorFactory.HUE_AZURE);
      if (arrow) hilog.info(0x0001, 'RoadMap', 'navigation arrow bitmap %{public}d x %{public}d px',
        arrow.getWidth(), arrow.getHeight());
      // Center the solid 3-D body at the fix; the transparent canvas also contains its drop shadow.
      this.vehicle = this.map.addMarker(new MarkerOptions().setPosition(point).setIcon(icon)
        .setAnchor(0.5, arrow ? 0.48 : 0.5).setFlat(true).setZIndex(30));
      this.vehicle?.setToTop();
    } else {
      this.vehicle.setPosition(point);
    }
    if (this.simulation) this.updateSimulationHeading(point);
    const trackUp = this.simulation && this.following;
    this.vehicle?.setFlat(!trackUp);
    if (trackUp) this.vehicle?.setRotateAngle(0);
    else if (this.simulation) this.vehicle?.setRotateAngle(-this.simulationHeading);
    else if (Number.isFinite(this.bearing)) this.vehicle?.setRotateAngle(-this.bearing);
    if (this.following && !this.touching) {
      this.initialCamera = false;
      this.applyCameraAnchor(this.simulation || this.navigationActive);
      if (this.simulation) {
        const currentZoom = this.map.getCameraPosition()?.zoom ?? 16;
        const zoom = this.followZoomPending && applyInitialZoom ? 16 : currentZoom;
        this.map.moveCamera(CameraUpdateFactory.newCameraPosition(new CameraPosition(point, zoom, 0, this.simulationHeading)));
      } else if ((first || this.followZoomPending) && applyInitialZoom) this.map.moveCamera(CameraUpdateFactory.newLatLngZoom(point, 16));
      else this.map.moveCamera(CameraUpdateFactory.newLatLng(point));
      this.followZoomPending = false;
    }
  }

  private showOverview(): void {
    if (!this.map) return;
    this.applyCameraAnchor(false);
    if (this.routeBounds) {
      this.map.moveCamera(CameraUpdateFactory.newLatLngBounds(this.routeBounds, 54));
      this.initialCamera = false;
    } else if (this.endPoint) {
      this.map.moveCamera(CameraUpdateFactory.newLatLngZoom(this.endPoint, 16));
      this.initialCamera = false;
    }
  }

  build() {
    Stack({ alignContent: Alignment.TopEnd }) {
      if (this.mapMounted) {
        MapViewComponent({ mapViewName: this.surfaceName, type: MapViewStyle.NATIVE, soName: 'AMapOpenNaviJNI', moduleName: 'entry' })
          .width('100%').height('100%')
      }
      if (this.note.length > 0) {
        Text(this.note).fontSize(12).fontColor('#273C57').padding(6)
          .backgroundColor('#E9F2FA').borderRadius(6).margin({ top: this.topInset + 8, right: 8 })
      }
      if (this.note.length === 0) {
        Row({ space: 4 }) {
          Button(this.trafficEnabled ? '路况 开' : '路况 关')
            .fontSize(12).constraintSize({ minHeight: 34 })
            .backgroundColor(this.trafficEnabled ? '#15803D' : '#334967')
            .onClick(() => { this.toggleTraffic(); })
          if (this.route.length >= 2 || this.candidateRoutes.length > 0) {
            Button('全览').fontSize(12).constraintSize({ minHeight: 34 }).onClick(() => { this.previewOverview(); })
          }
          if (!this.following && this.guidePosition) {
            Button('跟随').fontSize(12).constraintSize({ minHeight: 34 }).onClick(() => { this.resumeFollow(); })
          }
        }.margin({ top: this.topInset + 6, right: 6 })
      }
    }.width('100%').height('100%').clip(true).backgroundColor('#DDE7ED')
      .id(this.surfaceName).onAreaChange(() => { this.measureMap(); })
  }
}
