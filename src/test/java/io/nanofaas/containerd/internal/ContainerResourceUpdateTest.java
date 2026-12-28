package io.nanofaas.containerd.internal;

import com.google.protobuf.Any;
import com.google.protobuf.Empty;
import com.google.protobuf.Struct;
import com.google.protobuf.UnknownFieldSet;
import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.StreamObserver;
import io.nanofaas.containerd.ContainerNotFoundException;
import io.nanofaas.containerd.ContainerSpec;
import io.nanofaas.containerd.ContainerUsage;
import io.nanofaas.containerd.ContainerdException;
import io.nanofaas.containerd.MemoryUsage;
import io.nanofaas.containerd.ResourceUpdate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** An update changes the running task and the stored spec the next task is created from. */
class ContainerResourceUpdateTest {

    private final List<containerd.services.tasks.v1.UpdateTaskRequest> taskUpdates = new ArrayList<>();
    private final List<containerd.services.containers.v1.UpdateContainerRequest> containerUpdates = new ArrayList<>();
    private Any stored = OciSpecBuilder.buildContainerSpec(ContainerSpec.builder().id("c1").image("alpine:latest")
            .command(List.of("sleep", "300")).cpuSetCpus("0-1").cpuShares(256).cpuQuotaMicros(50_000)
            .cpuPeriodMicros(100_000).memoryLimitBytes(134_217_728).build(), ImageConfig.EMPTY, List.of());
    private containerd.v1.types.Status task = containerd.v1.types.Status.RUNNING;
    private Status taskUpdateFailure;
    private final List<containerd.types.Metric> metrics = new ArrayList<>();
    private io.grpc.Server server;
    private ManagedChannel channel;
    private ContainersServiceImpl containers;

    @BeforeEach
    void startDaemon() throws Exception {
        String name = InProcessServerBuilder.generateName();
        server = InProcessServerBuilder.forName(name).directExecutor()
                .addService(new containerd.services.containers.v1.ContainersGrpc.ContainersImplBase() {
                    @Override
                    public void get(containerd.services.containers.v1.GetContainerRequest request,
                                    StreamObserver<containerd.services.containers.v1.GetContainerResponse> o) {
                        if (!request.getId().equals("c1")) {
                            o.onError(Status.NOT_FOUND.asRuntimeException());
                            return;
                        }
                        o.onNext(containerd.services.containers.v1.GetContainerResponse.newBuilder()
                                .setContainer(containerd.services.containers.v1.Container.newBuilder()
                                        .setId("c1").putLabels("owner", "test").setSpec(stored)).build());
                        o.onCompleted();
                    }

                    @Override
                    public void update(containerd.services.containers.v1.UpdateContainerRequest request,
                                       StreamObserver<containerd.services.containers.v1.UpdateContainerResponse> o) {
                        containerUpdates.add(request);
                        stored = request.getContainer().getSpec();
                        o.onNext(containerd.services.containers.v1.UpdateContainerResponse.getDefaultInstance());
                        o.onCompleted();
                    }
                })
                .addService(new containerd.services.tasks.v1.TasksGrpc.TasksImplBase() {
                    @Override
                    public void get(containerd.services.tasks.v1.GetRequest request,
                                    StreamObserver<containerd.services.tasks.v1.GetResponse> o) {
                        if (task == null) {
                            o.onError(Status.NOT_FOUND.asRuntimeException());
                            return;
                        }
                        o.onNext(containerd.services.tasks.v1.GetResponse.newBuilder()
                                .setProcess(containerd.v1.types.Process.newBuilder()
                                        .setContainerId("c1").setPid(42).setStatus(task)).build());
                        o.onCompleted();
                    }

                    @Override
                    public void update(containerd.services.tasks.v1.UpdateTaskRequest request,
                                       StreamObserver<Empty> o) {
                        if (taskUpdateFailure != null) {
                            o.onError(taskUpdateFailure.asRuntimeException());
                            return;
                        }
                        taskUpdates.add(request);
                        o.onNext(Empty.getDefaultInstance());
                        o.onCompleted();
                    }

                    @Override
                    public void metrics(containerd.services.tasks.v1.MetricsRequest request,
                                        StreamObserver<containerd.services.tasks.v1.MetricsResponse> o) {
                        o.onNext(containerd.services.tasks.v1.MetricsResponse.newBuilder()
                                .addAllMetrics(metrics).build());
                        o.onCompleted();
                    }
                })
                .build().start();
        channel = InProcessChannelBuilder.forName(name).directExecutor().build();
        containers = TestServices.containers(channel);
    }

