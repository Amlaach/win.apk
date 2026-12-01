// CameraBridge -- JNI seam to the host's capture engine: on Windows,
// windows/host/native_camera.cpp over Media Foundation (upstream Mac.apk's was
// runtime/src/camera_capture.mm on AVFoundation).
//
// This is the layer BELOW android.hardware.camera2. It deliberately exposes no
// camera2 types: a camera2 implementation (CameraManager / CameraDevice /
// CameraCaptureSession / ImageReader) is written on top of these primitives,
// and nothing here needs to change when it lands.
//
// Native methods are bound at boot via RegisterNatives (native_camera.cpp's
// method table, registered with the other host natives), because the JVM does
// not resolve Java_* symbols from the main executable.
//
// HONESTY RULE: this class reports a camera only when the host reports one,
// and reports a frame only once one has actually been delivered. Nothing here
// declares android.hardware.camera; an app that is handed a camera id and then
// never receives a frame fails deeper and more confusingly than one that is
// told there is no camera. isAvailable() and framesDelivered() exist so a
// caller can check rather than assume.
//
// THREADING: every method is safe to call from any thread. The native side
// guards its frame slot with a mutex. acquire()/release() are the exception
// that needs discipline, not thread-safety: see the frame contract below.
//
// FRAME CONTRACT (mirrors ImageReader.acquireLatestImage() / Image.close()):
//
//     if (CameraBridge.acquire(h)) {
//         try {
//             ByteBuffer y = CameraBridge.planeBuffer(h, 0);
//             int rowStride = CameraBridge.rowStride(h, 0);
//             ...  // read the pixels HERE, or copy them out
//         } finally {
//             CameraBridge.release(h);   // buffers are dead after this
//         }
//     }
//
// The ByteBuffers are DIRECT views onto the locked native capture buffer -- no
// copy is made. They are valid only between acquire() and release(). Touching
// one after release() reads freed memory, exactly as touching an
// android.media.Image after close() does on real Android. Only one frame may
// be held at a time; acquire() returns false if the previous one is still held.
package com.macapk.loader;

import java.nio.ByteBuffer;

public final class CameraBridge {
    private CameraBridge() {}

    // ---- Constants mirrored from AOSP -----------------------------------

    /** android.graphics.ImageFormat.YUV_420_888. Verified against AOSP. */
    public static final int FORMAT_YUV_420_888 = 0x23;
    /** android.graphics.ImageFormat.JPEG. */
    public static final int FORMAT_JPEG = 0x100;

    /** android.hardware.camera2.CameraMetadata.LENS_FACING_FRONT. */
    public static final int FACING_FRONT = 0;
    /** LENS_FACING_BACK: every webcam's first role (see getDeviceFacing). */
    public static final int FACING_BACK = 1;
    /** LENS_FACING_EXTERNAL -- what Android reports for a USB/UVC camera. */
    public static final int FACING_EXTERNAL = 2;

    // The host's camera access, in AVAuthorizationStatus's values (upstream's).
    // On Windows only AUTHORIZED and DENIED occur: the privacy switches either
    // let a desktop program open the camera or not, and nothing is asked.
    public static final int AUTH_NOT_DETERMINED = 0;
    public static final int AUTH_RESTRICTED     = 1;
    public static final int AUTH_DENIED         = 2;
    public static final int AUTH_AUTHORIZED     = 3;

    /** Number of planes in a YUV_420_888 frame. Always 3, per the AOSP spec. */
    public static final int PLANE_COUNT = 3;

    /** Returned by open() when no session could be created. */
    public static final long NO_SESSION = 0L;

    // ---- Availability ----------------------------------------------------

    /**
     * Whether the native camera layer is actually bound. False when the
     * runtime was built without the capture natives, or when they have
     * not been registered yet -- in which case every method here degrades to
     * "no cameras" rather than throwing UnsatisfiedLinkError into app code.
     *
     * <p>A success is latched permanently. A FAILURE is deliberately NOT
     * latched: the only way this fails is if the class is touched before
     * RegisterAllNativeMethods has run, which is an ordering condition that
     * resolves itself. Caching a false there would disable the camera for the
     * whole run because of a transient startup race.
     */
    public static boolean isAvailable() {
        if (sAvailable) return true;
        try {
            nativeDeviceCount();
            sAvailable = true;
            return true;
        } catch (UnsatisfiedLinkError e) {
            return false;
        }
    }

    private static volatile boolean sAvailable;

    // ---- Enumeration -----------------------------------------------------
    //
    // Enumeration never prompts. On Windows, listing the devices is free; the
    // first query of a camera's sizes or controls opens the device once (the
    // only way Media Foundation lists them) and remembers the answer.

    /** Number of cameras. 0 when there is none, or when access is denied. */
    public static int getDeviceCount() {
        return nat() ? nativeDeviceCount() : Virtual.DeviceCount();
    }

    /** Stable unique id, suitable for use as a camera2 camera id string. */
    public static String getDeviceId(int index) {
        return nat() ? nativeDeviceId(index) : Virtual.DeviceId(index);
    }

    /** Human-readable name, e.g. "FaceTime HD Camera". */
    public static String getDeviceName(int index) {
        return nat() ? nativeDeviceName(index) : Virtual.DeviceName(index);
    }

    /** One of FACING_*. Win.apk offers every webcam twice, as a BACK and a
     *  FRONT camera (native_camera.cpp, kRolesPerDevice). By design:
     *  a PC's camera serves both roles, so apps that ask for the rear camera
     *  (cheque scanners) work. */
    public static int getDeviceFacing(int index) {
        return nat() ? nativeDeviceFacing(index) : Virtual.DeviceFacing(index);
    }

    /**
     * camera2's SENSOR_ORIENTATION and camera1's CameraInfo.orientation, in
     * degrees: how far the camera's picture is turned from the virtual phone's
     * NATURAL orientation (portrait).
     *
     * <p>The webcam's picture is upright on the PC's screen, and the app's
     * window shows it upright whichever shape the window has. Android's display
     * rotation (Display.getRotation) says the phone is turned: ROTATION_90 for
     * a landscape window. For a picture that is upright on the turned screen,
     * the sensor must be turned the same way relative to the phone, so the
     * true answer is the rotation itself for a back camera, and its mirror
     * image for a front one (AOSP mirrors a front camera's preview, so its
     * compensation runs the other way). Then every app's own arithmetic --
     * camera1's documented setDisplayOrientation formula, Scanovate's
     * (orientation - rotation * 90) mod 360, CameraX's
     * getRelativeImageRotation -- comes out at 0: no turn.
     *
     * <p>On a phone this is fixed per device. Here it follows the display
     * rotation of the moment it is asked: the window's shape is fixed when an
     * activity starts but an app can move between a portrait and a
     * landscape-fixed activity (a cheque scanner's scan screen), and the
     * camera is opened, and these values read, by the activity that shows the
     * picture. A value latched for the whole run would rotate the picture of
     * any activity whose shape differs from the first. An app that keeps a
     * value across a rotation of its own computes with a stale one, as it
     * would with a stale display rotation on a phone.
     */
    public static int getSensorOrientation(int index) {
        int mount = nat() ? nativeDeviceSensorOrientation(index) : 0;
        return (mount + sensorOrientationFor(getDeviceFacing(index), displayRotation())) % 360;
    }

    /** The sensor orientation for a camera facing `facing` (FACING_*) on a
     *  display turned by `rotation` (Surface.ROTATION_*): see above. */
    public static int sensorOrientationFor(int facing, int rotation) {
        int degrees = (rotation & 3) * 90;
        return facing == FACING_FRONT ? (360 - degrees) % 360 : degrees;
    }

    /** Where the rotation an app's Display reports comes from when the
     *  android.view classes are AOSP's (-Dwinapk.aosp.views=1): their
     *  Display reads DisplayInfo.rotation, which AospWindows fills and
     *  registers here. Null with Win.apk's own Display. */
    private static volatile java.util.function.IntSupplier sDisplayRotation;

