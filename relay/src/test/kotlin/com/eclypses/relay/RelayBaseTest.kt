package com.eclypses.relay

import kotlin.test.Test
import kotlin.test.assertEquals

class RelayBaseTest {

    @Test
    fun everySpellingOfAPrefixNamesTheSameRelay() {
        // Two spellings of one mount must not key two sessions, each with its own client id
        // and pairs, against the same relay.
        for (prefix in listOf("relay", "/relay", "relay/", "/relay/", " /relay/ ")) {
            assertEquals("https://api.example.com/relay", RelayBase.of("https://api.example.com/x?y=1", prefix))
        }
    }

    @Test
    fun noPrefixIsTheOriginRoot() {
        for (prefix in listOf(null, "", "/", "  ")) {
            assertEquals("https://api.example.com", RelayBase.of("https://api.example.com/x", prefix))
        }
    }

    @Test
    fun aMultiSegmentPrefixKeepsItsInnerSlashes() {
        assertEquals("https://h.example/edge/v1", RelayBase.of("https://h.example/", "/edge/v1/"))
    }

    @Test
    fun theOriginKeepsOnlyANonDefaultPort() {
        assertEquals("https://h.example", RelayBase.originOf("https://h.example:443/a"))
        assertEquals("http://h.example", RelayBase.originOf("http://h.example:80/a"))
        assertEquals("https://h.example:8443", RelayBase.originOf("https://h.example:8443/a"))
    }
}
