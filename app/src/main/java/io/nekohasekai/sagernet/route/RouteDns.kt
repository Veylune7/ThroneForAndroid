package io.nekohasekai.sagernet.route

import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.outbound.config.DnsServers
import io.nekohasekai.sagernet.outbound.json.JsonArray
import io.nekohasekai.sagernet.outbound.json.JsonObject
import io.nekohasekai.sagernet.outbound.json.jsonObjectOf
import io.nekohasekai.sagernet.validation.vtr

/**
 * kirz-fork: one nameserver-policy entry — hostnames under [suffix] resolve through [server] instead of the
 * direct/remote DNS, the mihomo proxy-server-nameserver-policy equivalent. [suffix] is stored normalised
 * (lowercase, no leading "+." or "."); [server] is a DNS address in the desktop syntax (see DnsServers).
 */
data class DnsPolicyEntry(
    val suffix: String,
    val server: String,
    val disableIpv6: Boolean = false,
) {
    fun toJson(): JsonObject = jsonObjectOf(
        "suffix" to suffix,
        "server" to server,
    ).also { if (disableIpv6) it["disable_ipv6"] = true }

    /** Why the core could not use this entry; "" when it can. */
    fun problem(): String {
        if (suffix.isEmpty()) return vtr(R.string.validation_route_dns_policy_suffix)
        if (hasFragment(server)) return vtr(R.string.validation_route_dns_policy_fragment, suffix, server)
        val why = DnsServers.dnsAddressListProblem(server)
        if (why.isNotEmpty()) return vtr(R.string.validation_route_dns_policy_server, suffix, server, why)
        return ""
    }

    /** Whether [host] (a node server hostname or a queried name) falls under this entry. */
    fun matches(host: String): Boolean {
        var h = host.trim().lowercase()
        // Some profiles report a URL as their address (Tailscale/NetBird control_url); match on its host part.
        val scheme = h.indexOf("://")
        if (scheme >= 0) h = h.substring(scheme + 3)
        h = h.substringBefore('/').substringBefore('?')
        if (h.startsWith("[")) return false // an IP literal never falls under a domain policy
        h = h.substringBefore(':').removeSuffix(".")
        return h == suffix || h.endsWith(".$suffix")
    }

    companion object {
        /** Reject Clash-style fragments such as `#DIRECT` so they never leak into a DoH path. */
        internal fun hasFragment(server: String): Boolean = server.contains('#')

        /** "+.example.com", ".example.com" and "EXAMPLE.com." all store as "example.com". */
        fun normalizeSuffix(text: String): String =
            text.trim().lowercase().removePrefix("+.").removePrefix(".").removeSuffix(".")

        /** A stored entry; null when the value is not an object with string suffix/server. */
        fun fromJson(value: Any?): DnsPolicyEntry? {
            val obj = value as? JsonObject ?: return null
            val suffix = obj["suffix"] as? String ?: return null
            val server = obj["server"] as? String ?: return null
            return DnsPolicyEntry(
                suffix = normalizeSuffix(suffix),
                server = server.trim(),
                disableIpv6 = obj["disable_ipv6"] as? Boolean ?: false,
            )
        }

        /** The entries of a stored dns_policy array; malformed items are dropped. */
        fun listFromJson(value: Any?): List<DnsPolicyEntry> =
            (value as? JsonArray)?.mapNotNull { fromJson(it) } ?: emptyList()

        fun listToJson(entries: List<DnsPolicyEntry>): JsonArray =
            JsonArray().also { arr -> entries.forEach { arr.add(it.toJson()) } }

        /**
         * The editor's text form, one entry per line: `suffix = server`, with `| ipv4only` appended to disable
         * IPv6. Blank lines and `#` comments are skipped; a malformed line lands in [problems] (1-based line
         * number first) and is left out of the result.
         */
        fun parseLines(text: String, problems: MutableList<String>): List<DnsPolicyEntry> {
            val out = ArrayList<DnsPolicyEntry>()
            for ((i, raw) in text.lines().withIndex()) {
                val line = raw.trim()
                if (line.isEmpty() || line.startsWith("#")) continue
                val eq = line.indexOf('=')
                if (eq <= 0) {
                    problems.add(vtr(R.string.validation_route_dns_policy_line, i + 1, raw.trim()))
                    continue
                }
                var server = line.substring(eq + 1).trim()
                var disableIpv6 = false
                val bar = server.lastIndexOf('|')
                if (bar >= 0) {
                    val flag = server.substring(bar + 1).trim().lowercase()
                    if (flag == "ipv4only" || flag == "no-ipv6") {
                        disableIpv6 = true
                        server = server.substring(0, bar).trim()
                    }
                }
                val entry = DnsPolicyEntry(normalizeSuffix(line.substring(0, eq)), server, disableIpv6)
                val problem = entry.problem()
                if (problem.isNotEmpty()) {
                    problems.add(vtr(R.string.validation_route_dns_policy_line, i + 1, problem))
                    continue
                }
                out.add(entry)
            }
            return out
        }

        /** [parseLines]' inverse, for seeding the editor. */
        fun formatLines(entries: List<DnsPolicyEntry>): String =
            entries.joinToString("\n") { entry ->
                "${entry.suffix} = ${entry.server}" + if (entry.disableIpv6) " | ipv4only" else ""
            }
    }
}

