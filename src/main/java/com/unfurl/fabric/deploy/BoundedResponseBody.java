package com.unfurl.fabric.deploy;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;

/**
 * Subscriber Adapter shared by the worker's HTTP ports (D-FT functional tests, D-CX configuration export): collects a
 * response body up to a fixed limit and cancels the stream the moment the next batch would pass it, so an untrusted
 * server cannot exhaust worker memory. Passing the limit completes with {@link LimitExceeded}, which callers tell apart
 * from a transport failure.
 */
final class BoundedResponseBody implements HttpResponse.BodySubscriber<byte[]> {
    /** The body passed the limit and was cut off there. */
    static final class LimitExceeded extends IOException {
        LimitExceeded() {
            super("Response limit");
        }
    }

    private final long limit;
    private final CompletableFuture<byte[]> result = new CompletableFuture<>();
    private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    private Flow.Subscription subscription;

    /** @param limit the largest body accepted, in bytes */
    BoundedResponseBody(long limit) {
        this.limit = limit;
    }

    /** Completes only after a bounded full body or an explicit error. */
    @Override
    public CompletionStage<byte[]> getBody() {
        return result;
    }

    /** Requests one batch at a time, so the bound is enforced before further delivery. */
    @Override
    public void onSubscribe(Flow.Subscription subscription) {
        this.subscription = subscription;
        subscription.request(1);
    }

    /** Refuses a batch before copying it when it would pass the limit. */
    @Override
    public void onNext(List<ByteBuffer> items) {
        for (ByteBuffer item : items) {
            if ((long) bytes.size() + item.remaining() > limit) {
                subscription.cancel();
                result.completeExceptionally(new LimitExceeded());
                return;
            }
            byte[] chunk = new byte[item.remaining()];
            item.get(chunk);
            bytes.writeBytes(chunk);
        }
        subscription.request(1);
    }

    /** Propagates a transport failure without keeping any response bytes. */
    @Override
    public void onError(Throwable failure) {
        result.completeExceptionally(failure);
    }

    /** Publishes the bounded body to its single reader. */
    @Override
    public void onComplete() {
        result.complete(bytes.toByteArray());
    }
}
