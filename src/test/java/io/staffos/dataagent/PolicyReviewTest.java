package io.staffos.dataagent;

import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import org.springframework.web.server.ResponseStatusException;

import io.staffos.dataagent.StaffAccess.Policy;
import io.staffos.dataagent.StaffAccess.Subject;

class PolicyReviewTest {
	private final SalesScope scope = SalesScope.demo("华东,华北");
	private final StaffAccess.Actor actor = new StaffAccess.Actor(scope,null,Set.of(),List.of(),true);
	private final Datasets.Version version = new Datasets.Version("model@1","采购",
		List.of(new Warehouse.Field("price","单价",Warehouse.Role.MEASURE,"INT")),false);

	private Policy policy(boolean enabled, List<String> regions, Map<String,List<String>> fields) {
		return new Policy(Subject.USER,51,enabled,regions,scope.channels(),scope.metrics(),scope.dimensions(),List.of(),fields);
	}

	@Test
	void previewShowsRevokedVersionsAndScopeChangesWithoutDroppingLabels() {
		var before = policy(true,List.of("华东"),Map.of("model@1",List.of("price"),"old@1",List.of("code")));
		var after = policy(true,List.of("华北"),Map.of());
		var diff = PolicyReview.difference(before,after,Map.of(version.ref(),version));
		assertThat(diff.changes()).hasSize(3);
		assertThat(diff.changes().get(0).added()).containsExactly("华北");
		assertThat(diff.changes().get(0).removed()).containsExactly("华东");
		assertThat(diff.changes().get(1).removed()).containsExactly("单价 (price)");
		assertThat(diff.changes().get(2).removed()).containsExactly("code");
	}

	@Test
	void orderingDoesNotChangeScope() {
		var original = policy(true,List.of("华东","华北"),Map.of("model@1",List.of("key","price")));
		var reordered = policy(true,List.of("华北","华东"),Map.of("model@1",List.of("price","key")));
		assertThat(PolicyReview.difference(original,reordered,Map.of()).changes()).isEmpty();
	}

	@Test
	void invalidDelegationAndUnknownFieldsAreRejected() {
		var versions = Map.of(version.ref(),version);
		for (var bad : List.of(policy(true,List.of("华南"),Map.of()),
				policy(true,scope.regions(),Map.of("model@2",List.of("price"))),
				policy(true,scope.regions(),Map.of("model@1",List.of("hidden"))),
				policy(true,scope.regions(),Map.of("model@1",List.of("price","price")))))
			assertThatThrownBy(() -> PolicyReview.validate(actor,bad,versions)).isInstanceOf(ResponseStatusException.class);
	}

	@Test
	void disableClearsSelectionsIndependentlyOfVersionLookup() {
		var off = policy(false,scope.regions(),Map.of("model@1",List.of("price")));
		var changed = PolicyReview.validate(actor,off,Map.of());
		assertThat(changed.modelFields()).isEmpty();
		assertThat(changed.regions()).isEmpty();
		assertThat(changed.enabled()).isFalse();
		assertThat(PolicyReview.difference(null,changed,Map.of()).wasEnabled()).isNull();
	}
}
