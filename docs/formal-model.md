# Formal model: proving the buy protocol cannot oversell

Load tests and chaos tests run the real system, but they only see the timings that happen to occur. **[`specs/StockRush.tla`](../specs/StockRush.tla)** is a model of the buy protocol in TLA+. The **TLC model checker** explores *every* possible interleaving of its steps for a small sale (every order of buys, Kafka acknowledgements, timeouts, late outcomes, duplicate deliveries, payments, payment timeouts and crashes) and checks the guarantees in each reachable state.

## What is modelled

Each step is one atomic action, taken from the code:

| Action in the model | In the code |
| :-- | :-- |
| `Reserve(u)` | `buy.lua`: not a buyer yet and stock left → `DECR` stock, `SADD` buyer (one atomic script) |
| `SendAcked(u)` | the Kafka send is acknowledged within 2 s → `202` |
| `SendFailed(u)` | Kafka rejects or fails the send → compensate (`INCR` stock, `SREM` buyer) → `503 TRY_AGAIN` |
| `SendTimedOut(u)` | no answer within 2 s → `503 TRY_AGAIN` while the send is still pending |
| `LateSuccess(u)` / `LateFailure(u)` | the pending send ends later: the order is created, or the unit is compensated (`compensateIfEventuallyFails`) |
| `Consume(u)` | order-service: `INSERT … ON CONFLICT DO NOTHING` with `UNIQUE (sale_id, user_id)`, so a redelivered event is a no-op. A record parked on the dead-letter topic and replayed later is just this step happening late. |
| `Pay(u)` | `PENDING_PAYMENT` → `PAID` |
| `Cancel(u)` then `RestoreUnit(u)` | payment timeout: the cancel is committed first, and the unit goes back to Redis after |
| `CrashBeforeRestore(u)` | order-service dies between the two: the unit is never returned |
| `Warmup` | an admin runs warm-up at any moment, including during a live sale |
| `LoseReservation(u)` | optional: a host power loss makes Redis lose an acknowledged reservation (`appendfsync everysec`) |

## What is checked

| Property | Meaning |
| :-- | :-- |
| `NoOversell` | never more orders holding a unit (`PENDING_PAYMENT`/`PAID`) than units in the sale |
| `UnitsNeverCreated` | every unit is in Redis, in flight, held by an order, or on its way back. A crash may lose a unit (an undersell, which reconciliation reports as `redis_low`); nothing may ever create one. This is stronger than `NoOversell`. |
| `OneUnitPerBuyer` | nobody holds an order and a reservation at the same time |
| `WinnersGetOrders` | liveness: every buyer told `202` eventually gets an order, provided order-service keeps consuming |

## Results

TLC 2.19 (TLA+ tools 1.7.4):

| Configuration | Result |
| :-- | :-- |
| `StockRush.cfg`: the system as built, warm-up allowed at any moment; 3 buyers, 2 units | **no violation**: all 1,483 reachable states, up to 19 steps deep |
| The same with 4 buyers, 3 units | **no violation**: 25,401 states |
| `StockRush_OldWarmup.cfg`: warm-up as first written | **oversell found** (below), **fixed** |
| `StockRush_PowerLoss.cfg`: Redis loses an acknowledged write | **oversell found**: a known limit (below) |

## The bug it found: warm-up during a live sale

Warm-up first set `stock := total − orders holding a unit in PostgreSQL`. Writing the model made it obvious that this count misses **winners whose order events are still in Kafka**. TLC produced this sequence for a 2-unit sale:

| Step | What happens | Redis stock | Orders holding a unit |
| :-- | :-- | :-: | :-: |
| 1 | u1 wins; its order is written | 1 | 1 |
| 2 | u2 wins; its order is **still in Kafka** | 0 | 1 |
| 3 | **an admin runs warm-up**: 2 − 1 held = **1** | **1** | 1 |
| 4 | u2's order is written | 1 | 2 |
| 5 | u3 wins the "extra" unit; its order is written | 0 | **3** |

**3 orders for 2 units.** None of the load or chaos tests could have found this: none of them runs warm-up in the middle of a sale. But warm-up is an ordinary admin call, and it is easy to run against a live sale. The README even said to warm up a running stack.

**Fix** (`SaleAdminService.warmup`): warm-up only sets the stock when Redis has none (`SET NX`); the window and waiting room are still applied. With that, the model lets an admin run warm-up at **any** moment and TLC finds no violation. `WarmupTest` replays the counterexample against the real code, and I checked that it fails with the old warm-up (it finds 99 where 98 is right). Reset still works, because it deletes the stock before warming up.

## The known limit it confirms: host power loss

Redis answers a buyer after writing the reservation to its append-only file, but flushes that file to disk once a second (`appendfsync everysec`). If the **whole machine** loses power, the last second of reservations can vanish while their buyers were already told `202`. TLC shows the lost unit being sold again. This matches the limit stated in the [chaos test results](chaos-results.md): a killed Redis *process* loses nothing (the chaos tests proved that), but a power cut can. The reconciliation job detects it as `redis_high`. Closing it would take `appendfsync always`, which costs latency, or a Redis replica acknowledging every write (`WAIT`).

## What the model leaves out

- **Several sales:** sales share no stock, so one sale is the whole story.
- **The waiting room and rate limits:** they only add preconditions to `Reserve`. They can refuse a buyer, never create a unit.
- **Redis losing its data completely:** for example, a volume deleted. Re-warming then starts from PostgreSQL, so wait until order-service has no consumer lag first (the Grafana panel shows it); otherwise the same in-flight gap as the old warm-up applies.
- **Exact time:** the 2 s send timeout and the 10-minute payment timeout appear only as "may happen at any moment", which covers every timing.

## Run it

TLC needs Java 11+ and the TLA+ tools jar (the same file and checksum CI uses):

```bash
curl -fsSL -o tla2tools.jar https://github.com/tlaplus/tlaplus/releases/download/v1.7.4/tla2tools.jar
```
```bash
echo "936a262061c914694dfd669a543be24573c45d5aa0ff20a8b96b23d01e050e88  tla2tools.jar" | sha256sum -c -
```
```bash
cd specs && java -cp ../tla2tools.jar tlc2.TLC -deadlock -workers auto -config StockRush.cfg StockRush.tla
```

`-deadlock` tells TLC that a sale which has ended (everything sold and paid) is a normal final state, not an error. CI runs all three configurations on every pull request: the system as built must pass, and both known-bad variants must still produce a counterexample, so the model can never quietly become too weak to catch anything.
