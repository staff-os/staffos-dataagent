package io.staffos.dataagent;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;

import io.staffos.dataagent.Warehouse.Table;

/** 在完整候选快照上执行。失败值只进入检查记录，永远不能替换对比基线。 */
record QualityReport(boolean passed, Basis candidate, Basis previous, List<Check> checks) {
	record Basis(String batch, long rows, String field, BigDecimal total) {}
	record Check(String rule, List<String> fields, String expected, String actual, boolean passed, boolean initial) {}

	Basis accepted() {
		return passed ? candidate : previous;
	}

	String reason() {
		var c = checks.stream().filter(check -> !check.passed()).findFirst().orElseThrow();
		return c.rule()+" "+String.join("、",c.fields())+" · "+c.actual()+"，要求"+c.expected();
	}

	private static void add(List<Check> checks, String rule, List<String> fields, String expected, String actual, boolean pass) {
		checks.add(new Check(rule,fields,expected,actual,pass,false));
	}

	private static String number(BigDecimal value) {
		return value.stripTrailingZeros().toPlainString();
	}

	// 判定使用原始数值交叉相乘，显示时才舍入。零基线仅允许零变化。
	private static boolean within(BigDecimal amount, BigDecimal base, BigDecimal max) {
		return amount.movePointRight(2).compareTo(base.abs().multiply(max))<=0;
	}

	private static String rate(BigDecimal amount, BigDecimal base) {
		if (base.signum()==0) return amount.signum()==0 ? "0%" : "基线为零，发生变化";
		return number(amount.movePointRight(2).divide(base.abs(),4,RoundingMode.HALF_UP))+"%";
	}

	private static void change(List<Check> checks, String label, List<String> fields, BigDecimal last, BigDecimal now, BigDecimal max) {
		String expected = "绝对变化 ≤ "+number(max)+"%";
		if (now==null) {
			add(checks,label,fields,expected,"没有可求和的数值",false);
		} else if (last==null) {
			checks.add(new Check(label,fields,expected,"首批基线 "+number(now),true,true));
		} else {
			var amount = now.subtract(last).abs();
			add(checks,label,fields,expected,number(last)+" → "+number(now)+" · "+rate(amount,last),within(amount,last,max));
		}
	}

	static BigDecimal sum(JdbcTemplate db, String column) {
		return db.queryForObject("SELECT SUM("+column+") FROM fact_snapshot", BigDecimal.class);
	}

	static QualityReport evaluate(JdbcTemplate db, Table table, RefreshPolicy policy, Basis prior, LocalDate today, String batch) {
		var checks = new ArrayList<Check>();
		var rules = policy.quality();
		var fields = new ArrayList<>(policy.required());
		if (rules!=null) rules.coverage().forEach(c -> fields.add(c.field()));
		String totals = fields.stream().map(k -> ",COUNT("+table.quote(k)+")").collect(Collectors.joining());
		long rows = db.queryForObject("SELECT COUNT(*)"+totals+" FROM fact_snapshot",(rs,index) -> {
			long count = rs.getLong(1);
			if (count>RefreshPolicy.MAX_ROWS) throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE);
			if (policy.minRows()>0) add(checks,"行数",List.of(),"至少 "+policy.minRows()+" 行",count+" 行",count>=policy.minRows());
			for (int i=0;i<fields.size();i++) {
				long missing = count-rs.getLong(i+2);
				if (i<policy.required().size()) {
					add(checks,"必填",List.of(fields.get(i)),"无空值",missing+" 个空值",missing==0);
				} else {
					var max = rules.coverage().get(i-policy.required().size()).maxMissing();
					var base = BigDecimal.valueOf(count);
					var empty = BigDecimal.valueOf(missing);
					add(checks,"缺失率",List.of(fields.get(i)),"≤ "+number(max)+"%",
						count==0 ? "空表无法计算" : missing+" / "+count+" · "+rate(empty,base),count>0 && within(empty,base,max));
				}
			}
			return count;
		});

		var key = policy.uniqueField()!=null ? List.of(policy.uniqueField()) : rules==null ? List.<String>of() : rules.key();
		if (!key.isEmpty()) {
			var cols = key.stream().map(table::quote).toList();
			String notNull = cols.stream().map(c -> c+" IS NOT NULL").collect(Collectors.joining(" AND "));
			String sql = "SELECT COUNT(*) FROM (SELECT DISTINCT "+String.join(",",cols)
				+" FROM fact_snapshot WHERE "+notNull+") combinations";
			long distinct = db.queryForObject(sql, Long.class);
			add(checks,key.size()==1?"唯一键":"组合唯一键",key,"非空且唯一",(rows-distinct)+" 行重复或为空",distinct==rows);
		}
		BigDecimal total = null;
		String field = null;
		if (rules!=null) {
			if (rules.freshness()!=null) {
				var spec = rules.freshness();
				var latest = db.queryForObject("SELECT MAX("+table.quote(spec.field())+") FROM fact_snapshot",java.sql.Date.class);
				long days = latest==null ? -1 : ChronoUnit.DAYS.between(latest.toLocalDate(),today);
				add(checks,"数据新鲜度",List.of(spec.field()),"距 "+today+" 0 至 "+spec.maxDays()+" 天",
					latest==null ? "没有有效业务日" : latest+(days<0?" · 未来日期":" · 相隔 "+days+" 天"),days>=0 && days<=spec.maxDays());
			}
			if (rules.maxRowChange()!=null) change(checks,"行数波动",List.of(),prior==null?null:BigDecimal.valueOf(prior.rows()),
				BigDecimal.valueOf(rows),rules.maxRowChange());
			if (rules.drift()!=null) {
				field = rules.drift().field();
				total = sum(db,table.quote(field));
				change(checks,"合计波动",List.of(field),prior!=null && field.equals(prior.field()) ? prior.total() : null,
					total,rules.drift().maxChange());
			}
		}
		boolean passed = checks.stream().allMatch(Check::passed);
		return new QualityReport(passed,new Basis(passed?batch:null,rows,field,total),prior,List.copyOf(checks));
	}
}
