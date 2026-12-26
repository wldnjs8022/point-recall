package com.pointrecall

import com.pointrecall.audit.Auditor
import com.pointrecall.ledger.Envelope
import com.pointrecall.ledger.Ledger
import com.pointrecall.ledger.Ledger.Unsettled
import com.pointrecall.payout.Holds
import com.pointrecall.payout.Line
import com.pointrecall.payout.Payouts
import com.pointrecall.payout.Plan
import com.pointrecall.payout.Settler
import com.pointrecall.wallet.Requests
import com.pointrecall.wallet.Wallets
import javax.sql.DataSource
import org.assertj.core.api.Assertions.assertThat
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.support.TransactionTemplate

/**
 * 서버를 띄우지 않고 돈을 다루는 코드만 [dataSource] 위에 세운다. 실제 서버와 같은 클래스를 쓴다.
 *
 * @param holds 멈추는 코드를 일부러 틀린 것으로 바꿔 볼 때 쓴다
 */
class Bank(val dataSource: DataSource, holds: (JdbcClient, TransactionTemplate) -> Holds = { db, _ -> Holds(db) }) {
    val db = JdbcClient.create(dataSource)
    private val tx = TransactionTemplate(DataSourceTransactionManager(dataSource))
    val ledger = Ledger(db)
    val requests = Requests(db)
    val wallets = Wallets(db, tx, ledger, requests)
    val settler = Settler(db, tx, ledger)
    val holds = holds(db, tx)
    val payouts = Payouts(db, tx, LongTransaction(db, tx), ledger, settler, this.holds)
    val auditor = Auditor(db, LongTransaction(db, tx), this.holds)

    /** [lines]대로 주는 지급을 만들고, 처음 열 명을 거쳐 풀고, 끝까지 준다. */
    fun paid(vararg lines: Pair<Long, Long>, title: String = "이벤트"): Long {
        val payout = started(*lines, title = title)
        settle(payout)
        return payout
    }

    /** 처음 열 명에게만 주고 풀어 둔다. */
    fun started(vararg lines: Pair<Long, Long>, title: String = "이벤트"): Long {
        val payout = applied(*lines, title = title)
        payouts.sample(payout)
        release(payout)
        return payout
    }

    /** 처음 명단을 적용해 두기만 한다. */
    fun applied(vararg lines: Pair<Long, Long>, title: String = "이벤트"): Long {
        val plan = Plan(lines.count { it.second > 0 }, lines.sumOf { it.second }, lines.maxOf { it.second })
        val payout = payouts.create(title, plan, perSecond = 1_000_000, by = "담당")
        val no = payouts.upload(payout, lines.map { Line(it.first, it.second) }, by = "담당")
        payouts.apply(payout, no, by = "승인", knowsOverlap = true)
        return payout
    }

    /** 멈추고 고친 명단을 적용한다. 맞추지는 않는다. */
    fun corrected(payout: Long, vararg lines: Pair<Long, Long>) {
        holds.place(payout, "명단이 틀렸다", "담당")
        val no = payouts.upload(payout, lines.map { Line(it.first, it.second) }, by = "담당")
        payouts.apply(payout, no, by = "승인", release = holds.active(payout).map { it.id }.toSet())
    }

    fun release(payout: Long) = payouts.release(payout, holds.active(payout).map { it.id }.toSet(), by = "승인")

    /** 남은 일이 없을 때까지 맞춘다. */
    fun settle(payout: Long) {
        for (what in Unsettled.entries) while (settler.step(payout, what) > 0) Unit
    }

    fun settleAll() = settler.waiting().forEach(::settle)

    fun envelopes(wallet: Long): List<Envelope> =
        db.sql("SELECT * FROM envelope WHERE wallet = ? ORDER BY id").param(wallet).query { row, _ ->
            Envelope(
                id = row.getLong("id"), wallet = wallet, payout = row.getObject("payout") as Long?,
                due = row.getLong("due"), given = row.getLong("given"), taken = row.getLong("taken"),
                gone = row.getLong("gone"), repaid = row.getLong("repaid"),
            )
        }.list()

    fun envelope(payout: Long, wallet: Long): Envelope = envelopes(wallet).single { it.payout == payout }

    /** 제 돈 */
    fun own(wallet: Long): Long = envelopes(wallet).filter { it.payout == null }.sumOf { it.remaining }

    /** 원장이나 명단과 다른 봉투. 누구의 것이 어떻게 다른지를 돌려준다. 돈이 오가는 중에도 비어 있어야 한다. */
    fun mismatches(): List<Pair<Long, String>> =
        db.sql("SELECT * FROM mismatch ORDER BY payout, wallet").query { row, _ ->
            row.getLong("wallet") to
                "지급 ${row.getString("payout")}: ${row.getString("against")}은 ${row.getString("expected")}인데 봉투는 ${row.getString("actual")}"
        }.list()

    /** 다 맞춘 사람 가운데 처음부터 맞게 받은 것과 다른 사람. 비어 있어야 한다. */
    fun notRight(): List<Pair<Long, String>> =
        db.sql("SELECT * FROM right_world WHERE settled AND has <> should ORDER BY wallet").query { row, _ ->
            row.getLong("wallet") to "처음부터 맞게 줬으면 ${row.getLong("should")}원인데 ${row.getLong("has")}원"
        }.list()

    /**
     * "멈췄다"고 답한 때부터 풀릴 때까지 그 지급의 봉투에서 움직인 돈. 비어 있어야 한다. 취소한 돈이 돌아오는 것은 괜찮다.
     *
     * 언제 적었는지가 아니라 언제 커밋했는지를 본다. 적고 나서 늦게 커밋한 것이 바로 찾으려는 것이기 때문이다. 처음 열 명에게 주는 것은 '시작
     * 전'에 하는 일이라 뺀다(번호표가 0인 멈춤이다).
     */
    fun leaks(): List<Pair<Long, String>> =
        db.sql(
            """
            SELECT e.wallet, format('지급 %s: 멈췄다고 답한 뒤에 %s %s원', e.payout, t.kind, t.amount) AS leak
            FROM transfer t JOIN envelope e ON e.id IN (t.src, t.dst) JOIN hold h ON h.payout = e.payout
            WHERE t.kind <> 'CANCEL' AND h.ticket <> '0' AND pg_xact_commit_timestamp(t.xmin) > h.quiet_at
              AND (h.released_at IS NULL OR pg_xact_commit_timestamp(t.xmin) < pg_xact_commit_timestamp(h.xmin))
            ORDER BY t.id
            """
        ).query { row, _ -> row.getLong("wallet") to row.getString("leak") }.list()

    /** 다 맞췄고, 모든 사람이 처음부터 맞게 받은 것과 같고, 멈춘 돈은 움직인 적이 없다. */
    fun assertRight() {
        settleAll()
        assertThat(mismatches()).isEmpty()
        assertThat(notRight()).isEmpty()
        assertThat(leaks()).isEmpty()
        assertThat(db.sql("SELECT wallet FROM right_world WHERE NOT settled").query { row, _ -> row.getLong(1) }.list()).isEmpty()
    }
}