/**
 * RouteDns (include/database/entities/RouteProfile.h): the DNS settings a routing profile can take over. Local
 * override, hosts, predefined answers and the advanced settings stay global. [toJson] uses the desktop keys.
 *
 * kirz-fork: [dnsPolicy] rides in the same stored JSON (dns_json) but is independent of custom_dns — it applies
 * whether the profile owns its DNS or follows the global settings. Official builds ignore the unknown key.
 */
data class RouteDns(
    val remoteDns: String = "https://8.8.8.8/dns-query",
    val remoteDnsDisableIpv6: Boolean = false,
    val directDns: String = "localhost",
    val directDnsDisableIpv6: Boolean = false,
    val dnsFinalOut: String = FINAL_AUTO,
    val enableDnsRouting: Boolean = true,
    val fakeDns: Boolean = false,
    val fakeIpDisableIpv6: Boolean = false,
    val dnsPolicy: List<DnsPolicyEntry> = emptyList(),
) {
    /**
     * RouteDns::ToJson (RouteProfile.cpp). Older versions refuse "auto" but read a missing key as remote.
     * kirz-fork: share links pass [includePolicy] false and carry the policy at the root instead, so an official
     * build importing the link does not adopt a custom DNS it was never given.
     */
    fun toJson(includePolicy: Boolean = true): JsonObject = jsonObjectOf(
        "remote_dns" to remoteDns,
        "remote_dns_disable_ipv6" to remoteDnsDisableIpv6,
        "direct_dns" to directDns,
        "direct_dns_disable_ipv6" to directDnsDisableIpv6,
        "enable_dns_routing" to enableDnsRouting,
        "fake_dns" to fakeDns,
        "fakeip_disable_ipv6" to fakeIpDisableIpv6,
    ).also {
        if (dnsFinalOut != FINAL_AUTO) it["dns_final_out"] = dnsFinalOut
        if (includePolicy && dnsPolicy.isNotEmpty()) it["dns_policy"] = DnsPolicyEntry.listToJson(dnsPolicy)
    }

    /** RouteDns::Problem: why the core could not use it; "" when it can. */
    fun problem(): String {
        val remote = DnsServers.dnsAddressListProblem(remoteDns)
        if (remote.isNotEmpty()) return vtr(R.string.validation_route_dns_remote, remoteDns, remote)
        val direct = DnsServers.dnsAddressListProblem(directDns)
        if (direct.isNotEmpty()) return vtr(R.string.validation_route_dns_direct, directDns, direct)
        if (dnsFinalOut !in FINAL_OUTS) return vtr(R.string.validation_route_dns_final, dnsFinalOut)
        for (entry in dnsPolicy) {
            val problem = entry.problem()
            if (problem.isNotEmpty()) return problem
        }
        return ""
    }

    companion object {
        /** Direct for a profile that proxies only listed sites ([RouteProfile.proxiesOnlyListedSites]), else remote. */
        const val FINAL_AUTO = "auto"

        @JvmField
        val FINAL_OUTS = listOf(FINAL_AUTO, "remote", "direct")

        /** RouteDns::FromJson: an absent key, or one of another JSON type, keeps its default; the servers are trimmed. */
        @JvmStatic
        fun fromJson(obj: JsonObject): RouteDns {
            val d = RouteDns()
            return RouteDns(
                remoteDns = (obj["remote_dns"] as? String ?: d.remoteDns).trim(),
                remoteDnsDisableIpv6 = obj["remote_dns_disable_ipv6"] as? Boolean ?: d.remoteDnsDisableIpv6,
                directDns = (obj["direct_dns"] as? String ?: d.directDns).trim(),
                directDnsDisableIpv6 = obj["direct_dns_disable_ipv6"] as? Boolean ?: d.directDnsDisableIpv6,
                dnsFinalOut = obj["dns_final_out"] as? String ?: d.dnsFinalOut,
                enableDnsRouting = obj["enable_dns_routing"] as? Boolean ?: d.enableDnsRouting,
                fakeDns = obj["fake_dns"] as? Boolean ?: d.fakeDns,
                fakeIpDisableIpv6 = obj["fakeip_disable_ipv6"] as? Boolean ?: d.fakeIpDisableIpv6,
                dnsPolicy = DnsPolicyEntry.listFromJson(obj["dns_policy"]),
            )
        }
    }
}
