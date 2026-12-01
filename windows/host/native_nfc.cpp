// native_nfc.cpp -- com.macapk.loader.HostNfc on Windows: a contactless card
// reader on the PC (PC/SC: an ACR122U, an OMNIKEY 5x22, any CCID reader with
// a contactless interface) as the device's NFC controller, for
// android.nfc.NfcService (NfcAdapter.enableReaderMode, foreground and manifest
// dispatch, IsoDep.transceive).
//
// Everything is the Windows Smart Card API (winscard): the readers
// (SCardListReaders), a card arriving and leaving (SCardGetStatusChange), the
// connection to it (SCardConnect, T=0 or T=1: a contactless card is presented
// by the reader as T=1), its ATR (SCardStatus) and the APDUs
// (SCardTransmit). What a card IS (NFC-A or NFC-B, the UID) is worked out in
// Java (NfcService) from the ATR and the reader's GET DATA, so it is tested on
// a plain JVM.
//
// Two contexts: one for the poller's blocking SCardGetStatusChange, one for
// the cards' connections and APDUs (behind a mutex), so an app's transceive
// never waits behind a wait for the next card. A context the service lost
// (the Smart Card service stops when the last reader is unplugged) is
// established again on the next call.

#include "host_natives.h"

#include <mutex>
#include <string>
#include <vector>

#include <windows.h>
#include <winscard.h>

