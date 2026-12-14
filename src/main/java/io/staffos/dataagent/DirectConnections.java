package io.staffos.dataagent;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import io.staffos.dataagent.Warehouse.Binding;
import io.staffos.dataagent.Warehouse.ConnectionSpec;
import io.staffos.dataagent.Warehouse.Engine;
import tools.jackson.databind.ObjectMapper;

@Component
class DirectConnections {
	static final String PREFIX = "direct_";
	private static final String KIND = "direct-connection";
	private static final int NONCE_SIZE = 12;
	private final SecureRandom random = new SecureRandom();
	private final Set<String> targets;
	private final SecretKeySpec key;
	private final Metadata meta;
	private final ObjectMapper mapper;

	record Settings(Engine engine, String host, int port, String database, String schema, String username,
		boolean tls, List<String> views) {
		String target() {
			return engine + "@" + host + ":" + port + "/" + database;
		}

		String jdbcUrl() {
			String location = host + ":" + port + "/" + database;
			return switch (engine) {
				case MYSQL -> "jdbc:mysql://" + location + "?sslMode=" + (tls ? "VERIFY_IDENTITY" : "DISABLED");
				case POSTGRESQL -> "jdbc:postgresql://" + location + "?sslmode="
					+ (tls ? "verify-full&sslfactory=org.postgresql.ssl.DefaultJavaSSLFactory" : "disable");
				case HIVE -> "jdbc:hive2://" + location + (tls ? ";ssl=true" : "");
				case CLICKHOUSE -> "jdbc:clickhouse:" + (tls ? "https://" : "http://") + location;
				default -> throw SalesPlan.invalid();
			};
		}

		String namespace() {
			return engine == Engine.POSTGRESQL ? schema : database;
		}

		boolean sameData(Settings that) {
			return target().equals(that.target()) && namespace().equals(that.namespace())
				&& Set.copyOf(views).equals(Set.copyOf(that.views));
		}
	}

	record Input(Settings settings, String password) {
		@Override
		public String toString() {
			return "数据库表单";
		}
	}

	record Prepared(ConnectionSpec spec, Settings settings) {
	}

	private record Stored(Settings settings, String encrypted) {
	}

	DirectConnections(Metadata meta, ObjectMapper mapper, DataSettings.Settings config, Environment env) throws IOException {
		this.meta = meta;
		this.mapper = mapper;
		String allowed = env.getProperty("dataagent.direct.targets", "");
		String path = env.getProperty("dataagent.direct.key-file");
		if (config.demo() || allowed.isBlank() || path == null) {
			targets = Set.of();
			key = null;
			return;
		}
		targets = Set.copyOf(java.util.Arrays.stream(allowed.split(",")).map(String::strip).toList());
		var bytes = HexFormat.of().parseHex(Files.readString(Path.of(path)).strip());
		if (bytes.length != 32) throw new IllegalArgumentException("页面连接密钥需要 32 字节");
		key = new SecretKeySpec(bytes, "AES");
		java.util.Arrays.fill(bytes, (byte) 0);
	}

	boolean enabled() {
		return key != null;
	}

	static boolean isBinding(String binding) {
		return binding != null && binding.startsWith(PREFIX);
	}

	private static boolean host(String name) {
		return name != null && name.length() <= 253
			&& name.matches("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)*");
	}

	Prepared prepare(long tenant, String binding, Input input, boolean save) {
		if (!enabled()) throw SalesScope.denied();
		if (input == null || input.settings() == null) throw SalesPlan.invalid();
		var settings = input.settings();
		String hostname = settings.host() == null ? null : settings.host().strip().toLowerCase(Locale.ROOT);
		var views = settings.views() == null ? List.<String>of() : settings.views();
		if (settings.engine() == null || settings.engine().prefix == null || !host(hostname)
			|| settings.port() < 1 || settings.port() > 65535 || !Warehouse.identifier(settings.database())
			|| settings.engine() == Engine.POSTGRESQL && !Warehouse.identifier(settings.schema())
			|| !Datasets.label(settings.username()) || save && views.isEmpty() || views.size() > 20
			|| views.stream().anyMatch(v -> !Warehouse.identifier(v)) || views.stream().distinct().count() != views.size()) throw SalesPlan.invalid();
		var checked = new Settings(settings.engine(), hostname, settings.port(), settings.database(), settings.namespace(), settings.username(),
			settings.tls(), List.copyOf(views));
		permit(checked);
		String password = input.password();
		var old = binding == null ? null : stored(tenant, binding);
		if (password == null || password.isEmpty()) {
			if (old == null || !old.settings().jdbcUrl().equals(checked.jdbcUrl()) || !old.settings().username().equals(checked.username()))
				throw SalesPlan.invalid();
			password = decrypt(tenant, binding, old);
		}
		if (password.length() > 512) throw SalesPlan.invalid();
		String key = binding == null ? PREFIX + UUID.randomUUID().toString().replace("-", "") : binding;
		return new Prepared(spec(tenant, key, checked, password), checked);
	}