    @AfterEach
    void stopDaemon() {
        channel.shutdownNow();
        server.shutdownNow();
    }

    @Test
    void aRunningTaskGetsTheNewCpuAndKeepsTheRest() {
        containers.updateCpu("c1", 512, 150_000, 100_000);

        assertThat(taskUpdates).hasSize(1);
        var request = taskUpdates.getFirst();
        assertThat(request.getContainerId()).isEqualTo("c1");
        assertThat(request.getResources().getTypeUrl())
                .isEqualTo("types.containerd.io/opencontainers/runtime-spec/1/LinuxResources");
        assertThat(request.getResources().getValue().toStringUtf8())
                .isEqualTo("{\"cpu\":{\"cpus\":\"0-1\",\"shares\":512,\"quota\":150000,\"period\":100000}}");
    }

    @Test
    void theStoredSpecKeepsTheNewCpuForTheNextTaskAndNothingElseChanges() {
        Struct before = spec();

        containers.updateCpu("c1", 512, 150_000, 100_000);

        assertThat(containerUpdates).hasSize(1);
        assertThat(containerUpdates.getFirst().getUpdateMask().getPathsList()).containsExactly("spec");
        assertThat(stored.getTypeUrl()).isEqualTo(OciSpecBuilder.SPEC_TYPE_URL);
        assertThat(JsonSupport.print(spec())).isEqualTo(JsonSupport.print(before)
                .replace("\"shares\":256,\"quota\":50000", "\"shares\":512,\"quota\":150000"));
    }

    @Test
    void zeroLeavesAValueAsItIs() {
        containers.updateCpu("c1", 0, 200_000, 0);

        assertThat(taskUpdates.getFirst().getResources().getValue().toStringUtf8())
                .isEqualTo("{\"cpu\":{\"cpus\":\"0-1\",\"shares\":256,\"quota\":200000,\"period\":100000}}");
    }

    @Test
    void aContainerCreatedWithoutLimitsCanGetThem() {
        stored = OciSpecBuilder.buildContainerSpec(ContainerSpec.builder().id("c1").image("alpine:latest").build(), ImageConfig.EMPTY, List.of());

        containers.updateCpu("c1", 0, 50_000, 100_000);

        assertThat(JsonSupport.print(spec())).contains("\"resources\":{\"cpu\":{\"quota\":50000,\"period\":100000}}");
    }

    @Test
    void withoutARunningTaskOnlyTheStoredSpecChanges() {
        for (var status : new containerd.v1.types.Status[] {null, containerd.v1.types.Status.STOPPED}) {
            task = status;
            containers.updateCpu("c1", 0, 200_000, 0);
        }

        assertThat(taskUpdates).isEmpty();
        assertThat(containerUpdates).hasSize(2);
        assertThat(JsonSupport.print(spec())).contains("\"quota\":200000");
    }

    /** The next task must not start with a limit the runtime has just refused. */
    @Test
    void aLimitTheRuntimeRefusesIsNotStored() {
        taskUpdateFailure = Status.UNKNOWN.withDescription("write cpu.max: invalid argument");

        assertThatThrownBy(() -> containers.updateCpu("c1", 0, 10, 0))
                .isInstanceOf(ContainerdException.class).hasMessageContaining("invalid argument");

        assertThat(containerUpdates).isEmpty();
    }

