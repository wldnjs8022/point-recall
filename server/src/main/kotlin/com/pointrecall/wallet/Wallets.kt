package com.pointrecall.wallet

import com.pointrecall.ledger.Envelope
import com.pointrecall.ledger.Ledger
import com.pointrecall.ledger.Ledger.LockedWallet
import com.pointrecall.ledger.Move
import com.pointrecall.ledger.Move.Kind
import com.pointrecall.ledger.draw
import com.pointrecall.web.Rejected
import com.pointrecall.web.Rejected.Reason
import com.pointrecall.web.won
import org.springframework.dao.DuplicateKeyException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate

/**
 * 이용자가 하는 일. 모두 자기 지갑 한 줄만 잠근다. 송금도 받는 사람에게는 새 봉투를 넣기만 하므로 그 지갑을 잠그지 않는다. 그래서 서로
 * 보내도 교착이 생기지 않는다.
 */
@Service
class Wallets(
    private val db: JdbcClient,
    private val tx: TransactionTemplate,
    private val ledger: Ledger,
    private val requests: Requests,
) {

    /** 지갑을 만들고 저마다 [amount]만큼 제 돈을 넣어 둔다. */
    fun create(wallets: Collection<Long>, amount: Long): Unit = tx.execute {
        db.sql("INSERT INTO wallet SELECT unnest(?::bigint[])").param(wallets.toLongArray()).update()
        if (amount > 0) {
            val envelopes = db.sql("INSERT INTO envelope (wallet, due) SELECT unnest(?::bigint[]), ? RETURNING id")
                .params(wallets.toLongArray(), amount).query { row, _ -> row.getLong("id") }.list()
            ledger.post(null, envelopes.map { Move(Kind.OPEN, null, it, amount) })
        }
    }

    fun pay(key: String, wallet: Long, amount: Long): Request =
        once(Request(key, Request.Kind.PAY, wallet, amount)) { locked ->
            draw(locked, amount).map { (envelope, part) -> Move(Kind.PAY, envelope.id, null, part) }
        }

    fun send(key: String, wallet: Long, to: Long, amount: Long): Request {
        if (wallet == to) throw Rejected(Reason.BAD_REQUEST, "자기에게는 보낼 수 없습니다")
        if (!exists(to)) throw Rejected(Reason.NOT_FOUND, "${to}번 지갑이 없습니다")
        return once(Request(key, Request.Kind.SEND, wallet, amount, toWallet = to)) { locked ->
            val drawn = draw(locked, amount)
            val received = ledger.open(to, amount)
            drawn.map { (envelope, part) -> Move(Kind.SEND, envelope.id, received, part) }
        }
    }

    /** 결제를 통째로 취소한다. 돈은 꺼냈던 봉투로 돌아간다. 그 봉투가 맞지 않게 되면 일꾼이 다시 맞춘다. */
    fun cancel(key: String, payment: String): Request {
        val paid = requests.find(payment)?.takeIf { it.kind == Request.Kind.PAY }
            ?: throw Rejected(Reason.NOT_FOUND, "그런 결제가 없습니다")
        return once(Request(key, Request.Kind.CANCEL, paid.wallet, paid.amount, cancels = payment)) { _ ->
            if (requests.cancelOf(payment) != null) throw Rejected(Reason.ALREADY_DONE, "이미 취소한 결제입니다")
            db.sql("SELECT src, amount FROM transfer WHERE request = ? ORDER BY id").param(payment)
                .query { row, _ -> Move(Kind.CANCEL, null, row.getLong("src"), row.getLong("amount")) }.list()
        }
    }

    /** 잘못 받아 이미 써 버린 돈을 다른 돈으로 갚는다. 갚을 돈보다 많이 받지 않는다. */
    fun repay(key: String, wallet: Long, payout: Long, amount: Long): Request =
        once(Request(key, Request.Kind.REPAY, wallet, amount, payout = payout)) { locked ->
            if (ledger.held(locked, payout)) {
                throw Rejected(Reason.ON_HOLD, "금액을 확인하는 중입니다. 확인이 끝나면 갚을 수 있습니다")
            }
            val envelope = ledger.from(locked, payout)
            val owed = envelope?.owed ?: 0
            if (amount > owed) throw Rejected(Reason.BAD_REQUEST, "갚을 돈은 ${owed.won()}입니다", mapOf("owed" to owed))
            draw(locked, amount).map { (from, part) -> Move(Kind.REPAY, from.id, envelope!!.id, part) }
        }

    /**
     * 지갑을 잠그고 [moves]가 정한 대로 돈을 움직인다. 같은 번호가 이미 있으면 아무것도 하지 않고 처음 결과를 돌려준다.
     */
    private fun once(request: Request, moves: (LockedWallet) -> List<Move>): Request {
        if (request.amount <= 0) throw Rejected(Reason.BAD_REQUEST, "금액은 1원보다 적을 수 없습니다")
        if (request.key.length !in 1..100) throw Rejected(Reason.BAD_REQUEST, "요청 번호는 100자까지입니다")
        return try {
            tx.execute {
                val wallet = ledger.lock(request.wallet)
                    ?: throw Rejected(Reason.NOT_FOUND, "${request.wallet}번 지갑이 없습니다")
                requests.find(request.key)?.also { requireSame(it, request) } ?: run {
                    val decided = moves(wallet)
                    requests.add(request).also { ledger.post(request.key, decided) }
                }
            }
        } catch (_: DuplicateKeyException) {
            // 다른 지갑이 같은 번호를 동시에 썼다. 같은 지갑이면 잠금에서 줄을 서므로 여기까지 오지 않는다.
            requireSame(requests.find(request.key)!!, request)
        }
    }

    private fun requireSame(before: Request, now: Request): Request =
        if (before.sameAs(now)) before else throw Rejected(Reason.KEY_REUSED, "같은 번호로 다른 요청을 보냈습니다")

    private fun draw(wallet: LockedWallet, amount: Long): List<Pair<Envelope, Long>> {
        val usable = ledger.usable(wallet)
        return usable.draw(amount) ?: run {
            val enough = usable.sumOf { it.spendable }
            val frozen = db.sql("SELECT coalesce(sum(remaining), 0) FROM envelope WHERE wallet = ? AND remaining > 0")
                .param(wallet.id).query(Long::class.java).single() - enough
            throw Rejected(
                Reason.NOT_ENOUGH,
                if (frozen > 0) "쓸 수 있는 돈은 ${enough.won()}입니다. ${frozen.won()}은 확인하는 중이라 쓸 수 없습니다"
                else "쓸 수 있는 돈은 ${enough.won()}입니다",
                mapOf("usable" to enough, "frozen" to frozen),
            )
        }
    }

    private fun exists(wallet: Long): Boolean =
        db.sql("SELECT EXISTS (SELECT 1 FROM wallet WHERE id = ?)").param(wallet).query(Boolean::class.java).single()
}
