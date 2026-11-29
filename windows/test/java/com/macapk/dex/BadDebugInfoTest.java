// BadDebugInfoTest -- a method whose debug_info_off points past the end of the DEX
// (ijiami's in-memory DEX for soundcore: 0x4000000 minus a running count) still
// converts: debug info names lines and locals, and ART never reads it to load or
// run a class, so the class must not be lost over it.
//
//   javac -cp macapk-loader.jar -d out BadDebugInfoTest.java
//   java  -cp "macapk-loader.jar;android-framework.jar;out" com.macapk.dex.BadDebugInfoTest
package com.macapk.dex;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.ZipFile;

public final class BadDebugInfoTest {
    // d8 --debug of: public class Probe { public static int twice(int x) { int y = x * 2; return y; } }
    static final String PROBE_DEX = "ZGV4CjAzNQBRZl/xdAJMZ6t71j3p4WgpwedpbmPATHDMAgAAcAAAAHhWNBIAAAAAAAAAADgCAAALAAAAcAAAAAQAAACcAAAAAgAAAKwAAAAAAAAAAAAAAAMAAADEAAAAAQAAANwAAADQAQAA/AAAAEIBAABKAQAATQEAAFEBAABaAQAAbgEAAHoBAAB9AQAAhAEAAIcBAACKAQAAAQAAAAMAAAAEAAAABgAAAAIAAAAAAAAAPAEAAAYAAAADAAAAAAAAAAEAAQAAAAAAAQAAAAcAAAACAAEAAAAAAAEAAAABAAAAAgAAAAAAAAAFAAAAAAAAACkCAAAAAAAAAgABAAAAAAAsAQAAAwAAANoAAQIPAAAAAQABAAEAAAA2AQAABAAAAHAQAgAAAA4AAwEJDi0DAAoBAAEADgAAAAEAAAAAAAY8aW5pdD4AAUkAAklJAAdMUHJvYmU7ABJMamF2YS9sYW5nL09iamVjdDsAClByb2JlLmphdmEAAVYABXR3aWNlAAF4AAF5AJwBfn5EOHsiYmFja2VuZCI6ImRleCIsImNvbXBpbGF0aW9uLW1vZGUiOiJkZWJ1ZyIsImhhcy1jaGVja3N1bXMiOmZhbHNlLCJtaW4tYXBpIjoyMSwic2hhLTEiOiI3NTBhMjFiNGY0MjgxYjFmNDUzYjY0OWUwYjg0ZjFiYTljMDRmNGZjIiwidmVyc2lvbiI6IjkuMC4zLWRldiJ9AAAAAgAAgYAElAIBCfwBAAwAAAAAAAAAAQAAAAAAAAABAAAACwAAAHAAAAACAAAABAAAAJwAAAADAAAAAgAAAKwAAAAFAAAAAwAAAMQAAAAGAAAAAQAAANwAAAABIAAAAgAAAPwAAAADIAAAAgAAACwBAAABEAAAAQAAADwBAAACIAAACwAAAEIBAAAAIAAAAQAAACkCAAAAEAAAAQAAADgCAAA=";

    static int failures;

    static void check(String name, boolean ok) {
        System.out.println((ok ? "PASS " : "FAIL ") + name);
        if (!ok) failures++;
    }

    public static void main(String[] args) throws Exception {
        byte[] clean = java.util.Base64.getDecoder().decode(PROBE_DEX);
        check("the fixture carries debug info", setDebugInfoOffsets(clean.clone(), -1) > 0);

        byte[] broken = clean.clone();
        int methods = setDebugInfoOffsets(broken, 0x4000000);
        check("every method's debug_info_off now points past the file", methods > 0);

        Path dir = Files.createTempDirectory("bad-debug-info");
        try {
            check("a DEX with its debug info intact converts", converts(clean, dir.resolve("clean.jar")));
            check("a DEX whose debug_info_off is out of range converts", converts(broken, dir.resolve("broken.jar")));
        } finally {
            try (var s = Files.walk(dir)) {
                s.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
        System.out.println(failures == 0 ? "ALL PASSED" : failures + " FAILED");
        if (failures != 0) System.exit(1);
    }

    static boolean converts(byte[] dex, Path jar) throws Exception {
        java.util.Map<String, String> errors = new java.util.HashMap<>();
        int n = Main.run(List.of(dex), jar, errors);
        if (!errors.isEmpty()) System.out.println("  errors: " + errors);
        try (ZipFile z = new ZipFile(jar.toFile())) {
            return n == 1 && errors.isEmpty() && z.getEntry("Probe.class") != null;
        }
    }

    /** Sets every code item's debug_info_off to {@code value} (when value >= 0) and returns how
     *  many code items had a nonzero one. */
    static int setDebugInfoOffsets(byte[] dex, int value) {
        ByteBuffer b = ByteBuffer.wrap(dex).order(ByteOrder.LITTLE_ENDIAN);
        int classDefsSize = b.getInt(96), classDefsOff = b.getInt(100), found = 0;
        for (int c = 0; c < classDefsSize; c++) {
            int classData = b.getInt(classDefsOff + 32 * c + 24);
            if (classData == 0) continue;
            int[] p = {classData};
            int staticFields = uleb(dex, p), instanceFields = uleb(dex, p);
            int direct = uleb(dex, p), virtual = uleb(dex, p);
            for (int i = 0; i < 2 * (staticFields + instanceFields); i++) uleb(dex, p);
            for (int m = 0; m < direct + virtual; m++) {
                uleb(dex, p);
                uleb(dex, p);
                int code = uleb(dex, p);
                if (code == 0) continue;
                if (b.getInt(code + 8) != 0) found++;
                if (value >= 0) b.putInt(code + 8, value);
            }
        }
        return found;
    }

    static int uleb(byte[] d, int[] p) {
        int r = 0, s = 0, x;
        do {
            x = d[p[0]++] & 0xff;
            r |= (x & 0x7f) << s;
            s += 7;
        } while (x >= 0x80);
        return r;
    }
}
