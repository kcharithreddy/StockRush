package com.flashsale.order;

import com.flashsale.order.admin.SaleAdminService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Warm-up never overwrites live stock. Replays the counterexample the TLA+ model found
 * (specs/StockRush.tla, docs/formal-model.md): with a winner's order still in Kafka, stock recomputed from
 * PostgreSQL alone is one unit too high, and the sale oversells.
 */
class WarmupTest extends IntegrationTest {

    @Autowired
    SaleAdminService admin;

    @Test
    void firstWarmupSetsStockFromTheDatabase() {
        insertOrder(1, UUID.randomUUID(), "PAID", 1);
        insertOrder(1, UUID.randomUUID(), "CANCELLED", 1);

        assertThat(admin.warmup(1).stock()).isEqualTo(99);   // seeded total 100, one unit held
        assertThat(redis.opsForValue().get("sale:1:stock")).isEqualTo("99");
    }

    @Test
    void warmupDuringALiveSaleLeavesTheStockAlone() {
        // Two winners took units in Redis (100 -> 98); only the first one's order has reached PostgreSQL yet.
        AclRedis.admin().opsForValue().set("sale:1:stock", "98");
        insertOrder(1, UUID.randomUUID(), "PENDING_PAYMENT", 1);

        // The old warm-up set 100 - 1 = 99 here: one unit created from nothing, then sold twice.
        assertThat(admin.warmup(1).stock()).isEqualTo(98);
        assertThat(redis.opsForValue().get("sale:1:stock")).isEqualTo("98");
        // The window is still (re)applied.
        assertThat(redis.opsForValue().get("sale:1:window")).isNotNull();
    }

    @Test
    void resetStillStartsTheSaleOver() {
        AclRedis.admin().opsForValue().set("sale:1:stock", "3");
        insertOrder(1, UUID.randomUUID(), "PAID", 1);

        assertThat(admin.reset(1).stock()).isEqualTo(100);   // reset deletes the orders and the stock first
        assertThat(redis.opsForValue().get("sale:1:stock")).isEqualTo("100");
    }
}
