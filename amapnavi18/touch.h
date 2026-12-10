#pragma once
#include <stdint.h>

struct TouchEvent {
  bool tap;
  bool longPress;   // 按住 >=700ms 且没滑动
  bool hold3s;      // 按住 >=3000ms 且没滑动 (关机)
  bool swipeLeft;
  bool swipeRight;
  bool swipeUp;
  bool swipeDown;
  int16_t x, y;
};

void touchBegin();
bool touchPoll(TouchEvent& ev);   // 有手势时返回 true
