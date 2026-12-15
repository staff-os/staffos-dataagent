
package io.staffos.dataagent;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

import org.flywaydb.core.Flyway;
import org.springframework.core.env.Environment;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.annotation.PreDestroy;
import tools.jackson.databind.ObjectMapper;

@Component
class Metadata {
	private final HikariDataSource db;
	private final ObjectMapper mapper;
	private final JdbcTemplate jdbc;
	private final TransactionTemplate transactions;

	Metadata(DataSettings.Settings config, Environment env, ObjectMapper mapper) {
		this.mapper = mapper;
		HikariConfig pool = new HikariConfig();
		pool.setMaximumPoolSize(5);
		pool.setConnectionTimeout(5000);
		if (config.demo()) {
			pool.setJdbcUrl("jdbc:h2:mem:meta" + UUID.randomUUID() + ";MODE=PostgreSQL");
		} else {
			String url = env.getRequiredProperty("dataagent.meta.url");
			if (!url.startsWith("jdbc:postgresql://") || url.equals(config.url())) throw new IllegalArgumentException("请使用独立元数据库");
			pool.setJdbcUrl(url);
			pool.setUsername(env.getRequiredProperty("dataagent.meta.username"));
			pool.setPassword(env.getRequiredProperty("dataagent.meta.password"));
		}
		db = new HikariDataSource(pool);
		try {
			Flyway.configure().locations("classpath:metadata").dataSource(db).load().migrate();
		} catch (RuntimeException e) {
			db.close();
			throw e;
		}
		jdbc = new JdbcTemplate(db);
		jdbc.setQueryTimeout(8);
		transactions = new TransactionTemplate(new JdbcTransactionManager(db));
	}

	JdbcTemplate operations() {
		return jdbc;
	}

	@PreDestroy
	void close() {
		db.close();
	}

	record Asset<T>(
	String id,
	int revision,
	long owner, T body)
	{
	}

	// 数据源引用检查和数据集发布共用租户锁，避免并发改绑或删除。
	void lockCatalog(long tenant) {
		jdbc.update("INSERT INTO bi_catalog_lock(tenant_id) VALUES(?) ON CONFLICT DO NOTHING", tenant);
		jdbc.queryForObject("SELECT tenant_id FROM bi_catalog_lock WHERE tenant_id=? FOR UPDATE", Long.class, tenant);
	}

	<T> List<Asset<T>> history(StaffAccess.Actor actor, String kind, String id, Class<T> type) {
		return jdbc.query(
			"SELECT revision,body FROM bi_change WHERE tenant_id=? AND kind=? AND asset_id=? AND actor_id=? AND action='SAVE' ORDER BY revision DESC LIMIT 50",
			(rs, i) -> new Asset<>(id, rs.getInt("revision"), actor.uid(), mapper.readValue(rs.getString("body"), type)), actor.tenant(), kind, id,
			actor.uid());
	}

	record Change<T>(
	int revision,
	long actor, String action,
	java.time.Instant at, T body)
	{
	}

	<T> List<Change<T>> changes(long tenant, String kind, String id, Class<T> type) {
		return jdbc.query(
			"SELECT revision,actor_id,action,changed_at,body FROM bi_change WHERE tenant_id=? AND kind=? AND asset_id=? ORDER BY revision DESC LIMIT 20",
			(rs, i) -> new Change<>(rs.getInt("revision"), rs.getLong("actor_id"), rs.getString("action"), rs.getTimestamp("changed_at").toInstant(),
				mapper.readValue(rs.getString("body"), type)),
			tenant, kind, id);
	}

	List<Reports.Notice> notices(StaffAccess.Actor actor) {
		return jdbc.query("SELECT * FROM bi_delivery WHERE tenant_id=? AND owner_id=? ORDER BY due DESC LIMIT 50",
			(rs, i) -> new Reports.Notice(rs.getString("subscription"), rs.getInt("revision"), rs.getDate("due").toLocalDate()), actor.tenant(), actor.uid());
	}

	void deliver(java.time.LocalDate today, int hour) {

	record Due(long tenant, long owner, String id, int revision, Reports.Subscription subscription) {
	}

	var items = jdbc.query("SELECT * FROM bi_asset WHERE kind='subscription'", (rs, i) -> new Due(rs.getLong("tenant_id"), rs.getLong("owner_id"),
			rs.getString("asset_id"), rs.getInt("revision"), mapper.readValue(rs.getString("body"), Reports.Subscription.class)));for(
	var item:items)
	{
		var s = item.subscription();
		if (!s.enabled() || hour < s.hour()) continue;
		var due = Reports.boundary(s.template().cycle(), today);
		jdbc.update("INSERT INTO bi_delivery(tenant_id,owner_id,subscription,revision,due) VALUES(?,?,?,?,?) ON CONFLICT DO NOTHING", item.tenant(),
			item.owner(), item.id(), item.revision(), due);
	}
	}

