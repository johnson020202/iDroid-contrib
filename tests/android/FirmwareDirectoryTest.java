// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

/** Run with app_process. Synthetic central directory; no file data or network. */
public final class FirmwareDirectoryTest {
    private static final Device PHONE = Device.PHONE;

    private static byte[] directory(int... indices) {
        ByteBuffer b = ByteBuffer.allocate(1024).order(ByteOrder.LITTLE_ENDIAN);
        for (int i : indices) {
            byte[] name = PHONE.members[i].getBytes(StandardCharsets.UTF_8);
            int p = b.position();
            b.putInt(p, 0x02014b50);
            b.putShort(p + 10, (short) (i == 0 ? 8 : 0));
            b.putInt(p + 20, -1);
            b.putInt(p + 24, -1);
            b.putShort(p + 28, (short) name.length);
            b.putShort(p + 30, (short) 20);
            b.position(p + 46);
            b.put(name).putShort((short) 1).putShort((short) 16);
            b.putLong(PHONE.fileSizes[i]).putLong(PHONE.sizes[i]);
        }
        return Arrays.copyOf(b.array(), b.position());
    }

    private static void reject(byte[] cd) {
        try {
            FirmwareDownload.members(PHONE, cd);
            throw new AssertionError("accepted incomplete directory");
        } catch (IOException expected) {
            // An invalid archive must not crash the download thread.
        }
    }

    public static void main(String[] args) throws IOException {
        byte[] cd = directory(0, 1, 2);
        List<FirmwareDownload.Member> plan = FirmwareDownload.members(PHONE, cd);
        if (plan.size() != 3 || plan.get(0).size != 51568 || plan.get(2).size != 8388608000L)
            throw new AssertionError("wrong ZIP64 sizes");
        reject(directory(0, 1, 1));  // three entries, no System image
        reject(Arrays.copyOf(cd, 47));  // truncated name
        reject(Arrays.copyOf(cd, cd.length - 1));  // truncated extra field
        int extra = 46 + PHONE.members[0].length();
        cd[extra + 2] = 8;  // no room for the second ZIP64 size
        reject(cd);
        cd[extra + 2] = 17;  // would extend into the next entry
        reject(cd);
        System.out.println("FirmwareDirectoryTest passed");
    }
}
