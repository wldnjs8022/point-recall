package com.pointrecall

import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

/**
 * 표를 통째로 훑는 긴 일. 10만 줄짜리 명단을 견주거나 원장 전체를 다시 더하는 일이 그렇다.
 *
 * 시간 제한(application.yml)을 푼다. 대신 다음 SQL을 보내지 않고 3초를 가만히 있으면 끊는다. 명단을 적용하는 일은 외래 키로 지갑을 잠가서,
 * 적용하던 서버가 굳으면 다른 지급의 "멈췄다"는 답까지 막기 때문이다.
 *
 * 한 줄마다 짝을 찾아다니는 계획(nested loop)은 되도록 고르지 않게 한다. PostgreSQL은 방금 들어온 10만 줄을 아직 몰라서 이것이 빠른 줄 알고 고를
 * 때가 있는데, 그러면 10만 × 10만 번을 견준다.
 */
@Component
class LongTransaction(private val db: JdbcTemplate, private val tx: TransactionTemplate) {

    operator fun <T : Any> invoke(work: () -> T): T = tx.execute {
        db.execute("SET LOCAL transaction_timeout = 0; SET LOCAL idle_in_transaction_session_timeout = '3s'; SET LOCAL enable_nestloop = off")
        // SQL 하나의 답을 기다리는 시간(socketTimeout)도 늘린다. 연결 풀은 연결을 돌려받을 때 이것을 처음대로 되돌린다.
        db.execute(ConnectionCallback { it.setNetworkTimeout(Runnable::run, PATIENCE) })
        work()
    }

    private companion object {
        /** 10분 */
        const val PATIENCE = 600_000
    }
}
