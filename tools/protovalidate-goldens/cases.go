package main

import (
	"fmt"
	"math"
	"strings"
)

// Case is one fixture: a message type from validation.proto plus field values. Fixtures start
// from nothing (proto3 zero values) and Set is applied on top, so rules on zero values apply.
type Case struct {
	Name      string
	Type      string
	Set       M
	WantValid bool // assert Go protovalidate reports no violations (guards the fixture itself)
}

func merge(base M, over M) M {
	out := M{}
	for k, v := range base {
		out[k] = v
	}
	for k, v := range over {
		out[k] = v
	}
	return out
}

func valid(name, typ string, set M) Case         { return Case{name, typ, set, true} }
func c(name, typ string, set M) Case             { return Case{name, typ, set, false} }
func with(base M, name, typ string, over M) Case { return Case{name, typ, merge(base, over), false} }

func allCases() []Case {
	var out []Case
	out = append(out, numericCases()...)
	out = append(out, stringCases()...)
	out = append(out, bytesCases()...)
	out = append(out, boolEnumCases()...)
	out = append(out, repeatedCases()...)
	out = append(out, mapCases()...)
	out = append(out, requiredIgnoreCases()...)
	out = append(out, oneofCases()...)
	out = append(out, nestedCases()...)
	out = append(out, timeCases()...)
	out = append(out, valid("NoRules/zero", "NoRules", M{}), valid("NoRules/set", "NoRules", M{"free": "x", "any": -4}))
	return out
}

// ------------------------------------------------------------------ numeric

type numType struct {
	name, msg string
	signed    bool
	float     bool
	min, max  any
}

var numTypes = []numType{
	{"int32", "NumInt32", true, false, int64(math.MinInt32), int64(math.MaxInt32)},
	{"int64", "NumInt64", true, false, int64(math.MinInt64), int64(math.MaxInt64)},
	{"uint32", "NumUInt32", false, false, uint64(0), uint64(math.MaxUint32)},
	{"uint64", "NumUInt64", false, false, uint64(0), uint64(math.MaxUint64)},
	{"sint32", "NumSInt32", true, false, int64(math.MinInt32), int64(math.MaxInt32)},
	{"sint64", "NumSInt64", true, false, int64(math.MinInt64), int64(math.MaxInt64)},
	{"fixed32", "NumFixed32", false, false, uint64(0), uint64(math.MaxUint32)},
	{"fixed64", "NumFixed64", false, false, uint64(0), uint64(math.MaxUint64)},
	{"sfixed32", "NumSFixed32", true, false, int64(math.MinInt32), int64(math.MaxInt32)},
	{"sfixed64", "NumSFixed64", true, false, int64(math.MinInt64), int64(math.MaxInt64)},
	{"float", "NumFloat", true, true, -math.MaxFloat32, math.MaxFloat32},
	{"double", "NumDouble", true, true, -math.MaxFloat64, math.MaxFloat64},
}

var numBase = M{
	"c": 5, "lt_f": 9, "lte_f": 10, "gt_f": 11, "gte_f": 10,
	"gt_lt": 7, "gte_lte": 7, "gt_lte": 7, "gte_lt": 7,
	"ex_gt_lt": 11, "ex_gte_lte": 10, "ex_gt_lte": 11, "ex_gte_lt": 10,
	"eq_gte_lte": 5, "in_f": 2, "not_in_f": 1,
}

// probes[field] are tried in order, one sweep case per index; boundary values on both sides.
var numProbes = map[string][]any{
	"c":          {5, 4, 6, 0},
	"lt_f":       {9, 10, 11, 0},
	"lte_f":      {10, 11, 9},
	"gt_f":       {11, 10, 9, 1000},
	"gte_f":      {10, 9, 11},
	"gt_lt":      {7, 5, 6, 9, 10, 4, 11, 0},
	"gte_lte":    {7, 4, 5, 10, 11, 0},
	"gt_lte":     {7, 5, 6, 10, 11, 4},
	"gte_lt":     {7, 4, 5, 9, 10, 11},
	"ex_gt_lt":   {11, 4, 5, 7, 10, 0},
	"ex_gte_lte": {10, 4, 5, 6, 9, 11},
	"ex_gt_lte":  {11, 5, 6, 10, 4},
	"ex_gte_lt":  {10, 4, 5, 9, 11},
	"eq_gte_lte": {5, 4, 6, 0},
	"in_f":       {2, 1, 3, 4, 0},
	"not_in_f":   {1, 7, 8, 9, 0},
}