    /** Called by the views layer whose Display apps see (AospWindows): the
     *  camera's orientation is then computed from the rotation that Display
     *  reports, never from a rule of its own. They disagreed: AOSP's Display
     *  said ROTATION_0 in a landscape window while this said ROTATION_90, so
     *  a landscape scan screen (Scanovate's cheque scanner: its
     *  orientation - rotation) turned its preview a quarter, sized its
     *  SurfaceView for a portrait picture and showed a sideways strip of it. */
    public static void setDisplayRotationSource(java.util.function.IntSupplier source) {
        sDisplayRotation = source;
    }

    /** The default display's rotation as Display.getRotation reports it to the
     *  app: the views layer's own answer when it registered one (above), else
     *  Win.apk's Display's rule (the same committed size: a landscape display
     *  is ROTATION_90), ROTATION_0 when there is no display yet (a plain JVM).
     *  Read from DisplayConfig rather than a Display, so it holds whichever
     *  android.view classes are loaded. */
    static int displayRotation() {
        java.util.function.IntSupplier source = sDisplayRotation;
        if (source != null) {
            try {
                return source.getAsInt() & 3;
            } catch (Throwable t) {
                // fall through to Win.apk's own rule
            }
        }
        try {
            return DisplayConfig.realWidthPx() > DisplayConfig.realHeightPx() ? 1 : 0;
        } catch (Throwable t) {
            return 0;
        }
    }

    // ---- Buffer transforms -------------------------------------------------
    //
    // How a camera's frames are turned on their way to a preview, as AOSP's
    // camera service tells the consumer (NATIVE_WINDOW_TRANSFORM_* flags, which
    // a SurfaceTexture hands on as its transform matrix and SurfaceView's
    // compositor applies). Flips come before the rotation.

    public static final int TRANSFORM_FLIP_H = 1, TRANSFORM_FLIP_V = 2, TRANSFORM_ROT_90 = 4,
            TRANSFORM_ROT_180 = 3, TRANSFORM_ROT_270 = 7;

    /** camera1's preview transform for setDisplayOrientation(degrees):
     *  frameworks/av services/camera/libcameraservice/api1/client2/
     *  Parameters.cpp degToTransform, a front camera mirrored. */
    public static int previewTransform(int degrees, boolean front) {
        if (!front) {
            switch (degrees) {
                case 90: return TRANSFORM_ROT_90;
                case 180: return TRANSFORM_ROT_180;
                case 270: return TRANSFORM_ROT_270;
                default: return 0;
            }
        }
        switch (degrees) {
            case 90: return TRANSFORM_FLIP_H | TRANSFORM_ROT_90;
            case 180: return TRANSFORM_FLIP_V;
            case 270: return TRANSFORM_FLIP_V | TRANSFORM_ROT_90;
            default: return TRANSFORM_FLIP_H;
        }
    }

    /** camera2's transform for a preview output (SurfaceView, SurfaceTexture)
     *  with the default MIRROR_MODE_AUTO: frameworks/av camera/CameraUtils.cpp
     *  getRotationTransform. The sensor orientation is undone and a front
     *  camera is mirrored. */
    public static int outputTransform(int sensorOrientation, boolean front) {
        if (!front) {
            switch (sensorOrientation) {
                case 90: return TRANSFORM_ROT_90;
                case 180: return TRANSFORM_ROT_180;
                case 270: return TRANSFORM_ROT_270;
                default: return 0;
            }
        }
        switch (sensorOrientation) {
            case 90: return TRANSFORM_FLIP_H ^ TRANSFORM_ROT_270;
            case 180: return TRANSFORM_FLIP_H ^ TRANSFORM_ROT_180;
            case 270: return TRANSFORM_FLIP_H ^ TRANSFORM_ROT_90;
            default: return TRANSFORM_FLIP_H;
        }
    }

    /** The SurfaceTexture transform matrix for a buffer with these transform
     *  flags and no crop: libgui GLConsumer::computeTransformMatrix (column
     *  major, for glUniformMatrix4fv). The final flip-V maps GL's bottom-up
     *  texture onto the buffer's top-down rows. */
    public static float[] consumerMatrix(int transform) {
        final float[] flipH = { -1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, 1, 0, 0, 1 };
        final float[] flipV = { 1, 0, 0, 0, 0, -1, 0, 0, 0, 0, 1, 0, 0, 1, 0, 1 };
        final float[] rot90 = { 0, 1, 0, 0, -1, 0, 0, 0, 0, 0, 1, 0, 1, 0, 0, 1 };
        float[] x = { 1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1 };
        if ((transform & TRANSFORM_FLIP_H) != 0) x = mul(x, flipH);
        if ((transform & TRANSFORM_FLIP_V) != 0) x = mul(x, flipV);
        if ((transform & TRANSFORM_ROT_90) != 0) x = mul(x, rot90);
        return mul(flipV, x);
    }

    /** a * b, both column-major 4x4 (GLConsumer's mtxMul). */
    private static float[] mul(float[] a, float[] b) {
        float[] r = new float[16];
        for (int col = 0; col < 4; col++) {
            for (int row = 0; row < 4; row++) {
                float v = 0;
                for (int k = 0; k < 4; k++) v += a[k * 4 + row] * b[col * 4 + k];
                r[col * 4 + row] = v;
            }
        }
        return r;
    }

    // ---- Focus and torch ---------------------------------------------------
    //
    // What the driver says the webcam can do (native_camera.cpp, "focus and
    // torch"); nothing here is assumed. The virtual camera has neither.

    /** getControls bit: a one-shot focus can be started and its end seen. */
    public static final int CONTROL_AUTOFOCUS = 1;
    /** getControls bit: a torch (the extended TORCHMODE control). */
    public static final int CONTROL_TORCH = 2;

    /** setFocusMode: the lens stays where it is. */
    public static final int FOCUS_HOLD = 0;
    /** setFocusMode: the camera keeps focusing by itself. */
    public static final int FOCUS_CONTINUOUS = 1;

    /** autoFocus results. */
    public static final int AF_FOCUSED = 1, AF_NOT_FOCUSED = 0, AF_FAILED = -1;

    /** focusState values. */
    public static final int FOCUS_STATE_UNKNOWN = 0, FOCUS_STATE_SEARCHING = 1,
            FOCUS_STATE_FOCUSED = 2, FOCUS_STATE_FAILED = 3;

    /** CONTROL_* bits of camera `index`. */
    public static int getControls(int index) {
        if (Pictures.active() != null) return 0;  // a picture neither focuses nor lights
        return nat() ? nativeDeviceControls(index) : 0;
    }

    public static boolean hasAutofocus(int index) {
        return (getControls(index) & CONTROL_AUTOFOCUS) != 0;
    }

    public static boolean hasTorch(int index) {
        return (getControls(index) & CONTROL_TORCH) != 0;
    }

    /** android.hardware.camera.autofocus: some camera really autofocuses. */
    public static boolean anyCameraHasAutofocus() {
        int n = getDeviceCount();
        for (int i = 0; i < n; i++) if (hasAutofocus(i)) return true;
        return false;
    }

    /** android.hardware.camera.flash: some camera really has a torch. */
    public static boolean anyCameraHasTorch() {
        int n = getDeviceCount();
        for (int i = 0; i < n; i++) if (hasTorch(i)) return true;
        return false;
    }

    /** FOCUS_HOLD or FOCUS_CONTINUOUS; applied while the session captures. */
    public static void setFocusMode(long session, int mode) {
        session = Pictures.route(session);
        if (session > 0) nativeSetFocusMode(session, mode);
    }

