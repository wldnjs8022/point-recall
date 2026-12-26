package com.pointrecall.web

import java.sql.SQLException
import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessException
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.transaction.TransactionException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice

@RestControllerAdvice
class ApiErrors {
    private val log = LoggerFactory.getLogger(javaClass)

    /** 규칙에 어긋난 요청에는 까닭을 그대로 답한다. */
    @ExceptionHandler
    fun rejected(e: Rejected): ResponseEntity<Map<String, Any?>> =
        ResponseEntity.status(e.reason.status).body(mapOf("reason" to e.reason, "message" to e.message) + e.details)

    /** 잠금을 오래 기다렸거나 DB에 닿지 못했다. 커밋이 됐는지도 모를 수 있지만, 같은 번호로 다시 보내면 되므로 503으로 답한다. */
    @ExceptionHandler(DataAccessException::class, TransactionException::class)
    fun database(e: RuntimeException): ResponseEntity<Map<String, Any?>> {
        val state = generateSequence<Throwable>(e) { it.cause }.filterIsInstance<SQLException>().firstOrNull()?.sqlState
        if (e !is TransactionException && e !is DataAccessResourceFailureException && state !in TRY_AGAIN) throw e
        log.warn("이번에는 처리하지 못했다({}): {}", state, e.message?.lineSequence()?.first())
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).header("Retry-After", "1")
            .body(mapOf("reason" to "TRY_AGAIN", "message" to "지금은 처리하지 못했습니다. 다시 시도해 주세요"))
    }

    private companion object {
        /** 교착, 잠금 시간 초과, 트랜잭션 시간 초과, DB를 내리는 중 */
        val TRY_AGAIN = setOf("40P01", "55P03", "25P04", "57P01", "57P02", "57P03")
    }
}
