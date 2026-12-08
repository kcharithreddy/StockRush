------------------------------ MODULE StockRush ------------------------------
(***************************************************************************)
(* The buy protocol of StockRush, as the code implements it:               *)
(*   buy.lua reserves a unit in Redis (stock - 1, user into buyers),       *)
(*   sale-service publishes the order event to Kafka and compensates       *)
(*   (stock + 1, user out of buyers) if the send fails, also late,         *)
(*   order-service writes the order idempotently                           *)
(*   (INSERT ... ON CONFLICT DO NOTHING, UNIQUE (sale_id, user_id)),        *)
(*   the buyer pays, or the payment timeout cancels the order and only     *)
(*   then returns the unit to Redis.                                       *)
(* TLC checks every interleaving of these steps for a small sale.          *)
(* See docs/formal-model.md.                                               *)
(***************************************************************************)
EXTENDS Naturals, FiniteSets

CONSTANTS
    Users,               \* buyers in the model, e.g. {u1, u2, u3}
    Total,               \* units in the sale
    WarmupOverwritesStock, \* TRUE: warm-up as first written (stock := Total - held orders); FALSE: as fixed
    RedisMayLoseWrites   \* TRUE: Redis may lose an acknowledged write (host power loss, appendfsync everysec)

VARIABLES
    stock,       \* Redis sale:{id}:stock
    buyers,      \* Redis sale:{id}:buyers
    attempt,     \* per user, the buy request: "idle" | "sending" | "timedOut" | "won" | "toldRetry"
    kafka,       \* users whose order event is on order-created
    orders,      \* per user, the order row: "none" | "PENDING" | "PAID" | "CANCELLED"
    restoreDue   \* users whose order was cancelled and whose unit is not yet back in Redis

vars == <<stock, buyers, attempt, kafka, orders, restoreDue>>

Held == {u \in Users : orders[u] \in {"PENDING", "PAID"}}

\* Units taken from Redis that are not (yet) a held order: a send under way, or an event not yet consumed.
InFlight == {u \in Users : attempt[u] \in {"sending", "timedOut"}}
            \cup {u \in kafka : orders[u] = "none"}

Init ==
    /\ stock = Total
    /\ buyers = {}
    /\ attempt = [u \in Users |-> "idle"]
    /\ kafka = {}
    /\ orders = [u \in Users |-> "none"]
    /\ restoreDue = {}

\* buy.lua, one atomic step: not a buyer yet and stock left -> take a unit, remember the buyer.
Reserve(u) ==
    /\ attempt[u] = "idle"
    /\ u \notin buyers
    /\ stock > 0
    /\ stock' = stock - 1
    /\ buyers' = buyers \cup {u}
    /\ attempt' = [attempt EXCEPT ![u] = "sending"]
    /\ UNCHANGED <<kafka, orders, restoreDue>>

\* Kafka acknowledges within 2 s: the buyer is told 202.
SendAcked(u) ==
    /\ attempt[u] = "sending"
    /\ kafka' = kafka \cup {u}
    /\ attempt' = [attempt EXCEPT ![u] = "won"]
    /\ UNCHANGED <<stock, buyers, orders, restoreDue>>

\* compensate(): the unit goes back and the buyer may try again.
GiveBack(u) ==
    /\ stock' = stock + 1
    /\ buyers' = buyers \ {u}
    /\ attempt' = [attempt EXCEPT ![u] = "idle"]

\* Kafka rejects or fails the send: buyer told 503 TRY_AGAIN.
SendFailed(u) ==
    /\ attempt[u] = "sending"
    /\ GiveBack(u)
    /\ UNCHANGED <<kafka, orders, restoreDue>>

\* No answer within 2 s: buyer told 503 TRY_AGAIN while the send is still pending.
SendTimedOut(u) ==
    /\ attempt[u] = "sending"
    /\ attempt' = [attempt EXCEPT ![u] = "timedOut"]
    /\ UNCHANGED <<stock, buyers, kafka, orders, restoreDue>>

\* The pending send succeeds late: the order is created; a retry by the buyer gets ALREADY_BOUGHT.
LateSuccess(u) ==
    /\ attempt[u] = "timedOut"
    /\ kafka' = kafka \cup {u}
    /\ attempt' = [attempt EXCEPT ![u] = "toldRetry"]
    /\ UNCHANGED <<stock, buyers, orders, restoreDue>>

\* The pending send fails late: compensate then.
LateFailure(u) ==
    /\ attempt[u] = "timedOut"
    /\ GiveBack(u)
    /\ UNCHANGED <<kafka, orders, restoreDue>>

