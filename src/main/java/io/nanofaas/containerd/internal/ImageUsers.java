package io.nanofaas.containerd.internal;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;
import java.util.zip.GZIPInputStream;

/**
 * Resolves an image USER that names an account, the way runc reads it from the container's
 * {@code /etc/passwd} and {@code /etc/group}. The OCI process spec carries numbers only, and the
 * rootfs is not mounted when the spec is built, so the two files are read from the image layers.
 */
final class ImageUsers {
    /** Account files larger than this are refused rather than buffered. */
    static final int MAX_ACCOUNT_BYTES = 1 << 20;

    private ImageUsers() {
    }

    /** Numeric credentials for the OCI {@code process.user}. */
    record User(long uid, long gid, List<Long> additionalGids) {
    }

    /** The image's {@code /etc/passwd} and {@code /etc/group}, each {@code null} when absent. */
    record Accounts(String passwd, String group) {
    }

    /** True when every part of {@code user[:group]} is a number, which needs no account files. */
    static boolean isNumeric(String user) {
        for (String part : user.split(":", 2)) {
            if (!part.trim().matches("\\d+")) return false;
        }
        return true;
    }

    /**
     * Resolves {@code user[:group]}, either part a name or a number. A named user takes its uid and
     * primary group from passwd and, as runc does, every group listing it as a member as an
     * additional group; an explicit group replaces the primary one.
     *
     * @throws IllegalStateException naming what the image lacks
     */
    static User resolve(String spec, String passwd, String group) {
        String[] parts = spec.split(":", 2);
        String userPart = parts[0].trim();
        String groupPart = parts.length > 1 ? parts[1].trim() : null;
        long uid;
        long gid = 0;
        String name = null;
        if (userPart.matches("\\d+")) {
            uid = Long.parseLong(userPart);
        } else {
            String[] entry = find(passwd, userPart, 0, "/etc/passwd", "user");
            name = userPart;
            uid = Long.parseLong(entry[2]);
            gid = Long.parseLong(entry[3]);
        }
        if (groupPart != null) {
            gid = groupPart.matches("\\d+") ? Long.parseLong(groupPart)
                    : Long.parseLong(find(group, groupPart, 0, "/etc/group", "group")[2]);
        }
        List<Long> additional = new ArrayList<>();
        if (name != null && group != null) {
            for (String line : group.lines().toList()) {
                String[] g = line.split(":", -1);
                if (g.length >= 4 && List.of(g[3].split(",")).contains(name)) {
                    long id = Long.parseLong(g[2]);
                    if (!additional.contains(id)) additional.add(id);
                }
            }
        }
        return new User(uid, gid, List.copyOf(additional));
    }

    private static String[] find(String file, String name, int column, String path, String kind) {
        if (file == null) {
            throw new IllegalStateException("image declares " + kind + " \"" + name + "\" but has no " + path);
        }
        for (String line : file.lines().toList()) {
            String[] fields = line.split(":", -1);
            if (fields.length >= 4 && fields[column].equals(name) && fields[2].matches("\\d+")
                    && (!"/etc/passwd".equals(path) || fields[3].matches("\\d+"))) {
                return fields;
            }
        }
        throw new IllegalStateException("image declares " + kind + " \"" + name + "\", which its " + path
                + " does not define");
    }

    /**
     * Reads {@code etc/passwd} and {@code etc/group} from layers given topmost first, the first
     * layer that has or removes a file deciding it: a {@code .wh.} whiteout or an opaque
     * {@code etc} hides the layers below.
     */
    static Accounts accounts(List<Supplier<InputStream>> layersTopDown) {
        String[] found = new String[2];
        boolean[] decided = new boolean[2];
        for (var layer : layersTopDown) {
            if (decided[0] && decided[1]) break;
            boolean[] here = new boolean[2];
            boolean opaque = false;
            try (InputStream in = decompressed(layer.get())) {
                Tar tar = new Tar(in);
                Tar.Entry entry;
                while ((entry = tar.next()) != null) {
                    String path = normalize(entry.name());
                    for (int i = 0; i < 2; i++) {
                        String file = i == 0 ? "etc/passwd" : "etc/group";
                        String whiteout = i == 0 ? "etc/.wh.passwd" : "etc/.wh.group";
                        if (decided[i]) continue;
                        if (path.equals(file)) {
                            if (entry.type() != '0' && entry.type() != 0) {
                                throw new IllegalStateException("image /" + file
                                        + " is not a regular file; use a numeric uid[:gid] user");
                            }
                            found[i] = new String(tar.content(MAX_ACCOUNT_BYTES), StandardCharsets.UTF_8);
                            here[i] = true;
                        } else if (path.equals(whiteout) || path.equals(".wh.etc")) {
                            here[i] = true;
                        }
                    }
                    opaque |= path.equals("etc/.wh..wh..opq");
                }
            } catch (IOException e) {
                throw new UncheckedIOException("cannot read the image's account files", e);
            }
            for (int i = 0; i < 2; i++) {
                if (here[i] || opaque) decided[i] = true;
            }
        }
        return new Accounts(found[0], found[1]);
    }

