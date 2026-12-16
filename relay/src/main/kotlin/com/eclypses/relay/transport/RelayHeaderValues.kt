package com.eclypses.relay.transport

import okhttp3.Headers

/**
 * Repeated header values inside the library's single-valued header maps.
 *
 * The maps that cross the transport and streaming layers hold one string per name, but HTTP
 * and the frame (section 8.2: a repeated header travels as an array) both repeat headers, and
 * `Set-Cookie` cannot be joined into one value at all. Joining with ", " lost that, and taking
 * one value lost the rest.
 *
 * Repeats are joined with a newline here instead. Neither HTTP nor the frame allows a newline
 * inside a header value, so the join is lossless, and every edge that hands headers onward --
 * an OkHttp request or response, a listener's list -- splits them back.
 */
internal object RelayHeaderValues {

    private const val SEPARATOR = "\n"

    fun join(values: List<String>): String = values.joinToString(SEPARATOR)

    fun split(value: String): List<String> = value.split(SEPARATOR)

    /** The first of possibly repeated values, for headers that only mean one thing. */
    fun first(value: String): String = value.substringBefore(SEPARATOR)

    /** RFC 9110's comma join, for a surface that can only show one string per name. */
    fun joinedForDisplay(value: String): String = value.replace(SEPARATOR, ", ")

    /** Every name of [headers] with all of its values. */
    fun of(headers: Headers): Map<String, String> {
        val out = linkedMapOf<String, String>()
        for (name in headers.names()) {
            val values = headers.values(name)
            if (values.isNotEmpty()) out[name] = join(values)
        }
        return out
    }

    /** Adds each value of [headers] as its own header line. */
    fun addTo(builder: okhttp3.Request.Builder, headers: Map<String, String>) {
        headers.forEach { (name, value) -> split(value).forEach { builder.addHeader(name, it) } }
    }

    fun addTo(builder: Headers.Builder, headers: Map<String, String>) {
        headers.forEach { (name, value) -> split(value).forEach { builder.add(name, it) } }
    }
}
