// What AOSP's app layer (ActivityThread, Activity, ContextImpl, LoadedApk, Instrumentation...) calls
// that Win.apk's own classes (android.content, android.os, ActivityManager...) do not have, answered
// as AOSP's would in an app process. AospAppRewrite.java (windows/scripts) sends those calls here: a
// static keeps its descriptor, an instance call passes its receiver first. Found by LinkScan
// (build_aosp_app.sh lists what is left) and by running the lifecycle.
package com.winapk.aospapp;

import android.app.ActivityThread;
import android.app.IActivityManager;
import android.app.LoadedApk;
import android.content.Intent;
import android.os.ServiceManager;

public final class Compat {
    private Compat() {}

    // ---- android.app.ActivityManager (Win.apk's keeps the public API; the service is here) ----

    /** ActivityManager.getService(): IActivityManagerSingleton over ServiceManager's "activity". */
    public static IActivityManager getService() {
        return IActivityManager.Stub.asInterface(ServiceManager.getService("activity"));
    }

    // ---- android.app.LoadedApk ----

    /** The class loader LoadedApk.createOrUpdateClassLoaderLocked makes: the host's, over the app's
     *  converted DEX (AospAppRewrite.java). */
    public static ClassLoader appClassLoader(LoadedApk apk) {
        AospApp app = AospApp.get();
        return app != null && app.classLoader != null ? app.classLoader : Compat.class.getClassLoader();
    }

    // ---- android.app.compat.CompatChanges ----

    /** CompatChanges.isChangeEnabled: every change enabled, as for the views (the app runs at the
     *  presented SDK level; com.winapk.aospviews.Compat answers the same). */
    public static boolean isChangeEnabled(long changeId) { return true; }

    // ---- android.graphics ----

    /** android.graphics.Compatibility.setTargetSdkVersion (Canvas's behaviour by the app's target
     *  SDK), when the run's graphics are AOSP's; Win.apk's Java2D graphics have no such switch. */
    public static void setTargetSdkVersion(int targetSdk) {
        if (com.macapk.loader.gfx.GfxBackend.isAosp()) android.graphics.Compatibility.setTargetSdkVersion(targetSdk);
    }

    /** ActivityManager.isStartResultFatalError: START_* codes from -100 to -1 are fatal. */
    public static boolean isStartResultFatalError(int result) { return -100 <= result && result <= -1; }

    // ---- android.os.FileUtils (hidden; AOSP's bodies) ----

    public static java.io.File newFileOrNull(String path) { return path != null ? new java.io.File(path) : null; }

    public static String[] listOrEmpty(java.io.File dir) {
        String[] l = dir != null ? dir.list() : null;
        return l != null ? l : new String[0];
    }

    public static java.io.File[] listFilesOrEmpty(java.io.File dir, java.io.FilenameFilter filter) {
        java.io.File[] l = dir != null ? dir.listFiles(filter) : null;
        return l != null ? l : new java.io.File[0];
    }

