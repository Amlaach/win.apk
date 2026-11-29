// GattCharacteristicTest -- android.bluetooth.BluetoothGattCharacteristic's value by format type, as AOSP 14
// reads and writes it: little-endian integers, signed ones sign-extended, IEEE 11073 SFLOAT and FLOAT,
// a string to the value's end, and setValue refusing what does not fit. Then BluetoothGattCallback's API 33
// methods reaching the deprecated ones, so the single callback BluetoothGatt delivers (as Android 13+ does)
// reaches an app that overrides either. Plain JVM, the framework jar only (ci.yml, "Run the GATT
// characteristic test").

import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import java.util.UUID;

public class GattCharacteristicTest {
    static int failures;

    static void check(String what, boolean ok, Object got) {
        System.out.println((ok ? "  [PASS] " : "  [FAIL] ") + what + (ok ? "" : " (got " + got + ")"));
        if (!ok) failures++;
    }

    static BluetoothGattCharacteristic with(byte... value) {
        BluetoothGattCharacteristic c = new BluetoothGattCharacteristic(
                UUID.fromString("00002a37-0000-1000-8000-00805f9b34fb"),
                BluetoothGattCharacteristic.PROPERTY_READ, BluetoothGattCharacteristic.PERMISSION_READ);
        c.setValue(value);
        return c;
    }

    public static void main(String[] args) {
        final int U8 = BluetoothGattCharacteristic.FORMAT_UINT8, U16 = BluetoothGattCharacteristic.FORMAT_UINT16;
        final int U32 = BluetoothGattCharacteristic.FORMAT_UINT32, S8 = BluetoothGattCharacteristic.FORMAT_SINT8;
        final int S16 = BluetoothGattCharacteristic.FORMAT_SINT16, S32 = BluetoothGattCharacteristic.FORMAT_SINT32;
        final int SF = BluetoothGattCharacteristic.FORMAT_SFLOAT, F = BluetoothGattCharacteristic.FORMAT_FLOAT;

        System.out.println("getIntValue");
        // A heart rate measurement: flags 0x00, then 72 bpm.
        BluetoothGattCharacteristic hr = with((byte) 0x00, (byte) 72);
        check("uint8 at 1", Integer.valueOf(72).equals(hr.getIntValue(U8, 1)), hr.getIntValue(U8, 1));
        BluetoothGattCharacteristic c = with((byte) 0xFE, (byte) 0xFF, (byte) 0x34, (byte) 0x12);
        check("uint8 0xFE", Integer.valueOf(254).equals(c.getIntValue(U8, 0)), c.getIntValue(U8, 0));
        check("sint8 0xFE", Integer.valueOf(-2).equals(c.getIntValue(S8, 0)), c.getIntValue(S8, 0));
        check("uint16 little-endian", Integer.valueOf(0xFFFE).equals(c.getIntValue(U16, 0)), c.getIntValue(U16, 0));
        check("sint16 0xFFFE", Integer.valueOf(-2).equals(c.getIntValue(S16, 0)), c.getIntValue(S16, 0));
        check("uint16 at 2", Integer.valueOf(0x1234).equals(c.getIntValue(U16, 2)), c.getIntValue(U16, 2));
        check("uint32", Integer.valueOf(0x1234FFFE).equals(c.getIntValue(U32, 0)), c.getIntValue(U32, 0));
        BluetoothGattCharacteristic neg = with((byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF);
        check("sint32 -1", Integer.valueOf(-1).equals(neg.getIntValue(S32, 0)), neg.getIntValue(S32, 0));
        check("past the end", c.getIntValue(U16, 3) == null, c.getIntValue(U16, 3));
        check("a float format", c.getIntValue(SF, 0) == null, c.getIntValue(SF, 0));

        System.out.println("getFloatValue");
        // SFLOAT: a 12-bit mantissa, then a 4-bit exponent in the high nibble of the second byte.
        BluetoothGattCharacteristic temp = with((byte) 0x6D, (byte) 0xF1);  // mantissa 0x16D = 365, exponent -1
        check("sfloat 36.5", Math.abs(temp.getFloatValue(SF, 0) - 36.5f) < 1e-4, temp.getFloatValue(SF, 0));
        BluetoothGattCharacteristic fl = with((byte) 0x6D, (byte) 0x01, (byte) 0x00, (byte) 0xFF);  // 365 * 10^-1
        check("float 36.5", Math.abs(fl.getFloatValue(F, 0) - 36.5f) < 1e-4, fl.getFloatValue(F, 0));
        check("float past the end", fl.getFloatValue(F, 1) == null, fl.getFloatValue(F, 1));
        check("an int format", fl.getFloatValue(U8, 0) == null, fl.getFloatValue(U8, 0));

        System.out.println("setValue");
        BluetoothGattCharacteristic w = with(new byte[4]);
        check("sint16 -2 written", w.setValue(-2, S16, 1), false);
        check("as 0xFE 0xFF at 1", w.getValue()[1] == (byte) 0xFE && w.getValue()[2] == (byte) 0xFF, w.getValue()[1]);
        check("read back", Integer.valueOf(-2).equals(w.getIntValue(S16, 1)), w.getIntValue(S16, 1));
        check("uint32 that does not fit", !w.setValue(1, U32, 1), true);
        check("a float format is not an int", !w.setValue(1, SF, 0), true);
        BluetoothGattCharacteristic none = new BluetoothGattCharacteristic(UUID.randomUUID(), 0, 0);
        check("no value yet: one of the type's size", none.setValue(0x0102, U16, 0) && none.getValue().length == 2,
                none.getValue() == null ? null : none.getValue().length);
        BluetoothGattCharacteristic sf = with(new byte[2]);
        check("sfloat 365e-1 written", sf.setValue(365, -1, SF, 0), false);
        check("sfloat read back", Math.abs(sf.getFloatValue(SF, 0) - 36.5f) < 1e-4, sf.getFloatValue(SF, 0));
        BluetoothGattCharacteristic f4 = with(new byte[4]);
        check("float -365e-1 written", f4.setValue(-365, -1, F, 0), false);
        check("float read back", Math.abs(f4.getFloatValue(F, 0) + 36.5f) < 1e-4, f4.getFloatValue(F, 0));

        System.out.println("getStringValue");
        BluetoothGattCharacteristic s = with("xWin.apk".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        check("from 1 to the end", "Win.apk".equals(s.getStringValue(1)), s.getStringValue(1));
        check("at the end: empty", "".equals(s.getStringValue(8)), s.getStringValue(8));
        check("past the end: null", s.getStringValue(9) == null, s.getStringValue(9));

        System.out.println("the API 33 callbacks reach the deprecated ones");
        final int[] old = new int[2];
        BluetoothGattCallback legacy = new BluetoothGattCallback() {
            @Override public void onCharacteristicRead(BluetoothGatt g, BluetoothGattCharacteristic ch, int st) { old[0]++; }
            @Override public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic ch) { old[1]++; }
        };
        legacy.onCharacteristicRead(null, hr, new byte[] {1}, BluetoothGatt.GATT_SUCCESS);
        legacy.onCharacteristicChanged(null, hr, new byte[] {1});
        check("one read for an app that overrides only the old method", old[0] == 1, old[0]);
        check("one notification likewise", old[1] == 1, old[1]);

        System.out.println(failures == 0 ? "ALL PASSED" : failures + " FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }
}
