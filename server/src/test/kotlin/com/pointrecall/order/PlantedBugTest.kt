package com.pointrecall.order

import com.pointrecall.Bank
import com.pointrecall.ledger.Envelope
import com.pointrecall.ledger.Ledger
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
        // 요청을 적는 SQL은 지갑을 잠근 뒤라야 앞의 SQL에 붙여도 된다. 여기서는 잠그지 않는 코드도 돌린다.
        val quiet = { sql: String -> Overlap.quiet(sql) && "INSERT INTO request" !in sql }
        val found = Overlap.every(bug.setting, bug.works, bug::rewrite, quiet, bug.bank)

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
        mapOf("FROM pg_locks WHERE relation" to "FROM pg_locks WHERE false AND relation"),
    ),
    EARLY_LOOK(
        "멈춤을 커밋하기 전에 하던 일을 찾는다", LEAK, Setting.FLOWING, listOf(Work.PAY, Work.HOLD),
        bank = { Bank(it, holds = ::EarlyLook) },
    ),
    EARLY_SEARCH(
        "다른 서버가 남긴 멈춤을 이어서 확인할 때 하던 일부터 찾는다", LEAK, Setting.FLOWING, listOf(Work.PAY, Work.HOLD, Work.CONFIRM),
        bank = { Bank(it, holds = ::EarlySearch) },
    ),
    EARLY_GIVE(
        "일꾼이 '시작 전'을 멈춤으로 치지 않는다", LEAK, Setting.NOT_STARTED, listOf(Work.GIVE, Work.PAY),
        mapOf("SELECT EXISTS (SELECT 1 FROM hold WHERE payout = ? AND released_at IS NULL)" to
            "SELECT EXISTS (SELECT 1 FROM hold WHERE payout = ? AND released_at IS NULL AND NOT birth)"),
    ),
    EARLY_CHECK(
        "쓸 봉투를 먼저 고르고 지갑을 잠근다", LEAK, Setting.FLOWING, listOf(Work.PAY, Work.HOLD),
        bank = { Bank(it, ledger = ::EarlyCheck) },
    ),
    ENVELOPE_LOCK(
        "결제할 때 지갑 대신 봉투를 잠근다", LEAK, Setting.FLOWING, listOf(Work.PAY, Work.HOLD),
        mapOf(
            "FROM wallet WHERE id = ? FOR NO KEY UPDATE" to "FROM wallet WHERE id = ?",
            "ORDER BY e.payout IS NULL, e.id" to "ORDER BY e.payout IS NULL, e.id FOR NO KEY UPDATE OF e",
        ),
    ),
    REPEATABLE_READ(
        "격리 수준을 REPEATABLE READ로 높인다", LEAK, Setting.NOT_STARTED, listOf(Work.SAMPLE, Work.HOLD),
        bank = { Bank(Isolated(it, Connection.TRANSACTION_REPEATABLE_READ)) },
    ),
    SERIALIZABLE(
        "격리 수준을 SERIALIZABLE로 높이고 지갑이 있는지 먼저 읽는다", LEAK, Setting.FLOWING, listOf(Work.PAY, Work.HOLD),
        bank = { Bank(Isolated(it, Connection.TRANSACTION_SERIALIZABLE), ledger = ::EarlyRead) },
    ),
    WHOLE_WALLET(
        "멈춘 지급에서 돈을 받은 사람의 지갑을 통째로 얼린다", "제 돈으로 낼 수 있는데 거절했다", Setting.FLOWING, listOf(Work.PAY, Work.HOLD),
        mapOf(
            "AND NOT EXISTS (SELECT 1 FROM hold h WHERE h.payout = e.payout AND h.released_at IS NULL)" to
                "AND NOT EXISTS (SELECT 1 FROM envelope x JOIN hold h ON h.payout = x.payout AND h.released_at IS NULL WHERE x.wallet = e.wallet)",
        ),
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
        mapOf("FOR NO KEY UPDATE SKIP LOCKED" to ""),
    ),
    STRONG_LOCK(
        "지갑을 FOR UPDATE로 잠근다", "deadlock detected", Setting.FLOWING, listOf(Work.SEND, Work.RECEIVE),
        mapOf("FROM wallet WHERE id = ? FOR NO KEY UPDATE" to "FROM wallet WHERE id = ? FOR UPDATE"),
    ),
    LOCKED_RECEIVER(
        "송금할 때 받는 사람의 지갑도 잠근다", "deadlock detected", Setting.FLOWING, listOf(Work.SEND, Work.RECEIVE),
        mapOf(
            "INSERT INTO envelope (wallet, due) VALUES (?, ?)" to
                "WITH w AS (SELECT id FROM wallet WHERE id = ? FOR NO KEY UPDATE) INSERT INTO envelope (wallet, due) SELECT id, ? FROM w",
        ),
    ),
    WRONG_RECEIVER(
        "송금한 돈을 다른 사람에게 넣는다", "처음부터 맞게 줬으면", Setting.FLOWING, listOf(Work.SEND, Work.PAY),
        mapOf("INSERT INTO envelope (wallet, due) VALUES (?, ?)" to "INSERT INTO envelope (wallet, due) VALUES (? + 1, ?)"),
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

/** 지갑이 있는지 읽어 보고 잠근다. READ COMMITTED에서는 괜찮지만, 더 높으면 읽은 때의 모습을 끝까지 봐서 그 뒤에 걸린 멈춤을 놓친다. */
private class EarlyRead(private val db: JdbcClient) : Ledger(db) {
    override fun lock(wallet: Long): LockedWallet? {
        val exists = db.sql("SELECT count(*) FROM wallet WHERE id = ?").param(wallet).query(Int::class.java).single() == 1
        return if (exists) super.lock(wallet) else null
    }
}

/** 잠그기 전에 본 봉투를 그대로 쓴다. 보고 나서 잠그기까지 사이에 "멈췄다"는 답이 나간 것을 놓친다. */
private class EarlyCheck(db: JdbcClient) : Ledger(db) {
    private val chosen = ThreadLocal<List<Envelope>>()

    override fun lock(wallet: Long): LockedWallet? {
        chosen.set(super.usable(LockedWallet(wallet)))
        return super.lock(wallet)
    }

    override fun usable(wallet: LockedWallet): List<Envelope> = chosen.get()
}

/** 하던 일이 끝나기를 기다렸다가 남은 멈춤에 모두 적는다. 찾은 다음에 시작한 결제가 있는데 그 뒤에 걸린 멈춤에도 "멈췄다"고 적는다. */
private class EarlySearch(private val db: JdbcClient, dataSource: DataSource, @Suppress("UNUSED_PARAMETER") tx: TransactionTemplate) : Holds(db, dataSource) {
    override fun confirmLeft() {
        db.awaitEnd(db.movers())
        db.sql("UPDATE hold SET quiet_at = clock_timestamp(), quiet_snapshot = pg_current_snapshot() WHERE quiet_at IS NULL AND released_at IS NULL").update()
    }
}

/** 멈춤을 넣는 트랜잭션 안에서 하던 일을 찾는다. 찾고 나서 커밋하기까지 사이에 시작한 결제를 놓친다. */
private class EarlyLook(private val db: JdbcClient, dataSource: DataSource, private val tx: TransactionTemplate) : Holds(db, dataSource) {
    override fun place(payout: Long, reason: String, by: String, wait: Duration): Hold {
        val (id, movers) = tx.execute {
            db.sql("INSERT INTO hold (payout, reason, placed_by) VALUES (?, ?, ?) RETURNING id").params(payout, reason, by).query(Long::class.java).single() to db.movers()
        }
        db.awaitEnd(movers)
        db.sql("UPDATE hold SET quiet_at = clock_timestamp(), quiet_snapshot = pg_current_snapshot() WHERE id = ?").param(id).update()
        return all(payout).single { it.id == id }
    }
}

/** 지금 지갑을 잠그고 있는 트랜잭션 */
private fun JdbcClient.movers(): List<String> =
    sql("SELECT virtualtransaction FROM pg_locks WHERE ${Holds.ON_WALLET}").query { row, _ -> row.getString(1) }.list()

private fun JdbcClient.awaitEnd(movers: List<String>) {
    while (sql("SELECT EXISTS (SELECT 1 FROM pg_locks WHERE virtualtransaction = ANY (?) AND ${Holds.ON_WALLET})")
            .param(movers.toTypedArray()).query(Boolean::class.java).single()
    ) {
        Thread.sleep(2)
    }
}
