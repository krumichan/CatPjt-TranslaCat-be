package jp.co.translacat.infrastructure.chat.gateway;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;

final class ChatGatewayBodySubscriber implements HttpResponse.BodySubscriber<byte[]> {
    private static final int MAX_RESPONSE_BYTES = 16 * 1024 * 1024;
    private final CompletableFuture<byte[]> result = new CompletableFuture<>();
    private final ByteArrayOutputStream body = new ByteArrayOutputStream();
    private Flow.Subscription subscription;

    @Override
    public CompletionStage<byte[]> getBody() {
        return result;
    }

    @Override
    public void onSubscribe(Flow.Subscription value) {
        subscription = value;
        subscription.request(1);
    }

    /**
     * 응답 조각을 순서대로 소비한다. 전체 크기 제한에 도달하기 전에 남은 용량을 확인한다.
     * @param buffers HTTP 클라이언트가 하나의 전달 단위로 넘긴 본문 버퍼
     */
    @Override
    public void onNext(List<ByteBuffer> buffers) {
        // 응답 전체를 받은 뒤에만 상태/본문을 공개한다. 크기 초과 응답을 부분 성공으로 보내지 않는다.
        for (ByteBuffer buffer : buffers) {
            if (buffer.remaining() > MAX_RESPONSE_BYTES - body.size()) {
                subscription.cancel();
                result.completeExceptionally(new IOException("Chat gateway response exceeded its limit."));
                return;
            }
            byte[] bytes = new byte[buffer.remaining()];
            buffer.get(bytes);
            body.writeBytes(bytes);
        }

        // 전달받은 버퍼를 모두 소비한 다음에만 다음 묶음을 요청한다.
        subscription.request(1);
    }

    @Override
    public void onError(Throwable error) {
        result.completeExceptionally(error);
    }

    @Override
    public void onComplete() {
        result.complete(body.toByteArray());
    }
}
