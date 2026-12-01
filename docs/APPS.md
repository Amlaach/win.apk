# Compatibility

What works in Win.apk, what works in part, and what is missing, in one place.
Every row was checked against the code of the current `main`; the source
column names the file to read when in doubt. Other pages link here instead of
keeping a copy.

**✅ works** · **⚠️ partly: read the note** · **❌ missing**

- [What works](#what-works)
- [Needs improvement, by importance](#needs-improvement-by-importance)
- [The automated sweep](#the-automated-sweep)
- [Known issues by kind of app](#known-issues-by-kind-of-app)
- [Apps people have tried](#apps-people-have-tried)

## What works

### Installing and running

| Area | | What exactly | What is missing | Source |
|---|:-:|---|---|---|
| App files | ✅ | `.apk`, and the split bundles `.apkm` (APKMirror), `.xapk` (APKPure) and `.apks` (bundletool); the splits for this PC are picked as Android's installer picks them | | `windows/host/runtime_main.cpp` |
| Java and Kotlin apps | ✅ | Each in its own resizable window, with a Start menu shortcut and a taskbar icon | | `win32_window.cpp` |
| Native code: x86_64 | ✅ | `lib/x86_64` libraries load directly, at full speed | | `windows/src/` |
| Native code: arm64-v8a only | ⚠️ | Translated to x64 in the background; the app runs on a slower ARM JIT until then. See [ARM apps](arm-apps.md) | A library over 1 million instructions is translated only where the app ran | `winapk-aot`, `src/arm64/` |
| Native code: armeabi-v7a only | ❌ | | 32-bit ARM code does not run. Look for another build of the app | |
| Input | ⚠️ | Mouse as one finger; touchscreen fingers as Android pointers (up to 10); pen with pressure and eraser; the wheel and touchpad scroll as `ACTION_SCROLL`; Ctrl+wheel and the touchpad pinch as a two-finger pinch; right and middle buttons; hover; the keyboard with dead keys, AltGr and IME composition (TSF: the focused field is a text services document, reconversion included; IMM32 when TSF is not there); Windows' touch keyboard for a touched text field; Escape as Back; Xbox (XInput) controllers | Touch, pen, touchpad pinch and IME are checked by unit tests only, not yet on real hardware (the TSF document attaches and follows typing under Wine; a real IME's composition and the touch keyboard need real Windows). No pen tilt. Controllers that are not XInput | `win32_window.cpp`, `pointer_input.h`, `native_gamepad.cpp` |

### Graphics, sound and video

| Area | | What exactly | What is missing | Source |
|---|:-:|---|---|---|
| OpenGL ES | ✅ | GLES 1.1 to 3.2 and EGL 1.5, from Java (`GLSurfaceView`, libGDX, an app's own GL thread on EGL10 or EGL14, each drawing on its own thread as on Android) and from native code (SDL), on ANGLE over Direct3D 11; WARP or SwiftShader without a GPU | | `host/gl/` |
| `NativeActivity` | ✅ | Games whose whole UI is native code get their window, input queue and configuration | | `native_activity.cpp` |
| Vulkan | ⚠️ | Vulkan 1.0 to 1.3 for an app's native code on the PC's own driver (NVIDIA, AMD, Intel), or SwiftShader (Vulkan on the CPU, shipped) on a PC without one; every app sees `android.hardware.vulkan.*` as on a device with that Vulkan. The window system is Android's: `VK_KHR_android_surface` on the app's window, `VK_KHR_swapchain` with FIFO and MAILBOX, RGBA8 images | Checked by a unit test (on SwiftShader), not yet with a game. Each presented frame is copied back to the CPU and composed like an OpenGL ES frame, which costs time on large windows; no `AHardwareBuffer` import or export, shared presentable images, display timing or HDR metadata; surfaces report the identity transform; extensions the PC's driver lacks are not there either | `host/vk/` |
| Pictures (`BitmapFactory`, `ImageDecoder`) | ✅ | PNG, JPEG, WebP, GIF, BMP and ICO by Android's own decoders; HEIF/HEIC (a phone's photos) and AVIF through Windows | HEIF needs Microsoft's HEIF Image Extensions, AVIF its AV1 Video Extension (Microsoft Store); without them such a picture does not open, as on a phone that cannot read it | `windows/java/aosp_gfx/` (`HostImageDecode`), `native_image.cpp` |
| AudioTrack, SoundPool, MediaPlayer audio | ✅ | A WASAPI mixer; WAV, Ogg Vorbis, Ogg Opus (libopus), MP3, AAC and what Windows decodes | | `native_audio.cpp`, `audio_decode.cpp` |
| AAudio | ⚠️ | Output, in write and callback modes | No AAudio input | `native_aaudio.cpp` |
| Microphone (`AudioRecord`) | ✅ | WASAPI capture | | `native_audio_input.cpp` |
| Volume (`AudioManager`) | ✅ | The media stream is Windows' volume: an app reads and sets the default output device's volume and mute, as a phone's media volume; `isMusicActive` sees what plays on it. The other streams keep Android's ranges and defaults in the app | No volume-changed broadcast when the user moves Windows' volume; the alarm, ring and notification streams do not scale their sounds | `native_volume.cpp` |
| OpenSL ES | ⚠️ | Buffer-queue PCM players (8-bit, 16/24/32-bit, float; mono to 7.1), players of a file descriptor (an asset's), a file or an http(s) URL, decoding to a buffer queue; volume, mute/solo, stereo position, playback rate, seek, loop, play and prefetch events; recorders on the microphone, with `RECORD_AUDIO` | No effects (reverb, equalizer, virtualizer, bass boost), MIDI, 3D, or http streams without an end. Checked by a unit test, not yet with a game (#132) | `native_opensles.cpp` |
| `MediaPlayer`, `VideoView` | ✅ | MP4, MOV, MKV with H.264 and AAC always; HEVC, VP9 and AV1 with Microsoft's codec packs; from a file or an http(s) URL | WebM, VP8/VP9/AV1 without the codec packs, Opus: the player is Media Foundation's alone (the built-in decoders serve `MediaCodec`) | `video_player.cpp` |
| `MediaCodec` (ExoPlayer and others) | ⚠️ | Decoding: H.264 video and the codec packs' formats (HEVC); VP8, VP9 (8 and 10-bit) and AV1 always, on Media Foundation's decoder when installed, else on the built-in libvpx and dav1d (software with SIMD, on every core; up to 4096 wide or tall); without a Surface the output buffer and Image hold I420, or P010 when asked for, with stride, crop and colour in the output format; AAC, MP3 and Opus (libopus, surround included) audio. Encoding: H.264 and AAC-LC on Windows' software encoders, from byte buffers, a camera2 session or a Canvas on the input Surface | Vorbis and FLAC audio (such a stream plays silent). HDR video (PQ, HLG) is shown as SDR, not tone-mapped, so the HDR profiles are not offered. No OpenGL ES input to an encoder, so screen and game recorders and GL filter pipelines record nothing. The encoders have run only in the unit test | `native_media_video.cpp`, `soft_codecs.cpp`, `native_media_codec.cpp`, `media_encode.cpp` |
| `MediaExtractor`, `MediaMuxer`, `MediaRecorder` | ⚠️ | Extractor: MP4, MOV tracks with H.264, HEVC, AAC, MP3; WebM and MKV (libwebm's mkvparser) with VP8, VP9, AV1, H.264, HEVC, Opus, Vorbis, AAC; from a file, URL (MP4/MOV), descriptor or `content://`. Muxer: MP4 and 3GPP with H.264 and AAC. Recorder: the microphone to AAC, a Surface (camera2) to H.264 | A WebM from an http(s) URL; WebM and Ogg output; AMR, Opus encoding; the old `Camera` API as a recorder's source; tags and embedded pictures in `MediaMetadataRetriever` | `video_decode.cpp`, `webm_demux.cpp`, `mp4_writer.cpp` |
| NDK media (`AMediaCodec`, `AMediaExtractor`, `AMediaMuxer`) | ⚠️ | Decoders, on the same decoders as `MediaCodec`: H.264, HEVC with the codec pack, VP8, VP9 and AV1 (built in where Media Foundation has none), AAC, MP3 and Opus; output buffers of I420 (P010 when asked for) or 16-bit PCM, or pictures shown on the app's native window; codec data from the format or as `BUFFER_FLAG_CODEC_CONFIG` buffers; synchronous and asynchronous (`setAsyncNotifyCallback`) use. Encoders, on `MediaCodec`'s: H.264 from I420 or NV12 buffers and AAC from 16-bit PCM (where Windows has Media Foundation's encoders), the output format with its codec data first, `request-sync` and `video-bitrate`. The extractor and `AMediaDataSource`: a file, an http(s) URL, a descriptor's range (an asset) or the app's own data source, the same containers as `MediaExtractor`. The muxer: MP4 and 3GPP with H.264 and AAC, WebM with VP8, VP9, Opus and Vorbis (libwebm's mkvmuxer), through the app's descriptor. `AMediaCodecCryptoInfo` | No encoder input surface, no secure decoder; no DRM scheme (`AMediaCrypto`, `AMediaDrm` say no to Widevine and ClearKey); no HEVC, AV1 or AMR in an MP4, no HEIF or Ogg output, no `AMediaMuxer_append`; a picture released for a time is shown at once. Checked by unit tests (the muxer also on Linux), not yet with an app (#133); the encoders only by CI's Windows run | `ndk_media_codec.cpp`, `ndk_media_muxer.cpp`, `webm_writer.cpp`, `native_media.cpp` |

### The PC's hardware

| Area | | What exactly | What is missing | Source |
|---|:-:|---|---|---|
| Camera | ✅ | Webcams through Camera, camera2 and CameraX (Media Foundation), each offered as a back and a front camera (by design, so apps that want the rear camera work); a virtual camera when there is none. Preview, analysis frames and JPEG stills; video through `MediaRecorder` or an encoder's Surface from camera2. The camera's orientation follows the window's (90° in landscape), so apps' own rotation comes out at none for the upright webcam picture. Autofocus where the webcam's driver offers it (camera1's "auto" and continuous modes with a real one-shot focus, camera2's AF modes and states, `android.hardware.camera.autofocus`); otherwise a fixed-focus camera. A torch only where the driver has one. The system camera's capture screen (`ACTION_IMAGE_CAPTURE`): a window on the webcam with Take photo, or a picture file chosen instead | Focus and torch have not been tried on a real webcam yet (written to the drivers' documented controls; the unit test covers the fixed-focus path). No zoom, face detection, exposure or white-balance control | `native_camera.cpp`, `CameraBridge.java`, `CameraCaptureHandler.java` |
| NDK camera (`ACameraManager`, `AImageReader`) | ⚠️ | The same webcams for an app's native code (libcamera2ndk), numbered as camera2 numbers them: characteristics as camera2 has them, `openCamera` behind the CAMERA permission, capture sessions with repeating and one-shot requests, their results and callbacks; outputs to `AImageReader` (YUV_420_888 semiplanar, RGBA_8888, JPEG) or the app's native window; continuous autofocus and the torch where the webcam has them | Checked by a unit test on a stand-in camera, not yet with an app or a real webcam. The camera captures at one size (the largest reader's; a smaller reader gets it scaled); no exposure, white balance or zoom control (LEGACY); a window from an `ASurfaceTexture` gets no pictures; no shared or physical outputs | `ndk_camera.cpp`, `camera_host.h` |
| Cheque deposit (Israeli banks) | ⚠️ | Hapoalim, Leumi and Mercantile scan cheques with Scanovate's scanner on the old `Camera` API: camera 0 (a back camera here), a SurfaceView preview, NV21 preview frames, a landscape-only scan screen. It turns the preview by (`CameraInfo.orientation` − rotation × 90) mod 360, which is 0 here in both orientations, the rotation being the one the app's `Display` reports (`CameraOrientationTest`, `CameraPictureTest`; before, a landscape scan screen got 90 and showed a sideways strip of a 640×480 picture, as Hapoalim 44.3.0 did for a user); it autofocuses only when `android.hardware.camera.autofocus` is declared and "auto" is listed, which follows the webcam; it prefers 1280×720. A photo of the cheque can be given instead of the webcam: Win.apk asks (**PC camera** or **Picture file…**) when Scanovate's scan screen starts the camera | Not yet tried end to end in the banks' apps (they need a signed-in account). Its native code rejects blurry frames, so a webcam that cannot focus close (most fixed-focus ones) may never accept a cheque; a phone's photo of it given as a picture file, or a webcam that autofocuses at short range and does 1280×720 | `native_camera.cpp`, `Camera.java` |
| Location | ✅ | Windows' location service, behind Windows' privacy switch | | `native_location.cpp` |
| Fingerprint, face, screen lock (`BiometricPrompt`, `KeyguardManager`) | ⚠️ | Windows Hello: a fingerprint reader or face camera is the device's biometric (`BIOMETRIC_STRONG` and `BIOMETRIC_WEAK`), the Hello PIN its screen lock (`DEVICE_CREDENTIAL`); `BiometricPrompt` shows Hello's own dialog over the app's window, with its Cancel as the prompt's negative button; Keystore keys that need the user (`setUserAuthenticationRequired`, per use through a `CryptoObject` or for a time) open only after Hello verified them; the confirm-credential screen | A PC with no fingerprint reader or face camera has no biometric (`BIOMETRIC_ERROR_NO_HARDWARE`, as a phone without a sensor), only the screen lock; Hello's dialog always offers the PIN too, so a prompt for biometrics alone can be passed with it, and Windows does not say which was used. A key made with `setInvalidatedByBiometricEnrollment` (Android's default) is made, but a new fingerprint or face does not invalidate it: enrolling one needs the Hello PIN, which passes the prompt anyway. The old `FingerprintManager` still reports no hardware. Checked by a unit test, not yet on real hardware | `native_user_verification.cpp`, `user_verification.h` |
| Sensors | ❌ | | None of the PC's sensors is passed on, and none is made up: no accelerometer, gyroscope or any other sensor is reported (as on an Android device without them), so tilt games find none. Windows' own sensor API (2-in-1s) is not wired | `runtime/java/android/hardware/SensorManager.java`, `native_sensor.cpp` |
| Bluetooth | ⚠️ | Paired devices; discovery of nearby classic devices and pairing from the app (in Windows' own pairing window); a device's service UUIDs (SDP); serial (RFCOMM) connections both ways; LE scans and the GATT client (read, write, notifications) | The signal strength of a discovered device, LE advertising, the GATT server, audio and HID profiles, L2CAP | `native_bluetooth.cpp`, `native_bluetooth_classic.cpp` |
| NFC (reading cards) | ⚠️ | A contactless card reader plugged into the PC (PC/SC: ACR122U, ACR1252, OMNIKEY 5x22 and other readers with a contactless/PICC interface) is the device's NFC: `NfcAdapter` is there while it is plugged in (`android.hardware.nfc`), and a card laid on it reaches the app through reader mode (`enableReaderMode`), foreground dispatch or the manifest's `TECH_DISCOVERED`/`TAG_DISCOVERED`. `IsoDep` APDUs go to the card (ISO 14443-4, type A or B: bank and transit cards such as Rav-Kav's Calypso); the UID from the reader | Checked with a stand-in for the reader, not yet with a real reader and card. NFC-A or NFC-B is read off the card's ATR, and ATQA/SAK are not passed on by readers; raw frames (`NfcA`/`NfcB.transceive`), MIFARE Classic and Ultralight commands, NDEF, card emulation. A reader whose name is not known as contactless is not used (`WINAPK_NFC_READERS` names one, a contact reader too: its card is offered as IsoDep over T=0; Rav-Kav's card answers its transit commands only contactless, 6D 00 through its contacts) | `native_nfc.cpp`, `runtime/java/android/nfc/NfcService.java` |
| Wi-Fi and the network | ⚠️ | On or off, the current network, the DHCP configuration, scan results; `ConnectivityManager` reports the PC's real default adapter (cable or Wi-Fi), its addresses and DNS servers; multicast and broadcast sockets for finding devices on the local network; the interface list over a `NETLINK_ROUTE` socket (the `RTM_GETADDR` dump, as WebRTC's own `getifaddrs` reads it on Android) and `SIOCGIFFLAGS`; `NsdManager` (mDNS) on Windows' DNS-SD: discovery, resolve, registration. Joining a device's own Wi-Fi (its setup hotspot: IoT setup, cameras, OBD dongles, robot vacuums): `requestNetwork` with a `WifiNetworkSpecifier` (an SSID or pattern, a BSSID or pattern; open, Enhanced Open, WPA/WPA2 or WPA3 personal) asks **Device to use with <app>**, joins on a temporary Windows profile and hands the app the network (no internet capability); unregistering, the device's network dropping, a join that fails, times out or gets no address (also one that succeeds after its time ran out), and the app ending however it ends (a watchdog, `Win.apk.exe wifi-guard`, waits on its process) take the PC back to the network it was on; `onAvailable` comes once the PC has an address on the device's network. An app targeting Android 9 or lower joins what it adds with `addNetwork`/`enableNetwork` the same way; network suggestions are kept and answered for | The whole PC is on the device's network meanwhile, not just the app (one Wi-Fi connection), so other programs lose the internet over Wi-Fi unless a cable carries it; the approval lasts for the app's run; a pattern joins the strongest match without a list to pick from; Enterprise (802.1X) and WEP networks; suggestions are never joined; checked with a stand-in for Windows' Wi-Fi and the real dialog, not yet with a device; a resolved service's later updates (`registerServiceInfoCallback` answers once) | `native_radios.cpp`, `native_wifi_connect.cpp`, `native_nsd.cpp`, `src/bionic/socket.cpp` |
| Printing (`PrintManager`) | ⚠️ | An app's Print opens Windows' Print dialog (printer, paper, orientation, colour, two-sided, copies, pages) and the document is printed on the Windows printer chosen; `PrintJob` states and `getPrintJobs` as on a phone; `PrintedPdfDocument` and AndroidX's `PrintHelper` | No print preview; `WebView.createPrintDocumentAdapter` (its layout fails); pages are printed as pictures of at most 600 dpi; Android print services (`android.printservice`) | `native_printing.cpp`, `print_layout.h`, `runtime/java/android/print/PrintSpooler.java` |
| Clipboard, file pickers | ✅ | Text, HTML and links; Windows' open and save dialogs | | `native_clipboard.cpp`, `native_picker.cpp` |

### Windows integration

| Area | | What exactly | What is missing | Source |
|---|:-:|---|---|---|
| WebView, Custom Tabs | ✅ | Microsoft Edge WebView2, with `shouldInterceptRequest` (Cordova, Capacitor); `file:///android_asset/` and `file:///android_res/` served from the APK, the app's own files with `setAllowFileAccess`; a download goes to the app's `DownloadListener`, never saved by the engine | Needs the WebView2 Runtime, which Windows 11 and most Windows 10 PCs have. A `file:` page's script sees an https origin (`location.protocol` is `https:`) | `native_webview.cpp`, `webview_file_urls.h` |
| Notifications | ⚠️ | Windows notifications with the app's name and icon, text, large icon and progress; a click opens the app while it runs. Up to three action buttons, as in the shade; a reply action (`RemoteInput`) has a text field whose text the app gets with the action | Clicks do nothing once the app has ended; Windows takes a notification off the Action Center when one of its buttons is clicked (Android keeps it until the app updates or cancels it); no reply choices (`setChoices`), images or messaging style | `native_notifications.cpp`, `toast_xml.h` |
| Storage | ✅ | Files, SharedPreferences, SQLite. Downloads, Pictures, Documents, Music and Movies are your Windows folders (a setting turns this off) | | `user_folders.cpp` |
| Contacts, call log | ⚠️ | Android's contacts provider (`ContactsContract`: raw contacts, data, contacts, groups, `Phone`, `Email`, `PhoneLookup`, filters, lookup keys, photos) and call log (`CallLog.Calls`), one of each shared by every app, behind `READ_CONTACTS`/`WRITE_CONTACTS` and `READ_CALL_LOG`/`WRITE_CALL_LOG`; observers told of changes | They start empty and fill only from apps (no phone, no calls). Raw contacts of two accounts are not merged by matching names. No legacy `contacts` authority, profile, vCard or display photo files. Another running app sees a change at once only with Google services on. Checked by a unit test, not yet with a contacts or dialer app | `ContactsProvider.java`, `CallLogProvider.java` |
| Phone calls (`android.telecom`) | ❌ | Apps that place, show or screen calls load and run: `TelecomManager`, `ConnectionService`, `InCallService`, `CallScreeningService` and `Call` are there, so caller-ID and dialer apps open | A PC has no phone line: no call is placed or received, the dialer and call-screening roles are unavailable, and no call reaches an app's services | `runtime/java/android/telecom/` |
| Permissions | ✅ | Android's dialogs for every dangerous group and special access, remembered per app | | `launcher_main.cpp` (`appops`) |
| Screen readers | ⚠️ | Narrator, NVDA and other UI Automation readers read an app's views from Android's accessibility nodes (names as TalkBack speaks them, roles, states, values, lists' positions, Compose's semantics), in Android's reading order and the app's language; they can press, toggle, type, select, set a slider, expand and collapse, scroll, and read a field by character, word and line; focus, live regions, announcements and toasts are spoken | Checked by unit tests, a UI Automation client and AOSP's views on a JVM; not yet tried with Narrator, NVDA or JAWS on real apps | `uia_tree.cpp`, `uia_provider.cpp`, `HostAccessibility.java`, `AccessibilityTree.java` |
| Hebrew and right to left | ⚠️ | Win.apk itself and its installer are fully Hebrew and mirrored. Apps see the Windows language and region, and the framework lays out right-to-left apps as Android does | Few Hebrew apps have been tried by hand | `launcher_main.cpp` (`tr()`) |

### Google and app stores

| Area | | What exactly | What is missing | Source |
|---|:-:|---|---|---|
| Google sign-in and basic Play services | ✅ | Built-in stand-ins: Google sign-in, Play licence checks, push messages (FCM), Firebase Analytics, fused location | | `runtime/java/com/macapk/gms/` |
| Google's real Play services and Play Store | ⚠️ | Experimental, off by default, with Google's own APKs that you install. Tried: FCM tokens, the Play Store signed in, installing a free app from it. See [Google services](google-services.md) | Untested on most apps | `binder_win.cpp`, `SystemServer` |
| In-app purchases, Play Integrity, Maps SDK | ❌ | | Billing reports unavailable, there is no attestation, and the Maps SDK lays out a blank map (the app itself starts and runs; the map never reports ready). Not planned: Win.apk does not forge Google's checks | |
| The built-in Store (Win.apk's own store app) | ⚠️ | Shown in the Win.apk window; got from its GitHub release at the first opening and updated with the daily check, kept only at GitHub's size and SHA-256; allowed to install apps from the start; its installs go through the install window and name it as their installer | New: checked under Wine (got, shown, an app installed from it), not yet on Windows | `launcher_main.cpp` (the Store), `store_app.h` |
| Other store apps (F-Droid's app, Droid-ify, Aurora Store) | ⚠️ | An app that installs other apps goes through Android's steps: "Install unknown apps" for it the first time, "Do you want to install this app?", then the install window with its progress and "App installed." with Open and Done (or the reason it failed) | Being tested in [#66](https://github.com/israel2176/win.apk/issues/66) | `PackageInstallerBackend` |

## Needs improvement, by importance

Ordered by how many apps each gap blocks, as far as we know. An item without an
issue has none yet; please open one before working on it.

| # | Gap | Effect | Issue |
|---|---|---|---|
| 1 | DRM (`MediaDrm`, `AMediaDrm`), Vorbis/FLAC in `MediaCodec`, WebM in `MediaPlayer` | Protected video does not play; some streams play without sound | |
| 2 | 32-bit ARM code (`armeabi-v7a`) | Apps that ship only 32-bit ARM libraries do not run at all | |
| 3 | Vulkan | Untried with games; each frame is read back to the CPU (as OpenGL ES's are), so a Vulkan game is slower than on a phone of the same GPU | |
| 4 | Multi-touch on real hardware | Touchscreen fingers, pen and the touchpad pinch are passed on as Android pointers, but are checked by unit tests only; with a mouse alone, Ctrl+wheel is the only two-finger gesture | |
| 5 | Code signing | SmartScreen and some antivirus programs warn about the downloads | |
| 6 | Real sensors | PCs with an accelerometer cannot steer tilt games | |
| 7 | Bluetooth: GATT server, profiles | Apps that act as a Bluetooth peripheral or use audio and HID profiles | |
| 8 | Child processes: `fork`, a component's own `android:process` without Google services | An `android:isolatedProcess` service (Chromium's renderers) and its package's other `android:process` services run in processes of their own ([child processes](ARCHITECTURE.md#child-processes-isolated-services-chromiums-renderers)); every other app's stay in its one process. A process the app forks itself does not run. An x86_64 program an app runs (`posix_spawn`, `exec`, `ProcessBuilder`) runs | [#117](https://github.com/israel2176/win.apk/issues/117) |

## The automated sweep

CI can boot a corpus of 92 open-source F-Droid apps headless on Windows, one
per kind of app (Java-only, Kotlin and Compose, x86_64 native code, arm64-only,
games, Flutter, React Native, WebView), and report whether each draws its
first screen. The list is `windows/test/compat/apps.txt`; every pull request
that touches the runtime boots ten of them (`smoke.txt`) and fails if one no
longer draws.

The last full run (2026-11-27, [CI run 45996001968](https://github.com/israel2176/win.apk/actions/runs/45996001968),
that day's `main` with #232 and #235):
**90 of 92 drew their first screen.** Terminal (`com.termoneplus`) ran, but its
last frame had only one or two colors; MuPDF drew no frame (see below).

The run before it (2026-11-25, [CI run 45643144404](https://github.com/israel2176/win.apk/actions/runs/45643144404))
had 81 of 92. Nine of the eleven that did not draw threw
on their main thread at start because AOSP's own `Activity`, `ActivityThread`
or widgets called something Win.apk's framework lacked:
`AttributionSource.getRenouncedPermissions`, which every runtime-permission
request reads (Diary, SatStat, F-Droid, Fossify Gallery, DroidFish, NewPipe),
`SplashScreen.SplashScreenImpl` (Organic Maps), `DateFormat.hasSeconds`
(Fossify Clock), or a `GLSurfaceView` that lost its XML id (Shader Editor);
the runtime then swallowed the exception, so the activity never finished
starting and its window stayed empty. AnkiDroid's crash reporter closed it
over a null `ActivityThread.sMainThreadHandler`. All ten are fixed and draw
in the run of 2026-11-27. The main thread no longer swallows an exception: a gap of this
kind is now a crash, with Android's **has stopped** dialog and a
`FATAL EXCEPTION` in the log, as on a phone. MuPDF opens the system's
document picker as its first screen; the sweep runs with no user, nothing
answers the picker and the app's own window never draws. A person sees
Windows' Open dialog there. Open Sudoku is pinned at 4.11.1: 4.11.2 and 4.11.3
crash on a fresh install on a phone too ([#121](https://github.com/israel2176/win.apk/issues/121)).

![First screens of six F-Droid apps from the sweep: Shattered Pixel Dungeon, Thunderbird, Mindustry, Lexica, DAVx5 and Loop Habit Tracker](images/apps.png)

A sweep result means the app started and drew. It does not mean every screen
works: a row in [Apps people have tried](#apps-people-have-tried) is worth more.

The arm64 translation was also run (2026-11-06) on the arm64-v8a builds of 28
F-Droid apps, each on the JIT alone and translated. 20 drew the same on both,
among them VLC, Jitsi Meet, LocalSend, Lichess, Godot, OsmAnd, Telegram X,
Minetest, Wesnoth, LibreOffice Viewer and Kodi. PPSSPP, Linphone and Emacs
crashed at start, GNU Backgammon and AAAAXY stopped, and Firefox, GCompris and
SimpleX drew nothing, the same way on both engines, so not because of the
translation.

## Known issues by kind of app

These come from how Win.apk is built, not from one app. The first column is
what to look for in the app or in its log.

| Sign | What it is | Workaround |
|---|---|---|
| The install says the app is built only for 32-bit ARM (`INSTALL_FAILED_NO_MATCHING_ABIS` in the install log) | 32-bit ARM code, which Win.apk cannot run: the install is refused, as on a phone with no ARM support | Find an x86_64 or arm64-v8a build ([which build](arm-apps.md#which-build-to-install)) |
| The APK has only `lib/arm64-v8a` | Runs, slowly at first, while it is translated | Give it a few minutes on its first runs |
| A video plays without sound in an ExoPlayer app | Vorbis or FLAC audio | Pick a stream with AAC or Opus audio, if the app lets you |
| "Sign in with Google" fails, or the app says Play services are missing | The app checks for Google's own Play services | Try [Google services](google-services.md) (experimental) |
| In-app purchases, a Play Integrity error, a blank Google map | Not available | Use an open-source build without Play services, where there is one |
| `not implemented on Windows yet` in the log | A C library function the app's native code needs | [Report it](troubleshooting.md#reporting-a-problem) with the log; adding one is usually small |
| `native not implemented` in the log | A piece of the Android host that is still missing | Report it with the log |
| Right at the start, `ClassNotFoundException` for the app's own classes, after a library named like `libexec`, `libjiagu` or `libshell` loads | The app is wrapped by a packer that decrypts its code with ART's internals, which Win.apk (Java on HotSpot) does not have. A packer that hands its code to Android's public class loaders, and raw system calls in its native code, work ([packers](research/packers.md)) | None in Win.apk; a build of the app without the packer, if its maker offers one |
| `[win.apk] cannot load <library>` in the log | A native library the loader could not load: packed, encrypted, or for another CPU | Report it with the log and the APK's `lib/` folders |
| The app opens sideways, or narrow | Apps open in portrait; an app that fixes landscape opens landscape | The app's details page, **Window > Orientation**; or Settings > Apps > Default orientation for all apps |
| **Wiz has stopped** or **Wiz keeps stopping** | The app crashed: an error it did not handle. When its log's `FATAL EXCEPTION` is a `NoSuchMethodError` or `NoClassDefFoundError` naming an `android.` class, Win.apk's framework lacks something the app or Android's own code calls | [Report it](troubleshooting.md#reporting-a-problem) with the log (**Report a problem** under the message) |
| **Wiz isn't responding** | The app's main thread did not take a click or key for five seconds | **Wait** once; if it comes back each time at the same place, report it with the log |
| An app opens Windows' Open dialog before its own screen | The app's first screen is Android's document picker (MuPDF) | Pick a file there: the app opens it |
| SmartScreen or an antivirus warns | Win.apk is not code-signed yet, and Win.apk writes then runs translated code | Allow it if you downloaded Win.apk from this repository |

## Apps people have tried

One row per app and version that someone actually used. Newest test first
within an app. The results of [#69](https://github.com/israel2176/win.apk/issues/69)
(20 very different apps) are added here. The rows dated 2026-11-10 are
from the app probe (a by-hand workflow, since retired): each app a minute in
a window on a Windows machine without a graphics card, looked at in
screenshots and its log. Nobody used the app, so the status is *Boots* at
most.

**Status:** *Works* (the main screens are usable), *Partly* (opens, but
something in the notes does not work), *Boots* (draws its first screen in an
automated run; nobody has used it), *Does not start*, *Does not install*.

| App | Version | Source | Status | Notes | Tested | Issue |
|---|---|---|---|---|---|---|
| Mi Fitness | 9.9.772 (`com.mi.health`, arm64) | APKPure | Boots | Draws its welcome screen with Google services on, headless, its `:device` process in a process of its own. It died as that screen opened with `NoSuchMethodError: MenuBuilder.<init>()`: Xiaomi's miuix calls a constructor only MIUI's framework has, which ART resolves to the nearest ancestor's and the JVM did not (the DEX converter now does as ART). Without Google services its `:device` service runs in the app's process, where that process's start-up never ran, and the app ends with `UninitializedPropertyAccessException` (limitation 8). Sign-in and a watch not tried | 2026-12-01 | |
| Clalit | 10.32.32125 (`clalit.android`, arm64) | Google Play | Boots | A React Native health app protected by Appdome. Reaches its `MainActivity` and draws, headless; it registers for Google push. On `main` it is closed about 20 s after launch. Five of Appdome's checks are met by the environment (a `/proc/<pid>/maps` link, `dladdr`, a `libc.so` stand-in it hooks, the Android stack-frame format, `VMDebug`); its anti-virtualization check fires in any non-stock runtime and kills the process from its own code, so that one raw exit is defused (`protector_compat.h`): its thread is parked, only after the first frame and never on the main thread, so an earlier exit still ends the process. Sign-in needs a bank login and was not tried | 2026-11-30 | [#211](https://github.com/israel2176/win.apk/issues/211) |
| Provision Home | 1.3.7 (`com.provisionhome.app`, arm64) | Google Play | Not tested | Live view (WebRTC) needs an account and a camera, so it was not run here. Two causes from the issue are fixed and checked by unit tests: `liba4xsignal.so` calls `android_fdsan_set_error_level` through `dlsym(dlopen("libc.so"))` without a null check (the fdsan error level is there now), and WebRTC's `libjingle_peerconnection_so.so` lists interfaces over `NETLINK_ROUTE`, which failed, so it gathered no ICE candidate and sent no UDP ([#360](https://github.com/israel2176/win.apk/issues/360)) | 2026-11-30 | [#360](https://github.com/israel2176/win.apk/issues/360) |
| Arlo Legacy | 2.7.15_25777 (`com.netgear.android`, arm64) | APKMirror | Boots | Draws its sign-in screen, headless and in a window. It ended in `Application.onCreate`: TrustKit reads the manifest's network security config id from `ApplicationInfo.dump()` and threw `ConfigurationException` while that line was missing ([#347](https://github.com/israel2176/win.apk/issues/347)). Arlo retired this app in September 2019, so sign-in was not tried | 2026-11-30 | [#347](https://github.com/israel2176/win.apk/issues/347) |
| Me - Caller ID | 7.20.6 (`com.nfo.me.android`, arm64) | Google Play | Boots | Draws its onboarding pages, headless and in a window. It ended in `Application.onCreate` with `NoClassDefFoundError: android/telecom/CallScreeningService` until [#344](https://github.com/israel2176/win.apk/pull/344). Caller ID itself cannot work: a PC gets no phone calls. Sign-in (a phone number) not tried | 2026-11-30 | [#344](https://github.com/israel2176/win.apk/pull/344) |
| Weather XL | 1.5.8.3 (`com.exovoid.weather.app`, x86_64) | APKPure | Does not start | Protected by Google's pairip: its VM in `libpairipcore.so` reads memory past a page that is not there about 2 s in (`libpairipcore.so+0x2cd62`). Win.apk has no stand-in for pairip's integrity check (the log's `executeVM rebind FAILED` says so: that emulation was not ported), and what it read is not found yet | 2026-11-28 | [#229](https://github.com/israel2176/win.apk/issues/229) |
| HebDate | 8.40 (`com.lionscribe.hebdate`, x86_64) | APKPure | Does not start | DexProtector. Two stages are fixed by [#267](https://github.com/israel2176/win.apk/pull/267): `libdpboot.so` picks its main library by the `e_machine` it reads through `/proc/self/exe` (`dexprotector` for x86_64, else `dexprotector_h`, which no build has; the `blocked` in its `I/Fingerprint` line is part of the format string, printed on every device), and `libdexprotector.so` keys its code by the linker's `r_debug` found through `/proc/self/exe`'s `DT_DEBUG`. With #267 the app's decrypted code runs, then stops: the protector asks JNI for `java.lang.reflect.Executable.artMethod`, ART's internal method pointer, which HotSpot does not have (`NoSuchFieldError`, rethrown as `MessageGuardException`). Not the device identity of [#169](https://github.com/israel2176/win.apk/issues/169); `docs/research/packers.md`, "DexProtector" | 2026-11-28 | |
| Dreamehome | 2.6.7.0 (`com.dreame.smartlife`) | APKPure | Boots | Wrapped by NetEase's packer, which now runs to the end: it decrypts the app's code into 11 DEX buffers, hands them over with `DexPathList.makeInMemoryDexElements` and starts the real application; the splash screen draws, then the Flutter screen (no login tried). Needed: libc system call stubs the packer calls through a pointer table, and the in-memory DEX path ([packers](research/packers.md#netease-yidun-libnesec)). The first start converts the app's classes as they load: slow | 2026-11-28 | [#182](https://github.com/israel2176/win.apk/issues/182) |
| Markor | 163 (`net.gsantner.markor`) | F-Droid | Boots | Draws its first-run pages (the notebook's files); idle afterwards (0% of a processor) | 2026-11-10 | |
| Fossify Calendar | 24 (`org.fossify.calendar`) | F-Droid | Boots | Draws the month view with its header in one row; idle afterwards (1% of a processor). The header was laid out wrong until [#119](https://github.com/israel2176/win.apk/issues/119) was fixed | 2026-11-10 | |
| KeePassDX | 45500 (`com.kunzisoft.keepass.libre`) | F-Droid | Boots | Presents its first frame. Its window is hidden from screenshots, as the app asks, so the screen was not seen. On a first run its tutorial overlay pulses until it is tapped, which redraws the window on every frame (20% of a processor), as on a phone | 2026-11-10 | |
| Thunderbird | 33 (`net.thunderbird.android`) | F-Droid | Boots | Draws the welcome screen; idle afterwards | 2026-11-10 | |
| Telegram FOSS | | F-Droid | | Not tried: F-Droid no longer lists `org.telegram.messenger` | 2026-11-10 | |
| Fennec (Firefox) | 1590110 (`org.mozilla.fennec_fdroid`) | F-Droid | Does not start | Installs; ends about 15 s after the start, before a first frame. Gecko brings its own allocator and needs child processes, which the guest linker and the runtime do not serve yet | 2026-11-10 | [#117](https://github.com/israel2176/win.apk/issues/117) |
| VLC | 13070208 (`org.videolan.vlc`) | F-Droid | Boots | Draws the welcome screen; idle afterwards | 2026-11-10 | |
| Organic Maps | 26092932 (`app.organicmaps`) | F-Droid | Boots | Draws "Download the world overview map"; the map itself was not reached | 2026-11-10 | |
| Open Camera | 96 (`net.sourceforge.opencamera`) | F-Droid | Boots | Draws its first-run dialog over a black preview (the machine has no camera) | 2026-11-10 | |
| LocalSend | 641 (`org.localsend.localsend_app`) | F-Droid | Boots | Flutter: draws the Receive screen. Uses more than a whole processor while idle, on a machine without a graphics card | 2026-11-10 | |
| Jitsi Meet | 26000004 (`org.jitsi.meet`) | F-Droid | Boots | React Native: draws the room name screen with its tabs | 2026-11-10 | |
| Mindustry | 1115 (`io.anuke.mindustry`) | F-Droid | Boots | libGDX: draws the main menu. A whole processor while it shows, on a machine without a graphics card | 2026-11-10 | |
| DroidFish | 100 (`org.petero.droidfish`) | F-Droid | Boots | Draws the board with its pieces, clocks and buttons; idle afterwards. Its chess engine is a separate Android program and does not run. The pieces were missing until [#118](https://github.com/israel2176/win.apk/issues/118) was fixed | 2026-11-10 | |
| Privacy Friendly Sudoku | 101 (`org.secuso.privacyfriendlysudoku`) | F-Droid | Boots | Boots headless on every CI run: code conversion, `Application.onCreate`, the first activity and 30 frames | every CI run | |
| Klooni | 860 (`dev.lonami.klooni`) | F-Droid | Works | libGDX: OpenGL ES from Java; draws and takes input | `windows/PORTING.md`, section 8 | |
| Tensy | 2 (`se.voxelmanip.tensy`) | F-Droid | Works | SDL 3: OpenGL ES from native code through a SurfaceView; draws and takes input | `windows/PORTING.md`, section 8 | |
| itsme | 4.29.1 (`be.bmid.itsme`) | Google Play | Does not start | Belgian government eID. A DexGuard-style native protector scans the call stack for an ART-only frame layout (Win.apk's Java engine is HotSpot, not ART), and above that the app requires hardware-backed Play Integrity / key attestation, which no emulator or translation layer can produce without forging Google's hardware signature. Not supportable | 2026-12-01 | [#359](https://github.com/israel2176/win.apk/issues/359) |

### Adding a row

Copy this line into the table, newest test first for the same app, and send it
as a pull request or in an issue ([CONTRIBUTING.md](../CONTRIBUTING.md)):

```
| App name | version (`package.name`) | F-Droid / APKMirror / the app's site | Works / Partly / Does not start | what works, what does not, in one line | YYYY-MM-DD | #123 |
```

- **Version:** as the app's About screen or its store page shows it, and the
  package name, so two apps with the same name are not confused.
- **Tested:** the date, and the Win.apk version if it is not the latest.
- **Issue:** the issue for anything that does not work.
