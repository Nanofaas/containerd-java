package io.nanofaas.containerd.internal;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Nanofaas/nanofaas#337: a named image USER runs with the image's own numeric credentials. */
class ImageUsersTest {
    private static final String PASSWD = "root:x:0:0:root:/root:/bin/sh\napp:x:1000:1001::/home/app:/bin/sh\n";
    private static final String GROUP = "root:x:0:\nstaff:x:50:app,other\napp:x:1001:\nextra:x:60:app\n";

    @Test
    void aNamedUserTakesItsUidPrimaryGroupAndSupplementaryGroups() {
        var user = ImageUsers.resolve("app", PASSWD, GROUP);
        assertThat(user).isEqualTo(new ImageUsers.User(1000, 1001, List.of(50L, 60L)));
    }

    @Test
    void anExplicitGroupByNameOrNumberReplacesThePrimaryGroup() {
        assertThat(ImageUsers.resolve("app:staff", PASSWD, GROUP)).isEqualTo(new ImageUsers.User(1000, 50, List.of(50L, 60L)));
        assertThat(ImageUsers.resolve("app:2000", PASSWD, GROUP).gid()).isEqualTo(2000);
        assertThat(ImageUsers.resolve("1234:staff", PASSWD, GROUP)).isEqualTo(new ImageUsers.User(1234, 50, List.of()));
    }

    @Test
    void anUnresolvableNameFailsInsteadOfRunningAsRoot() {
        assertThatThrownBy(() -> ImageUsers.resolve("ghost", PASSWD, GROUP)).hasMessageContaining("ghost");
        assertThatThrownBy(() -> ImageUsers.resolve("app:ghosts", PASSWD, GROUP)).hasMessageContaining("ghosts");
        assertThatThrownBy(() -> ImageUsers.resolve("app", null, null)).hasMessageContaining("/etc/passwd");
    }

    @Test
    void numericUsersNeedNoAccountFiles() {
        assertThat(ImageUsers.isNumeric("1000:1001")).isTrue();
        assertThat(ImageUsers.isNumeric("1000")).isTrue();
        assertThat(ImageUsers.isNumeric("app")).isFalse();
        assertThat(ImageUsers.isNumeric("1000:staff")).isFalse();
    }

    @Test
    void accountFilesComeFromTheTopmostLayerAndRespectWhiteouts() throws Exception {
        byte[] base = layer(Map.of("etc/passwd", "app:x:1:1::/:/bin/sh\n", "etc/group", "app:x:1:\n"));
        byte[] override = layer(Map.of("./etc/passwd", PASSWD));
        var accounts = ImageUsers.accounts(List.of(override, base).stream()
                .map(b -> (java.util.function.Supplier<java.io.InputStream>) () -> new java.io.ByteArrayInputStream(b)).toList());
        assertThat(accounts.passwd()).isEqualTo(PASSWD);
        assertThat(accounts.group()).isEqualTo("app:x:1:\n");

        byte[] removed = layer(Map.of("etc/.wh.group", ""));
        var whitedOut = ImageUsers.accounts(List.of(removed, base).stream()
                .map(b -> (java.util.function.Supplier<java.io.InputStream>) () -> new java.io.ByteArrayInputStream(b)).toList());
        assertThat(whitedOut.passwd()).isEqualTo("app:x:1:1::/:/bin/sh\n");
        assertThat(whitedOut.group()).isNull();

        byte[] opaque = layer(Map.of("etc/.wh..wh..opq", "", "etc/hostname", "x\n"));
        var hidden = ImageUsers.accounts(List.of(opaque, base).stream()
                .map(b -> (java.util.function.Supplier<java.io.InputStream>) () -> new java.io.ByteArrayInputStream(b)).toList());
        assertThat(hidden.passwd()).isNull();
    }

    @Test
    void theResolverReadsAccountsFromTheImagesLayersTopmostFirst() throws Exception {
        String manifest = """
                {"mediaType": "application/vnd.oci.image.manifest.v1+json",
                 "config": {"digest": "sha256:config", "size": 1},
                 "layers": [{"digest": "sha256:base", "size": 1}, {"digest": "sha256:top", "size": 1}]}""";
        try (var fixture = new ContentFixture("sha256:manifest", "application/vnd.oci.image.manifest.v1+json")
                .put("sha256:manifest", manifest)
                .put("sha256:config", "{\"rootfs\": {\"diff_ids\": [\"sha256:d1\", \"sha256:d2\"]}, \"config\": {\"User\": \"app\"}}")
                .put("sha256:base", layer(Map.of("etc/passwd", "app:x:1:1::/:/bin/sh\n", "etc/group", GROUP)))
                .put("sha256:top", layer(Map.of("etc/passwd", PASSWD)))) {
            var resolver = new ImageRootfsResolver(fixture.channel);
            var image = resolver.resolve("img");

            assertThat(resolver.user(image, image.config().user()))
                    .isEqualTo(new ImageUsers.User(1000, 1001, List.of(50L, 60L)));
        }
    }

    /** A gzip-compressed tar of regular files, in insertion order. */
    static byte[] layer(Map<String, String> files) throws Exception {
        var bytes = new ByteArrayOutputStream();
        try (var gzip = new GZIPOutputStream(bytes)) {
            for (var file : new LinkedHashMap<>(files).entrySet()) {
                byte[] data = file.getValue().getBytes(StandardCharsets.UTF_8);
                byte[] header = new byte[512];
                byte[] name = file.getKey().getBytes(StandardCharsets.UTF_8);
                System.arraycopy(name, 0, header, 0, name.length);
                put(header, 100, "0000644");
                put(header, 108, "0000000");
                put(header, 116, "0000000");
                put(header, 124, String.format("%011o", data.length));
                put(header, 136, "00000000000");
                header[156] = '0';
                put(header, 257, "ustar");
                header[262] = 0;
                put(header, 263, "00");
                java.util.Arrays.fill(header, 148, 156, (byte) ' ');
                long sum = 0;
                for (byte b : header) sum += b & 0xff;
                put(header, 148, String.format("%06o", sum));
                header[154] = 0;
                gzip.write(header);
                gzip.write(data);
                gzip.write(new byte[(512 - data.length % 512) % 512]);
            }
            gzip.write(new byte[1024]);
        }
        return bytes.toByteArray();
    }

    private static void put(byte[] header, int offset, String value) {
        byte[] b = value.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(b, 0, header, offset, b.length);
    }
}