func numericCases() []Case {
	var out []Case
	for _, t := range numTypes {
		probes := map[string][]any{}
		for k, v := range numProbes {
			probes[k] = append([]any{}, v...)
		}
		probes["lt_f"] = append(probes["lt_f"], t.min)
		probes["gt_f"] = append(probes["gt_f"], t.max)
		probes["lte_f"] = append(probes["lte_f"], t.max)
		probes["gte_f"] = append(probes["gte_f"], t.min)
		probes["c"] = append(probes["c"], t.max)
		if t.signed {
			probes["lt_f"] = append(probes["lt_f"], -3)
			probes["gte_f"] = append(probes["gte_f"], -10)
			probes["gt_lt"] = append(probes["gt_lt"], -7)
			probes["ex_gt_lt"] = append(probes["ex_gt_lt"], -1)
			probes["in_f"] = append(probes["in_f"], -1)
			probes["not_in_f"] = append(probes["not_in_f"], -7)
		}
		if t.float {
			probes["c"] = append(probes["c"], math.NaN())
			probes["lt_f"] = append(probes["lt_f"], math.NaN(), math.Inf(-1), math.Inf(1))
			probes["gt_lt"] = append(probes["gt_lt"], 5.5, math.NaN(), math.Inf(1))
			probes["ex_gt_lt"] = append(probes["ex_gt_lt"], math.NaN(), math.Inf(-1), math.Inf(1), 4.5, 5.5)
			probes["in_f"] = append(probes["in_f"], 2.5, math.NaN())
			probes["not_in_f"] = append(probes["not_in_f"], math.NaN())
			probes["fin"] = []any{1, math.NaN(), math.Inf(1), math.Inf(-1), 0, -0.5, t.max}
		}
		base := merge(numBase, M{})
		if t.float {
			base["fin"] = 1
		}
		out = append(out, valid(t.name+"/base", t.msg, base))
		out = append(out, c(t.name+"/zeros", t.msg, M{}))
		n := 0
		for _, p := range probes {
			if len(p) > n {
				n = len(p)
			}
		}
		for i := 0; i < n; i++ {
			set := merge(base, M{})
			for f, p := range probes {
				if i < len(p) {
					set[f] = p[i]
				}
			}
			out = append(out, c(fmt.Sprintf("%s/sweep%02d", t.name, i), t.msg, set))
		}
	}
	return out
}

// ------------------------------------------------------------------ string / bytes

var strBase = M{
	"const_f": "abc", "len_f": "abc", "min_len_f": "ab", "max_len_f": "abc", "len_bytes_f": "abcd",
	"min_bytes_f": "abc", "max_bytes_f": "abcd", "prefix_f": "prefix", "suffix_f": "ends-suf",
	"contains_f": "amidb", "not_contains_f": "good", "in_f": "a", "not_in_f": "z", "both_len": "abc",
}

