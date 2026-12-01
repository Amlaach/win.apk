package android.webkit;

import android.net.Uri;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.Executor;
import java.util.function.Consumer;

/**
 * The WebView side of androidx.webkit (the "support library glue" a device's WebView APK has).
 *
 * androidx.webkit finds it as Chromium's: {@code org.chromium.support_lib_glue.SupportLibReflectionUtil
 * .createWebViewProviderFactory()} loaded from {@link WebView#getWebViewClassLoader()}, and talks to
 * it through InvocationHandlers on both sides (the app's own copy of the boundary interfaces is a
 * Proxy over our handlers, and its objects come to us as handlers). Before this the class was not
 * there and androidx reported no feature at all.
 *
 * Three features, as Chromium names them in getSupportedFeatures:
 *
 *  - WEB_MESSAGE_LISTENER (WebViewCompat.addWebMessageListener): a {@code window.<name>} object with
 *    postMessage, onmessage and add/removeEventListener in every frame whose origin matches the
 *    rules, from the next navigation on. A message goes through the @JavascriptInterface shim's
 *    prompt; its origin is the one the engine reports for the calling frame (not the page's
 *    word), checked against the rules again before the app's listener runs on the view's thread.
 *    Replies (JavaScriptReplyProxy.postMessage) reach the main frame's document that sent the
 *    message; a reply to a subframe is dropped (WebView2 runs script only in the main frame).
 *  - DOCUMENT_START_SCRIPT:1 (WebViewCompat.addDocumentStartJavaScript): the script runs at
 *    document creation, before the page's own, in every frame whose origin matches, each script
 *    on its own (a script that throws or does not parse stops only itself). It runs inside an
 *    {@code if} block, so its top-level let/const/class stay in that block.
 *  - ALGORITHMIC_DARKENING (WebSettingsCompat.setAlgorithmicDarkeningAllowed): answered by the
 *    WebView's own WebSettings, reached through getWebkitToCompatConverter().convertSettings.
 *    The feature has a framework API on API 33+, so WebViewFeature.isFeatureSupported says yes,
 *    but androidx sets it only through the glue: with no glue it threw "not supported by the
 *    current version of the framework and the current WebView APK" (Hebrew Calendar's web screens).
 *
 * Origin rules are Android's: "*", or SCHEME://HOST[:PORT] where HOST may start with "*." for its
 * subdomains (not the domain itself); a default port may be left out; nothing else is accepted.
 */
public final class MacApkSupportLib {
    /** What a device's WebView answers for these (androidx checks the ":1" one). */
    static final String[] FEATURES = {"WEB_MESSAGE_LISTENER", "DOCUMENT_START_SCRIPT:1", "ALGORITHMIC_DARKENING"};

    /** WebView2's origin for file: pages (windows/host/webview_file_urls.h kFileOrigin). */
    static final String FILE_ORIGIN = "https://winapk-file.example";

    private MacApkSupportLib() {}

    /** org.chromium.support_lib_glue.SupportLibReflectionUtil.createWebViewProviderFactory. */
    public static InvocationHandler createWebViewProviderFactory() {
        return handler("WebViewProviderFactory", (name, a) -> {
            switch (name) {
                case "getSupportedFeatures": return FEATURES.clone();
                case "createWebView": return provider(((WebView) a[0]).macapkMessaging());
                case "getWebkitToCompatConverter": return CONVERTER;
                default: throw unsupported(name);
            }
        });
    }

    /** WebkitToCompatConverterBoundaryInterface: a framework object to its glue handler. */
    private static final InvocationHandler CONVERTER = handler("WebkitToCompatConverter", (name, a) -> {
        if (name.equals("convertSettings")) return settings((WebSettings) a[0]);
        throw unsupported(name);
    });

    /** WebSettingsBoundaryInterface over one WebSettings: ALGORITHMIC_DARKENING. */
    static InvocationHandler settings(WebSettings s) {
        return handler("WebSettings", (name, a) -> {
            switch (name) {
                case "setAlgorithmicDarkeningAllowed":
                    s.setAlgorithmicDarkeningAllowed((Boolean) a[0]);
                    return null;
                case "isAlgorithmicDarkeningAllowed": return s.isAlgorithmicDarkeningAllowed();
                default: throw unsupported(name);
            }
        });
    }

    static InvocationHandler provider(Messaging m) {
        return handler("WebViewProvider", (name, a) -> {
            switch (name) {
                case "addWebMessageListener":
                    m.addListener((String) a[0], (String[]) a[1], (InvocationHandler) a[2]);
                    return null;
                case "removeWebMessageListener":
                    m.removeListener((String) a[0]);
                    return null;
                case "addDocumentStartJavaScript":
                    return m.addScript((String) a[0], (String[]) a[1]);
                default: throw unsupported(name);
            }
        });
    }

