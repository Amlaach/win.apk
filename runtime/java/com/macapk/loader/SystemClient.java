// com.macapk.loader.SystemClient -- an app process's link to the Mac.apk
// system broker (SystemServer): the half of ActivityThread that attaches to
// ActivityManagerService and the half of ContextImpl.bindService that goes
// through it.
//
// ATTACH. Before Application.onCreate (where ActivityThread.attach ->
// AMS.attachApplication sits on a device), the app registers an application-
// thread binder with the broker. The broker calls it to bind one of this app's
// services for another app; the bind runs on THIS app's main looper, as
// ActivityThread.handleBindService does, and the IBinder from onBind goes back.
//
// BIND. Context.bindService to ANOTHER package that the broker knows goes
// through the broker (off the main thread: it may start the target's process)
// and the connection hears onServiceConnected with the real cross-process
// IBinder. When the target process dies, the connection hears
// onServiceDisconnected and onBindingDied, as LoadedApk.ServiceDispatcher
// delivers them. A package the broker does not know keeps every in-process path
// exactly as before (including the GMS-layer services this runtime answers
// itself), so nothing changes for an app with no broker or no such peer.
//
// PROCESSES. A package whose manifest uses android:process runs as SEVERAL
// processes, one runtime each (SystemServer spawns them and tells each its name
// in MACAPK_PROCESS_NAME; Boot publishes it as the process name). A component
// lives in the process its manifest names, so a bind, start, stop, job or
// broadcast aimed at a component in another process -- including another process
// of THIS package -- goes through the broker, exactly as one aimed at another
// app does. hostsHere() is the one question every in-process path asks first.
//
// ENABLED by Settings > Google services > "Use Google GMS" (the file
// useGoogleGmsFile) or MACAPK_BROKER=1; default off. A service host (MACAPK_SERVICE_HOST=1, set by the
// broker when it starts an app to answer a bind) also launches no activity.
//
// CHILD PROCESSES. An app's child-process services (Manifest.runsInChildProcess: android:isolatedProcess
// services, and the other android:process services of a package that has such: Chromium's renderer,
// GPU and utility processes) always run in processes of their own, Google services on or off. With
// them off nothing above is enabled and every other component stays in this process; the first bind
// of a child-process service starts the broker for child processes alone (WindowsBroker.start with
// childBrokerName) and registers this process with it (childLink), and that bind, alone, goes through
// it. That broker has a name of its own (SystemServer.childProcessesName: the session broker's name and
// this process's pid), never systemName(): an app looking up the session's broker never finds it.
package com.macapk.loader;

import android.app.Application;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Binder;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.MacApkBinderTransport;
import android.os.Parcel;
import android.os.RemoteException;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

public final class SystemClient {
    private static final String TAG = "system";
    private SystemClient() {}

    private static volatile IBinder sSystem;
    private static volatile String sPackage;
    /** The process this runtime is (Boot.processName), as registered. */
    private static volatile String sProcess;
    /** Android:process components run in their own processes (set at attach). */
    private static volatile boolean sSplit;
    private static Application sApp;
    /** pkg -> its installed APK path ("" = the broker does not know it). */
    private static final Map<String, String> sKnown = new ConcurrentHashMap<>();
    private static final Map<String, MacApkPackageManager> sPms = new ConcurrentHashMap<>();
    /** Live remote connections: conn -> {binder, death recipient}. */
    private static final Map<ServiceConnection, Object[]> sRemote = new ConcurrentHashMap<>();

    /** On when Mac.apk Settings > Google services > "Use Google GMS" is on
     *  (this file exists; the launcher writes it, because a Dock-launched app
     *  gets no environment from the launcher). MACAPK_BROKER=1/0 overrides
     *  either way (gates pin it). Default OFF. */
    public static boolean enabled() {
        String e = System.getenv("MACAPK_BROKER");
        if (e != null && !e.isEmpty()) return "1".equals(e);
        return useGoogleGmsFile().exists();
    }

    public static java.io.File useGoogleGmsFile() {
        // Win.apk: the launcher's setting reaches the runtime as MACAPK_BROKER
        // (runtime_main reads HKCU\Software\Win.apk GoogleServices); a file
        // in the data folder is honoured too.
        if (HostAppSupport.windowsHost()) return HostAppSupport.file("use-google-gms");
        // The Mac's real home, captured before anything may repoint user.home
        // (SharedStorage.hostHome, same as the folders switch).
        return new java.io.File(SharedStorage.hostHome(),
                "Library/Application Support/Mac.apk/use-google-gms");
    }

    /** Whether `pkg` is installed as far as the broker knows: this app itself
     *  (while attached), or another app it serves (PMS knowing a package). */
    public static boolean hasPeerPackage(String pkg) {
        if (pkg != null && sSystem != null && pkg.equals(sPackage)) return true;
        return pmFor(pkg) != null;
    }

    /** The broker's binder once attached, else null. */
    static IBinder system() { return sSystem; }

    public static boolean isServiceHost() { return "1".equals(System.getenv("MACAPK_SERVICE_HOST")); }

    /** The broker is on: android:process components get their own processes. A pure function of the environment, so
     *  it is the same answer before and after attach (provider install runs
     *  before attach). */
    static boolean splitConfigured() {
        // Decided once per process: Boot names the process from it, attach routes by
        // it, and the two must agree for the whole run (enabled() stats a file).
        Boolean b = sSplitConfigured;
        if (b == null) { b = enabled(); sSplitConfigured = b; }
        return b;
    }
    private static volatile Boolean sSplitConfigured;

    private static volatile IBinder sBroker;
    private static volatile boolean sBrokerLooked;

    /** The broker's binder (looked up once; launchd starts it on the first
     *  lookup), or null when it is not there. */
    static IBinder broker() {
        if (!sBrokerLooked) {
            synchronized (SystemClient.class) {
                if (!sBrokerLooked) {
                    try { sBroker = MacApkBinderTransport.lookUp(systemName()); }
                    catch (Throwable t) { sBroker = null; }
                    // Win.apk: no launchd starts the broker on a lookup; the
                    // first app that needs it starts it (WindowsBroker).
                    // A broker of another install or build holds the name: no broker of ours can
                    // take it while it runs, so there is nothing to wait for.
                    int foreign = sBroker == null ? WinProcesses.foreignServerOf(systemName()) : 0;
                    if (foreign > 0) {
                        NativeLog.w(TAG, "broker " + systemName() + " is held by pid " + foreign
                                + ", which is not this Win.apk's runtime (another install or build)");
                    }
                    if (sBroker == null && foreign == 0 && enabled() && WinProcesses.available()) {
                        // A child process of a child-processes broker's app has that broker or none:
                        // its MACAPK_SYSTEM_NAME is that broker's own name (childProcessesName).
                        boolean childOnly = "1".equals(System.getenv("MACAPK_BROKER_CHILD_PROCESSES"));
                        WindowsBroker.start(childOnly ? systemName() : null);
                        long deadline = System.currentTimeMillis() + WindowsBroker.START_WAIT_MS;
                        while (sBroker == null && System.currentTimeMillis() < deadline
                                && WinProcesses.foreignServerOf(systemName()) == 0) {
                            try { Thread.sleep(250); } catch (InterruptedException e) { break; }
                            try { sBroker = MacApkBinderTransport.lookUp(systemName()); }
                            catch (Throwable t) { sBroker = null; }
                        }
                    }
                    sBrokerLooked = true;
                }
            }
        }
        return sBroker;
    }

