package com.pointrecall.order

import com.pointrecall.Bank
import com.pointrecall.payout.Hold
import com.pointrecall.payout.Holds
import java.io.File
import java.sql.Connection
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import javax.sql.DataSource
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.datasource.DelegatingDataSource
import org.springframework.transaction.support.TransactionTemplate

/**
 * [OverlapTest]의 검사가 정말 잡아내는지 본다. 코드에 버그를 하나씩 심고, 같은 검사가 틀린 순서를 찾아내야 통과한다. 그럴듯해 보이지만 돈이
 * 새는 코드의 목록이기도 하다.
 */
@Execution(ExecutionMode.CONCURRENT)
class PlantedBugTest {

    @ParameterizedTest(name = "{0}")
    @EnumSource
    fun `심은 버그를 찾아낸다`(bug: Bug) {
        val found = Overlap.on { overlap -> overlap.every(bug.setting, bug.works, bug::rewrite, bug.bank) }

        assertThat(bug.planted).describedAs("바꿀 SQL이 코드에 그대로 있다").isTrue()
        assertThat(found.wrong).describedAs(bug.title).anySatisfy { assertThat(it).contains(bug.symptom) }
        rows[bug] = "${bug.title},${bug.works.joinToString(" ‖ ") { it.title }},${found.wrong.size},${found.orders}"
        println("${bug.title}\n${found.wrong.first { bug.symptom in it }}\n")
    }

    private companion object {
        val rows = ConcurrentHashMap<Bug, String>()

        @JvmStatic
        @AfterAll
        fun `무엇을 몇 가지 순서에서 찾았는지 적는다`() {
            File("build/planted-bugs.csv").writeText("심은 버그,겹친 일,틀린 순서,모든 순서\n" + rows.toSortedMap().values.joinToString("\n", postfix = "\n"))
        }
    }
}

/**
 * @property symptom 이 말이 든 까닭으로 잡혀야 한다. 다른 까닭으로 틀리면 잡은 것으로 치지 않는다
 * @property edits 보내는 SQL에서 앞의 것을 뒤의 것으로 바꾼다
 */
