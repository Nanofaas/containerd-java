package io.nanofaas.containerd.internal;

import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.StreamObserver;
import io.nanofaas.containerd.ContainerState;
import io.nanofaas.containerd.ExitStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The runc shim reports a task's exit before it has finished copying the task's output into the
 * log file, and drains that copy only when the task is deleted. logs() of a container that has
 * exited must therefore see what the shim had not yet written when the exit was reported.
 */
class ContainerLogsDrainTest {

    private static final Instant EXITED = Instant.ofEpochSecond(1700000100);

    /** Container "c1", logging to {@code log}, whose stopped task still owes the shim's last write. */
    private static final class FakeDaemon implements AutoCloseable {
        final io.grpc.Server server;
        final ManagedChannel channel;
        final Map<String, String> labels = new ConcurrentHashMap<>();
        volatile containerd.v1.types.Process task;

        FakeDaemon(Path log) throws Exception {
            labels.put(ContainersServiceImpl.LOG_LABEL, log.toString());
            task = containerd.v1.types.Process.newBuilder()
                    .setContainerId("c1").setPid(42).setStatus(containerd.v1.types.Status.STOPPED)
                    .setExitStatus(78).setExitedAt(timestamp(EXITED)).build();
            String name = InProcessServerBuilder.generateName();
            this.server = InProcessServerBuilder.forName(name).directExecutor()
                    .addService(new containerd.services.containers.v1.ContainersGrpc.ContainersImplBase() {
                        @Override
                        public void get(containerd.services.containers.v1.GetContainerRequest request,
                                        StreamObserver<containerd.services.containers.v1.GetContainerResponse> o) {
                            o.onNext(containerd.services.containers.v1.GetContainerResponse.newBuilder()
                                    .setContainer(containerd.services.containers.v1.Container.newBuilder()
                                            .setId("c1").setImage("alpine:latest").setSnapshotKey("c1")
                                            .putAllLabels(labels))
                                    .build());
                            o.onCompleted();
                        }

                        @Override
                        public void update(containerd.services.containers.v1.UpdateContainerRequest request,
                                           StreamObserver<containerd.services.containers.v1.UpdateContainerResponse> o) {
                            for (String path : request.getUpdateMask().getPathsList()) {
                                String key = path.substring("labels.".length());
                                String value = request.getContainer().getLabelsMap().get(key);
                                if (value == null) labels.remove(key); else labels.put(key, value);
                            }
                            o.onNext(containerd.services.containers.v1.UpdateContainerResponse.newBuilder()
                                    .setContainer(request.getContainer()).build());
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
                            o.onNext(containerd.services.tasks.v1.GetResponse.newBuilder().setProcess(task).build());
                            o.onCompleted();
                        }

                        @Override
                        public void wait(containerd.services.tasks.v1.WaitRequest request,
                                         StreamObserver<containerd.services.tasks.v1.WaitResponse> o) {
                            if (task == null) {
                                o.onError(Status.NOT_FOUND.asRuntimeException());
                                return;
                            }
                            o.onNext(containerd.services.tasks.v1.WaitResponse.newBuilder()
                                    .setExitStatus(task.getExitStatus()).setExitedAt(task.getExitedAt()).build());
                            o.onCompleted();
                        }

                        @Override
                        public void delete(containerd.services.tasks.v1.DeleteTaskRequest request,
                                           StreamObserver<containerd.services.tasks.v1.DeleteResponse> o) {
                            if (task == null) {
                                o.onError(Status.NOT_FOUND.asRuntimeException());
                                return;
                            }
                            try {
                                // What the shim does on delete: finish copying the output, then let go.
                                Files.writeString(log, "bootstrap check failed\n", StandardOpenOption.APPEND);
                            } catch (java.io.IOException e) {
                                o.onError(e);
                                return;
                            }
                            var deleted = task;
                            task = null;
                            o.onNext(containerd.services.tasks.v1.DeleteResponse.newBuilder().setId("c1")
                                    .setPid(deleted.getPid()).setExitStatus(deleted.getExitStatus())
                                    .setExitedAt(deleted.getExitedAt()).build());
                            o.onCompleted();
                        }
                    })
                    .build().start();
            this.channel = InProcessChannelBuilder.forName(name).directExecutor().build();
        }

        @Override
        public void close() {
            channel.shutdownNow();
            server.shutdownNow();
        }
    }

    private static com.google.protobuf.Timestamp timestamp(Instant instant) {
        return com.google.protobuf.Timestamp.newBuilder().setSeconds(instant.getEpochSecond()).build();
    }

    @Test
    void theLogsOfAnExitedContainerIncludeWhatTheShimWasStillCopying(@TempDir Path dir) throws Exception {
        Path log = Files.writeString(dir.resolve("c1.log"), "starting\n");
        try (var fake = new FakeDaemon(log)) {
            var containers = TestServices.containers(fake.channel);

            assertThat(containers.logs("c1")).isEqualTo("starting\nbootstrap check failed\n");
            // Draining the output must not lose how the container exited.
            var exit = new ExitStatus(78, EXITED);
            assertThat(containers.inspect("c1").state()).isEqualTo(ContainerState.STOPPED);
            assertThat(containers.inspect("c1").exitStatus()).isEqualTo(exit);
            assertThat(containers.wait("c1")).isEqualTo(exit);
            assertThat(containers.logs("c1")).isEqualTo("starting\nbootstrap check failed\n");
        }
    }
}
