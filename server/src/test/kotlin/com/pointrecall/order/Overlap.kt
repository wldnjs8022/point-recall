package com.pointrecall.order

import com.pointrecall.Bank
import com.pointrecall.TestPostgres
import com.pointrecall.web.Rejected
import com.pointrecall.web.Rejected.Reason
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource
import kotlin.random.Random

/** 일을 겹쳐 돌리고 틀린 순서를 모은다. */
object Overlap {

    /** autovacuum은 끈다. 아무 때나 끼어들면 가 본 순서를 똑같이 다시 갈 수 없다. */
    private val server by lazy { TestPostgres("autovacuum=off") }
    private val names = AtomicInteger()

    /**
     * @property waited 남의 잠금을 기다린 일이 있던 순서의 수
     * @property refused 규칙에 어긋나 거절한 일이 있던 순서의 수. 멈춘 지급의 돈까지 써야 하거나 이미 푼 것을 또 푸는 것이 그렇다
     * @property wrong 틀린 순서와 까닭
     */
    class Result(val orders: Int, val waited: Int, val refused: Int, val wrong: List<String>)

    /**
     * @param rewrite 일이 보내는 SQL을 바꾼다. 일부러 틀리게 해 볼 때 쓴다
     * @param quiet 앞의 SQL에 붙여 한 걸음으로 치는 SQL
     * @param bank 일이 쓸 코드를 연결 위에 세운다
     */
    fun every(
        setting: Setting,
        works: List<Work>,
        rewrite: (String) -> String = { it },
        quiet: (String) -> Boolean = ::quiet,
        bank: (DataSource) -> Bank = ::Bank,
    ): Result = inFreshDatabase(connections = works.size + 2) { clean ->
        val scenes = Scenes(clean, setting)
        EveryOrder(clean.dataSource, quiet, { ASKING in it }).run { n ->
            val scene = scenes[n]
            works.mapIndexed { i, work -> { stepped -> work.run(bank(SteppedDataSource(stepped, rewrite = rewrite)), scene, "$n-$i") } }
        }.map { works to it }
    }

    /** 일과 순서를 [random]으로 골라 [times]번 돌린다. */
    fun some(setting: Setting, times: Int, random: Random, works: () -> List<Work>): Result = inFreshDatabase(connections = 6) { clean ->
        val scenes = Scenes(clean, setting)
        val runner = EveryOrder(clean.dataSource, ::quiet, { ASKING in it })
        List(times) { n ->
            val scene = scenes[n]
            val chosen = works()
            chosen to runner.walk(chosen.mapIndexed { i, work -> { stepped -> work.run(Bank(stepped), scene, "$n-$i") } }) { _, ready -> ready.random(random) }
        }
    }

    private fun inFreshDatabase(connections: Int, run: (Bank) -> List<Pair<List<Work>, EveryOrder.Order>>): Result =
        server.fresh("overlap_${names.incrementAndGet()}", connections).use { database ->
            // 연결을 미리 다 열어 둔다. 여럿이 한꺼번에 처음 달라고 하면 HikariCP가 하나를 덜 열 때가 있는데, 여기서는 받은 쪽이 못 받은 쪽을
            // 기다리느라 돌려주지 않는다.
            List(connections) { database.connection }.forEach { it.close() }
            val bank = Bank(database)
            val ran = run(bank)
            val orders = ran.map { it.second }
            Result(orders.size, orders.count { it.waited }, orders.count { order -> order.ends.any { it is Rejected } }, check(bank, ran))
        }

    /** 한 번에 모아서 본다. 순서마다 사람이 다르므로 틀린 사람의 번호로 어느 순서인지 안다. */
    private fun check(bank: Bank, ran: List<Pair<List<Work>, EveryOrder.Order>>): List<String> {
        val wrong = ran.flatMapIndexed { n, (works, order) ->
            works.zip(order.ends).mapNotNull { (work, end) ->
                when {
                    end == null -> null
                    end !is Rejected -> n to "예상하지 못한 예외: ${generateSequence(end) { e -> e.cause }.joinToString(" ← ")}"
                    end.reason == Reason.NOT_ENOUGH && works.filter { it.payer == work.payer }.sumOf { it.spends } <= Stage.OWN ->
                        n to "제 돈으로 낼 수 있는데 거절했다: ${work.title}"
                    else -> null
                }
            }
        }.toMutableList()
        bank.leaks().forEach { (wallet, leak) -> wrong += Scenes.indexOf(wallet) to leak }
        bank.mismatches().forEach { (wallet, mismatch) -> wrong += Scenes.indexOf(wallet) to mismatch }
        bank.db.sql("SELECT payout FROM hold WHERE reason = ? AND released_at IS NOT NULL").param(Work.UNSEEN)
            .query { row, _ -> row.getLong("payout") }.list()
            .forEach { payout -> wrong += Scenes.indexOf(payout) to "아무도 보지 않은 멈춤이 풀렸다" }
        // 멈춘 채로 끝난 것은 풀고, 남은 일을 다 한 다음에 처음부터 맞게 준 것과 견준다.
        bank.releaseAll()
        bank.settleAll()
        bank.mismatches().forEach { (wallet, mismatch) -> wrong += Scenes.indexOf(wallet) to "다 맞춘 뒤 $mismatch" }
        bank.notRight().forEach { (wallet, difference) -> wrong += Scenes.indexOf(wallet) to difference }
        return wrong.groupBy({ it.first }, { it.second }).toSortedMap().map { (n, reasons) ->
            "${n}번째 순서\n${ran[n].second}\n    → " + reasons.distinct().joinToString("\n    → ")
        }
    }

    /** 멈추기 전에 시작한 일이 끝났는지 되풀이해 묻는 SQL(Holds) */
    private const val ASKING = "virtualtransaction = ANY"

    /**
     * 앞의 SQL에 붙여 한 걸음으로 치는 SQL. 어디에 끼어들어도 결과가 같은 것만 골랐다. 제 번호나 새 봉투처럼 커밋하기 전에는 남이 모르는 줄에
     * 쓰는 것, 지갑이나 지급 줄을 잠근 뒤라 그사이 바뀔 수 없는 것을 읽는 것이다.
     */
    private val QUIET = listOf(
        "FROM request WHERE", "INSERT INTO request", "FROM transfer WHERE request", "INSERT INTO envelope (wallet, due)",
        "SELECT EXISTS (SELECT 1 FROM wallet", "SELECT * FROM payout", "SELECT * FROM roster WHERE", "UPDATE roster SET",
        "AS most", ") found ORDER BY", "SELECT coalesce(sum(remaining), 0)", "FROM hold WHERE id", "SET LOCAL",
    )

    fun quiet(sql: String) = "FOR NO KEY UPDATE" !in sql && QUIET.any { it in sql }
}
