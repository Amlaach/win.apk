// cds.h -- class-data sharing (CDS) for the app's JVM (issue #70).
//
// A start creates a fresh HotSpot, which parses and links every class it
// loads: the JDK's, the framework's (android-framework.jar, macapk-loader.jar,
// bcprov) and the app's. CDS maps classes already parsed and linked from an
// archive instead. Two layers, both on by default:
//
//   The JRE's own archive. The JRE Win.apk ships (windows/scripts/bake_jre.sh)
//   carries Win.apk's java.base and jdk.unsupported patch classes in its
//   modules, and its bin\server\classes.jsa was dumped over them. jvm_options
//   still asks for --patch-module (a JDK without the classes needs it); when
//   the JRE's lib\winapk-baked-patches records the same digest as <lib>'s
//   patch directory, the flag is dropped, because HotSpot turns CDS off
//   whenever a module is patched. A patch rebuilt since the bake keeps its
//   flag: that start runs without CDS, and says so.
//
//   The framework archive: one static archive of the JDK's and the framework's
//   classes, shared by every app, <data>\cds\framework-<graphics>-<key>.jsa: "aosp"
//   (lib\aosp-graphics.jar first on the class path), or "aospres" / "aospviews" with AOSP's
//   resources or views on (cds_util.h, graphics_of), so no one's dump deletes another's;
//   the JVMs with no app (install, --gms, --verify-apk, --system) take the framework an
//   app's run would, and so map its archive. The release
//   ships the class list (lib\winapk-framework.classlist, the classes at least
//   three of the smoke apps load), and the archive is made from it before any app starts, as
//   Android compiles its framework at an update and an app at its install: by Win.apk's
//   installer (`--cds-prepare`, winapk.iss), else by the first app install, beside its own work,
//   which waits for it before it ends while the install window says "Getting Win.apk ready"
//   (cds_dump_at_install, cds_finish_install_dump; an app start meanwhile waits for it). Only when
//   neither made it does an app start without an archive record the classes it loads, and 10 s
//   after its first frame a `winapk-runtime --cds-dump` runs `java -Xshare:dump` over both lists: a
//   second JVM of about 200 MB beside the app (measured on windows-latest: a first start's peak was
//   twice the second's, all of it the dump), which is why it is the last resort. Every later start
//   of every app maps it. `--cds-prepare` builds the one an app's start would map, at once. The
//   dump's JVM has a heap of its own (cds::kDumpHeapOptions), not the app's.
//
//   No dump outlives what started it: it runs in a job of the app's or the install's process that
//   ends it with that process (closing Win.apk ends every process with no window, the launcher's
//   end_background_work, and the user closes an app or Win.apk when they like). A dump cut off is
//   made again by the next install or start, from the start; the working files it and a recording
//   start left (`<stem>.<pid>.classlist`, `.merged.classlist`, `.part`) are deleted by the next dump
//   and when an archive first maps (cds::leftover_pid).
//
// <key> hashes what the archive depends on: the graphics, the JRE (its version, lib\modules,
// its own classes.jsa), the framework jars and the shipped class list (size
// and time: a new Win.apk changes them), and the JVM options that are not per
// launch. A new key dumps a new archive and deletes its graphics' old ones. The app's own
// classes are never archived: HotSpot verifies every class it dumps, and
// dex-converted code often does not verify (docs/research/startup-cds.md).
//
// Safety. Nothing here can stop a start: HotSpot maps an archive only after
// checking its header, the JRE and the class path, and otherwise runs without
// it (-Xshare:auto). A new archive is mapped the first time with
// -XX:+VerifySharedSpaces (a CRC of its content: a damaged file is refused,
// not crashed on); once it mapped whole, framework-<graphics>-<key>.ok marks it. A start
// whose archive did not map logs why, deletes it and counts the failure; after
// two for the same key the archive is not made again for it.
//
// For CI: WINAPK_CDS_DIR moves the framework archive (tests share one between
// data folders), and WINAPK_CDS_RECORD_DIR=<dir> records each start's loaded
// classes to <dir>\<app>.classlist (to make the shipped list). The dump waits
// 10 s after the first frame.

#pragma once

#include <jni.h>

#include <filesystem>
#include <string>
#include <vector>

#include "cds_util.h"

namespace winapk::host {

// Seconds since this process was created.
double startup_seconds();

// Changes `opts` (from jvm_options) for class-data sharing. `app` names the
// app's start ("" for a JVM with no app: install, --gms, --system, which may
// map the archive but record nothing).
void cds_apply(std::vector<std::string>* opts, const std::filesystem::path& jdk, const std::filesystem::path& lib,
               const std::filesystem::path& data, const std::wstring& app);

// After JNI_CreateJavaVM: one line on whether an archive is in use, and the
// bookkeeping of an archive that did or did not map.
void cds_vm_created(JavaVM* vm, JNIEnv* env);

// The first frame: logs the time and the working set, and arms the dump.
void cds_first_frame();

// winapk-runtime --cds-prepare: dumps the framework archive for the options
// cds_apply last saw, now and in this process's wait. 0 when an archive is there.
int cds_prepare();

// An install (--install-only), once cds_apply has seen its options: when this Win.apk has no
// framework archive yet, its dump starts now in a process of its own, at below-normal priority,
// beside the install's own work (the app's code conversion usually takes longer than the dump's
// ~3.5 s), so that no app start owes the dump (a second JVM of 200+ MB beside the app): Android
// compiles before an app's first start rather than during it. An app start that finds no archive
// while that dump runs waits for it (cds_apply, kDumpWaitMs) and maps it. Nothing when the archive
// is there, off, or failed twice.
void cds_dump_at_install();

// The install's own work is done: waits for the dump cds_dump_at_install started, at most 30 s,
// first saying so in a line the launcher's install window shows as "Getting Win.apk ready. This
// happens once." (install_phase). Past that the dump ends with the install.
void cds_finish_install_dump();

// winapk-runtime --cds-dump ...: the background dump (cds.cpp, spawn_dump).
int cds_dump_main(int argc, wchar_t** argv);

}  // namespace winapk::host
