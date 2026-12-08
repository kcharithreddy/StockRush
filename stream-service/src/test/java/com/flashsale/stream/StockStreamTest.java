package com.flashsale.stream;

import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Live stock against a real server and Redis 7 started with the production ACL file. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "flashsale.stock-stream.poll-interval=100ms",
        "flashsale.stock-stream.max-subscribers=2",
        "flashsale.stock-stream.max-sales=2"
})
class StockStreamTest {

    @DynamicPropertySource
    static void redisProperties(DynamicPropertyRegistry registry) {
        AclRedis.register(registry);
    }

    @LocalServerPort
    int port;

    @Autowired
    StockStreamController controller;

    @Autowired
    MeterRegistry meters;

    @Autowired
    StockFeeds feeds;

    private final HttpClient http = HttpClient.newHttpClient();

    @BeforeEach
    void setUp() throws InterruptedException {
        AclRedis.flushAll();
        awaitOpenStreams(0);
    }

    private void awaitOpenStreams(int expected) throws InterruptedException {
        for (int i = 0; i < 50 && controller.openStreams() != expected; i++) {
            Thread.sleep(100);
        }
        assertThat(controller.openStreams()).isEqualTo(expected);
    }

    /** Opens a stream (no token: it is public) and collects its data lines on a thread of its own. */
    private HttpResponse<Stream<String>> open(long saleId, BlockingQueue<String> data) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/sales/" + saleId + "/stock/stream"))
                .header("Accept", "text/event-stream").build();
        HttpResponse<Stream<String>> response = http.send(request, HttpResponse.BodyHandlers.ofLines());
        if (response.statusCode() == 200) {
            Thread reader = new Thread(() -> response.body()
                    .filter(line -> line.startsWith("data:"))
                    .forEach(line -> data.add(line.substring(5).trim())), "sse-reader");
            reader.setDaemon(true);
            reader.start();
        }
        return response;
    }

    @Test
    void everyViewerGetsTheStockAtOnceAndEachChangeOnce() throws Exception {
        AclRedis.admin().opsForValue().set("sale:7:stock", "5");
        BlockingQueue<String> first = new LinkedBlockingQueue<>();
        BlockingQueue<String> second = new LinkedBlockingQueue<>();
        HttpResponse<Stream<String>> a = open(7, first);
        HttpResponse<Stream<String>> b = open(7, second);

        assertThat(a.statusCode()).isEqualTo(200);
        assertThat(b.statusCode()).isEqualTo(200);
        assertThat(a.headers().firstValue("Content-Type")).hasValueSatisfying(v -> assertThat(v).startsWith("text/event-stream"));
        assertThat(first.poll(5, TimeUnit.SECONDS)).isEqualTo("{\"stock\":5}");
        assertThat(second.poll(5, TimeUnit.SECONDS)).isEqualTo("{\"stock\":5}");
        assertThat(first.poll(500, TimeUnit.MILLISECONDS)).as("the opening value comes once").isNull();

        AclRedis.admin().opsForValue().set("sale:7:stock", "4");
        assertThat(first.poll(5, TimeUnit.SECONDS)).isEqualTo("{\"stock\":4}");
        assertThat(second.poll(5, TimeUnit.SECONDS)).isEqualTo("{\"stock\":4}");
        AclRedis.admin().opsForValue().set("sale:7:stock", "-1");   // the buy script never shows below 0
        assertThat(first.poll(5, TimeUnit.SECONDS)).isEqualTo("{\"stock\":0}");
        assertThat(first.poll(500, TimeUnit.MILLISECONDS)).as("no repeats while nothing changes").isNull();

        // Full (2 streams here): a third viewer is refused and the page falls back to polling.
        HttpResponse<Stream<String>> c = open(7, new LinkedBlockingQueue<>());
        assertThat(c.statusCode()).isEqualTo(503);
        assertThat(c.headers().firstValue("Retry-After")).hasValue("30");
        assertThat(meters.find("flashsale.stock.streams").gauge().value()).isEqualTo(2.0);

        // A viewer that leaves frees its slot at once.
        a.body().close();
        b.body().close();
        awaitOpenStreams(0);
    }

    @Test
    void aSaleNeverWarmedUpStreamsZeroAndTheNumberOfWatchedSalesIsCapped() throws Exception {
        BlockingQueue<String> s1 = new LinkedBlockingQueue<>();
        HttpResponse<Stream<String>> one = open(8, s1);
        assertThat(s1.poll(5, TimeUnit.SECONDS)).isEqualTo("{\"stock\":0}");
        HttpResponse<Stream<String>> two = open(9, new LinkedBlockingQueue<>());
        assertThat(two.statusCode()).isEqualTo(200);
        // max-sales is 2 here: a third distinct sale is refused, so clients cannot multiply Redis reads.
        // (max-subscribers is also 2, so the third sale is asked for through the feeds directly.)
        assertThat(meters.find("flashsale.stock.feeds").gauge().value()).isEqualTo(2.0);
        assertThatThrownBy(() -> feeds.feed(10)).isInstanceOf(StockFeeds.TooManySales.class);
        assertThat(feeds.feed(8)).as("an already watched sale is still served").isNotNull();
        one.body().close();
        two.body().close();
        awaitOpenStreams(0);
    }

    @Test
    void invalidSaleIdsAreRejected() throws Exception {
        assertThat(open(0, new LinkedBlockingQueue<>()).statusCode()).isEqualTo(400);
        assertThat(open(-3, new LinkedBlockingQueue<>()).statusCode()).isEqualTo(400);
    }

    @Test
    void theServiceRedisUserCanOnlyReadStock() {
        RedisStandaloneConfiguration config = new RedisStandaloneConfiguration(
                AclRedis.CONTAINER.getHost(), AclRedis.CONTAINER.getMappedPort(6379));
        config.setUsername(AclRedis.SERVICE_USER);
        config.setPassword("test-service-password");
        LettuceConnectionFactory factory = new LettuceConnectionFactory(config);
        factory.afterPropertiesSet();
        StringRedisTemplate asService = new StringRedisTemplate(factory);
        try {
            AclRedis.admin().opsForValue().set("sale:7:stock", "3");
            assertThat(asService.opsForValue().get("sale:7:stock")).isEqualTo("3");
            assertThatThrownBy(() -> asService.opsForValue().set("sale:7:stock", "100")).hasStackTraceContaining("NOPERM");
            assertThatThrownBy(() -> asService.opsForValue().get("sale:7:buyers")).hasStackTraceContaining("NOPERM");
            assertThatThrownBy(() -> asService.opsForValue().get("session:x")).hasStackTraceContaining("NOPERM");
        } finally {
            factory.destroy();
        }
    }
}
