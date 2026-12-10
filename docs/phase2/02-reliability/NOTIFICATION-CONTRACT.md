# Committed-change notification contract (B06)

> Status: **agreed with Member 3 on 2026-12-10** (contract v0.1 from Member 3, Member 2's reply accepted
> as v0.2). The publisher side is wired into every auction write (HTTP and settlement scheduler) through
> `TransactionalAuctionUseCases`. Member 3 plugs the cache invalidator in as the consumer.

## Integration point

| Item | Where |
|---|---|
| Port (domain, framework-free) | `domain/event/AuctionChange.kt`: `AuctionChangePublisher.publish(change: AuctionChange)` |
| After-commit delivery | `infrastructure/transaction/AfterCommitPublisher.kt` |
| Default implementation | `infrastructure/event/LoggingAuctionChangePublisher.kt` (debug log only) |
| How Member 3 plugs in | provide an `AuctionChangePublisher` bean (the cache invalidator) in place of the default in `AuctionUseCaseConfig`; class and bean names are settled at integration |
| Test double | `src/test/.../domain/event/RecordingAuctionChangePublisher.kt` |

This is an in-process function call, not a message. The JSON below only illustrates the content:

```json
{ "auction_id": "9a1dceaf-8cb5-4fde-8a4a-c0b4cb710967", "change_type": "DUTCH_PURCHASED" }
```

## Payload: `AuctionChange`

| Field | Type | Meaning |
|---|---|---|
| `auctionId` | UUID | auction whose cached data is stale |
| `changeType` | `AuctionChangeType` | see coverage below |

There is no revision. Commit and reveal write only the bid table and run in parallel on the same auction
(ADR-003); a revision that covers bid writes would make every commit and reveal update the auction row and
queue behind each other. `auction.version` (the Dutch optimistic lock) is not a revision and is not sent.
No bid amounts, hashes, salts, bidder identities, tokens or credentials are included.

## Coverage

| Committed write | Entry point | `changeType` |
|---|---|---|
| Create a Vickrey or Dutch auction | HTTP | `AUCTION_CREATED` |
| Cancel an auction (Vickrey or Dutch) | HTTP | `AUCTION_CANCELLED` |
| First commitment or recommit | HTTP | `BID_COMMITTED` (a recommit may update the existing row; read the real count from the database) |
| Successful reveal | HTTP | `BID_REVEALED` |
| Successful Dutch purchase | HTTP | `DUTCH_PURCHASED` |
| Vickrey settlement | scheduler | `VICKREY_SETTLED` |

**No notification** when the transaction rolls back or the write is refused, for the losing Dutch buyer of
a conflict, for a wrong reveal, and when the scheduler processes an auction that is already settled,
cancelled or not due (a no-op changes nothing).

**No notification for changes that only come from time passing**: a Vickrey auction moving from commit to
reveal to expired, a Dutch auction expiring, and the falling Dutch price. Responses compute these from
the current time at read time, so a cache must recompute them on read or keep them only as long as it
accepts being wrong.

## Delivery semantics

| Property | Behaviour |
|---|---|
| Trigger | only after the write's transaction commits; never on rollback or on a failed write |
| When | right after commit, on the request thread (or scheduler thread), before the response is returned. When the client gets the response the invalidation has run, unless it failed. A slow consumer slows the write's response, so the consumer needs a short timeout on its Redis call |
| Failure | best effort, no retry. A consumer exception is logged with `auctionId` and `changeType`, counted in `kronyka.auction.change.publish.failures` (per instance, on the management port), and swallowed: the committed write still succeeds for the caller |
| Guarantee | at most once. A crash between commit and publication loses the notification. Not exactly-once, not durable |
| Multi-instance | only the instance that committed the write publishes. This is enough while the cache lives only in the shared Redis. A per-instance in-memory cache would need a broadcast; raise it with Member 2 first |
| Order | in commit order within one instance; no ordering across instances. The consumer only deletes cache entries and never writes values taken from a notification, so order does not matter |
| Duplicates | the consumer may delete the same entry more than once; it must not count notifications or derive auction results from them |

Consequence for the cache: staleness is bounded by a TTL, because a notification can be lost. For a
tighter bound the consumer can delete once more after a short delay. Before caching a mutable field,
Member 3 sets the accepted maximum staleness and tests a slow read that writes an old value back to Redis
after the delete; until that is shown, the field is read from the database. Immutable Dutch price
parameters can be cached.

## Acceptance checks (contract section 5)

| Who | Scenario | Expected | Where |
|---|---|---|---|
| Member 2 | Successful Dutch purchase; the consumer reads the auction through another connection when called | the consumer sees the `auctionId` and the committed purchase | `TransactionalAuctionUseCasesTest` (`a committed write is announced once and only after other connections can see it`) |
| Member 2 | Forced rollback after the write, or a refused write (a losing purchase is refused the same way) | no notification for that operation | `AfterCommitPublisherTest`, `TransactionalAuctionUseCasesTest` (`a failed write announces nothing`) |
| Member 2 | Scheduler settles a Vickrey auction, then processes it again | one `VICKREY_SETTLED`; the second pass announces nothing | `TransactionalAuctionUseCasesTest` (`each write announces its own change type`) |
| Member 2 | Consumer throws | the write succeeds and the failure is counted | `AfterCommitPublisherTest`, `TransactionalAuctionUseCasesTest` |
| Member 3, then both on V2 | Warm the cache on instance A, buy through instance B, read again on A; also a late stale read | A matches PostgreSQL within the agreed freshness | Member 3's cache work (V3) |
