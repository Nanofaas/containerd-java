package io.nanofaas.containerd.internal;

import com.google.protobuf.Any;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.UnknownFieldSet;
import io.grpc.ManagedChannel;
import io.grpc.StatusRuntimeException;
import io.nanofaas.containerd.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/** Task operations the container lifecycle is built on; a task is the running instance of a container. */
final class TasksServiceImpl {

    private static final Logger log = LoggerFactory.getLogger(TasksServiceImpl.class);

    private final containerd.services.tasks.v1.TasksGrpc.TasksBlockingStub stub;
    private final containerd.services.containers.v1.ContainersGrpc.ContainersBlockingStub containers;
    private final SnapshotManager snapshots;
    private final String runtimeBinaryName;
    private final boolean systemdCgroup;

    TasksServiceImpl(ManagedChannel channel, String runtimeBinaryName, boolean systemdCgroup) {
        this.systemdCgroup = systemdCgroup;
        this.stub = containerd.services.tasks.v1.TasksGrpc.newBlockingStub(channel);
        this.containers = containerd.services.containers.v1.ContainersGrpc.newBlockingStub(channel);
        this.snapshots = new SnapshotManager(channel);
        this.runtimeBinaryName = runtimeBinaryName;
    }

    void create(String containerId) {
        containerd.services.containers.v1.Container container;
        try {
            container = containers.get(containerd.services.containers.v1.GetContainerRequest.newBuilder()
                    .setId(containerId).build()).getContainer();
        } catch (StatusRuntimeException e) {
            throw StatusExceptionMapper.map(e, StatusExceptionMapper.ResourceKind.CONTAINER);
        }
        var mounts = snapshots.mounts(container.getSnapshotter(), container.getSnapshotKey());
        log.debug("task create: containerId={} snapshotter={} snapshotKey={}",
                containerId, container.getSnapshotter(), container.getSnapshotKey());

        var request = containerd.services.tasks.v1.CreateTaskRequest.newBuilder()
                .setContainerId(containerId)
                .addAllRootfs(mounts);
        // A task writes nowhere unless told to. The shim understands file:// URIs and creates the
        // file on first write, so nothing has to exist beforehand and nothing has to stay attached
        // reading it, which a FIFO would have required for the life of the container.
        //
        // Both fields get the same URI, which is what ctr --log-uri does. Two different files does
        // not work — containerd writes both streams to stdout's and ignores stderr's — and leaving
        // stderr empty is worse than useless: the runc-v2 shim panics on a nil dereference in
        // copyPipes (process/io.go) and the task fails to start with "ttrpc: closed", which says
        // nothing about the cause.
        String logPath = container.getLabelsMap().get(ContainersServiceImpl.LOG_LABEL);
        if (logPath != null) {
            String uri = "file://" + logPath;
            request.setStdout(uri).setStderr(uri);
        }
        if (runtimeBinaryName != null || systemdCgroup) {
            var options = containerd.runc.v1.Options.newBuilder().setSystemdCgroup(systemdCgroup);
            if (runtimeBinaryName != null) options.setBinaryName(runtimeBinaryName);
            request.setOptions(TypeUrls.pack(options.build()));
        }
        try {
            stub.create(request.build());
        } catch (StatusRuntimeException e) {
            throw StatusExceptionMapper.map(e, StatusExceptionMapper.ResourceKind.TASK);
        }
    }

    int start(String containerId) {
        try {
            return stub.start(containerd.services.tasks.v1.StartRequest.newBuilder()
                    .setContainerId(containerId).build()).getPid();
        } catch (StatusRuntimeException e) {
            throw StatusExceptionMapper.map(e, StatusExceptionMapper.ResourceKind.TASK);
        }
    }

    void kill(String containerId, Signal signal) {
        log.debug("task kill: containerId={} signal={}", containerId, signal);
        try {
            stub.kill(containerd.services.tasks.v1.KillRequest.newBuilder()
                    .setContainerId(containerId)
                    .setSignal(signal.number())
                    .setAll(true)
                    .build());
        } catch (StatusRuntimeException e) {
            throw StatusExceptionMapper.map(e, StatusExceptionMapper.ResourceKind.TASK);
        }
    }

    /** Changes the limits of a running task; {@code resources} holds only what changes. */
    void update(String containerId, Any resources) {
        log.debug("task update: containerId={}", containerId);
        try {
            stub.update(containerd.services.tasks.v1.UpdateTaskRequest.newBuilder()
                    .setContainerId(containerId).setResources(resources).build());
        } catch (StatusRuntimeException e) {
            throw StatusExceptionMapper.map(e, StatusExceptionMapper.ResourceKind.TASK);
        }
    }

