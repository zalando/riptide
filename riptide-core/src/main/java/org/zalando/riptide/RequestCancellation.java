package org.zalando.riptide;

import org.apiguardian.api.API;
import org.springframework.http.client.ClientHttpResponse;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.apiguardian.api.API.Status.INTERNAL;

@API(status = INTERNAL)
public final class RequestCancellation {

    public static final Attribute<RequestCancellation> ATTRIBUTE = Attribute.generate();

    private boolean cancelled;
    private boolean interrupted;
    private final List<Runnable> onCancel = new ArrayList<>();
    private final List<Runnable> onInterrupt = new ArrayList<>();
    private final Runnable detach;

    public RequestCancellation() {
        this(() -> { });
    }

    private RequestCancellation(final Runnable detach) {
        this.detach = detach;
    }

    public static RequestCancellation of(final RequestArguments arguments) {
        return arguments.getAttribute(ATTRIBUTE).orElseGet(RequestCancellation::new);
    }

    public synchronized boolean isCancelled() {
        return cancelled;
    }

    public synchronized boolean isInterrupted() {
        return interrupted;
    }

    public void onCancel(final Runnable hook) {
        final boolean runNow;
        synchronized (this) {
            if (cancelled) {
                runNow = true;
            } else {
                onCancel.add(hook);
                runNow = false;
            }
        }
        if (runNow) {
            hook.run();
        }
    }

    public void onInterrupt(final Runnable hook) {
        final boolean runNow;
        synchronized (this) {
            if (interrupted) {
                runNow = true;
            } else {
                onInterrupt.add(hook);
                runNow = false;
            }
        }
        if (runNow) {
            hook.run();
        }
    }

    public void cancel(final boolean mayInterruptIfRunning) {
        markCancelled(mayInterruptIfRunning).run();
    }

    private Runnable markCancelled(final boolean mayInterruptIfRunning) {
        final List<Runnable> cancelHooks;
        final List<Runnable> interruptHooks;

        synchronized (this) {
            if (!cancelled) {
                cancelled = true;
                cancelHooks = new ArrayList<>(onCancel);
                onCancel.clear();
            } else {
                cancelHooks = List.of();
            }

            if (mayInterruptIfRunning && !interrupted) {
                interrupted = true;
                interruptHooks = new ArrayList<>(onInterrupt);
                onInterrupt.clear();
            } else {
                interruptHooks = List.of();
            }
        }

        return () -> {
            cancelHooks.forEach(Runnable::run);
            interruptHooks.forEach(Runnable::run);
        };
    }

    public RequestCancellation child() {
        final Runnable[] hooks = new Runnable[2];
        final RequestCancellation child = new RequestCancellation(() -> remove(hooks[0], hooks[1]));
        hooks[0] = () -> child.cancel(false);
        hooks[1] = () -> child.cancel(true);
        onCancel(hooks[0]);
        onInterrupt(hooks[1]);
        return child;
    }

    private synchronized void remove(final Runnable cancelHook, final Runnable interruptHook) {
        onCancel.remove(cancelHook);
        onInterrupt.remove(interruptHook);
    }

    public void complete() {
        synchronized (this) {
            onCancel.clear();
            onInterrupt.clear();
        }
        detach.run();
    }

    public CompletableFuture<ClientHttpResponse> bind(final CompletableFuture<ClientHttpResponse> future) {
        final CompletableFuture<ClientHttpResponse> result = newFuture();
        future.whenComplete((response, throwable) -> {
            complete();
            forward(result, response, throwable);
        });
        return result;
    }

    CompletableFuture<ClientHttpResponse> newFuture() {
        return new CompletableFuture<>() {
            @Override
            public boolean cancel(final boolean mayInterruptIfRunning) {
                if (isDone()) {
                    return false;
                }
                final Runnable hooks = RequestCancellation.this.markCancelled(mayInterruptIfRunning);
                final boolean didCancel = super.cancel(mayInterruptIfRunning);
                hooks.run();
                return didCancel;
            }
        };
    }

    static void forward(
            final CompletableFuture<ClientHttpResponse> target,
            @Nullable final ClientHttpResponse response,
            @Nullable final Throwable throwable) {
        if (throwable != null) {
            target.completeExceptionally(throwable);
        } else if (!target.complete(response) && response != null) {
            response.close();
        }
    }

}
