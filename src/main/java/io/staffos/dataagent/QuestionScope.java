package io.staffos.dataagent;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** 识别用户明说的业务范围。词表只用于识别，授权始终取自当前登录身份和所选数据集。 */
@Component
final class QuestionScope {
	private static final String AREAS = "华东,华北,华南,华中,华西,西南,西北,东北,东南,港澳,港澳台,海外,境外,"
		+ "亚洲,非洲,欧洲,北美,南美,北美洲,南美洲,大洋洲,东南亚,中东,东亚,南亚,中亚,西亚,"
		+ "北京,天津,上海,重庆,河北,山西,辽宁,吉林,黑龙江,江苏,浙江,安徽,福建,江西,山东,河南,湖北,"
		+ "湖南,广东,海南,四川,贵州,云南,陕西,甘肃,青海,台湾,内蒙古,广西,西藏,宁夏,新疆,香港,澳门";
	private static final Pattern ALL_REGION = Pattern.compile("(?:全部|所有|不限|不分|清除|取消)(?:区域|地区|大区)|(?:区域|地区|大区)不限");
	private static final Pattern ALL_CHANNEL = Pattern.compile("(?:全部|所有|不限|不分|清除|取消)渠道|渠道不限");
	private static final Pattern NEGATED = Pattern.compile("排除|不含|不看|不要|除去|剔除|除了|非(?:线上|线下)");
	private static final Pattern SPACES = Pattern.compile("(?<=\\p{IsHan})[\\p{Z}\\s]+(?=\\p{IsHan})");
	private final Set<String> regions;
	private final Set<String> channels;

	QuestionScope(@Value("${dataagent.ask.regions:}") String extraRegions,
			@Value("${dataagent.ask.channels:}") String extraChannels) {
		regions = terms(AREAS,extraRegions);
		channels = terms("线上,线下",extraChannels);
	}

	// 返回空体，既不确认用户写出的名称是否真实存在，也不把它发送给模型。
	static final class Outside extends RuntimeException {}

	record Choice(String value, boolean all, boolean ambiguous) {
		boolean accepts(String before, String after) {
			if (ambiguous) return false;
			if (all) return after == null;
			if (value != null) return value.equals(after);
			return before == null || before.equals(after);
		}
	}

	record Check(Choice region, Choice channel, boolean negative) {
		boolean ambiguous() {
			return region.ambiguous() || channel.ambiguous() || negative;
		}

		boolean accepts(String oldRegion, String oldChannel, String newRegion, String newChannel) {
			return !ambiguous() && region.accepts(oldRegion,newRegion) && channel.accepts(oldChannel,newChannel);
		}
	}

	Check inspect(String raw, List<String> allowedRegions, List<String> allowedChannels) {
		String text = normalize(raw);
		var region = read(text,regions,allowedRegions,ALL_REGION);
		var channel = read(text,channels,allowedChannels,ALL_CHANNEL);
		return new Check(region,channel, (region.value()!=null || channel.value()!=null) && NEGATED.matcher(text).find());
	}

	private static Set<String> terms(String defaults, String additions) {
		Set<String> result = new HashSet<>();
		for (String word : (defaults + "," + additions).split("[,，]")) {
			String term = normalize(word);
			if (!term.isEmpty()) result.add(term);
			if (term.length()>48 || result.size()>512) throw new IllegalArgumentException("问数范围词表超出限制");
		}
		return Set.copyOf(result);
	}

	private static Choice read(String text, Set<String> dictionary, List<String> allowed, Pattern wildcard) {
		var granted = new HashMap<String,String>();
		var collisions = new HashSet<String>();
		for (String label : allowed) {
			String key = normalize(label);
			if (key.isEmpty()) continue;
			if (granted.put(key,label)!=null) collisions.add(key);
		}
		// 先取完整名称，避免把“华东一部”识别成“华东”。归一化发生重名时不替用户猜测。
		var all = new HashSet<>(dictionary);
		all.addAll(granted.keySet());
		var words = new ArrayList<>(all);
		words.sort((a,b) -> Integer.compare(b.length(),a.length()));
		String selected = null;
		boolean ambiguous = false;
		for (int i=0; i<text.length(); i++) {
			for (String word : words) {
				if (!text.startsWith(word,i) || !boundary(text,i,word)) continue;
				String value = granted.get(word);
				if (value == null) throw new Outside();
				if (collisions.contains(word) || selected!=null && !selected.equals(value)) ambiguous=true;
				selected = value;
				i += word.length()-1;
				break;
			}
		}
		boolean reset = wildcard.matcher(text).find();
		return new Choice(selected,reset,ambiguous || reset && selected!=null);
	}

	private static boolean boundary(String text, int offset, String word) {
		int end = offset + word.length();
		return !(offset>0 && latin(text.charAt(offset-1)) && latin(word.charAt(0)))
			&& !(end<text.length() && latin(text.charAt(end)) && latin(word.charAt(word.length()-1)));
	}

	private static boolean latin(char c) {
		return c>='a' && c<='z' || c>='0' && c<='9' || c=='_';
	}

	private static String normalize(String raw) {
		return SPACES.matcher(Normalizer.normalize(raw,Normalizer.Form.NFKC).toLowerCase(Locale.ROOT)
			.replaceAll("\\p{Cf}","").strip()).replaceAll("");
	}
}
