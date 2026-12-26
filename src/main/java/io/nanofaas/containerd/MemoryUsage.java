package io.nanofaas.containerd;

/**
 * The memory of a running container.
 *
 * @param usedBytes what it holds now, page cache included, which is what the kernel compares with the
 *                  limit
 * @param limitBytes the most it may hold, or {@link Long#MAX_VALUE} without a limit
 */
public record MemoryUsage(long usedBytes, long limitBytes) {
}