	void save(StaffAccess.Actor actor, Prepared prepared, boolean existing) {
		var c = prepared.spec();
		var body = mapper.writeValueAsString(new Stored(prepared.settings(), encrypt(c, prepared.settings())));
		// 连接凭据单独保存且不进入资产变更快照。
		if (!existing) {
			meta.operations().update("INSERT INTO bi_asset(tenant_id,kind,asset_id,revision,owner_id,body) VALUES(?,?,?,1,?,?)",
				c.tenant(), KIND, c.key(), actor.uid(), body);
		} else if (meta.operations().update(
			"UPDATE bi_asset SET body=?,revision=revision+1,changed_at=CURRENT_TIMESTAMP WHERE tenant_id=? AND kind=? AND asset_id=?",
			body, c.tenant(), KIND, c.key()) != 1) {
			throw Metadata.conflict();
		}
	}

	void delete(long tenant, String binding) {
		meta.operations().update("DELETE FROM bi_asset WHERE tenant_id=? AND kind=? AND asset_id=?", tenant, KIND, binding);
	}

	Settings settings(long tenant, String binding) {
		return stored(tenant, binding).settings();
	}

	ConnectionSpec connection(long tenant, String binding) {
		var row = stored(tenant, binding);
		permit(row.settings());
		return spec(tenant, binding, row.settings(), decrypt(tenant, binding, row));
	}

	List<Binding> bindings(long tenant) {
		if (!enabled()) return List.of();
		return meta.list(tenant, KIND, Stored.class).stream().map(asset -> {
			var settings = asset.body().settings();
			return new Binding(tenant, asset.id(), settings.engine(), settings.namespace(), settings.views());
		}).toList();
	}

	private Stored stored(long tenant, String binding) {
		return meta.require(tenant, KIND, binding, Stored.class).body();
	}

	private void permit(Settings settings) {
		if (!targets.contains(settings.target())) throw SalesScope.denied();
	}

	private static ConnectionSpec spec(long tenant, String binding, Settings settings, String password) {
		return new ConnectionSpec(tenant, binding, settings.engine(), settings.namespace(), settings.views(),
			settings.jdbcUrl(), settings.username(), password);
	}

	private Cipher cipher(int mode, long tenant, String binding, Settings settings, byte[] nonce) throws GeneralSecurityException {
		var cipher = Cipher.getInstance("AES/GCM/NoPadding");
		cipher.init(mode, key, new GCMParameterSpec(128, nonce));
		cipher.updateAAD((tenant + "\n" + binding + "\n" + settings.jdbcUrl() + "\n" + settings.username()).getBytes(StandardCharsets.UTF_8));
		return cipher;
	}

	private String encrypt(ConnectionSpec c, Settings settings) {
		var nonce = new byte[NONCE_SIZE];
		random.nextBytes(nonce);
		try {
			var data = cipher(Cipher.ENCRYPT_MODE, c.tenant(), c.key(), settings, nonce).doFinal(c.password().getBytes(StandardCharsets.UTF_8));
			return Base64.getEncoder().encodeToString(ByteBuffer.allocate(nonce.length + data.length).put(nonce).put(data).array());
		} catch (GeneralSecurityException e) {
			throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
		}
	}

	private String decrypt(long tenant, String binding, Stored row) {
		try {
			var data = ByteBuffer.wrap(Base64.getDecoder().decode(row.encrypted()));
			if (data.remaining() < NONCE_SIZE + 16) throw new GeneralSecurityException();
			var nonce = new byte[NONCE_SIZE];
			data.get(nonce);
			var encrypted = new byte[data.remaining()];
			data.get(encrypted);
			return new String(cipher(Cipher.DECRYPT_MODE, tenant, binding, row.settings(), nonce).doFinal(encrypted), StandardCharsets.UTF_8);
		} catch (GeneralSecurityException | IllegalArgumentException e) {
			throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
		}
	}
}