func stringCases() []Case {
	out := []Case{
		valid("StrCases/base", "StrCases", strBase),
		c("StrCases/zeros", "StrCases", M{}),
		with(strBase, "StrCases/unicode-lengths", "StrCases", M{
			"len_f": "hé\U0001F600", "min_len_f": "\U0001F600", "max_len_f": "\U0001F600\U0001F600\U0001F600",
			"len_bytes_f": "éé", "min_bytes_f": "é", "max_bytes_f": "\U0001F600",
			"both_len": "\U0001F600\U0001F600\U0001F600\U0001F600"}),
		with(strBase, "StrCases/unicode-over", "StrCases", M{
			"len_f": "hé\U0001F600x", "min_len_f": "a", "max_len_f": "\U0001F600\U0001F600\U0001F600\U0001F600",
			"len_bytes_f": "€€", "min_bytes_f": "ab", "max_bytes_f": "\U0001F600x",
			"both_len": "\U0001F600"}),
		with(strBase, "StrCases/boundaries-lo", "StrCases", M{"len_f": "ab", "min_len_f": "a", "max_len_f": "abcd", "len_bytes_f": "abc", "min_bytes_f": "ab", "max_bytes_f": "abcde", "both_len": "a"}),
		with(strBase, "StrCases/boundaries-hi", "StrCases", M{"len_f": "abcd", "both_len": "abcde"}),
		with(strBase, "StrCases/const-wrong", "StrCases", M{"const_f": "abd"}),
		with(strBase, "StrCases/prefix-suffix-contains-fail", "StrCases", M{"prefix_f": "xpre", "suffix_f": "sufx", "contains_f": "m1d", "not_contains_f": "xbadx"}),
		with(strBase, "StrCases/prefix-suffix-contains-edge", "StrCases", M{"prefix_f": "pre", "suffix_f": "suf", "contains_f": "mid", "not_contains_f": "ba"}),
		with(strBase, "StrCases/in-not-in-fail", "StrCases", M{"in_f": "c", "not_in_f": "x"}),
		with(strBase, "StrCases/in-not-in-edge", "StrCases", M{"in_f": "b", "not_in_f": "y2"}),
		with(strBase, "StrCases/in-empty", "StrCases", M{"in_f": ""}),
	}
	patBase := M{"slug": "abc123", "alt": "foo-12", "dot": "abc", "fold": "HeLLo world", "search": "a foo b", "negated": "ABC", "lazy": "aab"}
	out = append(out,
		valid("StrPatterns/base", "StrPatterns", patBase),
		c("StrPatterns/zeros", "StrPatterns", M{}),
		with(patBase, "StrPatterns/slug-fail", "StrPatterns", M{"slug": "ABC"}),
		with(patBase, "StrPatterns/slug-newline", "StrPatterns", M{"slug": "abc\n"}),
		with(patBase, "StrPatterns/slug-space", "StrPatterns", M{"slug": "ab c"}),
		with(patBase, "StrPatterns/slug-empty", "StrPatterns", M{"slug": ""}),
		with(patBase, "StrPatterns/alt-bar", "StrPatterns", M{"alt": "bar-123"}),
		with(patBase, "StrPatterns/alt-short", "StrPatterns", M{"alt": "bar-1"}),
		with(patBase, "StrPatterns/alt-long", "StrPatterns", M{"alt": "bar-1234"}),
		with(patBase, "StrPatterns/alt-other", "StrPatterns", M{"alt": "baz-12"}),
		with(patBase, "StrPatterns/dot-newline", "StrPatterns", M{"dot": "a\nc"}),
		with(patBase, "StrPatterns/dot-cr", "StrPatterns", M{"dot": "a\rc"}),
		with(patBase, "StrPatterns/dot-emoji", "StrPatterns", M{"dot": "a\U0001F600c"}),
		with(patBase, "StrPatterns/dot-u2028", "StrPatterns", M{"dot": "a c"}),
		with(patBase, "StrPatterns/dot-two", "StrPatterns", M{"dot": "abbc"}),
		with(patBase, "StrPatterns/fold-fail", "StrPatterns", M{"fold": "say hello"}),
		with(patBase, "StrPatterns/fold-upper", "StrPatterns", M{"fold": "HELLO"}),
		with(patBase, "StrPatterns/search-fail", "StrPatterns", M{"search": "fo o"}),
		with(patBase, "StrPatterns/negated-emoji", "StrPatterns", M{"negated": "\U0001F600é"}),
		with(patBase, "StrPatterns/negated-fail", "StrPatterns", M{"negated": "AbC"}),
		with(patBase, "StrPatterns/lazy-fail", "StrPatterns", M{"lazy": "baa"}),
		with(patBase, "StrPatterns/all-fail", "StrPatterns", M{"slug": "!", "alt": "x", "dot": "", "fold": "", "search": "", "negated": "a", "lazy": ""}),
	)
	return out
}

func bytesCases() []Case {
	base := M{"const_f": []byte{1, 2}, "len_f": []byte{9, 9, 9}, "min_len_f": []byte{1, 1}, "max_len_f": []byte{1, 2, 3},
		"prefix_f": []byte{1, 5}, "suffix_f": []byte{5, 9}, "contains_f": []byte{4, 5, 6, 7}, "in_f": []byte{1}, "not_in_f": []byte{8}}
	return []Case{
		valid("BytesCases/base", "BytesCases", base),
		c("BytesCases/zeros", "BytesCases", M{}),
		with(base, "BytesCases/const-wrong", "BytesCases", M{"const_f": []byte{1, 3}}),
		with(base, "BytesCases/len-lo", "BytesCases", M{"len_f": []byte{1, 2}, "min_len_f": []byte{1}, "max_len_f": []byte{1, 2, 3, 4}}),
		with(base, "BytesCases/len-hi", "BytesCases", M{"len_f": []byte{1, 2, 3, 4}}),
		with(base, "BytesCases/affix-fail", "BytesCases", M{"prefix_f": []byte{2, 1}, "suffix_f": []byte{9, 5}, "contains_f": []byte{5, 4, 6}}),
		with(base, "BytesCases/affix-edge", "BytesCases", M{"prefix_f": []byte{1}, "suffix_f": []byte{9}, "contains_f": []byte{5, 6}}),
		with(base, "BytesCases/in-multi", "BytesCases", M{"in_f": []byte{2, 3}}),
		with(base, "BytesCases/in-fail", "BytesCases", M{"in_f": []byte{2}, "not_in_f": []byte{7}}),
		with(base, "BytesCases/in-prefix-of", "BytesCases", M{"in_f": []byte{2, 3, 4}}),
	}
}