    /** A one-shot focus on a capturing session: blocks up to timeoutMs (call
     *  it off the app's threads). AF_FOCUSED (the lens is then held),
     *  AF_NOT_FOCUSED, or AF_FAILED (no autofocus, not capturing, cancelled). */
    public static int autoFocus(long session, int timeoutMs) {
        session = Pictures.route(session);
        if (Virtual.IsPicture(session)) return AF_FOCUSED;  // a picture is always in focus
        return session > 0 ? nativeAutoFocus(session, timeoutMs) : AF_FAILED;
    }

    public static void cancelAutoFocus(long session) {
        session = Pictures.route(session);
        if (session > 0) nativeCancelAutoFocus(session);
    }

    /** FOCUS_STATE_*: the camera's own focusing while it focuses by itself. */
    public static int focusState(long session) {
        session = Pictures.route(session);
        if (Virtual.IsPicture(session)) return FOCUS_STATE_FOCUSED;
        return session > 0 ? nativeFocusState(session) : FOCUS_STATE_UNKNOWN;
    }

    /** Turns the torch of a capturing session on or off; false when the
     *  camera has none or the driver refused. */
    public static boolean setTorch(long session, boolean on) {
        session = Pictures.route(session);
        return session > 0 && nativeSetTorch(session, on);
    }

    /** Whether the formats, focus and flash describe a picture now (a picture answer holds), not the
     *  webcam: a cache of them (camera2's characteristics) must not keep one for the other. */
    public static boolean describesPicture() {
        return Pictures.active() != null;
    }

    /** Number of (resolution, frame-rate range) entries the device advertises. */
    public static int getFormatCount(int index) {
        if (Pictures.active() != null) return Pictures.FORMATS.length;
        return nat() ? nativeFormatCount(index) : Virtual.FormatCount(index);
    }

    public static int getFormatWidth(int device, int format) {
        if (Pictures.active() != null) return Pictures.formatWidth(format);
        return nat() ? nativeFormatWidth(device, format) : Virtual.FormatWidth(device, format);
    }

    public static int getFormatHeight(int device, int format) {
        if (Pictures.active() != null) return Pictures.formatHeight(format);
        return nat() ? nativeFormatHeight(device, format) : Virtual.FormatHeight(device, format);
    }

    public static double getFormatMinFps(int device, int format) {
        if (Pictures.active() != null) return 15;
        return nat() ? nativeFormatMinFps(device, format) : Virtual.FormatMinFps(device, format);
    }

    public static double getFormatMaxFps(int device, int format) {
        if (Pictures.active() != null) return 30;
        return nat() ? nativeFormatMaxFps(device, format) : Virtual.FormatMaxFps(device, format);
    }

    // ---- Authorization ---------------------------------------------------

    /** Current camera access: one of AUTH_*. Never prompts, never blocks. */
    public static int getAuthStatus() {
        return nat() ? nativeAuthStatus() : Virtual.AuthStatus();
    }

    /**
     * Kick off the system permission prompt. NON-BLOCKING: it returns
     * immediately and the user's answer arrives later, so poll
     * {@link #getAuthStatus()} rather than assuming a result. Blocking here
     * would deadlock an app that requested permission from its UI thread,
     * which is what an Android app does.
     *
     * <p>No-op when the status is already decided. Windows has nothing to ask
     * (see AUTH_*).
     */
    public static void requestAuth() {
        if (isAvailable()) nativeRequestAuth();
    }

    // ---- Session ---------------------------------------------------------

    /**
     * Open a capture session on a device. This is the call that touches the
     * protected resource.
     *
     * @return a session handle, or {@link #NO_SESSION} when the device does not
     *         exist or access is denied. Never blocks indefinitely.
     */
    public static long open(int index) {
        long session = nat() ? nativeOpen(index) : Virtual.Open(index);
        Pictures.opened(session, index);
        return session;
    }

    /** An open that is never given a picture instead (Pictures): the torch,
     *  which needs the webcam's own device. */
    public static long openDevice(int index) {
        long session = open(index);
        Pictures.never(session);
        return session;
    }

    /**
     * Request a capture size and frame rate. Picks the advertised format
     * closest in area to the request and clamps fps into its supported range,
     * so a request that does not match exactly still yields a working session.
     * Call before {@link #start}, then read back {@link #getWidth}/
     * {@link #getHeight} -- those are what the app will actually receive.
     */
    public static boolean configure(long session, int width, int height, int fps) {
        session = Pictures.route(session);
        return session != NO_SESSION && (session < 0 ? Virtual.Configure(session, width, height, fps) : nativeConfigure(session, width, height, fps));
    }

    /** Negotiated width. Valid after configure(); this is the truth, not the request. */
    public static int getWidth(long session) {
        session = Pictures.route(session);
        return session == NO_SESSION ? 0 : session < 0 ? Virtual.Width(session) : nativeWidth(session);
    }

    /** Negotiated height. */
    public static int getHeight(long session) {
        session = Pictures.route(session);
        return session == NO_SESSION ? 0 : session < 0 ? Virtual.Height(session) : nativeHeight(session);
    }

    public static boolean start(long session) {
        session = Pictures.atStart(session);
        return session != NO_SESSION && (session < 0 ? Virtual.Start(session) : nativeStart(session));
    }

    public static void stop(long session) {
        Pictures.stopped(session);
        session = Pictures.route(session);
        if (session < 0) Virtual.Stop(session); else if (session != NO_SESSION) nativeStop(session);
    }

    /** Tear down. Releases any held frame first, so it is safe to call anytime. */
    public static void close(long session) {
        long stand = Pictures.closed(session);
        if (stand != session) Virtual.Close(stand);
        if (session < 0) Virtual.Close(session); else if (session != NO_SESSION) nativeClose(session);
    }

    /**
     * Frames the host has delivered since start(), including ones dropped
     * because the consumer did not drain in time. A counter that advances is
     * the only honest proof that capture is actually live -- use it rather than
     * assuming a started session is producing frames.
     */
    public static long framesDelivered(long session) {
        session = Pictures.route(session);
        return session == NO_SESSION ? 0L : session < 0 ? Virtual.FramesDelivered(session) : nativeFramesDelivered(session);
    }

    // ---- Frame handoff ---------------------------------------------------

    /**
     * Take the most recent frame, dropping any older undrained one -- the same
     * "latest wins" policy as ImageReader.acquireLatestImage().
     *
     * @return false when no frame has arrived yet, or when one is already held.
     *         Must be paired with {@link #release} in a finally block.
     */
    public static boolean acquire(long session) {
        return Pictures.acquire(session);
    }

    /** Release the acquired frame. All its plane buffers die here. */
    public static void release(long session) {
        Pictures.release(session);
    }

    /**
     * A direct, zero-copy ByteBuffer over one plane of the held frame.
     * Plane 0 is Y, plane 1 is U (Cb), plane 2 is V (Cr), matching the AOSP
     * YUV_420_888 guarantee on plane ordering.
     *
     * <p>Planes 1 and 2 are two interleaved views of the SAME native chroma
     * plane, one byte apart, both with a pixel stride of 2 -- the semiplanar
     * (NV12) case the YUV_420_888 spec explicitly allows. Always step by
     * {@link #pixelStride} and {@link #rowStride}; never assume the buffer is
     * tightly packed, because the capture buffer's rows are padded.
     *
     * <p>Valid only until {@link #release}. Null when no frame is held.
     */
    public static ByteBuffer planeBuffer(long session, int plane) {
        session = Pictures.frameSource(session);
        return session == NO_SESSION ? null : session < 0 ? Virtual.PlaneBuffer(session, plane) : nativePlaneBuffer(session, plane);
    }

    /** Bytes between the starts of consecutive rows -- Plane.getRowStride(). */
    public static int rowStride(long session, int plane) {
        session = Pictures.frameSource(session);
        return session == NO_SESSION ? 0 : session < 0 ? Virtual.RowStride(session, plane) : nativeRowStride(session, plane);
    }

