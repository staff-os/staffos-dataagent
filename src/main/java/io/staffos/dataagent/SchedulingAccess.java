package io.staffos.dataagent;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.List;

import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import io.staffos.dataagent.StaffAccess.Actor;
import tools.jackson.databind.ObjectMapper;

/** 只读消费平台侧下发的调度授权，不持有 IAM 通用令牌。 */
@Component
class SchedulingAccess {
	record Member(long tenant, long user, long checked, String stamp, boolean manage, boolean publish, Long organization, Long expires) {}
	record Feed(List<Member> subjects) {}
	record Status(String state, Instant checked, boolean permitted, boolean review, boolean otherReviewer) {}
	private final Path path;
	private final ObjectMapper mapper;
	private final Clock clock;

	SchedulingAccess(Environment env, ObjectMapper mapper, Clock clock) {
		this.path=Path.of(env.getProperty("dataagent.iam.file","/run/staffos-access/entitlements.json"));
		this.mapper=mapper;
		this.clock=clock;
	}

	private Feed read() {
		try {
			if (!Files.isRegularFile(path) || Files.size(path)>1024*1024) throw unavailable();
			var feed=mapper.readValue(path.toFile(),Feed.class);
			if (feed==null || feed.subjects()==null || feed.subjects().size()>512 || feed.subjects().stream().anyMatch(java.util.Objects::isNull)) throw unavailable();
			return feed;
		} catch (Exception invalid) {
			throw unavailable();
		}
	}

	private static ResponseStatusException unavailable() {
		return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"StaffOS 调度授权不可用");
	}

	private boolean valid(Member row) {
		long now=clock.instant().getEpochSecond();
		return now>=row.checked() && now-row.checked()<=75 && row.stamp()!=null && row.stamp().matches("[0-9a-f]{32}");
	}

	private boolean active(Member row) {
		return row.manage() && (row.expires()==null || row.expires()>clock.instant().getEpochSecond());
	}

	private Member find(Feed feed,long tenant,long uid) {
		var matches=feed.subjects().stream().filter(r->r.tenant()==tenant && r.user()==uid).toList();
		if (matches.size()!=1) throw SalesScope.denied();
		return matches.get(0);
	}

	Status status(Actor actor) {
		try {
			var feed=read();
			var row=find(feed,actor.tenant(),actor.uid());
			boolean allowed=valid(row) && active(row);
			boolean other=feed.subjects().stream().anyMatch(r->r.tenant()==actor.tenant() && r.user()!=actor.uid()
				&& valid(r) && active(r) && r.publish());
			return new Status(!valid(row)?"STALE":allowed?"VALID":"DENIED",Instant.ofEpochSecond(row.checked()),
				allowed,allowed&&row.publish(),other);
		} catch (ResponseStatusException e) {
			return new Status(e.getStatusCode().value()==403?"DENIED":"MISSING",null,false,false,false);
		}
	}

	String stamp(long tenant,long uid,boolean review) {
		var row=find(read(),tenant,uid);
		if (!valid(row)) throw unavailable();
		if (!active(row) || review && !row.publish()) throw SalesScope.denied();
		return row.stamp();
	}

	void check(long tenant, ServiceSchedules.Plan plan) {
		// 已观察到的撤权、重新授权或调岗会变更标记，不能恢复旧授权。
		if (plan.applicantStamp()==null || plan.reviewerStamp()==null
			|| !plan.applicantStamp().equals(stamp(tenant,plan.applicant(),false))
			|| !plan.reviewerStamp().equals(stamp(tenant,plan.reviewer(),true))) throw SalesScope.denied();
	}
}
