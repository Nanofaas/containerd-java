package io.nanofaas.containerd;

import java.time.Duration;
import java.time.Instant;

/**
 * What a running container has used.
 *
 * @param measuredAt when containerd read it
 * @param cpuTime CPU time since its process started, which is when it was last zero
 * @param memoryBytes what it holds now, page cache included
 * @param inactiveFileBytes the part of {@code memoryBytes} that is page cache the kernel can drop at once
 */
public record ContainerUsage(Instant measuredAt, Duration cpuTime, long memoryBytes, long inactiveFileBytes) {
}
