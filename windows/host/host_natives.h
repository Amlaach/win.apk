// host_natives.h -- the native methods of upstream's Java runtime, on Windows.
//
// Upstream's Java code calls about a thousand native methods in 39 classes
// (NativeCocoa, NativeAudio, NativeOs, GLES20, ...). On the Mac they live in
// runtime/src. The Windows host implements them a class at a time; until a
// method has a Windows implementation, it is bound to a stub that returns
// 0 / false / null and reports its name the first time it is called. That
// keeps the boot going as far as it can, and the log names the next native to
// write instead of stopping at an UnsatisfiedLinkError.

#pragma once

#include <cstddef>
#include <string>

#include <jni.h>
#include <jvmti.h>

namespace winapk::host {

// One Windows implementation of a host native method.
struct HostMethod {
    const char* clazz;  // binary name, "com.macapk.loader.NativeLog"
    JNINativeMethod method;
};

struct HostMethods {
    const HostMethod* methods;
    size_t count;
};

#define WINAPK_HOST_NATIVE(clazz, name, sig, fn) \
    {clazz, {const_cast<char*>(name), const_cast<char*>(sig), reinterpret_cast<void*>(&fn)}}

// The app is exiting: starts the background arm64 translation for the
// profile it leaves (runtime_main.cpp, "arm64 translation, in the background").
void aot_app_exiting();

// The implementations, one file per Java class.
HostMethods native_log_methods();    // native_log.cpp
HostMethods native_cocoa_methods();  // native_cocoa.cpp
HostMethods native_linker_methods(); // guest_libs.cpp
HostMethods native_os_methods();     // native_os.cpp
HostMethods native_image_methods();  // native_image.cpp
HostMethods native_looper_methods(); // native_looper.cpp
HostMethods native_audio_methods();  // native_audio.cpp
HostMethods native_clipboard_methods(); // native_clipboard.cpp
HostMethods native_wallpaper_methods(); // native_wallpaper.cpp
HostMethods native_picker_methods();    // native_picker.cpp
HostMethods native_gamepad_methods();   // native_gamepad.cpp
HostMethods native_audio_input_methods(); // native_audio_input.cpp
HostMethods native_nsd_methods();       // native_nsd.cpp
HostMethods native_printing_methods();  // native_printing.cpp
HostMethods native_volume_methods();    // native_volume.cpp
HostMethods native_photos_methods();    // native_photos.cpp
HostMethods native_gl_methods();        // gl/gl_bridges.cpp
HostMethods native_egl10_methods();     // gl/egl10_window.cpp
HostMethods native_browser_tab_methods(); // native_browser_tab.cpp
HostMethods native_webview_methods();   // native_webview.cpp
HostMethods native_camera_methods();    // native_camera.cpp
HostMethods native_vulkan_methods();    // native_vulkan.cpp
HostMethods native_radios_methods();    // native_radios.cpp
HostMethods native_wifi_connect_methods(); // native_wifi_connect.cpp (HostWifiConnection: joining a network for an app)
HostMethods native_bluetooth_methods(); // native_bluetooth.cpp
HostMethods native_bluetooth_classic_methods(); // native_bluetooth_classic.cpp (HostBluetoothClassic)
HostMethods native_nfc_methods();      // native_nfc.cpp (HostNfc: PC/SC contactless readers)
HostMethods native_location_methods();  // native_location.cpp
HostMethods native_activity_methods();  // native_activity.cpp
HostMethods native_signin_methods();    // native_signin.cpp
HostMethods native_media_video_methods(); // native_media_video.cpp (NativeMedia video + HostVideo)
HostMethods native_media_codec_methods(); // native_media_codec.cpp (HostMedia: demuxer, encoders, MP4 writer)
HostMethods native_notifications_methods();  // native_notifications.cpp
HostMethods native_binder_methods();    // binder_win.cpp (MacApkBinderTransport, WinProcesses)
HostMethods native_accessibility_methods(); // native_accessibility.cpp (HostAccessibility: screen readers)
HostMethods native_text_input_methods();    // native_text_input.cpp (WindowsTextInput: input methods, touch keyboard)
HostMethods native_data_protection_methods(); // native_data_protection.cpp (DataProtection: DPAPI, secrets at rest)
HostMethods native_user_verification_methods(); // native_user_verification.cpp (UserVerificationBridge: Windows Hello)

// The app's directory under the data directory, where Boot renders the
// launcher icon (icon.png) that becomes the window's icon. native_cocoa.cpp.
void set_app_dir(const std::wstring& dir);
// That directory (empty before set_app_dir). native_cocoa.cpp.
std::wstring app_dir();

// Gives the process the AppUserModelID of the app named `app_name` (its
// library name), before any window exists: what Windows credits the app's
// notifications (toasts) and its taskbar button to. The launcher writes the
// app's Start menu shortcut with the same id, which is where Windows takes the
// name and icon from. native_notifications.cpp.
void set_app_user_model_id(const std::wstring& app_name);

// A URL the host hands to the app (NativeCocoa.takeHostUrls): queued, then
// HostUrlIntake.macapkOnHostUrl is called on `env`'s thread so the intake
// drains and delivers it. prepare_host_url_queue resolves that method; call
// it once on a Java thread first. native_cocoa.cpp.
void prepare_host_url_queue(JNIEnv* env);
void queue_host_url(JNIEnv* env, const std::wstring& url);
// A URL was left in the app's host-urls folder (HostUrlIntake's inbox, -Dwinapk.url.inbox) by a second
// start of the app (WINAPK_VIEW_URL): HostUrlIntake.macapkOnHostUrl drains it. Any thread; nothing before
// the JVM exists (Boot reads the folder then). native_cocoa.cpp.
void ring_host_url_intake();

// The App Link sign-in window (native_browser_tab.cpp): `url` in a WebView2
// window whose navigation to `return_prefix` (AppLinks' redirect_uri without
// its query) goes to the app through queue_host_url. Call on a Java thread.
// False when no window can be shown (the caller opens the browser instead).
bool open_applink_window(JNIEnv* env, const std::wstring& url, const std::wstring& return_prefix);

// The phone the app sees now, in dp (turned with the app). native_cocoa.cpp.
void phone_size_dp(int* w, int* h);

// The phone the app starts with, in dp: WINAPK_PHONE_SIZE, else 360x800.
// native_cocoa.cpp.
void launch_phone_size(int* w, int* h);
// Whether the app's window was maximized when it last ran (library\<name>.window ends in " max").
bool launch_maximized();

struct NativeStats {
    int classes = 0;        // host classes found
    int implemented = 0;    // methods bound to a Windows implementation
    int stubbed = 0;        // methods bound to a stub
};

// Binds every native method of the host classes. `jvmti` is used to read each
// method's signature. Classes that are missing from the classpath are skipped
// with a warning. Returns false only if the JNI calls themselves fail.
bool register_host_natives(JNIEnv* env, jvmtiEnv* jvmti, NativeStats* stats);

// Whether Win.apk shows Hebrew: its Language setting, else Windows' display
// language (native_signin.cpp). The launcher decides the same way.
bool ui_hebrew();

}  // namespace winapk::host
