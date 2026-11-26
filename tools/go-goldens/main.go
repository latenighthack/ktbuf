// Command go-goldens produces golden wire bytes for ktbuf from Go's reference
// protobuf implementation. It never touches ktbuf. See tools/README.md.
package main

import (
	"encoding/base64"
	"encoding/hex"
	"flag"
	"fmt"
	"os"
	"path/filepath"
	"runtime/debug"
	"strings"
	"unicode/utf16"

	"google.golang.org/genproto/googleapis/rpc/errdetails"
	statuspb "google.golang.org/genproto/googleapis/rpc/status"
	"google.golang.org/protobuf/encoding/protowire"
	"google.golang.org/protobuf/proto"
	"google.golang.org/protobuf/types/known/anypb"

	"ktbuf.local/go-goldens/internal/pb"
)

var det = proto.MarshalOptions{Deterministic: true}

// golden is one named fixture. comment lines are emitted above the const.
type golden struct {
	name    string
	comment []string
	msg     proto.Message
	fresh   func() proto.Message // empty message of the same type, for the self-check
	hex     string
}

type constant struct {
	name    string
	comment []string
	value   string
}

func must[T any](v T, err error) T {
	if err != nil {
		fatalf("%v", err)
	}
	return v
}

func fatalf(f string, a ...any) {
	fmt.Fprintf(os.Stderr, "go-goldens: "+f+"\n", a...)
	os.Exit(1)
}

// --- Kotlin literal helpers -------------------------------------------------

func ktString(s string) string {
	var b strings.Builder
	b.WriteByte('"')
	for _, u := range utf16.Encode([]rune(s)) {
		if u >= 0x20 && u < 0x7f && u != '"' && u != '\\' && u != '$' {
			b.WriteByte(byte(u))
		} else {
			fmt.Fprintf(&b, "\\u%04X", u)
		}
	}
	b.WriteByte('"')
	return b.String()
}

func ktInt(v int32) string {
	switch v {
	case -2147483648:
		return "Int.MIN_VALUE"
	case 2147483647:
		return "Int.MAX_VALUE"
	}
	return fmt.Sprint(v)
}

func ktLong(v int64) string {
	switch v {
	case -9223372036854775808:
		return "Long.MIN_VALUE"
	case 9223372036854775807:
		return "Long.MAX_VALUE"
	}
	return fmt.Sprintf("%dL", v)
}

func ktUInt(v uint32) string  { return fmt.Sprintf("%du", v) }
func ktULong(v uint64) string { return fmt.Sprintf("%duL", v) }
func ktBool(v bool) string    { return fmt.Sprint(v) }

// entries is an insertion-ordered list of map entries; fill() copies them into a Go
// map and snippet() renders them as a Kotlin mapOf(...) in the same order.
type entries[K comparable] struct {
	keys []K
	fmtK func(K) string
}

func fill[K comparable](e entries[K], keys ...K) (map[K]string, string) {
	e.keys = keys
	m := map[K]string{}
	parts := []string{}
	for i, k := range keys {
		v := fmt.Sprintf("v%d", i)
		m[k] = v
		parts = append(parts, e.fmtK(k)+" to "+ktString(v))
	}
	return m, "mapOf(" + strings.Join(parts, ", ") + ")"
}