    /** The memory the task's cgroup holds, and its limit. */
    MemoryUsage memoryUsage(String containerId) {
        containerd.services.tasks.v1.MetricsResponse response;
        try {
            response = stub.metrics(containerd.services.tasks.v1.MetricsRequest.newBuilder()
                    .addFilters("id==\"" + containerId + "\"").build());
        } catch (StatusRuntimeException e) {
            throw StatusExceptionMapper.map(e, StatusExceptionMapper.ResourceKind.TASK);
        }
        // containerd leaves out a task it cannot measure. The id is checked here too, so that a use
        // never belongs to another container whatever the daemon makes of the filter.
        return response.getMetricsList().stream().filter(metric -> containerId.equals(metric.getId()))
                .map(metric -> memoryUsage(metric.getData())).filter(memory -> memory.usedBytes() > 0).findFirst()
                .orElseThrow(() -> new ContainerdException("containerd reports no memory use for " + containerId));
    }

    /**
     * {@code memory.usage} and {@code memory.usage_limit} of a containerd/cgroups v2 Metrics message, or
     * no use without one. The field numbers are read directly: the message is not part of the containerd
     * API this library vendors.
     */
    private static MemoryUsage memoryUsage(Any metrics) {
        var unknown = new MemoryUsage(0, 0);
        if (!metrics.getTypeUrl().endsWith("io.containerd.cgroups.v2.Metrics")) return unknown;
        try {
            var memory = UnknownFieldSet.parseFrom(metrics.getValue()).getField(4).getLengthDelimitedList();
            if (memory.isEmpty()) return unknown;
            var fields = UnknownFieldSet.parseFrom(memory.getFirst());
            var usage = fields.getField(32).getVarintList();
            var limit = fields.getField(33).getVarintList();
            if (usage.isEmpty() || limit.isEmpty()) return unknown;
            // No limit is the highest unsigned value, which a long reads as -1.
            return new MemoryUsage(usage.getFirst(), limit.getFirst() < 0 ? Long.MAX_VALUE : limit.getFirst());
        } catch (InvalidProtocolBufferException e) {
            throw new ContainerdException("containerd reports metrics that cannot be read", e);
        }
    }

    /**
     * Blocks until the task exits, or until {@code timeout} elapses when it is not null. A timeout
     * surfaces as the raw DEADLINE_EXCEEDED status so callers can tell it from a failure.
     */
    ExitStatus wait(String containerId, java.time.Duration timeout) {
        try {
            var blockingStub = timeout == null
                    ? stub
                    : stub.withDeadlineAfter(timeout.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS);
            var response = blockingStub.wait(containerd.services.tasks.v1.WaitRequest.newBuilder()
                    .setContainerId(containerId).build());
            return toExitStatus(response.getExitStatus(), response.hasExitedAt(), response.getExitedAt());
        } catch (StatusRuntimeException e) {
            if (e.getStatus().getCode() == io.grpc.Status.Code.DEADLINE_EXCEEDED) {
                throw e; // deliberately unmapped: callers detect the timeout by code
            }
            throw StatusExceptionMapper.map(e, StatusExceptionMapper.ResourceKind.TASK);
        }
    }

    ExitStatus delete(String containerId) {
        try {
            var response = stub.delete(containerd.services.tasks.v1.DeleteTaskRequest.newBuilder()
                    .setContainerId(containerId).build());
            return toExitStatus(response.getExitStatus(), response.hasExitedAt(), response.getExitedAt());
        } catch (StatusRuntimeException e) {
            throw StatusExceptionMapper.map(e, StatusExceptionMapper.ResourceKind.TASK);
        }
    }

    List<TaskInfo> list() {
        try {
            return stub.list(containerd.services.tasks.v1.ListTasksRequest.getDefaultInstance())
                    .getTasksList().stream()
                    .map(TasksServiceImpl::toTaskInfo)
                    .toList();
        } catch (StatusRuntimeException e) {
            throw StatusExceptionMapper.map(e, StatusExceptionMapper.ResourceKind.TASK);
        }
    }

    /** Looks the task up in one round trip, empty if there is none (a STOPPED task still counts). */
    Optional<TaskInfo> find(String containerId) {
        try {
            return Optional.of(toTaskInfo(stub.get(containerd.services.tasks.v1.GetRequest.newBuilder()
                    .setContainerId(containerId).build()).getProcess()));
        } catch (StatusRuntimeException e) {
            if (e.getStatus().getCode() == io.grpc.Status.Code.NOT_FOUND) {
                return Optional.empty();
            }
            throw StatusExceptionMapper.map(e, StatusExceptionMapper.ResourceKind.TASK);
        }
    }

