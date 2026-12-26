package com.pointrecall.lab

import com.pointrecall.Bank
import com.pointrecall.TestPostgres
import com.pointrecall.ledger.Envelope
import com.pointrecall.ledger.Ledger
import com.pointrecall.order.SteppedDataSource
import com.pointrecall.payout.Line
import com.pointrecall.payout.Plan
import com.pointrecall.payout.Worker
import com.zaxxer.hikari.HikariDataSource
import java.sql.Timestamp
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import javax.sql.DataSource
import kotlin.random.Random
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.support.TransactionTemplate

/** 실험 4. 평소에 드는 값과 커졌을 때의 값. */
@Tag("lab")
class CostLab {

    /** 봉투의 수가 다른 세 데이터베이스에서 세 가지 결제를 1초씩, 모두 섞어 가며 한다. */
    @Test
    fun `결제할 때 멈춤을 보는 값`() {
        val results = Results("cost", "지갑의 이벤트 봉투", "판", "결제가 하는 일", "1초에 끝낸 결제", "가운데 결제 시간(ms)", "그 가운데 지갑을 잠그고 봉투를 고르는 시간(ms)")
        val databases = listOf(1, 10, 100).associateWith(::peopleWith)
        val ways = databases.flatMap { (envelopes, database) ->
            listOf(
                Triple(envelopes, "멈춤을 보지 않는다", Payments(database, rewrite = { it.replace(NOT_HELD, "") })),
                Triple(envelopes, "멈춤을 본다(이 서버)", Payments(database)),
                Triple(envelopes, "멈춤을 보고 지급마다 권고 잠금도 쥔다", Payments(database, ledger = ::WithAdvisoryLocks)),
            )
        }
        ways.forEach { (envelopes, does, payments) -> payments.second("몸풀기 $envelopes $does") }
        for (run in 1..RUNS * 2) {
            for ((envelopes, does, payments) in ways.shuffled(Random(run))) {
                val (took, reads) = payments.second("$envelopes-$run-$does")
                results.add(envelopes, run, does, took.size, took.sorted()[took.size / 2], "%.3f".format(reads.sorted()[reads.size / 2]))
            }
        }
        databases.values.forEach { it.close() }
    }

    /** 5천 명이 저마다 이벤트 봉투를 [envelopes]개씩 가진 데이터베이스 */
    private fun peopleWith(envelopes: Int): HikariDataSource = postgres.fresh("cost_$envelopes", connections = 10).also { database ->
        val bank = Bank(database)
        bank.people((1L..5_000).toList(), 1_000_000)
        bank.db.sql(
            """
            WITH p AS (
                INSERT INTO payout (title, plan_people, plan_total, plan_each, per_second, created_by)
                SELECT '이벤트 ' || n, 5000, 5000000000, 1000000, 1, '담당' FROM generate_series(1, ?) n RETURNING id
            ) INSERT INTO envelope (payout, wallet, due, given) SELECT p.id, w, 1000000, 1000000 FROM p, generate_series(1, 5000) w
            """
        ).param(envelopes).update()
        bank.db.sql("VACUUM ANALYZE").update()
    }

    /**
     * "적은 다음에 권고 잠금으로 기다리기"([StopWay.MARK_THEN_ADVISORY])에서 결제가 할 일. 지갑을 잠그는 SQL에서 지급마다 권고 잠금까지 얻게 해서,
     * 보내는 SQL의 수가 이 서버와 같다. 지갑을 기다리는 사이에 새로 받은 봉투의 잠금은 얻지 못하므로, 실제로 쓰려면 그런 봉투가 보일 때 한 번 더
     * 얻어야 한다. 여기서는 새로 받는 돈이 없어서 그런 일이 없다.
     */
    private class WithAdvisoryLocks(private val db: JdbcClient) : Ledger(db) {
        private val open = ThreadLocal<Set<Long>>()

