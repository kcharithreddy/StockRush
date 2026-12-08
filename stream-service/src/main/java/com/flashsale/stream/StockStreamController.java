package com.flashsale.stream;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.context.SmartLifecycle;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * GET /sales/{saleId}/stock/stream (public, like GET /sales/{id}/stock: the remaining stock is not secret):
 * text/event-stream with an event "stock" carrying {"stock":n} now and on every change, plus a keep-alive comment.
 */
@RestController
public class StockStreamController implements SmartLifecycle {

    private final StockFeeds feeds;
    private final StockStreamProperties properties;
    private final AtomicInteger open = new AtomicInteger();
    private final Sinks.Empty<Void> shuttingDown = Sinks.empty();
    /**
     * One heartbeat tick for all streams, shared. Every stream's keep-alive and its 30-minute limit are counted on
     * this one timer: with a timer of its own per stream, each viewer cost twice the memory.
     */
    private final Flux<Long> heartbeat;
    private final long heartbeatsPerStream;
    private volatile boolean running;

    public StockStreamController(StockFeeds feeds, StockStreamProperties properties, MeterRegistry meters) {
        this.feeds = feeds;
        this.properties = properties;
        this.heartbeat = Flux.interval(properties.heartbeat()).onBackpressureDrop().share();
        this.heartbeatsPerStream = Math.max(1, properties.timeout().toMillis() / properties.heartbeat().toMillis());
        Gauge.builder("flashsale.stock.streams", open, AtomicInteger::get)
                .description("Open live-stock streams on this instance").register(meters);
    }

    /** Thrown when this instance already serves its maximum number of streams. */
    static class TooManyStreams extends RuntimeException {
        TooManyStreams() {
            super("too many open stock streams", null, false, false);
        }
    }

    @GetMapping(path = "/sales/{saleId}/stock/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<String>> stream(@PathVariable long saleId, ServerHttpResponse response) {
        if (saleId <= 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        if (open.incrementAndGet() > properties.maxSubscribers()) {
            open.decrementAndGet();
            throw new TooManyStreams();
        }
        Flux<Integer> stock;
        try {
            stock = feeds.feed(saleId);
        } catch (RuntimeException e) {
            open.decrementAndGet();
            throw e;
        }
        response.getHeaders().setCacheControl("no-cache");
        // Tells Nginx not to buffer this response (its stream location also sets proxy_buffering off).
        response.getHeaders().set("X-Accel-Buffering", "no");

        Flux<ServerSentEvent<String>> changes = stock.map(value ->
                ServerSentEvent.<String>builder().event("stock").data("{\"stock\":" + value + "}").build());
        Flux<ServerSentEvent<String>> keepAlive = heartbeat
                .map(tick -> ServerSentEvent.<String>builder().comment("keep-alive").build());
        return Flux.merge(changes, keepAlive)
                // The stream's time limit, counted in shared heartbeats (about properties.timeout()).
                .takeUntilOther(heartbeat.skip(heartbeatsPerStream).next())
                // On shutdown, end every stream at once: browsers reconnect to another instance.
                .takeUntilOther(shuttingDown.asMono())
                // Netty reports a closed connection at once, so the slot is freed as soon as the viewer leaves.
                .doFinally(signal -> open.decrementAndGet());
    }

    /** Over capacity: the page falls back to polling GET /sales/{id}/stock. */
    @ExceptionHandler({TooManyStreams.class, StockFeeds.TooManySales.class})
    ResponseEntity<Void> full() {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).header(HttpHeaders.RETRY_AFTER, "30").build();
    }

    int openStreams() {
        return open.get();
    }

    @Override
    public void start() {
        running = true;
    }

    /** Runs before the web server's graceful shutdown, which would otherwise wait for open streams to end. */
    @Override
    public void stop() {
        running = false;
        shuttingDown.tryEmitEmpty();
    }

    @Override
    public boolean isRunning() {
        return running;
    }
}
