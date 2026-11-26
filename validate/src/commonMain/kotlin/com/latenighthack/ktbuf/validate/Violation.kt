package com.latenighthack.ktbuf.validate

/**
 * One failed buf.validate rule.
 *
 * [fieldPath] and [ruleId] follow protovalidate: the path uses proto field names
 * (`items[2].owner_id`, `labels["k"]`) and [ruleId] is the rule's id (`string.min_len`).
 */
data class Violation(val fieldPath: String, val ruleId: String, val message: String)

/** Thrown by generated `validateOrThrow()` when a message breaks one or more rules. */
class ProtoValidationException(
    val messageName: String,
    val violations: List<Violation>
) : IllegalArgumentException(
    messageName + " failed validation: " + violations.joinToString("; ") { v ->
        (if (v.fieldPath.isEmpty()) "" else v.fieldPath + ": ") + v.message + " [" + v.ruleId + "]"
    }
)
