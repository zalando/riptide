package org.zalando.riptide.failsafe;

import dev.failsafe.RetryPolicy;
import dev.failsafe.Timeout;
import dev.failsafe.TimeoutExceededException;
import dev.failsafe.function.ContextualSupplier;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClientBuilder;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.client.ClientHttpResponse;
import org.zalando.riptide.Http;
import org.zalando.riptide.OriginalStackTracePlugin;
import org.zalando.riptide.Plugin;
import org.zalando.riptide.RequestExecution;
import org.zalando.riptide.httpclient.ApacheClientHttpRequestFactory;

import javax.annotation.Nonnull;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static java.util.concurrent.Executors.newFixedThreadPool;
import static java.util.concurrent.Executors.newSingleThreadExecutor;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE;
import static org.zalando.riptide.Bindings.anyStatus;
import static org.zalando.riptide.Bindings.on;
import static org.zalando.riptide.Navigators.status;
import static org.zalando.riptide.PassRoute.pass;
import static org.zalando.riptide.failsafe.MockWebServerUtil.emptyMockResponse;
import static org.zalando.riptide.failsafe.MockWebServerUtil.getBaseUrl;
import static org.zalando.riptide.failsafe.RetryRoute.retry;

final class FailsafePluginCancellationTest {

    private final MockWebServer server = new MockWebServer();
    private final CountDownLatch releaseSlow = new CountDownLatch(1);
    private final PoolingHttpClientConnectionManager manager = new PoolingHttpClientConnectionManager();
    private final CloseableHttpClient client;
    private final ExecutorService executor = newSingleThreadExecutor();

    FailsafePluginCancellationTest() {
        manager.setMaxTotal(1);
        manager.setDefaultMaxPerRoute(1);
        client = HttpClientBuilder.create()
                .setConnectionManager(manager)
                .disableAutomaticRetries()
                .setDefaultRequestConfig(RequestConfig.custom()
                        .setResponseTimeout(org.apache.hc.core5.util.Timeout.ofSeconds(10))
                        .build())
                .build();
    }

    @AfterEach
    void tearDown() throws Exception {
        releaseSlow.countDown();
        client.close();
        executor.shutdownNow();
        executor.awaitTermination(5, SECONDS);
        server.shutdown();
    }

