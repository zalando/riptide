package org.zalando.riptide;

import lombok.AllArgsConstructor;
import org.springframework.http.client.ClientHttpResponse;

import java.util.concurrent.CompletableFuture;

@AllArgsConstructor
final class DispatchPlugin implements Plugin {

    private final MessageReader reader;

    @Override
    public RequestExecution aroundDispatch(final RequestExecution execution) {
        return arguments -> {
            final RequestCancellation cancellation = RequestCancellation.of(arguments);
            final CompletableFuture<ClientHttpResponse> result = new CompletableFuture<>();

            execution.execute(arguments).whenComplete((response, throwable) -> {
                if (throwable != null) {
                    result.completeExceptionally(throwable);
                } else if (cancellation.isCancelled()) {
                    response.close();
                    result.cancel(false);
                } else {
                    dispatch(arguments, response, result);
                }
            });

            return result;
        };
    }

    private void dispatch(
            final RequestArguments arguments,
            final ClientHttpResponse response,
            final CompletableFuture<ClientHttpResponse> result) {
        try {
            try {
                arguments.getRoute().execute(response, reader);
            } catch (final NoWildcardException e) {
                throw new UnexpectedResponseException(response);
            }
            if (!result.complete(response)) {
                response.close();
            }
        } catch (final Throwable e) {
            result.completeExceptionally(e);
        }
    }

}