func scalarKeyMaps(only string) (*pb.ScalarKeyMaps, []string) {
	m := &pb.ScalarKeyMaps{}
	var lines []string
	add := func(name string, snip string) { lines = append(lines, fmt.Sprintf("%s = %s", name, snip)) }
	want := func(n string) bool { return only == "" || only == n }
	var snip string
	if want("byInt32") {
		m.ByInt32, snip = fill(entries[int32]{fmtK: ktInt}, 5, -1, 0, -2147483648, 2147483647, 3)
		add("byInt32", snip)
	}
	if want("byInt64") {
		m.ByInt64, snip = fill(entries[int64]{fmtK: ktLong}, 5, -1, 0, -9223372036854775808, 9223372036854775807, 3, 4294967296)
		add("byInt64", snip)
	}
	if want("byUint32") {
		m.ByUint32, snip = fill(entries[uint32]{fmtK: ktUInt}, 5, 4294967295, 0, 2147483648, 2147483647, 3)
		add("byUint32", snip)
	}
	if want("byUint64") {
		m.ByUint64, snip = fill(entries[uint64]{fmtK: ktULong}, 5, 18446744073709551615, 0, 9223372036854775808, 9223372036854775807, 3)
		add("byUint64", snip)
	}
	if want("bySint32") {
		m.BySint32, snip = fill(entries[int32]{fmtK: ktInt}, 5, -1, 0, -2147483648, 2147483647, 3, -2)
		add("bySint32", snip)
	}
	if want("bySint64") {
		m.BySint64, snip = fill(entries[int64]{fmtK: ktLong}, 5, -1, 0, -9223372036854775808, 9223372036854775807, 3, -2)
		add("bySint64", snip)
	}
	if want("byFixed32") {
		m.ByFixed32, snip = fill(entries[uint32]{fmtK: ktUInt}, 5, 4294967295, 0, 2147483648, 256, 3)
		add("byFixed32", snip)
	}
	if want("byFixed64") {
		m.ByFixed64, snip = fill(entries[uint64]{fmtK: ktULong}, 5, 18446744073709551615, 0, 9223372036854775808, 4294967296, 3)
		add("byFixed64", snip)
	}
	if want("bySfixed32") {
		m.BySfixed32, snip = fill(entries[int32]{fmtK: ktInt}, 5, -1, 0, -2147483648, 2147483647, 3, 256)
		add("bySfixed32", snip)
	}
	if want("bySfixed64") {
		m.BySfixed64, snip = fill(entries[int64]{fmtK: ktLong}, 5, -1, 0, -9223372036854775808, 9223372036854775807, 3, 4294967296)
		add("bySfixed64", snip)
	}
	if want("byBool") {
		m.ByBool, snip = fill(entries[bool]{fmtK: ktBool}, true, false)
		add("byBool", snip)
	}
	if want("byString") {
		// U+FF61 vs U+1F600: UTF-16 code-unit order puts U+1F600 (D83D DE00) first,
		// UTF-8 byte order puts U+FF61 (EF BD A1) first. Deterministic Go output
		// follows UTF-8 byte order.
		m.ByString, snip = fill(entries[string]{fmtK: ktString},
			"b", "a", "", "aa", "\u00e9", "\U0001F600", "\uFF61", "\uFFFD", "B", "ab")
		add("byString", snip)
	}
	return m, lines
}

func kotlinNote(typ string, lines []string) []string {
	out := []string{typ + "("}
	for _, l := range lines {
		out = append(out, "    "+l+",")
	}
	return append(out, ")")
}

var scalarKeyNames = []string{"byInt32", "byInt64", "byUint32", "byUint64", "bySint32", "bySint64",
	"byFixed32", "byFixed64", "bySfixed32", "bySfixed64", "byBool", "byString"}

func camel(s string) string { return strings.ToUpper(s[:1]) + s[1:] }

