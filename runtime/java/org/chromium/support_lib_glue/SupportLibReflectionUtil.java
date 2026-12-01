package org.chromium.support_lib_glue;

import java.lang.reflect.InvocationHandler;

/**
 * Where androidx.webkit looks for the WebView's support library glue (WebViewGlueCommunicator:
 * this class, by name, from WebView.getWebViewClassLoader()). The glue is
 * android.webkit.MacApkSupportLib.
 */
public final class SupportLibReflectionUtil {
    private SupportLibReflectionUtil() {}

    public static InvocationHandler createWebViewProviderFactory() {
        return android.webkit.MacApkSupportLib.createWebViewProviderFactory();
    }
}
