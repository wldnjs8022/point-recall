package com.pointrecall.ledger

import java.sql.ResultSet
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component

/**
 * 돈을 움직이는 SQL은 모두 여기에 있다. 트랜잭션 안에서만 부른다.
 *
 * 차례가 중요하다. 지갑을 잠근 **다음 문장**에서 멈춤을 본다. 멈추는 쪽(Holds)은 거꾸로 멈춤을 커밋한 다음에 지갑을 잠근 트랜잭션을 찾아
 * 끝나기를 기다린다. 멈춤을 먼저 보거나, 지갑이 아닌 것을 잠그거나, 격리 수준을 READ COMMITTED보다 높이면 서로를 놓쳐서 오류 없이 돈이 샌다.
 * 까닭은 docs/design.md의 5번에 있다.
 */
@Component
class Ledger(private val db: JdbcClient) {

    /** 지갑을 잠갔다는 증거. 이것이 있어야 봉투를 읽을 수 있다. */
    class LockedWallet internal constructor(val id: Long)

    /** 맞지 않는 봉투의 지갑 여럿을 잠갔다는 증거. */
    class LockedWallets internal constructor(internal val payout: Long, internal val what: Unsettled, internal val ids: LongArray) {
        val size get() = ids.size
    }

    /** 맞지 않는 봉투는 둘 가운데 하나다. 조건은 envelope_short, envelope_over 색인과 같아야 한다. */
    enum class Unsettled(internal val condition: String) {
        /** 돈이 나가야 하는 봉투. 더 줘야 하거나, 갚은 돈이 넘쳐서 돌려줘야 한다 */
        SHORT("e.remaining < e.keep OR (e.repaid > e.debt AND e.remaining = e.keep)"),

        /** 되찾아야 하는 봉투 */
        OVER("e.remaining > e.keep"),
    }

    /** 지갑이 없으면 null이다. */
    fun lock(wallet: Long): LockedWallet? =
        db.sql("SELECT id FROM wallet WHERE id = ? FOR NO KEY UPDATE")
            .param(wallet).query { row, _ -> LockedWallet(row.getLong("id")) }.optional().orElse(null)

    /** 지금 쓸 수 있는 봉투. 이벤트 봉투가 먼저, 제 돈은 마지막이다. 멈춘 지급의 봉투는 없다. */
    fun usable(wallet: LockedWallet): List<Envelope> =
        db.sql(
            """
            SELECT e.* FROM envelope e
            WHERE e.wallet = ? AND e.remaining > 0
              AND NOT EXISTS (SELECT 1 FROM hold h WHERE h.payout = e.payout AND h.released_at IS NULL)
            ORDER BY e.payout IS NULL, e.id
            """
        ).param(wallet.id).query(::envelope).list()

    fun from(wallet: LockedWallet, payout: Long): Envelope? =
        db.sql("SELECT * FROM envelope WHERE payout = ? AND wallet = ?")
            .params(payout, wallet.id).query(::envelope).optional().orElse(null)

    /**
     * [payout]에서 맞지 않는 봉투를 [size]개까지 찾아 지갑을 잠근다. 남이 쓰고 있는 지갑은 건너뛴다. 아무도 기다리지 않으므로 교착이
     * 생기지 않고, 굳어 버린 결제 하나가 나머지를 세우지도 않는다.
     *
     * 지갑은 LATERAL로 하나씩 찾는다. 그냥 JOIN하면 PostgreSQL이 지갑 표를 첫 줄부터 훑어 내려가는 계획(merge join)을 골라서, 앞사람부터 맞춰 갈수록
     * 느려진다.
     */
    fun lockUnsettled(payout: Long, what: Unsettled, size: Int): LockedWallets =
        db.sql(
            """
            SELECT w.id FROM envelope e
            CROSS JOIN LATERAL (SELECT id FROM wallet WHERE id = e.wallet FOR NO KEY UPDATE SKIP LOCKED) w
            WHERE e.payout = ? AND (${what.condition})
            ORDER BY e.wallet LIMIT ?
            """
        ).params(payout, size).query { row, _ -> row.getLong("id") }.list()
            .let { LockedWallets(payout, what, it.toLongArray()) }