    @Test
    void shouldCancelDuringRetryBackoffThroughOuterPlugin() throws Exception {
        final CountDownLatch firstAttemptDone = new CountDownLatch(1);
        final AtomicInteger attempts = new AtomicInteger();
        server.setDispatcher(dispatch(request -> {
            attempts.incrementAndGet();
            return new MockResponse().setResponseCode(503);
        }));

        final Http http = Http.builder()
                .executor(executor)
                .requestFactory(new ApacheClientHttpRequestFactory(client))
                .baseUrl(getBaseUrl(server))
                .plugin(new FailsafePlugin()
                        .withPolicy(RetryPolicy.<ClientHttpResponse>builder()
                                .withMaxRetries(3)
                                .withDelay(Duration.ofMillis(150))
                                .onRetryScheduled(e -> firstAttemptDone.countDown())
                                .build()))
                .plugin(new OriginalStackTracePlugin())
                .build();

        final CompletableFuture<ClientHttpResponse> future = http.get("/")
                .dispatch(status(),
                        on(SERVICE_UNAVAILABLE).call(retry()),
                        anyStatus().call(pass()));

        assertThat(firstAttemptDone.await(5, SECONDS), is(true));
        assertThat(future.cancel(false), is(true));
        assertThrows(CancellationException.class, future::join);

        Thread.sleep(300);
        assertThat(attempts.get(), is(1));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void shouldAbortInFlightRequestOnTimeout(final boolean withRiptideExecutor) throws Exception {
        final CountDownLatch slowArrived = new CountDownLatch(1);
        server.setDispatcher(dispatch(request -> {
            if ("/slow".equals(request.getPath())) {
                slowArrived.countDown();
                releaseSlow.await(10, SECONDS);
            }
            return emptyMockResponse();
        }));

        final ExecutorService failsafeExecutor = newFixedThreadPool(2);
        try {
            final FailsafePlugin failsafe = new FailsafePlugin()
                    .withPolicy(Timeout.of(Duration.ofMillis(200)));
            final Http http = (withRiptideExecutor
                    ? Http.builder().executor(executor)
                    : Http.builder())
                    .requestFactory(new ApacheClientHttpRequestFactory(client))
                    .baseUrl(getBaseUrl(server))
                    .plugin(withRiptideExecutor ? failsafe : failsafe.withExecutor(failsafeExecutor))
                    .build();

            final CompletionException exception = assertTimeoutPreemptively(Duration.ofSeconds(3), () ->
                    assertThrows(CompletionException.class, () ->
                            http.get("/slow").call(pass()).join()));
            assertThat(exception.getCause(), is(instanceOf(TimeoutExceededException.class)));
            assertThat(slowArrived.await(5, SECONDS), is(true));

            http.get("/fast").call(pass()).get(3, SECONDS).close();
            assertThat(manager.getTotalStats().getLeased(), is(0));
        } finally {
            failsafeExecutor.shutdownNow();
            failsafeExecutor.awaitTermination(5, SECONDS);
        }
    }

    @Test
    void shouldInterruptSlowRouteOnTimeoutThroughDependentFuturePlugin() throws Exception {
        final CountDownLatch routeStarted = new CountDownLatch(1);
        final CountDownLatch routeFinished = new CountDownLatch(1);
        final CountDownLatch finalized = new CountDownLatch(1);
        final AtomicBoolean interrupted = new AtomicBoolean();
        server.enqueue(emptyMockResponse());

        final Http http = Http.builder()
                .executor(executor)
                .requestFactory(new ApacheClientHttpRequestFactory(client))
                .baseUrl(getBaseUrl(server))
                .plugin(new Plugin() {
                    @Override
                    public RequestExecution aroundAsync(final RequestExecution execution) {
                        return arguments -> execution.execute(arguments)
                                .whenComplete((response, throwable) -> finalized.countDown());
                    }
                })
                .plugin(new FailsafePlugin()
                        .withPolicy(Timeout.<ClientHttpResponse>builder(Duration.ofMillis(200))
                                .withInterrupt()
                                .build()))
                .build();

        final CompletionException exception = assertThrows(CompletionException.class, () ->
                http.get("/").call((response, reader) -> {
                    routeStarted.countDown();
                    try {
                        Thread.sleep(SECONDS.toMillis(5));
                    } catch (final InterruptedException e) {
                        interrupted.set(true);
                    } finally {
                        routeFinished.countDown();
                    }
                }).join());

        assertThat(exception.getCause(), is(instanceOf(TimeoutExceededException.class)));
        assertThat(routeStarted.await(5, SECONDS), is(true));
        assertThat(routeFinished.await(3, SECONDS), is(true));
        assertThat(finalized.await(3, SECONDS), is(true));
        assertThat(interrupted.get(), is(true));
    }

    @Test
    void shouldRetryAfterAttemptTimeoutWithoutPoisoningNextAttempt() throws Exception {
        final AtomicInteger attempts = new AtomicInteger();
        server.setDispatcher(dispatch(request -> {
            if (attempts.incrementAndGet() == 1) {
                releaseSlow.await(10, SECONDS);
            }
            return emptyMockResponse();
        }));

        final Http http = Http.builder()
                .executor(executor)
                .requestFactory(new ApacheClientHttpRequestFactory(client))
                .baseUrl(getBaseUrl(server))
                .plugin(new FailsafePlugin()
                        .withPolicies(List.of(
                                RequestPolicies.of(RetryPolicy.<ClientHttpResponse>builder()
                                        .handle(TimeoutExceededException.class)
                                        .withMaxRetries(1)
                                        .build()),
                                RequestPolicies.of(Timeout.<ClientHttpResponse>builder(Duration.ofMillis(200))
                                        .withInterrupt()
                                        .build()))))
                .build();

        try (ClientHttpResponse ignored = http.get("/").call(pass()).get(3, SECONDS)) {
            assertThat(attempts.get(), is(2));
        }
        assertThat(manager.getTotalStats().getLeased(), is(0));
    }

    @Test
    void shouldCancelAttemptWhenTaskDecoratorDelaysPastTimeout() throws Exception {
        final AtomicInteger serverRequests = new AtomicInteger();
        server.setDispatcher(dispatch(request -> {
            serverRequests.incrementAndGet();
            return emptyMockResponse();
        }));

        final Http http = Http.builder()
                .executor(executor)
                .requestFactory(new ApacheClientHttpRequestFactory(client))
                .baseUrl(getBaseUrl(server))
                .plugin(new FailsafePlugin()
                        .withDecorator(new TaskDecorator() {
                            @Override
                            public <T, R> ContextualSupplier<T, R> decorate(
                                    final ContextualSupplier<T, R> supplier) {
                                return context -> {
                                    Thread.sleep(250);
                                    return supplier.get(context);
                                };
                            }
                        })
                        .withPolicy(Timeout.of(Duration.ofMillis(100))))
                .build();

        final CompletionException exception = assertThrows(CompletionException.class, () ->
                http.get("/").call(pass()).join());
        assertThat(exception.getCause(), is(instanceOf(TimeoutExceededException.class)));

        executor.submit(() -> { }).get(5, SECONDS);
        assertThat(serverRequests.get(), is(0));
    }

    @FunctionalInterface
    private interface DispatchHandler {
        MockResponse handle(RecordedRequest request) throws InterruptedException;
    }

    private static Dispatcher dispatch(final DispatchHandler handler) {
        return new Dispatcher() {
            @Nonnull
            @Override
            public MockResponse dispatch(@Nonnull final RecordedRequest request) throws InterruptedException {
                return handler.handle(request);
            }
        };
    }

}
