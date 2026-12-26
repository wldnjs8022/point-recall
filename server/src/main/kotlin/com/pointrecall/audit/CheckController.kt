package com.pointrecall.audit

import com.pointrecall.LongTransaction
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController

/**
 * 검산. 원장과 명단만으로 모든 사람을 처음부터 다시 센다. 넷 가운데 [people]만 빼고 모두 0이어야 한다.
 *
 * @property people 견준 사람
 * @property different 처음부터 맞게 줬을 때와 가진 돈이 다른 사람. 봉투를 다 맞춘 사람만 본다
 * @property mismatched 원장, 명단과 다른 봉투
 * @property leaked "멈췄다"고 답한 뒤에 움직인 돈
 */
data class Check(val people: Int, val different: Int, val mismatched: Int, val leaked: Long)

@RestController
class CheckController(private val db: JdbcClient, private val long: LongTransaction) {

    @GetMapping("/api/check")
    fun check(): Check = long {
        db.sql(
            """
            SELECT count(*) AS people, count(*) FILTER (WHERE settled AND has <> should) AS different,
                   (SELECT count(*) FROM mismatch) AS mismatched, (SELECT coalesce(sum(amount), 0) FROM leak) AS leaked
            FROM right_world
            """
        ).query { row, _ -> Check(row.getInt("people"), row.getInt("different"), row.getInt("mismatched"), row.getLong("leaked")) }.single()
    }
}