// ------------------------------------------------------------------ bool / enum

func boolEnumCases() []Case {
	eb := M{"const_f": 2, "defined": 1, "in_f": 1, "not_in_f": 1, "both": 1}
	return []Case{
		valid("BoolCases/base", "BoolCases", M{"yes": true}),
		c("BoolCases/zero", "BoolCases", M{}),
		c("BoolCases/flipped", "BoolCases", M{"yes": false, "no": true}),
		valid("EnumCases/base", "EnumCases", eb),
		c("EnumCases/zeros", "EnumCases", M{}),
		with(eb, "EnumCases/const-wrong", "EnumCases", M{"const_f": 1}),
		with(eb, "EnumCases/undefined", "EnumCases", M{"defined": 99, "both": 42}),
		with(eb, "EnumCases/in-fail", "EnumCases", M{"in_f": 3}),
		with(eb, "EnumCases/in-edge", "EnumCases", M{"in_f": 2, "not_in_f": 2}),
		with(eb, "EnumCases/not-in-fail", "EnumCases", M{"not_in_f": 3}),
		with(eb, "EnumCases/both-zero", "EnumCases", M{"both": 0}),
		with(eb, "EnumCases/unknown-in", "EnumCases", M{"in_f": 77, "not_in_f": 77}),
		with(eb, "EnumCases/negative", "EnumCases", M{"defined": -1, "not_in_f": -1}),
	}
}

// ------------------------------------------------------------------ repeated / map

// largeDoubles returns n distinct values (element 0 is 0.0); when dupOf >= 0 the last element repeats element dupOf.
func largeDoubles(n, dupOf int) L {
	out := L{}
	for i := 0; i < n; i++ {
		out = append(out, float64(i)*0.25)
	}
	if dupOf >= 0 {
		out[n-1] = out[dupOf]
	}
	return out
}

func largeFloats(n, dupOf int) L {
	out := L{}
	for i := 0; i < n; i++ {
		out = append(out, float32(i)*0.25)
	}
	if dupOf >= 0 {
		out[n-1] = out[dupOf]
	}
	return out
}

