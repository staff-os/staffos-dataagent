package io.staffos.dataagent;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** 跨入口统一处理数据库访问异常，避免向界面披露驱动、语句、地址及凭据。 */
@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE)
class DatabaseErrors {
	private final LedgerCapacity capacity;

	DatabaseErrors(LedgerCapacity capacity) {
		this.capacity = capacity;
	}

	@ExceptionHandler({DataAccessException.class, CannotCreateTransactionException.class})
	ResponseEntity<Void> unavailable() {
		capacity.recordFailure();
		return ResponseEntity.status(503).header("Retry-After","2").header("Cache-Control","no-store").build();
	}
}
