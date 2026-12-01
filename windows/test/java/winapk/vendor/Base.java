// The library class InitLibraryAncestorTest's DEX was built against with a Base() constructor this
// one does not have, as Xiaomi's miuix is built against MIUI's MenuBuilder() and runs on AOSP's
// MenuBuilder(Context). See com.macapk.dex.InitLibraryAncestorTest.
package winapk.vendor;

public class Base {
    public String tag;
    public Base(String t) { tag = t; }
}
