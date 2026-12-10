#include "display.h"

#include <Arduino.h>
#include "panel_rgb.h"

static uint8_t s_blPercent = 100;

void displayBegin() {
  panelBegin();
  if (!gfx->begin()) {
    Serial.println("[LCD] framebuffer init failed");
  }
  backlightSet(100);
  Serial.printf("[LCD] display ready, panel %dx%d ui %dx%d\n", PANEL_W, PANEL_H, SCREEN_W, SCREEN_H);
}

void backlightSet(uint8_t percent) {
  if (percent > 100) percent = 100;
  s_blPercent = percent;
  panelSetBacklight(percent);
}

uint8_t backlightGet() { return s_blPercent; }
