#pragma once
#include <stdint.h>

struct TouchEvent {
  bool tap;
  bool doubleTap;
  bool longPress;   // 按住 >=700ms 且没滑动
  bool hold3s;      // 按住 >=3000ms 且没滑动 (关机)
  bool swipeLeft;
  bool swipeRight;
  bool swipeUp;
  bool swipeDown;
  bool pinchStart;         // 双指缩放开始（锁定基准缩放）
  uint16_t pinchScaleX100; // 相对 pinchStart 的累计缩放比例*100 (25..400, 0=无变化)
  bool pinchEnd;           // 双指缩放松手结束
  int16_t x, y;
};

void touchBegin();
bool touchPoll(TouchEvent& ev);   // 有手势时返回 true
