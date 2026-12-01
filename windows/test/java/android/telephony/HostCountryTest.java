// HostCountryTest -- the country TelephonyManager reports is Windows' "Country or region"
// (-Dwinapk.country, the host's windows_country_iso), not the Windows language's region.
//
// A user in Israel with Windows shown in English (United States) was told by apps that they were
// in the US: getSimCountryIso()/getNetworkCountryIso() came from Locale.getDefault().getCountry(),
// which the JDK takes from the display language. On a phone they come from the SIM and the
// network, never from the language. A plain JVM:
//
//   javac -cp android-framework.jar;macapk-loader.jar -d out windows/test/java/android/telephony/HostCountryTest.java
//   java -cp android-framework.jar;macapk-loader.jar;out android.telephony.HostCountryTest
//
// Prints ALL PASSED and exits 0 when every check passes.
package android.telephony;

import java.util.Locale;

public final class HostCountryTest {

    static int failed = 0;

    static void eq(String what, Object got, Object want) {
        boolean ok = got == null ? want == null : got.equals(want);
        System.out.println((ok ? "PASS " : "FAIL ") + what + (ok ? "" : ": got <" + got + "> want <" + want + ">"));
        if (!ok) failed++;
    }

    static void check(String what, String property, Locale locale, String want) {
        if (property == null) System.clearProperty("winapk.country");
        else System.setProperty("winapk.country", property);
        Locale.setDefault(locale);
        TelephonyManager tm = new TelephonyManager();
        eq(what + ": getSimCountryIso", tm.getSimCountryIso(), want);
        eq(what + ": getNetworkCountryIso", tm.getNetworkCountryIso(), want);
    }

    public static void main(String[] args) {
        // The report: Windows in English (United States), "Country or region" Israel.
        check("en-US language, region Israel", "il", Locale.US, "il");
        check("he-IL language, region Israel", "il", new Locale("he", "IL"), "il");
        // The region wins over the language either way, and the host's case does not matter.
        check("he-IL language, region Germany", "DE", new Locale("he", "IL"), "de");
        // No country from the host (a plain JVM, an older host): the language's region, as before.
        check("no region, en-GB language", null, Locale.UK, "gb");
        // Windows' "World" (UN M.49 "001") or anything not two letters is no country.
        check("region 001, fr-FR language", "001", Locale.FRANCE, "fr");
        check("empty region, he-IL language", "", new Locale("he", "IL"), "il");
        // Neither names a country: "us", unchanged.
        check("no region, language without country", null, Locale.ENGLISH, "us");

        if (failed == 0) {
            System.out.println("ALL PASSED");
        } else {
            System.out.println(failed + " FAILED");
            System.exit(1);
        }
    }
}
