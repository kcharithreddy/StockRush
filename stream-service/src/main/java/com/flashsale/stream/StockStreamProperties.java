package com.flashsale.stream;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * flashsale.stock-stream.* (see application.yml).
 *
 * @param maxSubscribers open streams one instance accepts; more get 503 and the page falls back to polling
 * @param maxSales       sales one instance watches at once; caps Redis reads however many sale ids clients ask for
 * @param pollInterval   how often each watched sale's stock is read from Redis
 * @param heartbeat      a comment line this often keeps idle connections open through proxies
 * @param timeout        a stream ends after this long; the browser reconnects by itself
 */
@ConfigurationProperties("flashsale.stock-stream")
public record StockStreamProperties(int maxSubscribers, int maxSales, Duration pollInterval, Duration heartbeat,
                                    Duration timeout) {
}