    /**
     * Bytes between consecutive samples in a row -- Plane.getPixelStride().
     * 1 for the Y plane and 2 for both chroma planes on this backend.
     */
    public static int pixelStride(long session, int plane) {
        session = Pictures.frameSource(session);
        return session == NO_SESSION ? 0 : session < 0 ? Virtual.PixelStride(session, plane) : nativePixelStride(session, plane);
    }

    /**
     * Frame timestamp in nanoseconds, for Image.getTimestamp(). Monotonic host
     * clock, not comparable with other subsystems -- which is exactly camera2's
     * TIMESTAMP_SOURCE_UNKNOWN contract, so that is what should be reported.
     */
    public static long frameTimestamp(long session) {
        session = Pictures.frameSource(session);
        return session == NO_SESSION ? 0L : session < 0 ? Virtual.FrameTimestamp(session) : nativeFrameTimestamp(session);
    }

    /** Monotonically increasing counter of ACQUIRED frames (not delivered ones). */
    public static long frameNumber(long session) {
        session = Pictures.frameSource(session);
        return session == NO_SESSION ? 0L : session < 0 ? Virtual.FrameNumber(session) : nativeFrameNumber(session);
    }

    // ---- Newest-frame RGBA copy (the SurfaceTexture consumer path) -------
    //
    // Independent of acquire()/release(): these read a session-held reference
    // to the NEWEST delivered frame, so a SurfaceTexture latch never steals a
    // frame from an ImageReader in the same session and never fails because an
    // Image is outstanding. The NV12 -> RGB conversion happens in native code,
    // where the capture buffer's row strides are still authoritative (rows may
    // be padded; a row offset must never be computed from the width).
    //
    // Row 0 of the output is the TOP image row -- Android buffer memory
    // layout -- which is why the transform matrix handed to SurfaceTexture
    // consumers is AOSP's mtxFlipV (GLConsumer.cpp: the flip maps GL
    // convention to "(0, 0) is the top-left corner").

    /** PTS (ns) of the newest delivered frame, 0 when none has arrived.
     *  Advances with every delivery; cheap enough to poll. */
    public static long latestFrameTimestamp(long session) {
        session = Pictures.route(session);
        return session == NO_SESSION ? 0L : session < 0 ? Virtual.LatestTimestamp(session) : nativeLatestTimestamp(session);
    }

    /**
     * Convert the newest frame to RGBA8888 bytes (memory order R,G,B,A; rows
     * tightly packed at width*4 -- glTexImage2D(GL_RGBA, GL_UNSIGNED_BYTE)
     * ready).
     *
     * @param dst  a DIRECT ByteBuffer; capacity is read from the buffer itself
     * @param dims int[2] out-parameter, set to the frame's width/height
     *             whenever a frame exists (including on a too-small failure,
     *             so the caller can size the buffer and retry)
     * @return the frame's PTS in ns (clamped to >= 1), or 0 when no frame has
     *         arrived or the buffer is too small
     */
    public static long copyLatestRgba(long session, ByteBuffer dst, int[] dims) {
        session = Pictures.route(session);
        return session == NO_SESSION ? 0L : session < 0 ? Virtual.CopyLatestRgba(session, dst, dims) : nativeCopyLatestRgba(session, dst, dims);
    }

    /**
     * Same conversion packed as 0xAARRGGBB ints (Bitmap.setPixels order,
     * alpha always 0xFF). dst length is in pixels.
     */
    public static long copyLatestArgb(long session, int[] dst, int[] dims) {
        session = Pictures.route(session);
        return session == NO_SESSION ? 0L : session < 0 ? Virtual.CopyLatestArgb(session, dst, dims) : nativeCopyLatestArgb(session, dst, dims);
    }

    // ---- Virtual camera (Win.apk) ------------------------------------------
    //
    // With no webcam (or before the Windows host had a capture engine) every
    // app saw ZERO cameras -- and apps whose
    // screen IS a camera preview refuse to open that screen at all. WhatsApp's
    // Settings > Linked devices > Link a device toasts "can't start the camera,
    // restart the device" and finishes, which also hides the "link with phone
    // number instead" button that lives on the same screen and needs no camera.
    //
    // When the natives are not bound, a single virtual back camera is reported
    // instead: it opens, negotiates a real size, and delivers dark-grey NV12
    // frames at 30 fps, so preview screens stay up and their camera-free
    // controls work. MACAPK_VIRTUAL_CAMERA=0 restores the old "no camera".
    // Virtual session handles are negative, so they never collide with a native

    // The Windows host binds every unimplemented native to a stub that returns
    // 0 ("native not implemented on Windows yet"), so isAvailable() is true
    // there and nativeDeviceCount() answers 0. "Bound but no device" therefore
    // falls through to the virtual camera too. Re-checked at most every 2 s so
    // a camera that appears later (a native backend, a USB webcam) wins.
    private static volatile long sNativeCheckedAt;
    private static volatile boolean sNativeHasDevices;
    private static boolean nat() {
        if (!isAvailable()) return false;
        long now = System.nanoTime();
        if (sNativeCheckedAt == 0 || now - sNativeCheckedAt > 2_000_000_000L) {
            sNativeHasDevices = nativeDeviceCount() > 0;
            sNativeCheckedAt = now;
        }
        return sNativeHasDevices;
    }

    static final class Virtual {
        private Virtual() {}
        private static final int[][] FORMATS = { {1280, 720}, {640, 480} };
        private static final long FRAME_NS = 33_333_333L;
        private static final byte LUMA = 0x28;

        private static final class S {
            int w = 1280, h = 720;
            Picture picture;                 // a picture session: its frames are this picture
            int[] argb;                      // the picture fitted into w x h
            volatile long startNs;           // 0 = stopped
            boolean held;
            long lastIndex = -1, acquired, heldIndex;
            java.nio.ByteBuffer y, uv;
        }
        private static final java.util.concurrent.ConcurrentHashMap<Long, S> SESSIONS =
                new java.util.concurrent.ConcurrentHashMap<>();
        private static final java.util.concurrent.atomic.AtomicLong NEXT =
                new java.util.concurrent.atomic.AtomicLong(-1);

        static int DeviceCount() { return 1; }
        static String DeviceId(int i) { return i == 0 ? "winapk-virtual-0" : null; }
        static String DeviceName(int i) { return i == 0 ? "Win.apk Virtual Camera" : null; }
        static int DeviceFacing(int i) { return i == 0 ? FACING_BACK : -1; }
        static int FormatCount(int i) { return i == 0 ? FORMATS.length : 0; }
        static int FormatWidth(int d, int f) { return d == 0 && f >= 0 && f < FORMATS.length ? FORMATS[f][0] : 0; }
        static int FormatHeight(int d, int f) { return d == 0 && f >= 0 && f < FORMATS.length ? FORMATS[f][1] : 0; }
        static double FormatMinFps(int d, int f) { return 15; }
        static double FormatMaxFps(int d, int f) { return 30; }
        static int AuthStatus() { return AUTH_AUTHORIZED; }

