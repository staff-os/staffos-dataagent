package io.staffos.dataagent;

import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import io.staffos.dataagent.StaffAccess.Actor;

@Service
class Models {
	record Choice(String name, String prompt) {
	}
	record Switch(int revision, Choice choice) {
	}
	record Directory(int revision, Choice current, List<String> available, List<String> prompts, boolean manage) {
	}

	private final Metadata meta;
	private final List<String> models;
	private final List<String> prompts = List.of("standard-v1", "strict-v2");

	Models(Metadata meta, DataSettings.Settings settings, @Value("${dataagent.models:}") String names) {
		this.meta = meta;
		models = settings.endpoint() == null ? List.of() : Stream.concat(Stream.of(settings.model()), Arrays.stream(names.split(",")))
			.map(String::strip).filter(n -> !n.isBlank()).distinct().toList();
	}

	Choice current(long tenant) {
		if (models.isEmpty()) return new Choice("本地规则", prompts.get(0));
		var choice = meta.find(tenant, "model", "planner", Choice.class).map(Metadata.Asset::body)
			.orElse(new Choice(models.get(0), prompts.get(0)));
		if (!models.contains(choice.name()) || !prompts.contains(choice.prompt())) throw Metadata.conflict();
		return choice;
	}

	Directory directory(Actor actor) {
		var record = meta.find(actor.tenant(), "model", "planner", Choice.class);
		return new Directory(record.map(Metadata.Asset::revision).orElse(0),
			record.map(Metadata.Asset::body).orElseGet(() -> current(actor.tenant())), models, prompts, actor.has("model:manage"));
	}

	Directory change(Actor actor, Switch update) {
		actor.manage("ops:read");
		actor.manage("model:manage");
		var choice = update.choice();
		if (choice == null || choice.name() == null || choice.prompt() == null || !models.contains(choice.name()) || !prompts.contains(choice.prompt()))
			throw SalesPlan.invalid();
		meta.save(actor, "model", "planner", update.revision(), choice);
		return directory(actor);
	}
}
