// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.pl

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class PairLinkTest {
    @Test
    fun acceptPairLinkAcceptsHttpsAndCustomSchemesForDirectAndRelay() {
        val blobs = listOf(
            blob(byteArrayOf(10, 1, 2, 3), 7657),
            v05Blob(listOf(byteArrayOf(10, 1, 2, 3))),
            relayWindowBlob(),
        )
        for (b in blobs) {
            val frag = crockfordEncode(b)
            val canonical = "https://go.solstone.app/p#$frag"
            val expected = parsePairLink(canonical)

            val variants = listOf(
                canonical,
                "  $canonical  ",
                "solstone://pair#$frag",
                "solstone://pair/#$frag",
                "SOLSTONE://PAIR#$frag",
                "SOLSTONE://PAIR/#$frag",
                "  solstone://pair#$frag  ",
                "  solstone://pair/#$frag  ",
            )
            for (v in variants) {
                val acceptance = acceptPairLink(v)
                assertTrue(acceptance is PairLinkAcceptance.Accepted, "Failed on variant: $v")
                assertEquals(canonical, acceptance.canonicalHttps)
                assertEquals(expected, acceptance.parsed)
            }
        }
    }

    @Test
    fun acceptPairLinkRejectsInvalidShapes() {
        val validFrag = crockfordEncode(blob(byteArrayOf(10, 1, 2, 3), 7657))
        val invalidInputs = listOf(
            "#$validFrag",
            "  #$validFrag  ",
            "https://go.solstone.app/p?$validFrag#$validFrag",
            "https://go.solstone.app/p?secret=$validFrag",
            "https://evil.example.com/p#$validFrag",
            "https://go.solstone.app/other#$validFrag",
            "https://go.solstone.app/p#invalid!crockford",
            "https://go.solstone.app/p#",
            "solstone://pair?$validFrag#$validFrag",
            "solstone://pair?payload",
            "solstone://other#$validFrag",
            "solstone://pair/not-root#$validFrag",
            "solstone://pair#",
            "solstone://pair",
            "not even a uri : // ??",
        )
        for (input in invalidInputs) {
            assertEquals(PairLinkAcceptance.Rejected, acceptPairLink(input), "Expected Rejected for $input")
        }
    }

    @Test
    fun parsesKnownPlaintextVector() {
        val nonce = ByteArray(16) { (0x10 + it).toByte() }
        val ca = ByteArray(16) { (0xa0 + it).toByte() }
        val link = pairLink(byteArrayOf(10, 1, 2, 3), 7657, nonce, ca)

        val parsed = parseDirectPairLink(link)

        assertEquals("10.1.2.3", parsed.host)
        assertEquals(7657, parsed.port)
        assertEquals("101112131415161718191a1b1c1d1e1f", parsed.nonce)
        assertContentEquals(ca, parsed.caFingerprintPrefix)
        assertEquals(DirectEndpoint("10.1.2.3", 7657), parsed.endpoint())
        assertEquals(listOf(DirectEndpoint("10.1.2.3", 7657)), parsed.candidates)
    }

    @Test
    fun parsesRelayPairWindowDefaultOriginConformanceVector() {
        val parsed = parsePairLink(
            "https://go.solstone.app/p#0R0J6HB7H6NWVVR1VTPVXVYAZTXBW0938NKRKAYDXW00",
        ) as RelayPairLink

        assertContentEquals(hexBytes("0123456789abcdef"), parsed.s)
        assertContentEquals(hexBytes("deadbeefcafebabe0123456789abcdef"), parsed.caFpSpki)
        assertEquals(null, parsed.relayOrigin)
    }

    @Test
    fun parsesRelayPairWindowCustomOriginConformanceVector() {
        val parsed = parsePairLink(
            "https://go.solstone.app/p#0R0J6HB7H6NWVVR1VTPVXVYAZTXBW0938NKRKAYDXWAPGX3ME1SKMBSFE9JPRRBS5SJQGRBDE1P6A",
        ) as RelayPairLink

        assertContentEquals(hexBytes("0123456789abcdef"), parsed.s)
        assertContentEquals(hexBytes("deadbeefcafebabe0123456789abcdef"), parsed.caFpSpki)
        assertEquals("https://relay.example", parsed.relayOrigin)
    }

    @Test
    fun parsePairLinkDispatchesDirectButParseDirectRejectsRelay() {
        val direct = parsePairLink(pairLink(byteArrayOf(10, 1, 2, 3), 7657))
        assertTrue(direct is DirectPairLink)
        assertFailsWith<IllegalArgumentException> {
            parseDirectPairLink(
                "https://go.solstone.app/p#0R0J6HB7H6NWVVR1VTPVXVYAZTXBW0938NKRKAYDXW00",
            )
        }
    }

    @Test
    fun rejectsRetiredRelayPayloadAndMalformedPairWindowPayloads() {
        assertFailsWith<IllegalArgumentException> {
            parsePairLink(withBlob(ByteArray(54).also { it[0] = 0x03 }))
        }
        assertFailsWith<IllegalArgumentException> {
            parsePairLink(
                withBlob(
                    relayWindowBlob().also {
                        it[9] = 0x02
                    },
                ),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            parsePairLink(withBlob(ByteArray(26).also { it[0] = 0x06 }))
        }
        assertFailsWith<IllegalArgumentException> {
            parsePairLink(withBlob(relayWindowBlob().copyOf(28)))
        }
        assertFailsWith<IllegalArgumentException> {
            parsePairLink(withBlob(relayWindowBlob("abc").copyOf(29)))
        }
        assertFailsWith<IllegalArgumentException> {
            parsePairLink(withBlob(relayWindowBlob("abc") + 0x00.toByte()))
        }
        for (badOrigin in listOf("http://relay.example", "ws://relay.example", "https://relay.example/", "https://user:pass@relay.example", "https://relay.example/path")) {
            val link = withBlob(relayWindowBlob(badOrigin))
            val ex = assertFailsWith<PairLinkRefusedException>(badOrigin) {
                parsePairLink(link)
            }
            assertEquals(PairLinkRefusal.BadRelayOrigin, ex.refusal, badOrigin)
            assertEquals(PairLinkAcceptance.Rejected, acceptPairLink(link), badOrigin)
        }
    }

    @Test
    fun rejectsNonZeroCrockfordPadBits() {
        assertFailsWith<IllegalArgumentException> {
            parsePairLink("https://go.solstone.app/p#1")
        }
    }

    @Test
    fun rejectsMalformedPayloadsAndUnrecognizedHost() {
        assertTrue(looksLikePairLink("https://go.solstone.app/p#abc"))
        val retiredHost = listOf("link", "solpbc", "org").joinToString(".")
        assertFalse(looksLikePairLink("https://$retiredHost/p#abc"))
        assertFalse(looksLikePairLink("https://example.invalid/p#abc"))

        val base = blob(byteArrayOf(10, 1, 2, 3), 7657)
        assertFailsWith<IllegalArgumentException> { parseDirectPairLink(withBlob(base.also { it[0] = 0x05 })) }
        assertFailsWith<IllegalArgumentException> { parseDirectPairLink(withBlob(blob(byteArrayOf(10, 1, 2, 3), 7657).also { it[1] = 0x02 })) }
        assertFailsWith<IllegalArgumentException> { parseDirectPairLink("https://go.solstone.app/p#${crockfordEncode(ByteArray(39))}") }
        assertFailsWith<IllegalArgumentException> { parseDirectPairLink("https://go.solstone.app/p#not-valid-*") }
    }

    // No private/LAN-only restriction: a public IPv4 is as valid a direct
    // pairing candidate as a private one — the trust anchor is the embedded
    // CA-fingerprint pin, not network locality (restriction removed
    // 2026-09-18). The only addresses that are never a valid dial target are
    // the unspecified network (0.0.0.0/8) and multicast/reserved (224.0.0.0/3).
    @Test
    fun admitsPrivateCgnatLoopbackAndPublicIpv4AtTheOldBoundaries() {
        val admitted = listOf(
            byteArrayOf(10, 0, 0, 0),
            byteArrayOf(10, 255.toByte(), 255.toByte(), 255.toByte()),
            byteArrayOf(172.toByte(), 16, 0, 0),
            byteArrayOf(172.toByte(), 31, 255.toByte(), 255.toByte()),
            byteArrayOf(192.toByte(), 168.toByte(), 0, 0),
            byteArrayOf(192.toByte(), 168.toByte(), 255.toByte(), 255.toByte()),
            byteArrayOf(169.toByte(), 254.toByte(), 0, 0),
            byteArrayOf(169.toByte(), 254.toByte(), 255.toByte(), 255.toByte()),
            byteArrayOf(100, 64, 0, 0),
            byteArrayOf(100, 127, 255.toByte(), 255.toByte()),
            byteArrayOf(127, 0, 0, 0),
            byteArrayOf(127, 255.toByte(), 255.toByte(), 255.toByte()),
            // formerly-rejected boundary neighbors — public, now admitted
            byteArrayOf(9, 255.toByte(), 255.toByte(), 255.toByte()),
            byteArrayOf(11, 0, 0, 0),
            byteArrayOf(172.toByte(), 15, 255.toByte(), 255.toByte()),
            byteArrayOf(172.toByte(), 32, 0, 0),
            byteArrayOf(192.toByte(), 167.toByte(), 255.toByte(), 255.toByte()),
            byteArrayOf(192.toByte(), 169.toByte(), 0, 0),
            byteArrayOf(100, 63, 255.toByte(), 255.toByte()),
            byteArrayOf(100, 128.toByte(), 0, 0),
            byteArrayOf(126, 255.toByte(), 255.toByte(), 255.toByte()),
            byteArrayOf(128.toByte(), 0, 0, 0),
            byteArrayOf(8, 8, 8, 8),
        )
        admitted.forEach { ip -> parseDirectPairLink(pairLink(ip, 0)) }

        val stillRejected = listOf(
            byteArrayOf(0, 0, 0, 0),
            byteArrayOf(0, 255.toByte(), 255.toByte(), 255.toByte()),
            byteArrayOf(224.toByte(), 0, 0, 1),
            byteArrayOf(255.toByte(), 255.toByte(), 255.toByte(), 255.toByte()),
        )
        stillRejected.forEach { ip ->
            assertFailsWith<IllegalArgumentException> { parseDirectPairLink(pairLink(ip, 0)) }
        }
    }

    @Test
    fun rejectsEntireV05WhenAnyCandidateIsNotDirectDialable() {
        val failure = assertFailsWith<IllegalArgumentException> {
            parseDirectPairLink(
                withBlob(
                    v05Blob(
                        listOf(
                            byteArrayOf(10, 0, 0, 40),
                            byteArrayOf(224.toByte(), 0, 0, 1),
                            byteArrayOf(192.toByte(), 168.toByte(), 1, 90),
                        ),
                    ),
                ),
            )
        }
        assertEquals("pair link candidate is outside the allowed IPv4 range", failure.message)
    }

    @Test
    fun parsesV05FourPrivateCandidates() {
        val parsed = parseDirectPairLink(
            withBlob(
                v05Blob(
                    listOf(
                        byteArrayOf(10, 0, 0, 40),
                        byteArrayOf(172.toByte(), 16, 0, 1),
                        byteArrayOf(192.toByte(), 168.toByte(), 1, 90),
                        byteArrayOf(169.toByte(), 254.toByte(), 0, 1),
                    ),
                ),
            ),
        )

        assertEquals(
            listOf(
                DirectEndpoint("10.0.0.40", 7657),
                DirectEndpoint("172.16.0.1", 7657),
                DirectEndpoint("192.168.1.90", 7657),
                DirectEndpoint("169.254.0.1", 7657),
            ),
            parsed.candidates,
        )
        assertEquals("000102030405060708090a0b0c0d0e0f", parsed.nonce)
        assertContentEquals(caFingerprint(), parsed.caFingerprintPrefix)
    }

    @Test
    fun rejectsMalformedV05Payloads() {
        assertFailsWith<IllegalArgumentException> {
            parseDirectPairLink(withBlob(v05Blob(emptyList())))
        }
        assertFailsWith<IllegalArgumentException> {
            parseDirectPairLink(withBlob(v05Blob(listOf(byteArrayOf(192.toByte(), 0, 2, 10))).also { it[1] = 0x02 }))
        }
        assertFailsWith<IllegalArgumentException> {
            parseDirectPairLink(withBlob(v05Blob(listOf(byteArrayOf(192.toByte(), 0, 2, 10))).copyOf(40)))
        }
        assertFailsWith<IllegalArgumentException> {
            parseDirectPairLink(withBlob(v05Blob(listOf(byteArrayOf(192.toByte(), 0, 2, 10))).also { it[0] = 0x06 }))
        }
        assertFailsWith<IllegalArgumentException> {
            parseDirectPairLink(withBlob(v05Blob(listOf(byteArrayOf(224.toByte(), 0, 0, 1)))))
        }
    }

    @Test
    fun acceptsV05LoopbackOnlyCandidates() {
        val parsed = parseDirectPairLink(
            withBlob(
                v05Blob(
                    listOf(
                        byteArrayOf(127, 0, 0, 1),
                        byteArrayOf(127, 1, 2, 3),
                    ),
                ),
            ),
        )

        assertEquals(
            listOf(DirectEndpoint("127.0.0.1", 7657), DirectEndpoint("127.1.2.3", 7657)),
            parsed.candidates,
        )
    }

    @Test
    fun coalescesDuplicateV05CandidatesPreservingFirstOccurrence() {
        val parsed = parseDirectPairLink(
            withBlob(
                v05Blob(
                    listOf(
                        byteArrayOf(10, 0, 0, 40),
                        byteArrayOf(192.toByte(), 168.toByte(), 1, 90),
                        byteArrayOf(10, 0, 0, 40),
                    ),
                ),
            ),
        )

        assertEquals(
            listOf(DirectEndpoint("10.0.0.40", 7657), DirectEndpoint("192.168.1.90", 7657)),
            parsed.candidates,
        )
    }

    @Test
    fun keepsDirectPairLinkConstructionUndeduplicated() {
        val endpoint = DirectEndpoint("10.0.0.40", 7657)
        val link = DirectPairLink(listOf(endpoint, endpoint), "nonce", byteArrayOf(1))

        assertEquals(listOf(endpoint, endpoint), link.candidates)
    }

    @Test
    fun supportsOnlyOneToFourV05Candidates() {
        (1..4).forEach { count ->
            val ips = (1..count).map { byteArrayOf(10, 0, 0, it.toByte()) }
            assertEquals(
                (1..count).map { DirectEndpoint("10.0.0.$it", 7657) },
                parseDirectPairLink(withBlob(v05Blob(ips))).candidates,
            )
        }
        listOf(0, 5, 8).forEach { count ->
            val ips = (1..count).map { byteArrayOf(10, 0, 0, it.toByte()) }
            val failure = assertFailsWith<IllegalArgumentException> {
                parseDirectPairLink(withBlob(v05Blob(ips)))
            }
            assertEquals("unsupported pair link payload", failure.message)
        }
    }

    @Test
    fun refusesTheUnspecifiedNetworkAndMulticastReservedAddresses() {
        // The only addresses that are never a valid dial target: the
        // unspecified network (0.0.0.0/8) and multicast/reserved
        // (224-255). Everything else — including public unicast ranges
        // like TEST-NET-1 (192.0.2.0/24), benchmarking (198.18.0.0/15),
        // and ordinary public IPv4 — is a valid direct-pairing candidate
        // (no LAN-only allow-list; restriction removed 2026-09-18).
        listOf(
            byteArrayOf(0, 0, 0, 0),
            byteArrayOf(255.toByte(), 255.toByte(), 255.toByte(), 255.toByte()),
            byteArrayOf(224.toByte(), 0, 0, 1),
        ).forEach { ip ->
            assertFailsWith<IllegalArgumentException> { parseDirectPairLink(pairLink(ip, 7657)) }
        }
        listOf(
            byteArrayOf(192.toByte(), 0, 2, 42),
            byteArrayOf(198.toByte(), 18, 0, 1),
            byteArrayOf(8, 8, 8, 8),
        ).forEach { ip ->
            parseDirectPairLink(pairLink(ip, 7657))
        }
    }

    @Test
    fun directPairLinkToStringRedactsSecrets() {
        val link = DirectPairLink(
            listOf(DirectEndpoint("10.0.0.40", 7657)),
            "00112233445566778899aabbccddeeff",
            byteArrayOf(1, 2, 3, 4),
        )

        val rendered = link.toString()
        assertTrue(rendered.contains("10.0.0.40"))
        assertFalse(rendered.contains("00112233445566778899aabbccddeeff"))
        assertFalse(rendered.contains("[1, 2, 3, 4]"))
        assertTrue(rendered.contains("nonce=<redacted>"))
        assertTrue(rendered.contains("caFingerprintPrefix=<redacted>"))
    }

    @Test
    fun classifiesPairResponseStatusForDialLoop() {
        assertEquals(DialDecision.SUCCEED, classifyPairResponseStatus(200))
        assertEquals(DialDecision.TERMINAL, classifyPairResponseStatus(410))
        listOf(400, 401, 404, 500, 503).forEach { status ->
            assertEquals(DialDecision.ADVANCE, classifyPairResponseStatus(status))
        }
    }

    @Test
    fun ordersCandidatesByMatchingLocalSubnet() {
        val candidates = listOf(
            DirectEndpoint("198.51.100.10", 7657),
            DirectEndpoint("192.168.1.90", 7657),
            DirectEndpoint("203.0.113.8", 7657),
            DirectEndpoint("10.0.250.9", 7657),
        )
        val interfaces = listOf(
            LocalIPv4Interface("192.168.1.20", 24),
            LocalIPv4Interface("10.0.5.4", 16),
        )

        assertEquals(
            listOf(
                DirectEndpoint("192.168.1.90", 7657),
                DirectEndpoint("10.0.250.9", 7657),
                DirectEndpoint("198.51.100.10", 7657),
                DirectEndpoint("203.0.113.8", 7657),
            ),
            orderCandidatesBySubnet(candidates, interfaces),
        )
        assertEquals(candidates, orderCandidatesBySubnet(candidates, emptyList()))

        val withUnparseable = listOf(
            DirectEndpoint("not-an-ip", 7657),
            DirectEndpoint("192.168.1.91", 7657),
        )
        assertEquals(
            listOf(
                DirectEndpoint("192.168.1.91", 7657),
                DirectEndpoint("not-an-ip", 7657),
            ),
            orderCandidatesBySubnet(withUnparseable, interfaces),
        )
    }

    private fun pairLink(ip: ByteArray, port: Int, nonce: ByteArray = ByteArray(16), ca: ByteArray = ByteArray(16)): String =
        withBlob(blob(ip, port, nonce, ca))

    private fun withBlob(blob: ByteArray): String = "https://go.solstone.app/p#${crockfordEncode(blob)}"

    private fun v05Blob(
        ips: List<ByteArray>,
        port: Int = 7657,
        nonce: ByteArray = ByteArray(16) { it.toByte() },
        ca: ByteArray = caFingerprint(),
    ): ByteArray {
        val out = ByteArray(37 + 4 * ips.size)
        out[0] = 0x05
        out[1] = 0x01
        out[2] = ips.size.toByte()
        out[3] = ((port shr 8) and 0xff).toByte()
        out[4] = (port and 0xff).toByte()
        ips.forEachIndexed { index, ip ->
            ip.copyInto(out, 5 + 4 * index)
        }
        val nonceOffset = 5 + 4 * ips.size
        nonce.copyInto(out, nonceOffset)
        ca.copyInto(out, nonceOffset + 16)
        return out
    }

    private fun blob(ip: ByteArray, port: Int, nonce: ByteArray = ByteArray(16), ca: ByteArray = ByteArray(16)): ByteArray {
        val out = ByteArray(40)
        out[0] = 0x04
        out[1] = 0x01
        ip.copyInto(out, 2)
        out[6] = ((port shr 8) and 0xff).toByte()
        out[7] = (port and 0xff).toByte()
        nonce.copyInto(out, 8)
        ca.copyInto(out, 24)
        return out
    }

    private fun relayWindowBlob(origin: String? = null): ByteArray {
        val originBytes = origin?.toByteArray(Charsets.UTF_8)
        val out = ByteArray(27 + (originBytes?.size ?: 0))
        out[0] = 0x06
        hexBytes("0123456789abcdef").copyInto(out, 1)
        out[9] = 0x01
        hexBytes("deadbeefcafebabe0123456789abcdef").copyInto(out, 10)
        if (originBytes == null) {
            out[26] = 0x00
        } else {
            out[26] = originBytes.size.toByte()
            originBytes.copyInto(out, 27)
        }
        return out
    }

    private fun caFingerprint(): ByteArray = ByteArray(16) { (0xa0 + it).toByte() }

    private fun hexBytes(value: String): ByteArray {
        val out = ByteArray(value.length / 2)
        for (index in out.indices) {
            out[index] = value.substring(index * 2, index * 2 + 2).toInt(16).toByte()
        }
        return out
    }

    private fun crockfordEncode(bytes: ByteArray): String {
        val alphabet = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
        val out = StringBuilder()
        var buffer = 0
        var bits = 0
        for (byte in bytes) {
            buffer = (buffer shl 8) or (byte.toInt() and 0xff)
            bits += 8
            while (bits >= 5) {
                bits -= 5
                out.append(alphabet[(buffer shr bits) and 0x1f])
                buffer = buffer and ((1 shl bits) - 1)
            }
        }
        if (bits > 0) {
            out.append(alphabet[(buffer shl (5 - bits)) and 0x1f])
        }
        return out.toString()
    }
}