func deterministicGoldens() []golden {
	var gs []golden
	freshSKM := func() proto.Message { return &pb.ScalarKeyMaps{} }
	for _, n := range scalarKeyNames {
		m, lines := scalarKeyMaps(n)
		gs = append(gs, golden{
			name:    "ScalarKeyMaps" + camel(n),
			comment: append([]string{"ScalarKeyMaps with only " + n + " set (entries listed in insertion order, values are v0, v1, ...):"}, kotlinNote("ScalarKeyMaps", lines)...),
			msg:     m, fresh: freshSKM,
		})
	}
	all, lines := scalarKeyMaps("")
	gs = append(gs, golden{
		name:    "ScalarKeyMapsAll",
		comment: append([]string{"ScalarKeyMaps with all twelve maps set at once:"}, kotlinNote("ScalarKeyMaps", lines)...),
		msg:     all, fresh: freshSKM,
	})

	// NestedMaps, three levels, unsorted inserts at each level.
	leafA, _ := fill(entries[int32]{fmtK: ktInt}, 9, -4, 2)
	leafB, _ := fill(entries[string]{fmtK: ktString}, "y", "x", "")
	nested := &pb.NestedMaps{
		ByName: map[string]*pb.ScalarKeyMaps{
			"zeta":  {ByInt32: leafA},
			"alpha": {ByString: leafB, ByBool: map[bool]string{true: "t", false: "f"}},
			"":      {ByUint32: map[uint32]string{4000000000: "big", 1: "one"}},
		},
		Children: map[int32]*pb.NestedMaps{
			7: {
				Children: map[int32]*pb.NestedMaps{
					-3: {ByName: map[string]*pb.ScalarKeyMaps{"deep": {BySint64: map[int64]string{-1: "m1", 0: "z", 1: "p1"}}}},
					12: {},
					0:  {List: []*pb.ScalarKeyMaps{{ByInt32: map[int32]string{2: "b", 1: "a"}}}},
				},
			},
			-1: {ByName: map[string]*pb.ScalarKeyMaps{"n": {ByInt32: map[int32]string{-1: "neg"}}}},
			3:  {},
		},
		List: []*pb.ScalarKeyMaps{
			{ByString: map[string]string{"q": "1", "p": "2"}},
			{ByInt32: map[int32]string{10: "ten", -10: "negten"}},
		},
	}
	gs = append(gs, golden{
		name: "NestedMapsThreeLevels",
		comment: []string{
			"NestedMaps, three levels. Map insertion order is irrelevant to Go (maps are unordered); the contents are:",
			"NestedMaps(",
			"    byName = mapOf(",
			"        \"zeta\" to ScalarKeyMaps(byInt32 = mapOf(9 to \"v0\", -4 to \"v1\", 2 to \"v2\")),",
			"        \"alpha\" to ScalarKeyMaps(byString = mapOf(\"y\" to \"v0\", \"x\" to \"v1\", \"\" to \"v2\"), byBool = mapOf(true to \"t\", false to \"f\")),",
			"        \"\" to ScalarKeyMaps(byUint32 = mapOf(4000000000u to \"big\", 1u to \"one\")),",
			"    ),",
			"    children = mapOf(",
			"        7 to NestedMaps(children = mapOf(",
			"            -3 to NestedMaps(byName = mapOf(\"deep\" to ScalarKeyMaps(bySint64 = mapOf(-1L to \"m1\", 0L to \"z\", 1L to \"p1\")))),",
			"            12 to NestedMaps(),",
			"            0 to NestedMaps(list = listOf(ScalarKeyMaps(byInt32 = mapOf(2 to \"b\", 1 to \"a\")))),",
			"        )),",
			"        -1 to NestedMaps(byName = mapOf(\"n\" to ScalarKeyMaps(byInt32 = mapOf(-1 to \"neg\")))),",
			"        3 to NestedMaps(),",
			"    ),",
			"    list = listOf(",
			"        ScalarKeyMaps(byString = mapOf(\"q\" to \"1\", \"p\" to \"2\")),",
			"        ScalarKeyMaps(byInt32 = mapOf(10 to \"ten\", -10 to \"negten\")),",
			"    ),",
			")",
		},
		msg: nested, fresh: func() proto.Message { return &pb.NestedMaps{} },
	})

	mvk := &pb.MapValueKinds{
		Blobs:   map[string][]byte{"z": {0xff, 0x00}, "a": {}, "m": {1, 2, 3}},
		Counts:  map[string]int64{"neg": -5, "big": 9223372036854775807, "zero": 0},
		Flavors: map[int32]pb.Flavor{7: pb.Flavor_FLAVOR_BITTER, 1: pb.Flavor_FLAVOR_SWEET, 0: pb.Flavor_FLAVOR_UNKNOWN, -2: pb.Flavor(2)},
		Pips:    map[string]*pb.Pip{"p2": {Id: 2, Label: "two"}, "p1": {Id: 1, Label: "one"}, "empty": {}},
	}
	gs = append(gs, golden{
		name: "MapValueKinds",
		comment: []string{
			"MapValueKinds with every map populated:",
			"MapValueKinds(",
			"    blobs = mapOf(\"z\" to byteArrayOf(-1, 0), \"a\" to byteArrayOf(), \"m\" to byteArrayOf(1, 2, 3)),",
			"    counts = mapOf(\"neg\" to -5L, \"big\" to Long.MAX_VALUE, \"zero\" to 0L),",
			"    flavors = mapOf(7 to Flavor.FLAVOR_BITTER, 1 to Flavor.FLAVOR_SWEET, 0 to Flavor.FLAVOR_UNKNOWN, -2 to Flavor.FLAVOR_SOUR),",
			"    pips = mapOf(\"p2\" to Pip(id = 2, label = \"two\"), \"p1\" to Pip(id = 1, label = \"one\"), \"empty\" to Pip()),",
			")",
		},
		msg: mvk, fresh: func() proto.Message { return &pb.MapValueKinds{} },
	})

	// WithUnknown: unknown fields attached in raw order 100, 2, 4.
	wu := &pb.WithUnknown{Id: 150, Scores: map[string]int32{"b": 2, "a": 1}, Name: "n"}
	var unk []byte
	unk = protowire.AppendTag(unk, 100, protowire.VarintType)
	unk = protowire.AppendVarint(unk, 7)
	unk = protowire.AppendTag(unk, 2, protowire.BytesType)
	unk = protowire.AppendString(unk, "two")
	unk = protowire.AppendTag(unk, 4, protowire.Fixed32Type)
	unk = protowire.AppendFixed32(unk, 0x01020304)
	wu.ProtoReflect().SetUnknown(unk)
	gs = append(gs, golden{
		name: "WithUnknownFields",
		comment: []string{
			"WithUnknown(id = 150, scores = mapOf(\"b\" to 2, \"a\" to 1), name = \"n\") plus unknown fields attached in this raw order:",
			"  field 100 varint 7; field 2 length-delimited \"two\"; field 4 fixed32 0x01020304 (raw unknown bytes: " + hex.EncodeToString(unk) + ").",
			"Go emits known fields in field-number order (map entries sorted), then the unknown bytes verbatim in stored order.",
		},
		msg: wu, fresh: func() proto.Message { return &pb.WithUnknown{} },
	})

	// OneofOrder: protobuf-go writes plain fields by number (3, 7, 9), then oneof "first", then
	// oneof "second", regardless of member numbers.
	freshOO := func() proto.Message { return &pb.OneofOrder{} }
	oneofCase := func(name, note string, m *pb.OneofOrder, kt string) {
		gs = append(gs, golden{
			name:    "OneofOrder" + name,
			comment: []string{"OneofOrder, " + note + ":", kt},
			msg:     m, fresh: freshOO,
		})
	}
	oneofCase("FirstASecondC", "plainHigh = 90, plainLow = \"low\", m = {\"y\": 2, \"x\": 1}, first = a(5), second = c(6)",
		&pb.OneofOrder{PlainHigh: 90, PlainLow: "low", M: map[string]int32{"y": 2, "x": 1},
			First: &pb.OneofOrder_A{A: 5}, Second: &pb.OneofOrder_C{C: 6}},
		"OneofOrder(plainHigh = 90, plainLow = \"low\", m = mapOf(\"y\" to 2, \"x\" to 1), first = OneofOrder.OneOfFirst.a(5), second = OneofOrder.OneOfSecond.c(6))")
	oneofCase("FirstBSecondD", "same plain fields, first = b(\"bee\"), second = d(Pip)",
		&pb.OneofOrder{PlainHigh: 90, PlainLow: "low", M: map[string]int32{"y": 2, "x": 1},
			First: &pb.OneofOrder_B{B: "bee"}, Second: &pb.OneofOrder_D{D: &pb.Pip{Id: 4, Label: "dee"}}},
		"OneofOrder(plainHigh = 90, plainLow = \"low\", m = mapOf(\"y\" to 2, \"x\" to 1), first = OneofOrder.OneOfFirst.b(\"bee\"), second = OneofOrder.OneOfSecond.d(Pip(id = 4, label = \"dee\")))")
	oneofCase("FirstBSecondC", "same plain fields, first = b(\"bee\"), second = c(6)",
		&pb.OneofOrder{PlainHigh: 90, PlainLow: "low", M: map[string]int32{"y": 2, "x": 1},
			First: &pb.OneofOrder_B{B: "bee"}, Second: &pb.OneofOrder_C{C: 6}},
		"OneofOrder(plainHigh = 90, plainLow = \"low\", m = mapOf(\"y\" to 2, \"x\" to 1), first = OneofOrder.OneOfFirst.b(\"bee\"), second = OneofOrder.OneOfSecond.c(6))")
	oneofCase("OnlySecondD", "same plain fields, only second = d(Pip) set",
		&pb.OneofOrder{PlainHigh: 90, PlainLow: "low", M: map[string]int32{"y": 2, "x": 1},
			Second: &pb.OneofOrder_D{D: &pb.Pip{Id: 4, Label: "dee"}}},
		"OneofOrder(plainHigh = 90, plainLow = \"low\", m = mapOf(\"y\" to 2, \"x\" to 1), second = OneofOrder.OneOfSecond.d(Pip(id = 4, label = \"dee\")))")
	oneofCase("OnlyFirstA", "only first = a(5) set, no plain fields",
		&pb.OneofOrder{First: &pb.OneofOrder_A{A: 5}},
		"OneofOrder(first = OneofOrder.OneOfFirst.a(5))")
	oneofCase("PlainOnly", "plain fields only",
		&pb.OneofOrder{PlainHigh: 90, PlainLow: "low", M: map[string]int32{"y": 2, "x": 1}},
		"OneofOrder(plainHigh = 90, plainLow = \"low\", m = mapOf(\"y\" to 2, \"x\" to 1))")

	// OneofNested: the oneof member is a message tree with maps at several levels.
	freshON := func() proto.Message { return &pb.OneofNested{} }
	innerMaps := &pb.NestedMaps{
		ByName:   map[string]*pb.ScalarKeyMaps{"zeta": {ByInt32: map[int32]string{9: "a", -4: "b"}}, "alpha": {ByString: map[string]string{"y": "1", "x": "2"}}},
		Children: map[int32]*pb.NestedMaps{7: {List: []*pb.ScalarKeyMaps{{ByInt32: map[int32]string{2: "b", 1: "a"}}}}, -1: {}},
	}
	innerMapsKt := "NestedMaps(byName = mapOf(\"zeta\" to ScalarKeyMaps(byInt32 = mapOf(9 to \"a\", -4 to \"b\")), \"alpha\" to ScalarKeyMaps(byString = mapOf(\"y\" to \"1\", \"x\" to \"2\"))), " +
		"children = mapOf(7 to NestedMaps(list = listOf(ScalarKeyMaps(byInt32 = mapOf(2 to \"b\", 1 to \"a\")))), -1 to NestedMaps()))"
	gs = append(gs, golden{
		name: "OneofNestedMaps",
		comment: []string{"OneofNested(head = 3, tail = \"t\", byId = mapOf(8 to \"b\", 2 to \"a\"), pick = OneofNested.OneOfPick.maps(" + innerMapsKt + "))"},
		msg: &pb.OneofNested{Head: 3, Tail: "t", ById: map[int32]string{8: "b", 2: "a"}, Pick: &pb.OneofNested_Maps{Maps: innerMaps}},
		fresh: freshON,
	})
	gs = append(gs, golden{
		name: "OneofNestedKinds",
		comment: []string{"OneofNested(head = 3, tail = \"t\", byId = mapOf(8 to \"b\", 2 to \"a\"), pick = OneofNested.OneOfPick.kinds(MapValueKinds(counts = mapOf(\"neg\" to -5L, \"big\" to Long.MAX_VALUE), pips = mapOf(\"p2\" to Pip(id = 2, label = \"two\"), \"p1\" to Pip(id = 1, label = \"one\")))))"},
		msg: &pb.OneofNested{Head: 3, Tail: "t", ById: map[int32]string{8: "b", 2: "a"}, Pick: &pb.OneofNested_Kinds{Kinds: &pb.MapValueKinds{
			Counts: map[string]int64{"neg": -5, "big": 9223372036854775807},
			Pips:   map[string]*pb.Pip{"p2": {Id: 2, Label: "two"}, "p1": {Id: 1, Label: "one"}}}}},
		fresh: freshON,
	})
	gs = append(gs, golden{
		name:    "OneofNestedScalar",
		comment: []string{"OneofNested(head = 3, tail = \"t\", byId = mapOf(8 to \"b\", 2 to \"a\"), pick = OneofNested.OneOfPick.n(77))"},
		msg:     &pb.OneofNested{Head: 3, Tail: "t", ById: map[int32]string{8: "b", 2: "a"}, Pick: &pb.OneofNested_N{N: 77}},
		fresh:   freshON,
	})
	return gs
}

