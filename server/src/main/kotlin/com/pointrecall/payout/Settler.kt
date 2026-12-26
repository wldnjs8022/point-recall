package com.pointrecall.payout

import com.pointrecall.ledger.Envelope
import com.pointrecall.ledger.Ledger
import com.pointrecall.ledger.Ledger.LockedWallets
import com.pointrecall.ledger.Ledger.Unsettled
import com.pointrecall.ledger.Move
import com.pointrecall.ledger.Move.Kind
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

/**
 * 봉투를 맞춘다. 처음 지급도, 되찾기도 여기서 한다. 어디까지 했는지는 따로 적지 않는다. 맞지 않는 봉투가 곧 남은 일이라서, 죽었다
 * 살아나도 이어 갈 자리를 찾을 필요가 없다.
 */
@Component
class Settler(private val db: JdbcClient, private val tx: TransactionTemplate, private val ledger: Ledger) {

    /**
     * 할 일이 남았고 멈추지 않은 지급. 맞지 않는 봉투의 색인 두 개를 지급 번호로 건너뛰며 찾는다. 쉴 때도 1초에 몇 번씩 묻기 때문에, 이미 맞춘
     * 봉투가 아무리 많아도 읽지 않아야 한다. EXISTS로 물으면 PostgreSQL은 그런 봉투가 흔하다고 어림하고 표를 처음부터 다 읽는다.
     */
    fun waiting(): List<Long> =
        db.sql(
            """
            WITH RECURSIVE found (payout) AS (
                SELECT 0::bigint
                UNION ALL
                SELECT least(
                    (SELECT e.payout FROM envelope e WHERE e.payout > found.payout AND e.remaining < e.keep
                     ORDER BY e.payout, e.wallet LIMIT 1),
                    (SELECT e.payout FROM envelope e WHERE e.payout > found.payout AND (e.remaining > e.keep OR e.repaid > e.debt)
                     ORDER BY e.payout, e.wallet LIMIT 1)
                ) FROM found WHERE found.payout IS NOT NULL
            )
            SELECT payout FROM found
            WHERE payout > 0 AND NOT EXISTS (SELECT 1 FROM hold h WHERE h.payout = found.payout AND h.released_at IS NULL)
            ORDER BY payout
            """
        ).query { row, _ -> row.getLong("payout") }.list()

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

    private fun moves(envelope: Envelope): List<Move> = buildList {
        val (give, giveBack, take, refund) = envelope.settlement()
        if (give > 0) add(Move(Kind.GIVE, null, envelope.id, give))
        if (giveBack > 0) add(Move(Kind.GIVE_BACK, null, envelope.id, giveBack))
        if (take > 0) add(Move(Kind.TAKE, envelope.id, null, take))
        if (refund > 0) add(Move(Kind.REFUND, envelope.id, ledger.open(envelope.wallet, refund), refund))
    }

    companion object {
        const val BATCH = 100
    }
}
