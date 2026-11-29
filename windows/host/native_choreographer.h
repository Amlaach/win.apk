// native_choreographer.h -- the NDK's AChoreographer for an app's native code
// (native_choreographer.cpp says how it is paced here).

#pragma once

namespace winapk::host {

// The guest-callable libandroid functions AChoreographer_* and AChoreographerFrameCallbackData_*, by
// name; null for other names.
void* native_choreographer_resolve(const char* name);

}  // namespace winapk::host
