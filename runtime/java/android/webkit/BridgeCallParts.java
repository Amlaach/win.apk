package android.webkit;

import java.util.HashMap;
import java.util.Map;

/**
 * Win.apk: a @JavascriptInterface call too long for one prompt, put back together.
 *
 * The bridge's shim (WebView.macapkSyncInjectionScript) calls window.prompt with the call's JSON,
 * and Chromium cuts a prompt's message at 10240 characters, WebView2 too. A longer call goes in
 * pieces of 1500 characters, each {"__part":id,"last":bool,"s":piece} (at most 6x as long once
 * JSON-escaped); the last one runs the call. AliExpress's WindVane bridge sends whole product
 * lists this way: cut, they were no JSON ("Unterminated string at character 10228") and the page
 * never got its data.
 */
final class BridgeCallParts {
    /** Pieces received, by call id. Calls are run one at a time (the JavaBridge thread). */
    private final Map<String, StringBuilder> pending = new HashMap<>();

    /**
     * The call to run for `req`: `req` itself when it is a whole call; null for a piece that is
     * not the last; for the last piece, the call its pieces make.
     */
    synchronized org.json.JSONObject take(org.json.JSONObject req) throws org.json.JSONException {
        if (!req.has("__part")) return req;
        String id = req.getString("__part");
        StringBuilder whole = pending.computeIfAbsent(id, k -> new StringBuilder());
        whole.append(req.getString("s"));
        if (!req.optBoolean("last")) return null;
        pending.remove(id);
        return new org.json.JSONObject(whole.toString());
    }
}