func repeatedCases() []Case {
	base := M{
		"min_items_f": L{1, 2}, "max_items_f": L{1, 2, 3}, "both_f": L{1},
		"unique_ints": L{1, 2, 3}, "unique_strings": L{"a", "b"}, "unique_bytes": L{[]byte{1}, []byte{2}},
		"unique_doubles": L{1.5, 2.5}, "unique_enums": L{1, 2},
		"item_strings": L{"ab", "cd"}, "item_ints": L{1, 99}, "item_enums": L{1, 2},
		"item_messages":  L{M{"name": "a", "qty": 1}},
		"item_durations": L{M{"seconds": 10}, M{"seconds": 1}},
		"unique_items":   L{"x"}, "item_ignore": L{0, 6}, "item_floats": L{0.5, 1.0},
	}
	return []Case{
		valid("Repeated/base", "RepeatedCases", base),
		c("Repeated/empty", "RepeatedCases", M{}),
		with(base, "Repeated/count-low", "RepeatedCases", M{"min_items_f": L{1}, "both_f": L{}}),
		with(base, "Repeated/count-high", "RepeatedCases", M{"max_items_f": L{1, 2, 3, 4}, "both_f": L{1, 2, 3}}),
		with(base, "Repeated/count-edge", "RepeatedCases", M{"min_items_f": L{1, 2}, "max_items_f": L{1, 2, 3}, "both_f": L{1, 2}}),
		with(base, "Repeated/unique-dups", "RepeatedCases", M{"unique_ints": L{1, 2, 1}, "unique_strings": L{"a", "a"}, "unique_bytes": L{[]byte{1}, []byte{1}}, "unique_doubles": L{1.5, 1.5}, "unique_enums": L{2, 2}}),
		with(base, "Repeated/unique-bytes-prefix", "RepeatedCases", M{"unique_bytes": L{[]byte{1}, []byte{1, 2}, []byte{}}}),
		with(base, "Repeated/unique-nan-zero", "RepeatedCases", M{"unique_doubles": L{math.NaN(), math.NaN(), 0.0}}),
		with(base, "Repeated/unique-neg-zero", "RepeatedCases", M{"unique_doubles": L{0.0, math.Copysign(0, -1)}}),
		with(base, "Repeated/unique-floats-ok", "RepeatedCases", M{"unique_floats": L{float32(1.5), float32(2.5), float32(-1.5)}}),
		with(base, "Repeated/unique-floats-dup", "RepeatedCases", M{"unique_floats": L{float32(1.5), float32(2.5), float32(1.5)}}),
		with(base, "Repeated/unique-floats-nan", "RepeatedCases", M{"unique_floats": L{float32(math.NaN()), float32(math.NaN()), float32(0)}}),
		with(base, "Repeated/unique-floats-neg-zero", "RepeatedCases", M{"unique_floats": L{float32(0), float32(math.Copysign(0, -1))}}),
		with(base, "Repeated/unique-large-doubles-ok", "RepeatedCases", M{"unique_doubles": largeDoubles(64, -1)}),
		with(base, "Repeated/unique-large-doubles-dup-last", "RepeatedCases", M{"unique_doubles": largeDoubles(64, 5)}),
		with(base, "Repeated/unique-large-doubles-nan", "RepeatedCases", M{"unique_doubles": append(largeDoubles(40, -1), math.NaN(), math.NaN(), math.NaN())}),
		with(base, "Repeated/unique-large-doubles-neg-zero", "RepeatedCases", M{"unique_doubles": append(largeDoubles(40, -1), math.Copysign(0, -1))}),
		with(base, "Repeated/unique-large-doubles-inf", "RepeatedCases", M{"unique_doubles": append(largeDoubles(30, -1), math.Inf(1), math.Inf(-1), math.Inf(1))}),
		with(base, "Repeated/unique-large-floats-ok", "RepeatedCases", M{"unique_floats": largeFloats(64, -1)}),
		with(base, "Repeated/unique-large-floats-dup-last", "RepeatedCases", M{"unique_floats": largeFloats(64, 9)}),
		with(base, "Repeated/unique-large-floats-nan-zero", "RepeatedCases", M{"unique_floats": append(largeFloats(40, -1), float32(math.NaN()), float32(math.NaN()), float32(math.Copysign(0, -1)))}),
		with(base, "Repeated/unique-items-dup-empty", "RepeatedCases", M{"unique_items": L{"", ""}}),
		with(base, "Repeated/unique-items-empty-list", "RepeatedCases", M{"unique_items": L{}}),
		with(base, "Repeated/items-fail", "RepeatedCases", M{"item_strings": L{"a", "bc", "", "d"}, "item_ints": L{0, 1, 100, 50, -5}, "item_enums": L{0, 7, 3, 1}}),
		with(base, "Repeated/items-messages", "RepeatedCases", M{"item_messages": L{M{"name": "ok", "qty": 0}, M{"name": "", "qty": -1}, M{}, M{"name": "z"}}}),
		with(base, "Repeated/items-durations", "RepeatedCases", M{"item_durations": L{M{"seconds": 11}, M{"seconds": 10}, M{"seconds": 10, "nanos": 1}, M{}}}),
		with(base, "Repeated/items-ignore", "RepeatedCases", M{"item_ignore": L{0, 5, 6, 0, 1}}),
		with(base, "Repeated/items-floats", "RepeatedCases", M{"item_floats": L{0.5, 0.4, math.NaN(), math.Inf(1), -1.0}}),
		with(base, "Repeated/many-violations", "RepeatedCases", M{"min_items_f": L{}, "max_items_f": L{1, 2, 3, 4, 5}, "unique_ints": L{1, 1}, "item_strings": L{"", ""}, "unique_items": L{}}),
	}
}