enum class Bug(
    val title: String,
    val symptom: String,
    val setting: Setting,
    val works: List<Work>,
    private val edits: Map<String, String> = emptyMap(),
    val bank: (DataSource) -> Bank = ::Bank,
) {
    BLIND_PAYMENT(
        "결제할 때 멈춤을 보지 않는다", LEAK, Setting.FLOWING, listOf(Work.PAY, Work.HOLD),
        mapOf("AND NOT EXISTS (SELECT 1 FROM hold h WHERE h.payout = e.payout AND h.released_at IS NULL)" to ""),
    ),
    BLIND_SETTLER(
        "되찾을 때 멈춤을 보지 않는다", LEAK, Setting.TAKING_BACK, listOf(Work.TAKE, Work.HOLD),
        mapOf("SELECT EXISTS (SELECT 1 FROM hold" to "SELECT false AND EXISTS (SELECT 1 FROM hold"),
    ),
    NO_WAITING(
        "하던 일을 기다리지 않고 멈췄다고 답한다", LEAK, Setting.FLOWING, listOf(Work.PAY, Work.HOLD),
        mapOf("AND ticket <= pg_snapshot_xmin(pg_current_snapshot())" to ""),
    ),
    XMAX(
        "xmin 대신 xmax를 본다", LEAK, Setting.FLOWING, listOf(Work.PAY, Work.HOLD),
        mapOf("pg_snapshot_xmin" to "pg_snapshot_xmax"),
    ),
    EARLY_TICKET(
        "번호표를 멈춤과 한 트랜잭션에서 받는다", LEAK, Setting.FLOWING, listOf(Work.PAY, Work.HOLD),
        bank = { Bank(it, ::EarlyTicket) },
    ),
    ONE_STATEMENT(
        "지갑 잠그기와 멈춤 보기를 한 문장으로 합친다", LEAK, Setting.FLOWING, listOf(Work.PAY_TOO_MUCH, Work.PAY, Work.HOLD),
        mapOf(
            "SELECT id, pg_current_xact_id() FROM wallet WHERE id = ? FOR NO KEY UPDATE" to "SELECT id FROM wallet WHERE id = ?",
            "SELECT e.* FROM envelope e\n            WHERE e.wallet = ?" to "SELECT e.* FROM wallet w JOIN envelope e ON e.wallet = w.id WHERE w.id = ?",
            "ORDER BY e.payout IS NULL, e.id" to "ORDER BY e.payout IS NULL, e.id FOR NO KEY UPDATE OF w",
        ),
    ),
    REPEATABLE_READ(
        "번호를 따로 받지 않고 격리 수준을 REPEATABLE READ로 높인다", LEAK, Setting.FLOWING, listOf(Work.PAY_TOO_MUCH, Work.PAY, Work.HOLD),
        mapOf("SELECT id, pg_current_xact_id() FROM wallet" to "SELECT id FROM wallet"),
        bank = { Bank(Isolated(it, Connection.TRANSACTION_REPEATABLE_READ)) },
    ),
    SERIALIZABLE(
        "번호를 따로 받지 않고 격리 수준을 SERIALIZABLE로 높인다", LEAK, Setting.FLOWING, listOf(Work.PAY_TOO_MUCH, Work.PAY, Work.HOLD),
        mapOf("SELECT id, pg_current_xact_id() FROM wallet" to "SELECT id FROM wallet"),
        bank = { Bank(Isolated(it, Connection.TRANSACTION_SERIALIZABLE)) },
    ),
    RELEASE_ALL(
        "화면에서 보지 못한 멈춤까지 푼다", "아무도 보지 않은 멈춤이 풀렸다", Setting.ON_HOLD, listOf(Work.RELEASE, Work.HOLD),
        mapOf("AND id = ANY (?)" to "AND (id = ANY (?) OR true)"),
    ),
    UNLOCKED_PAYMENT(
        "결제할 때 지갑을 잠그지 않는다", "envelope_remaining_check", Setting.FLOWING, listOf(Work.PAY, Work.PAY),
        mapOf("FROM wallet WHERE id = ? FOR NO KEY UPDATE" to "FROM wallet WHERE id = ?"),
    ),
    UNLOCKED_SETTLER(
        "되찾을 때 지갑을 잠그지 않는다", "envelope_remaining_check", Setting.TAKING_BACK, listOf(Work.TAKE, Work.TAKE),
        mapOf("FOR NO KEY UPDATE OF w SKIP LOCKED" to ""),
    ),
    LOCKED_RECEIVER(
        "송금할 때 받는 사람의 지갑도 잠근다", "deadlock detected", Setting.FLOWING, listOf(Work.SEND, Work.RECEIVE),
        mapOf(
            "INSERT INTO envelope (wallet, due) VALUES (?, ?)" to
                "WITH w AS (SELECT id FROM wallet WHERE id = ? FOR NO KEY UPDATE) INSERT INTO envelope (wallet, due) SELECT id, ? FROM w",
        ),
    ),
    UNWRITTEN(
        "봉투만 고치고 원장에 적지 않는다", "원장은", Setting.TAKING_BACK, listOf(Work.PAY, Work.TAKE),
        mapOf("unnest(?::text[], ?::bigint[], ?::bigint[], ?::bigint[])" to "unnest(?::text[], ?::bigint[], ?::bigint[], ?::bigint[]) WHERE false"),
    );

    /** 바꿀 SQL을 모두 만났나. 코드의 SQL이 달라지면 버그가 심기지 않은 채로 지나갈 수 있다. */
    val planted get() = met.size == edits.size
    private val met: MutableSet<String> = ConcurrentHashMap.newKeySet()

    fun rewrite(sql: String): String = edits.entries.fold(sql) { now, (from, to) ->
        if (from in now) now.replace(from, to).also { met += from } else now
    }
}

private const val LEAK = "멈췄다고 답한 뒤에"

private class Isolated(target: DataSource, private val level: Int) : DelegatingDataSource(target) {
    override fun getConnection(): Connection = super.getConnection().also { it.transactionIsolation = level }
}

/** 멈춤을 넣는 트랜잭션의 번호를 번호표로 쓴다. 그 번호를 받고 커밋하기까지 사이에 시작한 결제를 놓친다. */
private class EarlyTicket(private val db: JdbcClient, private val tx: TransactionTemplate) : Holds(db) {
    override fun place(payout: Long, reason: String, by: String, wait: Duration): Hold {
        val id = tx.execute {
            db.sql("INSERT INTO hold (payout, reason, placed_by, ticket) VALUES (?, ?, ?, pg_current_xact_id()) RETURNING id")
                .params(payout, reason, by).query(Long::class.java).single()
        }
        while (true) {
            db.sql("UPDATE hold SET quiet_at = clock_timestamp() WHERE quiet_at IS NULL AND ticket <= pg_snapshot_xmin(pg_current_snapshot())").update()
            val quiet = db.sql("SELECT quiet_at IS NOT NULL FROM hold WHERE id = ?").param(id).query(Boolean::class.java).single()
            if (quiet) return all(payout).single { it.id == id }
            Thread.sleep(2)
        }
    }
}
