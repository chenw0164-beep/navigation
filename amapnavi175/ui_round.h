#pragma once
#include "navi_data.h"
#include "board_pins.h"
#include "navigation_end_policy.h"

void uiBegin();
void uiRender(const NavData& nav, bool connected, UiPage page);
void uiForceRedraw();
void uiSetEndArrival(bool arrival);   // 结束页文案: true=已到达 false=导航结束
void uiToggleTheme();
void uiSetDark(bool dark);
bool uiIsDark();
void uiUpdateOverspeedEdgeGlow(uint8_t targetLevel, bool immediateReset = false);
