// Win.apk's window under AOSP's own window root: the one display, the window manager service and
// its sessions, and the host surface the frames go to (docs/research/aosp-views.md, step V1).
//
// On Android an app's ViewRootImpl talks to system_server: IWindowManager.openSession gives an
// IWindowSession; addToDisplayAsUser registers the window, relayout gives it a frame, a
// configuration and a SurfaceControl, and ViewRootImpl then draws into the Surface it copies from
// that control. Here the "server" is in the process and the screen is the host window:
//
//   * the display is the host window's box at its density (DisplayConfig's size and density, which
//     change together when the window shows the phone at another scale), handed out as AOSP's
//     DisplayInfo through an IDisplayManager, so DisplayManagerGlobal and Display are AOSP's own;
//   * a window's frame is computed by AOSP's own WindowLayout.computeFrames over the display, as
//     WindowManagerService does with no system bars (the status bar and IME insets come with V2);
//   * its SurfaceControl is Win.apk's (android.view.SurfaceControl stays Win.apk's), sized to the
//     frame, and the Surface ViewRootImpl copies from it draws in software: lockCanvas gives a
//     Canvas on a frame Bitmap (AOSP's graphics) and unlockCanvasAndPost presents it to the host
//     (NativeCocoa.presentBitmap), the same way a SurfaceView's Surface already does;
//   * frames are timed by NativeDisplayEventReceiver's clock, which Choreographer (AOSP's) asks.
//
// One host surface serves the activity windows (the host's render loop ticks it and reports its
// size); a window on top of another (a dialog, a popup) draws into its own Surface, which the host
// shows over the window as it shows any Surface: later presents win (no composition yet).
package com.winapk.aospviews;

import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Rect;
import android.hardware.display.DisplayManagerGlobal;
import android.hardware.display.IDisplayManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.util.MergedConfiguration;
import android.view.Display;
import android.view.DisplayAdjustments;
import android.view.DisplayInfo;
import android.view.IWindow;
import android.view.IWindowManager;
import android.view.IWindowSession;
import android.view.IWindowSessionCallback;
import android.view.InputChannel;
import android.view.InsetsSourceControl;
import android.view.InsetsState;
import android.view.SurfaceControl;
import android.view.WindowLayout;
import android.view.WindowManager;
import android.os.IBinder;
import android.view.View;
import android.view.WindowManagerGlobal;
import android.window.ClientWindowFrames;

