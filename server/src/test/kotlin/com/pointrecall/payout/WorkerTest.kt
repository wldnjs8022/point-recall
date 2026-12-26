package com.pointrecall.payout

import com.pointrecall.Bank
import com.pointrecall.TestPostgres
import java.time.Duration
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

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
