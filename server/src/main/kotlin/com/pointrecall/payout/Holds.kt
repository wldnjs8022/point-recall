package com.pointrecall.payout

import com.pointrecall.web.Rejected
import com.pointrecall.web.Rejected.Reason
import java.sql.ResultSet
import java.time.Duration
import java.time.OffsetDateTime
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionSynchronizationManager

/**
 * @property quietAt 멈추기 전에 시작한 일이 모두 끝난 것을 확인한 때. 비어 있으면 돈은 막혔지만 아직 "멈췄다"고 말할 수 없다
 */
data class Hold(
    val id: Long,
    val payout: Long,
    val reason: String,
    val placedBy: String,
    val placedAt: OffsetDateTime,
    val quietAt: OffsetDateTime?,
    val releasedBy: String?,
    val releasedAt: OffsetDateTime?,
)

/**
 * 지급을 멈춘다. 이미 나간 돈까지 한 줄로 막는다.
 *
 * 줄을 넣는 순간부터 새 결제는 그 돈을 쓰지 못한다. 하지만 그 전에 봉투를 확인한 결제는 아직 끝나지 않았을 수 있다. 그래서 줄을 커밋한
 * 다음 번호표를 받고, 그보다 작은 번호의 트랜잭션이 모두 끝난 뒤에 답한다. 돈을 움직이는 쪽은 번호부터 받고 멈춤을 보므로(Ledger),
 * 멈춤을 보지 못한 트랜잭션은 모두 이 번호보다 작다.
 */
@Component
class Holds(private val db: JdbcClient) {

    /** [wait]가 지나도 끝나지 않은 일이 있으면 [Hold.quietAt]이 빈 채로 돌려준다. 돈은 그때도 막혀 있다. */
    fun place(payout: Long, reason: String, by: String, wait: Duration = Duration.ofSeconds(5)): Hold {
        // 바깥 트랜잭션 안에서 부르면 멈춤이 커밋되지 않은 채로 기다리게 된다.
        check(!TransactionSynchronizationManager.isActualTransactionActive()) { "멈춤은 트랜잭션 밖에서 건다" }
        val id = try {
            db.sql("INSERT INTO hold (payout, reason, placed_by) VALUES (?, ?, ?) RETURNING id")
                .params(payout, reason, by).query(Long::class.java).single()
        } catch (_: DataIntegrityViolationException) {
            throw Rejected(Reason.NOT_FOUND, "${payout}번 지급이 없습니다")
        }
        takeTicket()
        val until = System.nanoTime() + wait.toNanos()
        while (true) {
            confirm()
            val hold = find(id)
            if (hold.quietAt != null || System.nanoTime() > until) return hold
            Thread.sleep(2)
        }
    }

    /** 확인을 마치지 못하고 죽은 서버가 남긴 멈춤을 이어서 확인한다. fixedDelay로 하면 대사와 한 스레드를 나눠 써서 대사가 길 때 함께 늦는다. */
    @Scheduled(fixedRate = 1_000)
    fun confirmLeft() {
        val left = db.sql("SELECT EXISTS (SELECT 1 FROM hold WHERE quiet_at IS NULL)").query(Boolean::class.java).single()
        if (left) {
            takeTicket()
            confirm()
        }
    }

    fun active(payout: Long): List<Hold> =
        db.sql("SELECT * FROM hold WHERE payout = ? AND released_at IS NULL ORDER BY id").param(payout).query(::hold).list()

    fun all(payout: Long): List<Hold> =
        db.sql("SELECT * FROM hold WHERE payout = ? ORDER BY id").param(payout).query(::hold).list()

    /** 이 문장이 받는 번호가 번호표다. 멈춤이 커밋된 다음의 문장이어야 한다. */
    private fun takeTicket() {
        db.sql("UPDATE hold SET ticket = pg_current_xact_id() WHERE quiet_at IS NULL AND ticket IS NULL").update()
    }

    /** 번호표보다 작은 번호가 모두 끝난 멈춤에 확인한 때를 적는다. */
    private fun confirm() {
        db.sql(
            """
            UPDATE hold SET quiet_at = clock_timestamp()
            WHERE quiet_at IS NULL AND ticket <= pg_snapshot_xmin(pg_current_snapshot())
            """
        ).update()
    }

    private fun find(id: Long): Hold = db.sql("SELECT * FROM hold WHERE id = ?").param(id).query(::hold).single()

    private fun hold(row: ResultSet, @Suppress("UNUSED_PARAMETER") index: Int) = Hold(
        id = row.getLong("id"),
        payout = row.getLong("payout"),
        reason = row.getString("reason"),
        placedBy = row.getString("placed_by"),
        placedAt = row.getObject("placed_at", OffsetDateTime::class.java),
        quietAt = row.getObject("quiet_at", OffsetDateTime::class.java),
        releasedBy = row.getString("released_by"),
        releasedAt = row.getObject("released_at", OffsetDateTime::class.java),
    )
}
