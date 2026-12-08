package io.nanofaas.containerd.cni;

import io.libcni.invoke.Exec;
import io.libcni.version.PluginInfo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CniContainerNetworkTest {
    @TempDir
    Path dir;

    /** Answers ADD with a fixed result and records every plugin call's command and stdin. */
    static final class FakeExec implements Exec {
        final List<String> calls = new ArrayList<>();
        String addResult;

        @Override
        public byte[] execPlugin(String pluginPath, byte[] stdinData, Map<String, String> environ) {
            calls.add(environ.get("CNI_COMMAND") + " " + new String(stdinData, StandardCharsets.UTF_8));
            return "ADD".equals(environ.get("CNI_COMMAND")) ? addResult.getBytes(StandardCharsets.UTF_8) : new byte[0];
        }

        @Override
        public String findInPath(String plugin, List<String> paths) {
            return "/fake/" + plugin;
        }

        @Override
        public PluginInfo decode(byte[] jsonBytes) {
            throw new UnsupportedOperationException();
        }
    }

    private CniContainerNetwork network(FakeExec exec) throws Exception {
        Files.createDirectories(dir.resolve("bin"));
        Files.createDirectories(dir.resolve("conf"));
        return CniContainerNetwork.builder().pluginDir(dir.resolve("bin")).configDir(dir.resolve("conf"))
                .cacheDir(dir.resolve("cache")).exec(exec).build();
    }

    private void conflist(String dataDir) throws Exception {
        Files.createDirectories(dir.resolve("conf"));
        Files.writeString(dir.resolve("conf").resolve("10-net.conflist"), """
                {"cniVersion": "1.1.0", "name": "net", "plugins": [
                  {"type": "bridge", "ipam": {"type": "host-local", "dataDir": "%s"}}]}""".formatted(dataDir));
    }

    /** Nanofaas/nanofaas#338: only the replica's own interface gives its address. */
    @Test
    void theSandboxInterfaceAddressIsReportedNotTheHostSideOne() throws Exception {
        var exec = new FakeExec();
        exec.addResult = """
                {"cniVersion": "1.1.0",
                 "interfaces": [{"name": "edge0"}, {"name": "eth0", "sandbox": "/proc/1/ns/net"}],
                 "ips": [{"interface": 0, "address": "192.0.2.1/24"},
                         {"interface": 1, "address": "198.51.100.2/24", "gateway": "198.51.100.1"}]}""";
        conflist("/a");

        var attachment = network(exec).attach("replica-r1", "net", 1);

        assertThat(attachment.addresses()).containsExactly("198.51.100.2/24");
        assertThat(attachment.gateways()).containsExactly("198.51.100.1");
    }

    @Test
    void addressesWithoutAnInterfaceAreKeptWhenNoneNamesTheSandbox() throws Exception {
        var exec = new FakeExec();
        exec.addResult = """
                {"cniVersion": "1.1.0", "ips": [{"address": "10.0.0.2/24"}]}""";
        conflist("/a");

        assertThat(network(exec).attach("replica-r1", "net", 1).addresses()).containsExactly("10.0.0.2/24");
    }

    /** Nanofaas/nanofaas#341: DEL runs with the configuration ADD used, not the one edited since. */
    @Test
    void detachUsesTheConfigurationTheAttachRanWith() throws Exception {
        var exec = new FakeExec();
        exec.addResult = """
                {"cniVersion": "1.1.0", "ips": [{"address": "10.0.0.2/24"}]}""";
        conflist("/leases-a");
        var network = network(exec);
        network.attach("replica-r1", "net", -1);
        conflist("/leases-b");

        network.detach("replica-r1", "net", -1);

        assertThat(exec.calls.getLast()).startsWith("DEL ").contains("/leases-a").doesNotContain("/leases-b");
    }

    @Test
    void anAttachmentWhoseConfigurationIsLostIsReportedAsAnIncompleteRelease() throws Exception {
        var exec = new FakeExec();
        exec.addResult = """
                {"cniVersion": "1.1.0", "ips": [{"address": "10.0.0.2/24"}]}""";
        conflist("/leases-a");
        var network = network(exec);
        network.attach("replica-r1", "net", -1);
        // An entry written before configurations were cached carries only the result.
        try (var entries = Files.list(dir.resolve("cache").resolve("results-v2"))) {
            Path entry = entries.findFirst().orElseThrow();
            var doc = com.google.gson.JsonParser.parseString(Files.readString(entry)).getAsJsonObject();
            doc.remove("config");
            Files.writeString(entry, doc.toString());
        }

        assertThatThrownBy(() -> network.detach("replica-r1", "net", -1))
                .hasMessageContaining("replica-r1");
        assertThat(exec.calls).noneMatch(call -> call.startsWith("DEL "));
    }

    @Test
    void detachWithNothingCachedStillRunsAnIdempotentDel() throws Exception {
        var exec = new FakeExec();
        conflist("/leases-a");

        network(exec).detach("never-attached", "net", -1);

        assertThat(exec.calls).singleElement().satisfies(call -> assertThat(call).startsWith("DEL "));
    }
}
