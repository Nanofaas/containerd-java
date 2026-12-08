package io.nanofaas.containerd.internal;

import io.grpc.ManagedChannel;

import java.io.ByteArrayOutputStream;

/** Reads blobs from containerd's content store. */
public final class ContentStoreReader {

    private final containerd.services.content.v1.ContentGrpc.ContentBlockingStub stub;

    public ContentStoreReader(ManagedChannel channel) {
        this.stub = containerd.services.content.v1.ContentGrpc.newBlockingStub(channel);
    }

    /**
     * Streams a blob, for layers too large to hold in memory. The stream fails if the store ends
     * it before the size it reported.
     */
    @SuppressWarnings("JdkObsolete") // SequenceInputStream takes an Enumeration; there is no Iterator overload.
    public java.io.InputStream open(String digest) {
        long size = stub.info(containerd.services.content.v1.InfoRequest.newBuilder()
                        .setDigest(digest).build())
                .getInfo().getSize();
        var chunks = stub.read(containerd.services.content.v1.ReadContentRequest.newBuilder()
                .setDigest(digest).setOffset(0).setSize(size).build());
        return new java.io.SequenceInputStream(new java.util.Enumeration<java.io.InputStream>() {
            long delivered;

            @Override
            public boolean hasMoreElements() {
                if (chunks.hasNext()) return true;
                if (delivered != size) {
                    throw new IllegalStateException("content store ended " + digest + " at " + delivered
                            + " of " + size + " bytes");
                }
                return false;
            }

            @Override
            public java.io.InputStream nextElement() {
                var data = chunks.next().getData();
                delivered += data.size();
                return data.newInput();
            }
        });
    }

    public byte[] read(String digest) {
        long size = stub.info(containerd.services.content.v1.InfoRequest.newBuilder()
                        .setDigest(digest).build())
                .getInfo().getSize();
        ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.min(size, 1 << 20));
        long offset = 0;
        while (offset < size) {
            long offsetBefore = offset;
            // Client-streaming Read: the blocking stub returns an Iterator (not Iterable).
            var chunks = stub.read(containerd.services.content.v1.ReadContentRequest.newBuilder()
                    .setDigest(digest).setOffset(offset).setSize(size - offset).build());
            while (chunks.hasNext()) {
                var chunk = chunks.next();
                out.writeBytes(chunk.getData().toByteArray());
                offset += chunk.getData().size();
            }
            if (offset == offsetBefore) {
                // The stream completed without delivering a byte (blob truncated or collected
                // between Info and Read). Retrying would re-issue the same request forever.
                throw new IllegalStateException("content store returned no data for " + digest
                        + " at offset " + offset + " (expected " + size + " bytes)");
            }
        }
        return out.toByteArray();
    }
}
