package com.pointrecall.payout

import com.pointrecall.Bank
import com.pointrecall.TestPostgres
import com.pointrecall.web.Rejected
import com.pointrecall.web.Rejected.Reason
import java.time.Duration
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.LongAdder
import kotlin.concurrent.thread
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class HoldsTest {

    @Test
    fun `멈추기 전에 시작한 일이 끝나야 멈췄다고 답한다`() {
        bank.people(listOf(1, 2), 0)
        val payout = bank.paid(1L to 1_000, 2L to 1_000)

        database.connection.use { paying ->
            // 지갑을 잠그고 봉투를 확인한 다음 굳어 버린 결제
            paying.autoCommit = false
            paying.createStatement().use { it.execute("SELECT id FROM wallet WHERE id = 1 FOR NO KEY UPDATE") }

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
        bank.holds.confirmLeft()
        assertThat(bank.holds.active(payout).single().quietAt).isNotNull()
    }

    @Test
    fun `멈춤만 넣고 서버가 죽었어도 이어서 확인한다`() {
        bank.people(listOf(3), 0)
        val payout = bank.paid(3L to 1_000)
        bank.db.sql("INSERT INTO hold (payout, reason, placed_by) VALUES (?, '넣고 죽었다', '담당')").param(payout).update()

        bank.holds.confirmLeft()
        assertThat(bank.holds.active(payout).single().quietAt).isNotNull()
    }

    /** 풀린 뒤에 "멈췄다"고 적으면, 그 뒤로 제대로 나간 돈이 샌 돈으로 보인다. */
    @Test
    fun `확인하기 전에 풀었으면 멈췄다고 적지 않는다`() {
        bank.people(listOf(5, 6), 0)
        val payout = bank.paid(5L to 1_000, 6L to 1_000)
        database.connection.use { paying ->
            paying.autoCommit = false
            paying.createStatement().use { it.execute("SELECT id FROM wallet WHERE id = 5 FOR NO KEY UPDATE") }
            bank.holds.place(payout, "잘못 눌렀다", "담당", wait = Duration.ZERO)
            bank.release(payout)
            paying.commit()
        }
        bank.holds.confirmLeft()
        assertThat(bank.holds.all(payout).last().quietAt).isNull()
    }

    @Test
    fun `기다리는 사이에 남이 풀었으면 멈췄다고 답하지 않는다`() {
        bank.people(listOf(7), 0)
        val payout = bank.paid(7L to 1_000)
        database.connection.use { paying ->
            paying.autoCommit = false
            paying.createStatement().use { it.execute("SELECT id FROM wallet WHERE id = 7 FOR NO KEY UPDATE") }
            var answer: Result<Hold>? = null
            val waiting = thread { answer = runCatching { bank.holds.place(payout, "틀렸다", "담당") } }
            while (bank.holds.active(payout).isEmpty()) Thread.sleep(5)
            bank.release(payout)
            paying.commit()
            waiting.join()
            assertThat((answer!!.exceptionOrNull() as Rejected).reason).isEqualTo(Reason.NOT_ON_HOLD)
        }
    }

    /** 부를 때마다 하던 일을 새로 찾는다. 결제 하나가 걸릴 수 있는 시간보다 짧게 기다리면, 긴 결제가 이어지는 동안에는 끝내 확인하지 못한다. */
    @Test
    fun `긴 결제가 엇갈려 이어져도 남은 멈춤을 확인한다`() {
        bank.people((20L..24L).toList(), 0)
        val payout = bank.paid(20L to 1_000)
        val over = AtomicBoolean()
        val slow = (20L..24L).map { wallet ->
            thread {
                Thread.sleep((wallet - 20) * 300)
                while (!over.get()) database.connection.use { paying ->
                    paying.autoCommit = false
                    paying.createStatement().use { it.execute("SELECT id FROM wallet WHERE id = $wallet FOR NO KEY UPDATE") }
                    Thread.sleep(1_500)
                    paying.commit()
                }
            }
        }
        Thread.sleep(1_300)
        bank.db.sql("INSERT INTO hold (payout, reason, placed_by) VALUES (?, '넣고 죽었다', '담당')").param(payout).update()
        bank.holds.confirmLeft()
        over.set(true)
        assertThat(bank.holds.active(payout).single().quietAt).isNotNull()
        slow.forEach { it.join() }
    }

    /** 명단 10만 줄을 올리거나 통계를 내는 일은 몇 초씩 걸린다. 같은 PostgreSQL을 쓰는 다른 프로그램의 일도 그렇다. */
    @Test
    fun `지갑을 잠그지 않은 긴 일은 기다리지 않는다`() {
        bank.people(listOf(4), 0)
        val payout = bank.paid(4L to 1_000)
        val no = bank.payouts.upload(payout, listOf(Line(4, 0)), "담당")

        database.connection.use { uploading ->
            uploading.autoCommit = false
            uploading.createStatement().use { it.execute("INSERT INTO roster_line SELECT $payout, $no, 5, 0 FROM wallet WHERE id = 4") }
            assertThat(bank.holds.place(payout, "틀렸다", "담당", wait = Duration.ZERO).quietAt).isNotNull()
            uploading.rollback()
        }
    }

    @Test
    fun `멈춘 다음에 온 결제가 끊이지 않아도 답한다`() {
        val people = 10L..19L
        bank.people(people.toList(), 1_000_000)
        val payout = bank.paid(*people.map { it to 1_000L }.toTypedArray())
        val over = AtomicBoolean()
        val paid = LongAdder()
        val customers = people.map { wallet ->
            thread {
                generateSequence(0) { it + 1 }.takeWhile { !over.get() }.forEach {
                    bank.wallets.pay("쉬지 않고-$wallet-$it", wallet, 1)
                    paid.increment()
                }
            }
        }
        val holds = List(20) {
            val before = paid.sum()
            while (paid.sum() < before + people.count() && customers.any { it.isAlive }) Thread.sleep(1)
            bank.holds.place(payout, "쉬지 않고 $it", "담당", wait = Duration.ofSeconds(1))
        }
        val alive = customers.count { it.isAlive }
        over.set(true)
        customers.forEach { it.join() }

        assertThat(alive).describedAs("끝까지 결제한 손님").isEqualTo(people.count())
        assertThat(holds).allMatch { it.quietAt != null }
        assertThat(bank.leaks()).isEmpty()
    }

    @Test
    fun `없는 지급은 멈출 수 없다`() {
        assertThat(assertThrows<Rejected> { bank.holds.place(999_999, "없다", "담당") }.reason).isEqualTo(Reason.NOT_FOUND)
    }

    private companion object {
        val database = TestPostgres.fresh("holds")
        val bank = Bank(database)
    }
}