    /** Win.apk: the broker's pid, from its answer to our registration. Only it
     *  may call this app's application thread. */
    private static volatile int sBrokerPid = -1;
    /** Open once TX_REGISTER has returned (sBrokerPid is known, or never will be). */
    private static final CountDownLatch sRegistered = new CountDownLatch(1);
    /** Win.apk: pid -> {process start time, uid}, the broker's answers. */
    private static final Map<Integer, long[]> sUidOfPid = new ConcurrentHashMap<>();

    /** The calling uid of `pid` (Win.apk, MacApkBinderTransport.callingUidFor):
     *  the broker's own uid for the broker, else what the broker has on record
     *  for that process. Cached per process (pid and start time). */
    static int uidOfPid(int pid) {
        if (pid == sBrokerPid) return android.os.Process.SYSTEM_UID;
        if (pid == (int) ProcessHandle.current().pid()) return android.os.Process.myUid();
        long started;
        try { started = WinProcesses.startTime(pid); } catch (Throwable t) { started = 0; }
        long[] known = sUidOfPid.get(pid);
        if (known != null && known[0] == started && started != 0) return (int) known[1];
        IBinder sys = sSystem;
        if (sys == null) return -1;
        Parcel d = Parcel.obtain(), r = Parcel.obtain();
        try {
            d.writeInterfaceToken(SystemServer.DESCRIPTOR);
            d.writeInt(pid);
            sys.transact(SystemServer.TX_UID_OF_PID, d, r, 0);
            r.readException();
            int uid = r.readInt();
            if (uid >= 0 && started != 0) sUidOfPid.put(pid, new long[] { started, uid });
            return uid;
        } catch (Throwable t) {
            return -1;
        } finally { d.recycle(); r.recycle(); }
    }

    /** Split is configured AND the broker is reachable: components declared in
     *  another android:process really run elsewhere. Usable before attach. */
    public static boolean splitActive() { return splitConfigured() && broker() != null; }

    /** Is the component `cls` of THIS package served by THIS process? True
     *  whenever processes are not split (everything is hosted here, as ever),
     *  else when the manifest puts `cls` in the process this runtime is. */
    public static boolean hostsHere(String cls) {
        if (cls == null || !splitActive()) return true;
        Manifest m = Boot.macapkManifest();
        String me = Boot.processName();
        if (m == null || me == null) return true;
        if (cls.startsWith(".")) cls = m.packageName + cls;
        return me.equals(m.processNameOf(cls));
    }

    static String systemName() {
        String n = System.getenv("MACAPK_SYSTEM_NAME");
        return n != null && !n.isEmpty() ? n : SystemServer.DEFAULT_NAME;
    }

    /** Attach this app to the broker (Boot, before Application.onCreate). */
    static void attach(Application app, String pkg) {
        sLocalApp = app;
        sLocalPkg = pkg;
        if (!enabled()) return;
        try {
            IBinder sys = broker();
            if (sys == null) {
                NativeLog.w(TAG, "broker " + systemName() + " not found; cross-app binds stay in-process");
                serviceHostOrphaned("its broker is gone");
                return;
            }
            sSplit = splitConfigured();
            register(sys, app, pkg);
            sSystem = sys;
            if (WinProcesses.available()) MacApkBinderTransport.setUidResolver(SystemClient::uidOfPid);
            SystemAccounts.registerOwnAuthenticators(app);
            for (String a : sObserved) sendObserve(sys, a);
            NativeLog.i(TAG, "attached " + sProcess + " to " + systemName()
                      + (isServiceHost() ? " (service host: no activity)" : ""));
            // A process the broker started lives for the broker: on a device every app process goes
            // when system_server does. Left running, it is a copy no broker knows, which holds the
            // app's single-instance lock and the memory of a whole JVM while the next broker starts
            // another.
            if (isServiceHost()) sys.linkToDeath(() -> serviceHostOrphaned("its broker exited"), 0);
        } catch (Throwable t) {
            NativeLog.w(TAG, "attach to broker failed: " + t);
            // ActivityManagerService kills a process whose attachApplication failed.
            serviceHostOrphaned("its attach failed");
        }
    }

    /** ActivityThread.attach's AMS.attachApplication: this process's application thread, given to the
     *  broker as the process it is (its name, and an isolated service's record: processInstance). */
    private static void register(IBinder sys, Application app, String pkg) throws RemoteException {
        sApp = app;
        sPackage = pkg;
        String proc = Boot.processName();
        if (proc == null) proc = pkg;
        String instance = processInstance();
        sProcess = instance != null ? proc + "#" + instance : proc;
        MacApkBinderTransport.setAppClassLoader(app.getClassLoader());
        Parcel d = Parcel.obtain(), r = Parcel.obtain();
        try {
            d.writeInterfaceToken(SystemServer.DESCRIPTOR);
            d.writeString(pkg);
            d.writeStrongBinder(new AppThread());
            String apk = null;
            try { apk = app.getApplicationInfo().sourceDir; } catch (Throwable ignored) {}
            d.writeString(apk);
            d.writeString(sProcess);
            sys.transact(SystemServer.TX_REGISTER, d, r, 0);
            r.readException();
            if (r.dataAvail() >= 4) sBrokerPid = r.readInt();
        } finally { d.recycle(); r.recycle(); sRegistered.countDown(); }
    }

    // ---- Child processes (Manifest.runsInChildProcess) ---------------------------------------

    /** The app and package as Boot attached them, attached to the broker or not. */
    private static volatile Application sLocalApp;
    private static volatile String sLocalPkg;
    /** The broker as this process reaches it for its child processes alone (not attached otherwise). */
    private static volatile IBinder sChildLink;

    /** The service record the broker started this runtime for, when it is an isolated service's own
     *  process ("<class>[:<instance name>]", SystemServer.processKeyOf); else null. */
    static String processInstance() {
        String v = System.getenv("MACAPK_PROCESS_INSTANCE");
        return v == null || v.isEmpty() ? null : v;
    }

    /** Process.isIsolated(): this runtime is an android:isolatedProcess service's own process. */
    public static boolean isIsolatedProcess() { return processInstance() != null; }

    /** Whether this process is the one the child-process service `cls` of this app runs in: an
     *  isolated service's own process (the record the broker started it for), or the process the
     *  manifest names for another one. */
    public static boolean hostsChildHere(String cls) {
        Manifest m = Boot.macapkManifest();
        if (m == null || cls == null) return false;
        if (cls.startsWith(".")) cls = m.packageName + cls;
        Manifest.ServiceEntry se = m.services.get(cls);
        String instance = processInstance();
        if (se != null && se.isolatedProcess) {
            return instance != null && (instance.equals(cls) || instance.startsWith(cls + ":"));
        }
        return instance == null && m.processNameOf(cls).equals(Boot.processName());
    }