func mapCases() []Case {
	base := M{
		"min_pairs_f": Map{"a": 1}, "max_pairs_f": Map{"a": 1, "b": 2}, "key_rules": Map{"abc": 1},
		"value_rules": Map{"a": 1}, "message_values": Map{"m": M{"name": "n", "qty": 1}},
		"int_keys": Map{"1": "x"}, "bool_keys": Map{"true": "x", "false": "y"}, "uint_keys": Map{"18446744073709551615": 1},
		"quoted_keys": Map{"plain": "v"}, "duration_values": Map{"k": M{"seconds": 1}},
	}
	return []Case{
		valid("Map/base", "MapCases", base),
		c("Map/empty", "MapCases", M{}),
		with(base, "Map/pairs-low-high", "MapCases", M{"min_pairs_f": Map{}, "max_pairs_f": Map{"a": 1, "b": 2, "c": 3}}),
		with(base, "Map/key-rules", "MapCases", M{"key_rules": Map{"a": 1, "ab": 2, "AB": 3, "abc1": 4, "": 5}}),
		with(base, "Map/value-rules", "MapCases", M{"value_rules": Map{"a": 0, "b": 1, "c": -1}}),
		with(base, "Map/message-values", "MapCases", M{"message_values": Map{"ok": M{"name": "n"}, "bad": M{"name": "", "qty": -2}, "empty": M{}}}),
		with(base, "Map/int-keys", "MapCases", M{"int_keys": Map{"0": "", "1": "x", "-5": "y", "7": ""}}),
		with(base, "Map/bool-keys", "MapCases", M{"bool_keys": Map{"true": "", "false": ""}}),
		with(base, "Map/uint-keys", "MapCases", M{"uint_keys": Map{"0": 9, "18446744073709551615": 0, "5": 3, "6": 12}}),
		with(base, "Map/quoted-keys", "MapCases", M{"quoted_keys": Map{"a\"b": "", "back\\slash": "", "tab\there": "", "unié": "", "nl\nx": ""}}),
		with(base, "Map/duration-values", "MapCases", M{"duration_values": Map{"zero": M{}, "pos": M{"seconds": 1}, "nanos": M{"nanos": 1}, "neg": M{"seconds": -1}}}),
	}
}

// ------------------------------------------------------------------ required / ignore / oneof

func requiredIgnoreCases() []Case {
	req := M{"msg": M{"name": "n"}, "str": "s", "num": 1, "raw": []byte{1}, "color": 1, "list": L{"a"}, "dict": Map{"k": "v"},
		"flag": true, "real": 0.5, "dur": M{"seconds": 1}, "ts": M{"seconds": 1}}
	ig := M{"str_zero": "abc", "num_zero": 6, "list_zero": L{1, 2}, "enum_zero": 1, "str_always": "abc", "msg_always": M{"name": "n"},
		"bytes_zero": []byte{1, 2}, "map_zero": Map{"a": 1}, "msg_zero": M{"name": "n"}, "str_unspecified": "abc", "dur_zero": M{"seconds": 6}}
	return []Case{
		valid("Required/base", "RequiredCases", req),
		c("Required/zeros", "RequiredCases", M{}),
		with(req, "Required/empty-message-set", "RequiredCases", M{"msg": M{"name": "n"}, "dur": M{}, "ts": M{}}),
		with(req, "Required/empty-nested-fails", "RequiredCases", M{"msg": M{}}),
		with(req, "Required/some-missing", "RequiredCases", M{"str": "", "raw": []byte{}, "list": L{}, "flag": false, "real": 0.0}),
		with(req, "Required/enum-unknown", "RequiredCases", M{"color": 55}),
		valid("Ignore/base", "IgnoreCases", ig),
		c("Ignore/zeros", "IgnoreCases", M{}),
		with(ig, "Ignore/zero-skips", "IgnoreCases", M{"str_zero": "", "num_zero": 0, "list_zero": L{}, "enum_zero": 0, "bytes_zero": []byte{}, "map_zero": Map{}, "dur_zero": M{}}),
		with(ig, "Ignore/nonzero-checked", "IgnoreCases", M{"str_zero": "a", "num_zero": 1, "list_zero": L{1}, "enum_zero": 99, "bytes_zero": []byte{1}, "map_zero": Map{"a": 1, "b": 2}, "dur_zero": M{"seconds": 5}}),
		with(ig, "Ignore/enum-not-in", "IgnoreCases", M{"enum_zero": 3}),
		with(ig, "Ignore/always-skips", "IgnoreCases", M{"str_always": "", "msg_always": M{"name": "", "qty": -1}}),
		with(ig, "Ignore/ignore-if-zero-message", "IgnoreCases", M{"msg_zero": M{"name": "", "qty": -1}}),
		with(ig, "Ignore/unspecified-zero-checked", "IgnoreCases", M{"str_unspecified": ""}),
		with(ig, "Ignore/dur-edges", "IgnoreCases", M{"dur_zero": M{"seconds": 5, "nanos": 1}}),
		with(ig, "Ignore/dur-eq", "IgnoreCases", M{"dur_zero": M{"seconds": 5}}),
	}
}

