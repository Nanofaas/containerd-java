package io.nanofaas.containerd;

/**
 * New limits for a container, in the units of {@link ContainerSpec}. A value of 0 leaves the one the
 * container has.
 *
 * @param cpuShares relative CPU weight against other containers
 * @param cpuQuotaMicros CFS quota: microseconds of CPU time per period
 * @param cpuPeriodMicros CFS period the quota is measured over
 * @param memoryLimitBytes the most memory the container may hold; above it the kernel kills a process
 * @param memoryReservationBytes memory the kernel tries to leave to the container under pressure
 */
public record ResourceUpdate(long cpuShares, long cpuQuotaMicros, long cpuPeriodMicros,
                             long memoryLimitBytes, long memoryReservationBytes) {
    /** Checks that there is something to change. */
    public ResourceUpdate {
        // Or-ed, a negative value makes the result negative and only zeros make it 0.
        if ((cpuShares | cpuQuotaMicros | cpuPeriodMicros | memoryLimitBytes | memoryReservationBytes) <= 0) {
            throw new IllegalArgumentException(
                    "a resource update needs at least one positive value and no negative one");
        }
    }
}
