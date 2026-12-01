// CameraPictureTest -- a picture file served as the camera (CameraBridge.Pictures),
// and the camera's orientation following the rotation the app's Display reports.
// Runs on a plain JVM: no webcam natives, so the camera is CameraBridge's virtual
// one, and the picture is decoded by the JDK (the runtime decodes with WIC; a
// known cheque scanner is asked in Win.apk's dialog and any app has the picture
// button; here winapk.camera.picture answers when a camera starts).
//
//   javac -cp "<runtime>/lib/aosp-graphics.jar;<runtime>/lib/android-framework.jar;<runtime>/lib/macapk-loader.jar" -d out \
//         windows/test/java/CameraPictureTest.java
//   java  -cp "<same>;out" CameraPictureTest
//
// Checks:
//  * The orientation: with a rotation source registered (AospWindows registers
//    AOSP's DisplayInfo.rotation), CameraInfo.orientation is computed from it,
//    so Scanovate's (orientation - rotation * 90) is 0 whatever the window's
//    shape. Before, AOSP's Display said ROTATION_0 in a landscape window and the
//    camera said 90: the scan screen turned its preview a quarter and picked a
//    720-wide size (640x480 on a 1280x720 webcam).
//  * An open alone asks nothing and changes nothing (a probe: Trusteer opens
//    every camera at an app's start): the camera's own sizes.
//  * The answer comes at a start: the session the app set to 640x480 then gets
//    the picture at exactly 640x480 (fitted, black bars), the webcam unstarted.
//  * While the answer holds (a reopen within the grace), camera1 offers a phone
//    camera's sizes (1920x1080 and 1280x720 among them), fixed focus, no flash;
//    a 1280x720 frame is the picture fitted (its white left half and black right
//    half, black bars above and below), NV12 with neutral chroma for grey
//    content; the RGBA copy a preview shows is the same picture; autoFocus on a
//    picture is focused at once.
//  * The answer lasts for one capture: a restart within the grace keeps the
//    picture, and once no camera has captured for the grace the next start is
//    the camera again (a cheque's photo is never the next cheque's).
//  * A frame the app holds stays readable where it came from when the button
//    switches (to the picture, back to the camera); frames after its release
//    come from the new source. Before, the switch released the webcam's frame
//    under the app (its native memory freed) and closed the picture's session.
// Exits 0 when every check passes.

import android.hardware.Camera;
import com.macapk.loader.CameraBridge;
import java.io.File;
import java.nio.ByteBuffer;
import java.util.List;

public final class CameraPictureTest {
    private static int failures;

