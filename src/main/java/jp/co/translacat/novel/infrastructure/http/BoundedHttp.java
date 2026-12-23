package jp.co.translacat.novel.infrastructure.http;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

public final class BoundedHttp {
    private BoundedHttp() {
    }

    /**
     * 요청을 한 번 전송하고 지정된 크기와 잔여 기한 안에서 전체 응답을 읽는다.
     * @param maxBytes 수신할 본문의 최대 바이트 수
     * @param remainingMillis 헤더와 본문 전체에 사용할 잔여 밀리초
     * @return 전체 본문을 읽은 HTTP 응답
     * @throws IOException 전송·본문 읽기가 실패했거나 기한을 초과했을 때
     * @throws InterruptedException 호출자의 대기가 중단됐을 때
     */
    public static HttpResponse<byte[]> send(HttpClient client, HttpRequest request, int maxBytes, long remainingMillis)
            throws IOException, InterruptedException {
        // 전체 body 완료까지 같은 deadline을 사용하고 실패 시 실제 전송 future를 취소한다.
        var pending = client.sendAsync(request, ignored -> new Subscriber(maxBytes));
        try {
            return pending.get(remainingMillis, TimeUnit.MILLISECONDS);
        } catch (TimeoutException exception) {
            throw new java.net.http.HttpTimeoutException("RESPONSE_BODY_DEADLINE");
        } catch (ExecutionException exception) {
            if (exception.getCause() instanceof IOException io) {
                throw io;
            }
            throw new IOException("HTTP_RESPONSE_FAILED");
        } finally {
            // 대기 만료 또는 중단 시 아직 읽는 응답을 취소해 수신 자원을 해제한다.
            if (!pending.isDone()) {
                pending.cancel(true);
            }
        }
    }

    private static final class Subscriber implements HttpResponse.BodySubscriber<byte[]> {
        private final int maxBytes;
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private final CompletableFuture<byte[]> result = new CompletableFuture<>();
        private Flow.Subscription subscription;

        private Subscriber(int maxBytes) {
            this.maxBytes = maxBytes;
        }
        @Override
        public CompletionStage<byte[]> getBody() {
            return result;
        }
        @Override
        public void onSubscribe(Flow.Subscription value) {
            subscription = value;
            value.request(1);
        }

        /**
         * 받은 버퍼를 순서대로 모은다. 한도를 넘으면 구독을 중단하고 전체 응답을 오류로 끝낸다.
         */
        @Override
        public void onNext(List<ByteBuffer> buffers) {
            for (ByteBuffer buffer : buffers) {
                if (buffer.remaining() > maxBytes - bytes.size()) {
                    subscription.cancel();
                    result.completeExceptionally(new IOException("HTTP_RESPONSE_TOO_LARGE"));
                    return;
                }
                byte[] chunk = new byte[buffer.remaining()];
                buffer.get(chunk);
                bytes.writeBytes(chunk);
            }

            // 이번 버퍼 묶음을 모두 소비한 뒤에만 더 읽을 수 있도록 수신 단위를 요청한다.
            subscription.request(1);
        }
        @Override
        public void onError(Throwable error) {
            result.completeExceptionally(error);
        }
        @Override
        public void onComplete() {
            result.complete(bytes.toByteArray());
        }
    }
}
