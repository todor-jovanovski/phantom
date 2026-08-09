package dev.phantom.profile

// `pointer` is the path to the offending value, e.g. `services[0].characteristics[1].properties[2]`.
data class ProfileIssue(val pointer: String, val message: String) {
    override fun toString(): String = if (pointer.isEmpty()) message else "$pointer: $message"
}

sealed interface ParseResult {
    data class Valid(val profile: Profile, val warnings: List<ProfileIssue>) : ParseResult
    data class Invalid(val errors: List<ProfileIssue>) : ParseResult
}