        override fun lock(wallet: Long): LockedWallet? = db.sql(
            """
            SELECT w.id, ARRAY(
                SELECT e.payout FROM envelope e
                WHERE e.wallet = w.id AND e.remaining > 0 AND e.payout IS NOT NULL AND pg_try_advisory_xact_lock_shared(e.payout)
            ) AS open
            FROM wallet w WHERE w.id = ? FOR NO KEY UPDATE OF w
            """
        ).param(wallet).query { row, _ ->
            open.set((row.getArray("open").array as Array<*>).map { it as Long }.toSet())
            LockedWallet(row.getLong("id"))
        }.optional().orElse(null)

        override fun usable(wallet: LockedWallet): List<Envelope> = super.usable(wallet).filter { it.payout == null || it.payout in open.get() }
    }

    /** 결제하면서 그 속에서 지갑을 잠그고 봉투를 고르는 데 걸린 시간도 모은다. 결제 시간에는 원장에 적고 커밋하는 시간까지 들어서 작은 차이가 묻힌다. */
    private class Payments(database: DataSource, rewrite: (String) -> String = { it }, ledger: (JdbcClient) -> Ledger = ::Ledger) {
        private val reads = ConcurrentLinkedQueue<Double>()
        private val bank = Bank(SteppedDataSource(database, rewrite = rewrite), ledger = { db -> Timed(db, ledger(db)) })

        private inner class Timed(db: JdbcClient, private val timed: Ledger) : Ledger(db) {
            private val locking = ThreadLocal<Long>()

            override fun lock(wallet: Long): LockedWallet? {
                val from = System.nanoTime()
                return timed.lock(wallet).also { locking.set(System.nanoTime() - from) }
            }

            override fun usable(wallet: LockedWallet): List<Envelope> {
                val from = System.nanoTime()
                return timed.usable(wallet).also { reads += ms(System.nanoTime() - from + locking.get()) }
            }
        }

        /** 여덟 스레드가 1초 동안 쉬지 않고 1원씩 결제한다. 결제마다 걸린 시간과, 그 속에서 지갑을 잠그고 봉투를 고르는 데 걸린 시간을 돌려준다. */
        fun second(name: String): Pair<List<Double>, List<Double>> {
            reads.clear()
            val crowd = Crowd(bank, name, 1L..5_000, threads = 8, amount = 1)
            val from = System.nanoTime()
            Thread.sleep(1_000)
            return crowd.leave(from, System.nanoTime()).filterNot { it.failed }.map { it.took } to reads.toList()
        }
    }

    /** 끝으로 갈수록 느려지지 않는지 본다. 서버 두 대만큼의 일꾼과 대사가 돈다. 대사 대신 VACUUM을 자주 돌리면 어떤지도 본다. */
    @Test
    fun `백만 명에게 주고 칠십만 명에게서 되찾는다`() {
        val results = Results("million", "곁에서 도는 것", "일", "사람", "걸린 시간(초)")
        million(results, "대사", servers = 2) { it.auditor.audit(); Thread.sleep(5_000) }
        million(results, "1초마다 VACUUM", servers = 1) { it.db.sql("VACUUM envelope").update(); Thread.sleep(1_000) }
    }

    private fun million(results: Results, besides: String, servers: Int, beside: (Bank) -> Unit) = postgres.fresh("million_$servers", connections = 40).use { database ->
        val bank = Bank(database)
        val everyone = 1L..1_000_000
        bank.people(everyone.toList(), 0)
        val payout = bank.payouts.create("이벤트", Plan(1_000_000, 10_000_000_000, 10_000), perSecond = 1_000_000_000, by = "담당")
        bank.payouts.upload(payout, everyone.map { Line(it, 10_000) }, "담당")

        val workers = List(2) { Worker(bank.db, bank.settler, workers = 4).also { it.start() } }
        val over = AtomicBoolean()
        val sideJobs = List(servers) { CompletableFuture.runAsync({ while (!over.get()) beside(bank) }, Executors.newVirtualThreadPerTaskExecutor()) }
        fun untilDone() {
            while (payout in bank.waiting()) Thread.sleep(20)
        }
        results.add(besides, "처음 명단 적용하기", everyone.last, seconds { bank.payouts.apply(payout, 1, "승인") })
        bank.payouts.sample(payout)
        bank.release(payout)
        untilDone()
        progress(bank, "GIVE").forEach { (people, seconds) -> results.add(besides, "주기", people, seconds) }

        val hold = bank.holds.place(payout, "명단이 틀렸다", "담당")
        val corrected = everyone.map { Line(it, if (it % 10 < 3) 10_000 else 0) }
        results.add(besides, "고친 명단 올리기", everyone.last, seconds { bank.payouts.upload(payout, corrected, "담당") })
        results.add(besides, "고친 명단 살펴보기", everyone.last, seconds { bank.payouts.check(payout, 2) })
        results.add(besides, "고친 명단 적용하기", everyone.last, seconds { bank.payouts.apply(payout, 2, "승인", setOf(hold.id)) })
        untilDone()
        progress(bank, "TAKE").forEach { (people, seconds) -> results.add(besides, "되찾기", people, seconds) }
        workers.forEach { it.stop() }
        over.set(true)
        sideJobs.forEach { it.get() }
        bank.assertRight()
    }

