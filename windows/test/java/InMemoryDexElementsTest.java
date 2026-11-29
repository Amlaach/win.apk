// InMemoryDexElementsTest -- DEX that native code hands to the runtime through
// DexPathList, as an app protector does it on a device (NetEase's libnesec:
// docs/research/packers.md, "Dynamically loaded DEX"):
//
//   * DexPathList.makeInMemoryDexElements(ByteBuffer[], List) gives one element
//     per buffer, each with a DexFile, and no error;
//   * the elements put into a PathClassLoader's pathList.dexElements (an
//     Element[], as AOSP's field is: the JNI lookup names that type) make their
//     classes load through that loader, defined in it;
//   * the buffer is read when a class is first asked for, not when the elements
//     are made: what its owner writes there afterwards (a protector restoring
//     the method bodies it extracted) is what the class gets;
//   * DexFile.getClassNameList(mCookie), ART's native that native code reaches
//     by name, lists the DexFile's classes;
//   * a loader whose list has no such element still answers
//     ClassNotFoundException.
//
// The DEX files are made here: one public class each, extending Object.
// Runs on any JVM:
//
//   javac -cp "<runtime>/lib/android-framework.jar;<runtime>/lib/macapk-loader.jar" -d out windows/test/java/InMemoryDexElementsTest.java
//   java  -cp "<runtime>/lib/android-framework.jar;<runtime>/lib/macapk-loader.jar;out" InMemoryDexElementsTest
//
// Prints ALL PASSED and exits 0 when every check passes.

import dalvik.system.PathClassLoader;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.Adler32;

public final class InMemoryDexElementsTest {
    static int failures = 0;

    static void check(String what, boolean ok, Object detail) {
        System.out.println((ok ? "ok   " : "FAIL ") + what + (detail == null ? "" : ": " + detail));
        if (!ok) failures++;
    }