        static long Open(int index) {
            if (index != 0) return NO_SESSION;
            long id = NEXT.getAndDecrement();
            SESSIONS.put(id, new S());
            return id;
        }
        /** A session whose frames are `picture` (Pictures). */
        static long OpenPicture(Picture picture) {
            long id = NEXT.getAndDecrement();
            S s = new S();
            s.picture = picture;
            s.w = Pictures.FORMATS[0][0];
            s.h = Pictures.FORMATS[0][1];
            SESSIONS.put(id, s);
            return id;
        }
        /** A picture session at exactly w x h (it stands in for a session the
         *  app set to that size). */
        static void ConfigureExact(long session, int w, int h) {
            S s = SESSIONS.get(session);
            if (s == null || w <= 0 || h <= 0) return;
            synchronized (s) { s.w = w; s.h = h; s.y = null; s.uv = null; s.argb = null; }
        }
        static boolean IsPicture(long session) {
            if (session >= 0) return false;
            S s = SESSIONS.get(session);
            return s != null && s.picture != null;
        }
        static boolean Configure(long session, int w, int h, int fps) {
            S s = SESSIONS.get(session);
            if (s == null) return false;
            if (s.picture != null) {
                // A picture is fitted to any size: exactly the one asked for (even, as NV12 needs).
                ConfigureExact(session, Math.max(2, w & ~1), Math.max(2, h & ~1));
                return true;
            }
            long want = (long) Math.max(w, 1) * Math.max(h, 1);
            int[] best = FORMATS[0];
            for (int[] f : FORMATS)
                if (Math.abs((long) f[0] * f[1] - want) < Math.abs((long) best[0] * best[1] - want)) best = f;
            synchronized (s) { s.w = best[0]; s.h = best[1]; s.y = null; s.uv = null; }
            return true;
        }

        /** The frame's pixels, made once per size: the grey of the camera
         *  without a webcam, or the picture fitted. Under s's lock. */
        private static void frame(S s) {
            if (s.y != null) return;
            s.y = java.nio.ByteBuffer.allocateDirect(s.w * s.h);
            s.uv = java.nio.ByteBuffer.allocateDirect(s.w * (s.h / 2));
            if (s.picture != null) {
                s.argb = Pictures.fit(s.picture, s.w, s.h);
                Pictures.toNv12(s.argb, s.w, s.h, s.y, s.uv);
                return;
            }
            while (s.y.hasRemaining()) s.y.put(LUMA);
            s.y.clear();
            while (s.uv.hasRemaining()) s.uv.put((byte) 0x80);
            s.uv.clear();
        }
        static int Width(long session) { S s = SESSIONS.get(session); return s == null ? 0 : s.w; }
        static int Height(long session) { S s = SESSIONS.get(session); return s == null ? 0 : s.h; }
        static boolean Start(long session) {
            S s = SESSIONS.get(session);
            if (s == null) return false;
            // A restart counts its frames from 0 again: the last one taken before the stop must not hold
            // back the new ones (a stop and start, or "back to camera" with no webcam, gave none for as
            // long as the first run had lasted).
            if (s.startNs == 0) synchronized (s) { s.startNs = System.nanoTime(); s.lastIndex = -1; }
            return true;
        }
        static void Stop(long session) { S s = SESSIONS.get(session); if (s != null) s.startNs = 0; }
        static void Close(long session) { SESSIONS.remove(session); }

        private static long index(S s) {
            long st = s.startNs;
            return st == 0 ? -1 : (System.nanoTime() - st) / FRAME_NS;
        }
        static long FramesDelivered(long session) {
            S s = SESSIONS.get(session);
            return s == null ? 0 : Math.max(0, index(s) + 1);
        }
        static boolean Acquire(long session) {
            S s = SESSIONS.get(session);
            if (s == null) return false;
            synchronized (s) {
                long i = index(s);
                if (s.held || i < 0 || i <= s.lastIndex) return false;
                frame(s);
                s.lastIndex = i; s.heldIndex = i; s.held = true; s.acquired++;
                return true;
            }
        }
        static void Release(long session) {
            S s = SESSIONS.get(session);
            if (s != null) synchronized (s) { s.held = false; }
        }
        static java.nio.ByteBuffer PlaneBuffer(long session, int plane) {
            S s = SESSIONS.get(session);
            if (s == null) return null;
            synchronized (s) {
                if (!s.held || s.y == null) return null;
                if (plane == 0) return s.y.duplicate();
                java.nio.ByteBuffer c = s.uv.duplicate();
                if (plane == 2) c.position(1);
                return c.slice();
            }
        }
        static int RowStride(long session, int plane) { S s = SESSIONS.get(session); return s == null ? 0 : s.w; }
        static int PixelStride(long session, int plane) { return plane == 0 ? 1 : 2; }
        static long FrameTimestamp(long session) {
            S s = SESSIONS.get(session);
            return s == null || s.startNs == 0 ? 0 : s.startNs + s.heldIndex * FRAME_NS;
        }
        static long FrameNumber(long session) { S s = SESSIONS.get(session); return s == null ? 0 : s.acquired; }
        static long LatestTimestamp(long session) {
            S s = SESSIONS.get(session);
            if (s == null) return 0;
            long i = index(s);
            return i < 0 ? 0 : Math.max(1, s.startNs + i * FRAME_NS);
        }
        static long CopyLatestRgba(long session, java.nio.ByteBuffer dst, int[] dims) {
            S s = SESSIONS.get(session);
            if (s == null || dims == null || dims.length < 2) return 0;
            long ts = LatestTimestamp(session);
            if (ts == 0) return 0;
            int[] px;
            synchronized (s) {
                dims[0] = s.w; dims[1] = s.h;
                frame(s);
                px = s.argb;
            }
            int n = dims[0] * dims[1];
            if (dst == null || dst.capacity() < n * 4) return 0;
            java.nio.ByteBuffer d = dst.duplicate(); d.clear();
            if (px != null) {
                for (int i = 0; i < n; i++) {
                    int c = px[i];
                    d.put((byte) (c >> 16)); d.put((byte) (c >> 8)); d.put((byte) c); d.put((byte) 0xFF);
                }
                return ts;
            }
            for (int i = 0; i < n; i++) { d.put(LUMA); d.put(LUMA); d.put(LUMA); d.put((byte) 0xFF); }
            return ts;
        }
        static long CopyLatestArgb(long session, int[] dst, int[] dims) {
            S s = SESSIONS.get(session);
            if (s == null || dims == null || dims.length < 2) return 0;
            long ts = LatestTimestamp(session);
            if (ts == 0) return 0;
            int[] px;
            synchronized (s) {
                dims[0] = s.w; dims[1] = s.h;
                frame(s);
                px = s.argb;
            }
            int n = dims[0] * dims[1];
            if (dst == null || dst.length < n) return 0;
            if (px != null) System.arraycopy(px, 0, dst, 0, n);
            else java.util.Arrays.fill(dst, 0, n, 0xFF000000 | (LUMA << 16) | (LUMA << 8) | LUMA);
            return ts;
        }
    }

    // ---- A picture as the camera (Win.apk) ---------------------------------
    //
    // A PC's webcam is often a poor stand-in for a phone's back camera: a
    // fixed-focus 640x480 webcam never gives a cheque scanner a picture sharp
    // enough to read, and many PCs have no camera at all. So a picture file
    // can be the camera: 30 frames a second of the picture, upright, fitted
    // into the size the app chose, down every path a webcam frame takes (YUV
    // for an ImageReader or a preview callback, RGBA for a preview, a still).
    //
    // Nothing pops up for an app in general. While an app captures from a back
    // camera, a small button over its window offers "Picture file" (and then
    // "Back to camera"); a picture chosen there stands in for the capturing
    // sessions at the sizes they were set to. Only the cheque scanners Win.apk
    // knows (KNOWN_SCANNERS, by their screen's class) are asked, in Win.apk's
    // own dialog (Win.apk.exe camera-source), when they start the camera and
    // before the size is fixed. An open alone asks nothing: an anti-fraud SDK
    // opens every camera at a bank app's start to read its sizes. An answer
    // holds while any camera of the app captures and for GRACE after the last
    // stops (a scanner restarts its camera several times); after that the next
    // start is a new capture, asked again, so one cheque's picture is never the
    // next one's. While a picture answer holds the cameras offer a picture's
    // sizes (1920x1080 even from a 640x480 webcam). A frame the app holds stays
    // valid where it came from across a switch (HELD), and a picture is shrunk
    // to 4096 on its long side as it is decoded.
    //
    // WINAPK_CAMERA_PICTURE (or -Dwinapk.camera.picture): a picture file that
    // answers for every app when its camera starts (tests; a PC with no
    // camera), or "off". The torch's own open never gets a picture.

