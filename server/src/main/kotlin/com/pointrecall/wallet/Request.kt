package com.pointrecall.wallet

import java.sql.ResultSet
import java.time.OffsetDateTime
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component

/**
 * 이용자의 요청 하나. [key]는 이용자가 붙인 번호이고, 같은 번호로 여러 번 보내도 한 번만 한다.
 *
 * @property toWallet 송금을 받는 사람
 * @property payout 갚기에서 어느 지급의 돈을 갚나
 * @property cancels 취소에서 어느 결제를 취소하나
 */
data class Request(
    val key: String,
    val kind: Kind,
    val wallet: Long,
    val amount: Long,
    val toWallet: Long? = null,
    val payout: Long? = null,
    val cancels: String? = null,
    val at: OffsetDateTime? = null,
) {
    enum class Kind { PAY, SEND, CANCEL, REPAY }

    fun sameAs(other: Request) = copy(at = null) == other.copy(at = null)
}

@Component
class Requests(private val db: JdbcClient) {

    fun find(key: String): Request? =
        db.sql("SELECT * FROM request WHERE key = ?").param(key).query(::request).optional().orElse(null)

    fun cancelOf(payment: String): Request? =
        db.sql("SELECT * FROM request WHERE cancels = ?").param(payment).query(::request).optional().orElse(null)

    fun add(request: Request): Request =
        db.sql(
            """
            INSERT INTO request (key, kind, wallet, amount, to_wallet, payout, cancels)
            VALUES (?, ?, ?, ?, ?, ?, ?) RETURNING *
            """
        ).params(listOf(
            request.key, request.kind.name, request.wallet, request.amount, request.toWallet, request.payout, request.cancels,
        )).query(::request).single()

    private fun request(row: ResultSet, @Suppress("UNUSED_PARAMETER") index: Int) = Request(
        key = row.getString("key"),
        kind = Request.Kind.valueOf(row.getString("kind")),
        wallet = row.getLong("wallet"),
        amount = row.getLong("amount"),
        toWallet = row.getObject("to_wallet") as Long?,
        payout = row.getObject("payout") as Long?,
        cancels = row.getString("cancels"),
        at = row.getObject("at", OffsetDateTime::class.java),
    )
}