    /** ContextImpl.bindService's question for one of THIS app's child-process services: does another
     *  process host it, and can the broker start that process? Any other bind is answered as before
     *  (bindsRemotely, or in this process). */
    public static boolean bindsInChildProcess(Intent intent) {
        if (intent == null || !WinProcesses.available()) return false;
        Manifest m = Boot.macapkManifest();
        if (m == null || !m.hasIsolatedServices()) return false;
        ComponentName cn = intent.getComponent();
        String target = cn != null ? cn.getPackageName() : intent.getPackage();
        if (!m.packageName.equals(target)) return false;
        String cls = cn != null ? cn.getClassName() : SystemServer.serviceForAction(m, intent.getAction());
        if (cls == null) return false;
        if (cls.startsWith(".")) cls = m.packageName + cls;
        if (!m.runsInChildProcess(cls) || hostsChildHere(cls)) return false;
        return link() != null;
    }

    /** The broker this process's binds go through: the one it attached to, else its child-processes
     *  link (started on the first child-process bind). */
    private static IBinder link() {
        IBinder sys = sSystem;
        return sys != null ? sys : childLink();
    }

    /** Starts (or finds) the broker and registers this process with it, for its child processes only:
     *  nothing else of this app goes through it (sSystem stays null). */
    private static IBinder childLink() {
        IBinder l = sChildLink;
        if (l != null && l.isBinderAlive()) return l;
        synchronized (SystemClient.class) {
            l = sChildLink;
            if (l != null && l.isBinderAlive()) return l;
            Application app = sLocalApp;
            if (app == null || sLocalPkg == null || !WinProcesses.available()) return null;
            String name = childBrokerName();
            IBinder b = lookUpBroker(name);
            if (b == null && WinProcesses.foreignServerOf(name) == 0) {
                WindowsBroker.start(name);
                long deadline = System.currentTimeMillis() + WindowsBroker.START_WAIT_MS;
                while (b == null && System.currentTimeMillis() < deadline) {
                    try { Thread.sleep(250); } catch (InterruptedException e) { break; }
                    b = lookUpBroker(name);
                }
            }
            if (b == null) {
                NativeLog.w(TAG, "no system broker for " + sLocalPkg + "'s child processes; their binds fail");
                return null;
            }
            try {
                register(b, app, sLocalPkg);
            } catch (Throwable t) {
                NativeLog.w(TAG, "registering " + sLocalPkg + " for its child processes failed: " + t);
                return null;
            }
            sChildLink = b;
            NativeLog.i(TAG, "attached " + sProcess + " to " + name + " for its child processes");
            return b;
        }
    }

    /** The name of this process's child-processes broker: its own, scoped to this process
     *  (SystemServer.childProcessesName), so no other app ever looks it up as the session's broker. */
    static String childBrokerName() {
        return SystemServer.childProcessesName(systemName(), ProcessHandle.current().pid());
    }

    private static IBinder lookUpBroker(String name) {
        try { return MacApkBinderTransport.lookUp(name); } catch (Throwable t) { return null; }
    }

    /** A service host the broker started cannot serve anyone without the broker: it exits (not a crash). */
    private static void serviceHostOrphaned(String why) {
        if (!isServiceHost()) return;
        NativeLog.w(TAG, "service host " + Boot.processName() + ": " + why + "; exiting");
        Runtime.getRuntime().halt(0);
    }

