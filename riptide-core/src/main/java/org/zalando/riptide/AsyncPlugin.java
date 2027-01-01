package org.zalando.riptide;

import lombok.AllArgsConstructor;
import org.springframework.http.client.ClientHttpResponse;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicBoolean;

@AllArgsConstructor
final class AsyncPlugin implements Plugin {

    private final Executor executor;

    @Override
    public RequestExecution aroundAsync(final RequestExecution execution) {
        return arguments -> {
            final RequestCancellation cancellation = RequestCancellation.of(arguments);
            final CompletableFuture<ClientHttpResponse> result = cancellation.newFuture();
            final AtomicBoolean started = new AtomicBoolean();

            final FutureTask<Void> task = new FutureTask<>(() -> {
                started.set(true);
                if (cancellation.isCancelled()) {
                    result.cancel(false);
                    return null;
                }
                try {
                    final CompletableFuture<ClientHttpResponse> future = execution.execute(arguments);
                    cancellation.onCancel(() -> future.cancel(false));
                    cancellation.onInterrupt(() -> future.cancel(true));
                    future.whenComplete((response, throwable) ->
                            RequestCancellation.forward(result, response, throwable));
                } catch (final Throwable e) {
                    result.completeExceptionally(e);
                }
                return null;
            });

            cancellation.onInterrupt(() -> {
                task.cancel(true);
                if (started.compareAndSet(false, true)) {
                    result.cancel(false);
                }
            });

            executor.execute(task);

            return result;
        };
    }

}
