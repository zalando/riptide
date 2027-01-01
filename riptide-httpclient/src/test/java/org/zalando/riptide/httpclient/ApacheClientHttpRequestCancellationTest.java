package org.zalando.riptide.httpclient;

import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClientBuilder;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManager;
import org.apache.hc.core5.util.Timeout;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.http.client.ClientHttpRequest;
import org.springframework.http.client.ClientHttpResponse;
import org.zalando.riptide.Http;
import org.zalando.riptide.httpclient.ApacheClientHttpRequestFactory.Mode;

import javax.annotation.Nonnull;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;

import static java.util.concurrent.Executors.newSingleThreadExecutor;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.mockito.Mockito.mock;
import static org.zalando.riptide.PassRoute.pass;
import static org.zalando.riptide.httpclient.MockWebServerUtil.emptyMockResponse;
import static org.zalando.riptide.httpclient.MockWebServerUtil.getBaseUrl;

final class ApacheClientHttpRequestCancellationTest {

    private final MockWebServer server = new MockWebServer();
    private final CountDownLatch releaseSlow = new CountDownLatch(1);
    private final ExecutorService executor = newSingleThreadExecutor();

    @AfterEach
    void tearDown() throws Exception {
        releaseSlow.countDown();
        executor.shutdownNow();
        executor.awaitTermination(5, SECONDS);
        server.shutdown();
    }

    @Test
    void shouldReturnFalseForNonCancellableRequestAndRepeatedCancel() {
        final ApacheClientHttpRequestCanceller canceller = new ApacheClientHttpRequestCanceller();
        assertThat(canceller.cancel(mock(ClientHttpRequest.class)), is(false));

        final StreamingApacheClientHttpRequest request = new StreamingApacheClientHttpRequest(
                null, new HttpGet("http://localhost"));
        assertThat(canceller.cancel(request), is(true));
        assertThat(canceller.cancel(request), is(false));
    }

    @ParameterizedTest
    @CsvSource({"STREAMING,false", "STREAMING,true", "BUFFERING,false", "BUFFERING,true"})
    void shouldAbortInFlightRequestAndReleaseConnection(final Mode mode, final boolean mayInterrupt) throws Exception {
        final CountDownLatch slowArrived = new CountDownLatch(1);
        server.setDispatcher(new Dispatcher() {
            @Nonnull
            @Override
            public MockResponse dispatch(@Nonnull final RecordedRequest request) throws InterruptedException {
                if ("/slow".equals(request.getPath())) {
                    slowArrived.countDown();
                    releaseSlow.await(10, SECONDS);
                }
                return emptyMockResponse();
            }
        });

        final PoolingHttpClientConnectionManager manager = new PoolingHttpClientConnectionManager();
        manager.setMaxTotal(1);
        manager.setDefaultMaxPerRoute(1);

        try (CloseableHttpClient client = HttpClientBuilder.create()
                .setConnectionManager(manager)
                .setDefaultRequestConfig(RequestConfig.custom()
                        .setResponseTimeout(Timeout.ofSeconds(10))
                        .build())
                .build()) {

            final Http http = Http.builder()
                    .executor(executor)
                    .requestFactory(new ApacheClientHttpRequestFactory(client, mode))
                    .baseUrl(getBaseUrl(server))
                    .build();

            final CompletableFuture<ClientHttpResponse> future = http.get("/slow").call(pass());
            assertThat(slowArrived.await(5, SECONDS), is(true));
            assertThat(future.cancel(mayInterrupt), is(true));

            http.get("/fast").call(pass()).get(3, SECONDS).close();
            assertThat(manager.getTotalStats().getLeased(), is(0));
        }
    }

}