func statusConstants() []golden {
	errInfo := func(reason string) *errdetails.ErrorInfo {
		return &errdetails.ErrorInfo{Reason: reason, Domain: "basket.example", Metadata: map[string]string{"b": "2", "a": "1"}}
	}
	pack := func(m proto.Message) *anypb.Any {
		a := &anypb.Any{}
		if err := anypb.MarshalFrom(a, m, det); err != nil {
			fatalf("%v", err)
		}
		return a
	}
	freshStatus := func() proto.Message { return &statuspb.Status{} }
	return []golden{
		{name: "StatusCodeAndMessage", comment: []string{"google.rpc.Status(code = 3, message = \"bad\")"},
			msg: &statuspb.Status{Code: 3, Message: "bad"}, fresh: freshStatus},
		{name: "StatusWithErrorInfo", comment: []string{
			"google.rpc.Status(code = 9, message = \"owner mismatch\", details = [Any(ErrorInfo)]) where the ErrorInfo is",
			"ErrorInfo(reason = \"OWNER_MISMATCH\", domain = \"basket.example\", metadata = {\"b\": \"2\", \"a\": \"1\"}), packed with a deterministic Any."},
			msg:   &statuspb.Status{Code: 9, Message: "owner mismatch", Details: []*anypb.Any{pack(errInfo("OWNER_MISMATCH"))}},
			fresh: freshStatus},
		{name: "ErrorInfoAlone", comment: []string{
			"ErrorInfo(reason = \"OWNER_MISMATCH\", domain = \"basket.example\", metadata = {\"b\": \"2\", \"a\": \"1\"}) -- the Any payload above"},
			msg: errInfo("OWNER_MISMATCH"), fresh: func() proto.Message { return &errdetails.ErrorInfo{} }},
		{name: "StatusWithTwoErrorInfos", comment: []string{
			"google.rpc.Status(code = 9, message = \"owner mismatch\") with two Any details: the OWNER_MISMATCH ErrorInfo above, then",
			"the same ErrorInfo shape with reason = \"SECOND\"."},
			msg: &statuspb.Status{Code: 9, Message: "owner mismatch",
				Details: []*anypb.Any{pack(errInfo("OWNER_MISMATCH")), pack(errInfo("SECOND"))}},
			fresh: freshStatus},
		{name: "StatusUnicodeMessage", comment: []string{"google.rpc.Status(code = 2, message = \"h\\u00E9llo \\u2713\")"},
			msg: &statuspb.Status{Code: 2, Message: "h\u00e9llo \u2713"}, fresh: freshStatus},
	}
}

