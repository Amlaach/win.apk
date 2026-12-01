package org.chromium.support_lib_boundary;

import android.net.Uri;
import android.webkit.WebView;

import java.lang.reflect.InvocationHandler;

/** androidx.webkit's interface, as an app ships it (SupportLibGlueTest's listener implements it). */
public interface WebMessageListenerBoundaryInterface {
    void onPostMessage(WebView view, InvocationHandler message, Uri sourceOrigin, boolean isMainFrame,
                       InvocationHandler replyProxy);
}
