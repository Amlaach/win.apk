package android.webkit;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Arrays;

/**
 * The WebView support library glue (org.chromium.support_lib_glue.SupportLibReflectionUtil) as
 * androidx.webkit reaches it: loaded by name from WebView.getWebViewClassLoader(), its factory
 * cast to the app's own boundary interfaces (stand-ins of the same method names here), the
 * features it lists, and ALGORITHMIC_DARKENING set and read through a WebSettings' handler.
 * Without the glue androidx threw "This method is not supported by the current version of the
 * framework and the current WebView APK" (Hebrew Calendar's web screens). A feature not offered
 * is refused.
 *
 * Runs on a plain JVM with android-framework.jar and macapk-loader.jar on the class path.
 * Prints ALL PASSED, or the failures.
 */
public final class WebViewSupportLibTest {
    private static int failures;

    private static void check(String what, boolean ok, String detail) {
        System.out.println((ok ? "PASS " : "FAIL ") + what + (ok ? "" : ": " + detail));
        if (!ok) failures++;
    }

    /** org.chromium.support_lib_boundary's interfaces, as far as this test calls them. */
    public interface WebViewProviderFactoryBoundaryInterface {
        String[] getSupportedFeatures();
        InvocationHandler getWebkitToCompatConverter();
        InvocationHandler getStatics();
    }
    public interface WebkitToCompatConverterBoundaryInterface {
        InvocationHandler convertSettings(WebSettings settings);
    }
    public interface WebSettingsBoundaryInterface {
        void setAlgorithmicDarkeningAllowed(boolean allow);
        boolean isAlgorithmicDarkeningAllowed();
        void setForceDark(int forceDark);
    }

    /** BoundaryInterfaceReflectionUtil.castToSuppLibClass. */
    static <T> T cast(Class<T> type, InvocationHandler h) {
        return type.cast(Proxy.newProxyInstance(WebViewSupportLibTest.class.getClassLoader(),
                new Class<?>[] { type }, h));
    }

    public static void main(String[] args) throws Exception {
        // WebViewGlueCommunicator.fetchGlueProviderFactoryImpl.
        Class<?> glue = Class.forName("org.chromium.support_lib_glue.SupportLibReflectionUtil", false,
                WebView.getWebViewClassLoader());
        Method create = glue.getDeclaredMethod("createWebViewProviderFactory");
        WebViewProviderFactoryBoundaryInterface factory = cast(WebViewProviderFactoryBoundaryInterface.class,
                (InvocationHandler) create.invoke(null));

        String[] features = factory.getSupportedFeatures();
        check("ALGORITHMIC_DARKENING offered", Arrays.asList(features).contains("ALGORITHMIC_DARKENING"),
                Arrays.toString(features));

        WebSettings settings = new WebSettings() {};
        WebkitToCompatConverterBoundaryInterface converter =
                cast(WebkitToCompatConverterBoundaryInterface.class, factory.getWebkitToCompatConverter());
        WebSettingsBoundaryInterface compat =
                cast(WebSettingsBoundaryInterface.class, converter.convertSettings(settings));
        check("algorithmic darkening off by default", !compat.isAlgorithmicDarkeningAllowed(), "on");
        compat.setAlgorithmicDarkeningAllowed(true);
        check("set through the glue reaches the WebSettings", settings.isAlgorithmicDarkeningAllowed(), "off");
        check("and reads back", compat.isAlgorithmicDarkeningAllowed(), "off");
        settings.setAlgorithmicDarkeningAllowed(false);
        check("the WebSettings' own setter is the same value", !compat.isAlgorithmicDarkeningAllowed(), "on");

        boolean refused = false;
        try {
            compat.setForceDark(2);
        } catch (UnsupportedOperationException expected) {
            refused = true;
        }
        check("a feature not offered is refused", refused, "accepted");
        refused = false;
        try {
            factory.getStatics();
        } catch (UnsupportedOperationException expected) {
            refused = true;
        }
        check("the factory's other parts are refused", refused, "accepted");
        check("a proxy is equal to itself", compat.equals(compat) && compat.hashCode() == compat.hashCode(), "not");

        System.out.println(failures == 0 ? "ALL PASSED" : failures + " FAILED");
        if (failures != 0) System.exit(1);
    }
}
