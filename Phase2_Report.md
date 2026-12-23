# Kronyka — Báo cáo phát triển Phase 2

> **Phạm vi:** Từ kết thúc Phase 1 (`12b4314`) đến hoàn thành phase 2.

## Cấu trúc báo cáo

1. [Tổng quan ứng dụng](https://chatgpt.com/space/page_ec5558644f1c8191878d888d23db6265#7f4b2f94-7b62-4919-8e16-45693e797400)

2. [Timeline: sau Phase 1 → hoàn thành Phase 2](https://chatgpt.com/space/page_ec5558644f1c8191878d888d23db6265#0326557c-2654-43af-81c1-74c96a367bb8)

3. [V1 — Foundation](https://chatgpt.com/space/page_ec5558644f1c8191878d888d23db6265#e0423c69-e39d-4a35-9353-deed07ec6b28)

4. [V2 — Reliability](https://chatgpt.com/space/page_ec5558644f1c8191878d888d23db6265#76fd0060-f59a-4400-91dc-d1c20129731c)

5. [V3 — Scalability](https://chatgpt.com/space/page_ec5558644f1c8191878d888d23db6265#4ee57443-06f0-457e-b006-67420d465af9)

6. [Tổng kết Phase 2](https://chatgpt.com/space/page_ec5558644f1c8191878d888d23db6265#a37f534f-95eb-4d77-a96c-2aacfaaa93ed)

---

## 1. Tổng quan ứng dụng

**Kronyka** là backend đấu giá dành cho người bán (tạo/quản lý phiên), người mua (đặt giá hoặc chấp nhận giá) và team Dev (tích hợp API, vận hành).

| Cơ chế | Người thắng và giá thanh toán |
| - | - |
| **Vickrey** — commit giá bí mật, sau đó reveal | Giá hợp lệ cao nhất; trả giá cao thứ hai, xét reserve price. |
| **Dutch** — giá giảm theo thời gian | Người đầu tiên chấp nhận giá hợp lệ; trả giá lúc mua. |

---

## 2. Timeline

| Mốc | Commit | Nội dung |
|---|---|---|
| **V0 — Kết thúc Phase 1** | [`12b4314`](https://github.com/kiennkt05/Kronyka/commit/12b4314) | Hoàn thành nghiệp vụ cơ sở, PostgreSQL, REST API và optimistic locking cho Dutch. |
| **V1 — Foundation** | [`64f0d0a`](https://github.com/kiennkt05/Kronyka/commit/64f0d0a) | Chuẩn hóa benchmark, index phân trang, observability, tách lỗi domain và CI. |
| **V2 — Reliability** | [`c08e5b8`](https://github.com/kiennkt05/Kronyka/commit/c08e5b8) | Transaction boundary, row locking, DB clock, idempotent settlement, multi-instance và benchmark. |
| **V3 — Scalability** | [`f405372`](https://github.com/kiennkt05/Kronyka/commit/f405372) | Cache tham số Dutch, cache terminal tùy chọn, admission control, BCrypt bulkhead; hiệu chỉnh và benchmark Phase 6–7 (18–19/12/2026). |

---

## 3. V1 — Foundation

### 3.1. Cải tiến và Core Implementation

| Vấn đề ở V0 | Giải pháp và Core Implementation | Cơ chế tác động |
|---|---|---|
| Benchmark khó tái lập; logging ảnh hưởng thời gian đo | [run_kaggle.sh](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/src/test/k6/run_kaggle.sh), [benchmark-db.sh](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/src/test/k6/seed/benchmark-db.sh), [metrics.js](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/src/test/k6/lib/metrics.js), [application-benchmark.yaml](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/src/main/resources/application-benchmark.yaml) | Tách auth, reset DB, warm-up và chuẩn hóa workload; tắt SQL logging mặc định khi benchmark, đo latency/goodput/lỗi. |
| Truy vấn danh sách chậm, nhất là khi sort | [002_auction_pagination.sql](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/db/migrations/002_auction_pagination.sql), [findAll()](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/src/main/kotlin/example/kronyka/infrastructure/persistence/ExposedAuctionRepository.kt#L81) | B-tree index theo `created_at DESC, id DESC` hỗ trợ ORDER BY; tạo CONCURRENTLY, có rollback; vẫn giữ COUNT và OFFSET. |
| Domain phụ thuộc HTTP; thiếu kiểm thử tự động | [AuthException.kt](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/src/main/kotlin/example/kronyka/domain/model/AuthException.kt), [GlobalExceptionHandler.kt](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/src/main/kotlin/example/kronyka/presentation/advice/GlobalExceptionHandler.kt), [DomainDependenciesSpec.kt](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/src/test/kotlin/example/kronyka/domain/DomainDependenciesSpec.kt), [ci.yml](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/.github/workflows/ci.yml) | Tách domain exception khỏi presentation; CI tự động test/build; PostgreSQL suite được bổ sung ở V2. |

### 3.2. Kết quả

Kaggle: 4 vCPU, 100.000 phiên, 50 reads/s, 3 lượt/phiên bản; V0 `12b4314`, V1 JAR `ab2d64b` (trước merge `64f0d0a`).

| Tiêu chí | V0 (ms) | V1 (ms) | Thay đổi |
|---|---:|---:|---:|
| P50 API danh sách | 92,266 | 26,978 | **−70,76%** |
| P95 toàn bộ lượt đọc | 181,401 | 169,341 | −6,65% |
| SQL trang đầu không lọc | 29,591 | 0,054 | **−99,82%** |
| SQL trang sâu không lọc | 78,609 | 17,580 | −77,64% |
| SQL trang sâu có lọc | 142,701 | 136,927 | −4,05% |

**Kết quả:** 185 test pass (V0: 183), giữ 12 operation nghiệp vụ. Exact count, lọc động và OFFSET sâu vẫn có chi phí.

Chi tiết: [V1 — RESULTS.md](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/docs/phase2/01-foundation/RESULTS.md).

---

## 4. V2 — Reliability

**Vấn đề ở V1:** 41/41 lịch race Vickrey chủ đích vi phạm invariant (commit vs cancel, reveal vs settlement, settlement trùng và commit trùng); Dutch pass 19/19 nhờ optimistic locking. Đây không phải tỷ lệ lỗi production.

### 4.1. Cải tiến và Core Implementation

| Vấn đề / biểu hiện | Giải pháp và Core Implementation | Kết quả kiểm chứng |
|---|---|---|
| Race giữa đọc, kiểm tra và ghi; bid bị lưu sau cancel, reveal bị bỏ qua khi settle | **Transaction boundary:** [TransactionalAuctionUseCases.write()](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/src/main/kotlin/example/kronyka/infrastructure/transaction/TransactionalAuctionUseCases.kt#L113) bao toàn bộ operation (controller/scheduler qua AuctionUseCases); các repository cùng transaction, commit/rollback đồng nhất. **Locking:** [VickreyAuctionService](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/src/main/kotlin/example/kronyka/domain/service/VickreyAuctionService.kt#L124), [ExposedAuctionRepository.kt](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/src/main/kotlin/example/kronyka/infrastructure/persistence/ExposedAuctionRepository.kt#L134), [ExposedVickreyBidRepository.kt](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/src/main/kotlin/example/kronyka/infrastructure/persistence/ExposedVickreyBidRepository.kt#L48) khóa Auction → Bid; commit/reveal FOR SHARE + FOR UPDATE, cancel/settle FOR UPDATE auction; [DatabaseClock.now()](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/src/main/kotlin/example/kronyka/infrastructure/time/DatabaseClock.kt#L22) đọc clock_timestamp() sau khóa. Dutch giữ conditional update theo version. | B02: 68/68 race test pass; 0 vi phạm/200 commit-cancel. |
| First commitment chưa có hàng để khóa; late upsert ghi đè bid vừa reveal | [VickreyAuctionService.commitBid()](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/src/main/kotlin/example/kronyka/domain/service/VickreyAuctionService.kt#L147): upsert rồi đọc lại stored ID; nếu khác → exception/rollback. [TransactionalAuctionUseCases.commitBid()](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/src/main/kotlin/example/kronyka/infrastructure/transaction/TransactionalAuctionUseCases.kt#L79): retry tối đa 1 lần trong transaction mới, khóa hàng đã tồn tại và kiểm tra lại deadline. | [Regression race](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/src/test/kotlin/example/kronyka/integration/postgres/VickreyFirstCommitRevealRaceTest.kt): 3/3 pass, trước sửa 3/3 fail. Sửa sau B06. |
| Hai worker cùng settle một auction, hoặc worker chết giữa chừng | **Idempotent settlement:** [VickreySettlementScheduler.kt](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/src/main/kotlin/example/kronyka/infrastructure/scheduler/VickreySettlementScheduler.kt#L44), [settleIfDue()](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/src/main/kotlin/example/kronyka/domain/service/VickreyAuctionService.kt#L190). Chọn bằng DB time; transaction riêng/auction, khóa độc quyền và đọc lại state, no-op nếu không đủ điều kiện. Tie-break theo giá, timestamp, bid ID; crash trước commit → rollback, worker khác tiếp tục. | B03: 72/72 race test pass; 3 worker/20 auction → 20 transition, 40 no-op, 0 lỗi. |
| Một app/worker lỗi làm gián đoạn dịch vụ | [compose.scale.yaml](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/compose.scale.yaml), [nginx.conf](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/deploy/nginx/nginx.conf#L21): 2 app stateless + worker, chung PostgreSQL/JWT, migration một lần; least_conn giảm dồn tải, không retry POST đã gửi vì lỗi gateway. [failover-check.sh](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/deploy/scale-test/failover-check.sh), [settlement-crash.sh](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/deploy/scale-test/settlement-crash.sh). | Dừng node: 8/10 lượt không lỗi, 2 lượt round robin POST 502; sau least_conn 0 lỗi, P95 44–53 ms; backlog 3.000 phiên drain 17–20 s. |
| Event phát trước commit tạo tín hiệu sai khi rollback | [AfterCommitPublisher.publishAfterCommit()](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/src/main/kotlin/example/kronyka/infrastructure/transaction/AfterCommitPublisher.kt#L28) đăng ký callback afterCommit; [TransactionalAuctionUseCases.kt](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/src/main/kotlin/example/kronyka/infrastructure/transaction/TransactionalAuctionUseCases.kt#L105) không phát event khi rollback/no-op. V2 logging publisher, V3 nối cache invalidator. | Notification contract được kiểm thử; best-effort, không durable hay global ordering. |

### 4.2. Kết quả và trade-off

B06 (10/12/2026): 99 lượt (11 workload × 3 cấu hình × 3), 4 vCPU, tổng heap 1 GiB/pool 10; JAR V1 `64f0d0a`, V2 `c08e5b8` (trước first-commitment fix/merge `a7175bb`).

| Bài đo | V1 | V2-single | V2-dual |
|---|---:|---:|---:|
| Read-heavy goodput (50/s) | 50,0 | 50,0 | 50,0 |
| Mixed 20 VU (op/s) | 611,5 | 603,7 | 454,4 |
| Mixed 100 VU (op/s) | 584,0 | 582,7 | 545,9 |
| Mixed 500 VU (op/s) | 506,1 | 565,3 | 477,9 |
| P95 settlement lag client-observed (s) | 9,398 | 7,359 | **3,862** |

**Kết quả:** 0 deadlock, HTTP 5xx và dropped iteration; 4/99 lượt breach timeout ở 1.000 VU. V2-dual giảm 58,9% settlement lag (60 phiên đến hạn) nhưng mixed 20 VU giảm 25,7% goodput, P95 tăng 28,7% so với V1. Khóa/DB clock tăng chi phí ghi; thêm replica không mặc nhiên tăng throughput khi tổng tài nguyên cố định.

Chi tiết: [run_kaggle_v2.sh](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/src/test/k6/run_kaggle_v2.sh), [B06 — evidence](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/docs/phase2/02-reliability/evidence/b06-kaggle-benchmark.txt), [V2 — RESULTS.md](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/docs/phase2/02-reliability/RESULTS.md).

---

## 5. V3 — Scalability

**Vấn đề ở V2:** Polling giá Dutch gây lặp truy vấn; login BCrypt cạnh tranh CPU với đấu giá. Hai replica vẫn chia sẻ tài nguyên DB/CPU; thêm replica không tự giải quyết overload.

### 5.1. Cải tiến và Core Implementation

| Vấn đề / biểu hiện | Giải pháp và Core Implementation | Kết quả / giới hạn |
|---|---|---|
| Giá Dutch bị đọc lặp; cache cả giá sẽ làm giá cũ | [AuctionReads.kt](https://github.com/kiennkt05/Kronyka/blob/09d513b303638048398134582bb437c3da1da169/src/main/kotlin/example/kronyka/application/AuctionReads.kt) tách read path. [DutchPriceCache.kt](https://github.com/kiennkt05/Kronyka/blob/09d513b303638048398134582bb437c3da1da169/src/main/kotlin/example/kronyka/infrastructure/cache/DutchPriceCache.kt) cache-aside 5 tham số bất biến (startPrice, floorPrice, stepDecrement, stepIntervalSeconds, startTime); tính giá theo thời gian mỗi request. [RedisTermsStore.kt](https://github.com/kiennkt05/Kronyka/blob/09d513b303638048398134582bb437c3da1da169/src/main/kotlin/example/kronyka/infrastructure/cache/RedisTermsStore.kt) TTL 540–600 s có jitter. List, live detail, bid count và write vẫn ở PostgreSQL. | Hot SELECT giảm; cold key thêm Redis round-trip. |
| Cache miss đồng thời tạo nhiều DB load | [onMiss()/loadBatch()](https://github.com/kiennkt05/Kronyka/blob/09d513b303638048398134582bb437c3da1da169/src/main/kotlin/example/kronyka/infrastructure/cache/DutchPriceCache.kt), [DutchTermsQuery.kt](https://github.com/kiennkt05/Kronyka/blob/09d513b303638048398134582bb437c3da1da169/src/main/kotlin/example/kronyka/infrastructure/cache/DutchTermsQuery.kt): một leader/key/JVM; follower dùng chung kết quả (timeout 200 ms có thể fallback). Gộp tối đa 32 ID/query khi chờ slot; semaphore công bằng + hàng chờ hữu hạn. Redis I/O ngoài DB permit. | Giảm cache stampede; hai JVM vẫn có thể tải cùng key. Hết khả năng read → 503/2013–2014. |
| Snapshot stale hoặc notification mất | [RedisTerminalCache.kt](https://github.com/kiennkt05/Kronyka/blob/09d513b303638048398134582bb437c3da1da169/src/main/kotlin/example/kronyka/infrastructure/cache/RedisTerminalCache.kt): cache public detail chỉ với SOLD/SETTLED đã commit, mặc định tắt; [AuctionCacheInvalidator.kt](https://github.com/kiennkt05/Kronyka/blob/09d513b303638048398134582bb437c3da1da169/src/main/kotlin/example/kronyka/infrastructure/cache/AuctionCacheInvalidator.kt) nối B06 afterCommit, xóa key terminal khi cancel/purchase/settle; không cache live state, bid bí mật. | PostgreSQL vẫn quyết định winner/price; mất callback không lưu snapshot active cũ; notification không durable. |
| Quota riêng từng replica gây vượt hạn mức; request dồn vào DB | [AdmissionFilter.kt](https://github.com/kiennkt05/Kronyka/blob/09d513b303638048398134582bb437c3da1da169/src/main/kotlin/example/kronyka/infrastructure/security/AdmissionFilter.kt) phân loại route và IP/user đã xác thực; [RedisAdmission.kt](https://github.com/kiennkt05/Kronyka/blob/09d513b303638048398134582bb437c3da1da169/src/main/kotlin/example/kronyka/infrastructure/security/RedisAdmission.kt), [AdmissionDispatcher.kt](https://github.com/kiennkt05/Kronyka/blob/09d513b303638048398134582bb437c3da1da169/src/main/kotlin/example/kronyka/infrastructure/security/AdmissionDispatcher.kt), [admit.lua](https://github.com/kiennkt05/Kronyka/blob/09d513b303638048398134582bb437c3da1da169/src/main/resources/redis/admit.lua) dùng Redis TIME refill, chỉ trừ token khi cả quota chung/cá nhân đủ (Lua atomic trên hai app); bounded queue/pipeline. | Vượt quota → 429/1010 + Retry-After; quota Redis lỗi → fail-closed 503/1011. |
| Login BCrypt chiếm CPU làm chậm đọc giá | [BCryptBulkhead.kt](https://github.com/kiennkt05/Kronyka/blob/09d513b303638048398134582bb437c3da1da169/src/main/kotlin/example/kronyka/infrastructure/security/BCryptBulkhead.kt): fair semaphore, chờ permit tối đa 100 ms; nhả permit sau encode/matches, không giảm BCrypt cost. | Hết permit → 503/1009; đổi một phần login throughput lấy khả năng phục vụ read. |
| Cache failure, retry write có thể gây tác động không mong muốn | [compose.v3.yaml](https://github.com/kiennkt05/Kronyka/blob/09d513b303638048398134582bb437c3da1da169/compose.v3.yaml): Redis cache và Redis quota độc lập; cache lỗi fallback DB có giới hạn; [nginx.conf](https://github.com/kiennkt05/Kronyka/blob/09d513b303638048398134582bb437c3da1da169/deploy/v3/nginx.conf): chỉ retry GET/HEAD khi lỗi transport/502/504, không retry write; giữ nguyên 503. | Dừng từng JVM: 118/118 và 112/112 lượt đọc đúng; 144/144 probe quota outage trả 503/1011, recovery pass. |

Chi tiết failover: [V3 — RESULTS.md (local)](https://github.com/kiennkt05/Kronyka/blob/09d513b303638048398134582bb437c3da1da169/docs/phase2/03-scalability/RESULTS.md).

### 5.2. Kết quả

Kaggle Phase 6–7: 4 vCPU/30 GiB dùng chung app, PostgreSQL, Redis, Nginx, k6; single heap 1 GiB/pool 10, dual 512 MiB/pool 5 mỗi JVM; reset DB, warm-up 30 s, đo 60 s, Phase 7 có 3 lượt/case. JAR V0 `12b4314`, V1 `64f0d0a`, V2 `a7175bb`, V3 `f405372` (chưa phải merge `09d513b`).

**Phase 6:** Hiệu chỉnh quota read 300/s, write 100/s (ordinary tối đa 60/s), auth 15/s, 2 BCrypt permit/JVM. 4/4 lượt pass tại từng điểm tải độc lập: 300 reads/s, 70 writes/s, 200 mixed iterations/s, 15 login/s + 10 price reads/s; không cộng các tải thành capacity chung.

| Bài đo | Kết quả | Diễn giải |
|---|---|---|
| Phase 6: goodput trước → sau tuning | Read 258,30 → 300,01; write 31,41 → 70,00; mixed 172,07 → 200,01 op/s | Không quota rejection, timed 503, drop, timeout hay failed verification ở điểm hiệu chỉnh. Tăng admission, không phải mọi latency đều giảm. |
| Phase 7: read-heavy 100.000 phiên, 50 reads/s | P95/P99 (ms) V0 183,470/239,567; V1 171,112/185,503; V2-dual 173,049/188,387; V3 Direct 175,707/196,679; Final 175,987/197,792 | Final vs Direct: SELECT quan sát trong top 40 SQL 3.950 → 2.998 (−24,1%), P95 gần như không đổi. V0 còn SQL logging. |
| Dutch price 10/s: Direct → Cache → Final | Hot P95: 2,676 → **1,876** → 2,759 ms; cold P95: 2,463 → 3,508 → 4,124 ms; hot SELECT: 649 → 48 → 52 | Cache giảm hot P95 29,90% (chưa đạt 30%), SELECT 92,6%; cold P95 tăng 42,4%. Admission làm mất lợi ích latency hot ở Final. |
| 40 login/s + 10 price reads/s: Bulkhead → Final | Login/s 28,70 → 15,27; price P95 11,981 → 9,448 ms; CPU 241,57 → 134,42 s; Final 1.472 quota 429, 13 BCrypt busy 503/1009 | Bảo vệ price stream bằng giảm login throughput. V2-dual/Direct/Cache drop ở cùng tải nên không so latency để claim speedup. |
| Mixed Final 100/500/1.000 VU | Goodput 99,92/358,93/360,07 op/s; accepted 100%/78,74%/74,35%; P95 21,29/491,48/2.875,10 ms | Chỉ 100 VU có 3/3 lượt hợp lệ; 500–1.000 VU có 0/3, chỉ chẩn đoán quá tải, không là capacity được xác nhận. |

**Benchmark:** 372 lượt đo, 328 hợp lệ, 44 bị loại; chỉ 107 nhóm đủ 3 lượt dùng cho matched comparison. Direct tắt cả 3 tính năng; Cache chỉ bật Dutch cache; Final bật cache + limiter + bulkhead (terminal cache tắt). Không gộp kết quả khác phiên Kaggle V1/V2/V3.

Chi tiết: [Phase 6 — RESULTS.md](https://github.com/kiennkt05/Kronyka/blob/09d513b303638048398134582bb437c3da1da169/docs/phase2/03-scalability/kaggle-phase6-2026-12-18/RESULTS.md), [Phase 7 — RESULTS.md](https://github.com/kiennkt05/Kronyka/blob/09d513b303638048398134582bb437c3da1da169/docs/phase2/03-scalability/kaggle-phase7-2026-12-19/RESULTS.md), [KAGGLE.md — tái lập benchmark](https://github.com/kiennkt05/Kronyka/blob/09d513b303638048398134582bb437c3da1da169/docs/phase2/03-scalability/KAGGLE.md).

**Regression và CI:** 358/358 test pass/mode cache on/off (89 PostgreSQL/mode, không skip; lần cache-on đầu lỗi Docker, rerun pass). Phase 7: 18 Dutch race (8 buyer/race) đều 1 sale/7 conflict; 1.080 settlement (18 run × 60), P95 DB update V2-dual 4,217 s, Final 4,589 s (khác client-observed B06). [CI](https://github.com/kiennkt05/Kronyka/actions/runs/51117606881) của PR #3 merge ngày 23/12/2026 pass PostgreSQL suite và test/build. Không phải benchmark trên SHA merge.

Chi tiết: [V3 — QA.md](https://github.com/kiennkt05/Kronyka/blob/09d513b303638048398134582bb437c3da1da169/docs/phase2/03-scalability/QA.md), [Phase 2 — FINAL_REPORT.md](https://github.com/kiennkt05/Kronyka/blob/09d513b303638048398134582bb437c3da1da169/docs/phase2/FINAL_REPORT.md).

---

## 6. Tổng kết Phase 2

**Kết luận:** V1 chuẩn hóa đo và tăng hiệu quả read; V2 bảo đảm invariant ghi, settlement idempotent và failover app đã kiểm thử; V3 giảm truy vấn lặp, kiểm soát overload. Giữ 12 operation nghiệp vụ và success envelope. PostgreSQL, Nginx và từng Redis vẫn là single point of failure; callback không durable, quota state có thể mất khi Redis restart. Khi write mất response cần xác minh trước retry. Giữ profile ở điểm tải đã kiểm chứng, không khẳng định scale/latency cải thiện phổ quát; release/production rollout là bước riêng.

---

## Tài liệu tham chiếu

- [Kronyka — README](https://github.com/kiennkt05/Kronyka/blob/09d513b303638048398134582bb437c3da1da169/README.md).

- [Foundation — RESULTS.md](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/docs/phase2/01-foundation/RESULTS.md).

- [Reliability — RESULTS.md](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/docs/phase2/02-reliability/RESULTS.md).

- [B06 benchmark evidence](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/docs/phase2/02-reliability/evidence/b06-kaggle-benchmark.txt).

- [Notification contract](https://github.com/kiennkt05/Kronyka/blob/a7175bbda1fedeca4cb808a0523914b87ff08b8a/docs/phase2/02-reliability/NOTIFICATION-CONTRACT.md).

- [ADR-005 — Cache-aside](https://github.com/kiennkt05/Kronyka/blob/09d513b303638048398134582bb437c3da1da169/docs/phase2/adr/ADR-005-cache-aside.md).

- [ADR-006 — Overload protection](https://github.com/kiennkt05/Kronyka/blob/09d513b303638048398134582bb437c3da1da169/docs/phase2/adr/ADR-006-overload-protection.md).

- [Scalability — Phase 6 calibration](https://github.com/kiennkt05/Kronyka/blob/09d513b303638048398134582bb437c3da1da169/docs/phase2/03-scalability/kaggle-phase6-2026-12-18/RESULTS.md).

- [Scalability — Phase 7 benchmark](https://github.com/kiennkt05/Kronyka/blob/09d513b303638048398134582bb437c3da1da169/docs/phase2/03-scalability/kaggle-phase7-2026-12-19/RESULTS.md).

- [Scalability — QA](https://github.com/kiennkt05/Kronyka/blob/09d513b303638048398134582bb437c3da1da169/docs/phase2/03-scalability/QA.md).

- [Phase 2 — FINAL_REPORT.md](https://github.com/kiennkt05/Kronyka/blob/09d513b303638048398134582bb437c3da1da169/docs/phase2/FINAL_REPORT.md); [PR #3](https://github.com/kiennkt05/Kronyka/pull/3).

- [Diff toàn bộ Phase 2](https://github.com/kiennkt05/Kronyka/compare/12b4314157a22f0b18f1a0931a61eac363e23cce...09d513b303638048398134582bb437c3da1da169).
