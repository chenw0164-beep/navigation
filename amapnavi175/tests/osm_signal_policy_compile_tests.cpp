#include "../osm_signal_policy.h"

static constexpr bool testOsmSignalPolicy() {
  OsmSignalApproach s{};
  if (osmSignalDistance(s, 0u) != -1) return false;

  osmSignalReceive(s, 145, 4000, 1000u);
  if (osmSignalDistance(s, 1000u) != 145) return false;
  if (osmSignalDistance(s, 4999u) != 145) return false;
  if (osmSignalDistance(s, 5000u) != -1) return false;

  osmSignalReceive(s, 80, 99999, 2000u);
  if (osmSignalDistance(s, 6999u) != 80) return false;
  if (osmSignalDistance(s, 7000u) != -1) return false;

  osmSignalReceive(s, 42, 4000, 0xFFFFF800u);
  if (osmSignalDistance(s, 0xFFFFFC00u) != 42) return false;
  if (osmSignalDistance(s, 0x00000100u) != 42) return false;
  if (osmSignalDistance(s, 0x000007A0u) != -1) return false;

  osmSignalReceive(s, -1, 4000, 10000u);
  if (osmSignalDistance(s, 10000u) != -1) return false;
  osmSignalReceive(s, 501, 4000, 10000u);
  if (osmSignalDistance(s, 10000u) != -1) return false;
  osmSignalReceive(s, 100, 0, 10000u);
  if (osmSignalDistance(s, 10000u) != -1) return false;

  return true;
}

static_assert(testOsmSignalPolicy(), "OsmSignalApproach policy failed");

int main() { return 0; }
