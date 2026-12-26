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
        bank.wallets.create(people, 0)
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
    fun `차례는 한 번에 한 서버만 얻는다`() {
        bank.wallets.create(listOf(10_001), 0)
        val payout = bank.payouts.create("이벤트", Plan(1, 1_000, 1_000), perSecond = 100, by = "담당")
        val worker = Worker(bank.db, bank.settler, workers = 0)

        assertThat(worker.turn(payout)).isTrue()
        assertThat(worker.turn(payout)).isFalse()

        // 다른 일이 지급 줄을 쥐고 있으면 기다리지 않고 넘어간다.
        database.connection.use { other ->
            other.autoCommit = false
            other.createStatement().use { it.execute("UPDATE payout SET next_at = '-infinity' WHERE id = $payout") }
            assertThat(worker.turn(payout)).isFalse()
            other.commit()
        }
        assertThat(worker.turn(payout)).isTrue()
    }

    /** 할 일이 없을 때도 일꾼마다 1초에 다섯 번씩 찾아본다. 이미 맞춘 봉투까지 읽으면 지난 지급이 쌓일수록 느려진다. */
    @Test
    fun `할 일을 찾을 때 이미 맞춘 봉투는 읽지 않는다`(): Unit = TestPostgres.fresh("worker_idle").use { idle ->
        val bank = Bank(idle)
        val people = (1L..20_000).toList()
        bank.wallets.create(people, 0)
        val payout = bank.paid(*people.map { it to 1_000L }.toTypedArray())
        bank.db.sql("VACUUM ANALYZE").update()

        fun rows() = bank.db.sql("SELECT sum(seq_tup_read + idx_tup_fetch) FROM pg_stat_xact_user_tables WHERE relname IN ('envelope', 'wallet')")
            .query(Long::class.java).single()
        fun read(work: () -> Unit): Long = TransactionTemplate(DataSourceTransactionManager(idle)).execute {
            val before = rows()
            work()
            rows() - before
        }
        assertThat(read { assertThat(bank.settler.waiting()).isEmpty() }).isLessThan(100)
        assertThat(read { Unsettled.entries.forEach { assertThat(bank.settler.step(payout, it)).isZero() } }).isLessThan(100)

        // 마지막 한 사람만 맞지 않아도 그 사람만 읽는다.
        bank.payouts.correct(payout, people.last(), 0, "문의", "상담")
        assertThat(read { assertThat(bank.settler.waiting()).containsExactly(payout) }).isLessThan(100)
        assertThat(read { assertThat(bank.settler.step(payout, Unsettled.OVER)).isEqualTo(1) }).isLessThan(100)
        Unit
    }

    @Test
    fun `DB 연결이 끊겨도 일꾼은 죽지 않고 이어서 한다`() {
        bank.wallets.create(listOf(20_001), 0)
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
        while (payout in bank.settler.waiting()) {
            check(System.nanoTime() < until) { "20초가 지나도 끝나지 않았다" }
            Thread.sleep(5)
        }
    }

    private companion object {
        val database = TestPostgres.fresh("worker")
        val bank = Bank(database)
    }
}
