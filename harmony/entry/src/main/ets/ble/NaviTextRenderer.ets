/**
 * 中文文字 -> 2-bit 4 级灰度位图渲染与 FFE2 分片编码器。
 *
 * 与 ESP32 1.75" 固件（amapnavi175/navi_bitmap.cpp）逐字节对齐：
 *   - 24 字节小端包头：Magic "NB"(0x4E, 0x42), ver=2(2bpp), type=1, areaId, flags,
 *     x, y, w, h, fg, bg, chunkIdx, chunkTotal, payloadLen
 *   - 像素格式：行优先、MSB-first、2 bit/pixel（每字节 4 像素，灰度 0..3）
 *   - 分片步长：每片固定 480 B（NAVI_CHUNK_PAYLOAD），总包最大 504 B
 *   - 区域上限：2048 B（NAVI_AREA_MAX_BYTES）
 */
import { LengthMetricsUnit } from '@kit.ArkUI';

export const FFE2_HEADER_BYTES: number = 24;
export const FFE2_CHUNK_PAYLOAD: number = 480;
export const FFE2_AREA_MAX_BYTES: number = 2048;

export const FFE2_FLAG_LAST: number = 0x01;
export const FFE2_FLAG_CLEAR: number = 0x02;

export const FFE2_AREA_ROAD: number = 1;
export const FFE2_AREA_NEXT_ROAD: number = 2;
export const FFE2_AREA_TITLE: number = 4;

const SUPERSAMPLE: number = 2;
const ELLIPSIS: string = '...';

export class Bitmap2Bit {
  width: number = 0;
  height: number = 0;
  mask: Uint8Array = new Uint8Array(0);

  constructor(width: number, height: number, mask: Uint8Array) {
    this.width = width;
    this.height = height;
    this.mask = mask;
  }

  isEmpty(): boolean {
    return this.width <= 0 || this.height <= 0 || this.mask.length === 0;
  }
}

export interface TextAreaSpec {
  areaId: number;
  x: number;
  y: number;
  maxWidth: number;
  height: number;
  textSizePx: number;
  bold: boolean;
  fg565: number;
  bg565: number;
}

export const ROAD_AREA_SPEC: TextAreaSpec = {
  areaId: FFE2_AREA_ROAD,
  x: 140,
  y: 9,
  maxWidth: 230,
  height: 22,
  textSizePx: 20,
  bold: true,
  fg565: 0xFFFF,
  bg565: 0x0000
};

export const NEXT_ROAD_AREA_SPEC: TextAreaSpec = {
  areaId: FFE2_AREA_NEXT_ROAD,
  x: 115,
  y: 104,
  maxWidth: 210,
  height: 24,
  textSizePx: 20,
  bold: true,
  fg565: 0xFFFF,
  bg565: 0x0000
};

export const TITLE_AREA_SPEC: TextAreaSpec = {
  areaId: FFE2_AREA_TITLE,
  x: 0,
  y: 0,
  maxWidth: 256,
  height: 32,
  textSizePx: 26,
  bold: true,
  fg565: 0xFFFF,
  bg565: 0x0000
};

function writeUint16LE(buf: Uint8Array, offset: number, value: number): void {
  const v: number = Math.max(0, Math.min(0xFFFF, Math.floor(value)));
  buf[offset] = v & 0xFF;
  buf[offset + 1] = (v >> 8) & 0xFF;
}

/**
 * 将高分辨率 RGBA 缓冲区（srcW x srcH）自适应降采样为目标尺寸（outW x outH）的 2-bit 灰度位图。
 * 使用 Alpha 通道覆盖率均值量化为 0..3 级灰度（MSB-first，每字节 4 像素）。
 */
