import { fileIo } from '@kit.CoreFileKit';
import { util } from '@kit.ArkTS';
import { BusinessError } from '@kit.BasicServicesKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { CruiseTelemetry } from '../model/NaviState';
import { monotonicMs } from './NativeCruiseLocation';
import { PilotDirectionHint, PilotRouteSyncAck, SharedPilotResult, TrafficPilotLocalPolicy } from './TrafficPilotLocalClient';

const MAX_BYTES: number = 4096;
const POLL_MS: number = 450;
const TORN_RETRY_MS: number = 60;
const MAX_TORN_RETRIES: number = 2;
const MAX_CONSECUTIVE_IO_ERRORS: number = 8;
const WRITER_FROZEN_MS: number = 10000;
const WRITER_FROZEN_HINT: string = '红绿灯领航已停止写入，请切换唤醒红绿灯领航';

/** Read only the document selected by the user, using one descriptor per session. */
export class TrafficPilotSharedFile {
  private policy: TrafficPilotLocalPolicy = new TrafficPilotLocalPolicy();
  private uri: string = '';
  private session: number = 0;
  private timer: number = -1;
  private inFlight: boolean = false;
  private pendingNudge: boolean = false;
  private tornRetryCount: number = 0;
  private consecutiveErrors: number = 0;
  private file: fileIo.File | null = null;
  private fileSession: number = -1;
  private status: string = '';
  private listener: ((text: string, active: boolean) => void) | null = null;
  private lastDiagnosticMs: number = -1;
  private lastMatchDiagnosticMs: number = -1;
  private lastMatchDiagnosticSig: string = '';
  private lastPollStartMs: number = -1;
  private lastPollState: string = '';
  private latestPublicationMs: number = 0;
  private publicationCount: number = 0;
  private writerReason: string = '';
  private reasonEntries: Map<string, number> = new Map<string, number>();
  private countWrites: (() => number) | undefined = undefined;
  private onSourceChanged: (() => void) | undefined = undefined;
  private reactivate: (() => Promise<boolean>) | undefined = undefined;
  private initialWrites: number = 0;

  start(uri: string, listener: (text: string, active: boolean) => void, countWrites?: () => number,
    onSourceChanged?: () => void, reactivate?: () => Promise<boolean>): boolean {
    this.stop();
    if (!uri.startsWith('file://docs/storage/Users/currentUser/')) {
      listener('请选择本机的共享灯态 JSON 文件', false);
      return false;
    }
    this.uri = uri;
    this.listener = listener;
    this.latestPublicationMs = 0;
    this.publicationCount = 0;
    this.writerReason = '';
    this.reasonEntries.clear();
    this.lastDiagnosticMs = -1;
    this.lastMatchDiagnosticMs = -1;
    this.lastMatchDiagnosticSig = '';
    this.lastPollStartMs = -1;
    this.lastPollState = '';
    this.pendingNudge = false;
    this.tornRetryCount = 0;
    this.consecutiveErrors = 0;
    this.countWrites = countWrites;
    this.onSourceChanged = onSourceChanged;
    this.reactivate = reactivate;
    this.initialWrites = countWrites === undefined ? 0 : countWrites();
    this.report('已选择共享文件，等待灯态数据', true);
    this.poll(this.session);
    return true;
  }

  stop(): void {
    this.session++;
    this.uri = '';
    this.listener = null;
    this.countWrites = undefined;
    this.onSourceChanged = undefined;
    this.reactivate = undefined;
    this.pendingNudge = false;
    this.tornRetryCount = 0;
    this.consecutiveErrors = 0;
    this.lastPollStartMs = -1;
    this.status = '';
    this.policy.resetSession();
    if (this.timer !== -1) {
      clearTimeout(this.timer);
      this.timer = -1;
    }
    if (!this.inFlight) {
      const file = this.file;
      this.file = null;
      if (file !== null) {
        this.close(file);
      }
    }
  }

  /** Immediately trigger a poll on lockscreen wake, background task resume, or BLE reconnect. */
  nudge(): void {
    if (this.uri.length === 0 || this.listener === null) {
      return;
    }
    if (this.inFlight) {
      this.pendingNudge = true;
      return;
    }
    if (this.timer !== -1) {
      clearTimeout(this.timer);
      this.timer = -1;
    }
    this.poll(this.session);
  }

