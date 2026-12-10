#pragma once

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <string.h>

enum { JSON_RX_BYTES = 900, JSON_RX_SLOTS = 4, JSON_RX_ASSEMBLY_MS = 5000 };

// One slot assembles the current object. Completed slots wait for the display loop.
typedef struct {
  char packet[JSON_RX_SLOTS][JSON_RX_BYTES];
  uint16_t size[JSON_RX_SLOTS];
  uint32_t completedMs[JSON_RX_SLOTS];
  uint16_t length;
  uint32_t depth;
  uint32_t startedMs;
  uint8_t head;
  uint8_t tail;
  bool quoted;
  bool escaped;
  bool oversized;
} JsonRxStream;

static inline void jsonRxDiscardPartial(JsonRxStream* rx) {
  rx->length = 0;
  rx->depth = 0;
  rx->quoted = rx->escaped = rx->oversized = false;
}

static inline void jsonRxReset(JsonRxStream* rx) {
  rx->head = rx->tail = 0;
  jsonRxDiscardPartial(rx);
}

// Return the number of records discarded. A stalled partial affects this parser only.
static inline uint32_t jsonRxFeed(JsonRxStream* rx, const uint8_t* bytes, size_t count, uint32_t now) {
  uint32_t dropped = 0;
  if (rx->depth != 0 && (uint32_t)(now - rx->startedMs) >= JSON_RX_ASSEMBLY_MS) {
    jsonRxDiscardPartial(rx);
    ++dropped;
  }
  for (size_t i = 0; i < count; ++i) {
    const char ch = (char)bytes[i];
    if (rx->depth == 0) {
      if (ch != '{') continue;
      rx->startedMs = now;
    }
    if (rx->length < JSON_RX_BYTES - 1) rx->packet[rx->head][rx->length++] = ch;
    else rx->oversized = true;

    if (rx->quoted) {
      if (rx->escaped) rx->escaped = false;
      else if (ch == '\\') rx->escaped = true;
      else if (ch == '"') rx->quoted = false;
    } else if (ch == '"') {
      rx->quoted = true;
    } else if (ch == '{') {
      ++rx->depth;
    } else if (ch == '}' && --rx->depth == 0) {
      const uint8_t next = (rx->head + 1) % JSON_RX_SLOTS;
      if (rx->oversized || next == rx->tail) {
        ++dropped;
      } else {
        rx->packet[rx->head][rx->length] = '\0';
        rx->size[rx->head] = rx->length + 1;
        rx->completedMs[rx->head] = now;
        rx->head = next;
      }
      rx->length = 0;
      rx->oversized = false;
    }
  }
  return dropped;
}

static inline bool jsonRxPop(JsonRxStream* rx, char* dest, uint32_t* receivedMs) {
  if (rx->head == rx->tail) return false;
  memcpy(dest, rx->packet[rx->tail], rx->size[rx->tail]);
  *receivedMs = rx->completedMs[rx->tail];
  rx->tail = (rx->tail + 1) % JSON_RX_SLOTS;
  return true;
}
