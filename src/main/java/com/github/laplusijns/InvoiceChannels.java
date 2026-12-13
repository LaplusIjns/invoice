package com.github.laplusijns;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.jspecify.annotations.NonNull;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;
import reactor.core.publisher.Sinks.EmitResult;

@Component
public class InvoiceChannels {

    private final Map<String, Sinks.Many<Boolean>> channels = new ConcurrentHashMap<>();

    public Flux<Boolean> changes(@NonNull final String jsessionid) {
        return channel(jsessionid).asFlux();
    }

    public void createChannel(@NonNull final String jsessionid) {
        channel(jsessionid);
    }

    private Sinks.Many<Boolean> channel(final String jsessionid) {
        // The initial and replayed signal both tell a subscriber to read the current list.
        return channels.computeIfAbsent(jsessionid, _ -> Sinks.many().replay().latestOrDefault(true));
    }

    public EmitResult invoiceChanged(@NonNull final String jsessionid) {
        final Sinks.Many<Boolean> sink = channels.get(jsessionid);
        if (sink == null) {
            return EmitResult.FAIL_TERMINATED;
        }
        synchronized (sink) {
            return sink.tryEmitNext(true);
        }
    }

    public void cleanUp(@NonNull final String jsessionid) {
        final Sinks.Many<Boolean> sink = channels.remove(jsessionid);
        if (sink != null) {
            synchronized (sink) {
                sink.tryEmitComplete();
            }
        }
    }
}