  /** Wake polling from GNSS/cruise ticks if background timer throttling delayed the 450ms loop. */
  nudgeIfIdle(nowMs: number, minGapMs: number = 900): void {
    if (this.uri.length === 0 || this.listener === null || this.inFlight) {
      return;
    }
    if (this.lastPollStartMs < 0 || nowMs < this.lastPollStartMs || nowMs - this.lastPollStartMs >= minGapMs) {
      this.nudge();
    }
  }

  applyTo(sample: CruiseTelemetry, nowMs: number, direction: number, hint?: PilotDirectionHint): void {
    if (this.uri.length > 0) {
      this.policy.applyTo(sample, nowMs, direction, hint);
      this.logMatch(sample, nowMs, direction, hint);
    }
  }

  private logMatch(sample: CruiseTelemetry, nowMs: number, direction: number, hint?: PilotDirectionHint): void {
    if (nowMs < 0 || !this.policy.hasFreshSource(nowMs)) {
      return;
    }
    const phases: string = this.policy.describeLivePhases(nowMs);
    const nav: number = hint !== undefined && hint.navigating ? 1 : 0;
    const lane: number = hint !== undefined ? hint.laneDirection : 0;
    const man: number = hint !== undefined ? hint.maneuverDirection : 0;
    const nextM: number = hint !== undefined ? hint.nextMeters : -1;
    const detail: string = this.policy.describeMatchDetail();
    const upCount: number = hint !== undefined && hint.upcomingLights !== undefined ? hint.upcomingLights.length : 0;
    const sig: string = direction + ':' + nav + ':' + lane + ':' + man + ':' + phases + ':' +
      sample.lightDirection + ':' + sample.lightStatus + ':' + detail;
    if (sig === this.lastMatchDiagnosticSig && this.lastMatchDiagnosticMs >= 0 &&
      nowMs - this.lastMatchDiagnosticMs < 10000) {
      return;
    }
    this.lastMatchDiagnosticSig = sig;
    this.lastMatchDiagnosticMs = nowMs;
    try {
      hilog.info(0x0001, 'PilotMatch',
        'dir_mode=%{public}d nav=%{public}d lane=%{public}d man=%{public}d next_m=%{public}d phases=%{public}s sel_dir=%{public}d sel_st=%{public}d sel_s=%{public}d lim=%{public}d',
        direction, nav, lane, man, nextM, phases, sample.lightDirection, sample.lightStatus,
        sample.lightSeconds, sample.limitKph);
      hilog.info(0x0001, 'PilotRouteMatch', 'up_tl=%{public}d %{public}s', upCount, detail);
    } catch (_) {
      // Host unit-test VMs without hilog mock skip match diagnostics cleanly.
    }
  }

  getRouteSyncAck(): PilotRouteSyncAck | null {
    return this.uri.length > 0 ? this.policy.getRouteSyncAck() : null;
  }

  remainingLeaseMs(nowMs: number): number {
    return this.uri.length > 0 ? this.policy.remainingLeaseMs(nowMs) : 0;
  }

  isWriterStalled(wallNowMs: number): boolean {
    return this.uri.length > 0 && this.latestPublicationMs > 0 &&
      wallNowMs - this.latestPublicationMs >= WRITER_FROZEN_MS;
  }

  writerStallSeconds(wallNowMs: number): number {
    if (!this.isWriterStalled(wallNowMs)) {
      return 0;
    }
    return Math.floor((wallNowMs - this.latestPublicationMs) / 1000);
  }

  private report(text: string, active: boolean): void {
    const listener = this.listener;
    if (listener !== null && this.status !== text) {
      this.status = text;
      listener(text, active);
    }
  }

  private notePublication = (publishedWallMs: number, sourceChanged: boolean, writerReason: string): void => {
    if (publishedWallMs > this.latestPublicationMs) {
      this.latestPublicationMs = publishedWallMs;
      this.publicationCount++;
      if (writerReason !== this.writerReason) {
        this.writerReason = writerReason;
        this.reasonEntries.set(writerReason, (this.reasonEntries.get(writerReason) ?? 0) + 1);
      }
    }
    if (sourceChanged && this.onSourceChanged !== undefined) {
      this.onSourceChanged();
    }
  };

