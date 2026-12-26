package com.pointrecall.web

import org.springframework.http.HttpStatus

/** 규칙에 어긋나 받아들이지 않은 요청. 아무것도 바뀌지 않는다. [details]는 답에 그대로 실린다. */
class Rejected(val reason: Reason, message: String, val details: Map<String, Any?> = emptyMap()) :
    RuntimeException(message, null, false, false) {

    enum class Reason(val status: HttpStatus) {
        BAD_REQUEST(HttpStatus.BAD_REQUEST),
        NOT_FOUND(HttpStatus.NOT_FOUND),

        /** 쓸 수 있는 돈이 모자란다 */
        NOT_ENOUGH(HttpStatus.CONFLICT),

        /** 그 지급이 멈춰 있어 할 수 없다 */
        ON_HOLD(HttpStatus.CONFLICT),

        /** 그 지급이 멈춰 있어야 할 수 있다 */
        NOT_ON_HOLD(HttpStatus.CONFLICT),

        /** 같은 번호로 다른 내용을 보냈다 */
        KEY_REUSED(HttpStatus.CONFLICT),

        /** 이미 했다 */
        ALREADY_DONE(HttpStatus.CONFLICT),

        /** 명단이 계획과 다르거나 빠진 것이 있다 */
        ROSTER_PROBLEM(HttpStatus.UNPROCESSABLE_ENTITY),
    }
}
