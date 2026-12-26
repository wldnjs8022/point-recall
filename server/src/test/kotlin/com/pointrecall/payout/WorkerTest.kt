package com.pointrecall.payout

import com.pointrecall.Bank
import com.pointrecall.TestPostgres
import com.pointrecall.ledger.Ledger.Unsettled
import java.sql.Connection
import java.sql.SQLTransientConnectionException
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DelegatingDataSource
import org.springframework.transaction.support.TransactionTemplate

class WorkerTest {

    @Test
    fun `일꾼 둘이 함께 돌아도 정한 빠르기를 넘지 않고, 되찾기는 기다리지 않는다`() {
        val people = (1L..3_010).toList()
        bank.people(people, 0)
        val payout = bank.payouts.create("이벤트", Plan(people.size, people.size * 1_000L, 1_000), perSecond = 2_000, by = "담당")
        bank.payouts.apply(payout, bank.payouts.upload(payout, people.map { Line(it, 1_000) }, "담당"), "승인")
        bank.payouts.sample(payout)

        val servers = List(2) { Worker(bank.db, bank.settler, workers = 2) }
        servers.forEach { it.start() }
        try {
            Thread.sleep(100)
            assertThat(given(payout)).describedAs("멈춰 있으면 주지 않는다").isEqualTo(10)

            bank.release(payout)
            val started = System.nanoTime()
            untilDone(payout)
            // 3,000명을 100명씩 서른 번에 나눠 준다. 첫 번째는 바로 주므로 스물아홉 번을 기다린다.
            assertThat(Duration.ofNanos(System.nanoTime() - started)).isGreaterThan(Duration.ofMillis(1_400))

            bank.corrected(payout, *people.map { it to 0L }.toTypedArray())
            val takingBack = System.nanoTime()
            untilDone(payout)
            assertThat(Duration.ofNanos(System.nanoTime() - takingBack)).isLessThan(Duration.ofMillis(1_400))
        } finally {
            servers.forEach { it.stop() }
        }
        bank.assertRight()
        assertThat(given(payout)).isEqualTo(3_010)
    }

    @Test
    fun `갚은 사람의 맞는 돈을 도로 올려도, 돌려줄 돈은 차례가 와야 나간다`() {
        val people = (30_001L..30_200).toList()
        bank.people(people, 0)
        val payout = bank.paid(*people.map { it to 10_000L }.toTypedArray())
        people.forEach { bank.wallets.pay("$payout-쓰기-$it", it, 4_000) }
        bank.corrected(payout, *people.map { it to 1_000L }.toTypedArray())
        bank.settle(payout)
        // 앞의 반은 친구에게 받은 돈으로 갚고, 뒤의 반은 갚지 않는다.
        bank.people(listOf(30_000), 1_000_000)
        people.take(100).forEach {
            bank.wallets.send("$payout-빌리기-$it", 30_000, it, 3_000)
            bank.wallets.repay("$payout-갚기-$it", it, payout, 3_000)
        }

        bank.db.sql("UPDATE payout SET next_at = now() + interval '1 hour' WHERE id = ?").param(payout).update()
        // 넷에 하나는 줄 돈 없이 갚은 돈만 돌려주면 된다.
        bank.corrected(payout, *people.map { it to if (it % 4 == 0L) 4_000L else 10_000L }.toTypedArray())
        val worker = Worker(bank.db, bank.settler, workers = 2).also { it.start() }
        try {
            Thread.sleep(300)
            assertThat(bank.db.sql("SELECT count(*) FROM envelope WHERE payout = ? AND (remaining <> keep OR repaid > debt)").param(payout).query(Int::class.java).single())
                .describedAs("차례가 오지 않았으니 아무에게도 나가지 않았다").isEqualTo(175)
            bank.db.sql("UPDATE payout SET next_at = now() WHERE id = ?").param(payout).update()
            untilDone(payout)
        } finally {
            worker.stop()
        }
        bank.assertRight()
    }

    /** 빚을 갚은 사람이 멈춘 동안 산 것을 취소했고, 그사이 맞는 돈도 올랐다. 되찾을 돈과 돌려줄 돈이 함께 있다. */
    @Test
    fun `되찾는 걸음에서는 돈이 나가지 않는다`() {
        val (me, friend) = 31_000L to 31_001L
        bank.people(listOf(me), 0)
        bank.people(listOf(friend), 7_000)
        val payout = bank.paid(me to 10_000)
        bank.wallets.pay("$payout-쓰기", me, 8_000)
        bank.corrected(payout, me to 1_000)
        bank.settle(payout)
        bank.wallets.send("$payout-빌리기", friend, me, 7_000)
        bank.wallets.repay("$payout-갚기", me, payout, 7_000)
        bank.holds.place(payout, "또 틀렸다", "담당")
        bank.wallets.cancel("$payout-취소", "$payout-쓰기")
        bank.corrected(payout, me to 5_000)

        fun last() = bank.db.sql("SELECT kind, amount FROM transfer ORDER BY id DESC LIMIT 1").query { row, _ -> row.getString(1) to row.getLong(2) }.single()
        bank.settler.step(payout, Unsettled.OVER)
        assertThat(last()).isEqualTo("TAKE" to 3_000L)
        bank.settler.step(payout, Unsettled.SHORT)
        assertThat(last()).isEqualTo("REFUND" to 7_000L)
        bank.assertRight()
    }