    // ---- handlers ----

    private interface Call {
        Object call(String method, Object[] args) throws Throwable;
    }

    private static InvocationHandler handler(String what, Call call) {
        return new InvocationHandler() {
            @Override public Object invoke(Object proxy, Method m, Object[] a) throws Throwable {
                if (m.getDeclaringClass() == Object.class) {
                    switch (m.getName()) {
                        case "equals": return proxy == a[0];
                        case "hashCode": return System.identityHashCode(proxy != null ? proxy : this);
                        default: return what;
                    }
                }
                return call.call(m.getName(), a != null ? a : new Object[0]);
            }
            @Override public String toString() { return what; }
        };
    }

    private static UnsupportedOperationException unsupported(String method) {
        return new UnsupportedOperationException(
            "This method is not supported by the current version of the framework and the current WebView APK: "
            + method);
    }

    // ---- origin rules ----

    /** A parsed rule: "*" is {@code any}; else scheme, host (the part after "*." when
     *  {@code sub}), and port (-1 for the scheme's default). */
    static final class Rule {
        final boolean any, sub;
        final String scheme, host;
        final int port;
        Rule(boolean any, String scheme, String host, boolean sub, int port) {
            this.any = any; this.scheme = scheme; this.host = host; this.sub = sub; this.port = port;
        }
        boolean matches(String origin) {
            if (any) return true;
            String[] o = splitOrigin(origin);
            if (o == null || !o[0].equals(scheme)) return false;
            String h = o[1];
            if (sub ? !(h.length() > host.length() + 1 && h.endsWith("." + host)) : !h.equals(host)) return false;
            return (o[2].isEmpty() ? -1 : normalPort(scheme, Integer.parseInt(o[2]))) == port;
        }
        String toJs() {
            if (any) return "\"*\"";
            return "{s:" + org.json.JSONObject.quote(scheme) + ",h:" + org.json.JSONObject.quote(host)
                + ",w:" + sub + ",p:" + port + "}";
        }
    }

    private static int defaultPort(String scheme) {
        switch (scheme) {
            case "http": case "ws": return 80;
            case "https": case "wss": return 443;
            default: return -1;
        }
    }

    private static int normalPort(String scheme, int port) {
        return port == defaultPort(scheme) ? -1 : port;
    }

    /** scheme, host and port ("" when none) of a serialized origin, lower case; null if it is not one. */
    static String[] splitOrigin(String origin) {
        java.util.regex.Matcher m = java.util.regex.Pattern
            .compile("([a-zA-Z][a-zA-Z0-9+.-]*)://(\\[[0-9a-fA-F:.]*\\]|[^:/\\[\\]]*)(?::([0-9]{1,5}))?")
            .matcher(origin);
        if (!m.matches()) return null;
        return new String[] {m.group(1).toLowerCase(Locale.ROOT), m.group(2).toLowerCase(Locale.ROOT),
                             m.group(3) != null ? m.group(3) : ""};
    }

    /** Android's allowedOriginRules, or IllegalArgumentException as a device throws. */
    static List<Rule> parseRules(String[] rules) {
        if (rules == null) throw new IllegalArgumentException("allowedOriginRules is null");
        List<Rule> out = new ArrayList<>();
        for (String r : rules) {
            if (r == null) throw new IllegalArgumentException("allowedOriginRules has a null rule");
            if (r.equals("*")) { out.add(new Rule(true, null, null, false, -1)); continue; }
            String[] o = splitOrigin(r);
            if (o == null) throw new IllegalArgumentException("allowedOriginRules is invalid: " + r);
            String scheme = o[0], host = o[1];
            boolean sub = host.startsWith("*.");
            if (sub) host = host.substring(2);
            boolean web = scheme.equals("http") || scheme.equals("https");
            if (host.contains("*") || (sub && host.isEmpty()) || (web && host.isEmpty())) {
                throw new IllegalArgumentException("allowedOriginRules is invalid: " + r);
            }
            int port = -1;
            if (!o[2].isEmpty()) {
                port = Integer.parseInt(o[2]);
                if (port > 65535 || host.isEmpty()) {
                    throw new IllegalArgumentException("allowedOriginRules is invalid: " + r);
                }
                port = normalPort(scheme, port);
            }
            out.add(new Rule(false, scheme, host, sub, port));
        }
        return out;
    }

    static boolean anyMatches(List<Rule> rules, String origin) {
        for (Rule r : rules) if (r.matches(origin)) return true;
        return false;
    }

