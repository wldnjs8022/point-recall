package com.pointrecall.audit

import com.pointrecall.Bank
import com.pointrecall.TestPostgres
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/** 대사가 어긋나게 하려면 코드를 거치지 않고 DB를 직접 고쳐야 한다. */
class AuditorTest {

    @Test
    fun `봉투가 원장과 다르면 그 지급만 멈춘다`() {
        val bank = bank("audit_ledger", 4)
        val (fine, broken) = bank.paid(1L to 1_000, 2L to 1_000) to bank.paid(1L to 1_000, 2L to 1_000)
        bank.auditor.audit()
        assertThat(bank.holds.active(fine) + bank.holds.active(broken)).isEmpty()

        // 62만 원 대신 62만 BTC. 원장에는 1,000원이라고 적혔는데 지갑에는 훨씬 많이 들어갔다.
        bank.db.sql("UPDATE envelope SET given = given + 60_000_000, due = due + 60_000_000 WHERE payout = ? AND wallet = 2").param(broken).update()
        bank.auditor.audit()
        assertThat(bank.holds.active(fine)).isEmpty()
        val hold = bank.holds.active(broken).single()
        assertThat(hold.placedBy).isEqualTo("대사")
        assertThat(hold.reason).contains("2번 지갑")
        assertThat(hold.quietAt).isNotNull()

        bank.auditor.audit()
        assertThat(bank.holds.active(broken)).describedAs("이미 멈춘 것을 또 멈추지 않는다").hasSize(1)
    }

    @Test
    fun `맞는 돈이 명단과 다르거나 명단에 없는 사람이 받았으면 멈춘다`() {
        val bank = bank("audit_roster", 4)
        val changed = bank.paid(1L to 1_000)
        val stranger = bank.paid(2L to 1_000)
        val missing = bank.applied(3L to 1_000)
        val fine = bank.paid(1L to 500)
        bank.payouts.correct(fine, 1, 400, "제대로 고친 것", "상담")

        bank.db.sql("UPDATE envelope SET due = 500 WHERE payout = ?").param(changed).update()
        bank.db.sql("INSERT INTO envelope (wallet, payout, due) VALUES (4, ?, 0)").param(stranger).update()
        bank.db.sql("DELETE FROM envelope WHERE payout = ?").param(missing).update()
        bank.db.sql("UPDATE hold SET released_by = '승인', released_at = now() WHERE payout = ?").param(missing).update()
        bank.auditor.audit()

        assertThat(listOf(changed, stranger, missing).map { bank.holds.active(it).single().placedBy }).containsOnly("대사")
        assertThat(bank.holds.active(fine)).isEmpty()
    }

    @Test
    fun `돈이 바쁘게 오가는 중에도 헛되이 멈추지 않는다`() {
        val bank = bank("audit_busy", 40)
        val people = (1L..40).toList()
        val payout = bank.started(*people.map { it to 5_000L }.toTypedArray())
        val done = AtomicBoolean()

        Executors.newFixedThreadPool(7).use { pool ->
            repeat(4) { worker ->
                pool.submit {
                    var n = 0
                    while (!done.get()) {
                        n++
                        runCatching { bank.wallets.pay("바쁨-$worker-$n", people[(n + worker) % 40], 10) }
                        runCatching { bank.wallets.cancel("취소-$worker-$n", "바쁨-$worker-$n") }
                        runCatching { bank.wallets.send("송금-$worker-$n", people[n % 40], people[(n + 1) % 40], 7) }
                    }
                }
            }
            pool.submit { while (!done.get()) bank.settleAll() }
            pool.submit {
                var n = 0L
                while (!done.get()) bank.payouts.correct(payout, people[(n % 40).toInt()], 1_000 + n++ % 4_000, "고침", "상담")
            }
            try {
                repeat(60) { bank.auditor.audit() }
            } finally {
                done.set(true)
            }
        }
        assertThat(bank.holds.all(payout)).describedAs("'시작 전' 말고는 멈춘 적이 없다").hasSize(1)
        bank.assertRight()
    }

    private fun bank(name: String, people: Int) = Bank(TestPostgres.fresh(name)).apply { wallets.create((1L..people).toList(), 10_000) }
}