    private static TaskInfo toTaskInfo(containerd.v1.types.Process process) {
        return new TaskInfo(process.getContainerId().isEmpty() ? process.getId() : process.getContainerId(), process.getPid(),
                ProtoMapper.mapStatus(process.getStatus()), process.getExitStatus(),
                process.hasExitedAt() ? instant(process.getExitedAt()) : null);
    }

    private static Instant instant(com.google.protobuf.Timestamp timestamp) {
        return Instant.ofEpochSecond(timestamp.getSeconds(), timestamp.getNanos());
    }

    /**
     * Creates an exec process, inheriting environment, working directory and resource limits from
     * the container's own stored spec so the command sees what the container sees.
     */
    void exec(String containerId, String execId, ExecSpec spec, IoManager.FifoSet fifos,
              StoredSpec container) {
        var request = containerd.services.tasks.v1.ExecProcessRequest.newBuilder()
                .setContainerId(containerId)
                .setExecId(execId)
                .setStdin(fifos.stdin().toString())
                .setStdout(fifos.stdout().toString())
                .setStderr(fifos.stderr().toString())
                .setSpec(OciSpecBuilder.buildExecSpec(spec.command(), spec.environment(), spec.workingDir(),
                        container.env(), container.workingDir(), container.rlimits()))
                .build();
        log.debug("exec create: containerId={} execId={}", containerId, execId);
        try {
            stub.exec(request);
        } catch (StatusRuntimeException e) {
            throw StatusExceptionMapper.map(e, StatusExceptionMapper.ResourceKind.TASK);
        }
    }

    /** Starts an exec process; returns its pid. */
    int startExec(String containerId, String execId) {
        try {
            return stub.start(containerd.services.tasks.v1.StartRequest.newBuilder()
                    .setContainerId(containerId).setExecId(execId).build()).getPid();
        } catch (StatusRuntimeException e) {
            throw StatusExceptionMapper.map(e, StatusExceptionMapper.ResourceKind.TASK);
        }
    }

    /** Blocks until an exec process exits; returns its exit status. */
    ExitStatus waitExec(String containerId, String execId) {
        try {
            var response = stub.wait(containerd.services.tasks.v1.WaitRequest.newBuilder()
                    .setContainerId(containerId).setExecId(execId).build());
            return toExitStatus(response.getExitStatus(), response.hasExitedAt(), response.getExitedAt());
        } catch (StatusRuntimeException e) {
            throw StatusExceptionMapper.map(e, StatusExceptionMapper.ResourceKind.TASK);
        }
    }

    /**
     * Tells the shim the caller is done writing to a process's stdin.
     *
     * <p>Closing our end of the stdin FIFO is not enough to give the process EOF: the shim opens
     * the FIFO read-write and so holds a write end of its own, which keeps the pipe open no matter
     * what the client does. A process that reads until EOF — {@code cat}, a shell reading a here
     * doc, anything piped into — would block forever. This RPC is what actually closes it, and it
     * is what {@code ctr} and containerd's Go client do after writing stdin.
     *
     * @param containerId the container the process runs in
     * @param execId the exec process, or {@code null} for the container's own init process
     */
    void closeStdin(String containerId, String execId) {
        var request = containerd.services.tasks.v1.CloseIORequest.newBuilder()
                .setContainerId(containerId)
                .setStdin(true);
        if (execId != null) {
            request.setExecId(execId);
        }
        try {
            stub.closeIO(request.build());
        } catch (StatusRuntimeException e) {
            // The process may have exited on its own between the write and this call, which is a
            // normal race and not a failure: there is no stdin left to close.
            if (e.getStatus().getCode() != io.grpc.Status.Code.NOT_FOUND) {
                throw StatusExceptionMapper.map(e, StatusExceptionMapper.ResourceKind.TASK);
            }
        }
    }

    /** Deletes an exec process. Idempotent — a missing exec (NOT_FOUND) is ignored. */
    void deleteExec(String containerId, String execId) {
        try {
            stub.deleteProcess(containerd.services.tasks.v1.DeleteProcessRequest.newBuilder()
                    .setContainerId(containerId).setExecId(execId).build());
        } catch (StatusRuntimeException e) {
            if (e.getStatus().getCode() != io.grpc.Status.Code.NOT_FOUND) {
                throw StatusExceptionMapper.map(e, StatusExceptionMapper.ResourceKind.TASK);
            }
        }
    }

    /** Maps an exit response to {@link ExitStatus}, preserving sub-second precision (nanos). */
    private static ExitStatus toExitStatus(int exitStatus, boolean hasExitedAt,
                                           com.google.protobuf.Timestamp exitedAt) {
        return new ExitStatus(exitStatus, hasExitedAt ? instant(exitedAt) : null);
    }
}