    /** The origin of a frame's URL, as Chromium serializes it ("file://" for file:), or null. */
    static String originOf(String url) {
        if (url == null) return null;
        try {
            java.net.URI u = new java.net.URI(url);
            String scheme = u.getScheme();
            if (scheme == null) return null;
            scheme = scheme.toLowerCase(Locale.ROOT);
            if (scheme.equals("file")) return "file://";
            if (scheme.equals("blob")) return originOf(u.getRawSchemeSpecificPart());
            String host = u.getHost();
            if (host == null || host.isEmpty()) return null;
            int port = u.getPort() < 0 ? -1 : normalPort(scheme, u.getPort());
            return scheme + "://" + host.toLowerCase(Locale.ROOT) + (port < 0 ? "" : ":" + port);
        } catch (Exception e) {
            return null;
        }
    }

    /** JS: whether this document's origin matches the rules R (Rule.toJs objects). */
    private static final String ORIGIN_MATCH_JS =
        "function(R){var o=String(self.origin);if(o===" + org.json.JSONObject.quote(FILE_ORIGIN) + ")o=\"file://\";"
        + "var m=/^([a-z][a-z0-9+.-]*):\\/\\/(\\[[0-9a-f:.]*\\]|[^:\\/\\[\\]]*)(?::([0-9]+))?$/i.exec(o);"
        + "for(var i=0;i<R.length;i++){var r=R[i];if(r===\"*\")return true;if(!m)continue;"
        + "if(m[1].toLowerCase()!==r.s)continue;var h=m[2].toLowerCase();"
        + "if(r.w?!(h.length>r.h.length+1&&h.slice(-r.h.length-1)===\".\"+r.h):h!==r.h)continue;"
        + "var p=m[3]?+m[3]:-1;if(p===({http:80,ws:80,https:443,wss:443})[r.s])p=-1;"
        + "if(p===r.p)return true;}return false;}";

