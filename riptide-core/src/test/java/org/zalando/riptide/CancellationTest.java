package org.zalando.riptide;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.client.ClientHttpRequest;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.http.client.ClientHttpResponse;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static java.util.concurrent.CompletableFuture.completedFuture;
import static java.util.concurrent.Executors.newSingleThreadExecutor;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.http.HttpMethod.GET;
import static org.zalando.riptide.PassRoute.pass;

final class CancellationTest {

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void shouldNotExecuteQueuedRequestAndRunFinalizerWhenCancelled(final boolean mayInterrupt) throws Exception {
        final Queue<Runnable> queue = new ArrayDeque<>();
        final AtomicBoolean finalized = new AtomicBoolean();
        final ClientHttpRequestFactory factory = mock(ClientHttpRequestFactory.class);

        final Http http = Http.builder()
                .executor(queue::add)
                .requestFactory(factory)
                .baseUrl("http://localhost")
                .plugin(new OriginalStackTracePlugin())
                .plugin(new Plugin() {
                    @Override
                    public RequestExecution aroundAsync(final RequestExecution execution) {
                        return arguments -> execution.execute(arguments)
                                .whenComplete((response, throwable) -> finalized.set(true));
                    }
                })
                .build();

        final CompletableFuture<ClientHttpResponse> future = http.get("/").call(pass());
        assertThat(future.cancel(mayInterrupt), is(true));
        assertThat(future.isCancelled(), is(true));
        if (mayInterrupt) {
            assertThat(finalized.get(), is(true));
        }

        while (!queue.isEmpty()) {
            queue.poll().run();
        }

        assertThat(finalized.get(), is(true));
        verify(factory, never()).createRequest(any(), any());
        assertThrows(CancellationException.class, future::join);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void shouldHandleInFlightCancellation(final boolean mayInterrupt) throws Exception {
        final ExecutorService executor = newSingleThreadExecutor();
        try {
            final CountDownLatch started = new CountDownLatch(1);
            final CountDownLatch release = new CountDownLatch(1);
            final CountDownLatch finished = new CountDownLatch(1);
            final AtomicBoolean interrupted = new AtomicBoolean();
            final ClientHttpResponse response = mock(ClientHttpResponse.class);
            final ClientHttpRequest request = mock(ClientHttpRequest.class);
            when(request.getHeaders()).thenReturn(new HttpHeaders());
            when(request.execute()).thenAnswer(invocation -> {
                started.countDown();
                try {
                    release.await(5, SECONDS);
                } catch (final InterruptedException e) {
                    interrupted.set(true);
                } finally {
                    finished.countDown();
                }
                return response;
            });

            final ClientHttpRequestFactory factory = mock(ClientHttpRequestFactory.class);
            when(factory.createRequest(any(), any())).thenReturn(request);
            final Route route = mock(Route.class);

            final Http http = Http.builder()
                    .executor(executor)
                    .requestFactory(factory)
                    .baseUrl("http://localhost")
                    .plugin(new OriginalStackTracePlugin())
                    .build();

            final CompletableFuture<ClientHttpResponse> future = http.get("/").call(route);
            assertThat(started.await(5, SECONDS), is(true));

            assertThat(future.cancel(mayInterrupt), is(true));
            if (!mayInterrupt) {
                release.countDown();
            }
            assertThat(finished.await(5, SECONDS), is(true));
            executor.submit(() -> { }).get(5, SECONDS);

            assertThat(interrupted.get(), is(mayInterrupt));
            verify(route, never()).execute(any(), any());
            verify(response).close();
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void shouldSkipRouteAndCloseResponseWhenCancelledBeforeDispatch() throws Exception {
        final CompletableFuture<ClientHttpResponse> networkFuture = new CompletableFuture<>();
        final ClientHttpResponse response = mock(ClientHttpResponse.class);
        final Route route = mock(Route.class);

        final Http http = Http.builder()
                .executor(Runnable::run)
                .requestFactory(mock(ClientHttpRequestFactory.class))
                .baseUrl("http://localhost")
                .plugin(new Plugin() {
                    @Override
                    public RequestExecution aroundNetwork(final RequestExecution execution) {
                        return arguments -> networkFuture;
                    }
                })
                .build();

        final CompletableFuture<ClientHttpResponse> future = http.get("/").call(route);
        assertThat(future.cancel(false), is(true));
        networkFuture.complete(response);

        verify(route, never()).execute(any(), any());
        verify(response).close();
    }

    @Test
    void shouldCloseResponseWhenCancelledDuringDispatch() throws Exception {
        final DispatchPlugin plugin = new DispatchPlugin(mock(MessageReader.class));
        final ClientHttpResponse response = mock(ClientHttpResponse.class);
        final CompletableFuture<ClientHttpResponse> network = new CompletableFuture<>();
        final AtomicReference<CompletableFuture<ClientHttpResponse>> dispatchRef = new AtomicReference<>();

        dispatchRef.set(plugin.aroundDispatch(args -> network)
                .execute(RequestArguments.create().withRoute((res, reader) -> dispatchRef.get().cancel(false))));
        network.complete(response);

        assertThat(dispatchRef.get().isCancelled(), is(true));
        verify(response).close();
    }

    @Test
    void shouldNotCreateRequestWhenBlockingIOAlreadyCancelled() throws Exception {
        final ClientHttpRequestFactory factory = mock(ClientHttpRequestFactory.class);
        final RequestCancellation cancellation = new RequestCancellation();
        cancellation.cancel(false);

        assertThrows(CancellationException.class, () ->
                new BlockingIO(factory, List.of()).execute(blockingArgs(cancellation)));
        verify(factory, never()).createRequest(any(), any());
    }

    @Test
    void shouldAbortRequestViaFirstMatchingCanceller() throws Exception {
        final ClientHttpRequest request = mock(ClientHttpRequest.class);
        when(request.getHeaders()).thenReturn(new HttpHeaders());
        final ClientHttpRequestFactory factory = mock(ClientHttpRequestFactory.class);
        when(factory.createRequest(any(), any())).thenReturn(request);

        final ClientHttpRequestCanceller nonMatching = mock(ClientHttpRequestCanceller.class);
        final ClientHttpRequestCanceller matching = mock(ClientHttpRequestCanceller.class);
        when(matching.cancel(request)).thenReturn(true);
        final ClientHttpRequestCanceller afterMatch = mock(ClientHttpRequestCanceller.class);

        for (final List<ClientHttpRequestCanceller> cancellers : List.of(
                List.of(nonMatching, matching, afterMatch),
                List.of(nonMatching))) {
            final RequestCancellation cancellation = new RequestCancellation();
            final ClientHttpResponse response = mock(ClientHttpResponse.class);
            when(request.execute()).thenAnswer(invocation -> {
                cancellation.cancel(false);
                return response;
            });
            assertThrows(CancellationException.class, () ->
                    new BlockingIO(factory, cancellers).execute(blockingArgs(cancellation)));
            verify(response).close();
        }
        verify(matching).cancel(request);
        verify(afterMatch, never()).cancel(any());
    }

    @Test
    void shouldPropagateSynchronousExceptionAndCancellationInAsyncPlugin() throws Exception {
        final AsyncPlugin plugin = new AsyncPlugin(Runnable::run);

        final CompletableFuture<ClientHttpResponse> failed = plugin.aroundAsync(args -> {
            throw new IOException("boom");
        }).execute(RequestArguments.create());
        assertThat(failed.isCompletedExceptionally(), is(true));

        final CompletableFuture<ClientHttpResponse> inner = new CompletableFuture<>();
        final CompletableFuture<ClientHttpResponse> future = plugin.aroundAsync(args -> inner)
                .execute(RequestArguments.create());
        assertThat(future.cancel(true), is(true));
        assertThat(inner.isCancelled(), is(true));
    }

    @Test
    void shouldPropagateHooksToChildAndDetachOnComplete() {
        final RequestCancellation parent = new RequestCancellation();
        final RequestCancellation child = parent.child();
        final RequestCancellation detachedChild = parent.child();

        final AtomicBoolean parentCancelled = new AtomicBoolean();
        final AtomicBoolean parentInterrupted = new AtomicBoolean();
        final AtomicBoolean childCancelled = new AtomicBoolean();
        final AtomicBoolean childInterrupted = new AtomicBoolean();
        final AtomicBoolean detachedCancelled = new AtomicBoolean();

        parent.onCancel(() -> parentCancelled.set(true));
        parent.onInterrupt(() -> parentInterrupted.set(true));
        child.onCancel(() -> childCancelled.set(true));
        child.onInterrupt(() -> childInterrupted.set(true));
        detachedChild.onCancel(() -> detachedCancelled.set(true));
        detachedChild.complete();

        parent.cancel(false);
        assertThat(parent.isCancelled(), is(true));
        assertThat(parent.isInterrupted(), is(false));
        assertThat(parentCancelled.get(), is(true));
        assertThat(parentInterrupted.get(), is(false));
        assertThat(child.isCancelled(), is(true));
        assertThat(childCancelled.get(), is(true));
        assertThat(childInterrupted.get(), is(false));
        assertThat(detachedCancelled.get(), is(false));

        final AtomicBoolean lateCancel = new AtomicBoolean();
        parent.onCancel(() -> lateCancel.set(true));
        assertThat(lateCancel.get(), is(true));

        parent.cancel(true);
        parent.cancel(true);
        assertThat(parent.isInterrupted(), is(true));
        assertThat(parentInterrupted.get(), is(true));
        assertThat(childInterrupted.get(), is(true));

        final AtomicBoolean lateInterrupt = new AtomicBoolean();
        parent.onInterrupt(() -> lateInterrupt.set(true));
        assertThat(lateInterrupt.get(), is(true));
    }

    @Test
    void shouldPublishCancellationBeforeDependentsAndCloseLateBoundResponses() {
        final RequestCancellation scope = new RequestCancellation();
        final CompletableFuture<ClientHttpResponse> upstream = new CompletableFuture<>();
        final CompletableFuture<ClientHttpResponse> bound = scope.bind(upstream);
        final AtomicBoolean cancelledWhenDependentRan = new AtomicBoolean();
        bound.whenComplete((r, t) -> cancelledWhenDependentRan.set(scope.isCancelled()));
        final ClientHttpResponse response = mock(ClientHttpResponse.class);

        assertThat(bound.cancel(false), is(true));
        assertThat(cancelledWhenDependentRan.get(), is(true));
        upstream.complete(response);
        verify(response).close();

        final CompletableFuture<ClientHttpResponse> nullUpstream = new CompletableFuture<>();
        assertThat(new RequestCancellation().bind(nullUpstream).cancel(false), is(true));
        nullUpstream.complete(null);

        assertThat(new RequestCancellation().bind(completedFuture(response)).cancel(false), is(false));
    }

    private static RequestArguments blockingArgs(final RequestCancellation cancellation) {
        return RequestArguments.create()
                .withMethod(GET)
                .withBaseUrl(URI.create("http://localhost"))
                .withEntity(message -> { })
                .withAttribute(RequestCancellation.ATTRIBUTE, cancellation);
    }

}
