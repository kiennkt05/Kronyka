# ADR-005 · Cache immutable auction inputs and optional terminal details

**Implemented and verified for the four-CPU benchmark.** The integration uses
[B06 v0.2](../02-reliability/NOTIFICATION-CONTRACT.md).

## Context and decision

Repeated public price reads share five immutable inputs. Store start price, floor price,
step decrement, step interval and start time under
`<namespace>:dutch-price-params:v1:<auction_id>`. Use separate namespaces across
deployments and after a database reset. Recompute price for each request using the
domain calculator. A price step and a Vickrey phase boundary need no event.
The dedicated `AuctionReads` service handles all three public queries. Keep live details,
visibility, filtered pages, counts, writes and settlement in PostgreSQL.
Exclude credentials, salts, hidden bids, negative lookups and caller-specific data.

Expiry is 540–600 seconds by default with jitter for load spreading. This is a retention
policy for immutable terms. A mutable view would need its own maximum age from read
start, capped by its next phase boundary. No mutable view is enabled.

The terminal flag additionally enables `<namespace>:terminal-detail:v1:<auction_id>`.
Only a committed SOLD Dutch row or SETTLED Vickrey row qualifies. V2 disallows
cancellation, another sale or a new commitment after these results. Its settlement
worker returns a no-op for an already settled auction. The stored projection contains
only public source fields. The DTO resolves status when responding and obtains the
Vickrey count separately. CANCELLED and EXPIRED always use PostgreSQL. Default
this extra lookup off until terminal-key reuse pays for probing every active detail.
Any client-specific representation would need separate access control and keys.

## B06 after-commit matrix

The publishing process calls `AuctionCacheInvalidator` with only `auctionId` and
`changeType`. No revision is available. Delivery is synchronous after commit, at most
once, without retries. Rollback, refusal and no-op emit nothing. Every event preserves
immutable price terms. DEL below operates on the optional shared terminal key.

| Change | Redis action | Rule |
|---|---|---|
| AUCTION_CREATED | None | No lists or negative lookups cached. |
| AUCTION_CANCELLED | DEL | Keep cancelled detail in PostgreSQL. |
| BID_COMMITTED | None | Read the current count from DB, including after recommit. |
| BID_REVEALED | None | No private bid values or live detail in Redis. |
| DUTCH_PURCHASED | DEL | Refill from a committed SOLD row. |
| VICKREY_SETTLED | DEL | Refill from a committed SETTLED row, including no winner. |

There is zero additional cache staleness for mutable fields. A read overlapping a
commit may return its earlier database snapshot. It cannot retain that live value
in Redis. An in-flight transaction bypasses both caches. Loss of a notification
cannot restore a previous active state. A delayed or duplicate DEL may discard
a valid refill. A delivery failure increments `kronyka.auction.change.publish.failures`
without reversing the purchase. There is no process-local copy. Change the namespace
after restoring a database or changing immutable fields or serialization.

## Alternatives and consequences

Caching full responses would freeze price steps. A TTL alone permits stale fills and a
delete alone can race a reader. For future mutable entries, advance a shared generation
and delete atomically after commit. Publish a load only if its observed generation still
matches, with remaining TTL measured from load start. Duplicates and delayed events
can evict again. Lost events require bounded expiry. B06 has no guaranteed monotonic
revision. The test model uses ten logical ticks only to demonstrate these properties.

Each adapter limits concurrent database reads to at most half the Hikari pool
(minimum one, two in the overlay). Previously a cold price key occupied a slot
during the Redis recheck and publication. Slow Redis operations could therefore
cause HTTP 503/2013 even when both database slots were idle.

For prices, track up to 32 distinct in-flight keys per JVM through publication.
Each key admits up to 32 followers, including when all key slots are occupied.
Only the leader rechecks Redis. Both Redis calls run outside the database limit.
On a failed Redis read skip publication. Hits need neither a flight nor a DB slot.
If both DB slots are in use, allow up to 16 queued loads to wait up to 200 ms
using a fair semaphore. This queue absorbs brief bursts without opening more
connections. These are provisional limits. They do not bound total request time.

Distinct price leaders can share one read-only transaction. While a loader
is waiting for a DB slot or Hikari connection, other leaders can add their IDs.
Once the connection is available the loader seals the group, then uses one
Exposed SQL query for at most 32 IDs by default. There is no deliberate batching
delay. The next group can start during execution. Per-ID validation preserves
the missing and non-Dutch errors. Redis publication stays independent per key.
The maximum wait for a joining leader is 3 seconds. A caller that leaves
before the group is sealed removes its ID. A transaction failure fails the
whole group and releases the slot. Writes and enclosing transactions bypass this path.

After 200 ms a same-key follower may try an independent load under the same
DB limit. Reuse a completed result before and after queueing. The same-key
timeout alone is not a rejection. Count each
503/2013 once by reason, including followers of a failed leader. Monitor active
loads, queued reads and flights separately. See the [settings and counter
definitions](../../DUTCH_PRICE_CACHE.md).

The terminal adapter has a bounded 200 ms wait, 32 waiting followers per JVM and
503/2014 on saturation. A warm terminal lookup bypasses the
waiter queue even while another local request is loading that key. On a miss,
only the leader rechecks Redis. Followers can reuse a SOLD or SETTLED result
directly. Otherwise each takes a fresh database snapshot under the same load
limit. A Redis read failure skips the recheck and write. The two limits are separate.
With a five-connection pool they leave one connection outside these two limits.
Ordinary uncached reads and writes still compete for the shared pool.

The 100 ms Redis socket and pool waits apply to individual operations. They
do not bound total HTTP latency. The 540–600 s retention window keeps the small
hot set across repeated reads with staggered expiry. It has no role in phase
correctness and remains tunable pending representative traffic. Monitor Redis
`expired_keys` and `evicted_keys` separately from explicit invalidations.

## Retention decision and operating evidence

Keep the 600 s ceiling and subtract up to 60 s per write. The shortest
retention exceeds the 30 s warm-up and 60 s work window, so normally a reused
key survives the measurement. Spreading expiration reduces synchronized misses
when many auctions are seeded together. The ceiling limits idle retention.
This is a conservative operating choice. No experiment established an optimal
TTL or measured reuse over a full day. Revisit with key reuse intervals,
evictions, memory and database load before changing it.

In [Phase 4](../03-scalability/kaggle-calibration-2026-12-17/RESULTS.md) at
500 GET/s, repeating a single key needed a median two database loads per run
with caching. Unique keys required 30,001. Their P95 rose from 3.15 to 3.96 ms.
Increasing retention would not help one-time lookups. Keep the optional detail
cache off. PostgreSQL-only reads remain the rollback path. The two cache
outages induced 16 failed Redis operations but only five fallback loads.
Keep timeouts and queue limits at the [reviewed values](../03-scalability/PHASE5.md).

See [cache measurements](../../DUTCH_PRICE_CACHE.md) and [verification](../03-scalability/QA.md).