func oneofCases() []Case {
	return []Case{
		c("Oneof/none-set", "OneofCases", M{"w": 1}),
		valid("Oneof/a", "OneofCases", M{"a": "ab", "w": 1}),
		c("Oneof/a-short", "OneofCases", M{"a": "a", "w": 1}),
		c("Oneof/a-empty-set", "OneofCases", M{"a": "", "w": 1}),
		valid("Oneof/b", "OneofCases", M{"b": 1, "w": 1}),
		c("Oneof/b-zero-set", "OneofCases", M{"b": 0, "w": 1}),
		c("Oneof/b-negative", "OneofCases", M{"b": -3, "w": 1}),
		valid("Oneof/c-ok", "OneofCases", M{"c": M{"name": "n"}, "w": 1}),
		c("Oneof/c-bad", "OneofCases", M{"c": M{"name": ""}, "w": 1}),
		c("Oneof/c-empty-msg-set", "OneofCases", M{"c": M{}, "w": 1}),
		c("Oneof/z-zero-set-still-checked", "OneofCases", M{"z": 0, "w": 1}),
		c("Oneof/z-low", "OneofCases", M{"z": 3, "w": 1}),
		valid("Oneof/z-ok", "OneofCases", M{"z": 4, "w": 1}),
		c("Oneof/free-w-unset", "OneofCases", M{"a": "ab"}),
		c("Oneof/free-w-zero", "OneofCases", M{"a": "ab", "w": 0}),
		c("Oneof/free-y-empty", "OneofCases", M{"a": "ab", "y": ""}),
		c("Oneof/free-x-empty", "OneofCases", M{"a": "ab", "x": ""}), valid("Oneof/free-w-set", "OneofCases", M{"a": "ab", "w": 5}),
		c("Oneof/everything-wrong", "OneofCases", M{"z": 1, "y": ""}),
	}
}

// ------------------------------------------------------------------ nesting

func nestedCases() []Case {
	leaf := func(n string, q int) M { return M{"name": n, "qty": q} }
	outerBase := M{"nested": M{"id": "abc", "leaf": leaf("l", 0)}, "leaf": leaf("l", 1), "leaves": L{leaf("a", 1)}, "owner_id": "o"}
	treeOK := M{"label": "root"}
	return []Case{
		valid("Leaf/ok", "Leaf", leaf("a", 0)),
		c("Leaf/bad", "Leaf", leaf("", -1)),
		c("Leaf/edge", "Leaf", leaf("a", -1)),
		valid("Outer/base", "Outer", outerBase),
		c("Outer/empty", "Outer", M{}),
		with(outerBase, "Outer/nested-bad", "Outer", M{"nested": M{"id": "ab", "leaf": leaf("", -1)}}),
		with(outerBase, "Outer/nesteds", "Outer", M{"nesteds": L{M{"id": "abc"}, M{"id": "x", "leaf": leaf("", 0)}, M{}}}),
		with(outerBase, "Outer/by-name", "Outer", M{"by_name": Map{"k1": M{"id": "zz", "leaf": leaf("q", -9)}, "k2": M{"id": "abc"}}}),
		with(outerBase, "Outer/leaf-bad", "Outer", M{"leaf": leaf("", -1), "leaves": L{leaf("a", 1), leaf("", 2), leaf("b", -2)}, "owner_id": ""}),
		with(outerBase, "Outer/leaf-missing-leaves-empty", "Outer", M{"leaf": nil, "leaves": L{}}),
		with(treeOK, "Tree/ok", "Tree", M{}),
		c("Tree/root-empty", "Tree", M{}),
		c("Tree/deep", "Tree", M{"label": "r", "left": M{"label": "", "left": M{"label": "ll", "leaf": leaf("", 0)}},
			"kids":   L{M{"label": "k0"}, M{"label": "", "kids": L{M{"label": ""}, M{"label": "x", "leaf": leaf("", -1)}}}},
			"leaves": Map{"a": leaf("", 0), "b": leaf("b", 1)}, "leaf": leaf("", -3)}),
		c("Tree/sibling-paths", "Tree", M{"label": "", "kids": L{M{}, M{}, M{"left": M{}}}}),
	}
}

// ------------------------------------------------------------------ durations / timestamps

