package com.pointrecall.lab

import com.pointrecall.Bank
import com.pointrecall.TestPostgres
import com.pointrecall.order.SteppedDataSource
import com.pointrecall.payout.Worker
import java.time.OffsetDateTime
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread
import kotlin.random.Random
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.core.io.ClassPathResource
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator

/**
 * 실험 1. "멈췄다"는 답을 믿을 수 있나.
 *
 * 1초에 2만 명씩 1만 원을 주고, 받은 사람들이 쉬지 않고 쓰는 동안 멈춤을 누른다. 답을 들은 다음에 커밋된 돈을 DB의 커밋 시각으로 센다.
 */
@Tag("lab")
class StopLab {

    /** 멈춤을 누를 때 이미 돌고 있던 긴 일 */
    enum class Meanwhile(val title: String) {
        NOTHING("없음"),

        /** 결제 하나가 돈을 다 옮기고 커밋하기 직전에 1.5초 동안 굳는다. 서버가 GC나 네트워크 때문에 멎으면 그렇게 된다. */
        STUCK_PAYMENT("커밋 직전에 굳은 결제(1.5초)"),

        /** 지갑과 상관없는 표에 3초 동안 쓴다. 같은 PostgreSQL을 쓰는 배치나 명단 올리기가 그렇다. */
        LONG_WRITE("상관없는 긴 쓰기(3초)"),
    }

    @Test
    fun `멈추는 방법을 견준다`() {
        val results = results("stop")
        press(StopWay.THIS_SERVER, Meanwhile.NOTHING, run = 0, people = 100_000) // 몸풀기. 적지 않는다.
        val runs = (1..RUNS).flatMap { run ->
            StopWay.entries.flatMap { way -> listOf(way to Meanwhile.NOTHING, way to Meanwhile.STUCK_PAYMENT) } +
                // 먼저 적고 나서 남을 기다리는 방법들. 무엇을 기다리는지가 다르다.
                listOf(StopWay.MARK_THEN_ADVISORY, StopWay.TRANSACTION_NUMBER, StopWay.THIS_SERVER).map { it to Meanwhile.LONG_WRITE }
        }.mapIndexed { n, (way, meanwhile) -> Triple(way, meanwhile, n / (2 * StopWay.entries.size + 3) + 1) }
        runs.shuffled(Random(1)).forEach { (way, meanwhile, run) -> results.add(*press(way, meanwhile, run, people = 100_000)) }
    }

    /** 봉투마다 적는 방법은 사람이 많을수록 오래 걸린다. */
    @Test
    fun `백만 명에게 나간 지급을 멈춘다`() {
        val results = results("stop-million")
        press(StopWay.THIS_SERVER, Meanwhile.NOTHING, run = 0, people = 100_000)
        val runs = (1..RUNS).flatMap { run -> listOf(StopWay.EVERY_ENVELOPE, StopWay.BY_500, StopWay.THIS_SERVER).map { it to run } }
        runs.shuffled(Random(2)).forEach { (way, run) -> results.add(*press(way, Meanwhile.NOTHING, run, people = 1_000_000)) }
    }

