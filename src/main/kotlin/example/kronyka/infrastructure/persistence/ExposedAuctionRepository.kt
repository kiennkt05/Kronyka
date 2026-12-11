package example.kronyka.infrastructure.persistence

import example.kronyka.domain.model.SettlementBacklog
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.count
import org.jetbrains.exposed.v1.core.min
import example.kronyka.domain.model.Auction
import example.kronyka.domain.model.AuctionPage
import example.kronyka.domain.model.AuctionStatus
import example.kronyka.domain.model.AuctionType
import example.kronyka.domain.model.VickreyAuction
import example.kronyka.domain.repository.AuctionRepository
import example.kronyka.infrastructure.persistence.tables.AuctionTable
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.notInList
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.andWhere
import org.jetbrains.exposed.v1.jdbc.upsert
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.uuid.Uuid
import example.kronyka.domain.model.DutchAuction
import org.jetbrains.exposed.v1.jdbc.update
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.greater

private fun ResultRow.toDomain(): Auction =
    when (this[AuctionTable.type]) {
        AuctionType.VICKREY -> VickreyAuction(
            id = this[AuctionTable.id],
            sellerId = this[AuctionTable.sellerId],
            title = this[AuctionTable.title],
            status = this[AuctionTable.status],
            startTime = this[AuctionTable.startTime],
            endTime = this[AuctionTable.endTime],
            winnerId = this[AuctionTable.winnerId],
            finalPrice = this[AuctionTable.finalPrice],
            version = this[AuctionTable.version],
            createdAt = this[AuctionTable.createdAt],
            reservePrice = checkNotNull(this[AuctionTable.reservePrice]) {
                "Reserve price of auction ${this[AuctionTable.id]} is null"
            },
            commitEndTime = checkNotNull(this[AuctionTable.commitEndTime]) {
                "Commit end time of auction ${this[AuctionTable.id]} is null"
            },
            revealEndTime = checkNotNull(this[AuctionTable.revealEndTime]) {
                "Reveal end time of auction ${this[AuctionTable.id]} is null"
            },
            secondBidderId = this[AuctionTable.secondBidderId]
        )
        AuctionType.DUTCH -> DutchAuction(
            id = this[AuctionTable.id],
            sellerId = this[AuctionTable.sellerId],
            title = this[AuctionTable.title],
            status = this[AuctionTable.status],
            startTime = this[AuctionTable.startTime],
            endTime = this[AuctionTable.endTime],
            winnerId = this[AuctionTable.winnerId],
            finalPrice = this[AuctionTable.finalPrice],
            version = this[AuctionTable.version],
            createdAt = this[AuctionTable.createdAt],
            startPrice = checkNotNull(this[AuctionTable.startPrice]),
            floorPrice = checkNotNull(this[AuctionTable.floorPrice]),
            stepDecrement = checkNotNull(this[AuctionTable.stepDecrement]),
            stepIntervalSeconds = checkNotNull(this[AuctionTable.stepIntervalSeconds])
        )
    }

@Repository
class ExposedAuctionRepository : AuctionRepository {
    @Transactional(readOnly = true)
    override fun findAll(type: AuctionType?, status: AuctionStatus?, offset: Long, limit: Int): AuctionPage {
        val query = AuctionTable.selectAll()
        type?.let { selectedType -> query.andWhere { AuctionTable.type eq selectedType } }

        status?.let { selectedStatus ->
            val now = Clock.System.now()
            when (selectedStatus) {
                AuctionStatus.COMMIT -> query.andWhere {
                    (AuctionTable.type eq AuctionType.VICKREY) and
                            (AuctionTable.status eq AuctionStatus.COMMIT) and
                            (AuctionTable.commitEndTime greater now)
                }
                AuctionStatus.REVEAL -> query.andWhere {
                    (AuctionTable.type eq AuctionType.VICKREY) and
                            (AuctionTable.status eq AuctionStatus.COMMIT) and
                            (AuctionTable.commitEndTime lessEq now) and
                            (AuctionTable.revealEndTime greater now)
                }
                AuctionStatus.ACTIVE -> query.andWhere {
                    (AuctionTable.type eq AuctionType.DUTCH) and
                            (AuctionTable.status eq AuctionStatus.ACTIVE) and
                            (AuctionTable.endTime greater now)
                }
                AuctionStatus.EXPIRED -> query.andWhere {
                    ((AuctionTable.type eq AuctionType.DUTCH) and
                            (AuctionTable.status eq AuctionStatus.ACTIVE) and
                            (AuctionTable.endTime lessEq now)) or
                            ((AuctionTable.type eq AuctionType.VICKREY) and
                                    (AuctionTable.status eq AuctionStatus.COMMIT) and
                                    (AuctionTable.revealEndTime lessEq now))
                }
                AuctionStatus.SOLD, AuctionStatus.SETTLED, AuctionStatus.CANCELLED -> {
                    query.andWhere { AuctionTable.status eq selectedStatus }
                }
            }
        }

        val total = query.count()
        val items = query
            .orderBy(AuctionTable.createdAt to SortOrder.DESC, AuctionTable.id to SortOrder.DESC)
            .limit(limit)
            .offset(offset)
            .map { it.toDomain() }
        return AuctionPage(items, total)
    }
    @Transactional
    override fun findById(id: Uuid): Auction? =
        AuctionTable.selectAll().where {
            AuctionTable.id eq id
        }
            .singleOrNull()
            ?.toDomain()

