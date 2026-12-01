package android.webkit;

import android.net.Uri;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicInteger;

import org.chromium.support_lib_boundary.WebMessageListenerBoundaryInterface;

/**
 * androidx.webkit's WEB_MESSAGE_LISTENER and DOCUMENT_START_SCRIPT on the framework's glue
 * (MacApkSupportLib), as OgenPlay uses them: the glue is found where androidx looks for it and
 * reports both features; a listener's object and a start script go into the injected scripts
 * with their origin rules; a message from an allowed origin reaches the listener (data, origin,
 * main frame, a reply proxy that keeps its peer and answers into the page), one from any other
 * origin does not; invalid rules and a second object of the same name are refused, as on a device.
 * The page side (WebView2) is not run here.
 *
 * Runs in winapk-runtime --java-test with android-framework.jar. Prints ALL PASSED, or the failures.
 */
public final class SupportLibGlueTest {
    private static int failures;

    private static void check(String what, boolean ok, String detail) {
        System.out.println((ok ? "PASS " : "FAIL ") + what + (ok ? "" : ": " + detail));
        if (!ok) failures++;
    }

    /** Method objects with the boundary interfaces' names (androidx calls the glue through a Proxy). */
    interface Factory { String[] getSupportedFeatures(); }
    interface Provider {
        void addWebMessageListener(String name, String[] rules, InvocationHandler listener);
        InvocationHandler addDocumentStartJavaScript(String script, String[] rules);
    }
    interface Message { String getData(); InvocationHandler[] getPorts(); }
    interface Reply { Object getOrCreatePeer(Callable<Object> c); void postMessage(String s); }
    interface Handle { void remove(); }

    private static Object call(InvocationHandler h, Class<?> ifc, String name, Object... args) throws Throwable {
        for (Method m : ifc.getMethods()) if (m.getName().equals(name)) return h.invoke(null, m, args);
        throw new NoSuchMethodException(name);
    }

    private static boolean throwsIae(Runnable r) {
        try { r.run(); return false; } catch (IllegalArgumentException e) { return true; }
    }

