package org.zalando.riptide;

import org.apiguardian.api.API;
import org.springframework.http.client.ClientHttpRequest;

import static org.apiguardian.api.API.Status.EXPERIMENTAL;

@API(status = EXPERIMENTAL)
public interface ClientHttpRequestCanceller {

    boolean cancel(ClientHttpRequest request);

}