    /** A DEX 035 file defining one public class {@code descriptor} ("La/b/C;") that extends Object. */
    static byte[] dex(String descriptor) throws Exception {
        String[] strings = {"Ljava/lang/Object;", descriptor};
        Arrays.sort(strings);  // string_ids are sorted; both are ASCII
        int objectIdx = strings[0].equals("Ljava/lang/Object;") ? 0 : 1;
        int classIdx = 1 - objectIdx;

        final int header = 0x70;
        int stringIds = header;                  // 2 x 4
        int typeIds = stringIds + 2 * 4;         // 2 x 4
        int classDefs = typeIds + 2 * 4;         // 1 x 32
        int data = classDefs + 32;
        // string_data_items: uleb128 length, MUTF-8 bytes, 0
        int[] stringOff = new int[2];
        ByteBuffer body = ByteBuffer.allocate(4096).order(ByteOrder.LITTLE_ENDIAN);
        body.position(data);
        for (int i = 0; i < 2; i++) {
            stringOff[i] = body.position();
            byte[] s = strings[i].getBytes(StandardCharsets.US_ASCII);
            body.put((byte) s.length);  // < 128
            body.put(s);
            body.put((byte) 0);
        }
        while (body.position() % 4 != 0) body.put((byte) 0);
        int mapOff = body.position();
        int[][] map = {
            {0x0000, 1, 0}, {0x0001, 2, stringIds}, {0x0002, 2, typeIds}, {0x0006, 1, classDefs},
            {0x2002, 2, stringOff[0]}, {0x1000, 1, mapOff},
        };
        body.putInt(map.length);
        for (int[] m : map) {
            body.putShort((short) m[0]).putShort((short) 0).putInt(m[1]).putInt(m[2]);
        }
        int fileSize = body.position();

        body.position(stringIds);
        body.putInt(stringOff[0]).putInt(stringOff[1]);
        body.putInt(0).putInt(1);  // type_ids: descriptor string indices, in string order
        body.position(classDefs);
        body.putInt(classIdx).putInt(0x0001).putInt(objectIdx).putInt(0).putInt(-1).putInt(0).putInt(0).putInt(0);

        body.position(0);
        body.put("dex\n035\0".getBytes(StandardCharsets.US_ASCII));
        body.position(32);
        body.putInt(fileSize).putInt(header).putInt(0x12345678).putInt(0).putInt(0).putInt(mapOff);
        body.putInt(2).putInt(stringIds).putInt(2).putInt(typeIds);
        body.putInt(0).putInt(0).putInt(0).putInt(0).putInt(0).putInt(0);  // proto, field, method ids
        body.putInt(1).putInt(classDefs).putInt(fileSize - data).putInt(data);

        byte[] out = Arrays.copyOf(body.array(), fileSize);
        byte[] sha = MessageDigest.getInstance("SHA-1").digest(Arrays.copyOfRange(out, 32, fileSize));
        System.arraycopy(sha, 0, out, 12, 20);
        Adler32 adler = new Adler32();
        adler.update(out, 12, fileSize - 12);
        ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN).putInt(8, (int) adler.getValue());
        return out;
    }

    static ByteBuffer direct(byte[] b, int capacity) {
        ByteBuffer d = ByteBuffer.allocateDirect(capacity);
        d.put(b);
        d.flip();
        return d;
    }

    public static void main(String[] args) throws Exception {
        Class<?> pathListClass = Class.forName("dalvik.system.DexPathList");
        Class<?> elementClass = Class.forName("dalvik.system.DexPathList$Element");
        Method make = pathListClass.getDeclaredMethod("makeInMemoryDexElements", ByteBuffer[].class, List.class);
        make.setAccessible(true);

        // Two DEX files of the same size: the second replaces the first in its buffer later.
        byte[] first = dex("Lwinapk/test/Injected;");
        byte[] second = dex("Lwinapk/test/Restored;");
        check("the two DEX files have one size", first.length == second.length, first.length + " " + second.length);

        ByteBuffer a = direct(first, first.length);
        ByteBuffer b = direct(first, first.length);
        List<Object> suppressed = new ArrayList<>();
        Object elements = make.invoke(null, new ByteBuffer[] {a, b}, suppressed);
        check("makeInMemoryDexElements returns Element[]", elements.getClass() == Array.newInstance(elementClass, 0).getClass(),
              elements.getClass().getName());
        check("one element per buffer", Array.getLength(elements) == 2, Array.getLength(elements));
        check("no suppressed exception", suppressed.isEmpty(), suppressed);
        Field dexFileField = elementClass.getDeclaredField("dexFile");
        dexFileField.setAccessible(true);
        Object dexFile = dexFileField.get(Array.get(elements, 0));
        check("the element has a DexFile", dexFile != null, dexFile);

        // The owner rewrites the second buffer before any class is asked for.
        b.duplicate().put(second);

        PathClassLoader loader = new PathClassLoader("", InMemoryDexElementsTest.class.getClassLoader());
        Field pathListField = Class.forName("dalvik.system.BaseDexClassLoader").getDeclaredField("pathList");
        pathListField.setAccessible(true);
        Object pathList = pathListField.get(loader);
        Field dexElementsField = pathListClass.getDeclaredField("dexElements");
        dexElementsField.setAccessible(true);
        check("pathList.dexElements is an Element[]", dexElementsField.getType().getComponentType() == elementClass,
              dexElementsField.getType().getName());

        try {
            loader.loadClass("winapk.test.Injected");
            check("before the elements are added the class is not found", false, null);
        } catch (ClassNotFoundException expected) {
            check("before the elements are added the class is not found", true, null);
        }

        // What the protector does through JNI: old elements + new, written back.
        Object old = dexElementsField.get(pathList);
        int n = Array.getLength(old), m = Array.getLength(elements);
        Object joined = Array.newInstance(elementClass, n + m);
        for (int i = 0; i < m; i++) Array.set(joined, i, Array.get(elements, i));
        for (int i = 0; i < n; i++) Array.set(joined, m + i, Array.get(old, i));
        dexElementsField.set(pathList, joined);

        Class<?> injected = loader.loadClass("winapk.test.Injected");
        check("a class of the added elements loads", injected.getName().equals("winapk.test.Injected"), injected);
        check("it is defined in the loader whose list holds it", injected.getClassLoader() == loader,
              injected.getClassLoader());
        check("it extends Object", injected.getSuperclass() == Object.class, injected.getSuperclass());
        Class<?> restored = loader.loadClass("winapk.test.Restored");
        check("the class written into a buffer after the elements were made loads", restored.getClassLoader() == loader,
              restored);
        check("loadClass again gives the same class", loader.loadClass("winapk.test.Injected") == injected, null);

        Class<?> dexFileClass = Class.forName("dalvik.system.DexFile");
        Field cookieField = dexFileClass.getDeclaredField("mCookie");
        cookieField.setAccessible(true);
        Object cookie = cookieField.get(dexFile);
        check("mCookie is a long[]", cookie instanceof long[], cookie);
        Method names = dexFileClass.getDeclaredMethod("getClassNameList", Object.class);
        names.setAccessible(true);
        List<String> listed = Arrays.asList((String[]) names.invoke(null, cookie));
        check("getClassNameList(mCookie) lists the classes", listed.contains("winapk.test.Injected")
              && listed.contains("winapk.test.Restored"), listed);
        check("getClassNameList of no cookie is empty", ((String[]) names.invoke(null, (Object) null)).length == 0, null);

        try {
            loader.loadClass("winapk.test.Absent");
            check("a class no element has is not found", false, null);
        } catch (ClassNotFoundException expected) {
            check("a class no element has is not found", true, null);
        }

        System.out.println(failures == 0 ? "ALL PASSED" : failures + " FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }
}