    /** 한 번 눌러서는 우연히 안 샐 수도 있다. 금방 풀 수 있는 방법만 백 번씩 눌러 본다. */
    @Test
    fun `백 번 멈췄다 푼다`() {
        val results = Results("stop-hundred", "방법", "번째", "답까지(ms)", "답한 뒤 움직인 건수", "답한 뒤 움직인 돈(원)", "누르기 전 0.1초에 움직인 건수")
        for (way in listOf(StopWay.FLAG, StopWay.SHARE_LOCK, StopWay.ADVISORY, StopWay.MARK_THEN_ADVISORY, StopWay.TRANSACTION_NUMBER, StopWay.THIS_SERVER)) {
            flowing(way, people = 100_000, perSecond = 2_000) { bank, payout, _ ->
                val presses = Crowd(bank, "받은 사람", 1L..5_000, threads = 16, amount = 100).use {
                    Thread.sleep(1_000)
                    List(20 * RUNS) { n ->
                        Thread.sleep(100 + Random(n).nextLong(20))
                        val pressed = bank.clock()
                        val from = System.nanoTime()
                        way.stop(bank, payout)
                        val took = ms(System.nanoTime() - from)
                        val answered = bank.clock()
                        Thread.sleep(100)
                        val released = bank.clock()
                        way.resume(bank, payout)
                        Press(took, pressed, answered, released)
                    }
                }
                val moved = bank.moved(payout)
                presses.forEachIndexed { n, press ->
                    val late = moved.filter { it.at > press.answered && it.at < press.released }
                    val before = moved.count { it.at > press.pressed.minusNanos(100_000_000) && it.at <= press.pressed }
                    results.add(way.title, n + 1, press.took, late.size, late.sumOf { it.amount }, before)
                }
            }
        }
    }

    private class Press(val took: Double, val pressed: OffsetDateTime, val answered: OffsetDateTime, val released: OffsetDateTime)

    private fun results(name: String) = Results(
        name, "방법", "누를 때 돌던 긴 일", "판", "답까지(ms)", "답한 뒤 더 받은 사람", "답한 뒤 더 쓰인 돈(원)", "누른 뒤 더 받은 사람", "누른 뒤 더 쓰인 돈(원)",
        "누를 때까지 받은 사람", "받은 사람의 가장 긴 결제(ms)", "상관없는 사람의 가장 긴 결제(ms)", "못 끝낸 결제", "누르기 전 1초의 결제",
    )

    /** 한 판. 새 데이터베이스에서 지급을 시작하고 1초쯤 뒤에 한 번 누른다. */
    private fun press(way: StopWay, meanwhile: Meanwhile, run: Int, people: Int): Array<Any> =
        flowing(way, people, perSecond = 20_000) { bank, payout, batch ->
            Thread.sleep(300)
            val receivers = Crowd(bank, "받은 사람", 1L..5_000, threads = 12)
            val strangers = Crowd(bank, "상관없는 사람", people + 1L..people + STRANGERS, threads = 4)
            Thread.sleep(1_000 + Random(run).nextLong(200))
            val slow = when (meanwhile) {
                Meanwhile.NOTHING -> null
                Meanwhile.STUCK_PAYMENT -> stuckPayment(bank, way)
                Meanwhile.LONG_WRITE -> longWrite(bank)
            }

            val pressedAt = bank.clock()
            val pressed = System.nanoTime()
            if (batch != null) batch.stop() else way.stop(bank, payout)
            val answered = System.nanoTime()
            val answeredAt = bank.clock()
            // 굳은 결제가 깨어나 커밋하는 것까지 본다.
            Thread.sleep(if (meanwhile == Meanwhile.STUCK_PAYMENT) 1_800 else 500)

            val end = System.nanoTime()
            val byReceivers = receivers.leave(pressed - 1_000_000_000, end)
            val byStrangers = strangers.leave(pressed - 1_000_000_000, end)
            slow?.join()

            val (given, spent) = bank.moved(payout).partition { it.kind == "GIVE" }
            val (before, after) = (byReceivers + byStrangers).partition { it.to < pressed }
            arrayOf(
                way.title, meanwhile.title, run, ms(answered - pressed),
                given.count { it.at > answeredAt }, spent.filter { it.at > answeredAt }.sumOf { it.amount },
                given.count { it.at > pressedAt }, spent.filter { it.at > pressedAt }.sumOf { it.amount },
                given.count { it.at <= pressedAt },
                byReceivers.filter { it.to >= pressed }.maxOf { it.took }, byStrangers.filter { it.to >= pressed }.maxOf { it.took },
                after.count { it.failed }, before.size,
            )
        }

