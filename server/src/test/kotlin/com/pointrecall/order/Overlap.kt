package com.pointrecall.order

import com.pointrecall.Bank
import com.pointrecall.TestPostgres
import com.pointrecall.web.Rejected
import java.util.concurrent.BlockingQueue
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource
import kotlin.concurrent.thread
import kotlin.random.Random

/** 일을 겹쳐 돌리고 틀린 순서를 모은다. */
class Overlap private constructor(private val server: TestPostgres) {

    /**
     * @property waited 남의 잠금을 기다린 일이 있던 순서의 수
     * @property refused 규칙에 어긋나 거절한 일이 있던 순서의 수. 돈이 모자라거나 이미 멈춘 것이 그렇다
     * @property wrong 틀린 순서와 까닭
     */
    class Result(val orders: Int, val waited: Int, val refused: Int, val wrong: List<String>)

    /**
     * @param rewrite 일이 보내는 SQL을 바꾼다. 일부러 틀리게 해 볼 때 쓴다
     * @param bank 일이 쓸 코드를 연결 위에 세운다
     */
    fun every(
        setting: Setting,
        works: List<Work>,
        rewrite: (String) -> String = { it },
        bank: (DataSource) -> Bank = ::Bank,
    ): Result = inFreshDatabase(connections = works.size + 2) { clean ->
        val scenes = Scenes(clean, setting)
        EveryOrder(clean.dataSource, ::quiet, { ASKING in it }).run { n ->
            val scene = scenes[n]
            works.mapIndexed { i, work -> { stepped -> work.run(bank(SteppedDataSource(stepped, rewrite = rewrite)), scene, "$n-$i") } }
        }
    }

    /** 일과 순서를 [random]으로 골라 [times]번 돌린다. */
    fun some(setting: Setting, times: Int, random: Random, works: () -> List<Work>): Result = inFreshDatabase(connections = 6) { clean ->
        val scenes = Scenes(clean, setting)
        val runner = EveryOrder(clean.dataSource, ::quiet, { ASKING in it })
        List(times) { n ->
            val scene = scenes[n]
            runner.walk(works().mapIndexed { i, work -> { stepped -> work.run(Bank(stepped), scene, "$n-$i") } }) { _, ready -> ready.random(random) }
        }
    }

    private fun inFreshDatabase(connections: Int, run: (Bank) -> List<EveryOrder.Order>): Result =
        server.fresh("overlap_${names.incrementAndGet()}", connections).use { database ->
            val bank = Bank(database)
            val orders = run(bank)
            Result(orders.size, orders.count { it.waited }, orders.count { order -> order.ends.any { it is Rejected } }, check(bank, orders))
        }

    /** 한 번에 모아서 본다. 순서마다 사람이 다르므로 틀린 사람의 번호로 어느 순서인지 안다. */
    private fun check(bank: Bank, orders: List<EveryOrder.Order>): List<String> {
        val wrong = orders.flatMapIndexed { n, order ->
            order.ends.filterNotNull().filter { it !is Rejected }.map { n to "예상하지 못한 예외: ${generateSequence(it) { e -> e.cause }.joinToString(" ← ")}" }
        }.toMutableList()
        bank.leaks().forEach { (wallet, leak) -> wrong += Scenes.indexOf(wallet) to leak }
        bank.mismatches().forEach { (wallet, mismatch) -> wrong += Scenes.indexOf(wallet) to mismatch }
        bank.db.sql("SELECT payout FROM hold WHERE reason = ? AND released_at IS NOT NULL").param(Work.UNSEEN)
            .query { row, _ -> row.getLong("payout") }.list()
            .forEach { payout -> wrong += Scenes.indexOf(payout) to "아무도 보지 않은 멈춤이 풀렸다" }
        // 멈춘 채로 끝난 것은 풀고, 남은 일을 다 한 다음에 처음부터 맞게 준 것과 견준다.
        bank.db.sql("UPDATE hold SET released_by = '검사', released_at = clock_timestamp() WHERE released_at IS NULL").update()
        bank.settleAll()
        bank.mismatches().forEach { (wallet, mismatch) -> wrong += Scenes.indexOf(wallet) to "다 맞춘 뒤 $mismatch" }
        bank.notRight().forEach { (wallet, difference) -> wrong += Scenes.indexOf(wallet) to difference }
        return wrong.groupBy({ it.first }, { it.second }).toSortedMap().map { (n, reasons) ->
            "${n}번째 순서\n${orders[n]}\n    → " + reasons.distinct().joinToString("\n    → ")
        }
    }

    companion object {
        private val names = AtomicInteger()

        /**
         * 서버를 따로 띄운다. `pg_snapshot_xmin`은 데이터베이스를 가리지 않고 서버 전체에서 도는 트랜잭션을 보므로, 다른 테스트와 함께 쓰면
         * "멈췄다"는 답이 그만큼 늦어져 답 직후에 새는 돈을 놓칠 수 있다. autovacuum도 같은 까닭으로 끈다. 아무 때나 끼어들어 답을 늦추므로, 가 본
         * 순서를 똑같이 다시 갈 수 없게 된다.
         */
        private val servers: BlockingQueue<TestPostgres> by lazy {
            LinkedBlockingQueue<TestPostgres>().also { queue -> repeat(SERVERS) { thread { queue.put(TestPostgres("autovacuum=off")) } } }
        }
        private const val SERVERS = 8

        /** 서버 하나를 혼자 쓴다. */
        fun <T> on(work: (Overlap) -> T): T {
            val server = servers.take()
            try {
                return work(Overlap(server))
            } finally {
                servers.put(server)
            }
        }

        /** "멈췄다"고 답해도 되는지 되풀이해 묻는 SQL(Holds.confirm) */
        private const val ASKING = "UPDATE hold SET quiet_at"

        /**
         * 앞의 SQL에 붙여 한 걸음으로 치는 SQL. 어디에 끼어들어도 결과가 같은 것만 골랐다. 제 번호나 새 봉투처럼 커밋하기 전에는 남이 모르는 줄에
         * 쓰는 것, 지갑이나 지급 줄을 잠근 뒤라 그사이 바뀔 수 없는 것을 읽는 것, 통계만 새로 내는 것이다.
         */
        private val QUIET = listOf(
            "FROM request WHERE", "INSERT INTO request", "FROM transfer WHERE request", "INSERT INTO envelope (wallet, due)",
            "SELECT EXISTS (SELECT 1 FROM wallet", "SELECT * FROM payout", "SELECT * FROM roster WHERE", "UPDATE roster SET",
            "AS most", ") found ORDER BY", "SELECT coalesce(sum(remaining), 0)", "FROM hold WHERE id", "SET LOCAL", "ANALYZE",
        )

        fun quiet(sql: String) = QUIET.any { it in sql }
    }
}