    /** A picture as 0xAARRGGBB pixels, rows top first. */
    public static final class Picture {
        final int[] argb;
        final int width, height;

        public Picture(int[] argb, int width, int height) {
            if (argb == null || width <= 0 || height <= 0 || argb.length < width * height) {
                throw new IllegalArgumentException("bad picture " + width + "x" + height);
            }
            this.argb = argb;
            this.width = width;
            this.height = height;
        }
    }

    static final class Pictures {
        private Pictures() {}

        /** The sizes a picture is offered at: a phone back camera's usual
         *  4:3 and 16:9 ones, largest first. */
        static final int[][] FORMATS = {
            {1920, 1080}, {1600, 1200}, {1280, 960}, {1280, 720}, {1024, 768}, {640, 480},
        };
        static final long GRACE_NS = 5_000_000_000L;

        private static final Object LOCK = new Object();
        private static volatile boolean sDecided;    // an answer was given (it holds while holds())
        private static volatile Picture sAnswer;     // its picture; null: the camera itself
        private static volatile long sUntilNs;       // once none captures, the answer holds until then
        private static final java.util.Set<Long> NEVER =
                java.util.concurrent.ConcurrentHashMap.newKeySet();
        /** A session capturing now -> the facing of its camera. */
        private static final java.util.Map<Long, Integer> STARTED =
                new java.util.concurrent.ConcurrentHashMap<>();
        private static final java.util.Map<Long, Integer> FACING =
                new java.util.concurrent.ConcurrentHashMap<>();
        /** A session under a picture answer -> the picture session standing in for it. */
        private static final java.util.Map<Long, Long> STAND_IN =
                new java.util.concurrent.ConcurrentHashMap<>();
        /** A session whose app holds a frame -> the session that frame came from. A held frame stays valid
         *  where it came from until the app releases it, whatever the button switches meanwhile: its plane
         *  buffers are that source's memory (a webcam frame's is native, freed by its release). */
        private static final java.util.Map<Long, Long> HELD =
                new java.util.concurrent.ConcurrentHashMap<>();
        /** Picture sessions "back to camera" took away while the app held one of their frames: closed at
         *  that frame's release (or the session's close). */
        private static final java.util.Set<Long> RETIRED =
                java.util.concurrent.ConcurrentHashMap.newKeySet();
        /** Taking a frame, giving it back and retiring its source: one at a time. */
        private static final Object FRAMES = new Object();
        /** A press of the button is being answered (its file dialog, its switch). */
        private static final java.util.concurrent.atomic.AtomicBoolean PRESSING =
                new java.util.concurrent.atomic.AtomicBoolean();

        /** The screens of the cheque scanners Win.apk knows, by their class's package: asked about when they
         *  start the camera (Scanovate: Bank Hapoalim, Leumi, Mercantile). */
        static final String[] KNOWN_SCANNERS = { "scanovatecheque." };

        /** Whether the answer still holds: a camera captures, or the last stopped less than GRACE ago. Once it
         *  has run out the next start is a new capture (asked again, or the camera): a picture chosen for one
         *  cheque is never the next one's. */
        private static boolean holds() {
            return sDecided && (!STARTED.isEmpty() || System.nanoTime() - sUntilNs < 0);
        }

        /** A capturing session ends (stop or close): the answer holds GRACE from now if it was the last. Set
         *  before it leaves STARTED, so holds() never sees neither. */
        private static void capturingEnds() {
            synchronized (LOCK) {
                sUntilNs = System.nanoTime() + GRACE_NS;
            }
        }

        /** The picture the cameras are now (their sizes are a picture's), or null. */
        static Picture active() {
            Picture p = sAnswer;
            return p != null && holds() ? p : null;
        }

        static int formatWidth(int f) { return f >= 0 && f < FORMATS.length ? FORMATS[f][0] : 0; }
        static int formatHeight(int f) { return f >= 0 && f < FORMATS.length ? FORMATS[f][1] : 0; }

        /** The session that answers for `session`: its picture stand-in, or itself. */
        static long route(long session) {
            Long stand = STAND_IN.get(session);
            return stand != null ? stand : session;
        }

        /** The session the held frame's planes, strides and stamps are read from: where it came from. */
        static long frameSource(long session) {
            Long src = HELD.get(session);
            return src != null ? src : route(session);
        }

        /** A frame from the session that answers for `session` now; one at a time, as a session holds one. */
        static boolean acquire(long session) {
            if (session == NO_SESSION) return false;
            synchronized (FRAMES) {
                if (HELD.containsKey(session)) return false;
                long src = route(session);
                boolean ok = src != NO_SESSION && (src < 0 ? Virtual.Acquire(src) : nativeAcquire(src));
                if (ok) HELD.put(session, src);
                return ok;
            }
        }

        /** The held frame back to where it came from; a picture session retired meanwhile closes now. */
        static void release(long session) {
            synchronized (FRAMES) {
                Long src = HELD.remove(session);
                long from = src != null ? src : route(session);
                if (from < 0) Virtual.Release(from); else if (from != NO_SESSION) nativeRelease(from);
                if (src != null && RETIRED.remove(src)) Virtual.Close(src);
            }
        }

        static void opened(long session, int index) {
            if (session == NO_SESSION) return;
            FACING.put(session, getDeviceFacing(index));
        }

        static void never(long session) {
            if (session != NO_SESSION) NEVER.add(session);
        }

        /** A session stops capturing. */
        static void stopped(long session) {
            if (!STARTED.containsKey(session)) return;
            capturingEnds();
            if (STARTED.remove(session) != null) button();
        }

        /** A session closes: returns its stand-in (to close too), or itself. */
        static long closed(long session) {
            Long stand;
            synchronized (FRAMES) {
                stand = STAND_IN.remove(session);
                // A frame still held: the session's own (its close releases it), a stand-in's (closed with
                // it), or a retired picture's, closed here.
                Long src = HELD.remove(session);
                if (src != null && RETIRED.remove(src)) Virtual.Close(src);
            }
            NEVER.remove(session);
            FACING.remove(session);
            if (STARTED.containsKey(session)) capturingEnds();
            boolean was = STARTED.remove(session) != null;
            if (was || stand != null) button();
            return stand != null ? stand : session;
        }

        /** The class of the app's top screen starts with one of KNOWN_SCANNERS. */
        static boolean knownScanner() {
            try {
                Object top = ActivityHost.peek();
                if (top == null) return false;
                String name = top.getClass().getName();
                for (String prefix : KNOWN_SCANNERS) if (name.startsWith(prefix)) return true;
            } catch (Throwable t) {
                // no activity host (a plain JVM)
            }
            return false;
        }

        /**
         * A session starts capturing: the moment an app shows the camera (an open alone is often a probe:
         * Trusteer's opens every camera at the app's start to read its sizes). Nothing is asked unless the top
         * screen is a cheque scanner Win.apk knows (KNOWN_SCANNERS), before it has chosen a size it could not
         * change; any other app gets the camera and the picture button (button). Under a picture answer a
         * picture session of the size this one was set to stands in for it (the webcam is never started).
         * Returns the session to start.
         */
        static long atStart(long session) {
            if (session == NO_SESSION || NEVER.contains(session)) return route(session);
            Long stand = STAND_IN.get(session);
            if (stand != null) return stand;
            if (Virtual.IsPicture(session)) return session;
            Picture p;
            synchronized (LOCK) {
                if (!holds()) {
                    // An earlier capture's answer has run out (and its picture is let go).
                    sDecided = false;
                    sAnswer = null;
                    String fixed = fixedAnswer();
                    if (fixed != null) {
                        sAnswer = fixed.equalsIgnoreCase("off") || fixed.equals("0") ? null : loadLogged(fixed);
                        sDecided = true;
                    } else if (knownScanner() && !Integer.valueOf(FACING_FRONT).equals(FACING.get(session))) {
                        // A back camera only: a scanner's selfie or liveness check is the person, never a file.
                        sAnswer = ask();
                        sDecided = true;
                    }
                    if (sDecided) sUntilNs = System.nanoTime() + GRACE_NS;
                }
                p = holds() ? sAnswer : null;
            }
            Integer facing = FACING.get(session);
            STARTED.put(session, facing != null ? facing : FACING_BACK);
            if (p != null) {
                long pic = standIn(session, p);
                button();
                return pic;
            }
            button();
            return session;
        }

