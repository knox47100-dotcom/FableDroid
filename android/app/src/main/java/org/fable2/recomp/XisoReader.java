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
    private final long sourceOffset;
    private final long partition;
    private final long descriptorOffset;
    private final long rootSector, rootSize;

    private static final class DescriptorCandidate {
        final long partition, descriptorOffset, rootSector, rootSize;
        DescriptorCandidate(long partition, long descriptorOffset, long rootSector, long rootSize) {
            this.partition = partition;
            this.descriptorOffset = descriptorOffset;
            this.rootSector = rootSector;
            this.rootSize = rootSize;
        }
    }

    XisoReader(FileChannel channel) throws IOException {
        this(channel, 0L, channel.size());
    }

    /** Reads a bounded image region inside an Android AssetFileDescriptor. */
    XisoReader(FileChannel channel, long sourceOffset, long imageLength) throws IOException {
        if (sourceOffset < 0 || imageLength <= 0 || sourceOffset > channel.size()
                || imageLength > channel.size() - sourceOffset)
            throw new IOException("Invalid XISO source range (start=" + sourceOffset
                + ", length=" + imageLength + ", channelSize=" + channel.size() + ")");
        this.channel = channel;
        this.sourceOffset = sourceOffset;
        this.imageSize = imageLength;

        DescriptorCandidate selected = null;
        String rejectedDescriptor = null;
        java.util.HashSet<Long> testedHeaders = new java.util.HashSet<>();

        // Prefer the layouts used by common Xbox images, but do not assume
        // XGD2 always starts at 0xFD90000: some mastered dumps vary.
        long[] preferredPartitions = { 0L, 0xFD90000L, 0x2080000L, 0x89D80000L, 0x18300000L };
        for (long base : preferredPartitions) {
            long header;
            try { header = Math.addExact(base, 32L * SECTOR); }
            catch (ArithmeticException overflow) { continue; }
            testedHeaders.add(header);
            DescriptorCandidate candidate = probeDescriptor(header, base);
            if (candidate != null) { selected = candidate; break; }
            if (hasMagicAt(header)) rejectedDescriptor = "descriptor candidate at 0x"
                + Long.toHexString(header) + " did not have a valid root table";
        }

        // Rebuilt XISO images can place the descriptor at byte zero.
        if (selected == null && testedHeaders.add(0L)) {
            selected = probeDescriptor(0L, 0L);
        }

        // Fallback: locate the descriptor at sector boundaries throughout the
        // image. This covers XGD2 dumps whose game-partition offset is variable.
        if (selected == null) {
            final int chunkBytes = 4 * 1024 * 1024;
            long scanOffset = 0;
            while (scanOffset + SECTOR <= imageSize && selected == null) {
                int length = (int) Math.min((long) chunkBytes, imageSize - scanOffset);
                length -= length % SECTOR;
                if (length < SECTOR) break;
                ByteBuffer chunk = read(scanOffset, length);
                for (int local = 0; local + SECTOR <= length; local += SECTOR) {
                    long header = scanOffset + local;
                    if (testedHeaders.contains(header)) continue;
                    if (!matchesMagic(chunk, local)) continue;
                    testedHeaders.add(header);
                    long base = header >= 32L * SECTOR ? header - 32L * SECTOR : 0L;
                    DescriptorCandidate candidate = probeDescriptor(header, base);
                    if (candidate != null) {
                        selected = candidate;
                        break;
                    }
                    rejectedDescriptor = "signature at 0x" + Long.toHexString(header)
                        + " did not lead to a plausible root directory table";
                }
                scanOffset += length;
            }
        }

        if (selected == null) {
            throw new IOException("No usable XDVDFS volume descriptor/root directory found. "
                + "Checked common Xbox layouts and scanned sector-aligned descriptor positions"
                + (rejectedDescriptor == null ? "." : "; last rejected candidate: " + rejectedDescriptor));
        }

        this.partition = selected.partition;
        this.descriptorOffset = selected.descriptorOffset;
        this.rootSector = selected.rootSector;
        this.rootSize = selected.rootSize;
    }

    private boolean matchesMagic(ByteBuffer data, int offset) {
        if (offset < 0 || offset + MAGIC.length > data.limit()) return false;
        for (int i = 0; i < MAGIC.length; ++i)
            if (data.get(offset + i) != MAGIC[i]) return false;
        return true;
    }

    private boolean hasMagicAt(long offset) throws IOException {
        if (!rangeInsideImage(offset, MAGIC.length)) return false;
        return matchesMagic(read(offset, MAGIC.length), 0);
    }

    private DescriptorCandidate probeDescriptor(long header, long base) throws IOException {
        if (!rangeInsideImage(header, SECTOR)) return null;
        ByteBuffer b = read(header, SECTOR);
        if (!matchesMagic(b, 0)) return null;
        for (int i = 0; i < MAGIC.length; ++i)
            if (b.get(0x7EC + i) != MAGIC[i]) return null;

        long candidateRootSector = b.getInt(20) & 0xFFFFFFFFL;
        long candidateRootSize = b.getInt(24) & 0xFFFFFFFFL;
        if (candidateRootSize == 0 || (candidateRootSize % SECTOR) != 0
                || candidateRootSize > MAX_DIRECTORY_BYTES) return null;

        long candidateRootOffset;
        try {
            candidateRootOffset = Math.addExact(base,
                Math.multiplyExact(candidateRootSector, (long) SECTOR));
        } catch (ArithmeticException overflow) { return null; }
        if (!rangeInsideImage(candidateRootOffset, candidateRootSize)
                || candidateRootSize < 14) return null;

        // Do not accept a descriptor merely because its two signatures match.
        // The first root node must look like a real XDVDFS directory entry.
        ByteBuffer root = read(candidateRootOffset, 14);
        boolean allZero = true;
        boolean allFF = true;
        for (int i = 0; i < root.limit(); ++i) {
            allZero &= root.get(i) == 0;
            allFF &= (root.get(i) & 0xFF) == 0xFF;
        }
        if (allZero || allFF) return null;

        int left = root.getShort(0) & 0xFFFF;
        int right = root.getShort(2) & 0xFFFF;
        long startSector = root.getInt(4) & 0xFFFFFFFFL;
        long dataSize = root.getInt(8) & 0xFFFFFFFFL;
        int nameLength = root.get(13) & 0xFF;
        // Keep empty names for the detailed parser diagnostic: this can be a
        // genuinely malformed root node, not necessarily a false descriptor.
        if (nameLength != 0 && 14L + nameLength > candidateRootSize) return null;
        if ((left != 0 && left != 0xFFFF && (long) left * 4 + 14 > candidateRootSize)
                || (right != 0 && right != 0xFFFF && (long) right * 4 + 14 > candidateRootSize))
            return null;

        if (nameLength != 0) {
            ByteBuffer name = read(candidateRootOffset + 14, nameLength);
            for (int i = 0; i < nameLength; ++i) {
                int ch = name.get(i) & 0xFF;
                if (ch < 0x20 || ch == 0x7F || ch == '/' || ch == '\\' || ch == 0)
                    return null;
            }
        }

        // Check that the first entry's data range is plausible too. Directory
        // entries may have zero length; otherwise they must remain in the image.
        if (dataSize != 0) {
            long dataOffset;
            try { dataOffset = Math.addExact(base, Math.multiplyExact(startSector, (long) SECTOR)); }
            catch (ArithmeticException overflow) { return null; }
            if (!rangeInsideImage(dataOffset, dataSize)) return null;
        }
        return new DescriptorCandidate(base, header, candidateRootSector, candidateRootSize);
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
        long absolute = Math.addExact(sourceOffset, position);
        synchronized (channel) {
            channel.position(absolute);
            while (b.hasRemaining()) {
                int n = channel.read(b);
                if (n < 0) throw new IOException("Disc image is truncated at 0x" + Long.toHexString(position + b.position()));
                if (n == 0) throw new IOException("Disc image read made no progress at 0x" + Long.toHexString(position + b.position()));
            }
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
                int n;
                synchronized (channel) {
                    channel.position(Math.addExact(sourceOffset, Math.addExact(entry.offset, done)));
                    n = channel.read(b);
                }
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