	<T> List<Asset<T>> personal(StaffAccess.Actor actor, String kind, Class<T> type) {
		return personal(actor.tenant(), actor.uid(), kind, type);
	}

	<T> List<Asset<T>> personal(long tenant, long uid, String kind, Class<T> type) {
		return jdbc.query("SELECT * FROM bi_asset WHERE tenant_id=? AND kind=? AND owner_id=? ORDER BY changed_at DESC LIMIT 100",
			(rs, i) -> new Asset<>(rs.getString("asset_id"), rs.getInt("revision"), rs.getLong("owner_id"), mapper.readValue(rs.getString("body"), type)),
			tenant, kind, uid);
	}

	// 按固定次序分页，升级入口也能找回常用列表之外的旧作品。
	<T> List<Asset<T>> workPage(StaffAccess.Actor actor, String kind, Class<T> type, int offset, int limit) {
		return jdbc.query("""
			SELECT asset_id,revision,owner_id,body FROM bi_asset
			WHERE tenant_id=? AND kind=? AND owner_id=? ORDER BY asset_id LIMIT ? OFFSET ?
			""", (rs, i) -> new Asset<>(rs.getString("asset_id"), rs.getInt("revision"), rs.getLong("owner_id"),
				mapper.readValue(rs.getString("body"), type)), actor.tenant(),kind,actor.uid(),limit,offset);
	}

	<T> List<Asset<T>> list(long tenant, String kind, Class<T> type) {
		return jdbc.query("SELECT * FROM bi_asset WHERE tenant_id=? AND kind=? ORDER BY changed_at DESC",
			(rs, i) -> new Asset<>(rs.getString("asset_id"), rs.getInt("revision"), rs.getLong("owner_id"), mapper.readValue(rs.getString("body"), type)),
			tenant, kind);
	}

	<T> Optional<Asset<T>> find(long tenant, String kind, String id, Class<T> type) {
		return jdbc
			.query("SELECT * FROM bi_asset WHERE tenant_id=? AND kind=? AND asset_id=?",
				(rs, i) -> new Asset<>(id, rs.getInt("revision"), rs.getLong("owner_id"), mapper.readValue(rs.getString("body"), type)), tenant, kind, id)
			.stream().findFirst();
	}

	<T> Asset<T> require(long tenant, String kind, String id, Class<T> type) {
		return find(tenant, kind, id, type).orElseThrow(SalesScope::denied);
	}

	<T> T atomic(Supplier<T> action) {
		return transactions.execute(status -> action.get());
	}

	// 修改资产时校验调用方读到的版本，并在同一事务中保存审计快照。
	<T> Asset<T> save(StaffAccess.Actor actor, String kind, String id, int expected, T value) {
		return saveOwned(actor.tenant(), actor.uid(), kind, id, expected, value);
	}

	Asset<Requests.Item> request(StaffAccess.Principal p, String id, int revision, Requests.Item item) {
		return saveOwned(p.tenant(), p.uid(), "request", id, revision, item);
	}

	<T> Asset<T> saveOwned(long tenant, long user, String kind, String id, int expected, T value) {
		try {
			return atomic(() -> {
				String key = id == null ? UUID.randomUUID().toString() : id;
				String body = mapper.writeValueAsString(value);
				int rev = expected + 1;
				if (expected == 0 && value != null) {
					jdbc.update("INSERT INTO bi_asset(tenant_id,kind,asset_id,revision,owner_id,body) VALUES(?,?,?,?,?,?)", tenant, kind, key, rev, user, body);
				} else {
					int count = value == null
						? jdbc.update("DELETE FROM bi_asset WHERE tenant_id=? AND kind=? AND asset_id=? AND revision=?", tenant, kind, key, expected)
						: jdbc.update(
							"UPDATE bi_asset SET revision=?,body=?,changed_at=CURRENT_TIMESTAMP WHERE tenant_id=? AND kind=? AND asset_id=? AND revision=?",
							rev, body, tenant, kind, key, expected);
					if (count != 1) throw conflict();
				}
				jdbc.update("INSERT INTO bi_change(tenant_id,kind,asset_id,revision,actor_id,action,body) VALUES(?,?,?,?,?,?,?)", tenant, kind, key, rev, user,
					value == null ? "DELETE" : "SAVE", body);
				return value == null ? null
					: new Asset<>(key, rev,
						jdbc.queryForObject("SELECT owner_id FROM bi_asset WHERE tenant_id=? AND kind=? AND asset_id=?", Long.class, tenant, kind, key), value);
			});
		} catch (DuplicateKeyException e) {
			throw conflict();
		}
	}

	static ResponseStatusException conflict() {
		return new ResponseStatusException(HttpStatus.CONFLICT, "版本有变化或资源已被引用");
	}
}
