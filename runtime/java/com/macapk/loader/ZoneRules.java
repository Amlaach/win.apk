// ZoneRules -- java.time's zone rules come from the platform alone, as on Android.
//
// The JDK's java.time.zone.ZoneRulesProvider reads the system property
// "java.time.zone.DefaultZoneRulesProvider" ONCE, in its static initializer, and
// loads the class it names with ClassLoader.getSystemClassLoader(); a class it
// cannot load is rethrown as java.lang.Error. Android's ZoneRulesProvider has no
// such hook (AOSP libcore ojluni/src/main/java/java/time/zone/ZoneRulesProvider.java,
// "Android-changed: use a single hard-coded provider": it registers
// IcuZoneRulesProvider and nothing else), so apps set the property freely for
// their OWN copy of java.time: ticktock (dev.zacsweers.ticktock) tells desugared
// j$.time to use dev.zacsweers.ticktock.runtime.TickTockZoneRulesProvider, a class
// in the app's dex.
//
// Here the app's property reached the host JDK: the first ZoneId lookup after it
// (Wolt 26.47.0, issue #317: Date.toString inside the TLS certificate check of a
// Firebase upload) ran ZoneRulesProvider.<clinit>, the system class loader had no
// such class, and the Error killed the process.
//
// pin() runs ZoneRulesProvider.<clinit> before any app code, so the property is
// never read after an app can set it: the JDK's TZDB provider is the only one,
// as IcuZoneRulesProvider is on a device.
package com.macapk.loader;

public final class ZoneRules {
    private ZoneRules() {}

    /** The property the JDK's ZoneRulesProvider reads in its static initializer. */
    public static final String DEFAULT_PROVIDER_PROPERTY = "java.time.zone.DefaultZoneRulesProvider";

    /**
     * Initializes java.time.zone.ZoneRulesProvider now, with no app-named provider.
     * Call before any app code runs. Returns the number of zone ids available.
     */
    public static int pin() {
        // A value set before us (a JVM option) is not Android's either.
        String before = System.getProperty(DEFAULT_PROVIDER_PROPERTY);
        if (before != null) System.clearProperty(DEFAULT_PROVIDER_PROPERTY);
        try {
            return java.time.zone.ZoneRulesProvider.getAvailableZoneIds().size();
        } finally {
            if (before != null) System.setProperty(DEFAULT_PROVIDER_PROPERTY, before);
        }
    }
}
