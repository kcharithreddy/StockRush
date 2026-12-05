package com.flashsale.stream;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

/**
 * One shared feed per watched sale: it reads the stock from Redis every poll interval, passes on only changes, and
 * replays the latest value to each new viewer. Redis load is one GET per sale per interval per instance, however many
 * people watch. A feed starts with its first viewer and stops with its last.
 */
@Component
public class StockFeeds {

    private static final Logger log = LoggerFactory.getLogger(StockFeeds.class);

    private final ReactiveStringRedisTemplate redis;
    private final StockStreamProperties properties;
    private final Map<Long, Flux<Integer>> feeds = new ConcurrentHashMap<>();

    public StockFeeds(ReactiveStringRedisTemplate redis, StockStreamProperties properties, MeterRegistry meters) {
        this.redis = redis;
        this.properties = properties;
        Gauge.builder("flashsale.stock.feeds", feeds, Map::size)
                .description("Sales this instance is watching").register(meters);
    }

    /** Thrown when this instance already watches its maximum number of distinct sales. */
    public static class TooManySales extends RuntimeException {
        TooManySales() {
            super("too many sales watched", null, false, false);
        }
    }

    public Flux<Integer> feed(long saleId) {
        Flux<Integer> existing = feeds.get(saleId);
        if (existing != null) {
            return existing;
        }
        if (feeds.size() >= properties.maxSales()) {
            throw new TooManySales();
        }
        return feeds.computeIfAbsent(saleId, this::newFeed);
    }

    private Flux<Integer> newFeed(long saleId) {
        AtomicReference<Flux<Integer>> self = new AtomicReference<>();
        Flux<Integer> shared = Flux.interval(Duration.ZERO, properties.pollInterval())
                .onBackpressureDrop()
                .concatMap(tick -> readStock(saleId))
                .distinctUntilChanged()
                // The last viewer left: forget this feed (unless a newer one already replaced it).
                .doFinally(signal -> feeds.remove(saleId, self.get()))
                .replay(1)
                .refCount();
        self.set(shared);
        return shared;
    }

    private Mono<Integer> readStock(long saleId) {
        return redis.opsForValue().get("sale:" + saleId + ":stock")
                .map(value -> Math.max(0, Integer.parseInt(value)))
                .defaultIfEmpty(0)
                // Redis unavailable: skip this tick and keep the streams open; the next change arrives once it is back.
                .onErrorResume(e -> {
                    log.warn("Live stock: could not read sale {} ({})", saleId, e.getClass().getSimpleName());
                    return Mono.empty();
                });
    }
}
