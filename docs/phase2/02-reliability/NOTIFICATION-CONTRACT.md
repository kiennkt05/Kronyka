# Committed-change notification contract (B06) — draft for agreement with Member 3

> Status: **draft for the day-1 meeting**. The publisher side (port, payload, after-commit delivery) is
> implemented and tested in isolation; it is not wired into the controller and scheduler until V1 is
> accepted. Nothing here changes without Member 3's review.

## Integration point

| Item | Where |
|---|---|
| Port (domain, framework-free) | `domain/event/AuctionChange.kt`: `AuctionChangePublisher.publish(change: AuctionChange)` |
| After-commit delivery | `infrastructure/transaction/AfterCommitPublisher.kt` |
| Default implementation | `infrastructure/event/LoggingAuctionChangePublisher.kt` (debug log only) |
| How Member 3 plugs in | provide an `AuctionChangePublisher` bean (the cache invalidator) in place of the default |
| Test double | `src/test/.../domain/event/RecordingAuctionChangePublisher.kt` |

## Payload: `AuctionChange`

| Field | Type | Meaning |
|---|---|---|
| `auctionId` | UUID | auction whose cached data is stale |
| `auctionType` | `DUTCH` / `VICKREY` | lets the consumer pick the affected cache entries |
| `type` | `AuctionChangeType` | see coverage below |
| `auctionVersion` | Long or null | stored auction version after the write, when the write knows it; see open question 1 |

No bid amounts, hashes, salts, bidder identities, tokens or credentials are included.

## Coverage

| Write | Entry point | Change type | `auctionVersion` |
|---|---|---|---|
| Create Vickrey / Dutch auction | HTTP | `CREATED` | 0 |
| Cancel auction | HTTP | `CANCELLED` | stored version (Dutch: incremented; Vickrey: unchanged at V0) |
| First commit or recommit | HTTP | `BID_COMMITTED` (changes `total_commitments`) | null |
| Reveal | HTTP | `BID_REVEALED` | null |
| Dutch purchase | HTTP | `DUTCH_PURCHASED` | stored version (incremented) |
| Vickrey settlement | scheduler | `VICKREY_SETTLED`, only from the attempt that wrote the settlement (a duplicate or late attempt is a no-op and announces nothing) | null |

**Not covered, because no write happens:** a Vickrey auction moving from commit to reveal to expired,
a Dutch auction expiring, and the falling Dutch price. Responses compute these from the current time at
read time. A cache must not store them for longer than it accepts being wrong (short TTL), or must
recompute them on read.

## Delivery semantics

| Property | Behaviour |
|---|---|
| Trigger | only after the write's transaction commits; never on rollback or on a failed write |
| Where | in the application instance that committed the write, on the request or scheduler thread, after commit |
| Failure | a publisher exception is logged and swallowed; the committed write still succeeds for the caller |
| Guarantee | best-effort, at most once. A crash between commit and publication loses the notification. Not exactly-once, not durable |
| Order | in commit order within one instance; no ordering across instances |
| Multi-instance | each instance publishes only its own writes. Invalidating caches on other instances (or a shared cache) is the consumer's job, e.g. by broadcasting |

Consequence for the cache: stale entries must be bounded by a TTL (and/or a version check), because a
notification can be lost. A minimal durable outbox is possible later if the agreed freshness target and
failure tests require it.

## Open questions for the meeting

1. Should Vickrey writes increment `auction.version`, so every notification carries a revision? It is
   visible in the API (`version` in auction details) — team decision.
2. Is `BID_REVEALED` needed? No current response field depends on reveals; it is cheap to keep.
3. Freshness target for cached auction details and lists (drives the TTL).
4. Does Member 3 need anything else in the payload (for example, a list-cache hint)?
