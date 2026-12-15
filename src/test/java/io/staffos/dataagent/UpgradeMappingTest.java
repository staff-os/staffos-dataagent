package io.staffos.dataagent;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import io.staffos.dataagent.Warehouse.Field;
import io.staffos.dataagent.Warehouse.Role;

class UpgradeMappingTest {
	private static final Field CHANNEL = new Field("channel","渠道",Role.DIMENSION,"text");
	private static final Field PRODUCT = new Field("p","产品",Role.DIMENSION,"varchar");
	private static final Field DAY = new Field("d","发生日",Role.TIME,"date");

	private static Datasets.Definition model(Field... fields) {
		return new Datasets.Definition("销售","view","s",List.of(fields),"每行一笔");
	}

	private static Explorer.Query query(String key) {
		return new Explorer.Query("receipt@1", List.of(key,"d"),Map.of(key,"自营"),"d",
			LocalDate.of(2026,1,1),LocalDate.of(2026,2,1),Explorer.Compare.YEAR);
	}

	@Test
	void matchesOnlyUniqueBusinessColumnsAndKeepsAllConditions() {
		var before = model(CHANNEL,PRODUCT,DAY);
		var after = model(CHANNEL,new Field("product","产品",Role.DIMENSION,"text"),
			new Field("business_date","发生日",Role.TIME,"date"));
		var mappings = new ArrayList<String>();
		var old = query("p");
		var next = UpgradeMapping.replace(old,"receipt@2",before,after,mappings);
		assertThat(next).isEqualTo(new Explorer.Query("receipt@2",List.of("product","business_date"),
			Map.of("product","自营"),"business_date",old.start(),old.end(),old.compare()));
		assertThat(mappings).containsExactly("产品 · p → product","发生日 · d → business_date");
	}

	@Test
	void rejectsAmbiguousOrIncompatibleReplacement() {
		var before = model(CHANNEL,PRODUCT,DAY);
		for (var after : List.of(model(PRODUCT,DAY,new Field("x","产品",Role.DIMENSION,"text")),
				model(new Field("p","客户",Role.DIMENSION,"text"),DAY),
				model(new Field("p","产品",Role.DIMENSION,"integer"),DAY),
				model(new Field("p","产品",Role.ID,"text"),DAY),
				model(new Field("channel","产品",Role.DIMENSION,"text"),DAY),
				model(PRODUCT))) {
			assertThat(UpgradeMapping.replace(query("p"),"receipt@2",before,after,new ArrayList<>())).isNull();
		}
		var moved = model(new Field("c","渠道",Role.DIMENSION,"text"),DAY);
		assertThat(UpgradeMapping.replace(query("channel"),"receipt@2",before,moved,new ArrayList<>())).isNull();
	}

	@Test
	void supportsNoTimeOrGrouping() {
		var q = new Explorer.Query("receipt@1",List.of(),Map.of(),null,null,null,Explorer.Compare.NONE);
		var next = UpgradeMapping.replace(q,"receipt@2",model(PRODUCT),model(CHANNEL),new ArrayList<>());
		assertThat(next).isEqualTo(new Explorer.Query("receipt@2",List.of(),Map.of(),null,null,null,Explorer.Compare.NONE));
	}
}
