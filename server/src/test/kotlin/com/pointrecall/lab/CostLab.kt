package com.pointrecall.lab

import com.pointrecall.Bank
import com.pointrecall.TestPostgres
import com.pointrecall.order.SteppedDataSource
import com.pointrecall.payout.Line
import com.pointrecall.payout.Worker
import java.sql.Timestamp
import java.util.concurrent.ConcurrentLinkedQueue
import javax.sql.DataSource
import kotlin.random.Random
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.support.TransactionTemplate

/** 실험 4. 평소에 드는 값과 커졌을 때의 값. */
@Tag("lab")
class CostLab {

    /** 같은 데이터베이스에서 세 가지 결제를 1초씩 번갈아 한다. */
    @Test
    fun `결제할 때 멈춤을 보는 값`() {
        val results = Results("cost", "지갑의 이벤트 봉투", "판", "결제가 하는 일", "1초에 끝낸 결제", "가운데 결제 시간(ms)", "그 가운데 봉투를 읽는 SQL(ms)")
        for (envelopes in listOf(1, 10, 100)) {
            postgres.fresh("cost_$envelopes", connections = 40).use { database ->
                val bank = Bank(database)
                bank.wallets.create((1L..5_000).toList(), 1_000_000)
                bank.db.sql(
                    """
                    WITH p AS (
                        INSERT INTO payout (title, plan_people, plan_total, plan_each, per_second, created_by)
                        SELECT '이벤트 ' || n, 5000, 5000000000, 1000000, 1, '담당' FROM generate_series(1, ?) n RETURNING id
                    ) INSERT INTO envelope (payout, wallet, due, given) SELECT p.id, w, 1000000, 1000000 FROM p, generate_series(1, 5000) w
                    """
                ).param(envelopes).update()
                bank.db.sql(StopWay.MARK_THEN_ADVISORY.table).update()
                bank.db.sql("VACUUM ANALYZE").update()
                val ways = mapOf(
                    "멈춤을 보지 않는다" to Payments(database) { it.replace(NOT_HELD, "") },
                    "멈춤을 본다(이 서버)" to Payments(database) { it },
                    "멈춤을 보고 지급마다 권고 잠금도 쥔다" to Payments(database, StopWay.MARK_THEN_ADVISORY::rewrite),
                )
                ways.forEach { (does, payments) -> payments.second("몸풀기 $envelopes $does") }
                for (run in 1..RUNS * 2) {
                    for ((does, payments) in ways.entries.shuffled(Random(run))) {
                        val (took, reads) = payments.second("$envelopes-$run-$does")
                        results.add(envelopes, run, does, took.size, took.sorted()[took.size / 2], "%.3f".format(reads.sorted()[reads.size / 2]))
                    }
                }
            }
        }
    }

    /** 결제하면서 그 속에서 봉투를 읽는 SQL 하나에 걸린 시간도 모은다. 결제 시간은 거의 다 커밋을 디스크에 쓰는 시간이라 작은 차이가 묻힌다. */
    private class Payments(database: DataSource, rewrite: (String) -> String) {
        private val reads = ConcurrentLinkedQueue<Double>()
        private val started = ThreadLocal<Long>()
        private val bank = Bank(
            SteppedDataSource(
                database, rewrite = rewrite,
                before = { if (READ in it) started.set(System.nanoTime()) },
                after = { if (READ in it) reads += ms(System.nanoTime() - started.get()) },
            ),
        )

        /** 여덟 스레드가 1초 동안 쉬지 않고 1원씩 결제한다. 결제마다, 읽는 SQL마다 걸린 시간을 돌려준다. */
        fun second(name: String): Pair<List<Double>, List<Double>> {
            reads.clear()
            val crowd = Crowd(bank, name, 1L..5_000, threads = 8, amount = 1)
            val from = System.nanoTime()
            Thread.sleep(1_000)
            return crowd.leave(from, System.nanoTime()).filterNot { it.failed }.map { it.took } to reads.toList()
        }

        private companion object {
            const val READ = "SELECT e.* FROM envelope e"
        }
    }

    /** 끝으로 갈수록 느려지지 않는지 본다. 서버 두 대만큼의 일꾼이 돈다. */
    @Test
    fun `백만 명에게 주고 칠십만 명에게서 되찾는다`() {
        val results = Results("million", "일", "사람", "걸린 시간(초)")
        postgres.fresh("million", connections = 40).use { database ->
            val bank = Bank(database)
            val everyone = 1L..1_000_000
            bank.wallets.create(everyone.toList(), 0)
            val payout = bank.started(*everyone.map { it to 10_000L }.toTypedArray())
            bank.db.sql("UPDATE payout SET per_second = 1000000000").update()
            val workers = List(2) { Worker(bank.db, bank.settler, workers = 4).also { it.start() } }
            fun untilDone() {
                while (payout in bank.settler.waiting()) Thread.sleep(20)
            }
            untilDone()
            progress(bank, "GIVE").forEach { (people, seconds) -> results.add("주기", people, seconds) }

            val hold = bank.holds.place(payout, "명단이 틀렸다", "담당")
            val corrected = everyone.map { Line(it, if (it % 10 < 3) 10_000 else 0) }
            val uploaded = seconds { bank.payouts.upload(payout, corrected, "담당") }
            results.add("명단 올리기", everyone.last, uploaded)
            results.add("명단 살펴보기", everyone.last, seconds { bank.payouts.check(payout, 2) })
            results.add("명단 적용하기", everyone.last, seconds { bank.payouts.apply(payout, 2, "승인", setOf(hold.id)) })
            untilDone()
            progress(bank, "TAKE").forEach { (people, seconds) -> results.add("되찾기", people, seconds) }
            workers.forEach { it.stop() }
            bank.assertRight()
        }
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

    /** 대사는 원장을 처음부터 다시 더한다. 원장은 줄지 않으니 언젠가는 5초마다 할 수 없게 된다. */
    @Test
    fun `원장이 커지면 대사가 얼마나 걸리나`() {
        val results = Results("audit", "원장의 줄", "판", "대사 한 번(ms)")
        postgres.fresh("audit", connections = 4).use { database ->
            val bank = Bank(database)
            bank.wallets.create((1L..100_000).toList(), 1_000_000)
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
