package io.nanofaas.containerd.internal;

import io.nanofaas.containerd.Platform;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The descriptor's media type classifies a manifest; its optional body field may be absent. */
class ImageMediaTypeTest {
    private static final String OCI_MANIFEST = "application/vnd.oci.image.manifest.v1+json";
    private static final String OCI_INDEX = "application/vnd.oci.image.index.v1+json";
    private static final String CONFIG = """
            {"rootfs": {"type": "layers", "diff_ids": ["sha256:d1"]}}""";
    private static final String MANIFEST_WITHOUT_MEDIA_TYPE = """
            {"schemaVersion": 2, "config": {"mediaType": "application/vnd.oci.image.config.v1+json",
             "digest": "sha256:config", "size": 1}, "layers": []}""";

    private static String chainId(ContentFixture fixture) {
        return new ImageRootfsResolver(fixture.channel).resolve("img").chainId();
    }

    @Test
    void aManifestBodyWithoutMediaTypeIsClassifiedByItsDescriptor() throws Exception {
        try (var fixture = new ContentFixture("sha256:manifest", OCI_MANIFEST)
                .put("sha256:manifest", MANIFEST_WITHOUT_MEDIA_TYPE).put("sha256:config", CONFIG)) {
            assertThat(chainId(fixture)).isEqualTo(ChainIds.chainId(List.of("sha256:d1")));
        }
    }

    @Test
    void anIndexAndItsEntryAreClassifiedByTheirDescriptors() throws Exception {
        var host = Platform.host();
        String index = """
                {"schemaVersion": 2, "manifests": [{"mediaType": "%s", "digest": "sha256:manifest", "size": 1,
                 "platform": {"os": "%s", "architecture": "%s"}}]}""".formatted(OCI_MANIFEST, host.os(), host.architecture());
        try (var fixture = new ContentFixture("sha256:index", OCI_INDEX).put("sha256:index", index)
                .put("sha256:manifest", MANIFEST_WITHOUT_MEDIA_TYPE).put("sha256:config", CONFIG)) {
            assertThat(chainId(fixture)).isEqualTo(ChainIds.chainId(List.of("sha256:d1")));
        }
    }

    @Test
    void aDescriptorNamingAnotherDocumentTypeIsStillRefused() throws Exception {
        try (var fixture = new ContentFixture("sha256:manifest", "application/vnd.oci.image.layer.v1.tar")
                .put("sha256:manifest", MANIFEST_WITHOUT_MEDIA_TYPE).put("sha256:config", CONFIG)) {
            assertThatThrownBy(() -> chainId(fixture)).hasMessageContaining("unsupported manifest media type");
        }
    }
}
