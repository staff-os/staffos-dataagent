package io.staffos.dataagent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

class SchedulingAccessTest {
	@TempDir Path root;
	private final ObjectMapper json = new ObjectMapper();
	private static final String STAMP = "e7d23217017443d0a41467e4591f1d87";
	private final Clock clock=Clock.fixed(Instant.ofEpochSecond(600),ZoneOffset.UTC);

	private SchedulingAccess access() {
		return new SchedulingAccess(new MockEnvironment().withProperty("dataagent.iam.file",root.resolve("state").toString()),json,clock);
	}

	private void publish(SchedulingAccess.Member... rows) throws Exception {
		json.writeValue(root.resolve("state").toFile(),new SchedulingAccess.Feed(List.of(rows)));
	}

	private void refused(int response) {
		assertThatThrownBy(()->access().stamp(1,11,true)).isInstanceOfSatisfying(ResponseStatusException.class,
			e->assertThat(e.getStatusCode().value()).isEqualTo(response));
	}

	@Test
	void untrustedOrStaleDataCannotRenewAuthorization() throws Exception {
		refused(503);
		Files.writeString(root.resolve("state"),"bad");
		refused(503);
		for (long checked : List.of(524L,601L)) {
			publish(new SchedulingAccess.Member(1,11,checked,STAMP,true,true,1L,null));
			refused(503);
		}
		var row=new SchedulingAccess.Member(1,11,525,STAMP,true,true,1L,601L);
		publish(row);
		assertThat(access().stamp(1,11,true)).isEqualTo(STAMP);
		publish(row,row);
		refused(403);
	}

	@Test
	void grantsStayBoundToEmployeeTenantAndPermission() throws Exception {
		publish(new SchedulingAccess.Member(1,11,599,STAMP,true,false,1L,null));
		assertThat(access().stamp(1,11,false)).isEqualTo(STAMP);
		refused(403);
		publish(new SchedulingAccess.Member(2,11,599,STAMP,true,true,1L,null));
		refused(403);
		publish(new SchedulingAccess.Member(1,11,599,STAMP,true,true,1L,600L));
		refused(403);
	}
}