    private static String normalize(String name) {
        String path = name;
        while (path.startsWith("./") || path.startsWith("/")) path = path.substring(path.startsWith("./") ? 2 : 1);
        return path;
    }

    private static InputStream decompressed(InputStream raw) throws IOException {
        var in = new BufferedInputStream(raw);
        in.mark(4);
        int b0 = in.read();
        int b1 = in.read();
        int b2 = in.read();
        int b3 = in.read();
        in.reset();
        if (b0 == 0x1f && b1 == 0x8b) return new GZIPInputStream(in, 64 * 1024);
        if (b0 == 0x28 && b1 == 0xb5 && b2 == 0x2f && b3 == 0xfd) {
            throw new IllegalStateException("a zstd image layer cannot be read for its accounts;"
                    + " use a numeric uid[:gid] user");
        }
        return in;
    }

    /** The subset of ustar, PAX and GNU long names an image layer uses to name regular files. */
    static final class Tar {
        record Entry(String name, char type, long size) {
        }

        private final InputStream in;
        private long remaining;
        private String nextName;

        Tar(InputStream in) {
            this.in = in;
        }

        Entry next() throws IOException {
            skip(remaining + padding(remaining));
            remaining = 0;
            while (true) {
                byte[] header = in.readNBytes(512);
                if (header.length < 512 || isZero(header)) return null;
                long size = number(header, 124, 12);
                char type = (char) header[156];
                if (type == 'x' || type == 'L') {
                    byte[] data = readLimited(size, MAX_ACCOUNT_BYTES);
                    skip(padding(size));
                    nextName = type == 'L' ? cString(data, 0, data.length) : paxPath(data, nextName);
                    continue;
                }
                if (type == 'g') {
                    skip(size + padding(size));
                    continue;
                }
                String name = nextName != null ? nextName : ustarName(header);
                nextName = null;
                // Links and directories carry no data blocks, whatever their size field says.
                remaining = type == '1' || type == '2' || type == '5' ? 0 : size;
                return new Entry(name, type, size);
            }
        }

        byte[] content(int limit) throws IOException {
            byte[] data = readLimited(remaining, limit);
            skip(padding(remaining));
            remaining = 0;
            return data;
        }

        private byte[] readLimited(long size, int limit) throws IOException {
            if (size > limit) throw new IllegalStateException("image account data exceeds " + limit + " bytes");
            byte[] data = in.readNBytes((int) size);
            if (data.length != size) throw new IOException("truncated image layer");
            return data;
        }

        private void skip(long n) throws IOException {
            long left = n;
            while (left > 0) {
                long skipped = in.skip(left);
                if (skipped <= 0) {
                    if (in.read() < 0) throw new IOException("truncated image layer");
                    skipped = 1;
                }
                left -= skipped;
            }
        }

        private static long padding(long size) {
            return (512 - size % 512) % 512;
        }

        private static boolean isZero(byte[] block) {
            for (byte b : block) if (b != 0) return false;
            return true;
        }

        private static String ustarName(byte[] header) {
            String name = cString(header, 0, 100);
            boolean ustar = new String(header, 257, 5, StandardCharsets.US_ASCII).equals("ustar");
            String prefix = ustar ? cString(header, 345, 155) : "";
            return prefix.isEmpty() ? name : prefix + "/" + name;
        }

        private static String paxPath(byte[] data, String fallback) {
            String path = fallback;
            int at = 0;
            while (at < data.length) {
                int space = indexOf(data, (byte) ' ', at);
                if (space < 0) break;
                int length = Integer.parseInt(new String(data, at, space - at, StandardCharsets.US_ASCII));
                String record = new String(data, space + 1, at + length - space - 2, StandardCharsets.UTF_8);
                if (record.startsWith("path=")) path = record.substring(5);
                at += length;
            }
            return path;
        }

        private static int indexOf(byte[] data, byte value, int from) {
            for (int i = from; i < data.length; i++) if (data[i] == value) return i;
            return -1;
        }

        private static String cString(byte[] data, int offset, int length) {
            int end = offset;
            while (end < offset + length && data[end] != 0) end++;
            return new String(data, offset, end - offset, StandardCharsets.UTF_8);
        }

        private static long number(byte[] header, int offset, int length) {
            if ((header[offset] & 0x80) != 0) {
                long value = header[offset] & 0x7f;
                for (int i = 1; i < length; i++) value = (value << 8) | (header[offset + i] & 0xff);
                return value;
            }
            String text = cString(header, offset, length).trim();
            return text.isEmpty() ? 0 : Long.parseLong(text, 8);
        }
    }
}
