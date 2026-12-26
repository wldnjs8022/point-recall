package com.pointrecall.wallet

import com.pointrecall.web.Rejected
import com.pointrecall.web.Rejected.Reason
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component

/**
 * @property usable 지금 쓸 수 있는 돈
 * @property frozen 확인하는 중이라 쓸 수 없는 돈
 * @property owed 갚을 돈
 * @property envelopes 제 돈과 지급마다 하나씩. 돈이 들어 있거나, 되찾아 갔거나, 갚을 돈이 있는 것만 있다
 */
data class WalletView(val id: Long, val usable: Long, val frozen: Long, val owed: Long, val envelopes: List<Part>) {

    /**
     * @property payout 이 돈을 준 지급. 없으면 제 돈이다
     * @property taken 잘못 받아서 되찾아 간 돈
     */
    data class Part(val payout: Long?, val title: String?, val usable: Long, val frozen: Long, val owed: Long, val taken: Long)
}

@Component
class WalletReader(private val db: JdbcClient) {

    /** 제 돈 봉투는 여럿이어도 하나로 더해서 보여 준다. */
    fun read(wallet: Long): WalletView {
        val parts = db.sql(
            """
            SELECT e.payout, p.title, sum(e.remaining) AS remaining, sum(greatest(e.debt - e.repaid, 0)) AS owed, sum(e.taken) AS taken,
                   sum(least(e.remaining, e.keep)) FILTER (WHERE NOT EXISTS (
                       SELECT 1 FROM hold h WHERE h.payout = e.payout AND h.released_at IS NULL)) AS usable
            FROM wallet w
            LEFT JOIN envelope e ON e.wallet = w.id AND (e.remaining > 0 OR e.taken > 0 OR e.debt > e.repaid)
            LEFT JOIN payout p ON p.id = e.payout
            WHERE w.id = ?
            GROUP BY e.payout, p.title ORDER BY e.payout DESC NULLS LAST
            """
        ).param(wallet).query { row, _ ->
            val usable = row.getLong("usable")
            WalletView.Part(
                row.getObject("payout") as Long?, row.getString("title"),
                usable, frozen = row.getLong("remaining") - usable, owed = row.getLong("owed"), taken = row.getLong("taken"),
            )
        }.list()
        if (parts.isEmpty()) throw Rejected(Reason.NOT_FOUND, "${wallet}번 지갑이 없습니다")
        return WalletView(
            wallet, parts.sumOf { it.usable }, parts.sumOf { it.frozen }, parts.sumOf { it.owed },
            parts.filter { it.usable > 0 || it.frozen > 0 || it.owed > 0 || it.taken > 0 },
        )
    }
}
