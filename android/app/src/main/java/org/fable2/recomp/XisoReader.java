package org.fable2.recomp;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Reads the Xbox 360 XDVDFS filesystem from a full disc image or a trimmed XISO.
 * Directory child pointers are DWORD offsets relative to the directory table.
 */
final class XisoReader {
    static final int SECTOR = 2048;
    private static final byte[] MAGIC = "MICROSOFT*XBOX*MEDIA".getBytes(StandardCharsets.US_ASCII);
    private static final long[] PARTITIONS = { 0L, 0xFD90000L, 0x2080000L, 0x89D80000L, 0x18300000L };
    private static final int ATTRIBUTE_DIRECTORY = 0x10;
    private static final int MAX_DIRECTORY_BYTES = 64 << 20;
    private static final int MAX_ENTRIES = 1_000_000;

    static final class Entry {
        final String path;
        final long offset, size;
        final boolean directory;

        Entry(String path, long offset, long size, boolean directory) {
            this.path = path;
            this.offset = offset;
            this.size = size;
            this.directory = directory;
        }
    }

    interface Progress { void update(long done, long total, String path); }

    private final FileChannel channel;
    private final long imageSize;
    private final long partition;
    private final long descriptorOffset;
    private final long rootSector, rootSize;

    XisoReader(FileChannel channel) throws IOException {
        this.channel = channel;
        this.imageSize = channel.size();
        long foundPartition = -1;
        long foundDescriptorOffset = -1;
        long foundRootSector = 0;
        long foundRootSize = 0;
        String rejectedDescriptor = null;

        for (long candidate : PARTITIONS) {
            long header;
            try { header = Math.addExact(candidate, 32L * SECTOR); }
            catch (ArithmeticException overflow) { continue; }
            if (!rangeInsideImage(header, SECTOR)) continue;
            ByteBuffer b = read(header, SECTOR);
            boolean match = true;
            for (int i = 0; i < MAGIC.length && match; ++i) match = b.get(i) == MAGIC[i];
            if (!match) continue;
            boolean trailingMagic = true;
            for (int i = 0; i < MAGIC.length && trailingMagic; ++i)
                trailingMagic = b.get(0x7EC + i) == MAGIC[i];
            if (!trailingMagic) {
                rejectedDescriptor = "signature at 0x" + Long.toHexString(header)
                    + " has no matching trailing XDVDFS signature at +0x7EC";
                continue;
            }
            long candidateRootSector = b.getInt(20) & 0xFFFFFFFFL;
            long candidateRootSize = b.getInt(24) & 0xFFFFFFFFL;
            if (candidateRootSize == 0 || (candidateRootSize % SECTOR) != 0
                    || candidateRootSize > MAX_DIRECTORY_BYTES) {
                rejectedDescriptor = "descriptor at 0x" + Long.toHexString(header)
                    + " has implausible root table size " + candidateRootSize;
                continue;
            }
            long candidateRootOffset;
            try { candidateRootOffset = Math.addExact(candidate,
                    Math.multiplyExact(candidateRootSector, (long) SECTOR)); }
            catch (ArithmeticException overflow) {
                rejectedDescriptor = "root sector overflows image offset at descriptor 0x" + Long.toHexString(header);
                continue;
            }
            if (!rangeInsideImage(candidateRootOffset, candidateRootSize)) {
                rejectedDescriptor = "root table is outside image: partition=0x" + Long.toHexString(candidate)
                    + ", rootSector=" + candidateRootSector + ", rootSize=" + candidateRootSize
                    + ", rootOffset=0x" + Long.toHexString(candidateRootOffset);
                continue;
            }
            foundPartition = candidate;
            foundDescriptorOffset = header;
            foundRootSector = candidateRootSector;
            foundRootSize = candidateRootSize;
            break;
        }
        if (foundPartition < 0) throw new IOException("No valid XDVDFS volume descriptor found at known game-partition offsets"
            + (rejectedDescriptor == null ? "" : "; rejected candidate: " + rejectedDescriptor));
        this.partition = foundPartition;
        this.descriptorOffset = foundDescriptorOffset;
        this.rootSector = foundRootSector;
        this.rootSize = foundRootSize;

        if (rootSize != 0) {
            long rootOffset = sectorOffset(rootSector, "root directory");
            requireImageRange(rootOffset, rootSize, "root directory table");
            ByteBuffer rootProbe = read(rootOffset, (int) Math.min(16L, rootSize));
            boolean allZero = true;
            for (int i = 0; i < rootProbe.limit(); ++i) allZero &= rootProbe.get(i) == 0;
            if (allZero) throw new IOException("XDVDFS descriptor found but root directory table is zero-filled: "
                + "partition=0x" + Long.toHexString(partition)
                + ", descriptorOffset=0x" + Long.toHexString(descriptorOffset)
                + ", rootSector=" + rootSector + ", rootSize=" + rootSize
                + ", rootOffset=0x" + Long.toHexString(rootOffset)
                + ". This usually means the selected disc layout/partition base is wrong or the image has an unsupported layout.");
        }
    }