    private static void check(boolean ok, String what) {
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + what);
        if (!ok) failures++;
    }

    static int scanovate(int orientation, int rotation) {
        return ((orientation - rotation * 90) % 360 + 360) % 360;
    }

    /** Mean luma of a rectangle of the held frame's Y plane. */
    static int meanY(long h, int x0, int y0, int x1, int y1) {
        ByteBuffer y = CameraBridge.planeBuffer(h, 0);
        int stride = CameraBridge.rowStride(h, 0);
        long sum = 0;
        int n = 0;
        for (int yy = y0; yy < y1; yy++) {
            for (int xx = x0; xx < x1; xx++) {
                sum += y.get(yy * stride + xx) & 0xFF;
                n++;
            }
        }
        return (int) (sum / Math.max(n, 1));
    }

    static boolean acquire(long h) throws InterruptedException {
        for (int i = 0; i < 100; i++) {
            if (CameraBridge.acquire(h)) return true;
            Thread.sleep(20);
        }
        return false;
    }

    static boolean has(List<Camera.Size> sizes, int w, int h) {
        for (Camera.Size s : sizes) if (s.width == w && s.height == h) return true;
        return false;
    }

    public static void main(String[] args) throws Exception {
        // ---- the orientation follows the Display's rotation ----
        Camera.CameraInfo info = new Camera.CameraInfo();
        for (int rotation = 0; rotation < 4; rotation++) {
            final int r = rotation;
            CameraBridge.setDisplayRotationSource(() -> r);
            Camera.getCameraInfo(0, info);
            check(scanovate(info.orientation, r) == 0,
                    "rotation " + r + " reported by the Display: orientation " + info.orientation
                            + ", Scanovate's angle 0");
        }
        // AOSP's Display in a landscape window says ROTATION_0: the camera says 0 too.
        CameraBridge.setDisplayRotationSource(() -> 0);
        Camera.getCameraInfo(0, info);
        check(info.orientation == 0, "a Display at ROTATION_0 gives orientation 0 (got " + info.orientation + ")");
        CameraBridge.setDisplayRotationSource(null);

        // ---- a picture as the camera ----
        // 1000x400: white left half, black right half (a cheque's shape, about).
        File pic = File.createTempFile("winapk-camera-picture", ".png");
        pic.deleteOnExit();
        java.awt.image.BufferedImage img = new java.awt.image.BufferedImage(1000, 400,
                java.awt.image.BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < 400; y++) for (int x = 0; x < 1000; x++) img.setRGB(x, y, x < 500 ? 0xFFFFFF : 0x000000);
        javax.imageio.ImageIO.write(img, "png", pic);
        System.setProperty("winapk.camera.picture", pic.getAbsolutePath());

        // A probe: open, read the sizes, close. Nothing is asked, the camera's sizes.
        Camera probe = Camera.open(0);
        List<Camera.Size> camSizes = probe.getParameters().getSupportedPreviewSizes();
        probe.release();
        check(!has(camSizes, 1920, 1080), "an open alone keeps the camera's own sizes (" + camSizes.size() + ")");

        // The app starts the camera at 640x480: the answer (the picture) is given here.
        long a = CameraBridge.open(0);
        check(CameraBridge.configure(a, 640, 480, 30), "configure 640x480");
        check(CameraBridge.start(a), "start (the answer is asked here)");
        check(CameraBridge.getWidth(a) == 640 && CameraBridge.getHeight(a) == 480,
                "the picture stands in at the size the session was set to ("
                        + CameraBridge.getWidth(a) + "x" + CameraBridge.getHeight(a) + ")");
        if (acquire(a)) {
            // 1000x400 into 640x480: 640x256, bars of 112 above and below.
            int left = meanY(a, 40, 200, 300, 280), right = meanY(a, 340, 200, 600, 280);
            check(left >= 230 && right <= 20, "640x480 frame is the picture (" + left + ", " + right + ")");
            CameraBridge.release(a);
        } else {
            check(false, "a 640x480 frame arrives");
        }
        check(CameraBridge.autoFocus(a, 100) == CameraBridge.AF_FOCUSED, "a picture is in focus at once");
        CameraBridge.stop(a);
        CameraBridge.close(a);

        // A reopen within the grace: a picture's sizes.
        Camera cam = Camera.open(0);
        Camera.Parameters p = cam.getParameters();
        List<Camera.Size> sizes = p.getSupportedPreviewSizes();
        check(has(sizes, 1920, 1080) && has(sizes, 1280, 720),
                "while the answer holds, a picture's sizes: 1920x1080 and 1280x720 (" + sizes.size() + " sizes)");
        check("fixed".equals(p.getFocusMode()), "a picture is fixed-focus (" + p.getFocusMode() + ")");
        check(p.getSupportedFlashModes() == null, "a picture has no flash");
        cam.release();

        long h = CameraBridge.open(0);
        check(CameraBridge.configure(h, 1280, 720, 30), "configure 1280x720");
        check(CameraBridge.start(h), "start");
        check(CameraBridge.getWidth(h) == 1280 && CameraBridge.getHeight(h) == 720,
                "negotiated " + CameraBridge.getWidth(h) + "x" + CameraBridge.getHeight(h));
        boolean got = acquire(h);
        check(got, "a frame arrives");
        if (got) {
            // 1000x400 into 1280x720: scaled 1.28 to 1280x512, bars of 104 above and below.
            int left = meanY(h, 100, 200, 500, 500), right = meanY(h, 780, 200, 1180, 500);
            int top = meanY(h, 0, 0, 1280, 90), bottom = meanY(h, 0, 630, 1280, 720);
            check(left >= 230, "the picture's white half is white in Y (" + left + ")");
            check(right <= 20, "its black half is black in Y (" + right + ")");
            check(top <= 20 && bottom <= 20, "black bars above and below (" + top + ", " + bottom + ")");
            ByteBuffer uv = CameraBridge.planeBuffer(h, 1);
            int u = uv.get(180 * 1280 + 200) & 0xFF;
            check(Math.abs(u - 128) <= 2, "chroma neutral for grey content (" + u + ")");
            check(CameraBridge.pixelStride(h, 1) == 2 && CameraBridge.rowStride(h, 0) == 1280, "NV12 strides");
            CameraBridge.release(h);
        }
        int[] dims = new int[2];
        ByteBuffer rgba = ByteBuffer.allocateDirect(1280 * 720 * 4);
        check(CameraBridge.copyLatestRgba(h, rgba, dims) != 0 && dims[0] == 1280 && dims[1] == 720,
                "the preview's RGBA copy");
        int at = (360 * 1280 + 200) * 4, at2 = (360 * 1280 + 1000) * 4;
        check((rgba.get(at) & 0xFF) == 255 && (rgba.get(at2) & 0xFF) == 0,
                "the RGBA copy is the picture (" + (rgba.get(at) & 0xFF) + ", " + (rgba.get(at2) & 0xFF) + ")");
        CameraBridge.stop(h);
        CameraBridge.close(h);

        // ---- the answer lasts for one capture ----
        // From here nothing answers by itself: what follows comes from the answer given above, or not.
        System.clearProperty("winapk.camera.picture");
        long again = CameraBridge.open(0);
        CameraBridge.configure(again, 1280, 720, 30);
        CameraBridge.start(again);
        boolean g1 = acquire(again);
        check(g1 && meanY(again, 100, 200, 500, 500) >= 230,
                "a restart within the grace still gets the picture (a scanner restarts its camera)");
        if (g1) CameraBridge.release(again);
        CameraBridge.stop(again);
        CameraBridge.close(again);
        Thread.sleep(5_600);  // GRACE_NS (5 s) with no camera capturing
        long later = CameraBridge.open(0);
        CameraBridge.configure(later, 1280, 720, 30);
        CameraBridge.start(later);
        boolean g2 = acquire(later);
        int laterY = g2 ? meanY(later, 100, 200, 500, 500) : -1;
        check(g2 && laterY < 100, "after the grace the next capture is the camera, not the old picture (Y " + laterY + ")");
        if (g2) CameraBridge.release(later);

        // ---- a held frame stays valid across the button's switches ----
        // (the button's own press: Pictures.toPicture / toCamera, as macapkPictureButton calls them)
        Class<?> pictures = Class.forName("com.macapk.loader.CameraBridge$Pictures");
        java.lang.reflect.Method toPicture = pictures.getDeclaredMethod("toPicture", CameraBridge.Picture.class);
        java.lang.reflect.Method toCamera = pictures.getDeclaredMethod("toCamera");
        toPicture.setAccessible(true);
        toCamera.setAccessible(true);
        int[] whiteLeft = new int[64 * 32];
        for (int i = 0; i < whiteLeft.length; i++) whiteLeft[i] = (i % 64) < 32 ? 0xFFFFFFFF : 0xFF000000;
        CameraBridge.Picture white = new CameraBridge.Picture(whiteLeft, 64, 32);

        boolean held = acquire(later);  // a camera frame, held while the picture is chosen
        check(held, "a camera frame to hold");
        toPicture.invoke(null, white);
        ByteBuffer kept = held ? CameraBridge.planeBuffer(later, 0) : null;
        check(kept != null && (kept.get(360 * 1280 + 300) & 0xFF) < 100,
                "the frame held when the picture was chosen is still the camera's, still readable");
        CameraBridge.release(later);
        boolean pictureFrame = acquire(later);
        check(pictureFrame && meanY(later, 100, 300, 500, 400) >= 230, "after its release, frames are the picture");
        toCamera.invoke(null);
        ByteBuffer stillPic = pictureFrame ? CameraBridge.planeBuffer(later, 0) : null;
        check(stillPic != null && (stillPic.get(360 * 1280 + 300) & 0xFF) >= 230,
                "a picture frame held at \"back to camera\" stays readable until released");
        check(pictureFrame && CameraBridge.rowStride(later, 0) == 1280, "and its strides are the picture's");
        CameraBridge.release(later);
        boolean back = acquire(later);
        check(back && meanY(later, 100, 300, 500, 400) < 100, "after that release, frames are the camera's again");
        if (back) CameraBridge.release(later);
        CameraBridge.stop(later);
        CameraBridge.close(later);

        System.out.println(failures == 0 ? "ALL PASSED" : failures + " FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }
}
