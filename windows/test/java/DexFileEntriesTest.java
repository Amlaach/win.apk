// DexFileEntriesTest -- dalvik.system.DexFile.entries() names classes as ART does: binary names
// with dots ("com.example.routes.Probe$$Root"), not slashes. ART's DexFile_getClassNameList
// returns each class_def's descriptor through DescriptorToDot, and ARouter's route scan
// (ClassUtils.getFileNameByPackageName) keeps the names that start with
// "com.alibaba.android.arouter.routes" and Class.forName's them: with slashes it found no route
// and every page an app builds through ARouter was null (soundcore's home: an empty page).
//
//   javac -cp "macapk-loader.jar;android-framework.jar" -d out DexFileEntriesTest.java
//   java  -cp "macapk-loader.jar;android-framework.jar;out" DexFileEntriesTest
import dalvik.system.DexFile;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public final class DexFileEntriesTest {
    // d8 --release --min-api 21 of:
    //   package com.example.routes; public class Probe$$Root { public static String hello() { return "routes"; } }
    //   package com.example; public class Other {}
    static final String DEX = "ZGV4CjAzNQDiiPNk7U+7HPE+PFEY9uY86SBoA1aEv6tUAwAAcAAAAHhWNBIAAAAAAAAAAMwCAAAMAAAAcAAAAAUAAACgAAAAAgAAALQAAAAAAAAAAAAAAAQAAADMAAAAAgAAAOwAAAAoAgAALAEAAHgBAACAAQAAgwEAAJgBAAC6AQAAzgEAAOIBAADuAQAAAAIAAAMCAAAKAgAAEgIAAAIAAAADAAAABAAAAAUAAAAIAAAAAQAAAAMAAAAAAAAACAAAAAQAAAAAAAAAAAABAAAAAAABAAEAAAAAAAEAAAAJAAAAAgABAAAAAAAAAAAAAQAAAAIAAAAAAAAABgAAAAAAAACzAgAAAAAAAAEAAAABAAAAAgAAAAAAAAAHAAAAAAAAAL0CAAAAAAAAAQABAAEAAAB0AQAABAAAAHAQAwAAAA4AAQAAAAAAAAB0AQAAAwAAABoACgARAAAAAQABAAEAAAB0AQAABAAAAHAQAwAAAA4AAgAOAAY8aW5pdD4AAUwAE0xjb20vZXhhbXBsZS9PdGhlcjsAIExjb20vZXhhbXBsZS9yb3V0ZXMvUHJvYmUkJFJvb3Q7ABJMamF2YS9sYW5nL09iamVjdDsAEkxqYXZhL2xhbmcvU3RyaW5nOwAKT3RoZXIuamF2YQAQUHJvYmUkJFJvb3QuamF2YQABVgAFaGVsbG8ABnJvdXRlcwCeAX5+RDh7ImJhY2tlbmQiOiJkZXgiLCJjb21waWxhdGlvbi1tb2RlIjoicmVsZWFzZSIsImhhcy1jaGVja3N1bXMiOmZhbHNlLCJtaW4tYXBpIjoyMSwic2hhLTEiOiI3NTBhMjFiNGY0MjgxYjFmNDUzYjY0OWUwYjg0ZjFiYTljMDRmNGZjIiwidmVyc2lvbiI6IjkuMC4zLWRldiJ9AAAAAQAAgYAErAIAAAIAAYGABNwCAQnEAgALAAAAAAAAAAEAAAAAAAAAAQAAAAwAAABwAAAAAgAAAAUAAACgAAAAAwAAAAIAAAC0AAAABQAAAAQAAADMAAAABgAAAAIAAADsAAAAASAAAAMAAAAsAQAAAyAAAAEAAAB0AQAAAiAAAAwAAAB4AQAAACAAAAIAAACzAgAAABAAAAEAAADMAgAA";

    static int failures;

    static void check(String name, boolean ok) {
        System.out.println((ok ? "PASS " : "FAIL ") + name);
        if (!ok) failures++;
    }

    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory("dexfile-entries");
        Path dex = dir.resolve("classes.dex");
        Files.write(dex, java.util.Base64.getDecoder().decode(DEX));
        // An app's process has a data dir (Boot sets it); the converter keeps its jars under it.
        dalvik.system.VMRuntime.setProcessDataDirectory(dir.toString());
        try {
            DexFile f = new DexFile(dex.toFile());
            List<String> names = Collections.list(f.entries());
            System.out.println("  entries: " + names);
            check("entries() lists both classes", names.size() == 2);
            check("entries() gives dotted binary names, as ART's DescriptorToDot does",
                    names.contains("com.example.routes.Probe$$Root") && names.contains("com.example.Other"));
            check("no entry is in the slash form", names.stream().noneMatch(n -> n.indexOf('/') >= 0));

            // ARouter's ClassUtils.getFileNameByPackageName, as it is written.
            List<String> routes = new ArrayList<>();
            for (String n : names) if (n.startsWith("com.example.routes")) routes.add(n);
            check("a package-prefix scan finds the class in that package", routes.equals(List.of("com.example.routes.Probe$$Root")));

            Class<?> c = routes.isEmpty() ? null : f.loadClass(routes.get(0), DexFileEntriesTest.class.getClassLoader());
            check("loadClass takes the name entries() gave", c != null && c.getName().equals("com.example.routes.Probe$$Root"));
            check("and the class runs", c != null && "routes".equals(c.getMethod("hello").invoke(null)));
            f.close();
        } finally {
            try (var s = Files.walk(dir)) {
                s.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
        System.out.println(failures == 0 ? "ALL PASSED" : failures + " FAILED");
        if (failures != 0) System.exit(1);
    }
}
