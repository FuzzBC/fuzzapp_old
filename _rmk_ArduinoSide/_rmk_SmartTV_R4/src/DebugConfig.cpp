#include "DebugConfig.h"

namespace DBG {

uint16_t NormalMask  = 0;
uint16_t VerboseMask = 0;
uint32_t EnabledSinceMs = 0;

void Set(Module m, bool normal, bool verbose) {
    if (m < 0 || m >= MOD_COUNT) return;
    bool wasOn = AnyOn();
    uint16_t mask = (uint16_t)1 << m;
    if (normal)  NormalMask  |= mask; else NormalMask  &= ~mask;
    if (verbose) VerboseMask |= mask; else VerboseMask &= ~mask;
    if (!wasOn && AnyOn()) EnabledSinceMs = millis();
}

void ClearAll() {
    NormalMask = 0;
    VerboseMask = 0;
}

} // namespace DBG
