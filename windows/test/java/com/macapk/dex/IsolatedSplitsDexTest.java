// IsolatedSplitsDexTest -- which installed splits' DEX com.macapk.dex.Main folds into the app's
// classes.jar. A feature split of an app with android:isolatedSplits="true" (Chrome) has its own
// class loader on a device, so its code stays out of the base's classes.jar; every other split with
// code (a non-isolated app's feature split) is on the base's classpath as before.
//
//   javac -cp macapk-loader.jar -d out IsolatedSplitsDexTest.java
//   java  -cp "macapk-loader.jar;out" com.macapk.dex.IsolatedSplitsDexTest
package com.macapk.dex;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

public final class IsolatedSplitsDexTest {
    static final String ANDROID_NS = "http://schemas.android.com/apk/res/android";
    static int failures;

    static void check(String name, boolean ok) {
        System.out.println((ok ? "PASS " : "FAIL ") + name);
        if (!ok) failures++;
    }

    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory("isolated-splits");
        try {
            // Isolated: base + feature split "chrome" (code) + config split (no code) -> base only.
            Path iso = Files.createDirectories(dir.resolve("iso"));
            apk(iso.resolve("base.apk"), manifest("isolatedSplits", null), "BASE");
            apk(iso.resolve("split_chrome.apk"), manifest("isFeatureSplit", "chrome"), "CHROME");
            apk(iso.resolve("split_config.en.apk"), manifest(null, "config.en"), null);
            check("isolatedSplits: a feature split's DEX stays out of the base's classes.jar",
                    names(Main.readDexes(iso.resolve("base.apk"))).equals(List.of("BASE")));

            // Not isolated: the feature split's code is on the one classpath, after the base's.
            Path flat = Files.createDirectories(dir.resolve("flat"));
            apk(flat.resolve("base.apk"), manifest(null, null), "BASE");
            apk(flat.resolve("split_chrome.apk"), manifest("isFeatureSplit", "chrome"), "CHROME");
            check("no isolatedSplits: a feature split's DEX follows the base's",
                    names(Main.readDexes(flat.resolve("base.apk"))).equals(List.of("BASE", "CHROME")));

            // Isolated, but a split that is not a feature split (no isFeatureSplit) keeps its code.
            Path cfg = Files.createDirectories(dir.resolve("cfg"));
            apk(cfg.resolve("base.apk"), manifest("isolatedSplits", null), "BASE");
            apk(cfg.resolve("split_extra.apk"), manifest(null, "extra"), "EXTRA");
            check("isolatedSplits: a split that is not a feature split still folds in",
                    names(Main.readDexes(cfg.resolve("base.apk"))).equals(List.of("BASE", "EXTRA")));
        } finally {
            try (var s = Files.walk(dir)) {
                s.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
        System.out.println(failures == 0 ? "ALL PASSED" : failures + " FAILED");
        if (failures != 0) System.exit(1);
    }

    static List<String> names(List<byte[]> dexes) {
        List<String> out = new ArrayList<>();
        for (byte[] d : dexes) out.add(new String(d, StandardCharsets.US_ASCII));
        return out;
    }

    /** An APK with the manifest and, when given, a classes.dex holding {@code dex}'s bytes. */
    static void apk(Path to, byte[] manifest, String dex) throws Exception {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("AndroidManifest.xml", manifest);
        if (dex != null) entries.put("classes.dex", dex.getBytes(StandardCharsets.US_ASCII));
        try (ZipOutputStream z = new ZipOutputStream(Files.newOutputStream(to))) {
            for (Map.Entry<String, byte[]> e : entries.entrySet()) {
                z.putNextEntry(new ZipEntry(e.getKey()));
                z.write(e.getValue());
                z.closeEntry();
            }
        }
    }

    /** A binary AndroidManifest.xml: <manifest package="p" [split="s"] [android:flag="true"]>. */
    static byte[] manifest(String trueFlag, String split) {
        List<String> strings = new ArrayList<>();
        java.util.function.Function<String, Integer> idx = t -> {
            int i = strings.indexOf(t);
            if (i < 0) { strings.add(t); i = strings.size() - 1; }
            return i;
        };
        // {ns, name, raw string or -1, type, data}
        List<int[]> attrs = new ArrayList<>();
        attrs.add(new int[] {-1, idx.apply("package"), idx.apply("p"), 0x03, idx.apply("p")});
        if (split != null) attrs.add(new int[] {-1, idx.apply("split"), idx.apply(split), 0x03, idx.apply(split)});
        if (trueFlag != null) attrs.add(new int[] {idx.apply(ANDROID_NS), idx.apply(trueFlag), -1, 0x12, -1});
        int tag = idx.apply("manifest");

        ByteArrayOutputStream data = new ByteArrayOutputStream();
        int[] offsets = new int[strings.size()];
        for (int i = 0; i < strings.size(); i++) {
            offsets[i] = data.size();
            byte[] s = strings.get(i).getBytes(StandardCharsets.UTF_8);
            data.write(strings.get(i).length());
            data.write(s.length);
            data.write(s, 0, s.length);
            data.write(0);
        }
        while (data.size() % 4 != 0) data.write(0);
        int poolHeader = 28, poolSize = poolHeader + 4 * strings.size() + data.size();
        int elemSize = 16 + 20 + 20 * attrs.size(), endSize = 16 + 8;
        int total = 8 + poolSize + elemSize + endSize;
        ByteBuffer b = ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN);
        b.putShort((short) 0x0003).putShort((short) 8).putInt(total);
        b.putShort((short) 0x0001).putShort((short) poolHeader).putInt(poolSize).putInt(strings.size()).putInt(0)
                .putInt(0x100).putInt(poolHeader + 4 * strings.size()).putInt(0);
        for (int o : offsets) b.putInt(o);
        b.put(data.toByteArray());
        b.putShort((short) 0x0102).putShort((short) 16).putInt(elemSize).putInt(1).putInt(-1);
        b.putInt(-1).putInt(tag).putShort((short) 20).putShort((short) 20).putShort((short) attrs.size())
                .putShort((short) 0).putShort((short) 0).putShort((short) 0);
        for (int[] a : attrs)
            b.putInt(a[0]).putInt(a[1]).putInt(a[2]).putShort((short) 8).put((byte) 0).put((byte) a[3]).putInt(a[4]);
        b.putShort((short) 0x0103).putShort((short) 16).putInt(endSize).putInt(1).putInt(-1);
        b.putInt(-1).putInt(tag);
        return b.array();
    }
}