// --- output -----------------------------------------------------------------

func goProtobufVersion() string {
	if bi, ok := debug.ReadBuildInfo(); ok {
		for _, d := range bi.Deps {
			if d.Path == "google.golang.org/protobuf" {
				return d.Version
			}
		}
	}
	return "unknown"
}

func header(version string, subject string, pkg string, obj string) string {
	return fmt.Sprintf(`package %s

// GENERATED by tools/go-goldens -- do not edit by hand.
//
// Produced by Go's google.golang.org/protobuf (version %s) serializing %s
// with proto.MarshalOptions{Deterministic: true}, NOT with ktbuf. These constants are
// therefore a statement about what a reference protobuf peer emits.
//
// Regenerate with: tools/go-goldens/generate.sh
object %s {
`, pkg, version, subject, obj)
}

func render(head string, items []constant) string {
	var b strings.Builder
	b.WriteString(head)
	for _, c := range items {
		for _, l := range c.comment {
			b.WriteString("    // " + l + "\n")
		}
		fmt.Fprintf(&b, "    const val %s = %q\n", c.name, c.value)
	}
	b.WriteString("}\n")
	return b.String()
}

// finalize marshals, self-checks and converts goldens to constants.
func finalize(gs []golden) []constant {
	var out []constant
	for _, g := range gs {
		b := must(det.Marshal(g.msg))
		// Self-check: the reference runtime must parse its own output back to an
		// equal message (unknown fields included), and re-marshal identically.
		back := g.fresh()
		if err := proto.Unmarshal(b, back); err != nil {
			fatalf("%s: unmarshal: %v", g.name, err)
		}
		if !proto.Equal(g.msg, back) {
			fatalf("%s: round trip not equal", g.name)
		}
		if b2 := must(det.Marshal(back)); hex.EncodeToString(b2) != hex.EncodeToString(b) {
			fatalf("%s: re-marshal differs", g.name)
		}
		out = append(out, constant{g.name, g.comment, hex.EncodeToString(b)})
	}
	return out
}

