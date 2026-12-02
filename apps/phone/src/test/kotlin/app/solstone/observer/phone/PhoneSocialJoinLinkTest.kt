// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull

class PhoneSocialJoinLinkTest {
    private val plcRef = "at:space/did:plc:ewvi7nxzyoun6zhxrhs64oiz/app.solstone.memory.shared/3lbq2zvzm6c2a"
    private val webRef = "at:space/did:web:spaces.example.test/app.solstone.memory.shared/3lbq2zvzm6c2a"
    private val webPortRef = "at:space/did:web:localhost%3A8080/app.solstone.memory.shared/key.with~all:of_-it"

    // What the join page sends: the ref through encodeURIComponent.
    private fun component(ref: String) = ref.replace("%", "%25").replace(":", "%3A").replace("/", "%2F")

    private fun link(query: String) = "solstone://social/join?$query"

    @Test
    fun aValidRefOpensTheJournalsJoinPathWithTheRefEncodedOnce() {
        listOf(plcRef, webRef, webPortRef).forEach { ref ->
            val result = assertIs<PhoneJournalLink.Open>(phoneJournalLink(link("space=" + component(ref))))
            assertEquals("/app/experiences/?join=" + component(ref), result.path)
            assertFalse(result.toString().contains(result.path))
            assertEquals(result.path, validSocialJoinPath(result.path))
        }
    }

    @Test
    fun percentEncodingVariantsOfOneRefOpenTheSamePath() {
        val expected = "/app/experiences/?join=" + component(plcRef)
        listOf(
            component(plcRef),
            component(plcRef).replace("%3A", "%3a").replace("%2F", "%2f"),
            plcRef,
            plcRef.replace("at:space/", "at%3Aspace/"),
            component(plcRef).replace("ewvi", "%65wvi"),
        ).forEach { value ->
            val result = assertIs<PhoneJournalLink.Open>(phoneJournalLink(link("space=$value")))
            assertEquals(expected, result.path)
        }
    }

    @Test
    fun schemeAndAuthorityAreCaseInsensitive() {
        listOf("SOLSTONE://SOCIAL/join", "Solstone://Social/join").forEach { prefix ->
            val result = assertIs<PhoneJournalLink.Open>(phoneJournalLink("$prefix?space=" + component(plcRef)))
            assertEquals("/app/experiences/?join=" + component(plcRef), result.path)
        }
    }

    @Test
    fun anythingElseUnderSocialIsInvalid() {
        val good = "space=" + component(plcRef)
        listOf(
            "solstone://social/Join?$good",
            "solstone://social/join/?$good",
            "solstone://social/leave?$good",
            "solstone://social?$good",
            "solstone://social",
            "solstone://social/join",
            "solstone://social/join?",
            "solstone://social/join?space=",
            "solstone://social/join?$good&x=1",
            "solstone://social/join?x=1&$good",
            "solstone://social/join?$good&$good",
            "solstone://social/join?$good&",
            "solstone://social/join?Space=" + component(plcRef),
            "solstone://social/join?ref=" + component(plcRef),
            "solstone://social/join?$good#",
            "solstone://social/join?$good#frag",
            "solstone://social/join#$good",
            "solstone://user@social/join?$good",
            "solstone://social:443/join?$good",
            "solstone://social:/join?$good",
        ).forEach { assertIs<PhoneJournalLink.Invalid>(phoneJournalLink(it), it) }
    }

    @Test
    fun aMalformedRefIsInvalid() {
        val key = "/app.solstone.memory.shared/3lbq2zvzm6c2a"
        listOf(
            "at:space/did:plc:ewvi7nxzyoun6zhxrhs64oi$key",
            "at:space/did:plc:ewvi7nxzyoun6zhxrhs64oizz$key",
            "at:space/did:plc:EWVI7NXZYOUN6ZHXRHS64OIZ$key",
            "at:space/did:plc:ewvi7nxzyoun6zhxrhs64oi1$key",
            "at:space/did:web:$key",
            "at:space/did:web:bad_host.test$key",
            "at:space/did:web:host.test:8080$key",
            "at:space/did:web:host.test%3a8080$key",
            "at:space/did:web:host.test%2F8080$key",
            "at:space/did:web:host.test%3$key",
            "at:space/did:web:host.test%$key",
            "at:space/did:key:z6Mkf$key",
            "at:space/plc:ewvi7nxzyoun6zhxrhs64oiz$key",
            "at://did:plc:ewvi7nxzyoun6zhxrhs64oiz/app.solstone.memory.shared/3lbq2zvzm6c2a",
            "at:space/did:plc:ewvi7nxzyoun6zhxrhs64oiz/app.solstone.memory.other/3lbq2zvzm6c2a",
            "at:space/did:plc:ewvi7nxzyoun6zhxrhs64oiz/app.solstone.memory.shared/",
            "at:space/did:plc:ewvi7nxzyoun6zhxrhs64oiz/app.solstone.memory.shared/.",
            "at:space/did:plc:ewvi7nxzyoun6zhxrhs64oiz/app.solstone.memory.shared/..",
            "at:space/did:plc:ewvi7nxzyoun6zhxrhs64oiz/app.solstone.memory.shared/a/b",
            "at:space/did:plc:ewvi7nxzyoun6zhxrhs64oiz/app.solstone.memory.shared/" + "k".repeat(513),
            "at:space/did:web:" + "h".repeat(2048) + key,
            "$plcRef ",
            " $plcRef",
            plcRef.replace("3lbq", "3l bq"),
            plcRef + "\u0000",
            plcRef + "\n",
            plcRef + "\u007f",
            plcRef.replace("3lbq", "3lbé"),
            plcRef.uppercase(),
        ).forEach { ref ->
            assertIs<PhoneJournalLink.Invalid>(phoneJournalLink(link("space=" + component(ref))), ref)
        }
    }