    /** 멈췄나. 지갑을 잠근 다음에 물어야 한다. */
    fun held(wallets: LockedWallets): Boolean = held(wallets.payout)

    fun held(wallet: LockedWallet, payout: Long): Boolean = held(payout)

    private fun held(payout: Long): Boolean =
        db.sql("SELECT EXISTS (SELECT 1 FROM hold WHERE payout = ? AND released_at IS NULL)")
            .param(payout).query(Boolean::class.java).single()

    /** 잠근 지갑의 맞지 않는 봉투. 잠그기 전에 본 것은 그사이 바뀌었을 수 있어 같은 조건으로 다시 읽는다. */
    fun unsettled(wallets: LockedWallets): List<Envelope> =
        db.sql(
            """
            SELECT e.* FROM envelope e
            WHERE e.payout = ? AND e.wallet = ANY (?) AND (${wallets.what.condition})
            ORDER BY e.wallet
            """
        ).params(wallets.payout, wallets.ids).query(::envelope).list()

    /** 제 돈을 담을 빈 봉투를 만든다. 돈은 [post]로 넣는다. */
    fun open(wallet: Long, amount: Long): Long =
        db.sql("INSERT INTO envelope (wallet, due) VALUES (?, ?) RETURNING id")
            .params(wallet, amount).query(Long::class.java).single()

    /** 원장에 적고 봉투를 고친다. 봉투의 다섯 숫자 가운데 맞는 돈을 뺀 넷은 여기서만 바뀐다. */
    fun post(request: String?, moves: List<Move>) {
        if (moves.isEmpty()) return
        val changes = LinkedHashMap<Long, Move.Change>()
        for (move in moves) {
            move.src?.let { changes.merge(it, move.kind.atSrc!! * move.amount, Move.Change::plus) }
            move.dst?.let { changes.merge(it, move.kind.atDst!! * move.amount, Move.Change::plus) }
        }
        val changed = db.sql(
            """
            WITH written AS (
                INSERT INTO transfer (request, kind, src, dst, amount)
                SELECT ?, * FROM unnest(?::text[], ?::bigint[], ?::bigint[], ?::bigint[])
            )
            UPDATE envelope e
            SET given = e.given + c.given, taken = e.taken + c.taken, gone = e.gone + c.gone, repaid = e.repaid + c.repaid
            FROM unnest(?::bigint[], ?::bigint[], ?::bigint[], ?::bigint[], ?::bigint[]) AS c (id, given, taken, gone, repaid)
            WHERE e.id = c.id
            """
        ).params(listOf(
            request,
            moves.map { it.kind.name }.toTypedArray(),
            moves.map { it.src }.toTypedArray(),
            moves.map { it.dst }.toTypedArray(),
            moves.map { it.amount }.toLongArray(),
            changes.keys.toLongArray(),
            changes.values.map { it.given }.toLongArray(),
            changes.values.map { it.taken }.toLongArray(),
            changes.values.map { it.gone }.toLongArray(),
            changes.values.map { it.repaid }.toLongArray(),
        )).update()
        check(changed == changes.size) { "봉투 ${changes.size}개를 고쳐야 하는데 ${changed}개를 고쳤다" }
    }

    private fun envelope(row: ResultSet, @Suppress("UNUSED_PARAMETER") index: Int) = Envelope(
        id = row.getLong("id"),
        wallet = row.getLong("wallet"),
        payout = row.getObject("payout") as Long?,
        due = row.getLong("due"),
        given = row.getLong("given"),
        taken = row.getLong("taken"),
        gone = row.getLong("gone"),
        repaid = row.getLong("repaid"),
    )
}
