package org.zalando.riptide.httpclient;

import org.apache.hc.core5.concurrent.Cancellable;
import org.apiguardian.api.API;
import org.springframework.http.client.ClientHttpRequest;
import org.zalando.riptide.ClientHttpRequestCanceller;

import static org.apiguardian.api.API.Status.EXPERIMENTAL;

@API(status = EXPERIMENTAL)
public final class ApacheClientHttpRequestCanceller implements ClientHttpRequestCanceller {

    @Override
    public boolean cancel(final ClientHttpRequest request) {
        return request instanceof Cancellable && ((Cancellable) request).cancel();
    }

}
