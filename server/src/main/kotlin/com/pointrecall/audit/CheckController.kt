package com.pointrecall.audit

import com.pointrecall.LongTransaction
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController

/**
 * 검산. 원장, 명단, 이용자가 보낸 요청으로 모든 사람을 처음부터 다시 센다. 넷 가운데 [people]만 빼고 모두 0이어야 한다.
 *
 * @property people 견준 사람. 아직 맞추지 못한 봉투가 있는 사람은 뺀다
 * @property different 그 가운데 가진 돈에서 갚을 돈을 뺀 값이 처음부터 맞게 줬을 때와 다른 사람
 * @property mismatched 원장이나 명단과 다른 봉투. 있어야 하는데 없는 봉투도 센다
 * @property leaked "멈췄다"고 답한 뒤에 그 지급에서 나가거나 쓰인 돈
 */
data class Check(val people: Int, val different: Int, val mismatched: Int, val leaked: Long)

@RestController
class CheckController(private val db: JdbcClient, private val long: LongTransaction) {

    @GetMapping("/api/check")
    fun check(): Check = long {
        db.sql(
            """
            SELECT count(*) AS people, count(*) FILTER (WHERE has <> should) AS different,
                   (SELECT count(DISTINCT (envelope, payout, wallet)) FROM mismatch) AS mismatched, (SELECT coalesce(sum(amount), 0) FROM leak) AS leaked
            FROM right_world WHERE settled
            """
        ).query { row, _ -> Check(row.getInt("people"), row.getInt("different"), row.getInt("mismatched"), row.getLong("leaked")) }.single()
    }
}
