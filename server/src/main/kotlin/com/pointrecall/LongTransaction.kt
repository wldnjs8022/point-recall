package com.pointrecall

import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

/**
 * 2초로 정해 둔 시간 제한(application.yml)을 끄고 하는 일. 10만 줄짜리 명단을 올리거나 원장 전체를 다시 더하는 일이 그렇다. 지갑을 잠그는 일은
 * 여기서 하지 않는다. 제한 시간은 굳어 버린 서버가 남의 지갑을 쥐고 있지 못하게 하려는 것이기 때문이다.
 */
@Component
class LongTransaction(private val db: JdbcClient, private val tx: TransactionTemplate) {

    operator fun <T : Any> invoke(work: () -> T): T = tx.execute {
        db.sql("SET LOCAL transaction_timeout = 0").update()
        work()
    }
}
