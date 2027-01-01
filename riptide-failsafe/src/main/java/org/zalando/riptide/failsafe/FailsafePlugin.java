package org.zalando.riptide.failsafe;

import dev.failsafe.Failsafe;
import dev.failsafe.FailsafeExecutor;
import dev.failsafe.Policy;
import dev.failsafe.function.ContextualSupplier;
import lombok.AllArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apiguardian.api.API;
import org.organicdesign.fp.collections.ImList;
import org.springframework.http.client.ClientHttpResponse;
import org.zalando.riptide.Plugin;
import org.zalando.riptide.RequestArguments;
import org.zalando.riptide.RequestCancellation;
import org.zalando.riptide.RequestExecution;

import javax.annotation.Nullable;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.function.Predicate;

import static java.util.stream.Collectors.toList;
import static lombok.AccessLevel.PRIVATE;
import static org.apiguardian.api.API.Status.MAINTAINED;
import static org.organicdesign.fp.StaticImports.vec;
import static org.zalando.riptide.Attributes.RETRIES;

@Slf4j
@API(status = MAINTAINED)
@AllArgsConstructor(access = PRIVATE)
public final class FailsafePlugin implements Plugin {

    private final ImList<RequestPolicy> policies;
    private final ImList<TaskDecorator> decorators;
    private final ExecutorService executorService;

    public FailsafePlugin() {
        this(vec(), vec(), null);
    }

    public FailsafePlugin withPolicy(final Policy<ClientHttpResponse> policy) {
        return withPolicy(RequestPolicies.of(policy));
    }

    public FailsafePlugin withPolicy(
            final Policy<ClientHttpResponse> policy,
            final Predicate<RequestArguments> predicate) {
        return withPolicy(RequestPolicies.of(policy, predicate));
    }

    public FailsafePlugin withPolicy(final RequestPolicy policy) {
        return new FailsafePlugin(policies.append(policy), decorators, executorService);
    }

    public FailsafePlugin withPolicies(final List<RequestPolicy> requestPolicies) {
        return new FailsafePlugin(policies.concat(requestPolicies), decorators, executorService);
    }

    public FailsafePlugin withExecutor(@Nullable final ExecutorService executorService) {
        if (executorService instanceof ThreadPoolExecutor
                && ((ThreadPoolExecutor) executorService).getCorePoolSize() == 1) {
            log.warn("The custom executorService should have a core pool size or parallelism of at least 2 in order for timeouts to work, " +
                    "see dev.failsafe.Failsafe documentation for more details");
        }
        return new FailsafePlugin(policies, decorators, executorService);
    }

    public FailsafePlugin withDecorator(final TaskDecorator decorator) {
        return new FailsafePlugin(policies, decorators.append(decorator), executorService);
    }

    @Override
    public RequestExecution aroundAsync(final RequestExecution execution) {
        return arguments -> {
            final List<Policy<ClientHttpResponse>> policies = select(arguments);

            if (policies.isEmpty()) {
                return execution.execute(arguments);
            }

            final RequestCancellation cancellation = RequestCancellation.of(arguments);
            final boolean singlePath = policies.stream().noneMatch(BackupRequest.class::isInstance);
            final FailsafeExecutor<ClientHttpResponse> failsafe = Failsafe.with(policies);
            final CompletableFuture<ClientHttpResponse> future = (executorService != null
                    ? failsafe.with(executorService)
                    : failsafe)
                    .getStageAsync(decorate(execution, arguments, cancellation, singlePath));

            cancellation.onCancel(() -> future.cancel(cancellation.isInterrupted()));

            return future;
        };
    }

    private ContextualSupplier<ClientHttpResponse, CompletionStage<ClientHttpResponse>> decorate(
            final RequestExecution execution,
            final RequestArguments arguments,
            final RequestCancellation cancellation,
            final boolean singlePath) {

        final TaskDecorator decorator = TaskDecorator.composite(decorators);
        return decorator.decorate(context -> {
            final RequestCancellation attempt = cancellation.child();
            if (singlePath) {
                context.onCancel(() -> attempt.cancel(false));
                if (context.isCancelled()) {
                    attempt.cancel(false);
                }
            }
            return attempt.bind(execution.execute(withAttempts(
                    arguments.withAttribute(RequestCancellation.ATTRIBUTE, attempt),
                    context.getAttemptCount())));
        });
    }

    private List<Policy<ClientHttpResponse>> select(final RequestArguments arguments) {
        return policies.stream()
                .filter(policy -> policy.applies(arguments))
                .map(policy -> policy.prepare(arguments))
                .collect(toList());
    }

    private RequestArguments withAttempts(
            final RequestArguments arguments,
            final int attempts) {

        if (attempts == 0) {
            return arguments;
        }

        return arguments.withAttribute(RETRIES, attempts);
    }

}
