package com.pointrecall.payout

import com.pointrecall.web.Rejected
import com.pointrecall.web.Rejected.Reason
import java.sql.ResultSet
import java.time.Duration
import java.time.OffsetDateTime
import javax.sql.DataSource
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionSynchronizationManager

/**
 * @property birth 지급이 달고 태어난 '시작 전'인가
 * @property quietAt 멈추기 전에 시작한 일이 모두 끝난 것을 확인한 때. 비어 있으면 새로 나가는 돈은 막혔지만 아직 "멈췄다"고 말할 수 없다
 */
data class Hold(
    val id: Long,
    val payout: Long,
    val birth: Boolean,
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
 * **다음에** 지갑을 잠그고 있는 트랜잭션을 찾아, 모두 끝난 뒤에 답한다. 돈을 움직이는 쪽은 거꾸로 지갑을 잠근 **다음에** 멈춤을 본다(Ledger).
 * 둘 다 먼저 알리고 나서 상대를 보므로, 멈춤을 보지 못한 트랜잭션은 반드시 여기서 보인다.
 */
@Component
class Holds(private val db: JdbcClient, @Qualifier(StopPool.NAME) stopPool: DataSource) {
    private val urgent = JdbcClient.create(stopPool)

    /** [wait]가 지나도 끝나지 않은 일이 있으면 [Hold.quietAt]이 빈 채로 돌려준다. 새로 온 결제는 그때도 이 돈을 쓰지 못한다. */
    fun place(payout: Long, reason: String, by: String, wait: Duration = Duration.ofSeconds(5)): Hold {
        val id = block(payout, reason, by)
        if (moversEnded(wait)) confirm(listOf(id))
        val hold = urgent.sql("SELECT * FROM hold WHERE id = ?").param(id).query(::hold).single()
        if (hold.releasedAt != null) throw Rejected(Reason.NOT_ON_HOLD, "기다리는 사이에 이 멈춤이 풀렸습니다(${hold.releasedBy})")
        return hold
    }

    /** 줄만 넣고 기다리지 않는다. 확인은 [confirmLeft]가 이어서 한다. */
    fun block(payout: Long, reason: String, by: String): Long {
        // 바깥 트랜잭션 안에서 부르면 멈춤이 커밋되지 않은 채로 하던 일을 찾는다.
        check(!TransactionSynchronizationManager.isActualTransactionActive()) { "멈춤은 트랜잭션 밖에서 건다" }
        return try {
            urgent.sql("INSERT INTO hold (payout, reason, placed_by) VALUES (?, ?, ?) RETURNING id")
                .params(payout, reason, by).query(Long::class.java).single()
        } catch (_: DataIntegrityViolationException) {
            throw Rejected(Reason.NOT_FOUND, "${payout}번 지급이 없습니다")
        }
    }

    /**
     * 아직 확인하지 못한 멈춤을 확인한다. 대사가 건 것과, 멈춤을 건 서버가 답하기 전에 죽은 것이 그렇다. 남은 멈춤을 먼저 읽고 나서 하던 일을
     * 찾아야 한다. 거꾸로 하면 그사이에 걸린 멈춤에 확인하지도 않고 "멈췄다"고 적는다.
     *
     * 부를 때마다 하던 일을 새로 찾으므로, 결제 하나가 걸릴 수 있는 시간(2초)보다 오래 기다려야 언젠가는 끝난다. fixedDelay로 하면 대사와 한
     * 스레드를 나눠 써서 대사가 길 때 함께 늦는다.
     */
    @Scheduled(fixedRate = 1_000)
    fun confirmLeft() {
        val left = urgent.sql("SELECT id FROM hold WHERE quiet_at IS NULL AND released_at IS NULL").query { row, _ -> row.getLong("id") }.list()
        if (left.isNotEmpty() && moversEnded(Duration.ofSeconds(3))) confirm(left)
    }

    fun active(payout: Long): List<Hold> =
        db.sql("SELECT * FROM hold WHERE payout = ? AND released_at IS NULL ORDER BY id").param(payout).query(::hold).list()

    fun all(payout: Long): List<Hold> =
        db.sql("SELECT * FROM hold WHERE payout = ? ORDER BY id").param(payout).query(::hold).list()

    /**
     * 지금 돈을 움직이고 있는 트랜잭션이 모두 끝나기를 기다린다. 그사이 새로 온 것은 멈춤을 보므로 기다리지 않는다. pg_locks는 읽을 때마다
     * PostgreSQL의 잠금 관리자를 잠깐 붙잡으므로, 오래 걸릴수록 뜸하게 묻는다.
     */
    private fun moversEnded(wait: Duration): Boolean {
        var movers = urgent.sql("SELECT virtualtransaction FROM pg_locks WHERE $ON_WALLET").query { row, _ -> row.getString(1) }.list()
        val until = System.nanoTime() + wait.toNanos()
        var pause = 2L
        while (movers.isNotEmpty() && System.nanoTime() < until) {
            Thread.sleep(pause)
            pause = minOf(pause * 2, 32)
            movers = urgent.sql("SELECT virtualtransaction FROM pg_locks WHERE virtualtransaction = ANY (?) AND $ON_WALLET")
                .param(movers.toTypedArray()).query { row, _ -> row.getString(1) }.list()
        }
        return movers.isEmpty()
    }

    /** 그사이 풀렸으면 적지 않는다. 풀린 뒤에 "멈췄다"고 적으면, 그동안 제대로 나간 돈이 샌 돈으로 보인다. */
    private fun confirm(holds: List<Long>) {
        urgent.sql(
            """
            UPDATE hold SET quiet_at = clock_timestamp(), quiet_snapshot = pg_current_snapshot()
            WHERE id = ANY (?) AND quiet_at IS NULL AND released_at IS NULL
            """
        ).param(holds.toLongArray()).update()
    }

    private fun hold(row: ResultSet, @Suppress("UNUSED_PARAMETER") index: Int) = Hold(
        id = row.getLong("id"),
        payout = row.getLong("payout"),
        birth = row.getBoolean("birth"),
        reason = row.getString("reason"),
        placedBy = row.getString("placed_by"),
        placedAt = row.getObject("placed_at", OffsetDateTime::class.java),
        quietAt = row.getObject("quiet_at", OffsetDateTime::class.java),
        releasedBy = row.getString("released_by"),
        releasedAt = row.getObject("released_at", OffsetDateTime::class.java),
    )

    companion object {
        /**
         * 지갑 줄을 잠그면(SELECT … FOR NO KEY UPDATE) PostgreSQL이 wallet 테이블에 ROW SHARE 잠금을 함께 걸고 트랜잭션이 끝날 때까지 쥔다.
         * 줄 잠금은 pg_locks에 나오지 않지만 이것은 나온다.
         */
        internal const val ON_WALLET = "relation = 'wallet'::regclass AND mode = 'RowShareLock' " +
            "AND database = (SELECT oid FROM pg_database WHERE datname = current_database())"
    }
}