    /** FileUtils.isValidExtFilename: equal to buildValidExtFilename(name), which replaces the
     *  characters FAT and ext4 refuse and names "." and ".." and "" "(invalid)". */
    public static boolean isValidExtFilename(String name) {
        if (name == null || name.isEmpty() || name.equals(".") || name.equals("..")) return false;
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c <= 0x1f || c == '"' || c == '*' || c == '/' || c == ':' || c == '<' || c == '>' || c == '?'
                    || c == '\\' || c == '|' || c == 0x7f) return false;
        }
        return true;
    }

    /** FileUtils.setPermissions: Windows' files have no POSIX mode; 0 is success, as Os.chmod's. */
    public static int setPermissions(String path, int mode, int uid, int gid) { return 0; }

    public static void copyFileOrThrow(java.io.File from, java.io.File to) throws java.io.IOException {
        java.nio.file.Files.copy(from.toPath(), to.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    }

    public static void copyPermissions(java.io.File from, java.io.File to) {}

    // ---- android.os.Environment (hidden; AOSP's paths, on the external storage Win.apk maps) ----

    public static java.io.File[] buildPaths(java.io.File[] base, String... segments) {
        java.io.File[] result = new java.io.File[base.length];
        for (int i = 0; i < base.length; i++) {
            java.io.File f = base[i];
            for (String s : segments) f = f == null ? new java.io.File(s) : new java.io.File(f, s);
            result[i] = f;
        }
        return result;
    }

    private static java.io.File[] external() {
        return new java.io.File[] {android.os.Environment.getExternalStorageDirectory()};
    }

    public static java.io.File[] buildExternalStorageAppCacheDirs(String pkg) {
        return buildPaths(external(), "Android", "data", pkg, "cache");
    }

    public static java.io.File[] buildExternalStorageAppFilesDirs(String pkg) {
        return buildPaths(external(), "Android", "data", pkg, "files");
    }

    public static java.io.File[] buildExternalStorageAppMediaDirs(String pkg) {
        return buildPaths(external(), "Android", "media", pkg);
    }

    public static java.io.File[] buildExternalStorageAppObbDirs(String pkg) {
        return buildPaths(external(), "Android", "obb", pkg);
    }

    public static java.io.File getDataPreloadsFileCacheDirectory(String pkg) {
        return new java.io.File(new java.io.File(new java.io.File(android.os.Environment.getDataDirectory(),
                "preloads"), "file_cache"), pkg);
    }

    public static java.io.File getUserConfigDirectory(int userId) {
        return new java.io.File(new java.io.File(new java.io.File(android.os.Environment.getDataDirectory(),
                "misc"), "user"), Integer.toString(userId));
    }

    // ---- android.content.pm.ApplicationInfo (hidden) ----

    /** getCodePath(): scanSourceDir, the folder the APKs are in. */
    public static String getCodePath(android.content.pm.ApplicationInfo ai) {
        return ai.sourceDir != null ? new java.io.File(ai.sourceDir).getParent() : null;
    }

    public static String getBaseCodePath(android.content.pm.ApplicationInfo ai) { return ai.sourceDir; }

    /** No per-process Application classes (one process): the application's own. */
    public static String getCustomApplicationClassNameForProcess(android.content.pm.ApplicationInfo ai, String proc) {
        return ai.className;
    }

    // ---- android.os.UserHandle / UserManager (hidden) ----

    public static boolean isSameApp(int uid1, int uid2) { return uid1 % 100000 == uid2 % 100000; }

    /** UserHandle.getCacheAppGid: FIRST_APPLICATION_CACHE_GID + (appId - FIRST_APPLICATION_UID) for an
     *  app's uid, else -1. */
    public static int getCacheAppGid(int uid) {
        int appId = uid % 100000;
        return appId >= 10000 && appId <= 19999 ? 20000 + appId - 10000 : -1;
    }

    /** The one user is unlocked (Windows' user is signed in). */
    public static boolean isUserUnlocked(android.os.UserManager um, int userId) { return true; }

    public static boolean isUserUnlockingOrUnlocked(android.os.UserManager um, int userId) { return true; }

    /** Context.getDisplayId() on an Activity: the one display. */
    public static int getDisplayId(android.app.Activity a) { return 0; }

    /** SystemServiceRegistry.createServiceCache: a ContextImpl's cache for the registry's fetchers,
     *  empty (its lookups are Win.apk's Context's). */
    public static Object[] createServiceCache() { return new Object[0]; }

    // ---- android.app.ContextImpl ----

    /** ContextImpl.createAttributionSource: this process's uid and the context's package and tag,
     *  chained to the next source, with the permissions the context renounced (Activity.requestPermissions
     *  refuses to ask for one of them, as AOSP's). */
    public static android.content.AttributionSource createAttributionSource(android.content.Context ctx,
            String attributionTag, android.content.AttributionSource next, java.util.Set<String> renounced) {
        return new android.content.AttributionSource.Builder(android.os.Process.myUid())
                .setPid(android.os.Process.myPid()).setPackageName(opPackageName(ctx))
                .setAttributionTag(attributionTag).setNext(next).setRenouncedPermissions(renounced).build();
    }

    private static java.lang.reflect.Field sOpPackageName;

    /** ContextImpl.mOpPackageName, which the constructor sets before it makes the attribution source
     *  (getOpPackageName reads the source, not yet made). */
    private static String opPackageName(android.content.Context ctx) {
        try {
            if (sOpPackageName == null) {
                java.lang.reflect.Field f = ctx.getClass().getDeclaredField("mOpPackageName");
                f.setAccessible(true);
                sOpPackageName = f;
            }
            return (String) sOpPackageName.get(ctx);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    /** StorageManager.mkdirs (an app's external folders): vold makes them on a device; here the
     *  folders are made directly. */
    public static void mkdirs(android.os.storage.StorageManager sm, java.io.File file) {
        file.mkdirs();
    }

    // ---- android.content.pm.PackageManager's process-wide caches (hidden statics) ----

    /** PackageManager.getPackageInfoAsUserCached: the package's info as PackageManagerService gives
     *  it; here the bound app's (the one package of this process), null for any other. */
    public static android.content.pm.PackageInfo getPackageInfoAsUserCached(String pkg, long flags, int userId) {
        AospApp app = AospApp.get();
        if (app == null || !app.info.packageName.equals(pkg)) return null;
        android.content.pm.PackageInfo pi = new android.content.pm.PackageInfo();
        pi.packageName = pkg;
        pi.applicationInfo = new android.content.pm.ApplicationInfo(app.info);
        return pi;
    }

    public static android.content.pm.ApplicationInfo getApplicationInfoAsUserCached(String pkg, long flags, int userId) {
        AospApp app = AospApp.get();
        return app != null && app.info.packageName.equals(pkg) ? new android.content.pm.ApplicationInfo(app.info) : null;
    }

    /** ContextImpl.getPackageManager: the host's (AospApp.start's), one per process as
     *  ApplicationPackageManager wraps the one IPackageManager. */
    public static android.content.pm.PackageManager getPackageManager(android.content.Context ctx) {
        AospApp app = AospApp.get();
        return app != null ? app.packageManager : null;
    }

    /** ActivityInfo.getRealConfigChanged: an app targeting below API 13 also handles screen size
     *  changes itself, as it did before those flags existed. */
    public static int getRealConfigChanged(android.content.pm.ActivityInfo info) {
        return info.applicationInfo != null && info.applicationInfo.targetSdkVersion < 13
                ? info.configChanges | android.content.pm.ActivityInfo.CONFIG_SCREEN_SIZE
                        | android.content.pm.ActivityInfo.CONFIG_SMALLEST_SCREEN_SIZE
                : info.configChanges;
    }

    // ---- android.companion.virtual.VirtualDeviceManager: no virtual (streamed) devices here ----

    /** Every display is the default device's (Context.DEVICE_ID_DEFAULT). */
    public static int getDeviceIdForDisplayId(android.companion.virtual.VirtualDeviceManager vdm, int displayId) {
        return 0;
    }

    /** No virtual device exists. */
    public static boolean isValidVirtualDeviceId(android.companion.virtual.VirtualDeviceManager vdm, int deviceId) {
        return false;
    }

    // ---- android.app.Instrumentation ----

    private static boolean sBeforeOnCreateRan;

    /** ActivityThread.installContentProviders (private; handleBindApplication calls it after the
     *  Application is made and attached, when the app has providers), with the host's work right
     *  before it (AppHost.Start.afterApplicationAttach). */
    public static void installContentProviders(ActivityThread thread, android.content.Context context,
            java.util.List<android.content.pm.ProviderInfo> providers) {
        afterAttach(context);
        try {
            java.lang.invoke.MethodHandle h = java.lang.invoke.MethodHandles
                    .privateLookupIn(ActivityThread.class, java.lang.invoke.MethodHandles.lookup())
                    .findVirtual(ActivityThread.class, "installContentProviders",
                            java.lang.invoke.MethodType.methodType(void.class, android.content.Context.class,
                                    java.util.List.class));
            h.invoke(thread, context, providers);
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable e) {
            throw new IllegalStateException(e);
        }
    }

    private static boolean sAfterAttachRan;

    private static void afterAttach(android.content.Context context) {
        AospApp a = AospApp.get();
        if (sAfterAttachRan || a == null || a.afterAttach == null) return;
        sAfterAttachRan = true;
        android.app.Application app = context instanceof android.app.Application
                ? (android.app.Application) context : ActivityThread.currentApplication();
        a.afterAttach.accept(app);
    }

    /** Instrumentation.callApplicationOnCreate, with the host's work right before the first one
     *  (AppHost.Start.beforeApplicationOnCreate), and AppHost.Start.afterApplicationAttach first when
     *  the app has no providers (installContentProviders is not called then). */
    public static void callApplicationOnCreate(android.app.Instrumentation instr, android.app.Application app) {
        AospApp a = AospApp.get();
        afterAttach(app);
        if (!sBeforeOnCreateRan && a != null && a.beforeOnCreate != null) {
            sBeforeOnCreateRan = true;
            a.beforeOnCreate.accept(app);
        }
        instr.callApplicationOnCreate(app);
    }

    /** FileUtils.sync: the file's data to the disk, false when that failed. */
    public static boolean sync(java.io.FileOutputStream stream) {
        try {
            if (stream != null) stream.getFD().sync();
            return true;
        } catch (java.io.IOException e) {
            return false;
        }
    }

    /** StructStat.st_mtim: the modification time as a timespec, from st_mtime (whole seconds). */
    public static android.system.StructTimespec st_mtim(android.system.StructStat stat) {
        return new android.system.StructTimespec(stat.st_mtime, 0);
    }

    // ---- android.content.pm.PackageManager (hidden; the permission prompt) ----

    /** PackageManager.buildRequestPermissionsIntent: ACTION_REQUEST_PERMISSIONS with the names, for
     *  the permission controller (the task manager hands it to the host's prompt). */
    public static Intent buildRequestPermissionsIntent(android.content.pm.PackageManager pm, String[] permissions) {
        Intent intent = new Intent(android.content.pm.PackageManager.ACTION_REQUEST_PERMISSIONS);
        intent.putExtra(android.content.pm.PackageManager.EXTRA_REQUEST_PERMISSIONS_NAMES, permissions);
        return intent;
    }

    /** PackageManager.shouldShowRequestPermissionRationale: the grant store's answer (false when
     *  granted, or never asked, or fixed by the user). */
    public static boolean shouldShowRequestPermissionRationale(android.content.pm.PackageManager pm, String permission) {
        try {
            return com.macapk.loader.SpecialAccessStore.shouldShowRationale(permission);
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** TextUtils.formatSimple (Win.apk's TextUtils lacks it): String.format's %s, %d, %b, %x, %c,
     *  which is all formatSimple supports. */
    public static String formatSimple(String format, Object... args) {
        return String.format(java.util.Locale.ROOT, format, args);
    }

    /** AppOpsManager.toReceiverId (Win.apk's AppOpsManager lacks it): a registration's id for the app-op
     *  attribution of a receiver, its class and identity. */
    public static String toReceiverId(Object obj) {
        return obj == null ? null : obj.getClass().getName() + "@" + System.identityHashCode(obj);
    }


    private static final String ANDROID_NS = "http://schemas.android.com/apk/res/android";

    /** A feature split's class loader (null: the base's), by split name, for the process's life, as
     *  AOSP LoadedApk.SplitDependencyLoaderImpl's mCachedClassLoaders. */
    private static final java.util.Map<String, ClassLoader> SPLIT_LOADERS = new java.util.HashMap<>();

    /** ContextImpl.createContextForSplit. An app with android:isolatedSplits="true" (Chrome) has its
     *  feature splits' code outside the base's class loader (the DEX converter leaves it out of the
     *  app's classes.jar, as on a device): the split's Context has the split's own loader, a
     *  PathClassLoader over the split APK whose parent is the loader of the split it uses-split
     *  (else the base's), as LoadedApk's split loader makes it. Its resources are the base's, which
     *  already hold every installed split's. Any other app, or a split without code, keeps one class
     *  loader for everything: the Context itself, as AOSP answers without isolated split loading. */
    public static android.content.Context createContextForSplit(android.content.Context self, String splitName)
            throws android.content.pm.PackageManager.NameNotFoundException {
        android.content.pm.ApplicationInfo ai = self.getApplicationInfo();
        if (splitName == null || ai == null || ai.splitNames == null) return self;
        if (!java.util.Arrays.asList(ai.splitNames).contains(splitName)) {
            throw new android.content.pm.PackageManager.NameNotFoundException("No split " + splitName);
        }
        ClassLoader loader = splitClassLoader(self, ai, splitName, 0);
        if (loader == null) return self;
        android.content.Context c = self.createConfigurationContext(self.getResources().getConfiguration());
        try {
            java.lang.reflect.Field f = c.getClass().getDeclaredField("mClassLoader");
            f.setAccessible(true);
            f.set(c, loader);
        } catch (ReflectiveOperationException e) {
            com.macapk.loader.NativeLog.w("Compat", "split " + splitName + ": no ContextImpl.mClassLoader: " + e);
            return self;
        }
        return c;
    }

    /** The split's own loader, or null when it shares the base's (not an isolated app's feature split
     *  with code). */
    private static ClassLoader splitClassLoader(android.content.Context self, android.content.pm.ApplicationInfo ai,
                                                String splitName, int depth) {
        synchronized (SPLIT_LOADERS) {
            if (SPLIT_LOADERS.containsKey(splitName)) return SPLIT_LOADERS.get(splitName);
        }
        int idx = java.util.Arrays.asList(ai.splitNames).indexOf(splitName);
        if (idx < 0 || ai.splitSourceDirs == null || idx >= ai.splitSourceDirs.length || depth > 16) return null;
        String path = ai.splitSourceDirs[idx];
        org.w3c.dom.Element base = manifestRoot(ai.sourceDir);
        org.w3c.dom.Element split = manifestRoot(path);
        ClassLoader loader = null;
        if (base != null && split != null
                && "true".equalsIgnoreCase(base.getAttributeNS(ANDROID_NS, "isolatedSplits"))
                && "true".equalsIgnoreCase(split.getAttributeNS(ANDROID_NS, "isFeatureSplit"))
                && hasCode(path)) {
            ClassLoader parent = self.getClassLoader();
            org.w3c.dom.NodeList uses = split.getElementsByTagName("uses-split");
            if (uses.getLength() > 0) {
                String dep = ((org.w3c.dom.Element) uses.item(0)).getAttributeNS(ANDROID_NS, "name");
                ClassLoader p = dep.isEmpty() ? null : splitClassLoader(self, ai, dep, depth + 1);
                if (p != null) parent = p;
            }
            String jar = convertedSplit(self, path, splitName);
            loader = new dalvik.system.PathClassLoader(jar != null ? jar : path, ai.nativeLibraryDir, parent);
            com.macapk.loader.NativeLog.i("Compat", "isolated split " + splitName + ": own class loader over " + path);
        }
        synchronized (SPLIT_LOADERS) {
            if (SPLIT_LOADERS.containsKey(splitName)) return SPLIT_LOADERS.get(splitName);
            SPLIT_LOADERS.put(splitName, loader);
            return loader;
        }
    }

    /** The split's code converted to class files once per install, beside the app's classes.jar
     *  (<data>/apps/<app>/split_<name>.jar, its ".stamp" the APK's size and time): a host path,
     *  read as a class-file jar. The split APK's own path would be converted on every run, into
     *  the dynamic-DEX cache under the Android data directory. Null when it cannot be made. */
    private static String convertedSplit(android.content.Context self, String androidApk, String splitName) {
        try {
            String root = System.getProperty("winapk.android.root");
            if (root == null || root.isEmpty() || !androidApk.startsWith("/data/app/")) return null;
            java.io.File apk = new java.io.File(root, androidApk.substring(1));
            ClassLoader base = self.getClassLoader();
            if (!apk.isFile() || !(base instanceof java.net.URLClassLoader)) return null;
            java.net.URL[] urls = ((java.net.URLClassLoader) base).getURLs();
            if (urls.length == 0 || !"file".equals(urls[0].getProtocol())) return null;
            java.io.File appDir = new java.io.File(urls[0].toURI()).getParentFile();
            if (appDir == null || !appDir.isDirectory()) return null;
            java.io.File jar = new java.io.File(appDir, "split_" + splitName.replaceAll("[^A-Za-z0-9_.-]", "_") + ".jar");
            java.io.File stamp = new java.io.File(jar.getPath() + ".stamp");
            String want = apk.length() + ":" + apk.lastModified();
            if (jar.isFile() && stamp.isFile()
                    && want.equals(new String(java.nio.file.Files.readAllBytes(stamp.toPath()),
                                              java.nio.charset.StandardCharsets.US_ASCII).trim())) {
                return jar.getPath();
            }
            java.nio.file.Path tmp = java.nio.file.Paths.get(jar.getPath() + ".tmp");
            long t0 = System.nanoTime();
            int classes = com.macapk.dex.Main.run(apk.toPath(), tmp);
            java.nio.file.Files.move(tmp, jar.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            java.nio.file.Files.write(stamp.toPath(), want.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            com.macapk.loader.NativeLog.i("Compat", "isolated split " + splitName + ": " + classes
                    + " classes converted in " + (System.nanoTime() - t0) / 1_000_000 + " ms -> " + jar);
            return jar.getPath();
        } catch (Exception | LinkageError e) {
            com.macapk.loader.NativeLog.w("Compat", "isolated split " + splitName + ": no converted jar (" + e
                    + "); the split APK is converted at run time");
            return null;
        }
    }

    private static boolean hasCode(String apk) {
        try (java.util.zip.ZipFile z = new java.util.zip.ZipFile(apk)) {
            return z.getEntry("classes.dex") != null;
        } catch (java.io.IOException e) {
            return false;
        }
    }

    private static org.w3c.dom.Element manifestRoot(String apk) {
        if (apk == null) return null;
        try (java.util.zip.ZipFile z = new java.util.zip.ZipFile(apk)) {
            java.util.zip.ZipEntry e = z.getEntry("AndroidManifest.xml");
            if (e == null) return null;
            try (java.io.InputStream in = z.getInputStream(e)) {
                return com.macapk.loader.BinaryXmlParser.parse(in.readAllBytes()).getDocumentElement();
            }
        } catch (Exception e) {
            return null;
        }
    }
}
