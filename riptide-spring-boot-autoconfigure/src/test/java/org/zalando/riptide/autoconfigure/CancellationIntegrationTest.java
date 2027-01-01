package org.zalando.riptide.autoconfigure;

import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.test.context.TestPropertySource;
import org.zalando.riptide.Http;

import javax.annotation.Nonnull;
import java.io.IOException;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.springframework.boot.test.context.SpringBootTest.WebEnvironment.NONE;
import static org.springframework.http.HttpStatus.OK;
import static org.zalando.riptide.PassRoute.pass;
import static org.zalando.riptide.autoconfigure.MockWebServerUtil.getBaseUrl;

@SpringBootTest(classes = DefaultTestConfiguration.class, webEnvironment = NONE)
@TestPropertySource(properties = {
        "riptide.clients.cancel-test.connections.max-total: 1",
        "riptide.clients.cancel-test.connections.max-per-route: 1",
        "riptide.clients.cancel-test.connections.socket-timeout: 10 seconds",
        "riptide.clients.cancel-test.threads.min-size: 1",
        "riptide.clients.cancel-test.threads.max-size: 1",
        "riptide.clients.cancel-test.threads.queue-size: 1",
        "riptide.clients.cancel-test.stack-trace-preservation.enabled: true",
        "riptide.clients.cancel-test.telemetry.enabled: true"
})
final class CancellationIntegrationTest {

    @Autowired
    @Qualifier("cancel-test")
    private Http http;

    private final MockWebServer server = new MockWebServer();

    @AfterEach
    void tearDown() throws IOException {
        server.shutdown();
    }

    @Test
    void shouldCancelInFlightAutoConfiguredRequest() throws Exception {
        final CountDownLatch slowArrived = new CountDownLatch(1);
        final CountDownLatch releaseSlow = new CountDownLatch(1);

        server.setDispatcher(new Dispatcher() {
            @Nonnull
            @Override
            public MockResponse dispatch(@Nonnull final RecordedRequest request) throws InterruptedException {
                if ("/slow".equals(request.getPath())) {
                    slowArrived.countDown();
                    releaseSlow.await(10, SECONDS);
                }
                return new MockResponse().setResponseCode(200);
            }
        });

        try {
            final CompletableFuture<ClientHttpResponse> slow = http.get(getBaseUrl(server) + "/slow")
                    .call(pass());

            assertThat(slowArrived.await(5, SECONDS), is(true));
            assertThat(slow.cancel(false), is(true));
            assertThrows(CancellationException.class, slow::join);

            try (ClientHttpResponse fast = http.get(getBaseUrl(server) + "/fast")
                    .call(pass())
                    .get(3, SECONDS)) {
                assertThat(fast.getStatusCode(), is(OK));
            }
        } finally {
            releaseSlow.countDown();
        }
    }

}
