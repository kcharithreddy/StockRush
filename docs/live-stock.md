# Live stock updates

The shop page shows the remaining stock the moment it changes. Before, every open page asked `GET /sales/{id}/stock` every 2 seconds. Now each page opens **one** connection and the server pushes changes to it (Server-Sent Events, `GET /sales/{id}/stock/stream`).

How it works:

- A small separate service, **stream-service** (Spring WebFlux on Netty), reads each watched sale's stock from Redis every 200 ms and pushes it to that sale's viewers only when it changed.
- Redis load is one `GET` per watched sale per 200 ms per instance, whether 10 or 2,000 people are watching.
- A new viewer gets the current value at once, and a keep-alive comment every 15 s keeps idle connections open through proxies.
- A stream ends after 30 minutes and the browser reconnects by itself.
- If the stream is refused or keeps failing, the page **falls back to polling** on its own.

## Why it is a separate service: the first version took buying down

The first version served the streams from **sale-service**, the service that sells the units. It passed its own fan-out test: 2,000 viewers, 20,000 of 20,000 updates delivered. Then came the realistic test: **2,000 viewers watching while 20,000 buyers hit the same sale**.

| | Result |
| :-- | :-- |
| Viewers connecting | 800 of 2,000 got `502` while connecting |
| sale-service | **killed twice by the kernel for running out of memory** (each open stream held ~0.2 MB in a service already near its 512 MiB limit during a burst) |
| The buy burst | **0 winners, 20,000 errors**: there was no healthy sale-service left to sell |

Nothing was oversold, but **a crowd of viewers stopped all buying.** That must never happen, so the streams moved to their own service with its own memory limit, a **bulkhead**. sale-service is unchanged from before this feature.

## Sizing it from measurements, not guesses

Each open stream costs about **40 KB of container memory**. Much of that is the kernel's TCP buffers for the connection, which count against the container's limit and cannot be tuned away in Java. Three code and JVM fixes brought the per-stream cost down:

- **One shared heartbeat timer for all streams.** The first version had two timers per stream: the heartbeat and the 30-minute limit.
- **The serial garbage collector,** which suits a small heap and returns unused memory.
- **An explicit cap on Netty's off-heap buffers.**

Then the limits were set from measurements:

| Setup | Viewers | Result |
| :-- | --: | :-- |
| 256 MiB, first version | 2,000 | all updates delivered, but memory peaked at 254 MiB (at the limit) |
| 256 MiB, first version | 5,000 | killed for running out of memory |
| 256 MiB, after the fixes | 2,000 | 10,000 / 10,000 updates, peak 235 MiB |
| 256 MiB, after the fixes | 4,000 | killed for running out of memory |
| 320 MiB, **cap 2,000** | 3,000 | **2,000 streamed** (10,000 / 10,000 updates, worst 414 ms), **1,000 refused with `503`**, so those pages poll; peak 252 MiB, no kill |
| 320 MiB, cap 2,000 | 2,000 + a 20,000-buyer burst | 100 winners, 0 errors; but stream-service peaked at **305 MiB (95%)** |
| **384 MiB, cap 2,000** (the setting kept) | **2,000 + a 20,000-buyer burst** | **100 winners, 0 errors**; every viewer ended on stock 0; stream-service peak **253 MiB (66%)**; sale-service 414–424 MiB, as without viewers; **no kills** |

**Kept:** 384 MiB per instance and at most **2,000 streams per instance** (`STOCK_STREAM_MAX_SUBSCRIBERS`). A viewer beyond the cap gets `503` and the page polls instead. That is degraded but safe, and the service is never killed. **For more viewers, run more instances.** The service keeps no state, so Nginx can spread viewers across replicas the same way it spreads buyers across sale-1 and sale-2.

## Measured delivery

- **Fan-out test:** `loadtest/stock-stream.mjs`, with 2,000 viewers and 10 purchases 1.5 s apart.
  - Every viewer saw every change: **20,000 of 20,000 deliveries**.
  - Delivery took 130–540 ms from the start of the buy request, typically 100–300 ms. That covers the buy itself plus up to one 200 ms check interval.
- **In a browser:**
  - A stock change appeared on the page in **384 ms** without a reload.
  - Over 8 seconds the page made **1 request (the stream) and 0 polls.** The old page made 4 requests per 8 seconds, or 1,000 requests per second for 2,000 open pages.
  - With stream-service stopped, the page **switched to polling by itself** and showed the next change 2.8 s later.

## Safeguards

- **Per IP:** at most 20 open streams through Nginx (`infra/nginx-streamlimit.conf`, answered with `429`), enough for many tabs or a shared office address. Load-test mode turns it off.
- **Per instance:** at most 2,000 streams, and at most **100 distinct sales** watched at once. Without that second limit, asking for many sale ids would multiply Redis reads.
- **Redis account:** `stream-service` may `GET` keys matching `sale:*:stock` and nothing else (`infra/redis/users.acl.template`). A test checks that writing, or reading any other key, is refused.
- **Monitoring:** long-lived streams are not recorded as HTTP request timings, because they would wreck the latency percentiles. `flashsale.stock.streams` counts open streams instead; it is the **Live stock viewers** panel in Grafana. The `LiveStockDown` alert (a warning) fires if the service is down for 2 minutes. Buying does not depend on it.
- **Shutdown:** streams are closed first, so browsers reconnect to another instance instead of holding the shutdown up.
- **TLS:** the test verifies the local certificate (`NODE_EXTRA_CA_CERTS`); it does not skip the check.

## Run the fan-out test

```bash
docker compose -f docker-compose.yml -f docker-compose.loadtest.yml up -d
```
```bash
set -a; . ./.env; set +a
```
```bash
curl -X POST -H "Authorization: Bearer $(scripts/token.sh shopadmin)" localhost:8090/admin/sales/1/reset
```
```bash
docker run --rm --network host -e LOADTEST_JWT_SECRET -e NODE_EXTRA_CA_CERTS=/tls/ca.crt -e VIEWERS=2000 -e BUYS=10 \
  -v "$PWD/loadtest:/scripts:ro" -v "$PWD/infra/tls:/tls:ro" node:22-alpine node /scripts/stock-stream.mjs
```

`WATCH_SECONDS=45`, without buys, keeps the viewers open while you run `flash-sale.js` in another terminal: the "viewers during a buy burst" test above. Go back to normal mode with `docker compose up -d`.
