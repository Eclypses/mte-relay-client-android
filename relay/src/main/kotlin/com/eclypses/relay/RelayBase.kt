package com.eclypses.relay

import java.net.URI

/**
 * Where a relay lives: the origin of the request, plus the path the relay is mounted under when
 * a reverse proxy serves it below the root.
 *
 * `pathnamePrefix` has meant this since the 4.x libraries on both platforms: a relay that a proxy
 * publishes at `https://api.example.com/relay` takes its framed `POST` at `/relay/` and its
 * control plane at `/relay/api/mte-relay`, `/relay/api/mte-pair` and `/relay/api/mte-keepalive`,
 * and the prefix travels in the clear because the proxy has to route on it. The request's own
 * path is what gets encrypted, unchanged. Earlier 5.x Android releases put the prefix inside the
 * encrypted path instead and sent everything to the origin root, which iOS never did.
 *
 * The result is also the session key, so one origin can carry relays under two prefixes, each
 * with its own client id and pairs, as on iOS.
 */
object RelayBase {

    /** `relay`, `/relay`, `relay/` and `/relay/` all mean `/relay`; blank means no prefix. */
    @JvmStatic
    fun normalizePrefix(pathnamePrefix: String?): String {
        val trimmed = pathnamePrefix?.trim()?.trim('/') ?: return ""
        return if (trimmed.isEmpty()) "" else "/$trimmed"
    }

    /** [origin] (scheme, host and a non-default port, no trailing slash) under [pathnamePrefix]. */
    @JvmStatic
    fun under(origin: String, pathnamePrefix: String?): String =
        origin.trimEnd('/') + normalizePrefix(pathnamePrefix)

    /** The relay base for a request to [url] whose relay is mounted at [pathnamePrefix]. */
    @JvmStatic
    fun of(url: String, pathnamePrefix: String?): String = under(originOf(url), pathnamePrefix)

    /** Scheme, host and a non-default port of [url]; the path and query are dropped. */
    @JvmStatic
    fun originOf(url: String): String {
        val uri = URI(url)
        val scheme = uri.scheme ?: "https"
        val host = requireNotNull(uri.host) { "no host in $url" }
        val defaultPort = if (scheme == "https") 443 else 80
        return if (uri.port == -1 || uri.port == defaultPort) {
            "$scheme://$host"
        } else {
            "$scheme://$host:${uri.port}"
        }
    }
}