export function rgbaTo2BitMask(
  rgba: Uint8ClampedArray | Uint8Array,
  srcW: number,
  srcH: number,
  outW: number,
  outH: number
): Bitmap2Bit {
  if (srcW <= 0 || srcH <= 0 || outW <= 0 || outH <= 0 || rgba.length < srcW * srcH * 4) {
    return new Bitmap2Bit(0, 0, new Uint8Array(0));
  }
  const bytesPerRow: number = (outW + 3) >> 2;
  const totalBytes: number = bytesPerRow * outH;
  if (totalBytes <= 0 || totalBytes > FFE2_AREA_MAX_BYTES) {
    return new Bitmap2Bit(0, 0, new Uint8Array(0));
  }
  const mask: Uint8Array = new Uint8Array(totalBytes);
  const scaleX: number = srcW / outW;
  const scaleY: number = srcH / outH;
  for (let oy: number = 0; oy < outH; oy++) {
    const rowBase: number = oy * bytesPerRow;
    const sy0: number = Math.floor(oy * scaleY);
    const sy1: number = Math.min(srcH, Math.max(sy0 + 1, Math.floor((oy + 1) * scaleY)));
    for (let ox: number = 0; ox < outW; ox++) {
      const sx0: number = Math.floor(ox * scaleX);
      const sx1: number = Math.min(srcW, Math.max(sx0 + 1, Math.floor((ox + 1) * scaleX)));
      let alphaSum: number = 0;
      let samples: number = 0;
      for (let sy: number = sy0; sy < sy1; sy++) {
        const rowOffset: number = sy * srcW * 4;
        for (let sx: number = sx0; sx < sx1; sx++) {
          alphaSum += rgba[rowOffset + sx * 4 + 3];
          samples++;
        }
      }
      const avgAlpha: number = samples > 0 ? Math.floor((alphaSum + (samples >> 1)) / samples) : 0;
      const level: number = Math.min(3, Math.max(0, Math.floor((avgAlpha * 3 + 127) / 255)));
      if (level > 0) {
        const byteIdx: number = rowBase + (ox >> 2);
        const shift: number = 6 - ((ox & 3) << 1);
        mask[byteIdx] = mask[byteIdx] | (level << shift);
      }
    }
  }
  return new Bitmap2Bit(outW, outH, mask);
}

/** 生成清除指定区域显示缓冲的 FFE2 24 字节控制包 */
export function encodeClearPacket(areaId: number): Uint8Array {
  const pkt: Uint8Array = new Uint8Array(FFE2_HEADER_BYTES);
  pkt[0] = 0x4E; // 'N'
  pkt[1] = 0x42; // 'B'
  pkt[2] = 2;    // version = 2bpp
  pkt[3] = 1;    // type = text bitmap
  pkt[4] = areaId & 0xFF;
  pkt[5] = FFE2_FLAG_LAST | FFE2_FLAG_CLEAR;
  writeUint16LE(pkt, 18, 0); // idx
  writeUint16LE(pkt, 20, 1); // total
  writeUint16LE(pkt, 22, 0); // plen
  return pkt;
}

/** 将 2-bit 位图按 480 B 步长编码为一个或多个 FFE2 完整数据帧（24 B 头 + payload） */
export function encodeAreaPackets(spec: TextAreaSpec, bitmap: Bitmap2Bit): Array<Uint8Array> {
  if (bitmap.isEmpty() || bitmap.mask.length > FFE2_AREA_MAX_BYTES) {
    return [];
  }
  const totalBytes: number = bitmap.mask.length;
  const totalChunks: number = Math.ceil(totalBytes / FFE2_CHUNK_PAYLOAD);
  const packets: Array<Uint8Array> = [];
  for (let idx: number = 0; idx < totalChunks; idx++) {
    const start: number = idx * FFE2_CHUNK_PAYLOAD;
    const end: number = Math.min(start + FFE2_CHUNK_PAYLOAD, totalBytes);
    const plen: number = end - start;
    const pkt: Uint8Array = new Uint8Array(FFE2_HEADER_BYTES + plen);
    pkt[0] = 0x4E;
    pkt[1] = 0x42;
    pkt[2] = 2;
    pkt[3] = 1;
    pkt[4] = spec.areaId & 0xFF;
    pkt[5] = idx === totalChunks - 1 ? FFE2_FLAG_LAST : 0;
    writeUint16LE(pkt, 6, spec.x);
    writeUint16LE(pkt, 8, spec.y);
    writeUint16LE(pkt, 10, bitmap.width);
    writeUint16LE(pkt, 12, bitmap.height);
    writeUint16LE(pkt, 14, spec.fg565);
    writeUint16LE(pkt, 16, spec.bg565);
    writeUint16LE(pkt, 18, idx);
    writeUint16LE(pkt, 20, totalChunks);
    writeUint16LE(pkt, 22, plen);
    pkt.set(bitmap.mask.subarray(start, end), FFE2_HEADER_BYTES);
    packets.push(pkt);
  }
  return packets;
}

