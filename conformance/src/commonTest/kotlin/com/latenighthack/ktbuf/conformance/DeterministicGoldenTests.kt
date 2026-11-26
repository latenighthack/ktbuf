package com.latenighthack.ktbuf.conformance

import com.latenighthack.ktbuf.conformance.v1.*
import kotlin.test.*

/** Checks ktbuf's deterministic encoding against bytes produced by Go (see [DeterministicGoldens]). */
class DeterministicGoldenTests {
    private fun hex(bytes: ByteArray) = bytes.joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }
    private fun unhex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    /** Builds a map in the listed order, or in reversed insertion order. */
    private fun <K, V> m(rev: Boolean, vararg p: Pair<K, V>): Map<K, V> {
        val list = if (rev) p.toList().reversed() else p.toList()
        return LinkedHashMap<K, V>().also { r -> list.forEach { r[it.first] = it.second } }
    }

    private fun scalar(rev: Boolean, which: String): ScalarKeyMaps = when (which) {
        "int32" -> ScalarKeyMaps(byInt32 = int32(rev))
        "int64" -> ScalarKeyMaps(byInt64 = int64(rev))
        "uint32" -> ScalarKeyMaps(byUint32 = uint32(rev))
        "uint64" -> ScalarKeyMaps(byUint64 = uint64(rev))
        "sint32" -> ScalarKeyMaps(bySint32 = sint32(rev))
        "sint64" -> ScalarKeyMaps(bySint64 = sint64(rev))
        "fixed32" -> ScalarKeyMaps(byFixed32 = fixed32(rev))
        "fixed64" -> ScalarKeyMaps(byFixed64 = fixed64(rev))
        "sfixed32" -> ScalarKeyMaps(bySfixed32 = sfixed32(rev))
        "sfixed64" -> ScalarKeyMaps(bySfixed64 = sfixed64(rev))
        "bool" -> ScalarKeyMaps(byBool = bool(rev))
        "string" -> ScalarKeyMaps(byString = string(rev))
        else -> error(which)
    }

    private fun int32(r: Boolean) = m(r, 5 to "v0", -1 to "v1", 0 to "v2", Int.MIN_VALUE to "v3", Int.MAX_VALUE to "v4", 3 to "v5")
    private fun int64(r: Boolean) = m(r, 5L to "v0", -1L to "v1", 0L to "v2", Long.MIN_VALUE to "v3", Long.MAX_VALUE to "v4", 3L to "v5", 4294967296L to "v6")
    private fun uint32(r: Boolean) = m(r, 5u to "v0", 4294967295u to "v1", 0u to "v2", 2147483648u to "v3", 2147483647u to "v4", 3u to "v5")
    private fun uint64(r: Boolean) = m(r, 5uL to "v0", 18446744073709551615uL to "v1", 0uL to "v2", 9223372036854775808uL to "v3", 9223372036854775807uL to "v4", 3uL to "v5")
    private fun sint32(r: Boolean) = m(r, 5 to "v0", -1 to "v1", 0 to "v2", Int.MIN_VALUE to "v3", Int.MAX_VALUE to "v4", 3 to "v5", -2 to "v6")
    private fun sint64(r: Boolean) = m(r, 5L to "v0", -1L to "v1", 0L to "v2", Long.MIN_VALUE to "v3", Long.MAX_VALUE to "v4", 3L to "v5", -2L to "v6")
    private fun fixed32(r: Boolean) = m(r, 5u to "v0", 4294967295u to "v1", 0u to "v2", 2147483648u to "v3", 256u to "v4", 3u to "v5")
    private fun fixed64(r: Boolean) = m(r, 5uL to "v0", 18446744073709551615uL to "v1", 0uL to "v2", 9223372036854775808uL to "v3", 4294967296uL to "v4", 3uL to "v5")
    private fun sfixed32(r: Boolean) = m(r, 5 to "v0", -1 to "v1", 0 to "v2", Int.MIN_VALUE to "v3", Int.MAX_VALUE to "v4", 3 to "v5", 256 to "v6")
    private fun sfixed64(r: Boolean) = m(r, 5L to "v0", -1L to "v1", 0L to "v2", Long.MIN_VALUE to "v3", Long.MAX_VALUE to "v4", 3L to "v5", 4294967296L to "v6")
    private fun bool(r: Boolean) = m(r, true to "v0", false to "v1")
    private fun string(r: Boolean) = m(r, "b" to "v0", "a" to "v1", "" to "v2", "aa" to "v3", "é" to "v4", "😀" to "v5", "｡" to "v6", "�" to "v7", "B" to "v8", "ab" to "v9")

    private fun all(r: Boolean) = ScalarKeyMaps(
        byInt32 = int32(r), byInt64 = int64(r), byUint32 = uint32(r), byUint64 = uint64(r), bySint32 = sint32(r), bySint64 = sint64(r),
        byFixed32 = fixed32(r), byFixed64 = fixed64(r), bySfixed32 = sfixed32(r), bySfixed64 = sfixed64(r), byBool = bool(r), byString = string(r),
    )

    private fun nested(r: Boolean) = NestedMaps(
        byName = m(r,
            "zeta" to ScalarKeyMaps(byInt32 = m(r, 9 to "v0", -4 to "v1", 2 to "v2")),
            "alpha" to ScalarKeyMaps(byString = m(r, "y" to "v0", "x" to "v1", "" to "v2"), byBool = m(r, true to "t", false to "f")),
            "" to ScalarKeyMaps(byUint32 = m(r, 4000000000u to "big", 1u to "one")),
        ),
        children = m(r,
            7 to NestedMaps(children = m(r,
                -3 to NestedMaps(byName = m(r, "deep" to ScalarKeyMaps(bySint64 = m(r, -1L to "m1", 0L to "z", 1L to "p1")))),
                12 to NestedMaps(),
                0 to NestedMaps(list = listOf(ScalarKeyMaps(byInt32 = m(r, 2 to "b", 1 to "a")))),
            )),
            -1 to NestedMaps(byName = m(r, "n" to ScalarKeyMaps(byInt32 = m(r, -1 to "neg")))),
            3 to NestedMaps(),
        ),
        list = listOf(
            ScalarKeyMaps(byString = m(r, "q" to "1", "p" to "2")),
            ScalarKeyMaps(byInt32 = m(r, 10 to "ten", -10 to "negten")),
        ),
    )

    private fun kinds(r: Boolean) = MapValueKinds(
        blobs = m(r, "z" to byteArrayOf(-1, 0), "a" to byteArrayOf(), "m" to byteArrayOf(1, 2, 3)),
        counts = m(r, "neg" to -5L, "big" to Long.MAX_VALUE, "zero" to 0L),
        flavors = m(r, 7 to Flavor.FLAVOR_BITTER, 1 to Flavor.FLAVOR_SWEET, 0 to Flavor.FLAVOR_UNKNOWN, -2 to Flavor.FLAVOR_SOUR),
        pips = m(r, "p2" to Pip(id = 2, label = "two"), "p1" to Pip(id = 1, label = "one"), "empty" to Pip()),
    )

    private val unknownRaw = unhex("a00607120374776f2504030201")
    private fun withUnknown(r: Boolean) = WithUnknown(id = 150, scores = m(r, "b" to 2, "a" to 1), name = "n", unknownFields = unknownRaw)

    private fun oneofOrder(r: Boolean, first: OneofOrder.OneOfFirst? = null, second: OneofOrder.OneOfSecond? = null,
        plain: Boolean = true) = if (plain) OneofOrder(plainHigh = 90, first = first, plainLow = "low", second = second, m = m(r, "y" to 2, "x" to 1))
        else OneofOrder(first = first, second = second)

    private fun oneofNested(r: Boolean, pick: OneofNested.OneOfPick) = OneofNested(pick = pick, tail = "t", byId = m(r, 8 to "b", 2 to "a"), head = 3)

    private fun innerMaps(r: Boolean) = NestedMaps(
        byName = m(r,
            "zeta" to ScalarKeyMaps(byInt32 = m(r, 9 to "a", -4 to "b")),
            "alpha" to ScalarKeyMaps(byString = m(r, "y" to "1", "x" to "2")),
        ),
        children = m(r, 7 to NestedMaps(list = listOf(ScalarKeyMaps(byInt32 = m(r, 2 to "b", 1 to "a")))), -1 to NestedMaps()),
    )

    private fun oneofOrderCase(name: String, golden: String, build: (Boolean) -> OneofOrder) =
        case(name, golden, build, { it.toByteArray() }, { it.toDeterministicByteArray() }, { OneofOrder.fromByteArray(it) })

    private fun oneofNestedCase(name: String, golden: String, pick: (Boolean) -> OneofNested.OneOfPick) =
        case(name, golden, { oneofNested(it, pick(it)) }, { it.toByteArray() }, { it.toDeterministicByteArray() }, { OneofNested.fromByteArray(it) })

    private class Case(
        val name: String, val golden: String, val build: (Boolean) -> Any,
        val encode: (Any) -> ByteArray, val deterministic: (Any) -> ByteArray, val decode: (ByteArray) -> Any,
    )

    private inline fun <reified T : Any> case(name: String, golden: String, noinline build: (Boolean) -> T,
        noinline encode: (T) -> ByteArray, noinline det: (T) -> ByteArray, noinline decode: (ByteArray) -> T) =
        Case(name, golden, build, { encode(it as T) }, { det(it as T) }, decode)

    private fun scalarCase(name: String, golden: String, which: String) = case(name, golden, { scalar(it, which) },
        { it.toByteArray() }, { it.toDeterministicByteArray() }, { ScalarKeyMaps.fromByteArray(it) })

    private val cases = listOf(
        scalarCase("Int32", DeterministicGoldens.ScalarKeyMapsByInt32, "int32"),
        scalarCase("Int64", DeterministicGoldens.ScalarKeyMapsByInt64, "int64"),
        scalarCase("Uint32", DeterministicGoldens.ScalarKeyMapsByUint32, "uint32"),
        scalarCase("Uint64", DeterministicGoldens.ScalarKeyMapsByUint64, "uint64"),
        scalarCase("Sint32", DeterministicGoldens.ScalarKeyMapsBySint32, "sint32"),
        scalarCase("Sint64", DeterministicGoldens.ScalarKeyMapsBySint64, "sint64"),
        scalarCase("Fixed32", DeterministicGoldens.ScalarKeyMapsByFixed32, "fixed32"),
        scalarCase("Fixed64", DeterministicGoldens.ScalarKeyMapsByFixed64, "fixed64"),
        scalarCase("Sfixed32", DeterministicGoldens.ScalarKeyMapsBySfixed32, "sfixed32"),
        scalarCase("Sfixed64", DeterministicGoldens.ScalarKeyMapsBySfixed64, "sfixed64"),
        scalarCase("Bool", DeterministicGoldens.ScalarKeyMapsByBool, "bool"),
        scalarCase("String", DeterministicGoldens.ScalarKeyMapsByString, "string"),
        case("All", DeterministicGoldens.ScalarKeyMapsAll, ::all, { it.toByteArray() }, { it.toDeterministicByteArray() }, { ScalarKeyMaps.fromByteArray(it) }),
        case("Nested", DeterministicGoldens.NestedMapsThreeLevels, ::nested, { it.toByteArray() }, { it.toDeterministicByteArray() }, { NestedMaps.fromByteArray(it) }),
        case("ValueKinds", DeterministicGoldens.MapValueKinds, ::kinds, { it.toByteArray() }, { it.toDeterministicByteArray() }, { MapValueKinds.fromByteArray(it) }),
        case("WithUnknown", DeterministicGoldens.WithUnknownFields, ::withUnknown, { it.toByteArray() }, { it.toDeterministicByteArray() }, { WithUnknown.fromByteArray(it) }),
    )

    private val oneofCases = listOf(
        oneofOrderCase("OrderFirstASecondC", DeterministicGoldens.OneofOrderFirstASecondC) { oneofOrder(it, OneofOrder.OneOfFirst.a(5), OneofOrder.OneOfSecond.c(6)) },
        oneofOrderCase("OrderFirstBSecondD", DeterministicGoldens.OneofOrderFirstBSecondD) { oneofOrder(it, OneofOrder.OneOfFirst.b("bee"), OneofOrder.OneOfSecond.d(Pip(id = 4, label = "dee"))) },
        oneofOrderCase("OrderFirstBSecondC", DeterministicGoldens.OneofOrderFirstBSecondC) { oneofOrder(it, OneofOrder.OneOfFirst.b("bee"), OneofOrder.OneOfSecond.c(6)) },
        oneofOrderCase("OrderOnlySecondD", DeterministicGoldens.OneofOrderOnlySecondD) { oneofOrder(it, second = OneofOrder.OneOfSecond.d(Pip(id = 4, label = "dee"))) },
        oneofOrderCase("OrderOnlyFirstA", DeterministicGoldens.OneofOrderOnlyFirstA) { oneofOrder(it, first = OneofOrder.OneOfFirst.a(5), plain = false) },
        oneofOrderCase("OrderPlainOnly", DeterministicGoldens.OneofOrderPlainOnly) { oneofOrder(it) },
        oneofNestedCase("NestedMaps", DeterministicGoldens.OneofNestedMaps) { OneofNested.OneOfPick.maps(innerMaps(it)) },
        oneofNestedCase("NestedKinds", DeterministicGoldens.OneofNestedKinds) {
            OneofNested.OneOfPick.kinds(MapValueKinds(
                counts = m(it, "neg" to -5L, "big" to Long.MAX_VALUE),
                pips = m(it, "p2" to Pip(id = 2, label = "two"), "p1" to Pip(id = 1, label = "one")),
            ))
        },
        oneofNestedCase("NestedScalar", DeterministicGoldens.OneofNestedScalar) { OneofNested.OneOfPick.n(77) },
    )

    @Test fun oneofDeterministicEncodingMatchesGoFieldOrder() {
        for (c in oneofCases) assertEquals(c.golden, hex(c.deterministic(c.build(false))), c.name)
    }

    @Test fun oneofDeterministicEncodingIgnoresMapInsertionOrder() {
        for (c in oneofCases) assertEquals(c.golden, hex(c.deterministic(c.build(true))), "${c.name} reversed")
    }

    @Test fun oneofDecodeThenDeterministicReencodeReproducesGolden() {
        for (c in oneofCases) assertEquals(c.golden, hex(c.deterministic(c.decode(unhex(c.golden)))), c.name)
    }

    @Test fun oneofDefaultEncodingIsUnchangedAndDecodesToTheSameValue() {
        for (c in oneofCases) {
            val value = c.build(false)
            assertEquals(value, c.decode(c.encode(value)), c.name)
            assertEquals(value, c.decode(unhex(c.golden)), c.name)
        }
    }

    @Test fun oneofDefaultEncodingStillWritesOneofsFirst() {
        // ktbuf's non-deterministic order is intentionally unchanged: oneofs, then plain fields in declaration order.
        assertEquals("0805" + "1006" + "485a" + "1a036c6f77" + "3a050a01791002" + "3a050a01781001",
            hex(oneofOrder(false, OneofOrder.OneOfFirst.a(5), OneofOrder.OneOfSecond.c(6)).toByteArray()))
    }

    @Test fun deterministicEncodingMatchesGo() {
        for (c in cases) assertEquals(c.golden, hex(c.deterministic(c.build(false))), c.name)
    }

    @Test fun reversedInsertionOrderGivesSameBytes() {
        for (c in cases) assertEquals(c.golden, hex(c.deterministic(c.build(true))), "${c.name} reversed")
    }

    @Test fun decodeThenDeterministicReencodeReproducesGolden() {
        for (c in cases) assertEquals(c.golden, hex(c.deterministic(c.decode(unhex(c.golden)))), c.name)
    }

    @Test fun decodeThenDefaultReencodeReproducesGolden() {
        for (c in cases) assertEquals(c.golden, hex(c.encode(c.decode(unhex(c.golden)))), c.name)
    }

    @Test fun unknownFieldsKeepStoredOrderAfterKnownFields() {
        val decoded = WithUnknown.fromByteArray(unhex(DeterministicGoldens.WithUnknownFields))
        assertContentEquals(unknownRaw, decoded.unknownFields)
        assertTrue(hex(decoded.toDeterministicByteArray()).endsWith(hex(unknownRaw)))
    }
}