  private logPoll(state: string, nowMs: number): void {
    const leaseTransition = state !== this.lastPollState &&
      (state === 'REGRESSION_IGNORED' || state === 'EXPIRED' || state === 'OUT_OF_ORDER');
    this.lastPollState = state;
    if (nowMs < 0 || (!leaseTransition && this.lastDiagnosticMs >= 0 && nowMs - this.lastDiagnosticMs < 10000)) {
      return;
    }
    this.lastDiagnosticMs = nowMs;
    const count = this.countWrites;
    const writes: number = count === undefined ? 0 : count() - this.initialWrites;
    const entries: string[] = [];
    this.reasonEntries.forEach((numberOfEntries: number, reason: string): void => {
      entries.push(reason + '=' + numberOfEntries.toString());
    });
    hilog.info(0x0001, 'PilotFile',
      'state=%{public}s published_wall_ms=%{public}s publications=%{public}d ble_no_response_frames=%{public}d writer_reason=%{public}s reason_entries=%{public}s',
      state, this.latestPublicationMs.toString(), this.publicationCount, writes, this.writerReason || 'UNKNOWN',
      entries.join(','));
  }

  private async close(file: fileIo.File): Promise<void> {
    try {
      await fileIo.close(file);
    } catch (_) {
      // Descriptor lifecycle is scoped to a single selected document.
    }
  }

  private isPermissionError(code: number): boolean {
    return code === 201 || code === 13900001 || code === 13900012;
  }

  private isTransientIoError(code: number): boolean {
    return code === 13900002 || code === 13900004 || code === 13900005 || code === 13900008 ||
      code === 13900010 || code === 13900011 || code === 13900014 || code === 13900015 || code === 13900042;
  }

  private async openFresh(session: number): Promise<fileIo.File | null> {
    const fresh: fileIo.File = await fileIo.open(this.uri, fileIo.OpenMode.READ_ONLY);
    if (session !== this.session) {
      await this.close(fresh);
      return null;
    }
    const previous = this.file;
    this.file = fresh;
    this.fileSession = session;
    if (previous !== null && previous.fd !== fresh.fd) {
      await this.close(previous);
    }
    return fresh;
  }