\* order-service writes the order. Kafka may deliver an event again; UNIQUE (sale_id, user_id) with
\* ON CONFLICT DO NOTHING makes every repeat a no-op, which is why one step covers all deliveries.
Consume(u) ==
    /\ u \in kafka
    /\ orders[u] = "none"
    /\ orders' = [orders EXCEPT ![u] = "PENDING"]
    /\ UNCHANGED <<stock, buyers, attempt, kafka, restoreDue>>

Pay(u) ==
    /\ orders[u] = "PENDING"
    /\ orders' = [orders EXCEPT ![u] = "PAID"]
    /\ UNCHANGED <<stock, buyers, attempt, kafka, restoreDue>>

\* Payment timeout, first half: the cancel is committed in PostgreSQL ...
Cancel(u) ==
    /\ orders[u] = "PENDING"
    /\ orders' = [orders EXCEPT ![u] = "CANCELLED"]
    /\ restoreDue' = restoreDue \cup {u}
    /\ UNCHANGED <<stock, buyers, attempt, kafka>>

\* ... second half: only then the unit goes back to Redis. The buyer stays in buyers (one attempt per user).
RestoreUnit(u) ==
    /\ u \in restoreDue
    /\ stock' = stock + 1
    /\ restoreDue' = restoreDue \ {u}
    /\ UNCHANGED <<buyers, attempt, kafka, orders>>

\* order-service dies between the two halves: the unit is never returned (Redis one unit low, an undersell).
CrashBeforeRestore(u) ==
    /\ u \in restoreDue
    /\ restoreDue' = restoreDue \ {u}
    /\ UNCHANGED <<stock, buyers, attempt, kafka, orders>>

\* An admin runs warm-up, at any moment, also during a live sale.
\* As first written it overwrote the stock with Total - (orders already in PostgreSQL), which misses winners whose
\* events are still in Kafka: TLC finds an oversell (StockRush_OldWarmup.cfg). As fixed (SaleAdminService), it only
\* sets stock that Redis does not have yet (SET NX), so live stock is left alone.
Warmup ==
    /\ stock' = IF WarmupOverwritesStock
                    THEN (IF Total > Cardinality(Held) THEN Total - Cardinality(Held) ELSE 0)
                    ELSE stock
    /\ UNCHANGED <<buyers, attempt, kafka, orders, restoreDue>>

\* Host power loss: a reservation Redis had acknowledged never reached its append-only file.
LoseReservation(u) ==
    /\ RedisMayLoseWrites
    /\ u \in buyers
    /\ stock' = stock + 1
    /\ buyers' = buyers \ {u}
    /\ UNCHANGED <<attempt, kafka, orders, restoreDue>>

Next ==
    \/ \E u \in Users :
          \/ Reserve(u) \/ SendAcked(u) \/ SendFailed(u) \/ SendTimedOut(u)
          \/ LateSuccess(u) \/ LateFailure(u) \/ Consume(u) \/ Pay(u) \/ Cancel(u)
          \/ RestoreUnit(u) \/ CrashBeforeRestore(u) \/ LoseReservation(u)
    \/ Warmup

\* order-service keeps consuming: an event on order-created is eventually written.
Spec == Init /\ [][Next]_vars /\ \A u \in Users : WF_vars(Consume(u))

-----------------------------------------------------------------------------
TypeOK ==
    /\ stock \in Nat
    /\ buyers \subseteq Users
    /\ attempt \in [Users -> {"idle", "sending", "timedOut", "won", "toldRetry"}]
    /\ kafka \subseteq Users
    /\ orders \in [Users -> {"none", "PENDING", "PAID", "CANCELLED"}]
    /\ restoreDue \subseteq Users

\* The headline guarantee: never more orders holding a unit than there are units.
NoOversell == Cardinality(Held) <= Total

\* Stronger: every unit is in Redis, in flight, held by an order, or on its way back. A crash may lose a unit
\* (an undersell); nothing may ever create one. This implies NoOversell.
UnitsNeverCreated ==
    stock + Cardinality(InFlight) + Cardinality(Held) + Cardinality(restoreDue) <= Total

\* Nobody holds two units: no buyer has an order and a reservation under way at the same time.
OneUnitPerBuyer == \A u \in Users : ~(u \in Held /\ u \in InFlight)

\* Every buyer told 202 eventually has an order.
WinnersGetOrders == \A u \in Users : (attempt[u] = "won") ~> (orders[u] /= "none")
=============================================================================
