package com.pointrecall.audit

import com.pointrecall.LongTransaction
import com.pointrecall.payout.Holds
import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component

/**
 * 대사. 원장을 처음부터 다시 더해 봉투, 명단과 견준다. 어긋난 지급이 있으면 사람이 누르는 것과 똑같은 멈춤을 건다.
 *
 * 한 문장으로 읽으므로 돈이 오가는 중에도 같은 순간의 원장과 봉투를 본다. 그래서 멀쩡한데 멈추는 일이 없다.
 */
@Component
class Auditor(private val db: JdbcClient, private val long: LongTransaction, private val holds: Holds) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Scheduled(fixedDelayString = "\${recall.audit-every}")
    fun audit() {
        val found = long {
            db.sql("SELECT payout, count(*) AS count, min(wallet) AS wallet FROM mismatch GROUP BY payout").query { row, _ ->
                Found(row.getObject("payout") as Long?, row.getInt("count"), row.getLong("wallet"))
            }.list()
        }
        for ((payout, count, wallet) in found) {
            log.error("대사가 어긋났다. 지급 {}, 봉투 {}개, {}번 지갑 등", payout, count, wallet)
            if (payout != null && holds.active(payout).isEmpty()) {
                holds.place(payout, "대사에서 봉투 ${count}개가 어긋났습니다. ${wallet}번 지갑부터 봐 주세요", BY)
            }
        }
    }

    private data class Found(val payout: Long?, val count: Int, val wallet: Long)

    companion object {
        const val BY = "대사"
    }
}
