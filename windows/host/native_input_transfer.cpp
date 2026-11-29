// native_input_transfer.cpp -- the NDK's AInputTransferToken and AInputReceiver (libandroid, API 35).
//
// On Android 15 a process can receive the input of a surface it owns on a thread of its own: it wraps a
// window's InputTransferToken (AInputTransferToken_fromJava) and asks the window manager for an input
// channel on a SurfaceControl (AInputReceiver_create*InputReceiver), whose motion and key events reach the
// callbacks it set. Chromium's viz takes the browser's touches this way when the platform offers it
// (InputUtils.isTransferInputToVizSupported, API 35): it loads these functions by name and calls them.
//
// Win.apk has no window manager that routes input to a surface: every event reaches the activity's views
// in the app's own process (TouchDispatcher), which is where Chrome reads it otherwise. So a token wraps
// its Java object, as the NDK's does, and a receiver cannot be made: the create calls answer null, the
// NDK's answer when the window manager refuses one, and the app keeps taking input from its views.

#include "native_input_transfer.h"

#include <string>
#include <unordered_map>

#include <jni.h>

#include "winapk/guest_abi.h"
#include "winapk/guest_jni.h"

namespace winapk::host {

namespace {

struct TransferToken {
    uint32_t magic = 0x4e4b5454;  // 'TTKN'
    jobject token = nullptr;      // global reference to the android.window.InputTransferToken
};

struct ReceiverCallbacks {
    uint32_t magic = 0x53424352;  // 'RCBS'
    void* context = nullptr;
    void* motion = nullptr;
    void* key = nullptr;
};

JavaVM* g_vm = nullptr;

TransferToken* token_of(void* p) {
    auto* t = static_cast<TransferToken*>(p);
    return t && t->magic == 0x4e4b5454 ? t : nullptr;
}

WINAPK_GUEST_ABI void* AInputTransferToken_fromJava(JNIEnv* guest_env, jobject token) {
    JNIEnv* env = winapk::host_env_of(guest_env);
    if (!env || !token) return nullptr;
    if (!g_vm) env->GetJavaVM(&g_vm);
    auto* t = new TransferToken;
    t->token = env->NewGlobalRef(token);
    return t;
}
WINAPK_GUEST_ABI jobject AInputTransferToken_toJava(JNIEnv* guest_env, void* token) {
    JNIEnv* env = winapk::host_env_of(guest_env);
    TransferToken* t = token_of(token);
    return env && t && t->token ? env->NewLocalRef(t->token) : nullptr;
}
WINAPK_GUEST_ABI void AInputTransferToken_release(void* token) {
    TransferToken* t = token_of(token);
    if (!t) return;
    JNIEnv* env = nullptr;
    if (g_vm && g_vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) {
        JavaVMAttachArgs args{JNI_VERSION_1_6, const_cast<char*>("winapk-input-token"), nullptr};
        if (g_vm->AttachCurrentThreadAsDaemon(reinterpret_cast<void**>(&env), &args) != JNI_OK) env = nullptr;
    }
    if (env && t->token) env->DeleteGlobalRef(t->token);
    t->magic = 0;
    delete t;
}

WINAPK_GUEST_ABI void* AInputReceiverCallbacks_create(void* context) {
    auto* c = new ReceiverCallbacks;
    c->context = context;
    return c;
}
WINAPK_GUEST_ABI void AInputReceiverCallbacks_release(void* callbacks) {
    delete static_cast<ReceiverCallbacks*>(callbacks);
}
WINAPK_GUEST_ABI void AInputReceiverCallbacks_setMotionEventCallback(void* callbacks, void* fn) {
    if (callbacks) static_cast<ReceiverCallbacks*>(callbacks)->motion = fn;
}
WINAPK_GUEST_ABI void AInputReceiverCallbacks_setKeyEventCallback(void* callbacks, void* fn) {
    if (callbacks) static_cast<ReceiverCallbacks*>(callbacks)->key = fn;
}

// No window manager to give a surface an input channel: no receiver (see the top of the file).
WINAPK_GUEST_ABI void* AInputReceiver_createBatchedInputReceiver(void*, const void*, const void*, void*) {
    return nullptr;
}
WINAPK_GUEST_ABI void* AInputReceiver_createUnbatchedInputReceiver(void*, const void*, const void*, void*) {
    return nullptr;
}
WINAPK_GUEST_ABI void* AInputReceiver_getInputTransferToken(void*) { return nullptr; }
WINAPK_GUEST_ABI void AInputReceiver_release(void*) {}
// An event of a receiver: there are none.
WINAPK_GUEST_ABI jobject AInputEvent_toJava(JNIEnv*, const void*) { return nullptr; }

#define WINAPK_IT(fn) {#fn, reinterpret_cast<void*>(&fn)}
const std::unordered_map<std::string, void*> kSymbols = {
    WINAPK_IT(AInputTransferToken_fromJava), WINAPK_IT(AInputTransferToken_toJava),
    WINAPK_IT(AInputTransferToken_release), WINAPK_IT(AInputReceiverCallbacks_create),
    WINAPK_IT(AInputReceiverCallbacks_release), WINAPK_IT(AInputReceiverCallbacks_setMotionEventCallback),
    WINAPK_IT(AInputReceiverCallbacks_setKeyEventCallback), WINAPK_IT(AInputReceiver_createBatchedInputReceiver),
    WINAPK_IT(AInputReceiver_createUnbatchedInputReceiver), WINAPK_IT(AInputReceiver_getInputTransferToken),
    WINAPK_IT(AInputReceiver_release), WINAPK_IT(AInputEvent_toJava),
};

}  // namespace

void* native_input_transfer_resolve(const char* name) {
    auto it = kSymbols.find(name);
    return it == kSymbols.end() ? nullptr : it->second;
}

}  // namespace winapk::host
