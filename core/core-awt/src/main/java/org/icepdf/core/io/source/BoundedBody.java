/*
 * Copyright 2026 Patrick Corless
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.icepdf.core.io.source;

import java.io.IOException;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalLong;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.function.IntToLongFunction;

/**
 * A response body read into a byte array, but no more of it than the request can use.
 * <p>
 * {@code BodyHandlers.ofByteArray()} reads a body to its end before anyone can look at its length, so an
 * answer far longer than the range asked for, or a whole document far bigger than the cache can hold, is
 * held in full first. Here the most a body may be is decided from its status, it is refused at once when its
 * Content-Length says more, and the transfer is cancelled as soon as it goes past.
 */
final class BoundedBody implements HttpResponse.BodyHandler<byte[]> {

    /** The most a whole document may be: the range cache maps at most this. */
    static final long MAX_DOCUMENT = Integer.MAX_VALUE - 8;

    /** An answer that isn't the data (an error page, a redirect) is kept only this far. */
    static final long MAX_OTHER = 64 * 1024;

    private final IntToLongFunction limitForStatus;

    /**
     * @param limitForStatus the most a body with the given status may be
     */
    BoundedBody(IntToLongFunction limitForStatus) {
        this.limitForStatus = limitForStatus;
    }

    /** At most {@code limit} bytes for a 206, a whole document for another 2xx, an error page otherwise. */
    static BoundedBody forRange(long limit) {
        return new BoundedBody(status -> status == 206 ? limit
                : status >= 200 && status < 300 ? MAX_DOCUMENT : MAX_OTHER);
    }

    /** A whole document for a 2xx, an error page otherwise. */
    static BoundedBody forDocument() {
        return new BoundedBody(status -> status >= 200 && status < 300 ? MAX_DOCUMENT : MAX_OTHER);
    }

    @Override
    public HttpResponse.BodySubscriber<byte[]> apply(HttpResponse.ResponseInfo info) {
        long limit = limitForStatus.applyAsLong(info.statusCode());
        OptionalLong declared = info.headers().firstValueAsLong("Content-Length");
        if (declared.isPresent() && declared.getAsLong() > limit) {
            return new Refused("Answer of " + declared.getAsLong() + " bytes is more than the " + limit
                    + " expected");
        }
        return new Collecting(limit);
    }

    /** Collects the body's buffers, cancelling once they pass the limit. */
    private static final class Collecting implements HttpResponse.BodySubscriber<byte[]> {
        private final long limit;
        private final CompletableFuture<byte[]> result = new CompletableFuture<>();
        private final List<ByteBuffer> buffers = new ArrayList<>();
        private long received;
        private Flow.Subscription subscription;

        Collecting(long limit) {
            this.limit = limit;
        }

        @Override
        public CompletionStage<byte[]> getBody() {
            return result;
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            subscription.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(List<ByteBuffer> items) {
            if (result.isDone()) {
                return;
            }
            for (ByteBuffer item : items) {
                received += item.remaining();
                if (received > limit) {
                    buffers.clear();
                    subscription.cancel();
                    result.completeExceptionally(new IOException(
                            "Answer is more than the " + limit + " bytes expected"));
                    return;
                }
                // the client may reuse its buffers once onNext returns
                ByteBuffer copy = ByteBuffer.allocate(item.remaining());
                copy.put(item).flip();
                buffers.add(copy);
            }
        }

        @Override
        public void onError(Throwable throwable) {
            buffers.clear();
            result.completeExceptionally(throwable);
        }

        @Override
        public void onComplete() {
            if (result.isDone()) {
                return;
            }
            byte[] bytes = new byte[(int) received];
            int at = 0;
            for (ByteBuffer buffer : buffers) {
                int n = buffer.remaining();
                buffer.get(bytes, at, n);
                at += n;
            }
            buffers.clear();
            result.complete(bytes);
        }
    }

    /** Refuses a body without reading it. */
    private static final class Refused implements HttpResponse.BodySubscriber<byte[]> {
        private final CompletableFuture<byte[]> result = new CompletableFuture<>();

        Refused(String message) {
            result.completeExceptionally(new IOException(message));
        }

        @Override
        public CompletionStage<byte[]> getBody() {
            return result;
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            subscription.cancel();
        }

        @Override
        public void onNext(List<ByteBuffer> item) {
        }

        @Override
        public void onError(Throwable throwable) {
        }

        @Override
        public void onComplete() {
        }
    }
}
