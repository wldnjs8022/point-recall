package com.pointrecall.audit

import com.pointrecall.LongTransaction
import com.pointrecall.payout.Holds
import com.pointrecall.payout.StopPool
import javax.sql.DataSource
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

/**
 * 대사. 원장을 처음부터 다시 더해 봉투, 명단과 견준다. 어긋난 지급이 있으면 사람이 누르는 것과 똑같은 멈춤을 건다. 이미 사람이 멈춰 둔 지급에도
 * 따로 하나를 더 건다. 그러지 않으면 어긋난 줄 모르고 푼다.
 *
 * 한 문장으로 읽으므로 돈이 오가는 중에도 같은 순간의 원장과 봉투를 본다. 그래서 멀쩡한데 멈추는 일이 없다.
 *
 * 세는 것도 멈춤만 쓰는 연결로 한다. 결제가 몰려 나머지 연결을 모두 쥐고 있어도 찾아서 멈춘다.
 */
@Component
class Auditor(@Qualifier(StopPool.NAME) stopPool: DataSource, private val holds: Holds) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val db = JdbcClient.create(stopPool)
    private val long = LongTransaction(JdbcTemplate(stopPool), TransactionTemplate(DataSourceTransactionManager(stopPool)))

    @Scheduled(fixedDelayString = "\${recall.audit-every}")
    fun audit() {
        val found = long { if (alone()) mismatches() else emptyList() }
        for ((payout, people, wallet) in found) {
            log.error("대사가 어긋났다. 지급 {}, {}명, {}번 지갑 등", payout, people, wallet)
            if (payout != null && !alreadyHeld(payout)) {
                // 확인까지 기다리면, 여럿이 어긋났을 때 뒤의 지급이 그만큼 늦게 멈춘다.
                holds.block(payout, "대사에서 ${people}명의 봉투가 어긋났습니다. ${wallet}번 지갑부터 봐 주세요", BY)
            }
        }
    }

    /** 원장이 커지면 한 번 세는 데 몇 초가 걸린다. 다른 서버가 세고 있으면 이번에는 쉰다. */
    private fun alone(): Boolean = db.sql("SELECT pg_try_advisory_xact_lock(hashtext('대사'))").query(Boolean::class.java).single()

    private fun mismatches(): List<Found> =
        db.sql("SELECT payout, count(DISTINCT wallet) AS people, min(wallet) AS wallet FROM mismatch GROUP BY payout").query { row, _ ->
            Found(row.getObject("payout") as Long?, row.getInt("people"), row.getLong("wallet"))
        }.list()

    private fun alreadyHeld(payout: Long): Boolean =
        db.sql("SELECT EXISTS (SELECT 1 FROM hold WHERE payout = ? AND placed_by = ? AND released_at IS NULL)")
            .params(payout, BY).query(Boolean::class.java).single()

    private data class Found(val payout: Long?, val people: Int, val wallet: Long)

    companion object {
        const val BY = "대사"
    }
}