func timeCases() []Case {
	d := func(s int, n ...int) M {
		out := M{"seconds": s}
		if len(n) > 0 {
			out["nanos"] = n[0]
		}
		return out
	}
	dbase := M{"c": d(5), "lt_f": d(9), "lte_f": d(10), "gt_f": d(11), "gte_f": d(10), "gt_lt": d(7), "gte_lte": d(7), "gt_lte": d(7), "gte_lt": d(7),
		"ex_gt_lt": d(11), "ex_gte_lte": d(10), "ex_gt_lte": d(11), "ex_gte_lt": d(10), "nanos": d(1, 500000000)}
	dprobes := map[string][]M{
		"c":          {d(5), d(4), d(5, 1), d(6)},
		"lt_f":       {d(9), d(10), d(9, 999999999), d(10, 1), d(0), d(-5)},
		"lte_f":      {d(10), d(10, 1), d(11)},
		"gt_f":       {d(11), d(10), d(10, 1), d(9)},
		"gte_f":      {d(10), d(9, 999999999), d(10, 1)},
		"gt_lt":      {d(7), d(5), d(5, 1), d(10), d(9, 999999999), d(4)},
		"gte_lte":    {d(7), d(4, 999999999), d(5), d(10), d(10, 1)},
		"gt_lte":     {d(7), d(5), d(5, 1), d(10), d(10, 1)},
		"gte_lt":     {d(7), d(5), d(4, 999999999), d(10), d(9, 999999999)},
		"ex_gt_lt":   {d(11), d(4), d(5), d(7), d(10), d(10, 1), d(4, 999999999)},
		"ex_gte_lte": {d(10), d(5), d(5, 1), d(9, 999999999), d(10, 1), d(4)},
		"ex_gt_lte":  {d(11), d(5), d(5, 1), d(10), d(10, 1)},
		"ex_gte_lt":  {d(10), d(4, 999999999), d(5), d(9, 999999999), d(11)},
		"nanos":      {d(1, 500000000), d(1, 499999999), d(2), d(1, 999999999)},
	}
	var out []Case
	out = append(out, valid("Duration/base", "DurationCases", dbase), c("Duration/zeros", "DurationCases", M{}))
	for i := 0; i < 7; i++ {
		set := merge(dbase, M{})
		for f, p := range dprobes {
			if i < len(p) {
				set[f] = p[i]
			}
		}
		out = append(out, c(fmt.Sprintf("Duration/sweep%02d", i), "DurationCases", set))
	}
	out = append(out, c("Duration/unset-fields", "DurationCases", M{"c": d(0)}))

	now := nowSeconds
	tbase := M{"c": d(1000), "lt_f": d(1999), "lte_f": d(2000), "gt_f": d(2001), "gte_f": d(2000), "gt_lt": d(1500), "gte_lte": d(1500),
		"ex_gt_lt": d(2001), "ex_gte_lte": d(2000), "lt_now": d(now - 1), "gt_now": d(now + 1), "within": d(now), "gt_now_lt": d(now + 5)}
	tprobes := map[string][]M{
		"c":          {d(1000), d(999), d(1000, 1), d(1001)},
		"lt_f":       {d(1999), d(2000), d(1999, 999999999), d(2000, 1), d(0)},
		"lte_f":      {d(2000), d(2000, 1), d(2001)},
		"gt_f":       {d(2001), d(2000), d(2000, 1), d(1999)},
		"gte_f":      {d(2000), d(1999, 999999999), d(2000, 1)},
		"gt_lt":      {d(1500), d(1000), d(1000, 1), d(2000), d(1999, 999999999), d(999)},
		"gte_lte":    {d(1500), d(999, 999999999), d(1000), d(2000), d(2000, 1)},
		"ex_gt_lt":   {d(2001), d(999), d(1000), d(1500), d(2000), d(2000, 1)},
		"ex_gte_lte": {d(2000), d(1000), d(1000, 1), d(1999, 999999999), d(2001), d(999)},
		"lt_now":     {d(now - 1), d(now), d(now, 1), d(now + 1), d(0)},
		"gt_now":     {d(now + 1), d(now), d(now, 1), d(now - 1), d(0)},
		"within":     {d(now), d(now - 60), d(now + 60), d(now - 61), d(now + 61), d(now+60, 1), d(now-60, -1+1), d(now-61, 999999999)},
		"gt_now_lt":  {d(now + 5), d(now), d(now - 1), d(4000000000), d(3999999999), d(now, 1)},
	}
	out = append(out, valid("Timestamp/base", "TimestampCases", tbase), c("Timestamp/zeros", "TimestampCases", M{}))
	for i := 0; i < 8; i++ {
		set := merge(tbase, M{})
		for f, p := range tprobes {
			if i < len(p) {
				set[f] = p[i]
			}
		}
		out = append(out, c(fmt.Sprintf("Timestamp/sweep%02d", i), "TimestampCases", set))
	}
	_ = strings.Join
	return out
}
