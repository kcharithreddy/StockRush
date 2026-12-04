# Performance: measure first, then optimise

The plan was to split the hot Redis stock key across shards, the classic fix for "every buyer hits one key". Before building it, I measured where the time actually goes during a flash sale. The answer changed the plan.

## Method

All numbers come from one 4-vCPU machine that runs the whole stack *and* k6. Absolute numbers vary between sessions, so only rows measured side by side should be compared.

- **Workload:** `loadtest/flash-sale.js` (20,000 buy attempts from 1,000 virtual users, 100 units), in load-test mode with 10% trace sampling.
- **Per run:** the sale-service containers are recreated with the variant under test. A warm-up burst runs first and is discarded, then one burst is measured.
- **Variants alternate** (A, B, A, B, …), so drift on the machine hits both equally.
- **Every run must sell exactly 100 units.** All of them did, including the runs where instances were being killed.

## 1. Where is the bottleneck?

Peak CPU per container during a burst (100% = one core):

| Container | Peak CPU |
| :-- | --: |
| kafka | 184% |
| sale-2 | 154% |
| sale-1 | 144% |
| k6 (load generator) | 94% |
| nginx | 29% |
| order-service | 22% |
| tempo | 16% |
| **redis** | **9.5%** |
| postgres | 7% |

Redis's own counters for the same burst: 20,454 `EVALSHA` calls at **12.3 µs each**, about 0.25 s of Redis time spread over a 20 s burst. Redis runs commands on one thread, so splitting the stock key across shards *inside* one Redis gains nothing, and Redis is nowhere near its limit anyway. **Sharding was dropped:** it would add complexity for no measurable gain at this scale. The real bottleneck is the Java sale-service.

Open question: the Kafka broker peaks at ~1.8 cores although only 100 records are produced per burst. It does not limit throughput (buy latency is set by sale-service), but it is worth a closer look.

## 2. Profile of sale-service

Java Flight Recorder (built into the JVM) recorded both instances during a measured burst. It ran in `default` settings with 256-frame stacks: Spring's request stacks are deeper than the default 64 frames, and truncated stacks hide which code is running.

Share of CPU samples whose stack passes through each area. A stack can pass through several, so the shares overlap:

| Area | Share |
| :-- | --: |
| Spring Security filters | 18.8% |
| Tomcat HTTP | 18.7% |
| **Metrics/observation (Micrometer)** | **17.5%** |
| **Tracing (OpenTelemetry)** | **12.1%** |
| JWT verification | 6.0% |
| StockRush's own code | 4.3% |
| Netty I/O | 3.0% |
| Redis client (Lettuce) | 2.5% |
| Crypto, regex, logging, JSON | ≤ 2% each |

**Instrumentation cost more CPU than the buy logic itself.** The hottest leaf methods were Micrometer looking meters up by their tags on every request: `ImmutableTag.equals`, `Tags.hashCode`, tag sorting, `MeterRegistry.registerMeterIfNecessary`, `DefaultMeterObservationHandler.onEvent`. They traced back to **Spring Security's observations**. Spring Security records about 5 observations per request (filter chain before/after, authenticate, authorize, secured request) plus an *event for every filter* in the chain, and each one becomes a timer or counter lookup plus a span.

## 3. Experiments

### Spring Security observations off — kept

`management.observations.enable."[spring.security]": false` in both services. The security checks are unchanged; only the recording stops. The HTTP request observation (latency metrics, the trace's root span) stays.

| Pair | Before: req/s, p95 | After: req/s, p95 |
| :-- | :-- | :-- |
| 1 | 686, 2.38 s | 974, 2.25 s |
| 2 | 982, 2.45 s | 1,110, 2.20 s |
| 3 | 937, 2.12 s | 974, 1.86 s |

Better in every pair: **+4% to +13% throughput** (+42% in the first pair, probably noise) and **5–12% lower p95**. `ObservationConfigTest` fails if the setting is lost; I checked that by flipping it.

### Java 25 runtime with compact object headers — not adopted

Same jar, run on `eclipse-temurin:25-jre` with `-XX:+UseCompactObjectHeaders`. Variant B is Java 17 with security observations off.

| Variant | req/s | p95 | Peak memory |
| :-- | :-- | :-- | :-- |
| B: Java 17 | 1,377 / 1,259 / 1,065 | 1.67 / 1.54 / 1.67 s | 424 / 416 / 437 MiB |
| C: Java 25 | 1,345 / 1,259 / 1,019 | 1.34 / 1.43 / 2.14 s | 459 / 467 / 450 MiB |

There was no throughput gain, p95 was mixed, and the container used **30–40 MiB more** memory, not less. Worth revisiting with a tuned Java 25 setup; not worth switching for now.

### Virtual threads — rejected

Variant C plus `spring.threads.virtual.enabled=true`:

| Run | req/s | Unexpected answers | Peak memory |
| :-- | --: | --: | --: |
| 1 | 1,882 | 16,839 | 496 MiB |
| 2 | 1,021 | 15,985 | 489 MiB |
| 3 | 1,429 | 16,934 | 512 MiB (killed) |

With virtual threads, nothing limits how many requests run at once. Tomcat's 200-thread pool had been acting as a **bulkhead**. Without it, every request hit Redis and Kafka at the same moment, about 80% were refused, memory grew to the 512 MiB limit, and the kernel **killed the JVM 7 times** (Nginx answered `502`). Even then, exactly 100 units were sold every time. A bounded thread pool is the right model for this CPU-bound burst.

### Smaller heap (60% instead of 75% of the container) — rejected

| Variant | req/s | p95 | Peak memory |
| :-- | :-- | :-- | :-- |
| E: heap 60% | 853 / 1,156 / 1,215 | 2.31 / 1.90 / 1.81 s | 418 / 419 / 424 MiB |
| B: heap 75% | 1,228 / 1,388 / 1,084 | 1.40 / 1.15 / 2.03 s | 427 / 442 / 451 MiB |

It saved 10–25 MiB but cost about 13% throughput (more garbage collection). 75% stays.

## 4. Other findings

- **Memory headroom.** In a normal burst, sale-service peaks at about 450 MiB of its 512 MiB limit (88%). That is safe in normal operation: no out-of-memory kills happened outside the profiler and virtual-threads runs. But it is tight. Anything that adds per-request memory should be measured against this.
- **Cold start.** The first burst after an instance starts is handled worse: one run had 14 safe refusals and 99 winners, against 0 and 100 once warm, because the JIT has not compiled the hot path yet. In practice, instances start long before a sale and the admin warm-up happens before it opens. A Java AOT cache trained on real traffic is the future fix.
- **The profiler's own cost.** Flight Recorder in its detailed `profile` mode pushed sale-service past 512 MiB, and the kernel killed it. Under the 512 MiB limit, profile with the lighter `default` mode, or give the container more memory while profiling.

## Summary

| Idea | Measured result | Decision |
| :-- | :-- | :-- |
| Shard the Redis stock key | Redis at < 10% CPU, 12 µs per buy script | Dropped: not the bottleneck |
| Spring Security observations off | +4–13% throughput, 5–12% lower p95 | **Kept** |
| Java 25 + compact headers | No gain, +30–40 MiB | Not now |
| Virtual threads | 80% refusals, 7 out-of-memory kills | Rejected |
| Heap 60% | −13% throughput | Rejected |