    @Test
    void anUnknownContainerAndAValueBelowZeroAreRefused() {
        assertThatThrownBy(() -> containers.updateCpu("missing", 0, 50_000, 0))
                .isInstanceOf(ContainerNotFoundException.class);
        assertThatThrownBy(() -> containers.updateCpu("c1", 0, -1, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> containers.updateCpu("c1", 0, 0, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThat(taskUpdates).isEmpty();
    }

    @Test
    void cpuAndMemoryChangeTogether() {
        Struct before = spec();

        containers.updateResources("c1", new ResourceUpdate(0, 150_000, 0, 536_870_912, 268_435_456));

        assertThat(taskUpdates).hasSize(1);
        assertThat(taskUpdates.getFirst().getResources().getValue().toStringUtf8())
                .isEqualTo("{\"cpu\":{\"cpus\":\"0-1\",\"shares\":256,\"quota\":150000,\"period\":100000},"
                        + "\"memory\":{\"limit\":536870912,\"reservation\":268435456}}");
        assertThat(JsonSupport.print(spec())).isEqualTo(JsonSupport.print(before)
                .replace("\"quota\":50000", "\"quota\":150000")
                .replace("\"memory\":{\"limit\":134217728}", "\"memory\":{\"limit\":536870912,\"reservation\":268435456}"));
    }

    @Test
    void aMemoryChangeDoesNotMentionTheCpu() {
        containers.updateResources("c1", new ResourceUpdate(0, 0, 0, 67_108_864, 0));

        assertThat(taskUpdates.getFirst().getResources().getValue().toStringUtf8())
                .isEqualTo("{\"memory\":{\"limit\":67108864}}");
        assertThat(JsonSupport.print(spec())).contains("\"quota\":50000", "\"limit\":67108864");
    }

    @Test
    void anUpdateNeedsAPositiveValueAndNoNegativeOne() {
        assertThatThrownBy(() -> new ResourceUpdate(0, 0, 0, 0, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ResourceUpdate(1, 0, 0, -1, 0)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void memoryUsageIsWhatTheContainersCgroupHolds() {
        metrics.add(metric("other", "io.containerd.cgroups.v2.Metrics", 7, 8));
        metrics.add(metric("c1", "io.containerd.cgroups.v2.Metrics", 115_343_360, 268_435_456));

        assertThat(containers.memoryUsage("c1")).isEqualTo(new MemoryUsage(115_343_360, 268_435_456));
    }

    @Test
    void aContainerWithoutAMemoryLimitHasTheHighestOne() {
        // containerd reports "max" as the highest unsigned value.
        metrics.add(metric("c1", "io.containerd.cgroups.v2.Metrics", 115_343_360, -1));

        assertThat(containers.memoryUsage("c1")).isEqualTo(new MemoryUsage(115_343_360, Long.MAX_VALUE));
    }

    /** A caller compares the use with a limit: an unknown one must not read as none. */
    @Test
    void anUnknownMemoryUseIsAnError() {
        assertThatThrownBy(() -> containers.memoryUsage("c1")).isInstanceOf(ContainerdException.class);

        metrics.add(metric("c1", "io.containerd.cgroups.v1.Metrics", 115_343_360, 268_435_456));
        assertThatThrownBy(() -> containers.memoryUsage("c1")).isInstanceOf(ContainerdException.class);

        metrics.set(0, metric("c1", "io.containerd.cgroups.v2.Metrics", null, 268_435_456));
        assertThatThrownBy(() -> containers.memoryUsage("c1")).isInstanceOf(ContainerdException.class);
    }

    @Test
    void usageIsWhatTheContainersCgroupHasCounted() {
        metrics.add(measured("other", "io.containerd.cgroups.v2.Metrics", 1L, 2L, 3L));
        metrics.add(measured("c1", "io.containerd.cgroups.v2.Metrics", 270_801L, 120_909_824L, 64_839_680L));

        assertThat(containers.usage("c1")).isEqualTo(new ContainerUsage(Instant.ofEpochSecond(1_798_441_912L, 298_000_000),
                Duration.ofNanos(270_801_000), 120_909_824, 64_839_680));
    }

    /** Protobuf leaves out a zero, which is what a container that read no file has. */
    @Test
    void aContainerWithoutFileCacheHasNone() {
        metrics.add(measured("c1", "io.containerd.cgroups.v2.Metrics", 1_000L, 4_096L, null));

        assertThat(containers.usage("c1").inactiveFileBytes()).isZero();
    }

    @Test
    void anUnknownUsageIsAnError() {
        assertThatThrownBy(() -> containers.usage("c1")).isInstanceOf(ContainerdException.class);

        metrics.add(measured("c1", "io.containerd.cgroups.v1.Metrics", 1_000L, 4_096L, 0L));
        assertThatThrownBy(() -> containers.usage("c1")).isInstanceOf(ContainerdException.class);

        metrics.set(0, measured("c1", "io.containerd.cgroups.v2.Metrics", null, 4_096L, 0L));
        assertThatThrownBy(() -> containers.usage("c1")).isInstanceOf(ContainerdException.class);

        metrics.set(0, measured("c1", "io.containerd.cgroups.v2.Metrics", 1_000L, null, 0L));
        assertThatThrownBy(() -> containers.usage("c1")).isInstanceOf(ContainerdException.class);
    }

    /** Metrics{cpu = 2: CPUStat{usage_usec = 1}, memory = 4: MemoryStat{inactive_file = 13, usage = 32}}. */
    private static containerd.types.Metric measured(String id, String type, Long cpuMicros, Long memory, Long inactiveFile) {
        var cpu = UnknownFieldSet.newBuilder();
        if (cpuMicros != null) {
            cpu.addField(1, varint(cpuMicros));
        }
        var held = UnknownFieldSet.newBuilder();
        if (inactiveFile != null) {
            held.addField(13, varint(inactiveFile));
        }
        if (memory != null) {
            held.addField(32, varint(memory));
        }
        var data = UnknownFieldSet.newBuilder()
                .addField(2, UnknownFieldSet.Field.newBuilder().addLengthDelimited(cpu.build().toByteString()).build())
                .addField(4, UnknownFieldSet.Field.newBuilder().addLengthDelimited(held.build().toByteString()).build());
        return containerd.types.Metric.newBuilder().setId(id)
                .setTimestamp(com.google.protobuf.Timestamp.newBuilder().setSeconds(1_798_441_912L).setNanos(298_000_000))
                .setData(Any.newBuilder().setTypeUrl(type).setValue(data.build().toByteString())).build();
    }

    private static UnknownFieldSet.Field varint(long value) {
        return UnknownFieldSet.Field.newBuilder().addVarint(value).build();
    }

    /** Metrics{memory = 4: MemoryStat{usage = 32, usage_limit = 33}} of containerd/cgroups, beside a field to skip. */
    private static containerd.types.Metric metric(String id, String type, Integer usage, long limit) {
        var data = UnknownFieldSet.newBuilder().addField(2, UnknownFieldSet.Field.newBuilder().addVarint(1).build());
        if (usage != null) {
            data.addField(4, UnknownFieldSet.Field.newBuilder().addLengthDelimited(UnknownFieldSet.newBuilder()
                    .addField(32, UnknownFieldSet.Field.newBuilder().addVarint(usage).build())
                    .addField(33, UnknownFieldSet.Field.newBuilder().addVarint(limit).build())
                    .build().toByteString()).build());
        }
        return containerd.types.Metric.newBuilder().setId(id)
                .setData(Any.newBuilder().setTypeUrl(type).setValue(data.build().toByteString())).build();
    }

    private Struct spec() {
        return JsonSupport.parse(stored.getValue().toStringUtf8());
    }
}
