// ZoneRulesProviderPropertyTest -- an app's java.time.zone.DefaultZoneRulesProvider does
// not reach the JDK's java.time once Boot has run com.macapk.loader.ZoneRules.pin()
// (issue #317, Wolt 26.47.0).
//
// ticktock (dev.zacsweers.ticktock) sets that property to its TickTockZoneRulesProvider,
// a class in the app's dex, for the app's desugared j$.time. Android's ZoneRulesProvider
// never reads it; the JDK's reads it in its static initializer, with the system class
// loader, and turns the ClassNotFoundException into java.lang.Error. In Wolt that came
// from Date.toString inside the TLS certificate check of a Firebase upload, and killed
// the app.
//
// The test runs itself twice in child JVMs, as each needs a fresh ZoneRulesProvider:
//   pinned    ZoneRules.pin(), then the app's property, then ZoneId/TimeZone/Date use:
//             must work, with the JDK's TZDB rules.
//   unpinned  the property alone (the old Boot): must fail with the Error Wolt hit, so
//             the test does reproduce the bug.
// Plain JVM: javac -cp macapk-loader.jar; java -cp macapk-loader.jar;<classes>.
import java.io.File;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;
import java.util.concurrent.TimeUnit;

public class ZoneRulesProviderPropertyTest {
    static final String APP_PROVIDER = "dev.zacsweers.ticktock.runtime.TickTockZoneRulesProvider";

    public static void main(String[] args) throws Exception {
        if (args.length == 1) {
            child(args[0]);
            return;
        }
        int failures = 0;
        failures += expect("pinned", 0, "OK zones=");
        failures += expect("unpinned", 3, APP_PROVIDER);
        if (failures != 0) {
            System.out.println("FAILED: " + failures);
            System.exit(1);
        }
        System.out.println("ALL PASSED");
    }

    /** The two modes, each in its own JVM: 0 = worked, 3 = the Error. */
    static void child(String mode) {
        try {
            if (mode.equals("pinned")) {
                int zones = com.macapk.loader.ZoneRules.pin();
                if (zones < 300) throw new AssertionError("only " + zones + " zone ids");
            }
            // What ticktock's initializer does in the app's Application.onCreate.
            System.setProperty("java.time.zone.DefaultZoneRulesProvider", APP_PROVIDER);
            // Wolt's path: Date.toString -> TimeZone.getDisplayName -> ZoneId.of.
            TimeZone tz = TimeZone.getTimeZone("Asia/Jerusalem");
            String name = tz.getDisplayName(false, TimeZone.LONG, Locale.US);
            ZoneId zone = tz.toZoneId();
            String date = new Date(0).toString();
            ZonedDateTime summer = ZonedDateTime.of(2026, 7, 1, 12, 0, 0, 0, zone);
            if (summer.getOffset().getTotalSeconds() != 3 * 3600)
                throw new AssertionError("Asia/Jerusalem in July: " + summer.getOffset());
            if (ZoneId.of("Europe/Helsinki").getRules().isFixedOffset())
                throw new AssertionError("Europe/Helsinki has fixed rules");
            System.out.println("OK zones=" + java.time.zone.ZoneRulesProvider.getAvailableZoneIds().size()
                + " name=" + name + " date=" + date);
            System.exit(0);
        } catch (Throwable t) {
            System.out.println("THROWN " + t);
            for (Throwable c = t.getCause(); c != null; c = c.getCause()) System.out.println("CAUSE " + c);
            System.exit(t instanceof Error && !(t instanceof AssertionError) ? 3 : 2);
        }
    }

    static int expect(String mode, int wantExit, String wantText) throws Exception {
        String java = System.getProperty("java.home") + File.separator + "bin" + File.separator + "java";
        Process p = new ProcessBuilder(java, "-cp", System.getProperty("java.class.path"),
                "ZoneRulesProviderPropertyTest", mode).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes());
        if (!p.waitFor(60, TimeUnit.SECONDS)) {
            p.destroyForcibly();
            System.out.println("[FAIL] " + mode + ": timed out");
            return 1;
        }
        boolean ok = p.exitValue() == wantExit && out.contains(wantText);
        System.out.println((ok ? "[PASS] " : "[FAIL] ") + mode + ": exit " + p.exitValue()
            + " (want " + wantExit + ")\n    " + out.trim().replace("\n", "\n    "));
        return ok ? 0 : 1;
    }
}