namespace winapk::host {

namespace {

std::mutex g_mutex;          // g_wait_ctx / g_io_ctx themselves
std::mutex g_io_mutex;       // connections and APDUs, one at a time
SCARDCONTEXT g_wait_ctx = 0;
SCARDCONTEXT g_io_ctx = 0;

bool lost(LONG rc) {
    return rc == SCARD_E_SERVICE_STOPPED || rc == SCARD_E_NO_SERVICE || rc == SCARD_E_INVALID_HANDLE ||
           rc == static_cast<LONG>(ERROR_INVALID_HANDLE);
}

// Whether the Smart Card service runs, asked without waiting. With the service stopped (it is
// trigger-started when a reader is plugged in, so it is stopped on most PCs without one),
// SCardEstablishContext waits ~5 s before it fails with SCARD_E_NO_SERVICE (measured on a clean
// Windows 11), and every app asked at its start whether there is an NFC reader. The started event
// is the documented way to ask: signaled while the service runs.
bool service_running() {
    HANDLE started = SCardAccessStartedEvent();
    if (!started) return false;
    const bool up = WaitForSingleObject(started, 0) == WAIT_OBJECT_0;
    SCardReleaseStartedEvent();
    return up;
}

// The context in `slot`, established when there is none. 0 when the Smart
// Card service is not running (no reader has been plugged in since boot).
SCARDCONTEXT context(SCARDCONTEXT* slot) {
    std::lock_guard<std::mutex> lock(g_mutex);
    if (*slot) return *slot;
    if (!service_running()) return 0;  // no reader: answered now, not after the service's 5 s timeout
    SCARDCONTEXT c = 0;
    if (SCardEstablishContext(SCARD_SCOPE_USER, nullptr, nullptr, &c) != SCARD_S_SUCCESS) return 0;
    *slot = c;
    return c;
}

void forget(SCARDCONTEXT* slot, SCARDCONTEXT c) {
    std::lock_guard<std::mutex> lock(g_mutex);
    if (*slot == c) {
        SCardReleaseContext(c);
        *slot = 0;
    }
}

std::string utf8(const wchar_t* w) {
    if (!w || !*w) return {};
    const int n = WideCharToMultiByte(CP_UTF8, 0, w, -1, nullptr, 0, nullptr, nullptr);
    if (n <= 1) return {};
    std::string s(static_cast<size_t>(n - 1), '\0');
    WideCharToMultiByte(CP_UTF8, 0, w, -1, &s[0], n, nullptr, nullptr);
    return s;
}

std::wstring wide(JNIEnv* env, jstring s) {
    if (!s) return {};
    const jchar* c = env->GetStringChars(s, nullptr);
    const jsize n = env->GetStringLength(s);
    std::wstring w(reinterpret_cast<const wchar_t*>(c), static_cast<size_t>(n));
    env->ReleaseStringChars(s, c);
    return w;
}

jbyteArray bytes(JNIEnv* env, const BYTE* data, DWORD n) {
    jbyteArray a = env->NewByteArray(static_cast<jsize>(n));
    if (a && n) env->SetByteArrayRegion(a, 0, static_cast<jsize>(n), reinterpret_cast<const jbyte*>(data));
    return a;
}

// The reader names (a multi-string), or nothing.
std::vector<std::wstring> list_readers(SCARDCONTEXT c, LONG* rc) {
    std::vector<std::wstring> out;
    DWORD chars = 0;
    *rc = SCardListReadersW(c, nullptr, nullptr, &chars);
    if (*rc != SCARD_S_SUCCESS || chars == 0) return out;
    std::vector<wchar_t> buffer(chars);
    *rc = SCardListReadersW(c, nullptr, buffer.data(), &chars);
    if (*rc != SCARD_S_SUCCESS) return out;
    for (const wchar_t* p = buffer.data(); *p; p += wcslen(p) + 1) out.emplace_back(p);
    return out;
}

// HostNfc.nativeReaders(): the PC/SC readers, an empty array when there are
// none, null when the Smart Card service cannot be reached.
jobjectArray Nfc_readers(JNIEnv* env, jclass) {
    SCARDCONTEXT c = context(&g_io_ctx);
    if (!c) return nullptr;
    LONG rc = 0;
    std::vector<std::wstring> readers = list_readers(c, &rc);
    if (lost(rc)) {
        forget(&g_io_ctx, c);
        c = context(&g_io_ctx);
        if (!c) return nullptr;
        readers = list_readers(c, &rc);
    }
    jclass string_class = env->FindClass("java/lang/String");
    if (!string_class) return nullptr;
    jobjectArray a = env->NewObjectArray(static_cast<jsize>(readers.size()), string_class, nullptr);
    for (size_t i = 0; a && i < readers.size(); ++i) {
        jstring s = env->NewStringUTF(utf8(readers[i].c_str()).c_str());
        env->SetObjectArrayElement(a, static_cast<jsize>(i), s);
        env->DeleteLocalRef(s);
    }
    env->DeleteLocalRef(string_class);
    return a;
}

// HostNfc.nativeWaitChange(readers, known, timeoutMs): SCardGetStatusChange
// over the readers, each with the state the caller last saw (0: unaware).
// The readers' event states (SCARD_STATE_*, the event count in the high word)
// once one changed or the time ran out; null on an error (a reader gone, the
// service stopped).
jintArray Nfc_waitChange(JNIEnv* env, jclass, jobjectArray jreaders, jintArray jknown, jint timeout_ms) {
    if (!jreaders || !jknown) return nullptr;
    const jsize n = env->GetArrayLength(jreaders);
    if (n == 0 || env->GetArrayLength(jknown) != n) return nullptr;
    SCARDCONTEXT c = context(&g_wait_ctx);
    if (!c) return nullptr;
    std::vector<std::wstring> names(static_cast<size_t>(n));
    std::vector<jint> known(static_cast<size_t>(n));
    env->GetIntArrayRegion(jknown, 0, n, known.data());
    std::vector<SCARD_READERSTATEW> states(static_cast<size_t>(n));
    for (jsize i = 0; i < n; ++i) {
        jstring s = static_cast<jstring>(env->GetObjectArrayElement(jreaders, i));
        names[i] = wide(env, s);
        env->DeleteLocalRef(s);
        states[i] = {};
        states[i].szReader = names[i].c_str();
        states[i].dwCurrentState = static_cast<DWORD>(known[i]);
    }
    const LONG rc = SCardGetStatusChangeW(c, timeout_ms < 0 ? INFINITE : static_cast<DWORD>(timeout_ms),
                                          states.data(), static_cast<DWORD>(n));
    if (rc == SCARD_E_TIMEOUT) {
        jintArray same = env->NewIntArray(n);
        if (same) env->SetIntArrayRegion(same, 0, n, known.data());
        return same;
    }
    if (rc != SCARD_S_SUCCESS) {
        if (lost(rc)) forget(&g_wait_ctx, c);
        return nullptr;
    }
    std::vector<jint> out(static_cast<size_t>(n));
    for (jsize i = 0; i < n; ++i) out[i] = static_cast<jint>(states[i].dwEventState);
    jintArray a = env->NewIntArray(n);
    if (a) env->SetIntArrayRegion(a, 0, n, out.data());
    return a;
}

// HostNfc.nativeCancel(): ends a pending nativeWaitChange.
void Nfc_cancel(JNIEnv*, jclass) {
    std::lock_guard<std::mutex> lock(g_mutex);
    if (g_wait_ctx) SCardCancel(g_wait_ctx);
}

// HostNfc.nativeConnect(reader): {handle, protocol} of a shared connection to
// the card in the reader, null when there is none to connect to.
jlongArray Nfc_connect(JNIEnv* env, jclass, jstring jreader) {
    const std::wstring reader = wide(env, jreader);
    std::lock_guard<std::mutex> io(g_io_mutex);
    SCARDCONTEXT c = context(&g_io_ctx);
    if (!c) return nullptr;
    SCARDHANDLE card = 0;
    DWORD protocol = 0;
    LONG rc = SCardConnectW(c, reader.c_str(), SCARD_SHARE_SHARED, SCARD_PROTOCOL_T0 | SCARD_PROTOCOL_T1, &card,
                            &protocol);
    if (lost(rc)) {
        forget(&g_io_ctx, c);
        c = context(&g_io_ctx);
        if (!c) return nullptr;
        rc = SCardConnectW(c, reader.c_str(), SCARD_SHARE_SHARED, SCARD_PROTOCOL_T0 | SCARD_PROTOCOL_T1, &card,
                           &protocol);
    }
    if (rc != SCARD_S_SUCCESS) return nullptr;
    const jlong out[2] = {static_cast<jlong>(card), static_cast<jlong>(protocol)};
    jlongArray a = env->NewLongArray(2);
    if (a) env->SetLongArrayRegion(a, 0, 2, out);
    return a;
}

// HostNfc.nativeStatus(handle): {state, ...ATR} as SCardStatus gives them --
// the first byte the SCARD_* state (SCARD_SPECIFIC when the card is there and
// ready), the rest the ATR; null when the card is gone or the handle dead.
jbyteArray Nfc_status(JNIEnv* env, jclass, jlong handle) {
    std::lock_guard<std::mutex> io(g_io_mutex);
    DWORD state = 0, protocol = 0, atr_len = 36;
    BYTE atr[36] = {};
    DWORD name_len = 0;
    const LONG rc = SCardStatusW(static_cast<SCARDHANDLE>(handle), nullptr, &name_len, &state, &protocol, atr,
                                 &atr_len);
    if (rc != SCARD_S_SUCCESS) return nullptr;
    std::vector<BYTE> out;
    out.push_back(static_cast<BYTE>(state));
    out.insert(out.end(), atr, atr + atr_len);
    return bytes(env, out.data(), static_cast<DWORD>(out.size()));
}

// HostNfc.nativeTransmit(handle, protocol, apdu): the card's response, its
// status word last; null when the exchange failed (the card left the field, a
// timeout of the reader).
jbyteArray Nfc_transmit(JNIEnv* env, jclass, jlong handle, jint protocol, jbyteArray japdu) {
    if (!japdu) return nullptr;
    const jsize n = env->GetArrayLength(japdu);
    std::vector<BYTE> apdu(static_cast<size_t>(n));
    env->GetByteArrayRegion(japdu, 0, n, reinterpret_cast<jbyte*>(apdu.data()));
    // An extended APDU's response can be 64 KiB; the reader's own limit
    // applies before ours.
    std::vector<BYTE> response(65538);
    DWORD response_len = static_cast<DWORD>(response.size());
    const SCARD_IO_REQUEST* pci = protocol == SCARD_PROTOCOL_T0 ? SCARD_PCI_T0 : SCARD_PCI_T1;
    std::lock_guard<std::mutex> io(g_io_mutex);
    const LONG rc = SCardTransmit(static_cast<SCARDHANDLE>(handle), pci, apdu.data(), static_cast<DWORD>(n),
                                  nullptr, response.data(), &response_len);
    if (rc != SCARD_S_SUCCESS) return nullptr;
    return bytes(env, response.data(), response_len);
}

// HostNfc.nativeDisconnect(handle): leaves the card powered in the field
// (SCARD_LEAVE_CARD), as Android's close() does.
void Nfc_disconnect(JNIEnv*, jclass, jlong handle) {
    std::lock_guard<std::mutex> io(g_io_mutex);
    SCardDisconnect(static_cast<SCARDHANDLE>(handle), SCARD_LEAVE_CARD);
}

constexpr const char* kCls = "com.macapk.loader.HostNfc";

const HostMethod kMethods[] = {
    WINAPK_HOST_NATIVE(kCls, "nativeReaders", "()[Ljava/lang/String;", Nfc_readers),
    WINAPK_HOST_NATIVE(kCls, "nativeWaitChange", "([Ljava/lang/String;[II)[I", Nfc_waitChange),
    WINAPK_HOST_NATIVE(kCls, "nativeCancel", "()V", Nfc_cancel),
    WINAPK_HOST_NATIVE(kCls, "nativeConnect", "(Ljava/lang/String;)[J", Nfc_connect),
    WINAPK_HOST_NATIVE(kCls, "nativeStatus", "(J)[B", Nfc_status),
    WINAPK_HOST_NATIVE(kCls, "nativeTransmit", "(JI[B)[B", Nfc_transmit),
    WINAPK_HOST_NATIVE(kCls, "nativeDisconnect", "(J)V", Nfc_disconnect),
};

}  // namespace

HostMethods native_nfc_methods() { return {kMethods, sizeof(kMethods) / sizeof(kMethods[0])}; }

}  // namespace winapk::host