        /** A picture session at `session`'s size, started, in its stead. */
        private static long standIn(long session, Picture p) {
            int w = session < 0 ? Virtual.Width(session) : nativeWidth(session);
            int h = session < 0 ? Virtual.Height(session) : nativeHeight(session);
            long pic = Virtual.OpenPicture(p);
            Virtual.ConfigureExact(pic, w, h);
            Virtual.Start(pic);
            STAND_IN.put(session, pic);
            System.err.println("[camera] a picture stands in for the camera, at the " + w + "x" + h + " it was set to");
            return pic;
        }

        /** The button over the app's window: "Back to camera" while a picture stands in, "Picture file" while a
         *  back camera captures, else none. */
        static void button() {
            int state = 0;
            if (!STAND_IN.isEmpty()) state = 2;
            else for (Integer f : STARTED.values()) if (f != null && f != FACING_FRONT) state = 1;
            if (!isAvailable()) return;
            try {
                nativeSetPictureButton(state);
            } catch (UnsatisfiedLinkError e) {
                // a runtime without the button
            }
        }

        /** The button was pressed: a file for the cameras capturing now, or back to the camera. */
        static void pressed() {
            if (!PRESSING.compareAndSet(false, true)) return;  // a press is being answered
            try {
                if (!STAND_IN.isEmpty()) {
                    toCamera();
                    return;
                }
                Picture p = null;
                try {
                    int[] dims = new int[2];
                    int[] px = nativePickPicture(dims);
                    if (px != null) p = new Picture(px, dims[0], dims[1]);
                } catch (Throwable t) {  // also an OutOfMemoryError: the camera stays
                    System.err.println("[camera] the picture could not be used: " + t);
                    return;
                }
                if (p != null) toPicture(p);
            } finally {
                PRESSING.set(false);
            }
        }

        /** Every capturing session gets `p` in its stead, at its own size, now; the webcams stop. */
        static void toPicture(Picture p) {
            synchronized (LOCK) {
                sAnswer = p;
                sDecided = true;
                sUntilNs = System.nanoTime() + GRACE_NS;
            }
            for (Long session : new java.util.ArrayList<>(STARTED.keySet())) {
                if (NEVER.contains(session) || STAND_IN.containsKey(session)) continue;
                standIn(session, p);
                // Stopped, not released: a frame the app holds stays valid until it gives it back (HELD).
                if (session > 0) nativeStop(session); else Virtual.Stop(session);
            }
            button();
        }

        /** Back to the cameras themselves, started again where a picture stood in. */
        static void toCamera() {
            synchronized (LOCK) {
                sAnswer = null;
                sDecided = true;
                sUntilNs = System.nanoTime() + GRACE_NS;
            }
            for (java.util.Map.Entry<Long, Long> e : new java.util.ArrayList<>(STAND_IN.entrySet())) {
                long session = e.getKey();
                Long pic = e.getValue();
                synchronized (FRAMES) {
                    if (!STAND_IN.remove(session, pic)) continue;
                    // A picture frame the app still holds keeps its session until it is released.
                    if (pic.equals(HELD.get(session))) RETIRED.add(pic); else Virtual.Close(pic);
                }
                if (STARTED.containsKey(session)) {
                    if (session > 0) nativeStart(session);
                    else Virtual.Start(session);
                }
            }
            System.err.println("[camera] back to the camera");
            button();
        }

        /** WINAPK_CAMERA_PICTURE (or -Dwinapk.camera.picture): a picture file answering for every app, or "off". */
        private static String fixedAnswer() {
            String fixed = System.getenv("WINAPK_CAMERA_PICTURE");
            if (fixed == null || fixed.isEmpty()) fixed = System.getProperty("winapk.camera.picture");
            return fixed == null || fixed.isEmpty() ? null : fixed;
        }

        private static Picture loadLogged(String path) {
            Picture p = load(path);
            System.err.println("[camera] " + (p != null
                    ? "picture " + p.width + "x" + p.height + " as the camera (WINAPK_CAMERA_PICTURE)"
                    : "WINAPK_CAMERA_PICTURE: the picture could not be read, the camera is used"));
            return p;
        }

        /** The question, in Win.apk's own dialog over the app's window (Win.apk.exe camera-source): the
         *  PC's camera (null) or a picture file. */
        private static Picture ask() {
            java.io.File helper = PackageInstallerBackend.locateHelper();
            if (helper == null) return null;
            try {
                java.util.List<String> argv = java.util.Arrays.asList(helper.getPath(), "camera-source",
                        "--webcam", nat() ? "1" : "0", "--source", "android", "--json");
                SpecialAccessHandler.HelperRun run = SpecialAccessHandler.runHelperVerb(argv);
                String line = run.lastLine();
                String status = jsonString(line, "status");
                System.err.println("[camera] which camera: " + (status != null ? status : line));
                if (!"picture".equals(status)) return null;
                String path = jsonString(line, "path");
                Picture p = path != null ? load(path) : null;
                if (p != null) System.err.println("[camera] picture " + p.width + "x" + p.height + " as the camera");
                return p;
            } catch (Throwable t) {  // also an OutOfMemoryError: the camera, not a failed start
                System.err.println("[camera] the camera question failed: " + t);
                return null;
            }
        }

        /** A string field of a one-line JSON object (the helper's), unescaped; null when absent. */
        static String jsonString(String json, String key) {
            if (json == null) return null;
            String k = "\"" + key + "\":\"";
            int i = json.indexOf(k);
            if (i < 0) return null;
            StringBuilder sb = new StringBuilder();
            for (int j = i + k.length(); j < json.length(); j++) {
                char c = json.charAt(j);
                if (c == '"') return sb.toString();
                if (c == '\\' && j + 1 < json.length()) {
                    char n = json.charAt(++j);
                    switch (n) {
                        case 'n': sb.append('\n'); break;
                        case 't': sb.append('\t'); break;
                        case 'r': sb.append('\r'); break;
                        case 'b': sb.append('\b'); break;
                        case 'f': sb.append('\f'); break;
                        case 'u':
                            if (j + 4 < json.length()) {
                                sb.append((char) Integer.parseInt(json.substring(j + 1, j + 5), 16));
                                j += 4;
                            }
                            break;
                        default: sb.append(n);
                    }
                } else {
                    sb.append(c);
                }
            }
            return null;
        }

        /** A picture file: Windows' decoders (WIC, EXIF orientation applied)
         *  where the natives are bound, else the JDK's (a plain JVM's tests). */
        static Picture load(String path) {
            if (isAvailable()) {
                try {
                    int[] dims = new int[2];
                    int[] px = nativeLoadPicture(path, dims);
                    if (px != null) return new Picture(px, dims[0], dims[1]);
                } catch (OutOfMemoryError e) {
                    System.err.println("[camera] the picture is too large to use: " + e);
                    return null;
                } catch (UnsatisfiedLinkError | IllegalArgumentException e) {
                    // the JDK's decoders below
                }
            }
            try {
                Class<?> io = Class.forName("javax.imageio.ImageIO");
                Object img = io.getMethod("read", java.io.File.class).invoke(null, new java.io.File(path));
                if (img == null) return null;
                int w = (Integer) img.getClass().getMethod("getWidth").invoke(img);
                int h = (Integer) img.getClass().getMethod("getHeight").invoke(img);
                int[] px = (int[]) img.getClass()
                        .getMethod("getRGB", int.class, int.class, int.class, int.class, int[].class, int.class, int.class)
                        .invoke(img, 0, 0, w, h, null, 0, w);
                for (int i = 0; i < px.length; i++) px[i] |= 0xFF000000;
                return new Picture(px, w, h);
            } catch (Throwable t) {
                return null;
            }
        }

