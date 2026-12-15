package io.staffos.dataagent;

import java.util.List;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class QuestionScopeTest {
	private final QuestionScope rules = new QuestionScope("试点二区,华东一部,EAST", "加盟店,直播间");
	private final List<String> areas = List.of("华东","华北");
	private final List<String> channels = List.of("线上","线下");

	@Test
	void serverOnlyDictionaryNeverGrantsAccess() {
		for (String question : List.of("查询试点二区", "华东和华南比一比", "华东一部", "西\u200b 南", "加盟店销量", "ｅａｓｔ区"))
			assertThatThrownBy(() -> rules.inspect(question,areas,channels)).isInstanceOf(QuestionScope.Outside.class);
		assertThatThrownBy(() -> rules.inspect("只看线上",areas,List.of())).isInstanceOf(QuestionScope.Outside.class);
		assertThat(rules.inspect("试点二区直播间",List.of("试点二区"),List.of("直播间")).accepts(null,null,"试点二区","直播间")).isTrue();
	}

	@Test
	void choosesWholeValuesAndFailsClosedOnNormalizedCollision() {
		assertThat(rules.inspect("华东一部",List.of("华东一部"),channels).accepts(null,null,"华东一部",null)).isTrue();
		assertThat(rules.inspect("东营直营",List.of("东营"),List.of("直营")).accepts(null,null,"东营","直营")).isTrue();
		assertThat(rules.inspect("southeast",areas,channels).ambiguous()).isFalse();
		assertThat(rules.inspect("east",List.of("EAST","east"),channels).ambiguous()).isTrue();
	}

	@Test
	void requiresSinglePositiveChoice() {
		for (String text : List.of("华东或华北","线上线下","排除华北","全部渠道只看线上","非线上","除了华北之外"))
			assertThat(rules.inspect(text,areas,channels).ambiguous()).as(text).isTrue();
		assertThat(rules.inspect("华东，华东净额",areas,channels).ambiguous()).isFalse();
	}

	@Test
	void followUpCannotDropContextWithoutExplicitReset() {
		var requested = rules.inspect("只看线上",areas,channels);
		assertThat(requested.accepts("华东",null,null,"线上")).isFalse();
		assertThat(requested.accepts("华东",null,"华北","线上")).isFalse();
		assertThat(requested.accepts("华东",null,"华东","线下")).isFalse();
		assertThat(requested.accepts("华东",null,"华东","线上")).isTrue();
		assertThat(rules.inspect("全部区域",areas,channels).accepts("华东","线上",null,"线上")).isTrue();
		assertThat(rules.inspect("取消渠道筛选",areas,channels).accepts("华东","线上","华东","线上")).isFalse();
		assertThat(rules.inspect("华北",areas,channels).accepts("华东","线上","华北","线上")).isTrue();
	}
}