    // A row lock taken outside a transaction would be released at once, so locking reads require one.
    @Transactional(propagation = Propagation.MANDATORY)
    override fun findByIdForShare(id: Uuid): Auction? = findLocked(id, RowLock.SHARED)

    @Transactional(propagation = Propagation.MANDATORY)
    override fun findByIdForUpdate(id: Uuid): Auction? = findLocked(id, RowLock.EXCLUSIVE)

    private fun findLocked(id: Uuid, lock: RowLock): Auction? =
        AuctionTable.selectAll().where { AuctionTable.id eq id }
            .forUpdate(lock.option())
            .singleOrNull()
            ?.toDomain()
    @Transactional
    override fun tryCompleteDutchPurchase(
        auctionId: Uuid,
        buyerId: Uuid,
        expectedVersion: Long,
        finalPrice: Long,
        now: Instant
    ): Boolean {
        if (finalPrice < 0) return false

        val updatedRows = AuctionTable.update({
            (AuctionTable.id eq auctionId) and
                    (AuctionTable.type eq AuctionType.DUTCH) and
                    (AuctionTable.status eq AuctionStatus.ACTIVE) and
                    (AuctionTable.winnerId.isNull()) and
                    (AuctionTable.version eq expectedVersion) and
                    (AuctionTable.startTime lessEq now) and
                    (AuctionTable.endTime greater now)
        }) {
            it[AuctionTable.status] = AuctionStatus.SOLD
            it[AuctionTable.winnerId] = buyerId
            it[AuctionTable.finalPrice] = finalPrice
            it[AuctionTable.version] = expectedVersion + 1
        }

        return updatedRows == 1
    }

        @Transactional
        override fun tryCancelDutchAuction(
            auctionId: Uuid,
            sellerId: Uuid,
            expectedVersion: Long
        ): Boolean {

            val updatedRows = AuctionTable.update({
                (AuctionTable.id eq auctionId) and
                        (AuctionTable.type eq AuctionType.DUTCH) and
                        (AuctionTable.sellerId eq sellerId) and
                        (AuctionTable.status eq AuctionStatus.ACTIVE) and
                        (AuctionTable.winnerId.isNull()) and
                        (AuctionTable.version eq expectedVersion)
            }) {
                it[AuctionTable.status] = AuctionStatus.CANCELLED
                it[AuctionTable.version] = expectedVersion + 1
            }

            return updatedRows == 1
        }

    @Transactional
    override fun save(auction: Auction) {
        AuctionTable.upsert {
            it[AuctionTable.id] = auction.id
            it[AuctionTable.sellerId] = auction.sellerId
            it[AuctionTable.title] = auction.title
            it[AuctionTable.type] = auction.type
            it[AuctionTable.status] = auction.status
            when (auction) {
                is VickreyAuction -> {
                    it[AuctionTable.reservePrice] = auction.reservePrice
                    it[AuctionTable.commitEndTime] = auction.commitEndTime
                    it[AuctionTable.revealEndTime] = auction.revealEndTime
                    it[AuctionTable.secondBidderId] = auction.secondBidderId
                }
                is DutchAuction -> {
                    it[AuctionTable.startPrice] = auction.startPrice
                    it[AuctionTable.floorPrice] = auction.floorPrice
                    it[AuctionTable.stepDecrement] = auction.stepDecrement
                    it[AuctionTable.stepIntervalSeconds] = auction.stepIntervalSeconds
                }
            }
            it[AuctionTable.startTime] = auction.startTime
            it[AuctionTable.finalPrice] = auction.finalPrice
            it[AuctionTable.endTime] = auction.endTime
            it[AuctionTable.winnerId] = auction.winnerId
            it[AuctionTable.version] = auction.version
            it[AuctionTable.createdAt] = auction.createdAt
        }
    }

    @Transactional(readOnly = true)
    override fun findExpiredUnsettledVickreyAuctions(beforeTime: Instant, limit: Int): List<VickreyAuction> =
        AuctionTable.selectAll().where { dueForSettlement(beforeTime) }
            .orderBy(AuctionTable.revealEndTime, SortOrder.ASC)
            .limit(limit)
            .map { it.toDomain() as VickreyAuction }

    @Transactional(readOnly = true)
    override fun findSettlementBacklog(beforeTime: Instant): SettlementBacklog {
        val count = AuctionTable.id.count()
        val oldest = AuctionTable.revealEndTime.min()
        val row = AuctionTable.select(count, oldest).where { dueForSettlement(beforeTime) }.single()
        return SettlementBacklog(count = row[count], oldestDeadline = row[oldest])
    }

    private fun dueForSettlement(beforeTime: Instant): Op<Boolean> =
        (AuctionTable.type eq AuctionType.VICKREY) and
            (AuctionTable.status notInList listOf(AuctionStatus.SETTLED, AuctionStatus.CANCELLED)) and
            (AuctionTable.revealEndTime lessEq beforeTime)
}
