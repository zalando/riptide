package org.zalando.riptide;

import com.google.common.collect.ImmutableList;
import lombok.AllArgsConstructor;
import org.springframework.http.HttpMethod;
import org.springframework.http.client.ClientHttpRequest;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.http.client.ClientHttpResponse;

import java.io.IOException;
import java.net.URI;
import java.util.List;
import java.util.ServiceLoader;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;

import static java.util.concurrent.CompletableFuture.completedFuture;

@AllArgsConstructor
final class BlockingIO implements IO {

    private static final class Cancellers {
        private static final ImmutableList<ClientHttpRequestCanceller> DEFAULT =
                ImmutableList.copyOf(ServiceLoader.load(ClientHttpRequestCanceller.class));

        private Cancellers() {
        }
    }

    private final ClientHttpRequestFactory requestFactory;
    private final List<ClientHttpRequestCanceller> cancellers;

    BlockingIO(final ClientHttpRequestFactory requestFactory) {
        this(requestFactory, Cancellers.DEFAULT);
    }

    @Override
    public CompletableFuture<ClientHttpResponse> execute(final RequestArguments arguments) throws IOException {
        final RequestCancellation cancellation = RequestCancellation.of(arguments);
        if (cancellation.isCancelled()) {
            throw new CancellationException();
        }

        final URI uri = arguments.getRequestUri();
        final HttpMethod method = arguments.getMethod();

        final ClientHttpRequest request = requestFactory.createRequest(uri, method);
        cancellation.onCancel(() -> cancel(request));

        copyTo(arguments.getHeaders(), request.getHeaders().asMultiValueMap());
        arguments.getEntity().writeTo(request);

        final ClientHttpResponse response = request.execute();
        if (cancellation.isCancelled()) {
            response.close();
            throw new CancellationException();
        }

        return completedFuture(response);
    }

    private void cancel(final ClientHttpRequest request) {
        for (final ClientHttpRequestCanceller canceller : cancellers) {
            if (canceller.cancel(request)) {
                return;
            }
        }
    }

}