    /** 십만 명째마다, 그리고 마지막 사람까지 몇 초가 걸렸나. 원장에 적힌 때로 본다. */
    private fun progress(bank: Bank, kind: String): List<Pair<Long, Double>> {
        val at = bank.db.sql(
            """
            SELECT n, at FROM (
                SELECT row_number() OVER (ORDER BY at) AS n, count(*) OVER () AS last, at FROM transfer
                WHERE kind = ? AND at > (SELECT max(released_at) FROM hold)
            ) t WHERE n = 1 OR n % 100000 = 0 OR n = last ORDER BY n
            """
        ).param(kind).query { row, _ -> row.getLong("n") to row.getTimestamp("at") }.list()
        fun since(time: Timestamp) = (time.time - at.first().second.time) / 1_000.0
        return at.drop(1).map { (people, time) -> people to since(time) }
    }

    private fun seconds(work: () -> Unit): Double {
        val from = System.nanoTime()
        work()
        return ms(System.nanoTime() - from) / 1_000
    }

    /** 대사는 원장을 처음부터 다시 더한다. 원장은 줄지 않으니 갈수록 오래 걸린다. */
    @Test
    fun `원장이 커지면 대사가 얼마나 걸리나`() {
        val results = Results("audit", "원장의 줄", "판", "대사 한 번(ms)")
        postgres.fresh("audit", connections = 4).use { database ->
            val bank = Bank(database)
            bank.people((1L..100_000).toList(), 1_000_000)
            var rows = 100_000
            for (goal in listOf(100_000, 1_000_000, 3_000_000)) {
                addPayments(bank, rows, goal)
                rows = goal
                repeat(RUNS) { results.add(goal, it + 1, seconds { bank.auditor.audit() } * 1_000) }
            }
            check(bank.db.sql("SELECT count(*) FROM hold").query(Int::class.java).single() == 0) { "멀쩡한데 대사가 멈췄다" }
        }
    }

    /** 1원짜리 결제를 더해 원장을 [to]줄로 만든다. 외래 키를 하나하나 보지 않게 해서 빨리 넣는다. */
    private fun addPayments(bank: Bank, from: Int, to: Int) {
        TransactionTemplate(DataSourceTransactionManager(bank.dataSource)).executeWithoutResult {
            bank.db.sql("SET LOCAL session_replication_role = replica").update()
            bank.db.sql("INSERT INTO request (key, kind, wallet, amount) SELECT 'k' || n, 'PAY', 1 + n % 100000, 1 FROM generate_series(?, ?) n")
                .params(from + 1, to).update()
            bank.db.sql(
                """
                INSERT INTO transfer (request, kind, src, amount)
                SELECT 'k' || n, 'PAY', e.id, 1 FROM generate_series(?, ?) n JOIN envelope e ON e.wallet = 1 + n % 100000
                """
            ).params(from + 1, to).update()
            bank.db.sql("UPDATE envelope SET gone = gone + ? WHERE ? > 0").params((to - from) / 100_000, to - from).update()
        }
        bank.db.sql("VACUUM ANALYZE").update()
    }

    private companion object {
        val postgres = TestPostgres("fsync=on", "shared_buffers=1GB", "max_wal_size=8GB")
    }
}
