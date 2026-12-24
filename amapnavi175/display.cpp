#include "display.h"

#include <Arduino.h>
#include "panel_co5300.h"

static uint8_t s_blPercent = 100;

void displayBegin() {
  panelBegin();
  if (!gfx->begin()) {
    Serial.println("[LCD] framebuffer init failed");
  }
  backlightSet(100);
  Serial.printf("[LCD] display ready, %dx%d (logical %dx%d)\n",
                PANEL_W, PANEL_H, SCREEN_W, SCREEN_H);
}

void backlightSet(uint8_t percent) {
  if (percent > 100) percent = 100;
  s_blPercent = percent;
  if (gfx != nullptr) gfx->waitFlushDone();
  panelSetBacklight(percent);
}

uint8_t backlightGet() { return s_blPercent; }
