package io.nanofaas.containerd.internal;

import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.StreamObserver;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/** An in-process Images and Content service holding one image and the blobs it names. */
final class ContentFixture implements AutoCloseable {
    private final Map<String, byte[]> blobs = new HashMap<>();
    private final Server server;
    final ManagedChannel channel;

    ContentFixture(String targetDigest, String targetMediaType) throws Exception {
        String name = InProcessServerBuilder.generateName();
        server = InProcessServerBuilder.forName(name).directExecutor()
                .addService(new containerd.services.images.v1.ImagesGrpc.ImagesImplBase() {
                    @Override
                    public void get(containerd.services.images.v1.GetImageRequest request,
                                    StreamObserver<containerd.services.images.v1.GetImageResponse> out) {
                        var target = containerd.types.Descriptor.newBuilder().setDigest(targetDigest)
                                .setSize(blob(targetDigest).length);
                        if (targetMediaType != null) target.setMediaType(targetMediaType);
                        out.onNext(containerd.services.images.v1.GetImageResponse.newBuilder()
                                .setImage(containerd.services.images.v1.Image.newBuilder()
                                        .setName(request.getName()).setTarget(target)).build());
                        out.onCompleted();
                    }
                })
                .addService(new containerd.services.content.v1.ContentGrpc.ContentImplBase() {
                    @Override
                    public void info(containerd.services.content.v1.InfoRequest request,
                                     StreamObserver<containerd.services.content.v1.InfoResponse> out) {
                        out.onNext(containerd.services.content.v1.InfoResponse.newBuilder()
                                .setInfo(containerd.services.content.v1.Info.newBuilder()
                                        .setDigest(request.getDigest()).setSize(blob(request.getDigest()).length))
                                .build());
                        out.onCompleted();
                    }

                    @Override
                    public void read(containerd.services.content.v1.ReadContentRequest request,
                                     StreamObserver<containerd.services.content.v1.ReadContentResponse> out) {
                        byte[] data = blob(request.getDigest());
                        int from = (int) request.getOffset();
                        int to = request.getSize() > 0 ? (int) Math.min(data.length, from + request.getSize()) : data.length;
                        out.onNext(containerd.services.content.v1.ReadContentResponse.newBuilder()
                                .setOffset(from)
                                .setData(com.google.protobuf.ByteString.copyFrom(data, from, to - from)).build());
                        out.onCompleted();
                    }
                }).build().start();
        channel = InProcessChannelBuilder.forName(name).directExecutor().build();
    }

    ContentFixture put(String digest, String json) {
        return put(digest, json.getBytes(StandardCharsets.UTF_8));
    }

    ContentFixture put(String digest, byte[] data) {
        blobs.put(digest, data);
        return this;
    }

    private byte[] blob(String digest) {
        byte[] data = blobs.get(digest);
        if (data == null) throw io.grpc.Status.NOT_FOUND.withDescription(digest).asRuntimeException();
        return data;
    }

    @Override
    public void close() {
        channel.shutdownNow();
        server.shutdownNow();
    }
}
