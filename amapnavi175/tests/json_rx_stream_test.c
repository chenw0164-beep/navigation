// Run with: tcc -run amapnavi175/tests/json_rx_stream_test.c
#include "../json_rx_stream.h"
#include <assert.h>
#include <stdio.h>

static JsonRxStream stream;
static char output[JSON_RX_BYTES];
static uint32_t received;
static const char cruise[] =
    "{\"v\":2,\"status\":\"cruise_only\",\"clock\":\"12:00\",\"tl_src\":2,\"tl_s\":15,\"tl_status\":2,\"tl_ttl_ms\":4200}";

static uint32_t feed(const char* text, uint32_t now) {
  return jsonRxFeed(&stream, (const uint8_t*)text, strlen(text), now);
}
static void expect(const char* text, uint32_t when) {
  assert(jsonRxPop(&stream, output, &received));
  assert(strcmp(output, text) == 0 && received == when);
}
static void empty(void) {
  assert(!jsonRxPop(&stream, output, &received));
}

int main(void) {
  // Cut the previous phone's write at every possible boundary, even inside a quoted value.
  for (size_t cut = 1; cut < strlen(cruise); ++cut) {
    assert(jsonRxFeed(&stream, (const uint8_t*)cruise, cut, 1) == 0);
    jsonRxReset(&stream);
    assert(feed(cruise, 50) == 0);
    expect(cruise, 50);
    empty();
  }
  // Two complete objects followed by a partial object in one ATT write.
  assert(feed("{\"a\":1}{\"b\":\"escaped \\\" and }\"}{\"c\":", 100) == 0);
  expect("{\"a\":1}", 100);
  assert(feed("{\"d\":2}}", 120) == 0);
  expect("{\"b\":\"escaped \\\" and }\"}", 100);
  expect("{\"c\":{\"d\":2}}", 120);
  empty();

  // An entire queued packet and a partial must both be discarded on disconnect.
  assert(feed("{\"v\":3}{\"v\":", 200) == 0);
  jsonRxReset(&stream);
  empty();
  assert(feed(cruise, 210) == 0);
  expect(cruise, 210);

  // Queue overflow reports actual discarded documents, then accepts new writes.
  assert(feed("{}{}{}{}{}", 250) == 2);
  for (int i = 0; i < 3; ++i) expect("{}", 250);
  empty();
  assert(feed("  \r\n{}", 260) == 0);
  expect("{}", 260);

  // 899 bytes plus NUL fit. Oversized objects and quoted braces never
  // fabricate a nested packet; the next intact object is still delivered.
  char large[JSON_RX_BYTES + 8];
  memset(large, ' ', sizeof(large));
  large[0] = '{';
  large[JSON_RX_BYTES - 2] = '}';
  large[JSON_RX_BYTES - 1] = 0;
  assert(feed(large, 300) == 0);
  expect(large, 300);
  large[JSON_RX_BYTES - 2] = ' ';
  large[JSON_RX_BYTES - 1] = '}';
  large[JSON_RX_BYTES] = 0;
  assert(feed(large, 310) == 1);
  assert(feed(cruise, 311) == 0);
  expect(cruise, 311);

  // Abandoned assembly expires without disconnecting, even at millis rollover.
  assert(feed("{", UINT32_MAX - 2499u) == 0);
  assert(feed(cruise, 2500u) == 1);
  expect(cruise, 2500u);
  printf("PASS: all 97 reconnect cuts, multi-packet ATT, quoted/nested input, queue overflow, "
         "899/900 byte limit, timestamp preservation and rollover.\n");
  return 0;
}