    private static String rulesJs(List<Rule> rules) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < rules.size(); i++) sb.append(i > 0 ? "," : "").append(rules.get(i).toJs());
        return sb.append(']').toString();
    }

    // ---- one WebView's listeners and scripts ----

    static final class Messaging {
        private final Runnable changed;          // the injected scripts must be rebuilt
        private final Executor uiThread;         // the view's thread, where listeners run
        private final Consumer<String> evaluate; // evaluateJavascript in the main frame
        private final WebView view;
        private final Map<String, Listener> listeners = new LinkedHashMap<>();
        private final List<Script> scripts = new ArrayList<>();
        /** One reply proxy per object and document (androidx keeps its peer on it). */
        private final Map<String, InvocationHandler> replies = new LinkedHashMap<String, InvocationHandler>() {
            @Override protected boolean removeEldestEntry(Map.Entry<String, InvocationHandler> e) {
                return size() > 64;
            }
        };

        Messaging(WebView view, Runnable changed, Executor uiThread, Consumer<String> evaluate) {
            this.view = view;
            this.changed = changed;
            this.uiThread = uiThread;
            this.evaluate = evaluate;
        }

        private static final class Listener {
            final List<Rule> rules;
            final InvocationHandler handler;
            Listener(List<Rule> rules, InvocationHandler handler) { this.rules = rules; this.handler = handler; }
        }

        private static final class Script {
            final String source;
            final List<Rule> rules;
            Script(String source, List<Rule> rules) { this.source = source; this.rules = rules; }
        }

        void addListener(String name, String[] rules, InvocationHandler handler) {
            if (name == null || name.isEmpty()) throw new IllegalArgumentException("jsObjectName shouldn't be empty");
            List<Rule> parsed = parseRules(rules);
            synchronized (this) {
                if (listeners.containsKey(name)) {
                    throw new IllegalArgumentException(name + " was already added.");
                }
                listeners.put(name, new Listener(parsed, handler));
            }
            changed.run();
        }

        void removeListener(String name) {
            synchronized (this) {
                if (listeners.remove(name) == null) return;
            }
            changed.run();
        }

        InvocationHandler addScript(String source, String[] rules) {
            if (source == null) throw new IllegalArgumentException("script is null");
            Script s = new Script(source, parseRules(rules));
            synchronized (this) {
                scripts.add(s);
            }
            changed.run();
            return handler("ScriptHandler", (name, a) -> {
                if (!name.equals("remove")) throw unsupported(name);
                boolean removed;
                synchronized (this) {
                    removed = scripts.remove(s);
                }
                if (removed) changed.run();
                return null;
            });
        }

        /** JS run inside the bridge shim (where send() is): makes each listener's object. */
        synchronized String objectsJs() {
            if (listeners.isEmpty()) return "";
            StringBuilder sb = new StringBuilder();
            sb.append("var om=").append(ORIGIN_MATCH_JS).append(';')
              .append("function wml(n,R){if(!om(R))return;var tok=Math.random().toString(36).slice(2),L=[],on=null,o={};")
              .append("o.postMessage=function(d){if(typeof d!==\"string\")throw new TypeError(")
              .append("\"postMessage: Wrong parameter, first parameter needs to be a string\");")
              .append("send(JSON.stringify({wml:n,d:d,top:window.top===window,doc:tok}));};")
              .append("Object.defineProperty(o,\"onmessage\",{get:function(){return on;},")
              .append("set:function(f){on=typeof f===\"function\"?f:null;},enumerable:true});")
              .append("o.addEventListener=function(t,f){if(t===\"message\"&&typeof f===\"function\"&&L.indexOf(f)<0)L.push(f);};")
              .append("o.removeEventListener=function(t,f){var i=L.indexOf(f);if(t===\"message\"&&i>=0)L.splice(i,1);};")
              .append("var D=window.__macapkWml;if(!D){D={};Object.defineProperty(window,\"__macapkWml\",{value:D});}")
              .append("D[n]=function(t,d){if(t!==tok)return;var e=new MessageEvent(\"message\",{data:d});")
              .append("var fs=(on?[on]:[]).concat(L);for(var i=0;i<fs.length;i++){")
              .append("try{fs[i].call(o,e);}catch(x){setTimeout(function(){throw x;});}}};")
              .append("window[n]=o;}");
            for (Map.Entry<String, Listener> e : listeners.entrySet()) {
                sb.append("wml(").append(org.json.JSONObject.quote(e.getKey())).append(',')
                  .append(rulesJs(e.getValue().rules)).append(");");
            }
            return sb.toString();
        }

        /** The document-start scripts, each to run on its own after the bridge's. */
        synchronized List<String> startScripts() {
            List<String> out = new ArrayList<>();
            for (Script s : scripts) {
                out.add("if((" + ORIGIN_MATCH_JS + ")(" + rulesJs(s.rules) + ")){\n" + s.source + "\n}");
            }
            return out;
        }

        /** A message a frame posted ({wml, d, top, doc} through the shim); frameUrl is the
         *  calling frame's URL as the engine reports it. */
        void onMessage(org.json.JSONObject req, String frameUrl) {
            String name = req.optString("wml");
            Listener l;
            synchronized (this) {
                l = listeners.get(name);
            }
            if (l == null) return;
            String origin = originOf(frameUrl);
            if (origin == null || !anyMatches(l.rules, origin)) {
                com.macapk.loader.NativeLog.w("WebView", "web message to " + name
                    + " dropped: its frame's origin (" + origin + ") is not allowed");
                return;
            }
            String data = req.optString("d");
            boolean top = req.optBoolean("top");
            String doc = req.optString("doc");
            InvocationHandler reply = reply(name, doc, top);
            InvocationHandler message = handler("WebMessage", (n, a) -> {
                switch (n) {
                    case "getData": return data;
                    case "getPorts": return new InvocationHandler[0];
                    case "getSupportedFeatures": return new String[0];
                    default: throw unsupported(n);
                }
            });
            Uri source = Uri.parse(origin);
            uiThread.execute(() -> {
                try {
                    Class<?> ifc = Class.forName("org.chromium.support_lib_boundary.WebMessageListenerBoundaryInterface",
                                                 false, l.handler.getClass().getClassLoader());
                    Method m = ifc.getMethod("onPostMessage", WebView.class, InvocationHandler.class, Uri.class,
                                             boolean.class, InvocationHandler.class);
                    l.handler.invoke(null, m, new Object[] {view, message, source, top, reply});
                } catch (Throwable t) {
                    if (t instanceof RuntimeException) throw (RuntimeException) t;
                    if (t instanceof Error) throw (Error) t;
                    throw new RuntimeException(t);
                }
            });
        }

        private synchronized InvocationHandler reply(String name, String doc, boolean top) {
            String key = name + '\0' + doc;
            InvocationHandler r = replies.get(key);
            if (r != null) return r;
            Object[] peer = new Object[1];
            r = handler("JsReplyProxy", (n, a) -> {
                switch (n) {
                    case "getOrCreatePeer":
                        synchronized (peer) {
                            if (peer[0] == null) peer[0] = ((Callable<?>) a[0]).call();
                            return peer[0];
                        }
                    case "postMessage":
                        if (!top) {
                            com.macapk.loader.NativeLog.w("WebView", "reply to " + name
                                + " in a subframe not delivered");
                            return null;
                        }
                        evaluate.accept("(function(){var D=window.__macapkWml;if(D&&D[" + org.json.JSONObject.quote(name)
                            + "])D[" + org.json.JSONObject.quote(name) + "](" + org.json.JSONObject.quote(doc) + ","
                            + org.json.JSONObject.quote((String) a[0]) + ");})()");
                        return null;
                    default: throw unsupported(n);
                }
            });
            replies.put(key, r);
            return r;
        }
    }
}