func write(path, content string) {
	if err := os.MkdirAll(filepath.Dir(path), 0o755); err != nil {
		fatalf("%v", err)
	}
	if err := os.WriteFile(path, []byte(content), 0o644); err != nil {
		fatalf("%v", err)
	}
	fmt.Println("wrote", path)
}

func main() {
	root := flag.String("root", ".", "ktbuf repository root")
	flag.Parse()
	ver := goProtobufVersion()

	write(filepath.Join(*root, "conformance/src/commonTest/kotlin/com/latenighthack/ktbuf/conformance/DeterministicGoldens.kt"),
		render(header(ver, "conformance/src/commonMain/proto/deterministic.proto fixtures", "com.latenighthack.ktbuf.conformance", "DeterministicGoldens"),
			finalize(deterministicGoldens())))

	sg := statusConstants()
	items := finalize(sg)
	// Base64 forms of the ErrorInfo-carrying Status, as in grpc-status-details-bin.
	var statusBytes []byte
	for _, g := range sg {
		if g.name == "StatusWithErrorInfo" {
			statusBytes = must(det.Marshal(g.msg))
		}
	}
	typeURL := "type.googleapis.com/" + string((&errdetails.ErrorInfo{}).ProtoReflect().Descriptor().FullName())
	items = append(items,
		constant{"StatusWithErrorInfoBase64Unpadded", []string{"StatusWithErrorInfo bytes, base64.RawStdEncoding (grpc-status-details-bin as commonly sent; no '=' padding)"},
			base64.RawStdEncoding.EncodeToString(statusBytes)},
		constant{"StatusWithErrorInfoBase64Padded", []string{"StatusWithErrorInfo bytes, base64.StdEncoding (padded)"},
			base64.StdEncoding.EncodeToString(statusBytes)},
		constant{"ErrorInfoTypeUrl", []string{"Any.type_url for google.rpc.ErrorInfo"}, typeURL},
	)
	write(filepath.Join(*root, "library/src/commonTest/kotlin/com/latenighthack/ktbuf/StatusGoldens.kt"),
		render(header(ver, "google.rpc.Status / ErrorInfo fixtures (genproto)", "com.latenighthack.ktbuf", "StatusGoldens"), items))
}
