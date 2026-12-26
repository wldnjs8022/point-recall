package com.pointrecall.payout

import java.time.OffsetDateTime
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component

/**
 * 지급 하나의 지금 모습.
 *
 * @property people 명단에 있는 사람
 * @property received 한 번이라도 받은 사람
 * @property given 준 돈
 * @property gone 준 돈 가운데 쓰거나 보낸 돈
 * @property wrong 잘못 준 돈. 명단을 고치기 전에는 아무도 모르므로 0이다
 * @property taken 잘못 준 돈 가운데 되찾은 돈
 * @property repaid 잘못 준 돈 가운데 갚은 돈
 * @property owed 잘못 준 돈 가운데 이미 써서 갚아야 할 돈
 * @property owing 갚을 돈이 있는 사람
 * @property unsettled 봉투를 아직 맞추지 못한 사람
 * @property leaked "멈췄다"고 답한 뒤에 움직인 돈. 0이 아니면 약속이 깨진 것이다
 * @property holds 풀리지 않은 멈춤
 */
data class PayoutView(
    val id: Long,
    val title: String,
    val plan: Plan,
    val people: Int,
    val received: Int,
    val given: Long,
    val gone: Long,
    val wrong: Long,
    val taken: Long,
    val repaid: Long,
    val owed: Long,
    val owing: Int,
    val unsettled: Int,
    val leaked: Long,
    val holds: List<Hold>,
    val rosters: List<Roster>,
    val events: List<Event>,
) {
    data class Event(val at: OffsetDateTime, val by: String, val what: String)
}

@Component
class PayoutReader(private val db: JdbcClient, private val payouts: Payouts, private val holds: Holds) {

    fun titles(): Map<Long, String> =
        db.sql("SELECT id, title FROM payout ORDER BY id DESC LIMIT 20").query { row, _ -> row.getLong("id") to row.getString("title") }.list().toMap()

    fun read(id: Long): PayoutView {
        val payout = payouts.find(id)
        val rosters = payouts.rosters(id)
        val holds = holds.all(id)
        return db.sql(
            """
            SELECT count(*) AS people, count(*) FILTER (WHERE given > 0) AS received,
                   coalesce(sum(given), 0) AS given, coalesce(sum(gone), 0) AS gone,
                   coalesce(sum(given - due) FILTER (WHERE given > due), 0) AS wrong,
                   coalesce(sum(taken), 0) AS taken, coalesce(sum(repaid), 0) AS repaid,
                   coalesce(sum(debt - repaid) FILTER (WHERE debt > repaid), 0) AS owed, count(*) FILTER (WHERE debt > repaid) AS owing,
                   count(*) FILTER (WHERE remaining <> keep OR repaid > debt) AS unsettled,
                   (SELECT coalesce(sum(amount), 0) FROM leak WHERE payout = :id) AS leaked
            FROM envelope WHERE payout = :id
            """
        ).param("id", id).query { row, _ ->
            PayoutView(
                id, payout.title, payout.plan,
                people = row.getInt("people"), received = row.getInt("received"),
                given = row.getLong("given"), gone = row.getLong("gone"),
                wrong = row.getLong("wrong"), taken = row.getLong("taken"), repaid = row.getLong("repaid"),
                owed = row.getLong("owed"), owing = row.getInt("owing"),
                unsettled = row.getInt("unsettled"), leaked = row.getLong("leaked"),
                holds.filter { it.releasedAt == null }, rosters, events(payout, rosters, holds),
            )
        }.single()
    }

    /** 갚을 돈이 있는 사람. 회사가 연락해야 할 명단이다. */
    fun owing(id: Long): List<Line> =
        db.sql("SELECT wallet, debt - repaid AS owed FROM envelope WHERE payout = ? AND debt > repaid ORDER BY wallet").param(id)
            .query { row, _ -> Line(row.getLong("wallet"), row.getLong("owed")) }.list()

    /** 누가 언제 무엇을 했나. 사고가 난 뒤에 되짚어 볼 것들이다. */
    private fun events(payout: Payout, rosters: List<Roster>, holds: List<Hold>): List<PayoutView.Event> = buildList {
        fun add(at: OffsetDateTime?, by: String?, what: String) {
            if (at != null) add(PayoutView.Event(at, by!!, what))
        }
        add(payout.createdAt, payout.createdBy, "지급을 만들었다")
        for (roster in rosters) {
            add(roster.uploadedAt, roster.uploadedBy, "${roster.no}번 명단을 올렸다")
            add(roster.appliedAt, roster.approvedBy, "${roster.no}번 명단을 적용했다")
        }
        for (hold in holds) {
            if (hold != holds.first()) add(hold.placedAt, hold.placedBy, "멈췄다: ${hold.reason}")
            add(hold.releasedAt, hold.releasedBy, if (hold == holds.first()) "시작했다" else "풀었다: ${hold.reason}")
        }
        db.sql("SELECT * FROM correction WHERE payout = ? ORDER BY id DESC LIMIT 20").param(payout.id).query { row, _ ->
            add(
                row.getObject("at", OffsetDateTime::class.java), row.getString("by"),
                "%d번을 %,d원에서 %,d원으로 고쳤다: %s".format(row.getLong("wallet"), row.getLong("was"), row.getLong("due"), row.getString("reason")),
            )
        }.list()
    }.sortedBy { it.at }
}