    @Test
    fun malformedPercentEncodingIsInvalid() {
        listOf(
            component(plcRef) + "%",
            component(plcRef) + "%4",
            component(plcRef) + "%zz",
            component(plcRef).replace("%3A", "%٣A"),
            component(plcRef) + "%C3",
            component(plcRef) + "%00",
            component(plcRef) + "%0A",
            component(plcRef) + "+",
            component(plcRef).replace("%2F", "%252F"),
        ).forEach { value -> assertIs<PhoneJournalLink.Invalid>(phoneJournalLink(link("space=$value")), value) }
    }

    @Test
    fun theLongestRefIsAcceptedAndOneByteMoreIsNot() {
        val prefix = "at:space/did:web:"
        val suffix = "/app.solstone.memory.shared/k"
        val longest = prefix + "h".repeat(2048 - prefix.length - suffix.length) + suffix
        assertEquals(2048, longest.length)
        assertIs<PhoneJournalLink.Open>(phoneJournalLink(link("space=" + component(longest))))
        val over = prefix + "h".repeat(2049 - prefix.length - suffix.length) + suffix
        assertIs<PhoneJournalLink.Invalid>(phoneJournalLink(link("space=" + component(over))))
    }

    @Test
    fun otherSolstoneLinksAreNotSocial() {
        listOf(
            "solstone://oauth/callback?code=c&state=s",
            "solstone://socialx/join?space=" + component(plcRef),
            "solstone://other/join?space=" + component(plcRef),
            "solstone://open#token",
            "solstone:social/join?space=" + component(plcRef),
            "https://go.solstone.app/p#abc",
            "https://solstone.app/join#" + plcRef,
        ).forEach { assertNull(phoneSocialJoinLink(it), it) }
        assertIs<PhoneJournalLink.Open>(phoneJournalLink("https://go.solstone.app/j#abc"))
        assertIs<PhoneJournalLink.Other>(phoneJournalLink("https://go.solstone.app/p#abc"))
    }

    @Test
    fun theJournalSheetOpensOnlyTheExactJoinPath() {
        val path = "/app/experiences/?join=" + component(plcRef)
        assertEquals(path, validSocialJoinPath(path))
        listOf(
            null,
            "",
            "/app/experiences/?join=",
            "/app/experiences?join=" + component(plcRef),
            "/app/experiences/?join=$plcRef",
            "/app/experiences/?join=" + component(plcRef).replace("%3A", "%3a"),
            "/app/experiences/?join=" + component(plcRef) + "&x=1",
            "/app/experiences/?join=" + component(plcRef) + "#x",
            "/app/experiences/?join=" + component("at://did:plc:ewvi7nxzyoun6zhxrhs64oiz/x"),
            "/app/open/abc",
        ).forEach { assertNull(validSocialJoinPath(it), it.toString()) }
    }

    @Test
    fun spaceRefHelpersRoundTripValidRefsAndRejectInvalidOnes() {
        listOf(plcRef, webRef, webPortRef).forEach { ref ->
            assertEquals(true, isValidSpaceRef(ref))
            val path = socialJoinPathForSpaceRef(ref)
            assertEquals("/app/experiences/?join=" + component(ref), path)
            assertEquals(ref, spaceRefFromSocialJoinPath(path))
        }
        assertFalse(isValidSpaceRef(""))
        assertFalse(isValidSpaceRef("at:space/did:plc:short/app.solstone.memory.shared/key"))
        assertNull(socialJoinPathForSpaceRef("not-a-space-ref"))
        assertNull(spaceRefFromSocialJoinPath("/app/open/token123"))
        assertNull(spaceRefFromSocialJoinPath(null))
    }
}
