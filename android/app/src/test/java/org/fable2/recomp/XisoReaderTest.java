package org.fable2.recomp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;

import org.junit.Test;

public class XisoReaderTest {
    private static final int SECTOR = 2048;
    private static final byte[] MAGIC = "MICROSOFT*XBOX*MEDIA".getBytes(StandardCharsets.US_ASCII);

    private Path makeImage(byte[] name, int startSector, int fileSize, boolean malformedName) throws IOException {
        byte[] image = new byte[64 * SECTOR];
        java.util.Arrays.fill(image, (byte) 0xFF);

        ByteBuffer descriptor = ByteBuffer.wrap(image).order(ByteOrder.LITTLE_ENDIAN);
        int descriptorOffset = 32 * SECTOR;
        descriptor.position(descriptorOffset);
        descriptor.put(MAGIC);
        descriptor.putInt(descriptorOffset + 20, 40);
        descriptor.putInt(descriptorOffset + 24, SECTOR);
        descriptor.position(descriptorOffset + 0x7EC);
        descriptor.put(MAGIC);

        int directoryOffset = 40 * SECTOR;
        ByteBuffer directory = ByteBuffer.wrap(image).order(ByteOrder.LITTLE_ENDIAN);
        directory.putShort(directoryOffset, (short) 0xFFFF);
        directory.putShort(directoryOffset + 2, (short) 0xFFFF);
        directory.putInt(directoryOffset + 4, startSector);
        directory.putInt(directoryOffset + 8, fileSize);
        directory.put(directoryOffset + 12, (byte) 0x20);
        directory.put(directoryOffset + 13, (byte) (malformedName ? 0 : name.length));
        if (!malformedName) {
            for (int i = 0; i < name.length; i++) image[directoryOffset + 14 + i] = name[i];
        }
        return Files.write(Files.createTempFile("fabledroid-xiso-", ".iso"), image);
    }

    @Test
    public void leafEntryWithFfffChildPointersIsReadAsAFile() throws Exception {
        Path image = makeImage("default.xex".getBytes(StandardCharsets.US_ASCII), 50, 3, false);
        try (FileChannel channel = FileChannel.open(image, StandardOpenOption.READ)) {
            List<XisoReader.Entry> entries = new XisoReader(channel).list();
            assertEquals(1, entries.size());
            assertEquals("default.xex", entries.get(0).path);
            assertEquals(3L, entries.get(0).size);
            assertTrue(!entries.get(0).directory);
        } finally {
            Files.deleteIfExists(image);
        }
    }

    @Test
    public void invalidEmptyNameIncludesDirectoryOffsetAndRawName() throws Exception {
        Path image = makeImage(new byte[0], 50, 3, true);
        try (FileChannel channel = FileChannel.open(image, StandardOpenOption.READ)) {
            try {
                new XisoReader(channel).list();
                fail("Expected malformed empty filename to be rejected");
            } catch (IOException expected) {
                assertTrue(expected.getMessage().contains("table byte offset 0x0"));
                assertTrue(expected.getMessage().contains("nameLength=0"));
                assertTrue(expected.getMessage().contains("raw=(empty)"));
            }
        } finally {
            Files.deleteIfExists(image);
        }
    }
}