    public static void main(String[] args) throws Throwable {
        // ---- found where androidx looks, with both features ----
        // androidx asks WebView.getWebViewClassLoader(), which is the framework's loader (WebView's);
        // the test does not initialize WebView (and View) for it.
        Class<?> util = Class.forName("org.chromium.support_lib_glue.SupportLibReflectionUtil", false,
                                      MacApkSupportLib.class.getClassLoader());
        InvocationHandler factory = (InvocationHandler) util.getDeclaredMethod("createWebViewProviderFactory").invoke(null);
        List<String> features = Arrays.asList((String[]) call(factory, Factory.class, "getSupportedFeatures"));
        check("WEB_MESSAGE_LISTENER is reported", features.contains("WEB_MESSAGE_LISTENER"), "" + features);
        check("DOCUMENT_START_SCRIPT:1 is reported", features.contains("DOCUMENT_START_SCRIPT:1"), "" + features);

        // ---- one view's listeners and scripts ----
        AtomicInteger changed = new AtomicInteger();
        List<String> evaluated = new ArrayList<>();
        MacApkSupportLib.Messaging m = new MacApkSupportLib.Messaging(null, changed::incrementAndGet, Runnable::run,
                                                                      evaluated::add);
        InvocationHandler provider = MacApkSupportLib.provider(m);

        List<Object[]> got = new ArrayList<>();
        WebMessageListenerBoundaryInterface app = (view, message, origin, top, reply) ->
            got.add(new Object[] {message, origin, top, reply});
        // androidx hands its listener over as an InvocationHandler that finds the method by name.
        InvocationHandler listener = (proxy, method, a) ->
            WebMessageListenerBoundaryInterface.class.getMethod(method.getName(), method.getParameterTypes())
                .invoke(app, a);
        String[] rules = {"https://ogenplay.com", "https://www.ogenplay.com"};
        call(provider, Provider.class, "addWebMessageListener", "OgenNative", rules, listener);
        check("adding a listener rebuilds the scripts", changed.get() == 1, "" + changed.get());
        String objects = m.objectsJs();
        check("the object is made for its rules", objects.contains("wml(\"OgenNative\",")
              && objects.contains("h:\"www.ogenplay.com\""), objects);
        check("a second object of the same name is refused",
              throwsIae(() -> m.addListener("OgenNative", rules, listener)), "");
        check("an empty name is refused", throwsIae(() -> m.addListener("", rules, listener)), "");

        InvocationHandler handle = (InvocationHandler) call(provider, Provider.class, "addDocumentStartJavaScript",
                                                            "window.started = 1;", rules);
        List<String> scripts = m.startScripts();
        check("the start script is kept, behind its origin check", scripts.size() == 1
              && scripts.get(0).startsWith("if((function(R){") && scripts.get(0).contains("\nwindow.started = 1;\n}"),
              "" + scripts);
        call(handle, Handle.class, "remove");
        check("remove() takes it out", m.startScripts().isEmpty() && changed.get() == 3, changed.get() + " " + scripts);

        // ---- messages ----
        org.json.JSONObject msg = new org.json.JSONObject()
            .put("wml", "OgenNative").put("d", "{\"type\":\"theme\"}").put("top", true).put("doc", "d1");
        m.onMessage(msg, "https://ogenplay.com/app/1");
        check("a message from an allowed origin reaches the listener", got.size() == 1, "" + got.size());
        if (got.size() == 1) {
            Object[] g = got.get(0);
            InvocationHandler message = (InvocationHandler) g[0];
            check("its data", "{\"type\":\"theme\"}".equals(call(message, Message.class, "getData")), "");
            check("no ports", ((InvocationHandler[]) call(message, Message.class, "getPorts")).length == 0, "");
            check("its source origin", Uri.parse("https://ogenplay.com").equals(g[1]), "" + g[1]);
            check("main frame", Boolean.TRUE.equals(g[2]), "" + g[2]);
            InvocationHandler reply = (InvocationHandler) g[3];
            Object peer = call(reply, Reply.class, "getOrCreatePeer", (Callable<Object>) Object::new);
            Object again = call(reply, Reply.class, "getOrCreatePeer", (Callable<Object>) Object::new);
            check("the reply proxy keeps its peer", peer != null && peer == again, "");
            call(reply, Reply.class, "postMessage", "pong");
            check("a reply goes to the sending document", evaluated.size() == 1
                  && evaluated.get(0).contains("D[\"OgenNative\"](\"d1\",\"pong\")"), "" + evaluated);
        }
        m.onMessage(msg, "https://www.ogenplay.com:443/");
        check("the default port is the same origin", got.size() == 2, "" + got.size());
        m.onMessage(msg, "https://evil.example/");
        m.onMessage(msg, "http://ogenplay.com/");
        m.onMessage(msg, "https://ogenplay.com.evil.example/");
        m.onMessage(msg, null);
        check("a message from any other origin is dropped", got.size() == 2, "" + got.size());
        m.onMessage(new org.json.JSONObject(msg.toString()).put("wml", "Other"), "https://ogenplay.com/");
        check("a message to an unknown object is dropped", got.size() == 2, "" + got.size());
        m.removeListener("OgenNative");
        m.onMessage(msg, "https://ogenplay.com/");
        check("a removed listener gets nothing", got.size() == 2 && m.objectsJs().isEmpty(), "" + got.size());

        // ---- origin rules ----
        List<MacApkSupportLib.Rule> sub = MacApkSupportLib.parseRules(new String[] {"https://*.example.com"});
        check("*. matches a subdomain", MacApkSupportLib.anyMatches(sub, "https://a.b.example.com"), "");
        check("*. does not match the domain itself", !MacApkSupportLib.anyMatches(sub, "https://example.com"), "");
        check("* matches anything", MacApkSupportLib.anyMatches(MacApkSupportLib.parseRules(new String[] {"*"}),
                                                                "file://"), "");
        List<MacApkSupportLib.Rule> port = MacApkSupportLib.parseRules(new String[] {"http://localhost:8080"});
        check("a port is part of the origin", MacApkSupportLib.anyMatches(port, "http://localhost:8080")
              && !MacApkSupportLib.anyMatches(port, "http://localhost"), "");
        for (String bad : new String[] {"https://a.com/", "https://", "https://a*.com", "*.example.com",
                                        "example.com", "https://*", "https://a.com:99999"}) {
            check("invalid rule refused: " + bad, throwsIae(() -> MacApkSupportLib.parseRules(new String[] {bad})), "");
        }
        check("a file: page's origin is file://",
              "file://".equals(MacApkSupportLib.originOf("file:///android_asset/x.html")), "");

        System.out.println(failures == 0 ? "ALL PASSED" : failures + " FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }
}