    private boolean rangeInsideImage(long position, long length) {
        return position >= 0 && length >= 0 && position <= imageSize && length <= imageSize - position;
    }

    private void requireImageRange(long position, long length, String what) throws IOException {
        if (!rangeInsideImage(position, length))
            throw new IOException(what + " is outside the image (offset=0x" + Long.toHexString(position)
                + ", size=" + length + ", image=" + imageSize + " bytes)");
    }

    private long sectorOffset(long sector, String what) throws IOException {
        try { return Math.addExact(partition, Math.multiplyExact(sector, (long) SECTOR)); }
        catch (ArithmeticException overflow) { throw new IOException(what + " sector offset overflow: " + sector); }
    }

    private ByteBuffer read(long position, int length) throws IOException {
        if (position < 0 || length < 0) throw new IOException("Invalid image read range");
        requireImageRange(position, length, "Image read");
        ByteBuffer b = ByteBuffer.allocate(length).order(ByteOrder.LITTLE_ENDIAN);
        while (b.hasRemaining()) {
            int n = channel.read(b, position + b.position());
            if (n < 0) throw new IOException("Disc image is truncated at 0x" + Long.toHexString(position + b.position()));
            if (n == 0) throw new IOException("Disc image read made no progress at 0x" + Long.toHexString(position + b.position()));
        }
        b.flip();
        return b;
    }

    /** Every file and directory, parents before children. */
    List<Entry> list() throws IOException {
        List<Entry> out = new ArrayList<>();
        if (rootSize != 0) listDirectory(rootSector, rootSize, "", out, 0);
        return out;
    }

    private static boolean isPadding(ByteBuffer dir, int offset, int left, int right,
                                     long start, long length, int attributes, int nameLength) {
        // XDVDFS table padding is 0xFF bytes. 0xFFFF child pointers alone do
        // NOT mean padding: they are the normal "no child" values on leaf nodes.
        return left == 0xFFFF && right == 0xFFFF && start == 0xFFFFFFFFL
            && length == 0xFFFFFFFFL && attributes == 0xFF && nameLength == 0xFF;
    }

    private void listDirectory(long sector, long size, String prefix, List<Entry> out, int depth) throws IOException {
        if (size == 0) return;
        if (depth > 64 || size > MAX_DIRECTORY_BYTES || size > Integer.MAX_VALUE)
            throw new IOException("Corrupt XDVDFS directory '" + prefix + "' (depth=" + depth + ", size=" + size + ")");
        long directoryOffset = sectorOffset(sector, "directory '" + prefix + "'");
        requireImageRange(directoryOffset, size, "Directory '" + prefix + "'");
        ByteBuffer dir = read(directoryOffset, (int) size);

        // Child pointers are offsets in DWORDs from this table's beginning.
        ArrayList<Integer> pending = new ArrayList<>();
        pending.add(0);
        boolean[] seen = new boolean[(int) (size / 4) + 1];
        List<long[]> subdirectories = new ArrayList<>();
        List<String> subdirectoryNames = new ArrayList<>();

        while (!pending.isEmpty()) {
            int offset = pending.remove(pending.size() - 1) * 4;
            if (offset < 0 || (long) offset + 14 > size)
                throw new IOException("XDVDFS child pointer outside directory '" + prefix
                    + "' (entry byte offset=0x" + Integer.toHexString(offset) + ", table size=" + size + ")");
            int slot = offset / 4;
            if (seen[slot])
                throw new IOException("XDVDFS directory tree cycle/duplicate pointer in '" + prefix
                    + "' at byte offset 0x" + Integer.toHexString(offset));
            seen[slot] = true;

            int left = dir.getShort(offset) & 0xFFFF;
            int right = dir.getShort(offset + 2) & 0xFFFF;
            long start = dir.getInt(offset + 4) & 0xFFFFFFFFL;
            long length = dir.getInt(offset + 8) & 0xFFFFFFFFL;
            int attributes = dir.get(offset + 12) & 0xFF;
            int nameLength = dir.get(offset + 13) & 0xFF;

            if (isPadding(dir, offset, left, right, start, length, attributes, nameLength)) {
                // Remaining bytes in a mastered directory table are 0xFF.
                continue;
            }

            if ((long) offset + 14 + nameLength > size)
                throw new IOException("Truncated XDVDFS filename in directory '" + prefix
                    + "' at table byte offset 0x" + Integer.toHexString(offset)
                    + " (nameLength=" + nameLength + ", tableSize=" + size + ")");

            byte[] nameBytes = new byte[nameLength];
            for (int i = 0; i < nameLength; ++i) nameBytes[i] = dir.get(offset + 14 + i);
            String name = new String(nameBytes, StandardCharsets.ISO_8859_1);
            if (name.isEmpty() || name.indexOf('/') >= 0 || name.indexOf('\\') >= 0 || name.indexOf('\0') >= 0) {
                throw new IOException("Invalid XDVDFS name in directory '" + prefix + "'"
                    + " at table byte offset 0x" + Integer.toHexString(offset)
                    + " (sector=" + sector + ", nameLength=" + nameLength
                    + ", left=0x" + Integer.toHexString(left) + ", right=0x" + Integer.toHexString(right)
                    + ", startSector=" + start + ", dataSize=" + length
                    + ", attributes=0x" + Integer.toHexString(attributes)
                    + ", name='" + printable(name) + "', raw=" + hex(nameBytes) + ")");
            }

            // A few XDVDFS images contain POSIX-style dot records. They are
            // metadata, not paths to extract; still walk their sibling links.
            boolean dotRecord = name.equals(".") || name.equals("..");
            if (!dotRecord) {
                boolean directory = (attributes & ATTRIBUTE_DIRECTORY) != 0;
                long dataOffset = sectorOffset(start, "entry '" + prefix + name + "'");
                if (length != 0) requireImageRange(dataOffset, length, "Entry '" + prefix + name + "'");
                String path = prefix + name;
                out.add(new Entry(path, dataOffset, directory ? 0 : length, directory));
                if (out.size() > MAX_ENTRIES) throw new IOException("XDVDFS contains more than " + MAX_ENTRIES + " entries");
                if (directory && length != 0) {
                    subdirectories.add(new long[] { start, length });
                    subdirectoryNames.add(path + "/");
                }
            }

            if (left != 0 && left != 0xFFFF) {
                long childByte = (long) left * 4;
                if (childByte + 14 > size) throw badChildPointer(prefix, offset, "left", left, size);
                pending.add(left);
            }
            if (right != 0 && right != 0xFFFF) {
                long childByte = (long) right * 4;
                if (childByte + 14 > size) throw badChildPointer(prefix, offset, "right", right, size);
                pending.add(right);
            }
        }

        for (int i = 0; i < subdirectories.size(); ++i) {
            long[] d = subdirectories.get(i);
            listDirectory(d[0], d[1], subdirectoryNames.get(i), out, depth + 1);
        }
    }

