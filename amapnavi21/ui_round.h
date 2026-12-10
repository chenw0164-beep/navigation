#pragma once
#include "navi_data.h"
#include "board_pins.h"

enum UiPage { UI_STANDBY = 0, UI_NAV = 1, UI_ARRIVED = 2, UI_ROADMAP = 3, UI_SPEEDO = 4 };

void uiBegin();
void uiRender(const NavData& nav, bool connected, UiPage page);
void uiForceRedraw();
void uiSetEndArrival(bool arrival);   // 结束页文案: true=已到达 false=导航结束
void uiToggleTheme();
bool uiIsDark();
