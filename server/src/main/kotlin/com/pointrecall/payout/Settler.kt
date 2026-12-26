package com.pointrecall.payout

import com.pointrecall.ledger.Envelope
import com.pointrecall.ledger.Ledger
import com.pointrecall.ledger.Ledger.LockedWallets
import com.pointrecall.ledger.Ledger.Unsettled
import com.pointrecall.ledger.Move
import com.pointrecall.ledger.Move.Kind
import kotlin.math.ceil
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

/**
 * 봉투를 맞춘다. 처음 지급도, 되찾기도 여기서 한다. 어디까지 했는지는 따로 적지 않는다. 맞지 않는 봉투가 곧 남은 일이라서, 죽었다
 * 살아나도 이어 갈 자리를 찾을 필요가 없다.
 */
@Component
class Settler(private val db: JdbcClient, private val tx: TransactionTemplate, private val ledger: Ledger) {

    /** @property rest 정한 빠르기대로라면 몇 밀리초 뒤에 또 줄 수 있나. 0 이하면 지금 준다. 되찾을 때는 보지 않는다 */
    data class Waiting(val payout: Long, val rest: Long)

    /**
     * [what]이 남았고 멈추지 않은 지급. 줄 때가 먼저 온 것부터 [MANY]개까지다. 맞지 않는 봉투의 색인을 지급 번호로 건너뛰며 찾는다. 쉴 때도 1초에
     * 몇 번씩 묻기 때문에, 이미 맞춘 봉투가 아무리 많아도 읽지 않아야 한다. EXISTS로 물으면 PostgreSQL은 그런 봉투가 흔하다고 어림하고 표를
     * 처음부터 다 읽는다.
     */
    fun waiting(what: Unsettled): List<Waiting> =
        db.sql(
            """
            WITH RECURSIVE found (payout) AS (
                SELECT 0::bigint
                UNION ALL
                SELECT (SELECT e.payout FROM envelope e WHERE e.payout > found.payout AND (${what.condition}) ORDER BY e.payout, e.wallet LIMIT 1)
                FROM found WHERE found.payout IS NOT NULL
            )
            SELECT p.id, (extract(epoch FROM p.next_at - clock_timestamp()) * 1000)::float8 AS rest
            FROM found JOIN payout p ON p.id = found.payout
            WHERE NOT EXISTS (SELECT 1 FROM hold h WHERE h.payout = p.id AND h.released_at IS NULL)
            ORDER BY p.next_at, p.id LIMIT $MANY
            """
        ).query { row, _ -> Waiting(row.getLong("id"), ceil(row.getDouble("rest")).toLong()) }.list()

    /** 봉투를 [size]개까지 맞추고 몇 개를 맞췄는지 돌려준다. 멈췄으면 0이다. */
    fun step(payout: Long, what: Unsettled, size: Int = BATCH): Int = tx.execute {
        val wallets = ledger.lockUnsettled(payout, what, size)
        if (wallets.size == 0 || ledger.held(wallets)) 0 else settle(wallets).size
    }

    /** 잠근 지갑의 봉투를 맞춘다. 멈췄는지는 부르는 쪽이 본다. */
    fun settle(wallets: LockedWallets): List<Envelope> {
        val envelopes = ledger.unsettled(wallets)
        ledger.post(null, envelopes.flatMap(::moves))
        return envelopes
    }

    /** 되찾을 돈이 있으면 되찾기만 한다. 돌려줄 돈도 있으면 다음 걸음에 돌려준다. 그래야 나가는 돈이 모두 정한 빠르기를 따른다. */
    private fun moves(envelope: Envelope): List<Move> = buildList {
        val (give, giveBack, take, refund) = envelope.settlement()
        if (take > 0) return listOf(Move(Kind.TAKE, envelope.id, null, take))
        if (give > 0) add(Move(Kind.GIVE, null, envelope.id, give))
        if (giveBack > 0) add(Move(Kind.GIVE_BACK, null, envelope.id, giveBack))
        if (refund > 0) add(Move(Kind.REFUND, envelope.id, ledger.open(envelope.wallet, refund), refund))
    }

    companion object {
        const val BATCH = 100

        /** 한 번에 찾는 지급의 수. 나가는 지급이 아무리 많아도 일꾼이 금방 돌아와 되찾을 것이 생겼는지 본다. */
        const val MANY = 20
    }
}