    /** [people]명에게 돈이 나가고 있는 데이터베이스를 새로 만들어 [work]를 하고 지운다. */
    private fun <T> flowing(way: StopWay, people: Int, perSecond: Int, work: (Bank, Long, BatchPayout?) -> T): T {
        val name = "run_${next++}"
        val result = postgres.fresh(name, connections = 40, template = ready(people), options = LIMITS).use { database ->
            if (way.table.isNotEmpty()) Bank(database).db.sql(way.table).update()
            val bank = Bank(SteppedDataSource(database, rewrite = way::rewrite))
            val payout = bank.db.sql("UPDATE payout SET per_second = ? RETURNING id").param(perSecond).query(Long::class.java).single()
            val batch = if (way == StopWay.SPRING_BATCH) BatchPayout(bank, payout, perSecond) else null
            val worker = if (batch == null) Worker(bank.db, bank.settler, workers = 4) else null
            worker?.start()
            batch?.start()
            work(bank, payout, batch).also {
                worker?.stop()
                way.assertRewritten()
            }
        }
        postgres.drop(name)
        return result
    }

    private fun stuckPayment(bank: Bank, way: StopWay): Thread {
        val slow = Bank(SteppedDataSource(bank.pool, rewrite = way::rewrite) { if (it == "COMMIT") Thread.sleep(1_500) })
        return thread { runCatching { slow.wallets.pay("굳은 결제", 5_001, 1_000) } }.also { Thread.sleep(200) }
    }

    private fun longWrite(bank: Bank): Thread {
        val writing = CountDownLatch(1)
        return thread {
            bank.pool.connection.use { connection ->
                connection.autoCommit = false
                connection.createStatement().use { sql ->
                    sql.execute("SET LOCAL transaction_timeout = 0")
                    sql.execute("CREATE TABLE report AS SELECT 1 AS n")
                    writing.countDown()
                    sql.execute("SELECT pg_sleep(3)")
                }
                connection.commit()
            }
        }.also { writing.await() }
    }

    private val Bank.pool get() = (dataSource as SteppedDataSource).targetDataSource!!

    private class Moved(val kind: String, val amount: Long, val at: OffsetDateTime)

    /** 그 지급의 봉투에서 움직인 돈과 커밋된 때. */
    private fun Bank.moved(payout: Long): List<Moved> =
        db.sql(
            """
            SELECT t.kind, t.amount, pg_xact_commit_timestamp(t.xmin) AS at
            FROM transfer t JOIN envelope e ON e.id = coalesce(t.dst, t.src) AND e.payout = ?
            """
        ).param(payout).query { row, _ ->
            Moved(row.getString("kind"), row.getLong("amount"), row.getObject("at", OffsetDateTime::class.java))
        }.list()

    private companion object {
        const val STRANGERS = 5_000
        var next = 1

        // 테스트에서는 끄는 fsync를 켠다. 커밋이 걸리는 시간도 재는 것에 들기 때문이다.
        val postgres = TestPostgres("fsync=on", "shared_buffers=1GB", "max_wal_size=8GB")
        val templates = HashMap<Int, String>()

        /** [people]명이 1만 원씩 받을 지급을 승인하고 처음 열 명까지 준 데이터베이스. 모두 제 돈이 넉넉하다. */
        fun ready(people: Int): String = templates.getOrPut(people) {
            "ready_$people".also { name ->
                postgres.fresh(name, connections = 4).use { database ->
                    val bank = Bank(database)
                    bank.wallets.create((1L..people + STRANGERS).toList(), 1_000_000)
                    val payout = bank.applied(*(1L..people).map { it to 10_000L }.toTypedArray())
                    bank.payouts.sample(payout)
                    bank.release(payout)
                    ResourceDatabasePopulator(ClassPathResource("org/springframework/batch/core/schema-postgresql.sql")).execute(database)
                    bank.db.sql("VACUUM ANALYZE").update()
                }
            }
        }
    }
}
