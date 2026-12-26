package com.pointrecall.payout

import com.pointrecall.Bank
import com.pointrecall.TestPostgres
import com.pointrecall.web.Rejected
import com.pointrecall.web.Rejected.Reason
import java.time.Duration
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class HoldsTest {

    @Test
    fun `멈추기 전에 시작한 일이 끝나야 멈췄다고 답한다`() {
        bank.wallets.create(listOf(1, 2), 0)
        val payout = bank.paid(1L to 1_000, 2L to 1_000)

        database.connection.use { paying ->
            // 지갑을 잠그고 봉투를 확인한 다음 굳어 버린 결제
            paying.autoCommit = false
            paying.createStatement().use { it.execute("SELECT id, pg_current_xact_id() FROM wallet WHERE id = 1 FOR NO KEY UPDATE") }

            val hold = bank.holds.place(payout, "틀렸다", "담당", wait = Duration.ofMillis(200))
            assertThat(hold.quietAt).isNull()
            assertThat(hold.releasedAt).isNull()

            // 답은 못 했어도 돈은 이미 막혀 있다.
            val rejected = assertThrows<Rejected> { bank.wallets.pay("막혔나", 2, 1) }
            assertThat(rejected.details).isEqualTo(mapOf("usable" to 0L, "frozen" to 1_000L))
            // 아직 끝나지 않은 일이 있으니 명단도 바꾸지 못한다.
            val no = bank.payouts.upload(payout, listOf(Line(1, 0), Line(2, 0)), "담당")
            assertThat(assertThrows<Rejected> { bank.payouts.apply(payout, no, "승인") }.reason).isEqualTo(Reason.NOT_ON_HOLD)

            bank.holds.confirmLeft()
            assertThat(bank.holds.active(payout).single().quietAt).isNull()
            paying.commit()
        }

        // 기다리던 서버가 죽었어도 다른 서버가 이어서 확인한다.
        assertConfirmedLater(payout)
    }

    @Test
    fun `번호표를 받기 전에 서버가 죽었어도 이어서 확인한다`() {
        bank.wallets.create(listOf(3), 0)
        val payout = bank.paid(3L to 1_000)
        bank.db.sql("INSERT INTO hold (payout, reason, placed_by) VALUES (?, '넣고 죽었다', '담당')").param(payout).update()
        assertConfirmedLater(payout)
    }

    @Test
    fun `멈춘 동안 시작한 다른 일은 기다리지 않는다`() {
        bank.wallets.create(listOf(4, 5), 1_000)
        val payout = bank.paid(4L to 1_000)
        bank.holds.place(payout, "첫 번째", "담당")

        database.connection.use { later ->
            later.autoCommit = false
            later.createStatement().use { it.execute("SELECT id, pg_current_xact_id() FROM wallet WHERE id = 5 FOR NO KEY UPDATE") }
            // 앞서 멈춘 것은 뒤에 시작한 일과 상관없이 이미 확인됐다.
            assertThat(bank.holds.active(payout).single().quietAt).isNotNull()
            later.rollback()
        }
    }

    @Test
    fun `없는 지급은 멈출 수 없다`() {
        assertThat(assertThrows<Rejected> { bank.holds.place(999_999, "없다", "담당") }.reason).isEqualTo(Reason.NOT_FOUND)
    }

    /** 서버가 1초마다 하는 일을 대신 되풀이한다. 번호표는 같은 PostgreSQL에서 도는 모든 트랜잭션을 기다리므로, 함께 도는 다른 테스트가 있으면 한 번에 안 될 수 있다. */
    private fun assertConfirmedLater(payout: Long) {
        val confirmed = generateSequence { bank.holds.confirmLeft().also { Thread.sleep(20) } }.take(500)
            .any { bank.holds.active(payout).single().quietAt != null }
        assertThat(confirmed).isTrue()
    }

    private companion object {
        val database = TestPostgres.fresh("holds")
        val bank = Bank(database)
    }
}