    @Test
    fun `나가는 지급이 있어도 되찾기부터 한다`() {
        val people = (40_001L..40_250).toList()
        bank.people(people, 0)
        val going = bank.started(*people.map { it to 1_000L }.toTypedArray())
        val wrong = bank.paid(*people.map { it to 2_000L }.toTypedArray())
        bank.corrected(wrong, *people.map { it to 0L }.toTypedArray())

        val worker = Worker(bank.db, bank.settler, workers = 0)
        repeat(3) { worker.round() } // 250명을 100명씩
        assertThat(bank.waiting()).contains(going).doesNotContain(wrong)
        assertThat(given(going)).isEqualTo(10)
        worker.round()
        assertThat(given(going)).isEqualTo(110)
        bank.assertRight()
    }

    @Test
    fun `나가는 지급이 많으면 오래 기다린 것부터 준다`() {
        val people = (41_001L..41_012).toList()
        bank.people(people, 0)
        val payouts = List(2 * Settler.MANY + 5) { bank.started(*people.map { it to 1_000L }.toTypedArray(), title = "작은 이벤트 $it") }
        bank.db.sql("UPDATE payout SET per_second = 1 WHERE id = ANY (?)").param(payouts.toLongArray()).update()

        val worker = Worker(bank.db, bank.settler, workers = 0)
        repeat(3) { worker.round() }
        assertThat(payouts.map(::given)).containsOnly(11)
        assertThat(worker.round()).describedAs("다음 차례까지 기다린다").isEqualTo(200)
        bank.assertRight()
    }

    @Test
    fun `차례는 한 번에 한 서버만 얻는다`() {
        bank.people(listOf(10_001), 0)
        val payout = bank.payouts.create("이벤트", Plan(1, 1_000, 1_000), perSecond = 100, by = "담당")
        val worker = Worker(bank.db, bank.settler, workers = 0)

        assertThat(worker.turn(payout)).isEqualTo(100)
        assertThat(worker.turn(payout)).isZero()

        // 다른 일이 지급 줄을 쥐고 있으면 기다리지 않고 넘어간다.
        database.connection.use { other ->
            other.autoCommit = false
            other.createStatement().use { it.execute("UPDATE payout SET next_at = '-infinity' WHERE id = $payout") }
            assertThat(worker.turn(payout)).isZero()
            other.commit()
        }
        assertThat(worker.turn(payout)).isEqualTo(100)
    }

    @Test
    fun `천천히 주는 지급은 한 번에 1초어치만 준다`() {
        val payout = bank.payouts.create("이벤트", Plan(1, 1_000, 1_000), perSecond = 3, by = "담당")
        assertThat(Worker(bank.db, bank.settler, workers = 0).turn(payout)).isEqualTo(3)
        assertThat(bank.db.sql("SELECT next_at - clock_timestamp() BETWEEN '0.9 s' AND '1 s' FROM payout WHERE id = ?").param(payout).query(Boolean::class.java).single()).isTrue()
    }

    @Test
    fun `DB 연결이 끊겨도 일꾼은 죽지 않고 이어서 한다`() {
        bank.people(listOf(20_001), 0)
        val payout = bank.applied(20_001L to 1_000)
        bank.payouts.sample(payout)
        bank.release(payout)
        bank.corrected(payout, 20_001L to 0)

        // 할 일을 찾는 첫 연결은 되고, 트랜잭션을 여는 둘째 연결은 끊긴다. 이때는 DataAccessException이 아니라 TransactionException이 나온다.
        val broken = CountDownLatch(3)
        val flaky = object : DelegatingDataSource(database) {
            private var asked = 0
            override fun getConnection(): Connection {
                if (broken.count > 0 && ++asked % 2 == 0) {
                    broken.countDown()
                    throw SQLTransientConnectionException("끊김")
                }
                return super.getConnection()
            }
        }
        val worker = Bank(flaky).let { Worker(it.db, it.settler, workers = 1) }
        worker.start()
        try {
            assertThat(broken.await(5, TimeUnit.SECONDS)).describedAs("세 번 끊겨도 다시 한다").isTrue()
            untilDone(payout)
        } finally {
            worker.stop()
        }
        bank.assertRight()
    }

    private fun given(payout: Long): Int =
        bank.db.sql("SELECT count(*) FROM envelope WHERE payout = ? AND given > 0").param(payout).query(Int::class.java).single()

    private fun untilDone(payout: Long) {
        val until = System.nanoTime() + Duration.ofSeconds(20).toNanos()
        while (payout in bank.waiting()) {
            check(System.nanoTime() < until) { "20초가 지나도 끝나지 않았다" }
            Thread.sleep(5)
        }
    }

    private companion object {
        val database = TestPostgres.fresh("worker")
        val bank = Bank(database)
    }
}
