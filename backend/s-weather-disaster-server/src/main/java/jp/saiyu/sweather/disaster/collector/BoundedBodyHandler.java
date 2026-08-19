package jp.saiyu.sweather.disaster.collector;

import java.io.ByteArrayOutputStream;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;

public final class BoundedBodyHandler implements HttpResponse.BodyHandler<byte[]> {
    private final int limit;

    public BoundedBodyHandler(int limit) {
        this.limit = limit;
    }

    @Override
    public HttpResponse.BodySubscriber<byte[]> apply(HttpResponse.ResponseInfo responseInfo) {
        return new Subscriber(limit);
    }

    private static final class Subscriber implements HttpResponse.BodySubscriber<byte[]> {
        private final java.util.concurrent.CompletableFuture<byte[]> result = new java.util.concurrent.CompletableFuture<>();
        private final ByteArrayOutputStream output = new ByteArrayOutputStream();
        private final int limit;
        private Flow.Subscription subscription;

        private Subscriber(int limit) { this.limit = limit; }

        @Override public CompletionStage<byte[]> getBody() { return result; }
        @Override public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            subscription.request(1);
        }
        @Override public void onNext(List<ByteBuffer> buffers) {
            try {
                for (ByteBuffer buffer : buffers) {
                    if (output.size() + buffer.remaining() > limit) {
                        subscription.cancel();
                        result.completeExceptionally(new BodyTooLargeException(limit));
                        return;
                    }
                    byte[] bytes = new byte[buffer.remaining()];
                    buffer.get(bytes);
                    output.writeBytes(bytes);
                }
                subscription.request(1);
            } catch (RuntimeException e) {
                subscription.cancel();
                result.completeExceptionally(e);
            }
        }
        @Override public void onError(Throwable throwable) { result.completeExceptionally(throwable); }
        @Override public void onComplete() { result.complete(output.toByteArray()); }
    }

    public static final class BodyTooLargeException extends RuntimeException {
        public BodyTooLargeException(int limit) { super("Response exceeds " + limit + " bytes"); }
    }
}
