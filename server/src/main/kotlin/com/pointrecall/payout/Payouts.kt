package com.pointrecall.payout

import com.pointrecall.LongTransaction
import com.pointrecall.ledger.Ledger
import com.pointrecall.ledger.Ledger.Unsettled
import com.pointrecall.web.Rejected
import com.pointrecall.web.Rejected.Reason
import com.pointrecall.web.won
import java.sql.ResultSet
import java.time.OffsetDateTime
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate

/**
 * 사람이 지급에 대해 정하는 일: 만들기, 명단 올리기, 적용하기, 풀기, 한 사람 고치기. 멈추기는 Holds에 있다.
 *
 * 여기서는 돈을 움직이지 않는다. 맞는 돈을 고쳐 적기만 하고, 움직이는 일은 Settler가 한다.
 */
@Service
class Payouts(
    private val db: JdbcClient,
    private val tx: TransactionTemplate,
    private val long: LongTransaction,
    private val ledger: Ledger,
    private val settler: Settler,
    private val holds: Holds,
) {
    /** 지급은 멈춘 채로 태어난다. */
    fun create(title: String, plan: Plan, perSecond: Int, by: String): Long = tx.execute {
        val id = db.sql(
            """
            INSERT INTO payout (title, plan_people, plan_total, plan_each, per_second, created_by)
            VALUES (?, ?, ?, ?, ?, ?) RETURNING id
            """
        ).params(title, plan.people, plan.total, plan.each, perSecond, by).query(Long::class.java).single()
        db.sql(
            """
            INSERT INTO hold (payout, birth, reason, placed_by, quiet_at, quiet_snapshot)
            VALUES (?, true, '시작 전', ?, clock_timestamp(), pg_current_snapshot())
            """
        ).params(id, by).update()
        id
    }

    /** 명단을 올리고 번호를 돌려준다. 올리기만 하고 적용하지는 않는다. */
    fun upload(payout: Long, lines: List<Line>, by: String): Int = long {
        lines.groupingBy { it.wallet }.eachCount().entries.firstOrNull { it.value > 1 }?.let { (wallet, count) ->
            throw Rejected(Reason.ROSTER_PROBLEM, "${wallet}번이 ${count}줄 있습니다. 한 사람은 한 줄이어야 합니다")
        }
        lock(payout)
        val no = db.sql("INSERT INTO roster (payout, no, uploaded_by) SELECT ?, coalesce(max(no), 0) + 1, ? FROM roster WHERE payout = ? RETURNING no")
            .params(payout, by, payout).query(Int::class.java).single()
        lines.chunked(10_000).forEach { part ->
            db.sql("INSERT INTO roster_line (payout, no, wallet, amount) SELECT ?, ?, * FROM unnest(?::bigint[], ?::bigint[])")
                .params(payout, no, part.map { it.wallet }.toLongArray(), part.map { it.amount }.toLongArray()).update()
        }
        no
    }

    /** 적용할 수 있는지, 적용하면 누구에게 무슨 일이 생기는지. */
    fun check(payout: Long, no: Int): Checked = long {
        if (rosters(payout).none { it.no == no }) throw Rejected(Reason.NOT_FOUND, "${no}번 명단이 없습니다")
        Checked(no, problems(payout, no), preview(payout, no))
    }

    /** 이 명단을 적용할 수 없는 까닭. 비어 있으면 적용할 수 있다. */
    fun problems(payout: Long, no: Int): List<Problem> {
        val plan = find(payout).plan
        val first = rosters(payout).none { it.appliedAt != null }
        val (people, total, each) = db.sql(
            """
            SELECT count(*) FILTER (WHERE amount > 0) AS people, coalesce(sum(amount), 0) AS total, coalesce(max(amount), 0) AS most
            FROM roster_line WHERE payout = ? AND no = ?
            """
        ).params(payout, no).query { row, _ -> Plan(row.getInt("people"), row.getLong("total"), row.getLong("most")) }.single()
        return buildList {
            // 처음 적용하는 명단은 계획과 똑같아야 한다. 고친 명단은 계획을 넘지만 않으면 된다.
            fun differs(actual: Long, planned: Long) = if (first) actual != planned else actual > planned
            if (differs(people.toLong(), plan.people.toLong())) add(Problem(Problem.Kind.PEOPLE, "계획은 %,d명인데 명단은 %,d명입니다".format(plan.people, people)))
            if (differs(total, plan.total)) add(Problem(Problem.Kind.TOTAL, "계획은 모두 ${plan.total.won()}인데 명단은 ${total.won()}입니다"))
            if (each > plan.each) add(Problem(Problem.Kind.EACH, "한 사람에게 ${plan.each.won()}까지인데 ${each.won()}이 있습니다"))
            addAll(strangers(payout, no))
            addAll(missing(payout, no))
            addAll(overlaps(payout, no))
        }
    }

    private fun strangers(payout: Long, no: Int): List<Problem> = someone(
        """
        SELECT l.wallet FROM roster_line l LEFT JOIN wallet w ON w.id = l.wallet
        WHERE l.payout = :payout AND l.no = :no AND w.id IS NULL
        """, payout, no,
    ) { count, some -> Problem(Problem.Kind.NO_WALLET, "지갑이 없는 번호가 ${count}개 있습니다: $some") }

    /** 이미 봉투를 받은 사람이 명단에 없으면 0원인지, 파일이 잘린 것인지 알 수 없다. 0원이면 0이라고 적게 한다. */
    private fun missing(payout: Long, no: Int): List<Problem> = someone(
        """
        SELECT e.wallet FROM envelope e LEFT JOIN roster_line l ON l.payout = e.payout AND l.no = :no AND l.wallet = e.wallet
        WHERE e.payout = :payout AND l.wallet IS NULL
        """, payout, no,
    ) { count, some -> Problem(Problem.Kind.MISSING, "앞 명단에 있던 ${count}명이 빠졌습니다. 0원이면 0이라고 적어 주세요: $some") }

    /** [sql]이 찾은 사람이 있으면 모두 몇 명인지와 앞의 다섯 명을 [problem]에 넘긴다. */
    private fun someone(sql: String, payout: Long, no: Int, problem: (Int, String) -> Problem): List<Problem> {
        val found = db.sql("SELECT wallet, count(*) OVER () AS count FROM ($sql) found ORDER BY wallet LIMIT 5")
            .param("payout", payout).param("no", no)
            .query { row, _ -> row.getLong("wallet") to row.getInt("count") }.list()
        if (found.isEmpty()) return emptyList()
        val count = found.first().second
        return listOf(problem(count, found.joinToString(", ") { "${it.first}번" } + if (count > found.size) " …" else ""))
    }

    /** 같은 사람들에게 같은 금액을 주는 다른 지급. 앞 명단과 금액이 같은 사람은 그때 살펴봤으므로 뺀다. 처음 명단이면 모두를 본다. */
    private fun overlaps(payout: Long, no: Int): List<Problem> =
        db.sql(
            """
            WITH changed AS (
                SELECT l.wallet, l.amount FROM roster_line l LEFT JOIN envelope e ON e.payout = l.payout AND e.wallet = l.wallet
                WHERE l.payout = :payout AND l.no = :no AND l.amount > 0 AND l.amount IS DISTINCT FROM e.due
            )
            SELECT p.title, count(*) AS people FROM changed c
            JOIN envelope e ON e.wallet = c.wallet AND e.due = c.amount AND e.payout <> :payout
            JOIN payout p ON p.id = e.payout AND p.created_at > now() - interval '7 days'
            GROUP BY p.id HAVING count(*) * 2 > (SELECT count(*) FROM changed) ORDER BY p.id
            """
        ).param("payout", payout).param("no", no).query { row, _ ->
            Problem(Problem.Kind.OVERLAP, "7일 안에 만든 '${row.getString("title")}'에서 같은 금액을 받기로 한 사람이 ${row.getInt("people")}명 있습니다")
        }.list()

    /** 이 명단을 적용하면 생길 일. 봉투를 맞추는 식(Envelope)을 모두에게 한꺼번에 셈한다. */
    fun preview(payout: Long, no: Int): Preview = db.sql(
        """
        WITH next AS (
            SELECT coalesce(e.remaining, 0) AS remaining, coalesce(e.repaid, 0) AS repaid,
                   greatest(l.amount - coalesce(e.gone, 0), 0) AS keep, greatest(coalesce(e.gone, 0) - l.amount, 0) AS debt
            FROM roster_line l LEFT JOIN envelope e ON e.payout = l.payout AND e.wallet = l.wallet
            WHERE l.payout = ? AND l.no = ?
        )
        SELECT count(*) FILTER (WHERE remaining > keep) AS take, coalesce(sum(remaining - keep) FILTER (WHERE remaining > keep), 0) AS take_amount,
               count(*) FILTER (WHERE remaining < keep) AS give, coalesce(sum(keep - remaining) FILTER (WHERE remaining < keep), 0) AS give_amount,
               count(*) FILTER (WHERE debt < repaid) AS refund, coalesce(sum(repaid - debt) FILTER (WHERE debt < repaid), 0) AS refund_amount,
               count(*) FILTER (WHERE debt > repaid) AS owing, coalesce(sum(debt - repaid) FILTER (WHERE debt > repaid), 0) AS owing_amount,
               count(*) FILTER (WHERE remaining = keep AND debt = repaid) AS same
        FROM next
        """
    ).params(payout, no).query { row, _ ->
        fun part(name: String) = Preview.Part(row.getInt(name), row.getLong("${name}_amount"))
        Preview(takeBack = part("take"), give = part("give"), refund = part("refund"), owing = part("owing"), same = row.getInt("same"))
    }.single()

    /**
     * 명단을 적용한다. 한 트랜잭션이라 모두 바뀌거나 하나도 바뀌지 않는다. 멈춘 동안에만 할 수 있어서, 그사이에 이 지급의 돈이 움직이지 않는다.
     *
     * @param release 화면에서 본 멈춤. 이것만 푼다. 그사이 다른 사람이 또 멈췄으면 멈춘 채로 남는다
     * @param knowsOverlap 겹친 지급이 있는 것을 알고도 승인하나
     */
    fun apply(payout: Long, no: Int, by: String, release: Set<Long> = emptySet(), knowsOverlap: Boolean = false) = long {
        // 다른 지급이라도 명단은 한 번에 하나씩 적용한다. 똑같은 지급 둘을 함께 승인하면, 서로 커밋하기 전이라 겹친 것을 못 본다.
        db.sql("SELECT pg_advisory_xact_lock(hashtext('명단 적용'))").query { _, _ -> }.list()
        val locked = lock(payout)
        val roster = rosters(payout).lastOrNull()?.takeIf { it.no == no }
            ?: throw Rejected(Reason.BAD_REQUEST, "마지막에 올린 명단만 적용할 수 있습니다")
        if (roster.appliedAt != null) throw Rejected(Reason.ALREADY_DONE, "이미 적용한 명단입니다")
        val active = holds.active(payout)
        if (active.isEmpty()) throw Rejected(Reason.NOT_ON_HOLD, "먼저 멈춰야 명단을 적용할 수 있습니다")
        if (active.any { it.quietAt == null }) throw Rejected(Reason.NOT_ON_HOLD, "멈추기 전에 시작한 일이 아직 끝나지 않았습니다")
        if (roster.uploadedBy == by) throw Rejected(Reason.BAD_REQUEST, "명단을 올린 사람은 승인할 수 없습니다")
        problems(payout, no).filterNot { knowsOverlap && it.kind == Problem.Kind.OVERLAP }.takeIf { it.isNotEmpty() }?.let {
            throw Rejected(Reason.ROSTER_PROBLEM, "명단을 적용할 수 없습니다", mapOf("problems" to it))
        }
        db.sql(
            """
            INSERT INTO envelope (payout, wallet, due) SELECT payout, wallet, amount FROM roster_line WHERE payout = ? AND no = ?
            ON CONFLICT (payout, wallet) DO UPDATE SET due = excluded.due WHERE envelope.due <> excluded.due
            """
        ).params(payout, no).update()
        db.sql("UPDATE roster SET approved_by = ?, applied_at = clock_timestamp() WHERE payout = ? AND no = ?")
            .params(by, payout, no).update()
        release(locked, release, by)
    }

    /** 처음 열 명에게만 주고 누구에게 얼마를 줬는지 돌려준다. 멈춘 채로 주므로 받은 사람이 아직 쓸 수 없다. 이미 줬으면 돌려주기만 한다. */
    fun sample(payout: Long): List<Line> = tx.execute {
        if (lock(payout).sampledAt == null) {
            val wallets = ledger.lockUnsettled(payout, Unsettled.SHORT, SAMPLE)
            // '시작 전' 말고 또 있으면 사람이 따로 멈춘 것이라, 열 명에게도 주지 않는다.
            if (holds.active(payout).any { !it.birth }) throw Rejected(Reason.ON_HOLD, "지급이 멈춰 있습니다")
            val ten = settler.settle(wallets).map { it.wallet }.ifEmpty { return@execute emptyList() }
            db.sql("UPDATE payout SET sampled_at = clock_timestamp(), sampled_xact = pg_current_xact_id(), sampled_wallets = ? WHERE id = ?")
                .params(ten.toLongArray(), payout).update()
        }
        db.sql(
            """
            SELECT ten.wallet, (SELECT given FROM envelope WHERE payout = p.id AND wallet = ten.wallet) AS given
            FROM payout p, unnest(p.sampled_wallets) AS ten (wallet) WHERE p.id = ? ORDER BY ten.wallet
            """
        ).param(payout).query { row, _ -> Line(row.getLong("wallet"), row.getLong("given")) }.list()
    }

    /** 멈춤을 푼다. [seen]은 화면에서 본 멈춤이다. 그사이 새로 걸린 것은 풀지 않는다. */
    fun release(payout: Long, seen: Set<Long>, by: String): Unit = tx.execute { release(lock(payout), seen, by) }

    private fun release(payout: Payout, seen: Set<Long>, by: String) {
        val started = db.sql(
            """
            UPDATE hold SET released_by = ?, released_at = clock_timestamp(), released_snapshot = pg_current_snapshot()
            WHERE payout = ? AND id = ANY (?) AND released_at IS NULL RETURNING birth
            """
        ).params(by, payout.id, seen.toLongArray()).query { row, _ -> row.getBoolean("birth") }.list().any { it }
        // 다른 멈춤이 또 걸려 있어도 그렇다. 그래서 아무도 받지 않은 지급에는 늘 '시작 전'이 걸려 있다.
        if (started && payout.sampledAt == null) {
            throw Rejected(Reason.BAD_REQUEST, "처음 열 명에게 먼저 주고 확인한 다음에 풀 수 있습니다")
        }
    }

    /** 한 사람의 맞는 돈만 고친다. 그 사람의 지갑만 잠그므로 지급을 멈출 필요가 없다. 승인을 받지 않는 대신 계획을 넘겨 올리지 못한다. */
    fun correct(payout: Long, wallet: Long, due: Long, reason: String, by: String): Unit = tx.execute {
        lock(payout)
        if (due !in 0..MOST) throw Rejected(Reason.BAD_REQUEST, "금액은 0원부터 ${MOST.won()}까지입니다")
        ledger.lock(wallet) ?: throw Rejected(Reason.NOT_FOUND, "${wallet}번 지갑이 없습니다")
        val was = db.sql("UPDATE envelope SET due = ? WHERE payout = ? AND wallet = ? RETURNING old.due")
            .params(due, payout, wallet).query(Long::class.java).optional()
            .orElseThrow { Rejected(Reason.NOT_FOUND, "${wallet}번은 이 지급에서 받은 적이 없습니다") }
        if (due > was) requireWithinPlan(payout)
        db.sql(
            """
            INSERT INTO correction (payout, no, wallet, was, due, reason, by)
            SELECT payout, max(no), ?, ?, ?, ?, ? FROM roster WHERE payout = ? AND applied_at IS NOT NULL GROUP BY payout
            """
        ).params(wallet, was, due, reason, by, payout).update()
    }

    private fun requireWithinPlan(payout: Long) {
        val plan = find(payout).plan
        val now = db.sql("SELECT count(*) FILTER (WHERE due > 0) AS people, sum(due) AS total, max(due) AS most FROM envelope WHERE payout = ?")
            .param(payout).query { row, _ -> Plan(row.getInt("people"), row.getLong("total"), row.getLong("most")) }.single()
        if (now.people > plan.people || now.total > plan.total || now.each > plan.each) throw Rejected(
            Reason.ROSTER_PROBLEM,
            "계획은 %,d명에게 모두 %s, 한 사람에게 %s까지입니다".format(plan.people, plan.total.won(), plan.each.won()),
        )
    }

    fun find(payout: Long): Payout =
        db.sql("SELECT * FROM payout WHERE id = ?").param(payout).query(::payout).optional()
            .orElseThrow { Rejected(Reason.NOT_FOUND, "${payout}번 지급이 없습니다") }

    fun rosters(payout: Long): List<Roster> =
        db.sql("SELECT * FROM roster WHERE payout = ? ORDER BY no").param(payout).query { row, _ ->
            Roster(
                no = row.getInt("no"),
                uploadedBy = row.getString("uploaded_by"),
                uploadedAt = row.getObject("uploaded_at", OffsetDateTime::class.java),
                approvedBy = row.getString("approved_by"),
                appliedAt = row.getObject("applied_at", OffsetDateTime::class.java),
            )
        }.list()

    /** 명단 올리기, 적용, 풀기, 한 사람 고치기가 한 번에 하나씩만 돌게 한다. 멈춤은 이 줄을 기다리지 않는다. */
    private fun lock(payout: Long): Payout =
        db.sql("SELECT * FROM payout WHERE id = ? FOR NO KEY UPDATE").param(payout).query(::payout).optional()
            .orElseThrow { Rejected(Reason.NOT_FOUND, "${payout}번 지급이 없습니다") }

    private fun payout(row: ResultSet, @Suppress("UNUSED_PARAMETER") index: Int) = Payout(
        id = row.getLong("id"),
        title = row.getString("title"),
        plan = Plan(row.getInt("plan_people"), row.getLong("plan_total"), row.getLong("plan_each")),
        createdBy = row.getString("created_by"),
        createdAt = row.getObject("created_at", OffsetDateTime::class.java),
        sampledAt = row.getObject("sampled_at", OffsetDateTime::class.java),
    )

    companion object {
        const val SAMPLE = 10

        /** 적을 수 있는 가장 큰 금액. 모두 더해도 넘치지 않게 한다. */
        const val MOST = 1_000_000_000_000
    }
}