/** 按像素宽度裁剪超长单行字符串并附加 "..."，不破坏代理对 */
export function fitTextToWidth(text: string, maxWidthPx: number, measure: (s: string) => number): string {
  if (text.length === 0 || maxWidthPx <= 0) return '';
  if (measure(text) <= maxWidthPx) return text;
  const chars: string[] = Array.from(text);
  const ellipsisW: number = measure(ELLIPSIS);
  if (ellipsisW >= maxWidthPx) return '';
  let lo: number = 0;
  let hi: number = chars.length;
  while (lo < hi) {
    const mid: number = (lo + hi + 1) >> 1;
    const candidate: string = chars.slice(0, mid).join('') + ELLIPSIS;
    if (measure(candidate) <= maxWidthPx) {
      lo = mid;
    } else {
      hi = mid - 1;
    }
  }
  return lo > 0 ? chars.slice(0, lo).join('') + ELLIPSIS : '';
}

/** 归一化路名/标题文本：空白或 "-" 视为空 */
export function normalizeBitmapText(raw: string): string {
  const trimmed: string = raw.trim();
  return trimmed.length === 0 || trimmed === '-' ? '' : trimmed;
}

/**
 * 使用 HarmonyOS OffscreenCanvas 以 2x 超采样渲染单行中文文字为 2-bit 灰度位图。
 * 在无图形运行时的主机测试环境下安全返回空位图。
 */
export function renderTextBitmap(rawText: string, spec: TextAreaSpec): Bitmap2Bit {
  const text: string = normalizeBitmapText(rawText);
  if (text.length === 0 || spec.maxWidth <= 0 || spec.height <= 0) {
    return new Bitmap2Bit(0, 0, new Uint8Array(0));
  }
  try {
    const maxWHi: number = spec.maxWidth * SUPERSAMPLE;
    const heightHi: number = spec.height * SUPERSAMPLE;
    const edgeInset: number = SUPERSAMPLE * 2;
    const fontStr: string = (spec.bold ? 'bold ' : '') + Math.round(spec.textSizePx * SUPERSAMPLE) + 'px sans-serif';

    const measureCanvas = new OffscreenCanvas(maxWHi, heightHi, LengthMetricsUnit.PX);
    const measureCtx = measureCanvas.getContext('2d', new RenderingContextSettings(true));
    if (measureCtx === undefined || measureCtx === null) {
      return new Bitmap2Bit(0, 0, new Uint8Array(0));
    }
    measureCtx.font = fontStr;
    const fitted: string = fitTextToWidth(text, Math.max(1, maxWHi - edgeInset * 2),
      (candidate: string): number => measureCtx.measureText(candidate).width);
    if (fitted.length === 0) {
      return new Bitmap2Bit(0, 0, new Uint8Array(0));
    }
    const textWHi: number = Math.ceil(measureCtx.measureText(fitted).width + edgeInset * 2);
    const outW: number = Math.max(1, Math.min(spec.maxWidth, Math.ceil(textWHi / SUPERSAMPLE)));
    const canvasW: number = outW * SUPERSAMPLE;

    const drawCanvas = new OffscreenCanvas(canvasW, heightHi, LengthMetricsUnit.PX);
    const ctx = drawCanvas.getContext('2d', new RenderingContextSettings(true));
    if (ctx === undefined || ctx === null) {
      return new Bitmap2Bit(0, 0, new Uint8Array(0));
    }
    ctx.clearRect(0, 0, canvasW, heightHi);
    ctx.font = fontStr;
    ctx.fillStyle = '#000000';
    ctx.textAlign = 'left';
    ctx.textBaseline = 'middle';
    if (spec.bold) {
      ctx.strokeStyle = '#000000';
      ctx.lineWidth = 0.8;
      ctx.strokeText(fitted, edgeInset, heightHi / 2);
    }
    ctx.fillText(fitted, edgeInset, heightHi / 2);

    const img = ctx.getImageData(0, 0, canvasW, heightHi);
    return rgbaTo2BitMask(img.data, img.width, img.height, outW, spec.height);
  } catch (_) {
    return new Bitmap2Bit(0, 0, new Uint8Array(0));
  }
}

