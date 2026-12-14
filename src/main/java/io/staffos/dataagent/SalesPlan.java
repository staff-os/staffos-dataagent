package io.staffos.dataagent;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

public record SalesPlan(Metric metric, Dimension groupBy, String region, String channel) {
	public enum Metric {
		NET(2, "净销售额", "成功入账的实收金额 − 同期退款金额", "净额", "净收款"),
		PAID(1, "实收金额", "成功入账的收款总额", "实收", "收款金额"),
		REFUND(1, "退款金额", "成功入账的退款总额", "退款", "退回金额");

		final Definition definition;

		Metric(int version, String name, String formula, String... aliases) {
			definition = new Definition(this, version, name, formula, List.of(aliases), "CNY_CENT");
		}

		long calculate(long paid, long refunded) {
			return switch (this) {
				case NET -> Math.subtractExact(paid, refunded);
				case PAID -> paid;
				case REFUND -> refunded;
			};
		}
	}

	public record Definition(Metric code, int version, String name, String formula, List<String> aliases, String unit) {
		boolean matches(String word) {
			return name.equals(word) || aliases.contains(word);
		}
	}

	public enum Dimension {
		REGION, CHANNEL
	}

	// 用已发布的同义词和授权字典生成模板，模型和规则共用相同的候选集。
	SalesPlan interpret(String question, SalesScope scope) {
		String metrics = scope.metrics().stream().map(m -> m.definition).map(d -> Pattern.quote(d.name()) + "|" + alternatives(d.aliases()))
			.collect(Collectors.joining("|"));
		Pattern template = Pattern
			.compile("(?:请问|查看|只看|换成)?(?:上周)?(" + alternatives(scope.visibleRegions()) + "|全部区域)?(" + alternatives(scope.visibleChannels()) + "|全部渠道)?("
				+ metrics + ")?(?:是多少|多少|怎么样|变化|环比|为什么下降|比前一周少多少)?" + "(?:按(区域|渠道)(?:拆分|分组|看)?|哪个(区域|渠道)影响最大)?");
		Matcher match = template.matcher(question.replaceAll("[，,？?。\\s]", ""));
		if (!match.matches()
			|| match.group(1) == null && match.group(2) == null && match.group(3) == null && match.group(4) == null && match.group(5) == null) {
			throw invalid();
		}
		Metric next = match.group(3) == null ? metric
			: scope.metrics().stream().filter(m -> m.definition.matches(match.group(3))).findFirst().orElseThrow(SalesPlan::invalid);
		String by = match.group(4) != null ? match.group(4) : match.group(5);
		return new SalesPlan(next, by == null ? groupBy : ("区域".equals(by) ? Dimension.REGION : Dimension.CHANNEL),
			match.group(1) == null ? region : ("全部区域".equals(match.group(1)) ? null : match.group(1)),
			match.group(2) == null ? channel : ("全部渠道".equals(match.group(2)) ? null : match.group(2)));
	}

	private static String alternatives(List<String> values) {
		return values.isEmpty() ? "(?!)" : values.stream().map(Pattern::quote).collect(Collectors.joining("|"));
	}

	static ResponseStatusException invalid() {
		return new ResponseStatusException(HttpStatus.BAD_REQUEST, "请核对指标、分组和问题");
	}
}
