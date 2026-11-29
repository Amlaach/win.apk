// ActivityAliasTest -- an <activity-alias> is its target under another name
// (Manifest.resolveAliases, AOSP ParsedActivityImpl.makeAlias): it takes the
// target's configChanges, modes, orientation, theme, affinity and process, and
// keeps its own name, label, enabled, exported, intent filters and meta-data.
// Without it Chrome's launcher alias handled no configuration change and was
// relaunched on every window resize. A plain JVM:
//
//   javac -cp <macapk-loader.jar> -d out windows/test/java/com/macapk/loader/ActivityAliasTest.java
//   java -cp "<macapk-loader.jar>;out" com.macapk.loader.ActivityAliasTest
//
// Exits 0 when every check passes.
package com.macapk.loader;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class ActivityAliasTest {

    static int failed = 0;

    static void eq(String what, Object got, Object want) {
        if (got == null ? want == null : got.equals(want)) return;
        failed++;
        System.err.println("FAIL " + what + ": got <" + got + "> want <" + want + ">");
    }

    static Manifest.ActivityEntry entry(String name, String target, String label, String theme, String process,
                                        int launchMode, int orientation, int configChanges, boolean enabled,
                                        boolean exported, boolean alias, Map<String, String> meta) {
        return new Manifest.ActivityEntry(name, target, null, null, "affinity." + name, process, theme, label, null,
                null, launchMode, 0, orientation, configChanges, 0x10, 0, enabled, exported, false, alias, meta, null,
                List.of());
    }

    public static void main(String[] args) {
        final int handled = 0x0400 | 0x0800 | 0x0080 | 0x0100;  // screenSize|smallestScreenSize|orientation|screenLayout
        Map<String, Manifest.ActivityEntry> activities = new LinkedHashMap<>();
        // The alias first, its target after it (Chrome's order across base and split).
        activities.put("p.Main", entry("p.Main", "p.Tabbed", "Chrome", null, null, 0, -1, 0, true, true, true,
                Map.of("k", "alias")));
        activities.put("p.Tabbed", entry("p.Tabbed", null, null, "@style/Tabbed", ":main", 2, 1, handled, true,
                false, false, Map.of("k", "target")));
        activities.put("p.Orphan", entry("p.Orphan", "p.Missing", "Orphan", null, null, 0, -1, 0, false, true, true,
                null));

        Manifest.resolveAliases(activities);

        Manifest.ActivityEntry a = activities.get("p.Main");
        eq("alias name", a.name, "p.Main");
        eq("alias target", a.targetActivity, "p.Tabbed");
        eq("alias is an alias", a.isAlias, true);
        eq("configChanges from the target", a.configChanges, handled);
        eq("launchMode from the target", a.launchMode, 2);
        eq("orientation from the target", a.screenOrientation, 1);
        eq("theme from the target", a.themeRaw, "@style/Tabbed");
        eq("process from the target", a.processName, ":main");
        eq("affinity from the target", a.taskAffinity, "affinity.p.Tabbed");
        eq("label kept", a.labelRaw, "Chrome");
        eq("exported kept", a.exported, true);
        eq("meta-data kept", a.metaData.get("k"), "alias");

        Manifest.ActivityEntry t = activities.get("p.Tabbed");
        eq("target untouched", t.exported, false);

        Manifest.ActivityEntry o = activities.get("p.Orphan");
        eq("orphan alias kept as parsed", o.configChanges, 0);
        eq("orphan alias enabled kept", o.enabled, false);

        if (failed > 0) {
            System.err.println(failed + " check(s) failed");
            System.exit(1);
        }
        System.out.println("ActivityAliasTest: all checks passed");
    }
}