const AREA_REFRESH_MS: number = 3000;

/**
 * 管理 FFE2 文字区域（area1 当前道路 / area2 下一道路 / area4 待机标题）的去重、3 秒兜底重推与清屏。
 * 接收自定义渲染函数便于主机测试注入确定性位图。
 */
export class TextAreaSync {
  private lastText: Map<number, string> = new Map<number, string>();
  private lastSentMs: Map<number, number> = new Map<number, number>();
  private renderer: (text: string, spec: TextAreaSpec) => Bitmap2Bit;

  constructor(renderer: (text: string, spec: TextAreaSpec) => Bitmap2Bit = renderTextBitmap) {
    this.renderer = renderer;
  }

  reset(): void {
    this.lastText.clear();
    this.lastSentMs.clear();
  }

  /** 根据文本变化或 3 秒无 ACK 兜底周期生成要推送的 FFE2 帧；无变化返回空数组 */
  buildAreaUpdate(spec: TextAreaSpec, rawText: string, nowMs: number, force: boolean = false): Array<Uint8Array> {
    const text: string = normalizeBitmapText(rawText);
    const prev: string | undefined = this.lastText.get(spec.areaId);
    const prevAt: number = this.lastSentMs.get(spec.areaId) ?? -1;
    const textChanged: boolean = prev === undefined || prev !== text;
    const dueRefresh: boolean = text.length > 0 && (prevAt < 0 || nowMs < prevAt || nowMs - prevAt >= AREA_REFRESH_MS);
    if (!force && !textChanged && !dueRefresh) {
      return [];
    }
    this.lastText.set(spec.areaId, text);
    this.lastSentMs.set(spec.areaId, nowMs);
    if (text.length === 0) {
      return textChanged || force ? [encodeClearPacket(spec.areaId)] : [];
    }
    const bitmap: Bitmap2Bit = this.renderer(text, spec);
    if (bitmap.isEmpty()) {
      return [];
    }
    return encodeAreaPackets(spec, bitmap);
  }

  buildNavigationAreas(road: string, nextRoad: string, nowMs: number, force: boolean = false): Array<Uint8Array> {
    const out: Array<Uint8Array> = [];
    for (const pkt of this.buildAreaUpdate(ROAD_AREA_SPEC, road, nowMs, force)) {
      out.push(pkt);
    }
    for (const pkt of this.buildAreaUpdate(NEXT_ROAD_AREA_SPEC, nextRoad, nowMs, force)) {
      out.push(pkt);
    }
    return out;
  }

  clearNavigationAreas(nowMs: number): Array<Uint8Array> {
    const out: Array<Uint8Array> = [];
    for (const spec of [ROAD_AREA_SPEC, NEXT_ROAD_AREA_SPEC]) {
      const prev: string | undefined = this.lastText.get(spec.areaId);
      if (prev !== undefined && prev.length > 0) {
        this.lastText.set(spec.areaId, '');
        this.lastSentMs.set(spec.areaId, nowMs);
        out.push(encodeClearPacket(spec.areaId));
      }
    }
    return out;
  }
}
