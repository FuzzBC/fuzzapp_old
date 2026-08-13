#include "DebugConfig.h"

namespace DBG {

uint16_t NormalMask  = 0;
uint16_t VerboseMask = 0;

void Set(Module m, bool normal, bool verbose) {
    if (m < 0 || m >= MOD_COUNT) return;
    uint16_t mask = (uint16_t)1 << m;
    if (normal)  NormalMask  |= mask; else NormalMask  &= ~mask;
    if (verbose) VerboseMask |= mask; else VerboseMask &= ~mask;
}

} // namespace DBG
