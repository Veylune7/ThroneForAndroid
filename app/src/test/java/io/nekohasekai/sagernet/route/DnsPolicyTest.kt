package io.nekohasekai.sagernet.route

import io.nekohasekai.sagernet.outbound.json.JsonInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** kirz-fork: the nameserver-policy data layer (RouteDns.dnsPolicy, share-link root dns_policy). */
class DnsPolicyTest {

    private val entry = DnsPolicyEntry(
        suffix = "sh-cloudflare.sbs",
        server = "https://47.112.222.217:16666/dns-query",
        disableIpv6 = true,
    )

    @Test
    fun normalizesSuffix() {
        assertEquals("example.com", DnsPolicyEntry.normalizeSuffix("+.EXAMPLE.com."))
        assertEquals("example.com", DnsPolicyEntry.normalizeSuffix(".example.com"))
        assertEquals("example.com", DnsPolicyEntry.normalizeSuffix(" example.com "))
    }

    @Test
    fun matchesHostAndSubdomainsOnly() {
        assertTrue(entry.matches("sh-cloudflare.sbs"))
        assertTrue(entry.matches("securitynet.sh.sh-cloudflare.sbs"))
        assertTrue(entry.matches("SECURITYNET.SH.SH-CLOUDFLARE.SBS."))
        assertFalse(entry.matches("notsh-cloudflare.sbs"))
        assertFalse(entry.matches("sh-cloudflare.sbs.evil.example"))
        assertFalse(entry.matches(""))
        assertTrue(entry.matches("https://securitynet.sh.sh-cloudflare.sbs:8443/path"))
        assertFalse(entry.matches("[2001:db8::1]:443"))
    }

    @Test
    fun routeDnsJsonRoundTripKeepsPolicy() {
        val dns = RouteDns(dnsPolicy = listOf(entry))
        val restored = RouteDns.fromJson(JsonInput.parseObject(dns.toJson().toCompact()))
        assertEquals(listOf(entry), restored.dnsPolicy)
    }

    @Test
    fun routeDnsWithoutPolicyStaysUpstreamShaped() {
        val json = RouteDns().toJson()
        assertFalse(json.contains("dns_policy"))
        assertEquals(emptyList<DnsPolicyEntry>(), RouteDns.fromJson(json).dnsPolicy)
    }

    @Test
    fun shareObjectCarriesPolicyAtRootNotInDns() {
        val profile = RouteProfile().apply {
            name = "test"
            custom_dns = false
            dns = RouteDns(dnsPolicy = listOf(entry))
        }
        val root = RouteShare.toShareObject(profile, io.nekohasekai.sagernet.outbound.json.JsonArray()) { null }
        assertFalse(root.contains("dns"))
        assertEquals(listOf(entry), DnsPolicyEntry.listFromJson(root["dns_policy"]))
    }

    @Test
    fun parseAndFormatLinesRoundTrip() {
        val problems = ArrayList<String>()
        val parsed = DnsPolicyEntry.parseLines(
            "# comment\n+.sh-cloudflare.sbs = https://47.112.222.217:16666/dns-query | ipv4only\n\nexample.com = 223.5.5.5",
            problems,
        )
        assertTrue(problems.isEmpty())
        assertEquals(
            listOf(entry, DnsPolicyEntry("example.com", "223.5.5.5")),
            parsed,
        )
        assertEquals(parsed, DnsPolicyEntry.parseLines(DnsPolicyEntry.formatLines(parsed), ArrayList()))
    }

    @Test
    fun validEntryHasNoProblem() {
        assertEquals("", entry.problem())
    }

    @Test
    fun detectsFragmentWithoutFlaggingNormalAddresses() {
        assertTrue(DnsPolicyEntry.hasFragment("https://47.112.222.217:16666/dns-query#DIRECT"))
        assertTrue(DnsPolicyEntry.hasFragment("223.5.5.5#DIRECT"))
        assertFalse(DnsPolicyEntry.hasFragment("https://47.112.222.217:16666/dns-query?dns=AAABAAAB"))
        assertFalse(DnsPolicyEntry.hasFragment("tls://1.1.1.1:853"))
        assertFalse(DnsPolicyEntry.hasFragment("tcp://[2001:db8::1]:53"))
        assertFalse(DnsPolicyEntry.hasFragment("223.5.5.5"))
    }

    @Test
    fun validQueryParamAndAddressFormsHaveNoProblem() {
        assertEquals("", DnsPolicyEntry("example.com", "https://dns.example.com:8443/dns-query?token=a=b").problem())
        assertEquals("", DnsPolicyEntry("example.com", "tls://1.1.1.1:853").problem())
        assertEquals("", DnsPolicyEntry("example.com", "tcp://[2001:db8::1]:53").problem())
        assertEquals("", DnsPolicyEntry("example.com", "223.5.5.5").problem())
    }
}