    /** The broker calls this to bind one of OUR services for another app. */
    private static final class AppThread extends Binder {
        AppThread() { super(SystemServer.THREAD_DESCRIPTOR); }
        @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
                throws RemoteException {
            // Win.apk: this thread acts for the system (binds our services for
            // others, delivers broadcasts and jobs), so only the broker, by the
            // pid the OS reports, may call it. Anyone else who got the binder is
            // refused.
            // The broker may call as soon as it has our registration, before
            // attach has read the broker's pid from the reply (a bind queued for
            // this process while it started): wait for that first.
            if (WinProcesses.available() && sBrokerPid < 0) {
                try { sRegistered.await(30, TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
            if (WinProcesses.available() && android.os.Binder.getCallingPid() != sBrokerPid) {
                NativeLog.w(TAG, "REFUSED: application-thread call " + code + " from pid "
                        + android.os.Binder.getCallingPid() + ", not the broker");
                throw new SecurityException("only the system broker may call the application thread");
            }
            if (code == SystemServer.TX_ACQUIRE_PROVIDER) {
                data.enforceInterface(SystemServer.THREAD_DESCRIPTOR);
                String authority = data.readString();
                android.content.ContentProvider p = android.content.ContentProviderRegistry.getLocal(authority);
                reply.writeNoException();
                reply.writeStrongBinder(p != null ? RemoteProviders.transportFor(p) : null);
                return true;
            }
            if (code == SystemServer.TX_SCHEDULE_BROADCAST) {
                data.enforceInterface(SystemServer.THREAD_DESCRIPTOR);
                final Intent intent = data.readTypedObject(Intent.CREATOR);
                final boolean fromSystem = data.readInt() != 0;
                // The app that sent it (the broker's record of its process): the receivers'
                // required permissions are checked against it.
                final String sender = data.dataAvail() > 0 ? data.readString() : null;
                // ActivityThread.handleReceiver / the receiver dispatcher: on
                // this app's main looper, to its own receivers only.
                try {
                    com.macapk.loader.app.AppHost host = com.macapk.loader.app.AppHost.get();
                    if (host != null) host.deliverBroadcast(intent, !fromSystem, sender);
                } catch (Throwable t) { NativeLog.w(TAG, "broadcast " + intent + " threw " + t); }
                return true;
            }
            if (code == SystemServer.TX_SCHEDULE_NOTIFY) {
                data.enforceInterface(SystemServer.THREAD_DESCRIPTOR);
                String uri = data.readString();
                // ContentService.notifyChange's callback into this process: the
                // observers here that match (ContentObserver.dispatchChange posts
                // to each one's own handler).
                if (uri != null) android.content.ContentResolver.macapkNotifyFromOtherProcess(
                        android.net.Uri.parse(uri));
                return true;
            }
            if (code == SystemServer.TX_SCHEDULE_START) {
                data.enforceInterface(SystemServer.THREAD_DESCRIPTOR);
                final Intent intent = data.readTypedObject(Intent.CREATOR);
                // ActivityThread.handleServiceArgs: on the main looper; the
                // broker does not wait for onStartCommand.
                new Handler(Looper.getMainLooper()).post(() -> {
                    try { sApp.startService(intent); }
                    catch (Throwable t) { NativeLog.w(TAG, "start " + intent + " threw " + t); }
                });
                reply.writeNoException();
                return true;
            }
            if (code == SystemServer.TX_SCHEDULE_STOP) {
                data.enforceInterface(SystemServer.THREAD_DESCRIPTOR);
                final Intent intent = data.readTypedObject(Intent.CREATOR);
                // Context.stopService in the process that hosts the service.
                boolean stopped = false;
                try { stopped = sApp.stopService(intent); }
                catch (Throwable t) { NativeLog.w(TAG, "stop " + intent + " threw " + t); }
                reply.writeNoException();
                reply.writeInt(stopped ? 1 : 0);
                return true;
            }
            if (code == SystemServer.TX_SCHEDULE_JOB) {
                data.enforceInterface(SystemServer.THREAD_DESCRIPTOR);
                runJobOp(data, reply);
                return true;
            }
            if (code != SystemServer.TX_SCHEDULE_BIND) return super.onTransact(code, data, reply, flags);
            data.enforceInterface(SystemServer.THREAD_DESCRIPTOR);
            final Intent intent = data.readTypedObject(Intent.CREATOR);
            final AtomicReference<IBinder> out = new AtomicReference<>();
            final AtomicReference<Throwable> err = new AtomicReference<>();
            final CountDownLatch done = new CountDownLatch(1);
            // ActivityThread.handleBindService: on the main looper.
            // ActivityThread.handleBindService through the activity manager, which waits for the
            // service's binder (this is the broker's binder thread, not the main one).
            new Thread(() -> {
                try {
                    com.macapk.loader.app.AppHost host = com.macapk.loader.app.AppHost.get();
                    out.set(host != null ? host.bindServiceNow(intent) : null);
                }
                catch (Throwable t) { err.set(t); }
                finally { done.countDown(); }
            }, "broker-bind").start();
            try {
                if (!done.await(60, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("bind of " + intent.getComponent() + " timed out on the main looper");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted");
            }
            if (err.get() instanceof RuntimeException) throw (RuntimeException) err.get();
            reply.writeNoException();
            reply.writeStrongBinder(out.get());
            return true;
        }
    }

    /** Set while a job operation the BROKER sent is being run here, so the local
     *  scheduler does not hand it straight back (the broker only sends a job to
     *  the process that hosts its service, but a disagreement between two
     *  processes' environments must not become a ping-pong). */
    private static final ThreadLocal<Boolean> IN_BROKER_JOB = new ThreadLocal<>();

    /** Run one job operation the broker routed to this process on the local
     *  scheduler (the process hosting the job's service). */
    private static void runJobOp(Parcel data, Parcel reply) {
        int op = data.readInt();
        android.app.job.JobScheduler js = (android.app.job.JobScheduler)
            sApp.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        IN_BROKER_JOB.set(Boolean.TRUE);
        try {
            switch (op) {
                case SystemServer.JOB_SCHEDULE: {
                    android.app.job.JobInfo info = data.readTypedObject(android.app.job.JobInfo.CREATOR);
                    reply.writeNoException();
                    reply.writeInt(js.schedule(info));
                    return;
                }
                case SystemServer.JOB_ENQUEUE: {
                    android.app.job.JobInfo info = data.readTypedObject(android.app.job.JobInfo.CREATOR);
                    android.app.job.JobWorkItem work = data.readTypedObject(android.app.job.JobWorkItem.CREATOR);
                    reply.writeNoException();
                    reply.writeInt(js.enqueue(info, work));
                    return;
                }
                case SystemServer.JOB_RUN: {
                    // A job the broker held while no process of ours was alive, due now
                    // (BrokerJobs): run it at once.
                    android.app.job.JobInfo info = data.readTypedObject(android.app.job.JobInfo.CREATOR);
                    int rc = js.macapkRunNow(info);
                    NativeLog.i(TAG, "job " + info.getId() + " handed over by the system broker (due); rc=" + rc);
                    reply.writeNoException();
                    reply.writeInt(rc);
                    return;
                }
                case SystemServer.JOB_CANCEL:
                    js.cancel(data.readInt());
                    reply.writeNoException();
                    return;
                case SystemServer.JOB_CANCEL_ALL:
                    js.cancelAll();
                    reply.writeNoException();
                    return;
                case SystemServer.JOB_PENDING: {
                    int id = data.readInt();
                    java.util.List<android.app.job.JobInfo> out = new java.util.ArrayList<>();
                    if (id < 0) out.addAll(js.getAllPendingJobs());
                    else { android.app.job.JobInfo j = js.getPendingJob(id); if (j != null) out.add(j); }
                    reply.writeNoException();
                    reply.writeTypedList(out);
                    return;
                }
                default:
                    reply.writeException(new IllegalArgumentException("job op " + op));
            }
        } catch (Throwable t) {
            NativeLog.w(TAG, "job op " + op + " threw " + t);
            reply.writeException(new IllegalStateException(String.valueOf(t)));
        } finally { IN_BROKER_JOB.remove(); }
    }

    /** True when the JobService `svc` is declared in ANOTHER process of this app
     *  (so the job must be scheduled THERE), and the broker can carry it. */
    public static boolean jobHostedElsewhere(ComponentName svc) {
        if (svc == null || sSystem == null || IN_BROKER_JOB.get() != null) return false;
        if (!sSplit || !svc.getPackageName().equals(sPackage)) return false;
        return !hostsHere(svc.getClassName());
    }

    /** JobSchedulerService.schedule/enqueue for a job whose service runs in another
     *  process of this app: the broker starts that process and schedules it there.
     *  Returns JobScheduler.RESULT_*. */
    public static int scheduleJobRemote(android.app.job.JobInfo job, android.app.job.JobWorkItem work) {
        Parcel d = Parcel.obtain(), r = Parcel.obtain();
        try {
            d.writeInterfaceToken(SystemServer.DESCRIPTOR);
            d.writeString(sPackage);
            d.writeString(sProcess);
            d.writeInt(work == null ? SystemServer.JOB_SCHEDULE : SystemServer.JOB_ENQUEUE);
            d.writeTypedObject(job, 0);
            if (work != null) d.writeTypedObject(work, 0);
            sSystem.transact(SystemServer.TX_JOB, d, r, 0);
            r.readException();
            return r.readInt();
        } catch (Throwable t) {
            NativeLog.w(TAG, "remote job schedule " + job.getId() + " failed: " + t);
            return android.app.job.JobScheduler.RESULT_FAILURE;
        } finally { d.recycle(); r.recycle(); }
    }

    /** Does this app have other processes a job may be in? */
    private static boolean hasSiblingProcesses() {
        Manifest m = Boot.macapkManifest();
        return sSplit && sSystem != null && m != null && m.processNames().size() > 1;
    }

    /** cancel / cancelAll in the app's OTHER processes (the local scheduler does
     *  its own). */
    public static void cancelJobsElsewhere(int jobId, boolean all) {
        if (IN_BROKER_JOB.get() != null || !hasSiblingProcesses()) return;
        Parcel d = Parcel.obtain(), r = Parcel.obtain();
        try {
            d.writeInterfaceToken(SystemServer.DESCRIPTOR);
            d.writeString(sPackage);
            d.writeString(sProcess);
            d.writeInt(all ? SystemServer.JOB_CANCEL_ALL : SystemServer.JOB_CANCEL);
            if (!all) d.writeInt(jobId);
            sSystem.transact(SystemServer.TX_JOB, d, r, 0);
            r.readException();
        } catch (Throwable t) {
            NativeLog.w(TAG, "remote job cancel failed: " + t);
        } finally { d.recycle(); r.recycle(); }
    }

    /** The app's pending jobs held by its OTHER processes, and by the broker for a
     *  process of ours that died (id < 0: all of them). */
    public static java.util.List<android.app.job.JobInfo> pendingJobsElsewhere(int jobId) {
        if (IN_BROKER_JOB.get() != null || sSystem == null) return java.util.Collections.emptyList();
        Parcel d = Parcel.obtain(), r = Parcel.obtain();
        try {
            d.writeInterfaceToken(SystemServer.DESCRIPTOR);
            d.writeString(sPackage);
            d.writeString(sProcess);
            d.writeInt(SystemServer.JOB_PENDING);
            d.writeInt(jobId);
            sSystem.transact(SystemServer.TX_JOB, d, r, 0);
            r.readException();
            java.util.List<android.app.job.JobInfo> l = r.createTypedArrayList(android.app.job.JobInfo.CREATOR);
            return l != null ? l : java.util.Collections.emptyList();
        } catch (Throwable t) {
            NativeLog.w(TAG, "remote pending jobs failed: " + t);
            return java.util.Collections.emptyList();
        } finally { d.recycle(); r.recycle(); }
    }

    /** What the app's scheduler tells the broker about the jobs it holds (BrokerJobs):
     *  scheduled or re-armed with the next run time, running or not, removed. */
    public static final int JOB_REPORT_PUT = 0, JOB_REPORT_REMOVE = 1, JOB_REPORT_REMOVE_ALL = 2,
            JOB_REPORT_RUNNING = 3;
    /** JOB_REPORT_PUT flags: work is enqueued on it / it waits on a content change. */
    public static final int JOB_FLAG_WORK = 1, JOB_FLAG_CONTENT_TRIGGER = 2;

    /** One thread, so the broker hears a job's reports in the order they happened, and
     *  the scheduler never waits on a binder call under its lock. */
    private static final java.util.concurrent.ExecutorService sJobReports =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "job-reports");
                t.setDaemon(true);
                return t;
            });

    /** JobSchedulerService's view of this process's jobs (android.app.job.MacApkJobScheduler
     *  calls it): the broker keeps a job when the process that held it dies, and starts
     *  the process again when the job is due. `value`: the next run (wall-clock ms) for
     *  PUT, 1/0 for RUNNING. Nothing happens without an attached broker. */
    public static void reportJob(int op, android.app.job.JobInfo info, int jobId, long value, int flags) {
        final IBinder sys = sSystem;
        if (sys == null) return;
        final String pkg = sPackage, proc = sProcess;
        try {
            sJobReports.execute(() -> {
                Parcel d = Parcel.obtain();
                try {
                    d.writeInterfaceToken(SystemServer.DESCRIPTOR);
                    d.writeString(pkg);
                    d.writeString(proc);
                    d.writeInt(op);
                    d.writeInt(jobId);
                    d.writeLong(value);
                    d.writeInt(flags);
                    d.writeTypedObject(op == JOB_REPORT_PUT ? info : null, 0);
                    sys.transact(SystemServer.TX_JOB_REPORT, d, null, IBinder.FLAG_ONEWAY);
                } catch (Throwable t) {
                    NativeLog.w(TAG, "job report " + op + " for " + jobId + " failed: " + t);
                } finally { d.recycle(); }
            });
        } catch (Throwable t) {
            NativeLog.w(TAG, "job report " + op + " for " + jobId + " not queued: " + t);
        }
    }

    /** Whether `pkg` has a process the user opened (an activity on screen: its window),
     *  only a process the system started for it (a service or a job, headless), or none:
     *  SystemServer.APP_*. APP_UNKNOWN with no broker. What InstallConstraints'
     *  "app not foreground / not interacting / not top visible" ask of ActivityManager. */
    public static int appState(String pkg) {
        IBinder sys = broker();
        if (sys == null || pkg == null) return SystemServer.APP_UNKNOWN;
        Parcel d = Parcel.obtain(), r = Parcel.obtain();
        try {
            d.writeInterfaceToken(SystemServer.DESCRIPTOR);
            d.writeString(pkg);
            sys.transact(SystemServer.TX_APP_STATE, d, r, 0);
            r.readException();
            return r.readInt();
        } catch (Throwable t) {
            NativeLog.w(TAG, "app state of " + pkg + " failed: " + t);
            return SystemServer.APP_UNKNOWN;
        } finally { d.recycle(); r.recycle(); }
    }

    /** Should this bind/start/stop go through the broker? Another package the
     *  broker knows, or a service of THIS package that the manifest puts in
     *  another process. */
    public static boolean bindsRemotely(Context ctx, Intent intent) {
        IBinder sys = sSystem;
        if (sys == null || intent == null) return false;
        ComponentName cn = intent.getComponent();
        String target = cn != null ? cn.getPackageName() : intent.getPackage();
        if (target == null) return false;
        if (target.equals(sPackage)) return servedByAnotherProcess(intent);
        return apkOf(target) != null;
    }

    /** An intent for one of THIS package's own services: does the manifest put
     *  that service in a process other than this one? (Split only.) */
    private static boolean servedByAnotherProcess(Intent intent) {
        if (!sSplit) return false;
        Manifest m = Boot.macapkManifest();
        if (m == null) return false;
        ComponentName cn = intent.getComponent();
        String cls = cn != null ? cn.getClassName() : SystemServer.serviceForAction(m, intent.getAction());
        if (cls == null) return false;
        if (cls.startsWith(".")) cls = m.packageName + cls;
        if (!m.services.containsKey(cls)) return false;
        return !hostsHere(cls);
    }

    /** ContextImpl.stopService for a service another process hosts. */
    public static boolean stopRemote(Intent intent) {
        Parcel d = Parcel.obtain(), r = Parcel.obtain();
        try {
            d.writeInterfaceToken(SystemServer.DESCRIPTOR);
            d.writeString(sPackage);
            d.writeTypedObject(intent, 0);
            sSystem.transact(SystemServer.TX_STOP, d, r, 0);
            r.readException();
            return r.readInt() != 0;
        } catch (SecurityException e) {
            throw e;   // ContextImpl.stopServiceCommon: "Not allowed to stop service"
        } catch (Throwable t) {
            NativeLog.w(TAG, "remote stop " + intent + " failed: " + t);
            return false;
        } finally { d.recycle(); r.recycle(); }
    }

    /** The installed APK of another package the broker serves, or null. */
    static String apkOf(String pkg) {
        IBinder sys = sSystem;
        if (sys == null || pkg == null || pkg.equals(sPackage)) return null;
        String apk = sKnown.get(pkg);
        if (apk == null) {
            apk = "";
            Parcel d = Parcel.obtain(), r = Parcel.obtain();
            try {
                d.writeInterfaceToken(SystemServer.DESCRIPTOR);
                d.writeString(pkg);
                sys.transact(SystemServer.TX_HAS_PACKAGE, d, r, 0);
                r.readException();
                if (r.readInt() != 0) {
                    String p = r.readString();
                    if (p != null) apk = p;
                }
            } catch (Throwable t) {
                NativeLog.w(TAG, "broker HAS_PACKAGE failed: " + t);
            } finally { d.recycle(); r.recycle(); }
            sKnown.put(pkg, apk);
        }
        return apk.isEmpty() ? null : apk;
    }

    /** authority -> the package another process serves it from ("" = none). */
    private static final Map<String, String> sProviderPkgs = new ConcurrentHashMap<>();

    /** PMS resolveContentProvider's lookup for an authority this app does not
     *  declare: the package the broker knows declaring it, or null (no broker,
     *  nobody declares it, or it is this package). Cached per authority, as
     *  apkOf caches packages. */
    static String providerPackage(String authority) {
        IBinder sys = sSystem;
        if (sys == null || authority == null) return null;
        String pkg = sProviderPkgs.get(authority);
        if (pkg == null) {
            pkg = "";
            Parcel d = Parcel.obtain(), r = Parcel.obtain();
            try {
                d.writeInterfaceToken(SystemServer.DESCRIPTOR);
                d.writeString(authority);
                sys.transact(SystemServer.TX_PROVIDER_PACKAGE, d, r, 0);
                r.readException();
                String p = r.readString();
                if (p != null) pkg = p;
            } catch (Throwable t) {
                NativeLog.w(TAG, "broker PROVIDER_PACKAGE " + authority + " failed: " + t);
                // Not cached: a broker hiccup must not hide the provider for good.
                return null;
            } finally { d.recycle(); r.recycle(); }
            sProviderPkgs.put(authority, pkg);
        }
        return pkg.isEmpty() || pkg.equals(sPackage) ? null : pkg;
    }

    /** A PackageManager whose SELF is `pkg`, built from that package's own
     *  installed APK, for a package another Mac.apk process serves through the
     *  broker -- so getPackageInfo / getApplicationInfo answer with ITS manifest
     *  and ITS real signing certificate, the record PMS holds for an installed
     *  package. Null for a package the broker does not serve. */
    static MacApkPackageManager pmFor(String pkg) {
        String apk = apkOf(pkg);
        if (apk == null) return null;
        return sPms.computeIfAbsent(pkg, k -> {
            try {
                Manifest m = Manifest.parse(new java.io.File(""), apk);
                Map<String, Manifest.ProviderEntry> prov = new java.util.LinkedHashMap<>();
                for (Manifest.ProviderEntry p : m.providers) prov.put(p.name, p);
                MacApkPackageManager pm = new MacApkPackageManager(pkg, apk, null, null,
                        m.applicationMetaData, m.services, prov);
                pm.macapkSetApplicationMetaTypes(m.applicationMetaDataTypes);
                pm.macapkSetVersionInfo(m.minSdk, m.targetSdk, m.versionNameRaw, m.versionCode);
                return pm;
            } catch (Throwable t) {
                NativeLog.w(TAG, "cannot read " + apk + " for " + pkg + ": " + t);
                return null;
            }
        });
    }

    /** ContextImpl.bindService for a package in another process: returns true
     *  (the bind is in progress) and delivers the connection asynchronously. */
    public static boolean bindRemote(Context ctx, Intent intent, int flags,
                                     Executor executor, ServiceConnection conn) {
        return bindRemote(ctx, intent, flags, null, executor, conn);
    }

    /** bindRemote with Context.bindIsolatedService's instance name (null for bindService): another
     *  instance of an isolated service is another process. */
    public static boolean bindRemote(Context ctx, Intent intent, int flags, String instanceName,
                                     Executor executor, ServiceConnection conn) {
        final IBinder sys = link();
        if (sys == null) return false;
        // The synchronous half, as AMS does it: nothing resolves -> false; a
        // non-exported service of another app -> SecurityException. Only then
        // is the bind (which may start the target's process) done async.
        int answer = SystemServer.RESOLVE_NONE;
        Parcel rd = Parcel.obtain(), rr = Parcel.obtain();
        try {
            rd.writeInterfaceToken(SystemServer.DESCRIPTOR);
            rd.writeString(sPackage);
            rd.writeTypedObject(intent, 0);
            sys.transact(SystemServer.TX_RESOLVE, rd, rr, 0);
            rr.readException();
            answer = rr.readInt();
        } catch (RemoteException e) {
            NativeLog.w(TAG, "broker RESOLVE failed: " + e);
            return false;
        } finally { rd.recycle(); rr.recycle(); }
        if (answer == SystemServer.RESOLVE_NONE) return false;
        if (answer == SystemServer.RESOLVE_NOT_EXPORTED || answer == SystemServer.RESOLVE_NO_PERMISSION) {
            // ContextImpl.bindServiceCommon: AMS answered -1 (not exported, or a permission the caller lacks).
            throw new SecurityException("Not allowed to bind to service " + intent);
        }
        final Intent fi = new Intent(intent);
        final Handler main = new Handler(Looper.getMainLooper());
        final Executor deliver = executor != null ? executor : main::post;
        sRemote.put(conn, new Object[] { null, null });
        Thread t = new Thread(() -> {
            ComponentName name = null;
            IBinder service = null;
            boolean ok = false;
            Parcel d = Parcel.obtain(), r = Parcel.obtain();
            try {
                d.writeInterfaceToken(SystemServer.DESCRIPTOR);
                d.writeString(sPackage);
                d.writeTypedObject(fi, 0);
                d.writeString(instanceName);
                sys.transact(SystemServer.TX_BIND, d, r, 0);
                r.readException();
                ok = r.readInt() != 0;
                // The component, also on a failure once it resolved (a broker of before had none).
                if (r.dataAvail() > 0) name = r.readTypedObject(ComponentName.CREATOR);
                if (ok) service = r.readStrongBinder();
            } catch (Throwable e) {
                NativeLog.w(TAG, "remote bind " + fi + " failed: " + e);
            } finally { d.recycle(); r.recycle(); }
            if (!sRemote.containsKey(conn)) return;     // unbound before the answer
            final ComponentName fname = name;
            if (!ok) {
                sRemote.remove(conn);
                NativeLog.w(TAG, "remote bind " + fi + " did not resolve");
                // bindService already answered true, so the client waits for the connection. AMS
                // brings a service down whose process did not start (or that failed to bind) and
                // tells each connection connected(name, null, dead=true): LoadedApk's dispatcher
                // calls onBindingDied, and the client gives up (Play services' clients fail their
                // calls with an error). Without it a GmsClient waited forever, and an app that
                // kept its splash screen until a location or Play services answer drew nothing
                // (#213).
                deliver.execute(() -> {
                    try { conn.onBindingDied(fname != null ? fname : fi.getComponent()); }
                    catch (Throwable ignored) {}
                });
                return;
            }
            if (service == null) {
                deliver.execute(() -> conn.onNullBinding(fname));
                return;
            }
            final IBinder fservice = service;
            IBinder.DeathRecipient dr = () -> {
                if (sRemote.remove(conn) == null) return;
                deliver.execute(() -> {
                    try { conn.onServiceDisconnected(fname); } catch (Throwable ignored) {}
                    try { conn.onBindingDied(fname); } catch (Throwable ignored) {}
                });
            };
            try { fservice.linkToDeath(dr, 0); } catch (RemoteException ignored) {}
            sRemote.put(conn, new Object[] { fservice, dr });
            deliver.execute(() -> conn.onServiceConnected(fname, fservice));
        }, "macapk-remote-bind");
        t.setDaemon(true);
        t.start();
        return true;
    }

    /** Remote providers already acquired, by authority (a null entry = asked,
     *  nobody serves it). */
    private static final Map<String, Object> sRemoteProviders = new ConcurrentHashMap<>();
    private static final Object NONE = new Object();

    /** A provider for `authority` served by another app's process, or null:
     *  AMS getContentProvider through the broker, cached per authority. */
    public static android.content.ContentProvider remoteProvider(String authority) {
        IBinder sys = sSystem;
        if (sys == null || authority == null) return null;
        Object cached = sRemoteProviders.get(authority);
        if (cached == NONE) return null;
        if (cached instanceof RemoteProviders.Proxy) {
            RemoteProviders.Proxy px = (RemoteProviders.Proxy) cached;
            return px;
        }
        IBinder b = null;
        Parcel d = Parcel.obtain(), r = Parcel.obtain();
        try {
            d.writeInterfaceToken(SystemServer.DESCRIPTOR);
            d.writeString(sPackage);
            d.writeString(authority);
            sys.transact(SystemServer.TX_GET_PROVIDER, d, r, 0);
            r.readException();
            b = r.readStrongBinder();
        } catch (SecurityException e) {
            // ContentProviderHelper's denial reaches the caller (ContentResolver throws it), and is
            // not remembered: a URI grant may open the provider later.
            throw e;
        } catch (Throwable t) {
            NativeLog.w(TAG, "broker GET_PROVIDER " + authority + " failed: " + t);
        } finally { d.recycle(); r.recycle(); }
        if (b == null) { sRemoteProviders.put(authority, NONE); return null; }
        RemoteProviders.Proxy px = new RemoteProviders.Proxy(b, authority);
        // The provider's process dying drops the cached proxy; the next use
        // asks the broker again (which restarts it), as AMS does.
        try { b.linkToDeath(() -> sRemoteProviders.remove(authority), 0); } catch (Throwable ignored) {}
        sRemoteProviders.put(authority, px);
        return px;
    }

    /** ContextImpl.startService for another app's service: the synchronous
     *  answer (ComponentName / null / SecurityException) from RESOLVE, then the
     *  start itself in the background (it may start the target's process). */
    public static ComponentName startRemote(Intent intent) {
        final IBinder sys = sSystem;
        int answer = SystemServer.RESOLVE_NONE;
        ComponentName cn = null;
        Parcel rd = Parcel.obtain(), rr = Parcel.obtain();
        try {
            rd.writeInterfaceToken(SystemServer.DESCRIPTOR);
            rd.writeString(sPackage);
            rd.writeTypedObject(intent, 0);
            sys.transact(SystemServer.TX_RESOLVE, rd, rr, 0);
            rr.readException();
            answer = rr.readInt();
            cn = rr.readTypedObject(ComponentName.CREATOR);
            if (answer == SystemServer.RESOLVE_NO_PERMISSION) {
                // ContextImpl.startServiceCommon's message for ActiveServices' "!" answer.
                throw new SecurityException("Not allowed to start service " + intent + " without permission "
                        + rr.readString());
            }
        } catch (RemoteException e) {
            return null;
        } finally { rd.recycle(); rr.recycle(); }
        if (answer == SystemServer.RESOLVE_NONE) return null;
        if (answer == SystemServer.RESOLVE_NOT_EXPORTED) {
            throw new SecurityException("Not allowed to start service " + (cn != null ? cn : intent));
        }
        final Intent fi = new Intent(intent);
        Thread t = new Thread(() -> {
            Parcel d = Parcel.obtain(), r = Parcel.obtain();
            try {
                d.writeInterfaceToken(SystemServer.DESCRIPTOR);
                d.writeString(sPackage);
                d.writeTypedObject(fi, 0);
                sys.transact(SystemServer.TX_START, d, r, 0);
                r.readException();
            } catch (Throwable e) {
                NativeLog.w(TAG, "remote start " + fi + " failed: " + e);
            } finally { d.recycle(); r.recycle(); }
        }, "macapk-remote-start");
        t.setDaemon(true);
        t.start();
        return cn;
    }

    /** sendBroadcast's cross-app half: hand the broadcast to the broker
     *  (oneway), unless it is aimed at this package or the broker is off. */
    public static void forwardBroadcast(Intent intent) { forwardBroadcast(intent, null); }

    /** forwardBroadcast with the sender's required permissions (sendBroadcast's receiverPermission),
     *  which the broker checks against each receiving app. */
    public static void forwardBroadcast(Intent intent, String[] requiredPermissions) {
        IBinder sys = sSystem;
        if (sys == null || intent == null) return;
        String target = intent.getComponent() != null ? intent.getComponent().getPackageName()
                                                      : intent.getPackage();
        // Aimed at THIS package: delivered here already, and only worth the
        // broker when the app has other processes whose receivers (or dynamic
        // registrations) must hear it too.
        if (target != null && target.equals(sPackage) && !hasSiblingProcesses()) return;
        Parcel d = Parcel.obtain();
        try {
            d.writeInterfaceToken(SystemServer.DESCRIPTOR);
            d.writeString(sPackage);
            d.writeTypedObject(intent, 0);
            d.writeString(sProcess);
            d.writeStringArray(requiredPermissions);
            sys.transact(SystemServer.TX_BROADCAST, d, null, IBinder.FLAG_ONEWAY);
        } catch (Throwable t) {
            NativeLog.w(TAG, "broadcast forward failed: " + t);
        } finally { d.recycle(); }
    }

    // ---- permissions the system decides (Win.apk: the broker's BrokerPermissions) -----------

    /** ContentProvider.Transport's check of a caller from another process, asked of the broker:
     *  {BrokerPermissions.OP_*, the denial's tail}. With no broker no other app reaches this process,
     *  and the answer is the provider-wide allow. */
    static Object[] checkProvider(int callingPid, android.net.Uri uri, boolean write) {
        IBinder sys = sSystem;
        if (sys == null) return new Object[] { BrokerPermissions.OP_ALLOWED, null };
        Parcel d = Parcel.obtain(), r = Parcel.obtain();
        try {
            d.writeInterfaceToken(SystemServer.DESCRIPTOR);
            d.writeInt(callingPid);
            d.writeString(uri != null ? uri.toString() : null);
            d.writeInt(write ? 1 : 0);
            sys.transact(SystemServer.TX_CHECK_PROVIDER, d, r, 0);
            r.readException();
            return new Object[] { r.readInt(), r.readString() };
        } catch (Throwable t) {
            // The system cannot answer: refused, as a device fails closed.
            return new Object[] { BrokerPermissions.OP_DENIED, " (the system did not answer: " + t + ")" };
        } finally { d.recycle(); r.recycle(); }
    }

    /** PackageManager.checkPermission(permission, pkg) for another package, the broker's answer:
     *  whether the app that sent a broadcast holds what a receiver here requires. */
    public static boolean senderHolds(String permission, String pkg) {
        IBinder sys = sSystem;
        if (sys == null || permission == null || pkg == null) return false;
        Parcel d = Parcel.obtain(), r = Parcel.obtain();
        try {
            d.writeInterfaceToken(SystemServer.DESCRIPTOR);
            d.writeString(permission);
            d.writeString(pkg);
            sys.transact(SystemServer.TX_CHECK_PERMISSION, d, r, 0);
            r.readException();
            return r.readInt() != 0;
        } catch (Throwable t) {
            NativeLog.w(TAG, "broker CHECK_PERMISSION " + permission + " of " + pkg + " failed: " + t);
            return false;
        } finally { d.recycle(); r.recycle(); }
    }

    /** Context.checkPermission(permission, pid, uid) for another app's process, the broker's answer
     *  for the package that process is: 1 granted, 0 not, -1 no broker (the caller keeps its rule). */
    public static int checkPermissionOfPid(String permission, int pid) {
        IBinder sys = sSystem;
        if (sys == null || permission == null) return -1;
        Parcel d = Parcel.obtain(), r = Parcel.obtain();
        try {
            d.writeInterfaceToken(SystemServer.DESCRIPTOR);
            d.writeString(permission);
            d.writeInt(pid);
            sys.transact(SystemServer.TX_CHECK_PERMISSION_PID, d, r, 0);
            r.readException();
            return r.readInt() != 0 ? 1 : 0;
        } catch (Throwable t) {
            NativeLog.w(TAG, "broker CHECK_PERMISSION_PID " + permission + " of pid " + pid + " failed: " + t);
            return 0;
        } finally { d.recycle(); r.recycle(); }
    }

    /** Context.grantUriPermission(target, uri, mode) to another package; the broker's refusal is a
     *  SecurityException, as UriGrantsManagerService throws it. */
    public static void grantUri(String target, android.net.Uri uri, int mode) {
        IBinder sys = sSystem;
        if (sys == null || target == null || uri == null || target.equals(sPackage)) return;
        Parcel d = Parcel.obtain(), r = Parcel.obtain();
        try {
            d.writeInterfaceToken(SystemServer.DESCRIPTOR);
            d.writeString(target);
            d.writeString(uri.toString());
            d.writeInt(mode);
            sys.transact(SystemServer.TX_GRANT_URI, d, r, 0);
            r.readException();
        } catch (RemoteException e) {
            NativeLog.w(TAG, "broker GRANT_URI " + uri + " failed: " + e);
        } finally { d.recycle(); r.recycle(); }
    }

    /** Context.revokeUriPermission([target,] uri, mode): the grants of a uri of this app's providers. */
    public static void revokeUri(String target, android.net.Uri uri, int mode) {
        IBinder sys = sSystem;
        if (sys == null || uri == null) return;
        Parcel d = Parcel.obtain(), r = Parcel.obtain();
        try {
            d.writeInterfaceToken(SystemServer.DESCRIPTOR);
            d.writeString(target);
            d.writeString(uri.toString());
            d.writeInt(mode);
            sys.transact(SystemServer.TX_REVOKE_URI, d, r, 0);
            r.readException();
        } catch (Throwable t) {
            NativeLog.w(TAG, "broker REVOKE_URI " + uri + " failed: " + t);
        } finally { d.recycle(); r.recycle(); }
    }

    /** Context.checkUriPermission(uri, pid, uid, mode) as the broker answers it: SystemServer.URI_*,
     *  or -1 when there is no broker. */
    public static int checkUri(int pid, android.net.Uri uri, int mode) {
        IBinder sys = sSystem;
        if (sys == null || uri == null) return -1;
        Parcel d = Parcel.obtain(), r = Parcel.obtain();
        try {
            d.writeInterfaceToken(SystemServer.DESCRIPTOR);
            d.writeInt(pid);
            d.writeString(uri.toString());
            d.writeInt(mode);
            sys.transact(SystemServer.TX_CHECK_URI, d, r, 0);
            r.readException();
            return r.readInt();
        } catch (Throwable t) {
            NativeLog.w(TAG, "broker CHECK_URI " + uri + " failed: " + t);
            return SystemServer.URI_DENIED;
        } finally { d.recycle(); r.recycle(); }
    }

    /** unbindService for a remote connection; true when it was one. */
    public static boolean unbindRemote(ServiceConnection conn) {
        Object[] rec = sRemote.remove(conn);
        if (rec == null) return false;
        if (rec[0] != null && rec[1] != null) {
            try { ((IBinder) rec[0]).unlinkToDeath((IBinder.DeathRecipient) rec[1], 0); }
            catch (Throwable ignored) {}
        }
        return true;
    }

    // ---- ContentObserver across processes (AOSP ContentService) ------------
    //
    // On a device ContentResolver.registerContentObserver hands the observer's
    // binder to ContentService in system_server, and notifyChange goes there
    // too, which calls back every matching observer in any process. Here the
    // broker keeps which authorities each process observes; a notifyChange is
    // delivered here first (ContentResolver) and then forwarded, and the broker
    // calls the processes that observe that authority, whose ContentResolver
    // does the exact uri matching. Play services' Gservices provider notifies
    // content://com.google.android.gsf.gservices when a check-in changes the
    // device's settings, and the Play Store drops its cached copy on that.

    private static final java.util.Set<String> sObserved = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** registerContentObserver's cross-process half: tell the broker this
     *  process observes `authority` (once; again after attach). */
    public static void observeRemote(String authority) {
        if (authority == null || authority.isEmpty() || !sObserved.add(authority)) return;
        IBinder sys = sSystem;
        if (sys != null) sendObserve(sys, authority);
    }

    private static void sendObserve(IBinder sys, String authority) {
        Parcel d = Parcel.obtain();
        try {
            d.writeInterfaceToken(SystemServer.DESCRIPTOR);
            d.writeString(sPackage);
            d.writeString(sProcess);
            d.writeString(authority);
            sys.transact(SystemServer.TX_OBSERVE, d, null, IBinder.FLAG_ONEWAY);
        } catch (Throwable t) {
            NativeLog.w(TAG, "observe " + authority + " failed: " + t);
        } finally { d.recycle(); }
    }

    /** notifyChange's cross-process half: the broker tells the other processes
     *  observing the uri's authority (oneway). */
    public static void notifyRemote(android.net.Uri uri) {
        IBinder sys = sSystem;
        if (sys == null || uri == null || uri.getAuthority() == null) return;
        Parcel d = Parcel.obtain();
        try {
            d.writeInterfaceToken(SystemServer.DESCRIPTOR);
            d.writeString(sPackage);
            d.writeString(sProcess);
            d.writeString(uri.toString());
            sys.transact(SystemServer.TX_NOTIFY_CHANGE, d, null, IBinder.FLAG_ONEWAY);
        } catch (Throwable t) {
            NativeLog.w(TAG, "notifyChange forward failed: " + t);
        } finally { d.recycle(); }
    }
}
