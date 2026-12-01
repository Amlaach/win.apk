// android.app.compat.CompatChanges -- the platform's compatibility changes,
// asked by the system API's privileged callers. Google Play's in-app update
// service (DevTriggeredUpdateService) asks isChangeEnabled(long) for each
// request: with no class here every requestUpdateInfo failed in Play's binder
// dispatch, the caller's callback was never answered, and an app that waits
// for AppUpdateManager's answer before leaving its splash (Meuhedet, #374)
// stayed on it.
//
// On a device a process asks about its own changes through AppCompatCallbacks,
// which system_server filled with the changes disabled for the app's target
// SDK: a change it does not list, an app-defined one among them, is enabled.
// The other overloads ask the platform_compat service about another package.
// Win.apk presents the app's target SDK (PresentedSdk) and keeps no compat
// config, so every change is enabled, as AOSP's own classes are answered
// (com.winapk.aospviews.Compat, com.winapk.aospapp.Compat). How it differs: a
// change gated on a target SDK above another package's reads enabled for it.
//
// Mirrors core/java/android/app/compat/CompatChanges.java's isChangeEnabled
// methods (API 36's system API); the override methods are system_server's.
package android.app.compat;

import android.os.UserHandle;

public final class CompatChanges {
    private CompatChanges() {}

    /** Whether a change is enabled for the calling process. */
    public static boolean isChangeEnabled(long changeId) {
        return true;
    }

    /** Whether a change is enabled for a package of a user. */
    public static boolean isChangeEnabled(long changeId, String packageName, UserHandle user) {
        return true;
    }

    /** Whether a change is enabled for every package of a uid. */
    public static boolean isChangeEnabled(long changeId, int uid) {
        return true;
    }
}