  private async poll(session: number): Promise<void> {
    if (session !== this.session || this.uri.length === 0 || this.inFlight) {
      return;
    }
    this.inFlight = true;
    this.lastPollStartMs = monotonicMs();
    let tornRead: boolean = false;
    try {
      let fallback: boolean = false;
      try {
        if ((await this.openFresh(session)) === null) {
          return;
        }
      } catch (e) {
        if (session !== this.session) {
          return;
        }
        if (!this.isPermissionError((e as BusinessError).code)) {
          throw e as Error;
        }
        // Under lockscreen/background the temporary URI grant can lapse while the persisted policy remains valid.
        let reopened: boolean = false;
        const reactivate = this.reactivate;
        if (reactivate !== undefined) {
          try {
            if (await reactivate() && session === this.session) {
              if ((await this.openFresh(session)) === null) {
                return;
              }
              reopened = true;
            }
          } catch (_) {
            reopened = false;
          }
        }
        if (!reopened) {
          if (this.file === null || this.fileSession !== session) {
            throw e as Error;
          }
          // Picker may revoke permission to reopen when the UI goes into the
          // background. The previously opened read-only FD can still work.
          fallback = true;
        }
      }
      const selected = this.file;
      if (selected === null || session !== this.session) {
        return;
      }
      fileIo.lseek(selected.fd, 0, fileIo.WhenceType.SEEK_SET);
      const input: Uint8Array = new Uint8Array(MAX_BYTES + 1);
      let count: number = 0;
      while (count < input.length) {
        const chunk: ArrayBuffer = new ArrayBuffer(input.length - count);
        const bytesRead: number = await fileIo.read(selected.fd, chunk);
        if (session !== this.session) {
          return;
        }
        if (bytesRead === 0) {
          break; // EOF, not simply a short read.
        }
        if (bytesRead < 0 || bytesRead > chunk.byteLength) {
          throw new Error('invalid shared document read length');
        }
        input.set(new Uint8Array(chunk, 0, bytesRead), count);
        count += bytesRead;
      }
      this.consecutiveErrors = 0;
      const suffix: string = fallback ? '；系统暂不允许重开，如不更新请重新选择' : '';
      const nowMs: number = monotonicMs();
      let state: string = 'EMPTY';
      if (count > MAX_BYTES) {
        this.tornRetryCount = 0;
        state = 'OVERSIZE';
        const hadSource = this.policy.hasFreshSource(nowMs);
        this.policy.expire();
        if (hadSource && this.onSourceChanged !== undefined) {
          this.onSourceChanged();
        }
        this.report('共享文件超出 4 KB，请选择桥接版生成的灯态文件' + suffix, true);
      } else if (count === 0) {
        tornRead = this.latestPublicationMs > 0;
        this.report('共享文件为空，等待红绿灯领航写入' + suffix, true);
      } else {
        const payload: string = util.TextDecoder.create('utf-8').decodeToString(input.subarray(0, count));
        const wallNowMs: number = Date.now();
        const result: SharedPilotResult = this.policy.acceptSharedFile(payload, wallNowMs, nowMs, this.notePublication);
        const writerStalled: boolean = this.latestPublicationMs > 0 && wallNowMs - this.latestPublicationMs >= WRITER_FROZEN_MS;
        switch (result) {
          case SharedPilotResult.VALID:
            this.tornRetryCount = 0;
            state = 'VALID'; this.report('共享文件数据有效' + suffix, true); break;
          case SharedPilotResult.REGRESSION_IGNORED:
            this.tornRetryCount = 0;
            state = 'REGRESSION_IGNORED'; this.report('共享文件数据有效' + suffix, true); break;
          case SharedPilotResult.EXPIRED:
            this.tornRetryCount = 0;
            state = 'EXPIRED';
            this.report((writerStalled ? WRITER_FROZEN_HINT : '共享文件数据已过期，等待新灯态') + suffix, true); break;
          case SharedPilotResult.WAITING:
            this.tornRetryCount = 0;
            state = 'WAITING';
            this.report((writerStalled ? WRITER_FROZEN_HINT : '共享文件已连接，等待有效数据') + suffix, true); break;
          case SharedPilotResult.OUT_OF_ORDER:
            this.tornRetryCount = 0;
            state = 'OUT_OF_ORDER';
            if (!this.policy.hasFreshSource(nowMs)) {
              this.report((writerStalled ? WRITER_FROZEN_HINT : '共享文件数据已过期，等待新灯态') + suffix, true);
            }
            break;
          default:
            tornRead = true;
            state = 'INVALID'; this.report('共享文件尚无完整灯态格式' + suffix, true); break;
        }
      }
      this.logPoll(state, nowMs);
    } catch (e) {
      if (session === this.session) {
        const error = e as BusinessError;
        const code: number = error.code ?? -1;
        const permission: boolean = this.isPermissionError(code);
        if (!permission && this.isTransientIoError(code) && this.consecutiveErrors + 1 < MAX_CONSECUTIVE_IO_ERRORS) {
          this.consecutiveErrors++;
          this.report('共享文件读取重试中（' + this.consecutiveErrors + '）', true);
        } else {
          const status: string = permission ? '无权读取共享文件，请重新选择授权' :
            '无法读取共享文件，请重新选择本机文件';
          const listener = this.listener;
          this.stop();
          if (listener !== null) {
            listener(status, false);
          }
        }
      }
    } finally {
      const file = this.file;
      if (file !== null && this.fileSession !== this.session) {
        this.file = null;
        await this.close(file);
      }
      this.inFlight = false;
      if (this.uri.length > 0) {
        const current: number = this.session;
        const immediate: boolean = session !== current || this.pendingNudge;
        this.pendingNudge = false;
        let nextDelay: number = POLL_MS;
        if (immediate) {
          nextDelay = 0;
        } else if (tornRead && this.tornRetryCount < MAX_TORN_RETRIES) {
          this.tornRetryCount++;
          nextDelay = TORN_RETRY_MS;
        }
        this.timer = setTimeout(() => {
          this.timer = -1;
          this.poll(current);
        }, nextDelay);
      }
    }
  }
}