    private static IOException badChildPointer(String directory, int entryOffset, String side, int pointer, long size) {
        return new IOException("Invalid XDVDFS " + side + " child pointer in '" + directory
            + "' at entry 0x" + Integer.toHexString(entryOffset) + ": " + pointer
            + " DWORDs points outside table of " + size + " bytes");
    }

    private static String printable(String value) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < value.length(); ++i) {
            char c = value.charAt(i);
            out.append(c >= 32 && c < 127 ? c : String.format("\\u%04X", (int) c));
        }
        return out.toString();
    }

    private static String hex(byte[] bytes) {
        if (bytes.length == 0) return "(empty)";
        StringBuilder out = new StringBuilder();
        for (byte value : bytes) {
            if (out.length() != 0) out.append(' ');
            out.append(String.format("%02X", value & 0xFF));
        }
        return out.toString();
    }

    /** Copies one file to out, reporting bytes as they are written. */
    void extract(Entry entry, File out, byte[] buffer, Runnable perChunk) throws IOException {
        if (entry.directory) throw new IOException("Cannot extract a directory as a file: " + entry.path);
        if (buffer == null || buffer.length == 0) throw new IOException("Invalid extraction buffer");
        requireImageRange(entry.offset, entry.size, "File '" + entry.path + "'");
        try (OutputStream dest = new FileOutputStream(out)) {
            ByteBuffer b = ByteBuffer.wrap(buffer);
            long done = 0;
            while (done < entry.size) {
                b.clear();
                b.limit((int) Math.min(buffer.length, entry.size - done));
                int n = channel.read(b, entry.offset + done);
                if (n < 0) throw new IOException("Disc image is truncated at " + entry.path);
                if (n == 0) throw new IOException("Disc image read made no progress at " + entry.path);
                dest.write(buffer, 0, n);
                done += n;
                if (perChunk != null) perChunk.run();
            }
        }
    }

    /** Desktop test: java XisoReader.java image.iso [list|extract <dir>]. */
    public static void main(String[] args) throws Exception {
        try (FileChannel c = FileChannel.open(new File(args[0]).toPath())) {
            XisoReader r = new XisoReader(c);
            List<Entry> entries = r.list();
            long total = 0;
            for (Entry e : entries) total += e.size;
            System.out.println("partition 0x" + Long.toHexString(r.partition) + ", " + entries.size()
                + " entries, " + (total >> 20) + " MiB");
            if (args.length > 1 && args[1].equals("list")) for (Entry e : entries)
                System.out.println((e.directory ? "d " : "f ") + e.size + " " + e.path);
            if (args.length > 2 && args[1].equals("extract")) {
                byte[] buffer = new byte[1 << 20];
                for (Entry e : entries) {
                    if (e.directory) continue;
                    if (args.length > 3 && !e.path.equals(args[3])) continue;
                    File out = new File(args[2], e.path);
                    File parent = out.getParentFile();
                    if (parent != null) parent.mkdirs();
                    r.extract(e, out, buffer, null);
                }
            }
        }
    }
}
