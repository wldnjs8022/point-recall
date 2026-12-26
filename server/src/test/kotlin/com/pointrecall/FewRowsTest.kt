package com.pointrecall

import com.pointrecall.ledger.Ledger.Unsettled
import com.pointrecall.wallet.WalletReader
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedClass
import org.junit.jupiter.params.provider.EnumSource
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.support.TransactionTemplate

/**
 * 한 사람의 일은 몇 줄만 읽고 끝나야 한다. 같은 답이 나오는 SQL도 조금만 다르게 쓰면 PostgreSQL이 표를 처음부터 다 읽는 계획을 고른다. 틀리지는
 * 않고 느려지기만 해서 다른 테스트에는 걸리지 않는다. 그래서 PostgreSQL이 세어 둔 "읽은 줄"을 본다. 계획은 통계에 따라서도 달라지므로, 통계가
 * 새것일 때와 지급을 만들기 전에 낸 낡은 것일 때를 모두 본다.
 */
@ParameterizedClass(name = "통계가 {0}")
@EnumSource
class FewRowsTest(statistics: Statistics) {
    private val world = worlds.getValue(statistics).value
    private val bank = world.bank
    private val payouts = world.payouts
    private val tx = TransactionTemplate(DataSourceTransactionManager(bank.dataSource))

    @Test
    fun `지난 지급이 쌓여 있어도 이용자의 일은 제 봉투만 읽는다`() {
        assertThat(read { bank.wallets.pay("pay", ME, 6_000) }).isLessThan(FEW)
        assertThat(read { bank.wallets.cancel("cancel", "pay") }).isLessThan(FEW)
        assertThat(read { bank.wallets.send("send", ME, FRIEND, 6_000) }).isLessThan(FEW)
        assertThat(read { WalletReader(bank.db).read(ME) }).isLessThan(FEW)

        bank.payouts.correct(payouts.first(), ME, 0, "문의", "상담")
        bank.settle(payouts.first())
        assertThat(read { bank.wallets.repay("repay", ME, payouts.first(), 1_000) }).isLessThan(FEW)
    }

    @Test
    fun `남은 일을 찾는 일꾼은 이미 맞춘 봉투를 읽지 않는다`() {
        val payout = payouts.last()
        assertThat(read { assertThat(bank.waiting()).doesNotContain(payout) }).isLessThan(FEW)
        assertThat(read { Unsettled.entries.forEach { assertThat(bank.settler.step(payout, it)).isZero() } }).isLessThan(FEW)

        // 마지막 한 사람만 맞지 않아도 그 사람만 읽는다.
        assertThat(read { bank.payouts.correct(payout, PEOPLE, 0, "문의", "상담") }).isLessThan(FEW)
        assertThat(read { assertThat(bank.waiting()).contains(payout) }).isLessThan(FEW)
        assertThat(read { assertThat(bank.settler.step(payout, Unsettled.OVER)).isEqualTo(1) }).isLessThan(FEW)
    }

    @Test
    fun `처음 열 명에게 주고 풀 때 나머지 사람의 봉투는 읽지 않는다`() {
        val payout = bank.applied(*everyone(), title = "새 지급")
        assertThat(read { assertThat(bank.payouts.sample(payout)).hasSize(10) }).isLessThan(FEW)
        assertThat(read { bank.payouts.sample(payout) }).isLessThan(FEW)
        assertThat(read { bank.release(payout) }).isLessThan(FEW)
        bank.corrected(payout, *everyone(0))
        bank.settle(payout)
    }

    /** [work]가 봉투, 지갑, 원장, 요청에서 읽은 줄. 한 트랜잭션 안에서 세므로 함께 도는 다른 일은 섞이지 않는다. */
    private fun read(work: () -> Unit): Long = tx.execute {
        fun rows() = bank.db.sql("SELECT sum(seq_tup_read + idx_tup_fetch) FROM pg_stat_xact_user_tables WHERE relname IN ('envelope', 'wallet', 'transfer', 'request')")
            .query(Long::class.java).single()
        val before = rows()
        work()
        rows() - before
    }

    enum class Statistics { NEW, OLD }

    /** 모두가 지급 열 개를 받은 세상 */
    private class World(statistics: Statistics) {
        val bank = Bank(TestPostgres.fresh("few_rows_${statistics.name.lowercase()}"))
        val payouts: List<Long>

        init {
            bank.people((1..PEOPLE).toList(), 10_000)
            if (statistics == Statistics.OLD) bank.db.sql("ANALYZE").update()
            payouts = List(10) { bank.paid(*everyone(), title = "지난 지급 $it") }
            if (statistics == Statistics.NEW) bank.db.sql("VACUUM ANALYZE").update()
        }
    }

    private companion object {
        const val PEOPLE = 3_000L
        const val ME = 1_500L
        const val FRIEND = 1_600L
        const val FEW = 100L
        val worlds = Statistics.entries.associateWith { lazy { World(it) } }

        fun everyone(amount: Long = 1_000) = (1..PEOPLE).map { it to amount }.toTypedArray()
    }
}