        /** The picture fitted whole into w x h, centred, black around it: area
         *  averaging when it shrinks (a 12-megapixel photo into 1280x720 keeps
         *  its fine print), bilinear when it grows. */
        static int[] fit(Picture p, int w, int h) {
            int[] out = new int[w * h];
            java.util.Arrays.fill(out, 0xFF000000);
            double scale = Math.min((double) w / p.width, (double) h / p.height);
            int dw = Math.max(1, Math.min(w, (int) Math.round(p.width * scale)));
            int dh = Math.max(1, Math.min(h, (int) Math.round(p.height * scale)));
            int ox = (w - dw) / 2, oy = (h - dh) / 2;
            double sx = (double) p.width / dw, sy = (double) p.height / dh;
            for (int y = 0; y < dh; y++) {
                for (int x = 0; x < dw; x++) {
                    out[(oy + y) * w + ox + x] = sx > 1 || sy > 1
                            ? box(p, x * sx, (x + 1) * sx, y * sy, (y + 1) * sy)
                            : bilinear(p, (x + 0.5) * sx - 0.5, (y + 0.5) * sy - 0.5);
                }
            }
            return out;
        }

        private static int box(Picture p, double x0, double x1, double y0, double y1) {
            int ix0 = (int) x0, iy0 = (int) y0;
            int ix1 = Math.min(p.width, Math.max(ix0 + 1, (int) Math.ceil(x1)));
            int iy1 = Math.min(p.height, Math.max(iy0 + 1, (int) Math.ceil(y1)));
            long r = 0, g = 0, b = 0;
            int n = 0;
            for (int y = iy0; y < iy1; y++) {
                int row = y * p.width;
                for (int x = ix0; x < ix1; x++) {
                    int c = p.argb[row + x];
                    r += (c >> 16) & 0xFF;
                    g += (c >> 8) & 0xFF;
                    b += c & 0xFF;
                    n++;
                }
            }
            return 0xFF000000 | (int) (r / n) << 16 | (int) (g / n) << 8 | (int) (b / n);
        }

        private static int bilinear(Picture p, double fx, double fy) {
            fx = Math.max(0, Math.min(p.width - 1, fx));
            fy = Math.max(0, Math.min(p.height - 1, fy));
            int x0 = (int) fx, y0 = (int) fy;
            int x1 = Math.min(p.width - 1, x0 + 1), y1 = Math.min(p.height - 1, y0 + 1);
            double ax = fx - x0, ay = fy - y0;
            int c00 = p.argb[y0 * p.width + x0], c10 = p.argb[y0 * p.width + x1];
            int c01 = p.argb[y1 * p.width + x0], c11 = p.argb[y1 * p.width + x1];
            int out = 0xFF000000;
            for (int shift = 0; shift <= 16; shift += 8) {
                double top = ((c00 >> shift) & 0xFF) * (1 - ax) + ((c10 >> shift) & 0xFF) * ax;
                double bot = ((c01 >> shift) & 0xFF) * (1 - ax) + ((c11 >> shift) & 0xFF) * ax;
                out |= ((int) Math.round(top * (1 - ay) + bot * ay) & 0xFF) << shift;
            }
            return out;
        }

        /** ARGB to NV12 (BT.601, studio range, as a webcam's frames are): the
         *  Y plane, then U and V interleaved, each the mean of a 2x2 block. */
        static void toNv12(int[] argb, int w, int h, java.nio.ByteBuffer y, java.nio.ByteBuffer uv) {
            for (int i = 0; i < w * h; i++) {
                int c = argb[i];
                int r = (c >> 16) & 0xFF, g = (c >> 8) & 0xFF, b = c & 0xFF;
                y.put(i, (byte) (((66 * r + 129 * g + 25 * b + 128) >> 8) + 16));
            }
            for (int cy = 0; cy < h / 2; cy++) {
                for (int cx = 0; cx < w / 2; cx++) {
                    int r = 0, g = 0, b = 0;
                    for (int k = 0; k < 4; k++) {
                        int c = argb[(cy * 2 + (k >> 1)) * w + cx * 2 + (k & 1)];
                        r += (c >> 16) & 0xFF;
                        g += (c >> 8) & 0xFF;
                        b += c & 0xFF;
                    }
                    r >>= 2; g >>= 2; b >>= 2;
                    int at = cy * w + cx * 2;
                    uv.put(at, (byte) (((-38 * r - 74 * g + 112 * b + 128) >> 8) + 128));
                    uv.put(at + 1, (byte) (((112 * r - 94 * g - 18 * b + 128) >> 8) + 128));
                }
            }
        }
    }

    // ---- natives ---------------------------------------------------------

    private static native int    nativeDeviceCount();
    private static native String nativeDeviceId(int index);
    private static native String nativeDeviceName(int index);
    private static native int    nativeDeviceFacing(int index);
    private static native int    nativeDeviceSensorOrientation(int index);
    private static native int    nativeDeviceControls(int index);
    private static native void   nativeSetFocusMode(long session, int mode);
    private static native int    nativeAutoFocus(long session, int timeoutMs);
    private static native void   nativeCancelAutoFocus(long session);
    private static native int    nativeFocusState(long session);
    private static native boolean nativeSetTorch(long session, boolean on);

    private static native int    nativeFormatCount(int index);
    private static native int    nativeFormatWidth(int device, int format);
    private static native int    nativeFormatHeight(int device, int format);
    private static native double nativeFormatMinFps(int device, int format);
    private static native double nativeFormatMaxFps(int device, int format);

    private static native int    nativeAuthStatus();
    private static native void   nativeRequestAuth();

    private static native long   nativeOpen(int index);
    private static native boolean nativeConfigure(long session, int w, int h, int fps);
    private static native int    nativeWidth(long session);
    private static native int    nativeHeight(long session);
    private static native boolean nativeStart(long session);
    private static native void   nativeStop(long session);
    private static native void   nativeClose(long session);
    private static native long   nativeFramesDelivered(long session);

    private static native boolean    nativeAcquire(long session);
    private static native void       nativeRelease(long session);
    private static native ByteBuffer nativePlaneBuffer(long session, int plane);
    private static native int        nativeRowStride(long session, int plane);
    private static native int        nativePixelStride(long session, int plane);
    private static native long       nativeFrameTimestamp(long session);
    private static native long       nativeFrameNumber(long session);

    private static native long nativeLatestTimestamp(long session);
    private static native long nativeCopyLatestRgba(long session, ByteBuffer dst, int[] dims);
    private static native long nativeCopyLatestArgb(long session, int[] dst, int[] dims);

    /** A picture file the user chooses over the app's window (its pixels,
     *  dims set to its size), or null for a cancel; null at once headless. */
    private static native int[] nativePickPicture(int[] dims);
    /** The picture button over the app's window: 0 hidden, 1 "Picture file",
     *  2 "Back to camera" (native_camera.cpp). A press calls macapkPictureButton. */
    private static native void nativeSetPictureButton(int state);

    /** The picture button was pressed (from the button's thread, attached for it). */
    public static void macapkPictureButton() {
        Pictures.pressed();
    }
    /** A picture file decoded (EXIF orientation applied), or null. */
    private static native int[] nativeLoadPicture(String path, int[] dims);
}
