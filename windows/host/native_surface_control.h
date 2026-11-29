// native_surface_control.h -- the NDK's ASurfaceControl and ASurfaceTransaction for an app's native
// code (native_surface_control.cpp says what they do here).

#pragma once

namespace winapk::host {

// The guest-callable libandroid functions ASurfaceControl_*, ASurfaceTransaction_* and
// ASurfaceTransactionStats_*, by name; null for other names.
void* native_surface_control_resolve(const char* name);

}  // namespace winapk::host