import com.macapk.loader.MetalSurfaceCallbacks;
import com.macapk.loader.NativeCocoa;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public final class AospWindows {
    private AospWindows() {}

    static final String TAG = "[aosp-views] ";

    // ---- the display -------------------------------------------------------------------------

    private static volatile Context sMetricsContext;
    private static volatile int sWidthPx, sHeightPx, sDensityDpi;
    private static volatile boolean sRegistered;

    /** The context whose resources give the density (the application's). */
    static void noteContext(Context c) {
        if (sMetricsContext == null && c != null) {
            Context app = c.getApplicationContext();
            sMetricsContext = app != null ? app : c;
        }
    }

    static int widthPx() {
        int w = sWidthPx;
        if (w <= 0) w = com.macapk.loader.DisplayConfig.realWidthPx();
        return w > 0 ? w : 720;
    }

    static int heightPx() {
        int h = sHeightPx;
        if (h <= 0) h = com.macapk.loader.DisplayConfig.realHeightPx();
        return h > 0 ? h : 1280;
    }

    /** The notification manager service: its toast half (ToastService). */
    static volatile android.app.INotificationManager sNotifications;

    /** The application's context, for what the window manager makes itself (toasts). */
    static Context context() { return sMetricsContext; }

    /** The resources the bars' sizes come from (the application's: the framework's dimens). */
    static android.content.res.Resources resources() {
        Context c = sMetricsContext;
        try {
            return c != null ? c.getResources() : null;
        } catch (Throwable t) {
            return null;
        }
    }

    static DisplayMetrics metrics() {
        Context c = sMetricsContext;
        DisplayMetrics m = null;
        try {
            if (c != null) m = c.getResources().getDisplayMetrics();
        } catch (Throwable ignored) {
            // Resources not up yet.
        }
        if (m == null) {
            m = new DisplayMetrics();
            m.setToDefaults();
        }
        return m;
    }

    /** The display's density now (DisplayConfig's: the launch density until the window shows the
     *  phone at another scale), as DisplayInfo.logicalDensityDpi carries it. */
    static int densityDpi() {
        try {
            return com.macapk.loader.DisplayConfig.densityDpi();
        } catch (Throwable t) {
            int d = metrics().densityDpi;
            return d > 0 ? d : DisplayMetrics.DENSITY_DEFAULT;
        }
    }

    /** The one display's DisplayInfo: the host window's box at its density. */
    static DisplayInfo displayInfo() {
        DisplayMetrics m = metrics();
        int w = widthPx(), h = heightPx();
        float hz = 1_000_000_000f / NativeDisplayEventReceiver.frameIntervalNanos();
        DisplayInfo d = new DisplayInfo();
        d.layerStack = 0;
        d.displayId = Display.DEFAULT_DISPLAY;
        d.type = Display.TYPE_INTERNAL;
        d.name = "Built-in Screen";
        d.uniqueId = "local:0";
        d.logicalWidth = w;
        d.logicalHeight = h;
        Rect app = Bars.appBounds();
        d.appWidth = app.width();
        d.appHeight = app.height();
        d.smallestNominalAppWidth = Math.min(w, h);
        d.smallestNominalAppHeight = Math.min(w, h);
        d.largestNominalAppWidth = Math.max(w, h);
        d.largestNominalAppHeight = Math.max(w, h);
        d.rotation = 0;
        d.modeId = 1;
        d.defaultModeId = 1;
        d.renderFrameRate = hz;
        d.supportedModes = new Display.Mode[] {new Display.Mode(1, w, h, hz)};
        d.logicalDensityDpi = densityDpi();
        d.physicalXDpi = m.xdpi > 0 ? m.xdpi : d.logicalDensityDpi;
        d.physicalYDpi = m.ydpi > 0 ? m.ydpi : d.logicalDensityDpi;
        d.state = Display.STATE_ON;
        d.committedState = Display.STATE_ON;
        d.flags = Display.FLAG_SUPPORTS_PROTECTED_BUFFERS | Display.FLAG_TRUSTED;
        d.brightnessMinimum = 0f;
        d.brightnessMaximum = 1f;
        d.brightnessDefault = 0.5f;
        d.presentationDeadlineNanos = NativeDisplayEventReceiver.frameIntervalNanos();
        return d;
    }

    /** Context.getDisplayNoVerify / ViewHost.newDisplay: AOSP's Display of the one display. */
    static Display defaultDisplay() {
        ensureServices();
        DisplayManagerGlobal g = DisplayManagerGlobal.getInstance();
        return g.getCompatibleDisplay(Display.DEFAULT_DISPLAY, DisplayAdjustments.DEFAULT_DISPLAY_ADJUSTMENTS);
    }

    // ---- the services --------------------------------------------------------------------------

    static synchronized void ensureServices() {
        if (sRegistered) return;
        sRegistered = true;
        // The camera's orientation follows the rotation this Display reports.
        com.macapk.loader.CameraBridge.setDisplayRotationSource(() -> displayInfo().rotation);
        Services.register(Context.DISPLAY_SERVICE, IDisplayManager.class, new DisplayService());
        Services.register(Context.WINDOW_SERVICE, IWindowManager.class, new WindowManagerService());
        Services.register(Context.INPUT_METHOD_SERVICE, com.android.internal.view.IInputMethodManager.class,
                new ImeService());
        Services.register(Context.ACCESSIBILITY_SERVICE, android.view.accessibility.IAccessibilityManager.class,
                new AccessibilityService());
        Services.register(Context.INPUT_SERVICE, android.hardware.input.IInputManager.class,
                new InputManagerService());
        Services.register(Context.TEXT_SERVICES_MANAGER_SERVICE,
                com.android.internal.textservice.ITextServicesManager.class, new TextServicesService());
        sNotifications = Services.register(Context.NOTIFICATION_SERVICE, android.app.INotificationManager.class,
                new ToastService());
    }

    /** IDisplayManager, the calls DisplayManagerGlobal makes for the one display. */
    public static final class DisplayService {
        public DisplayInfo getDisplayInfo(int displayId) {
            return displayId == Display.DEFAULT_DISPLAY ? displayInfo() : null;
        }
        public int[] getDisplayIds(boolean includeDisabled) { return new int[] {Display.DEFAULT_DISPLAY}; }
        public android.graphics.Point getStableDisplaySize() {
            return new android.graphics.Point(widthPx(), heightPx());
        }
        public boolean isUidPresentOnDisplay(int uid, int displayId) { return displayId == Display.DEFAULT_DISPLAY; }
        /** The display's wide-gamut colour space, which HWUI takes for a window that asks for wide
         *  colour (HardwareRenderer's display info): Display P3, as a phone's. */
        public int getPreferredWideGamutColorSpaceId() { return android.graphics.ColorSpace.Named.DISPLAY_P3.ordinal(); }
    }

    /** IWindowManager, the calls an app process makes. */
    public static final class WindowManagerService {
        private final WindowSession mSession = new WindowSession();
        private final IWindowSession mSessionProxy = Services.of(IWindowSession.class, mSession);

        public IWindowSession openSession(IWindowSessionCallback callback) { return mSessionProxy; }
        public float getCurrentAnimatorScale() { return 1f; }
        public float getAnimationScale(int which) { return 1f; }
        public float[] getAnimationScales() { return new float[] {1f, 1f, 1f}; }
        public boolean useBLAST() { return false; }
        public boolean hasNavigationBar(int displayId) { return false; }
        public boolean isInTouchMode(int displayId) { return true; }
        public boolean isKeyguardLocked() { return false; }
        public boolean isKeyguardSecure(int userId) { return false; }
        public int getDefaultDisplayRotation() { return 0; }
        public int getDisplayUserRotation(int displayId) { return 0; }
        public void getInitialDisplaySize(int displayId, android.graphics.Point size) { size.set(widthPx(), heightPx()); }
        public void getBaseDisplaySize(int displayId, android.graphics.Point size) { size.set(widthPx(), heightPx()); }
        // The launch density, as the panel's own density is the initial one on a device; the base
        // density is the one in use (wm density).
        public int getInitialDisplayDensity(int displayId) { return DisplayMetrics.DENSITY_DEVICE_STABLE; }
        public int getBaseDisplayDensity(int displayId) { return densityDpi(); }
        public boolean isTaskSnapshotSupported() { return false; }
        public int getDockedStackSide() { return -1; }
    }

    // ---- a window's session ------------------------------------------------------------------

    static final class Win {
        final IWindow window;
        final long added;
        WindowManager.LayoutParams attrs;
        Rect frame = new Rect();
        SurfaceControl surface;
        /** Its layer's size: the control's at first, then what relayoutAsync gave it. */
        int surfaceWidth, surfaceHeight;
        int seq;
        boolean visible;
        int requestedVisibleTypes = android.view.WindowInsets.Type.defaultVisible();
        /** The channel addToDisplay handed out: its receiver is the window's input (InputRouter). */
        InputChannel inputChannel;
        /** Its layer in the graphics DLL (HwuiLayers) and the layer post its Surface carries to it;
         *  whether the window has drawn into it yet. */
        long layer;
        Object post;
        boolean drew;
        /** Its view tree went to the run log (finishDrawing, a popup's or a dialog's first draw). */
        boolean treeLogged;

        Win(IWindow window) {
            this.window = window;
            this.added = sAddSeq.incrementAndGet();
        }
    }

    static final java.util.concurrent.atomic.AtomicLong sAddSeq = new java.util.concurrent.atomic.AtomicLong();

    /** FLAG_SECURE (WindowState.isSecureLocked): while a shown window of the app has it, the host
     *  window is kept out of screenshots and screen capture (NativeCocoa.setSecureContent); pushed on
     *  a change only. -1: not pushed yet. */
    private static int sSecure = -1;

    static synchronized void secureChanged() {
        boolean secure = false;
        for (Win w : sWindows.values()) {
            if (w.visible && w.attrs != null && (w.attrs.flags & WindowManager.LayoutParams.FLAG_SECURE) != 0) {
                secure = true;
                break;
            }
        }
        int v = secure ? 1 : 0;
        if (v == sSecure || (sSecure == -1 && !secure)) return;
        sSecure = v;
        try {
            NativeCocoa.setSecureContent(secure);
        } catch (Throwable t) {
            System.err.println(TAG + "FLAG_SECURE not mirrored on the host window: " + t);
        }
    }
    static final Map<android.os.IBinder, Win> sWindows = new ConcurrentHashMap<>();

    /** The windows a screen reader reads (com.macapk.loader.HostAccessibility), bottom to top as
     *  the compositor stacks them: each shown window's root view (its window token is the
     *  IWindow it was added with). Main thread. */
    static java.util.List<android.view.View> accessibilityRoots() {
        java.util.List<Object[]> shown = new java.util.ArrayList<>();
        for (android.view.View root : WindowManagerGlobal.getInstance().getWindowViews()) {
            android.os.IBinder token = root.getWindowToken();
            Win w = token != null ? sWindows.get(token) : null;
            if (w != null && w.visible && w.attrs != null) shown.add(new Object[] {w, root});
        }
        shown.sort(java.util.Comparator.comparingInt((Object[] e) -> Compositor.band(((Win) e[0]).attrs.type))
                .thenComparingLong(e -> ((Win) e[0]).added));
        java.util.List<android.view.View> out = new java.util.ArrayList<>(shown.size());
        for (Object[] e : shown) out.add((android.view.View) e[1]);
        return out;
    }

    /** IWindowSession: what WindowManagerService does for a window. */
    public static final class WindowSession {
        private final WindowLayout mLayout = new WindowLayout();

        public int addToDisplayAsUser(IWindow window, WindowManager.LayoutParams attrs, int viewVisibility,
                int displayId, int userId, int requestedVisibleTypes, InputChannel outInputChannel,
                InsetsState outInsetsState, InsetsSourceControl.Array outActiveControls, Rect outAttachedFrame,
                float[] outSizeCompatScale) {
            return addToDisplay(window, attrs, viewVisibility, displayId, requestedVisibleTypes, outInputChannel,
                    outInsetsState, outActiveControls, outAttachedFrame, outSizeCompatScale);
        }

        public int addToDisplay(IWindow window, WindowManager.LayoutParams attrs, int viewVisibility,
                int layerStackId, int requestedVisibleTypes, InputChannel outInputChannel,
                InsetsState outInsetsState, InsetsSourceControl.Array outActiveControls, Rect outAttachedFrame,
                float[] outSizeCompatScale) {
            Win w = new Win(window);
            w.attrs = new WindowManager.LayoutParams();
            w.attrs.copyFrom(attrs);
            w.requestedVisibleTypes = requestedVisibleTypes;
            w.inputChannel = outInputChannel;
            sWindows.put(window.asBinder(), w);
            System.err.println(TAG + "window added: " + w.attrs.getTitle() + " type=" + w.attrs.type
                    + " " + w.attrs.width + "x" + w.attrs.height);
            // An application window is the first thing the host window shows (the activity's, as
            // ActivityThread.handleResumeActivity adds it): the host's surface exists from then on.
            if (w.attrs.type >= WindowManager.LayoutParams.FIRST_APPLICATION_WINDOW
                    && w.attrs.type <= WindowManager.LayoutParams.LAST_APPLICATION_WINDOW) {
                ensureHostSurface(appLabel(w.attrs));
            }
            // An activity's window (ActivityThread.handleResumeActivity adds it): its SurfaceViews'
            // GL frames go under the windows, followed after each layout. Once setView returns, the
            // window's views have its token.
            if (w.attrs.type == WindowManager.LayoutParams.TYPE_BASE_APPLICATION) {
                final IBinder token = window.asBinder();
                new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
                    View decor = WindowManagerGlobal.getInstance().getWindowView(token);
                    if (decor != null) AospViewHost.INSTANCE.followSurfaces(decor);
                });
            }
            insetsChanged();
            fillInsets(outInsetsState);
            if (outAttachedFrame != null) outAttachedFrame.set(0, 0, -1, -1);  // not valid: no parent frame
            if (outSizeCompatScale != null && outSizeCompatScale.length > 0) outSizeCompatScale[0] = 1f;
            // The app is visible (WindowManagerService: its activity token is), so ViewRootImpl
            // relayouts the window with its view's own visibility.
            return WindowManagerGlobal.ADD_OKAY | WindowManagerGlobal.ADD_FLAG_APP_VISIBLE
                    | WindowManagerGlobal.ADD_FLAG_IN_TOUCH_MODE;
        }

        public int addToDisplayWithoutInputChannel(IWindow window, WindowManager.LayoutParams attrs,
                int viewVisibility, int layerStackId, InsetsState outInsetsState, Rect outAttachedFrame,
                float[] outSizeCompatScale) {
            return addToDisplay(window, attrs, viewVisibility, layerStackId,
                    android.view.WindowInsets.Type.defaultVisible(), null, outInsetsState, null,
                    outAttachedFrame, outSizeCompatScale);
        }

        public void remove(IWindow window) {
            Win w = sWindows.remove(window.asBinder());
            if (w == null) return;
            System.err.println(TAG + "window removed: " + w.attrs.getTitle());
            if (w.surface != null) { Compositor.detach(w); w.surface.release(); }
            secureChanged();
            // What was under it shows again.
            main().post(() -> { insetsChanged(); Compositor.compose(); });
        }

        public int relayout(IWindow window, WindowManager.LayoutParams attrs, int requestedWidth,
                int requestedHeight, int viewVisibility, int flags, int seq, int lastSyncSeqId,
                ClientWindowFrames outFrames, MergedConfiguration outMergedConfiguration,
                SurfaceControl outSurfaceControl, InsetsState outInsetsState,
                InsetsSourceControl.Array outActiveControls, Bundle outSyncSeqIdBundle) {
            Win w = sWindows.get(window.asBinder());
            if (w == null) {
                w = new Win(window);
                w.attrs = new WindowManager.LayoutParams();
                sWindows.put(window.asBinder(), w);
            }
            return layOut(w, attrs, requestedWidth, requestedHeight, viewVisibility, seq, outFrames,
                    outMergedConfiguration, outSurfaceControl, outInsetsState);
        }

        /** ViewRootImpl's local layout (LOCAL_LAYOUT, on in AOSP 14): a window whose frame changed
         *  its size or its place, not both, computes the frame itself and only tells the server, which
         *  lays the window out all the same (WindowManagerService.relayoutWindow with no outputs). Its
         *  SurfaceControl stays the client's, so a new size is the same layer's new buffer size, as a
         *  BLASTBufferQueue's update gives it on a device: HWUI sees the layer's size change and makes
         *  its surface anew at the next frame. */
        public void relayoutAsync(IWindow window, WindowManager.LayoutParams attrs, int requestedWidth,
                int requestedHeight, int viewVisibility, int flags, int seq, int lastSyncSeqId) {
            Win w = sWindows.get(window.asBinder());
            if (w == null) return;
            layOut(w, attrs, requestedWidth, requestedHeight, viewVisibility, seq, null, null, null, null);
        }

        /** relayout's work; the outputs are null for relayoutAsync. */
        private int layOut(Win w, WindowManager.LayoutParams attrs, int requestedWidth, int requestedHeight,
                int viewVisibility, int seq, ClientWindowFrames outFrames,
                MergedConfiguration outMergedConfiguration, SurfaceControl outSurfaceControl,
                InsetsState outInsetsState) {
            if (attrs != null) w.attrs.copyFrom(attrs);
            w.seq = seq;
            insetsChanged();
            InsetsState state = new InsetsState();
            fillInsets(state);
            Rect bounds = new Rect(0, 0, widthPx(), heightPx());
            ClientWindowFrames frames = outFrames != null ? outFrames : new ClientWindowFrames();
            // WindowManagerService lays a window out with WindowLayout, the client's own class.
            mLayout.computeFrames(w.attrs, state, bounds, bounds,
                    android.app.WindowConfiguration.WINDOWING_MODE_FULLSCREEN, requestedWidth, requestedHeight,
                    w.requestedVisibleTypes, 1f, frames);
            boolean changed = !frames.frame.equals(w.frame);
            w.frame.set(frames.frame);
            if (Compositor.TRACE) {
                System.err.println(TAG + (outFrames == null ? "relayoutAsync " : "relayout ") + w.attrs.getTitle()
                        + " type=" + w.attrs.type + " requested " + requestedWidth + "x" + requestedHeight
                        + " visibility=" + viewVisibility + " frame=" + frames.frame);
            }
            if (outMergedConfiguration != null) {
                outMergedConfiguration.setConfiguration(globalConfiguration(), new Configuration());
            }
            if (outInsetsState != null) outInsetsState.set(state, true);
            int result = 0;
            boolean wasVisible = w.visible;
            w.visible = viewVisibility == android.view.View.VISIBLE;
            secureChanged();
            if (w.visible && (outSurfaceControl != null || w.surface != null)) {
                // The layer's size: WindowLayout.computeSurfaceSize, the frame and the surface insets
                // (a floating window's room for its shadow).
                android.graphics.Point size = new android.graphics.Point();
                WindowLayout.computeSurfaceSize(w.attrs, bounds, requestedWidth, requestedHeight, frames.frame,
                        false, size);
                int fw = Math.max(1, size.x), fh = Math.max(1, size.y);
                if (outSurfaceControl == null) {
                    // relayoutAsync: the client keeps its control, and its layer takes the size.
                    if (fw != w.surfaceWidth || fh != w.surfaceHeight) {
                        w.surfaceWidth = fw;
                        w.surfaceHeight = fh;
                        if (w.layer != 0) HwuiLayers.resize(w.layer, fw, fh);
                        changed = true;
                    }
                } else {
                    if (w.surface == null || w.surfaceWidth != fw || w.surfaceHeight != fh) {
                        if (w.surface != null) { Compositor.detach(w); w.surface.release(); }
                        final Win win = w;
                        w.surface = new SurfaceControl.Builder().setName(w.attrs.getTitle() + "")
                                .setBufferSize(fw, fh).build();
                        w.surfaceWidth = fw;
                        w.surfaceHeight = fh;
                        Compositor.attach(w.surface, win);
                        result |= WindowManagerGlobal.RELAYOUT_RES_SURFACE_CHANGED;
                    }
                    outSurfaceControl.copyFrom(w.surface, "relayout");
                    changed = true;
                }
                // Its layer, place or size may be new: the compositor's scene follows.
                if (changed) main().post(Compositor::compose);
            } else if (!w.visible) {
                if (w.surface != null) { Compositor.detach(w); w.surface.release(); }
                w.surface = null;
                w.surfaceWidth = w.surfaceHeight = 0;
                w.drew = false;
                if (wasVisible) main().post(Compositor::compose);
            }
            return result;
        }

        /** The window asks for the system bars shown or hidden (WindowInsetsController.show/hide,
         *  FLAG_FULLSCREEN through ViewRootImpl's compatibility path): the window that controls the
         *  bars gets its way, as InsetsPolicy gives it. */
        public void updateRequestedVisibleTypes(IWindow window, int requestedVisibleTypes) {
            Win w = sWindows.get(window.asBinder());
            if (w == null) return;
            w.requestedVisibleTypes = requestedVisibleTypes;
            insetsChanged();
        }

        public boolean outOfMemory(IWindow window) { return false; }

        public void finishDrawing(IWindow window, SurfaceControl.Transaction postDrawTransaction, int seqId) {
            if (postDrawTransaction != null) postDrawTransaction.apply();
            logTreeOnce(sWindows.get(window.asBinder()));
        }

        public boolean performHapticFeedback(int effectId, boolean always) { return false; }

        public boolean cancelDraw(IWindow window) { return false; }
    }

    /** A popup's or a dialog's views, with their bounds, go to the run log once, at the window's
     *  first finished draw: what a menu drew where, for a report about one (the activity's own
     *  window is left out: it is the app's whole screen, and WINAPK_DUMP_VIEWS is for that). */
    static void logTreeOnce(Win w) {
        if (w == null || w.treeLogged || w.attrs == null
                || w.attrs.type == WindowManager.LayoutParams.TYPE_BASE_APPLICATION) {
            return;
        }
        View root = null;
        for (View v : WindowManagerGlobal.getInstance().getWindowViews()) {
            if (v.getWindowToken() == w.window.asBinder()) { root = v; break; }
        }
        if (root == null || root.getWidth() <= 0 || root.getHeight() <= 0) return;
        w.treeLogged = true;
        StringBuilder sb = new StringBuilder(TAG).append("window tree (").append(w.attrs.getTitle())
                .append(", ").append(root.getClass().getName()).append("):\n");
        try {
            appendTree(root, 1, sb);
        } catch (Throwable t) {
            sb.append("  (").append(t).append(")\n");
        }
        System.err.print(sb);
    }

    private static void appendTree(View v, int depth, StringBuilder sb) {
        if (depth > 40) return;
        for (int i = 0; i < depth; i++) sb.append("  ");
        sb.append(v.getClass().getName()).append(' ').append(v.getLeft()).append(',').append(v.getTop())
                .append(' ').append(v.getWidth()).append('x').append(v.getHeight());
        if (v.getVisibility() != View.VISIBLE) sb.append(v.getVisibility() == View.GONE ? " gone" : " invisible");
        if (v.getId() != View.NO_ID) {
            try {
                sb.append(" id=").append(v.getResources().getResourceEntryName(v.getId()));
            } catch (RuntimeException noName) {
                sb.append(" id=0x").append(Integer.toHexString(v.getId()));
            }
        }
        if (v instanceof android.widget.TextView t && t.getText() != null && t.getText().length() > 0) {
            String text = t.getText().toString().replace('\n', ' ');
            sb.append(" \"").append(text.length() > 60 ? text.substring(0, 60) + "\u2026" : text).append('"');
        }
        sb.append('\n');
        if (v instanceof android.view.ViewGroup g) {
            for (int i = 0; i < g.getChildCount(); i++) appendTree(g.getChildAt(i), depth + 1, sb);
        }
    }

    private static volatile Handler sMain;

    /** A handler on the main looper, made when first needed (Looper.getMainLooper pins the main
     *  thread to its first caller, so never from a class initializer). */
    static Handler main() {
        Handler h = sMain;
        if (h == null) sMain = h = new Handler(Looper.getMainLooper());
        return h;
    }

    /** The configuration the window manager reports: the resources' own, with the window bounds
     *  WindowManagerService sets (bounds and max bounds the display, app bounds the display less
     *  the navigation bar, which DisplayPolicy counts as non-decor). */
    private static Configuration sGlobal;

    static synchronized Configuration globalConfiguration() {
        // The window manager's configuration is its own state, changed by the display (a resize)
        // or the bars, not re-read from a window's resources at every relayout: ViewRootImpl
        // applies what it gets to those resources, and a configuration that moves under it at
        // each relayout is a new one at each traversal.
        if (sGlobal == null) sGlobal = makeGlobalConfiguration();
        return new Configuration(sGlobal);
    }

    static synchronized void configurationChanged() { sGlobal = null; }

    private static Configuration makeGlobalConfiguration() {
        Configuration global = new Configuration(configuration());
        // The display as last committed, which the resources may not have heard yet (the commit
        // reaches the process through the task manager while the windows are resized): a window
        // handed the older one would apply it to the resources over the new (ViewRootImpl's
        // configuration callback), as a stale display change.
        com.macapk.loader.DisplayConfig.overlayCommitted(global);
        Rect bounds = new Rect(0, 0, widthPx(), heightPx());
        global.windowConfiguration.setBounds(bounds);
        global.windowConfiguration.setAppBounds(Bars.appBounds());
        global.windowConfiguration.setMaxBounds(bounds);
        return global;
    }

    static Configuration configuration() {
        Context c = sMetricsContext;
        try {
            if (c != null) return c.getResources().getConfiguration();
        } catch (Throwable ignored) {
            // Resources not up yet.
        }
        Configuration cfg = new Configuration();
        cfg.setToDefaults();
        return cfg;
    }

    /** The display's frame and the system bars on it (Bars: none unless Win.apk paints them,
     *  MACAPK_SYSTEM_BARS=1); no IME yet (V2). */
    static void fillInsets(InsetsState state) {
        if (state == null) return;
        Rect display = new Rect(0, 0, widthPx(), heightPx());
        state.setDisplayFrame(display);
        Bars.addSources(state);
    }

    /** A window came, went or changed what it asks of the bars: when the bars' state is now
     *  another, every window hears it (IWindow.insetsControlChanged, as WindowManagerService's
     *  InsetsStateController sends it). */
    static void insetsChanged() {
        if (!Bars.update()) return;
        configurationChanged();
        for (Win w : sWindows.values()) {
            InsetsState state = new InsetsState();
            fillInsets(state);
            try {
                w.window.insetsControlChanged(state, new InsetsSourceControl[0]);
            } catch (Throwable t) {
                System.err.println(TAG + "insets to a window failed: " + t);
            }
        }
    }

    // ---- the host surface --------------------------------------------------------------------

    private static long sHostWindow;
    private static long sHostView;

    /** The activity windows' host surface: the window the launcher showed and a render view in it
     *  whose loop reports its size and ticks (Activity.macapkInstallContentDirect's wiring for a
     *  plain-View app). Idempotent. */
    /** The application's label, the host window's title (as the task's label is a window's in
     *  recents); the window's own title when there is no application yet. */
    private static String appLabel(WindowManager.LayoutParams attrs) {
        try {
            android.app.Application app = android.app.ActivityThread.currentApplication();
            if (app != null) return String.valueOf(app.getApplicationInfo().loadLabel(app.getPackageManager()));
        } catch (RuntimeException e) {
            // the title below
        }
        return String.valueOf(attrs.getTitle());
    }

    static synchronized void ensureHostSurface(String title) {
        if (sHostView != 0) return;
        try {
            long window = NativeCocoa.getPlaceholderWindow();
            if (window == 0) window = NativeCocoa.createWindow(title);
            else NativeCocoa.setWindowTitle(window, title);
            int w = NativeCocoa.phoneWidth(), h = NativeCocoa.phoneHeight();
            long view = NativeCocoa.createMetalSurfaceView(w > 0 ? w : 800, h > 0 ? h : 600);
            if (view == 0) return;
            NativeCocoa.setRenderer(view, new HostSurface());
            NativeCocoa.setContentView(window, view);
            NativeCocoa.showWindow(window);
            sHostWindow = window;
            sHostView = view;
            sShownView = view;
        } catch (UnsatisfiedLinkError e) {
            // A plain JVM (no host): the windows draw into memory only.
        }
    }

    private static long sShownView;

    /** What the host window shows under the windows' frames: the GL view (Win.apk's SurfaceViews
     *  share one, NativeCocoa.getOrCreateSharedMetalSurfaceView) while a SurfaceView is in an
     *  attached window's tree, else the render view. With the GL view as its content the host
     *  composites each frame ViewRootImpl presents over the GL frame, as SurfaceFlinger puts a
     *  window over the SurfaceView layer below it; the SurfaceView punches its hole in the
     *  window, as AOSP's clearSurfaceViewPort does. */
    /** Whether a SurfaceView's GL view is under the windows now. */
    static synchronized boolean surfaceBelow() { return sShownView != 0 && sShownView != sHostView; }

    static synchronized void showSurfaceBelow(long glView) {
        if (sHostWindow == 0) return;
        long view = glView != 0 ? glView : sHostView;
        if (view == 0 || view == sShownView) return;
        sShownView = view;
        try {
            NativeCocoa.setContentView(sHostWindow, view);
        } catch (UnsatisfiedLinkError e) {
            // A plain JVM.
        }
    }

    /** The host's callbacks for the render view: its size (a resize of the host window). The
     *  frames themselves are ViewRootImpl's, on Choreographer's clock. */
    static final class HostSurface implements MetalSurfaceCallbacks {
        @Override public void macapkSurfaceChanged(int widthPx, int heightPx) {
            main().post(() -> {
                com.macapk.loader.DisplayConfig.commitPending();
                resize(widthPx, heightPx);
            });
        }

        @Override public void macapkDrawFrame() {}
    }

    /** The display is now w x h px: every window whose frame changes gets it, as
     *  WindowManagerService's IWindow.resized does. Called with the host view's size and after
     *  every display commit (DisplayConfig: a window resize, a new density or an app's requested
     *  orientation). A new density reaches every window, its frame changed or not, with the
     *  configuration that carries it. */
    static void resize(int w, int h) {
        int dpi = densityDpi();
        boolean newDensity = sDensityDpi != 0 && dpi != sDensityDpi;
        if (w <= 0 || h <= 0 || (w == sWidthPx && h == sHeightPx && !newDensity)) return;
        sWidthPx = w;
        sHeightPx = h;
        sDensityDpi = dpi;
        configurationChanged();
        for (Win win : sWindows.values()) {
            try {
                ClientWindowFrames frames = new ClientWindowFrames();
                InsetsState state = new InsetsState();
                fillInsets(state);
                Rect bounds = new Rect(0, 0, w, h);
                new WindowLayout().computeFrames(win.attrs, state, bounds, bounds,
                        android.app.WindowConfiguration.WINDOWING_MODE_FULLSCREEN,
                        WindowLayout.UNSPECIFIED_LENGTH, WindowLayout.UNSPECIFIED_LENGTH,
                        win.requestedVisibleTypes, 1f, frames);
                if (frames.frame.equals(win.frame) && !newDensity) continue;
                win.frame.set(frames.frame);
                MergedConfiguration merged = new MergedConfiguration();
                merged.setConfiguration(globalConfiguration(), new Configuration());
                win.window.resized(frames, false, merged, state, true, false, Display.DEFAULT_DISPLAY, -1, false);
            } catch (Throwable t) {
                System.err.println(TAG + "resize of a window failed: " + t);
            }
        }
    }
}
