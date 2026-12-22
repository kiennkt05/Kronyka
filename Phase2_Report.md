# Kronyka — Báo cáo phát triển Phase 2

> **Phạm vi:** Từ kết thúc Phase 1 (`12b4314`) đến hoàn thành Phase 2.

## Cấu trúc báo cáo

1. [Tổng quan ứng dụng](https://chatgpt.com/space/page_ec5558644f1c8191878d888d23db6265#7f4b2f94-7b62-4919-8e16-45693e797400)

2. [Timeline: sau Phase 1 → hoàn thành Phase 2](https://chatgpt.com/space/page_ec5558644f1c8191878d888d23db6265#0326557c-2654-43af-81c1-74c96a367bb8)

3. [V1 — Foundation](https://chatgpt.com/space/page_ec5558644f1c8191878d888d23db6265#e0423c69-e39d-4a35-9353-deed07ec6b28)

4. [V1 → V2 — Phát hiện lỗi concurrency](https://chatgpt.com/space/page_ec5558644f1c8191878d888d23db6265#76fd0060-f59a-4400-91dc-d1c20129731c)

5. [V2 — Reliability: Transaction boundary và locking (B02)](https://chatgpt.com/space/page_ec5558644f1c8191878d888d23db6265#7236b4ed-4420-4ef9-9179-de4a77b674cf)

6. [V2 — Idempotent settlement và worker coordination (B03)](https://chatgpt.com/space/page_ec5558644f1c8191878d888d23db6265#a02abcb8-2656-41c6-8d6b-89d12362a76e)

7. [V2 — Multi-instance, failover và notification (B04–B05)](https://chatgpt.com/space/page_ec5558644f1c8191878d888d23db6265#5e4efef4-e5fc-4f89-8e43-2c4ceb8dc6bd)

8. [V2 — Benchmark B06](https://chatgpt.com/space/page_ec5558644f1c8191878d888d23db6265#ee55ad1f-3cdb-4972-8255-463f296f3a0e)

9. [Review → hoàn thành Phase 2](https://chatgpt.com/space/page_ec5558644f1c8191878d888d23db6265#e4fb228b-c1ee-41b3-9608-e5ae7bdbe1db)

10. [Tổng kết Phase 2](https://chatgpt.com/space/page_ec5558644f1c8191878d888d23db6265#a37f534f-95eb-4d77-a96c-2aacfaaa93ed)

---

## 1. Tổng quan ứng dụng

**Kronyka** là hệ thống backend đấu giá, hỗ trợ tạo và quản lý phiên đấu giá, tiếp nhận giá mua, xác định người thắng và thực hiện quyết toán phiên đấu giá.

| Vai trò nghiệp vụ | Chức năng |
| - | - |
| Người bán | Tạo, quản lý và hủy phiên khi đáp ứng điều kiện nghiệp vụ. |
| Người mua | Theo dõi phiên, đặt giá kín hoặc chấp nhận giá hiện tại. |
| Team Dev | Tích hợp REST API, triển khai và giám sát backend. |

### Hai cơ chế đấu giá

| | Vickrey (sealed-bid, second-price) | Dutch (descending-price) |
| - | - | - |
| Cách tham gia | Commit giá bí mật và đặt cọc, sau đó reveal giá. | Giá giảm theo thời gian; người mua chấp nhận giá hiện tại. |
| Người thắng | Người có giá hợp lệ cao nhất. | Người đầu tiên chấp nhận mức giá hợp lệ. |
| Giá thanh toán | Giá cao thứ hai, có xét reserve price. | Giá tại thời điểm mua. |
| Code | [VickreyAuctionService.kt](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/src/main/kotlin/example/kronyka/domain/service/VickreyAuctionService.kt): `commitBid()`, `revealBid()`, `calculateSettlement()`. | [ExposedAuctionRepository.kt](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/src/main/kotlin/example/kronyka/infrastructure/persistence/ExposedAuctionRepository.kt): `tryCompleteDutchPurchase()` dùng optimistic locking. |

---

## 2. Timeline

| Mốc | Commit | Nội dung |
| - | - | - |
| **V0 — Kết thúc Phase 1** | [`12b4314`](https://github.com/kiennkt05/Kronyka/commit/12b4314) | Hoàn thành nghiệp vụ cơ sở, PostgreSQL, REST API và optimistic locking cho Dutch. |
| **V1 — Foundation** | [`64f0d0a`](https://github.com/kiennkt05/Kronyka/commit/64f0d0a) | Chuẩn hóa benchmark, index phân trang, observability, tách lỗi domain và CI. |
| **V2 — Reliability** | [`c08e5b8`](https://github.com/kiennkt05/Kronyka/commit/c08e5b8) | Transaction boundary, row locking, DB clock, idempotent settlement, multi-instance và benchmark. |
| **V2 — Review & Merge** | [`a7175bb`](https://github.com/kiennkt05/Kronyka/commit/a7175bb) | Sửa first-commitment race, hoàn thiện notification contract và xác nhận regression. |

---

## 3. V1 — Foundation

### 3.1. Chuẩn hóa benchmark, observability và kiến trúc

| Vấn đề ở V0 | Giải pháp V1 | Core Implementation |
| - | - | - |
| Benchmark thiếu khả năng tái lập | Tách auth khỏi workload nghiệp vụ, seed/reset DB, warm-up; đo latency, goodput và lỗi. | [run_kaggle.sh](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/src/test/k6/run_kaggle.sh), [benchmark-db.sh](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/src/test/k6/seed/benchmark-db.sh), [scenarios/](https://github.com/kiennkt05/Kronyka/tree/a7175bbda1fedeca4cb808a0523914b87ff08b8a/src/test/k6/scenarios), [metrics.js](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/src/test/k6/lib/metrics.js) |
| Logging và cấu hình đo chưa tách riêng | Profile benchmark tắt SQL logging/DDL mặc định, cấu hình Hikari pool, Actuator riêng và thu thập metrics. | [application-benchmark.yaml](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/src/main/resources/application-benchmark.yaml), [capture_actuator.py](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/src/test/k6/profile/capture_actuator.py) |
| Domain phụ thuộc lỗi HTTP | Thay lỗi có phụ thuộc HTTP bằng domain exception; presentation thực hiện ánh xạ lỗi. | [AuthException.kt](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/src/main/kotlin/example/kronyka/domain/model/AuthException.kt), [GlobalExceptionHandler.kt](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/src/main/kotlin/example/kronyka/presentation/advice/GlobalExceptionHandler.kt), [DomainDependenciesSpec.kt](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/src/test/kotlin/example/kronyka/domain/DomainDependenciesSpec.kt) |
| Chưa có CI kiểm tra tự động | Build JAR và chạy test; bản cuối V2 bổ sung PostgreSQL suite. | [ci.yml](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/.github/workflows/ci.yml) |

**Kết quả:** V1 có 185 test pass (V0: 183); giữ nguyên 12 operation nghiệp vụ trong OpenAPI.

### 3.2. Tối ưu truy vấn phân trang

**Vấn đề:** Danh sách đấu giá truy vấn theo `created_at DESC, id DESC`, sử dụng `COUNT(*)` và `LIMIT/OFFSET`; thiếu index phù hợp khiến PostgreSQL phải sort dữ liệu.

**Giải pháp:** Bổ sung B-tree index đúng thứ tự truy vấn, tạo index đồng thời và có rollback tương ứng.

- **[002_auction_pagination.sql](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/db/migrations/002_auction_pagination.sql):**

```sql
CREATE INDEX CONCURRENTLY idx_auction_created_id
ON public.auction (created_at DESC, id DESC);
```

- [ExposedAuctionRepository.kt — findAll()](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/src/main/kotlin/example/kronyka/infrastructure/persistence/ExposedAuctionRepository.kt#L81): giữ `count()`, `orderBy()`, `limit()`, `offset()`.

- [002_auction_pagination.sql — rollback](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/db/rollback/002_auction_pagination.sql): hỗ trợ hoàn tác index.

- [query-plans.sql](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/src/test/k6/profile/query-plans.sql): kiểm chứng kế hoạch truy vấn bằng SQL probes.

**Cơ chế:** Index scan tránh bước sort cho truy vấn không lọc, đặc biệt hiệu quả ở trang đầu. Không thay đổi ngữ nghĩa phân trang hoặc chuyển sang keyset pagination.

### 3.3. Kết quả V0 → V1

Thiết lập: **Kaggle** **4 vCPU, 100.000 phiên đấu giá, 50 thao tác/s, 3 lượt mỗi phiên bản**, cùng workload read-heavy ([read-heavy.js](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/src/test/k6/scenarios/read-heavy.js)).

| Tiêu chí | V0 (ms) | V1 (ms) | Thay đổi |
| - | -: | -: | -: |
| **P50 API danh sách** | 92,266 | 26,978 | **−70,76%** |
| P99 API danh sách | 276,111 | 191,248 | −30,74% |
| P95 toàn bộ lượt đọc | 181,401 | 169,341 | −6,65% |
| P99 toàn bộ lượt đọc | 217,952 | 181,984 | −16,50% |
| **SQL trang đầu không lọc** | 29,591 | 0,054 | **−99,82%** |
| SQL trang sâu không lọc | 78,609 | 17,580 | −77,64% |
| SQL trang sâu có lọc | 142,701 | 136,927 | −4,05% |

**Trade-off:** Exact count, lọc động và OFFSET sâu vẫn có chi phí.

Chi tiết: [V1 — RESULTS.md](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/docs/phase2/01-foundation/RESULTS.md).

---

## 4. V1 → V2 — Phát hiện lỗi concurrency

V1 đã cải thiện đường đọc nhưng chưa bảo đảm tính nhất quán khi ghi đồng thời.

| Race condition | Lỗi được tái hiện | Core test |
| - | - | - |
| Commit vs Cancel | Bid được lưu dù phiên đã hủy. | [VickreyCommitCancelRaceTest.kt](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/src/test/kotlin/example/kronyka/integration/postgres/VickreyCommitCancelRaceTest.kt) |
| Reveal vs Settlement | Reveal thành công nhưng không được tính vào kết quả settlement. | [VickreyRevealSettlementRaceTest.kt](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/src/test/kotlin/example/kronyka/integration/postgres/VickreyRevealSettlementRaceTest.kt) |
| Settlement vs Settlement | Hai worker cùng báo đã xử lý thành công một phiên. | [ConcurrentSettlementTest.kt](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/src/test/kotlin/example/kronyka/integration/postgres/ConcurrentSettlementTest.kt) |
| Commit vs Commit | Bid ID trả về khác bid ID được lưu. | [VickreyConcurrentCommitTest.kt](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/src/test/kotlin/example/kronyka/integration/postgres/VickreyConcurrentCommitTest.kt) |

**Kết quả trước sửa:** Cả V0 và V1 có 41/41 lượt race Vickrey vi phạm invariant; Dutch có 19/19 lượt pass nhờ cơ chế optimistic locking đã có.

> Các race test chủ đích tái hiện lịch thực thi lỗi trên PostgreSQL, không phải tỷ lệ lỗi production.

---

## 5. V2 — Reliability: Transaction boundary và locking

### 5.1. Một transaction cho mỗi nghiệp vụ ghi

**Vấn đề:** Transaction ở từng repository không bảo vệ toàn bộ chuỗi đọc, kiểm tra điều kiện và ghi trạng thái.

**Giải pháp:** HTTP controller và scheduler cùng sử dụng một transaction boundary thông qua `AuctionUseCases`.

```text
AuctionController / VickreySettlementScheduler
    → AuctionUseCases
    → TransactionalAuctionUseCases
    → Domain services + Exposed repositories
    → PostgreSQL (commit / rollback)
```

**Implementations:**

| Vị trí | Cơ chế triển khai |
| - | - |
| [AuctionUseCases.kt](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/src/main/kotlin/example/kronyka/domain/service/AuctionUseCases.kt) | Interface cho các nghiệp vụ ghi. |
| [TransactionalAuctionUseCases.kt — write()](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/src/main/kotlin/example/kronyka/infrastructure/transaction/TransactionalAuctionUseCases.kt#L113) | Dùng `TransactionOperations.execute`; mọi repository call tham gia cùng transaction. |
| [AuctionUseCaseConfig.kt](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/src/main/kotlin/example/kronyka/infrastructure/config/AuctionUseCaseConfig.kt) | Wiring transaction adapter. |
| [AuctionController.kt](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/src/main/kotlin/example/kronyka/presentation/controller/AuctionController.kt) | Gọi use case thay vì tự giữ ranh giới transaction nghiệp vụ. |

Luồng rút gọn của `write()`:

```kotlin
transactions.execute {
    val result = operation()
    change(result)?.let(changes::publishAfterCommit)
    result
}
```

### 5.2. Row locking và deadline consistency

**Giải pháp:** Khóa theo thứ tự **Auction → Bid**, đọc deadline từ PostgreSQL sau khi đã lấy khóa.

| Nghiệp vụ | Auction row | Bid row |
| - | - | - |
| Commit / Reveal | `FOR SHARE` | `FOR UPDATE` |
| Cancel / Settlement (Vickrey) | `FOR UPDATE` | Không yêu cầu khóa bid riêng trong luồng này. |
| Dutch purchase / cancel | Giữ conditional update theo version (optimistic locking). | — |

**Implementations:**

- [VickreyAuctionService.kt — commitBid()/revealBid()](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/src/main/kotlin/example/kronyka/domain/service/VickreyAuctionService.kt#L124): lấy khóa và kiểm tra deadline.

- [ExposedAuctionRepository.kt](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/src/main/kotlin/example/kronyka/infrastructure/persistence/ExposedAuctionRepository.kt#L134): `findByIdForShare()`, `findByIdForUpdate()`.

- [ExposedVickreyBidRepository.kt](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/src/main/kotlin/example/kronyka/infrastructure/persistence/ExposedVickreyBidRepository.kt#L48): `findByAuctionIdAndBidderIdForUpdate()`.

- [RowLock.kt](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/src/main/kotlin/example/kronyka/infrastructure/persistence/RowLock.kt): ánh xạ shared/exclusive lock.

- [DatabaseClock.kt — now()](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/src/main/kotlin/example/kronyka/infrastructure/time/DatabaseClock.kt#L22): sử dụng `SELECT clock_timestamp()`, không dùng `now()` cố định tại đầu transaction.

Luồng xử lý commit:

```kotlin
val auction = asVickrey(
    auctionRepository.findByIdForShare(auctionId)
)
val existingBid =
    bidRepository.findByAuctionIdAndBidderIdForUpdate(auctionId, bidderId)
val currentTime = deadlineClock.now()
auction.ensureCommitPhase(currentTime)
```

**Kết quả B02:** 68/68 race test pass; 0 vi phạm trong 200 lượt commit/cancel.

**Trade-off:** Bổ sung truy vấn DB clock, đọc lại bid và khả năng chờ khóa ở phiên có nhiều thao tác đồng thời.

---

## 6. V2 — Idempotent settlement và worker coordination

**Vấn đề:** Nhiều worker có thể cùng chọn một phiên đến hạn; lỗi hoặc crash giữa quá trình xử lý có thể ảnh hưởng tính nhất quán.

**Giải pháp:**

1. Scheduler dùng thời gian DB để chọn các phiên chưa settlement đã đến hạn.

2. Mỗi phiên được xử lý trong transaction riêng, lấy exclusive lock và đọc lại trạng thái.

3. Chỉ ghi settlement nếu đủ điều kiện; trả no-op nếu đã settle, đã hủy hoặc chưa đến hạn.

4. Kết quả Vickrey có thứ tự tie-break xác định theo giá, timestamp tạo bid, rồi bid ID.

5. Worker chết trước commit: rollback; worker khác có thể tiếp tục xử lý. Lỗi một phiên không dừng cả batch.

| Implementation | Trách nhiệm |
| - | - |
| [VickreySettlementScheduler.kt](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/src/main/kotlin/example/kronyka/infrastructure/scheduler/VickreySettlementScheduler.kt#L44) | `settleExpiredAuctions()`, `settle()`; chọn batch, điều phối và retry. |
| [ExposedAuctionRepository.kt](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/src/main/kotlin/example/kronyka/infrastructure/persistence/ExposedAuctionRepository.kt#L227) | `findExpiredUnsettledVickreyAuctions()`, `findSettlementBacklog()`. |
| [VickreyAuctionService.kt](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/src/main/kotlin/example/kronyka/domain/service/VickreyAuctionService.kt#L190) | `settleIfDue()`, `writeSettlement()`, `calculateSettlement()`. |
| [SettlementAttempt.kt](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/src/main/kotlin/example/kronyka/domain/model/SettlementAttempt.kt) | `Settled`, `AlreadySettled`, `AlreadyCancelled`, `NotDue`. |
| [SettlementMetrics.kt](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/src/main/kotlin/example/kronyka/infrastructure/scheduler/SettlementMetrics.kt) | Theo dõi attempt, retry, backlog và lag. |

**Kết quả:** 72/72 race test pass; 3 worker tranh 20 phiên tạo đúng 20 transition, 40 no-op, không lỗi.

---

## 7. V2 — Multi-instance, failover và notification

### 7.1. Multi-instance deployment

```text
                     ┌── App 1 + worker ──┐
Client → Nginx ──────┤                    ├── PostgreSQL chung
         least_conn  └── App 2 + worker ──┘
```

Hai app stateless dùng chung database và JWT config; migration chạy một lần. Nginx sử dụng `least_conn` để giảm tải cho node vừa khởi động lại, có passive health check và không gửi lại POST đã tới upstream chỉ vì lỗi gateway.

| Implementation | Trách nhiệm |
| - | - |
| [compose.scale.yaml](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/compose.scale.yaml) | Topology hai app, PostgreSQL và gateway. |
| [deploy/nginx/nginx.conf](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/deploy/nginx/nginx.conf#L21) | Load balancing, upstream health, reconnect/rejoin. |
| [apply-migrations.sh](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/deploy/scale/apply-migrations.sh) | Điều phối migration. |
| [failover-check.sh](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/deploy/scale-test/failover-check.sh), [settlement-crash.sh](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/deploy/scale-test/settlement-crash.sh) | Kiểm chứng failover và worker crash. |

| Bài Test | Kết quả |
| - | - |
| Node dừng | 8/10 lượt không lỗi; 2 lượt round robin có POST 502. |
| Rejoin với least_conn | Các lượt sau đó: 0 lỗi, P95 44–53 ms. |
| Backlog 3.000 phiên | Drain hết trong 17–20 s; ngắt quãng tối đa 4,1 s. |

### 7.2. After-commit notification

**Giải pháp:** Chỉ phát sự kiện thay đổi auction sau khi transaction commit thành công. Không phát khi rollback hoặc settlement no-op.

| Core Implementation | Trách nhiệm |
| - | - |
| [AuctionChange.kt](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/src/main/kotlin/example/kronyka/domain/event/AuctionChange.kt) | Payload `auctionId` + `changeType`. |
| [AfterCommitPublisher.kt](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/src/main/kotlin/example/kronyka/infrastructure/transaction/AfterCommitPublisher.kt#L28) | `publishAfterCommit()`: đăng ký `TransactionSynchronization.afterCommit()`; ghi nhận lỗi publish. |
| [TransactionalAuctionUseCases.kt](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/src/main/kotlin/example/kronyka/infrastructure/transaction/TransactionalAuctionUseCases.kt#L105) | Chỉ tạo event `VICKREY_SETTLED` khi `SettlementAttempt.Settled`. |
| [LoggingAuctionChangePublisher.kt](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/src/main/kotlin/example/kronyka/infrastructure/event/LoggingAuctionChangePublisher.kt) | Publisher hiện tại ghi log. |

**Trade-off:** Best-effort, callback đồng bộ; không bảo đảm delivery bền vững hoặc thứ tự toàn instance.

---

## 8. V2 — Benchmark

Thiết lập: **11 workload × 3 cấu hình × 3 lượt = 99 lượt**; cùng 4 vCPU, tổng heap 1 GiB và tổng connection pool 10.

Core implementation: [run_kaggle_v2.sh](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/src/test/k6/run_kaggle_v2.sh), [mixed.js](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/src/test/k6/scenarios/mixed.js), [write-heavy.js](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/src/test/k6/scenarios/write-heavy.js), [metrics.js](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/src/test/k6/lib/metrics.js).

### 8.1. Goodput (median, nghiệp vụ hoàn thành/s)

| Workload | V1 | V2-single | V2-dual |
| - | -: | -: | -: |
| Read-heavy 50/s | 50,0 | 50,0 | 50,0 |
| Mixed 20 VU | 611,5 | 603,7 | 454,4 |
| Mixed 100 VU | 584,0 | 582,7 | 545,9 |
| Mixed 500 VU | 506,1 | 565,3 | 477,9 |
| Write-heavy 100 VU | 592,5 | 629,1 | 521,6 |

- **V2-single:** hiệu năng gần V1 ở phần lớn tải.

- **V2-dual:** giảm goodput ở các workload mixed/write-heavy dạng VU khi chia sẻ cùng tài nguyên. Mixed 20 VU giảm 25,7% goodput, P95 tăng 28,7% so với V1.

- 0 deadlock, 0 HTTP 5xx, 0 dropped iterations; 4/99 lượt vi phạm ngưỡng timeout ở 1.000 VU.

### 8.2. Settlement latency

Đo 60 phiên đến hạn; P95 từ deadline đến khi client quan sát thấy settlement.

| Cấu hình | P95 settlement lag (s) |
| - | -: |
| V1 | 9,398 |
| V2-single | 7,359 |
| **V2-dual** | **3,862** |

V2-dual giảm **58,9%** so với V1 trong workload này. Core code tương ứng là [VickreySettlementScheduler.settleExpiredAuctions()](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/src/main/kotlin/example/kronyka/infrastructure/scheduler/VickreySettlementScheduler.kt#L44) và [VickreyAuctionService.settleIfDue()](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/src/main/kotlin/example/kronyka/domain/service/VickreyAuctionService.kt#L190).

**Kết luận:** Hai instance giúp giảm settlement lag trong bài đo nhưng không mặc nhiên tăng throughput khi tài nguyên được giữ cố định.

Chi tiết: [B06 — evidence](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/docs/phase2/02-reliability/evidence/b06-kaggle-benchmark.txt), [V2 — RESULTS.md](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/docs/phase2/02-reliability/RESULTS.md).

---

## 9. Review → hoàn thành Phase 2

### 9.1. First commitment race

**Lỗi còn sót:** First commitment chưa có bid row, nên row lock không khóa được hàng chưa tồn tại. Upsert đến muộn có thể ghi đè bid mà request khác vừa reveal thành công.

**Bản sửa [`e4b3534`](https://github.com/kiennkt05/Kronyka/commit/e4b3534):**

- Sau upsert, đọc lại stored bid và so sánh với ID dự kiến.

- Nếu ID khác, ném `ConcurrentFirstCommitmentException` để rollback.

- Transaction adapter retry tối đa một lần trong transaction mới, khóa hàng đã tồn tại và kiểm tra lại deadline.

| Implementation | Trách nhiệm |
| - | - |
| [VickreyAuctionService.commitBid()](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/src/main/kotlin/example/kronyka/domain/service/VickreyAuctionService.kt#L147) | Upsert → đọc stored ID → phát hiện race. |
| [TransactionalAuctionUseCases.commitBid()](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/src/main/kotlin/example/kronyka/infrastructure/transaction/TransactionalAuctionUseCases.kt#L79) | Bắt exception và retry một lần. |
| [VickreyFirstCommitRevealRaceTest.kt](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/src/test/kotlin/example/kronyka/integration/postgres/VickreyFirstCommitRevealRaceTest.kt) | Tái hiện first-commitment/reveal race trên PostgreSQL. |

### 9.2. Notification contract và regression cuối

| Kiểm tra | Kết quả |
| - | - |
| First-commitment race mới | 3/3 pass (trước sửa: 3/3 fail). |
| PostgreSQL suite | 78/78 pass, không skip, không lỗi. |
| Test mặc định | 208 pass, 32 skip trên 240 lượt, không lỗi. |
| Build JAR / OpenAPI | Build thành công; giữ 12 operation nghiệp vụ. |

---

## 10. Tổng kết Phase 2

- V1 giảm độ trễ đường đọc danh sách, đặc biệt truy vấn không lọc.

- V2 bảo đảm các invariant đã kiểm thử bằng transaction, locking và DB clock.

- Settlement idempotent, nhiều worker có thể xử lý an toàn.

- Multi-instance duy trì dịch vụ khi một app/worker lỗi trong bài thử.

- Có CI, PostgreSQL regression suite và after-commit notification.

**Kết luận:** Phase 2 hoàn thành Foundation và Reliability. V1 mang lại cải thiện hiệu năng đọc; V2 ưu tiên tính đúng đắn và khả năng phục hồi, với trade-off hiệu năng phụ thuộc workload và topology.

---

## Tài liệu tham chiếu

- [Kronyka — README](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/README.md).

- [Foundation — RESULTS.md](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/docs/phase2/01-foundation/RESULTS.md).

- [Reliability — RESULTS.md](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/docs/phase2/02-reliability/RESULTS.md).

- [B06 benchmark evidence](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/docs/phase2/02-reliability/evidence/b06-kaggle-benchmark.txt).

- [Notification contract](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/docs/phase2/02-reliability/NOTIFICATION-CONTRACT.md).

- [Diff toàn bộ Phase 2](https://github.com/kiennkt05/Kronyka/compare/12b4314157a22f0b18f1a0931a61eac363e23cce...a7175bbda1fedeca4cb808a0523914b87ff08b8a).
