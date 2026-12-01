package org.chromium.support_lib_glue;

import android.webkit.WebSettings;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;

/**
 * The WebView support library's door into the WebView (Chromium's
 * android_webview/support_library glue). androidx.webkit's WebViewGlueCommunicator
 * loads this class by name from WebView.getWebViewClassLoader() and calls
 * {@link #createWebViewProviderFactory()}; it then reaches every feature through
 * the org.chromium.support_lib_boundary interfaces of the app's own copy, each one
 * a Proxy over an InvocationHandler from here, so the methods are told apart by
 * name. Without it androidx sees a WebView that supports nothing, and a feature
 * whose framework API exists (ALGORITHMIC_DARKENING on API 33+, so
 * WebViewFeature.isFeatureSupported says yes) but which androidx only sets
 * through the WebView threw UnsupportedOperationException ("not supported by the
 * current version of the framework and the current WebView APK"): Hebrew
 * Calendar's web screens. A phone's WebView always has this glue.
 *
 * Only the features listed in {@link #FEATURES} are offered, each answered by
 * Win.apk's own WebView; androidx asks for no other method of a feature it was
 * not told of.
 */
public final class SupportLibReflectionUtil {
    private SupportLibReflectionUtil() {}

    /** Chromium's feature names (support_lib_boundary.util.Features). */
    static final String[] FEATURES = { "ALGORITHMIC_DARKENING" };

    /** Chromium's entry point: the WebViewProviderFactoryBoundaryInterface's handler. */
    public static InvocationHandler createWebViewProviderFactory() {
        return FACTORY;
    }

    private static final InvocationHandler CONVERTER = new Handler("WebkitToCompatConverter") {
        @Override Object call(String name, Object[] args) {
            if (name.equals("convertSettings")) return new SettingsHandler((WebSettings) args[0]);
            return super.call(name, args);
        }
    };

    private static final InvocationHandler FACTORY = new Handler("WebViewProviderFactory") {
        @Override Object call(String name, Object[] args) {
            switch (name) {
                case "getSupportedFeatures": return FEATURES.clone();
                case "getWebkitToCompatConverter": return CONVERTER;
                default: return super.call(name, args);
            }
        }
    };

    /** WebSettingsBoundaryInterface over one WebSettings. */
    private static final class SettingsHandler extends Handler {
        private final WebSettings settings;
        SettingsHandler(WebSettings settings) { super("WebSettings"); this.settings = settings; }
        @Override Object call(String name, Object[] args) {
            switch (name) {
                case "setAlgorithmicDarkeningAllowed":
                    settings.setAlgorithmicDarkeningAllowed((Boolean) args[0]);
                    return null;
                case "isAlgorithmicDarkeningAllowed": return settings.isAlgorithmicDarkeningAllowed();
                default: return super.call(name, args);
            }
        }
    }

    private static class Handler implements InvocationHandler {
        private final String what;
        Handler(String what) { this.what = what; }

        @Override public final Object invoke(Object proxy, Method method, Object[] args) {
            if (method.getDeclaringClass() == Object.class) {
                switch (method.getName()) {
                    case "equals": return proxy == args[0];
                    case "hashCode": return System.identityHashCode(proxy);
                    default: return what + "BoundaryInterface@" + Integer.toHexString(System.identityHashCode(proxy));
                }
            }
            return call(method.getName(), args == null ? new Object[0] : args);
        }

        Object call(String name, Object[] args) {
            throw new UnsupportedOperationException(what + "." + name + " is not supported by Win.apk's WebView");
        }
    }
}
