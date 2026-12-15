package io.staffos.dataagent;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** 只给问题范围拒绝加标识。账号失效或资源撤权仍由各入口按原流程清空上下文。 */
@RestControllerAdvice
class QuestionErrors {
	@ExceptionHandler(QuestionScope.Outside.class)
	ResponseEntity<Void> outside() {
		return ResponseEntity.status(403).header("Cache-Control","no-store")
			.header("X-Analytics-Reason","QUESTION_SCOPE").build();
	}
}
