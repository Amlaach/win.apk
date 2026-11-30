// HostRegion -- the country the device is in, as apps ask for it.
//
// On a phone, TelephonyManager.getSimCountryIso()/getNetworkCountryIso() come from the SIM and the
// cell network, never from the device's language: a phone set to English (United States) in Israel
// answers "il". A PC has neither, so the host passes Windows' "Country or region" setting
// (-Dwinapk.country, windows/host/runtime_main.cpp windows_country_iso). Taking it from the language
// instead (Locale.getDefault().getCountry()) told every app on a Windows shown in English (United
// States) that the user was in the US, and apps that check the country refused them at sign-in.
package com.macapk.loader;

import java.util.Locale;

public final class HostRegion {
    private HostRegion() {}

    /** The device's country as a lowercase ISO 3166-1 code: Windows' "Country or region"; where
     *  the host passed none (an older host, a plain JVM), the default locale's region; "us" when
     *  neither names one. */
    public static String countryIso() {
        String c = twoLetters(System.getProperty("winapk.country"));
        if (c != null) return c;
        try {
            c = twoLetters(Locale.getDefault().getCountry());
            if (c != null) return c;
        } catch (Throwable ignored) {}
        return "us";
    }

    private static String twoLetters(String s) {
        if (s == null || s.length() != 2) return null;
        for (int i = 0; i < 2; i++) {
            char ch = s.charAt(i);
            if (!((ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z'))) return null;
        }
        return s.toLowerCase(Locale.ROOT);
    }
}
