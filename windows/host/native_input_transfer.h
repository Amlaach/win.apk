// native_input_transfer.h -- the NDK's AInputTransferToken and AInputReceiver for an app's native code
// (native_input_transfer.cpp says what they do here).

#pragma once

namespace winapk::host {

// The guest-callable libandroid functions AInputTransferToken_*, AInputReceiver*_* and
// AInputEvent_toJava, by name; null for other names.
void* native_input_transfer_resolve(const char* name);

}  // namespace winapk::host
