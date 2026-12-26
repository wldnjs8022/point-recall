package com.pointrecall.demo

import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RestController

/** 시연 화면만 쓰는 것들. recall.demo가 true일 때만 뜬다. */
@RestController
@ConditionalOnBooleanProperty("recall.demo")
class DemoController(private val shoppers: Shoppers, private val db: JdbcClient) {

    @GetMapping("/api/demo/deeds")
    fun deeds(): List<Shoppers.Deed> = shoppers.recent()

    /**
     * 지갑마다 그 지급에서 받은 돈이 지금 어떤지를 숫자 하나로 적어 지갑 번호순으로 잇는다. 화면은 이것으로 한 사람을 점 하나로 찍는다.
     *
     * 0 받지 않았다, 1 받은 그대로다, 2 받아서 썼다, 3 되찾을 차례다, 4 되찾아 갔거나 다 갚았다, 5 이미 써서 갚을 돈이 있다
     */
    @GetMapping("/api/demo/people/{payout}", produces = ["text/plain"])
    fun people(@PathVariable payout: Long): String =
        db.sql(
            """
            SELECT string_agg(CASE
                       WHEN coalesce(e.given, 0) = 0 THEN '0'
                       WHEN e.debt > e.repaid THEN '5'
                       WHEN e.remaining > e.keep THEN '3'
                       WHEN e.due = 0 THEN '4'
                       WHEN e.gone > 0 THEN '2'
                       ELSE '1' END, '' ORDER BY w.id)
            FROM wallet w LEFT JOIN envelope e ON e.payout = ? AND e.wallet = w.id
            """
        ).param(payout).query(String::class.java).single()
}
