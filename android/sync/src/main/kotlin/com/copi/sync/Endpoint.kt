package com.copi.sync

/**
 * Where the copi server lives: [host] (a name, an IPv4 address or an IPv6 address without brackets) and
 * [port]. Built by [parse] from what the user typed; nothing here resolves or contacts the host.
 */
public data class Endpoint(val host: String, val port: Int) {
    /** `host:port`, with brackets around an IPv6 address, e.g. `100.64.0.1:9527` or `[fd7a::1]:9527`. */
    public val display: String get() = if (host.contains(':')) "[$host]:$port" else "$host:$port"

    public companion object {
        /** Port the copi server listens on by default. */
        public const val DEFAULT_PORT: Int = 9527

        private const val MAX_HOST_LENGTH = 253
        private const val MAX_LABEL_LENGTH = 63
        private const val MAX_PORT = 65_535
        private const val MAX_PORT_DIGITS = 9 // keeps toInt() from overflowing; anything longer is out of range anyway
        private const val IPV6_GROUPS = 8
        private const val IPV4_PARTS = 4

        /**
         * Parses `host`, `host:port`, `a.b.c.d[:port]`, `[v6]` or `[v6]:port`. Surrounding whitespace is
         * trimmed, the port defaults to [DEFAULT_PORT]. A bare IPv6 address (more than one colon, no
         * brackets) is rejected because the port would be ambiguous. Host names are checked for shape only
         * (letters, digits, `-`, `_`, dots), IPv4 and IPv6 literals are fully validated.
         */
        public fun parse(input: String): EndpointResult {
            val text = input.trim()
            if (text.isEmpty()) return EndpointResult.Invalid(EndpointError.EMPTY)
            if (text.any { it.isWhitespace() }) return EndpointResult.Invalid(EndpointError.CONTAINS_WHITESPACE)

            val host: String
            val portText: String?
            if (text.startsWith('[')) {
                val close = text.indexOf(']')
                if (close < 0) return invalid(EndpointError.INVALID_HOST)
                host = text.substring(1, close)
                if (host.isEmpty()) return invalid(EndpointError.MISSING_HOST)
                if (!isIpv6(host)) return invalid(EndpointError.INVALID_HOST)
                val rest = text.substring(close + 1)
                portText = when {
                    rest.isEmpty() -> null
                    rest.startsWith(':') -> rest.substring(1)
                    else -> return invalid(EndpointError.INVALID_HOST)
                }
            } else {
                val colons = text.count { it == ':' }
                if (colons > 1) {
                    val looksIpv6 = text.all { it == ':' || it == '.' || it.isAsciiHexDigit() }
                    return invalid(if (looksIpv6) EndpointError.IPV6_NEEDS_BRACKETS else EndpointError.INVALID_HOST)
                }
                if (colons == 1) {
                    host = text.substringBefore(':')
                    portText = text.substringAfter(':')
                } else {
                    host = text
                    portText = null
                }
                if (host.isEmpty()) return invalid(EndpointError.MISSING_HOST)
                if (!isIpv4(host) && !isHostName(host)) return invalid(EndpointError.INVALID_HOST)
            }

            val port = if (portText == null) DEFAULT_PORT else when (val parsed = parsePort(portText)) {
                is PortResult.Ok -> parsed.port
                is PortResult.Bad -> return invalid(parsed.error)
            }
            return EndpointResult.Valid(Endpoint(host, port))
        }

        private fun invalid(error: EndpointError) = EndpointResult.Invalid(error)

        private sealed interface PortResult {
            class Ok(val port: Int) : PortResult
            class Bad(val error: EndpointError) : PortResult
        }

        private fun parsePort(text: String): PortResult {
            if (text.isEmpty() || !text.all { it in '0'..'9' }) return PortResult.Bad(EndpointError.INVALID_PORT)
            val significant = text.trimStart('0')
            if (significant.length > MAX_PORT_DIGITS) return PortResult.Bad(EndpointError.PORT_OUT_OF_RANGE)
            val value = if (significant.isEmpty()) 0 else significant.toInt()
            return if (value in 1..MAX_PORT) PortResult.Ok(value) else PortResult.Bad(EndpointError.PORT_OUT_OF_RANGE)
        }

        private fun Char.isAsciiHexDigit() = this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

        private fun isIpv4(text: String): Boolean {
            val parts = text.split('.')
            if (parts.size != IPV4_PARTS) return false
            return parts.all { part -> part.length in 1..3 && part.all { it in '0'..'9' } && part.toInt() <= 255 }
        }

        /** A DNS-ish name: dot separated labels of letters, digits, `-` and `_`. All-digit names are not names. */
        private fun isHostName(text: String): Boolean {
            if (text.length > MAX_HOST_LENGTH) return false
            if (text.all { it in '0'..'9' || it == '.' }) return false // a malformed IPv4 address or a lone number
            return text.split('.').all { label ->
                label.length in 1..MAX_LABEL_LENGTH &&
                    !label.startsWith('-') && !label.endsWith('-') &&
                    label.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' || it == '_' }
            }
        }

        /** Full IPv6 text form without zone id: eight groups, one `::` allowed, optional trailing IPv4. */
        private fun isIpv6(text: String): Boolean {
            if (!text.contains(':') || text.contains(":::")) return false
            val halves = text.split("::")
            if (halves.size > 2) return false
            val hasGap = halves.size == 2
            var groups = 0
            for ((index, half) in halves.withIndex()) {
                if (half.isEmpty()) continue
                val parts = half.split(':')
                val isLastHalf = index == halves.lastIndex
                for ((i, part) in parts.withIndex()) {
                    if (part.isEmpty()) return false
                    if (isLastHalf && i == parts.lastIndex && part.contains('.')) {
                        if (!isIpv4(part)) return false
                        groups += 2
                    } else {
                        if (part.length > 4 || !part.all { it.isAsciiHexDigit() }) return false
                        groups += 1
                    }
                }
            }
            return if (hasGap) groups <= IPV6_GROUPS - 1 else groups == IPV6_GROUPS
        }
    }
}

/** Outcome of [Endpoint.parse]. */
public sealed interface EndpointResult {
    public data class Valid(val endpoint: Endpoint) : EndpointResult

    public data class Invalid(val error: EndpointError) : EndpointResult
}

/** Why [Endpoint.parse] rejected its input. The input is deliberately not echoed back. */
public enum class EndpointError {
    EMPTY,
    CONTAINS_WHITESPACE,
    MISSING_HOST,
    INVALID_HOST,
    IPV6_NEEDS_BRACKETS,
    INVALID_PORT,
    PORT_OUT_OF_RANGE,
}
