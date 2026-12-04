package com.flashsale.sale;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Spring Security's observations are off (the largest instrumentation cost under load, docs/performance.md);
 * the HTTP request observation, which feeds the latency metrics and the trace, stays on.
 * Same setup as RedisScriptsTest, so the Spring context is shared.
 */
@SpringBootTest(properties = {"spring.kafka.admin.auto-create=false"})
class ObservationConfigTest {

    @DynamicPropertySource
    static void redisProperties(DynamicPropertyRegistry registry) {
        AclRedis.register(registry);
    }

    @MockitoBean
    KafkaTemplate<String, String> kafka;

    @Autowired
    ObservationRegistry observations;

    @Test
    void springSecurityObservationsAreOffAndHttpObservationsOn() {
        // A disabled observation is created as a no-op.
        assertThat(Observation.createNotStarted("spring.security.filterchains", observations).isNoop()).isTrue();
        assertThat(Observation.createNotStarted("spring.security.authentications", observations).isNoop()).isTrue();
        assertThat(Observation.createNotStarted("spring.security.http.secured.requests", observations).isNoop()).isTrue();
        assertThat(Observation.createNotStarted("http.server.requests", observations).isNoop()).isFalse();
    }
}
