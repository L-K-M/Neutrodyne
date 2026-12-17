// SPDX-License-Identifier: Unlicense

package ch.lkmc.neutrodyne.core.network.okhttp

import ch.lkmc.neutrodyne.core.common.AppScope
import ch.lkmc.neutrodyne.core.common.LocalNetworkAccess
import ch.lkmc.neutrodyne.core.common.PlatformInfo
import ch.lkmc.neutrodyne.core.common.PlatformKind
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import okhttp3.Dns
import okhttp3.Interceptor
import okhttp3.Response
import java.net.InetAddress
import java.net.UnknownHostException

/**
 * A local-network refusal: Android API 37+'s LAN policy or the pre-confirmation policy on
 * either platform (01 Interceptors). `JvmNetErrors` maps this typed DNS/transport failure
 * to `NetError.LocalNetworkUnsupported`.
 */
class LocalNetworkUnsupportedException(
    host: String,
) : UnknownHostException(host)

/**
 * Fails fast on LAN hosts on Android API 37+, where the OS would otherwise let connections time
 * out (01 Interceptors). Two mechanisms, both consulted per call:
 *
 * - [dns] wraps the resolver chain and throws when **every** resolved address is local while the
 *   host is not loopback — a mixed public/private answer passes.
 * - [interceptor] is the first application interceptor and throws for IP-literal LAN hosts and
 *   `.local` names, which OkHttp never resolves through `Dns`.
 *
 * [Mode.SYNC] consults `LocalNetworkAccess.syncAllowed`: while 10's `LocalNetworkPermissionGate`
 * has granted access (below API 37 the gate sets it unconditionally), SYNC may reach LAN hosts;
 * every other client keeps failing fast. Below API 37 and on the desktop both elements are
 * pass-throughs — Android has no LAN rule there, and the desktop has none at all.
 */
@SingleIn(AppScope::class)
@Inject
class LocalNetworkGuard(
    private val access: LocalNetworkAccess,
    private val platform: PlatformInfo,
) {
    /** Which guard behaviour a client gets: [STRICT] for everything, [SYNC] for the sync client. */
    enum class Mode { STRICT, SYNC }

    /** The LAN guard engages only on Android API 37+ (`ACCESS_LOCAL_NETWORK`'s platform). */
    val active: Boolean
        get() =
            platform.kind == PlatformKind.ANDROID &&
                (platform.androidSdkInt ?: 0) >= LOCAL_NETWORK_PERMISSION_SDK

    /** The outermost `Dns`: LAN guard first, [inner] (04's `FamilyHintDns`) next. */
    fun dns(
        inner: Dns,
        mode: Mode,
    ): Dns = if (active) LocalNetworkGuardDns(inner, mode, access) else inner

    /** The first application interceptor of every client. */
    fun interceptor(mode: Mode): Interceptor = if (active) LocalNetworkGuardInterceptor(mode, access) else PASS_THROUGH

    internal companion object {
        /** `Build.VERSION_CODES`-style level at which Android gates LAN traffic (targetSdk 37). */
        const val LOCAL_NETWORK_PERMISSION_SDK = 37

        val PASS_THROUGH = Interceptor { chain -> chain.proceed(chain.request()) }
    }
}

/**
 * Wraps the resolver chain (01 Interceptors): throws when every resolved address is a LAN address
 * and the host is not loopback; a mixed public/private answer passes, as does any host whose
 * addresses are all loopback.
 */
internal class LocalNetworkGuardDns(
    private val delegate: Dns,
    private val mode: LocalNetworkGuard.Mode,
    private val access: LocalNetworkAccess,
) : Dns {
    override fun lookup(hostname: String): List<InetAddress> {
        val addresses = delegate.lookup(hostname)
        if (bypassed() || addresses.isEmpty() || addresses.all { it.isLoopbackAddress }) return addresses
        if (addresses.all(::isLanAddress)) throw LocalNetworkUnsupportedException(hostname)
        return addresses
    }

    private fun bypassed() = mode == LocalNetworkGuard.Mode.SYNC && access.syncAllowed.value
}

/**
 * Catches LAN requests OkHttp's `Dns` never sees — IP-literal hosts (`RouteSelector` returns the
 * parsed address directly) and `.local` mDNS names (01 Interceptors). Known gap, per the doc: a
 * redirect hop to an IP-literal LAN host is not seen by application interceptors.
 */
internal class LocalNetworkGuardInterceptor(
    private val mode: LocalNetworkGuard.Mode,
    private val access: LocalNetworkAccess,
) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        if (bypassed()) return chain.proceed(chain.request())
        val host = chain.request().url.host
        if (host.endsWith(".local", ignoreCase = true)) throw LocalNetworkUnsupportedException(host)
        val literal = parseIpLiteral(host)
        if (literal != null && !literal.isLoopbackAddress && isLanAddress(literal)) {
            throw LocalNetworkUnsupportedException(host)
        }
        return chain.proceed(chain.request())
    }

    private fun bypassed() = mode == LocalNetworkGuard.Mode.SYNC && access.syncAllowed.value
}

/**
 * The guard's static local ranges (01 Interceptors): IPv4 `10/8`, `172.16/12`, `192.168/16`,
 * `169.254/16`; IPv6 `fc00::/7` (ULA), `fe80::/10` (link-local), plus IPv4-mapped IPv6. A
 * conservative approximation of Android's broader definition — a miss ends as a connect timeout.
 */
internal fun isLanAddress(address: InetAddress): Boolean {
    val bytes = address.address ?: return false
    return when (bytes.size) {
        IPV4_BYTES -> isLanV4(bytes, 0)
        IPV6_BYTES -> isLanV6(bytes)
        else -> false
    }
}

private const val IPV4_BYTES = 4
private const val IPV6_BYTES = 16
private const val V4_MAPPED_PREFIX_BYTES = 10
private const val V4_EMBEDDED_OFFSET = 12

/** The first [V4_EMBEDDED_OFFSET] bytes of NAT64's well-known prefix `64:ff9b::/96`. */
private val NAT64_PREFIX = intArrayOf(0x00, 0x64, 0xFF, 0x9B, 0, 0, 0, 0, 0, 0, 0, 0)

/** Byte 5 differs between `64:ff9b::/96` (0) and RFC 8215's local-use `64:ff9b:1::/96` (1). */
private const val NAT64_LOCAL_USE_BYTE_INDEX = 5
private const val NAT64_LOCAL_USE_BYTE_VALUE = 0x01
private const val MULTICAST_V4_FIRST_OCTET = 224
private const val MULTICAST_V6_PREFIX = 0xFF

private fun isLanV4(
    b: ByteArray,
    offset: Int,
): Boolean {
    val b0 = b[offset].toInt() and 0xFF
    val b1 = b[offset + 1].toInt() and 0xFF
    return b0 == 10 || (b0 == 172 && b1 in 16..31) || (b0 == 192 && b1 == 168) || (b0 == 169 && b1 == 254)
}

private fun isLanV6(b: ByteArray): Boolean {
    // An IPv4-mapped IPv6 address (::ffff:a.b.c.d) is judged by the mapped IPv4 address.
    val v4Mapped =
        (0 until V4_MAPPED_PREFIX_BYTES).all { b[it].toInt() == 0 } &&
            (b[V4_MAPPED_PREFIX_BYTES].toInt() and 0xFF) == 0xFF &&
            (b[V4_MAPPED_PREFIX_BYTES + 1].toInt() and 0xFF) == 0xFF
    if (v4Mapped) return isLanV4(b, V4_MAPPED_PREFIX_BYTES + 2)

    val b0 = b[0].toInt() and 0xFF
    val b1 = b[1].toInt() and 0xFF
    return (b0 and 0xFE) == 0xFC || (b0 == 0xFE && (b1 and 0xC0) == 0x80)
}

/**
 * The M7 pre-confirmation peer ranges (03 note 2026-11-02), wider than [isLanAddress]:
 * loopback and unspecified join RFC 1918, CGNAT `100.64/10`, link-local, ULA and the
 * IPv4-compatible and mapped forms, multicast, reserved IPv4 and limited broadcast.
 * `PreConfirmationPeerGuard` judges the connected peer's `InetAddress`,
 * so DNS answers and redirect targets cannot launder a local destination — and only marked
 * calls pay for it, so a typed LAN feed still fetches.
 */
fun isLocalPeerAddress(address: InetAddress): Boolean {
    if (address.isAnyLocalAddress || address.isLoopbackAddress) return true
    val bytes = address.address ?: return false
    return when (bytes.size) {
        IPV4_BYTES -> isLocalPeerV4(bytes, 0)
        IPV6_BYTES -> isLocalPeerV6(bytes)
        else -> false
    }
}

private fun isLocalPeerV4(
    b: ByteArray,
    offset: Int,
): Boolean {
    val b0 = b[offset].toInt() and 0xFF
    val b1 = b[offset + 1].toInt() and 0xFF
    return b0 == 0 || b0 == 10 || b0 == 127 || b0 >= MULTICAST_V4_FIRST_OCTET ||
        (b0 == 100 && b1 in 64..127) ||
        (b0 == 169 && b1 == 254) ||
        (b0 == 172 && b1 in 16..31) ||
        (b0 == 192 && b1 == 168)
}

private fun isLocalPeerV6(b: ByteArray): Boolean {
    val v4Mapped =
        (0 until V4_MAPPED_PREFIX_BYTES).all { b[it].toInt() == 0 } &&
            (b[V4_MAPPED_PREFIX_BYTES].toInt() and 0xFF) == 0xFF &&
            (b[V4_MAPPED_PREFIX_BYTES + 1].toInt() and 0xFF) == 0xFF
    // The deprecated ::/96 spelling also needs the embedded IPv4 classification.
    val v4Compatible = (0 until V4_EMBEDDED_OFFSET).all { b[it].toInt() == 0 }
    // A DNS64 resolver answers with NAT64's well-known prefix 64:ff9b::/96 (RFC 6052), and the
    // gateway forwards to the embedded IPv4 address, which may be on the LAN.
    val nat64 = NAT64_PREFIX.indices.all { (b[it].toInt() and 0xFF) == NAT64_PREFIX[it] }
    // RFC 8215 reserves 64:ff9b:1::/48 for local-use translation; its common /96 sub-prefix
    // keeps the embedded IPv4 in the last 32 bits, so the same byte offset applies.
    val nat64LocalUse =
        NAT64_PREFIX.indices.all { i ->
            (b[i].toInt() and 0xFF) ==
                if (i == NAT64_LOCAL_USE_BYTE_INDEX) NAT64_LOCAL_USE_BYTE_VALUE else NAT64_PREFIX[i]
        }
    if (v4Mapped || v4Compatible || nat64 || nat64LocalUse) return isLocalPeerV4(b, V4_EMBEDDED_OFFSET)

    val b0 = b[0].toInt() and 0xFF
    val b1 = b[1].toInt() and 0xFF
    return b0 == MULTICAST_V6_PREFIX || (b0 and 0xFE) == 0xFC || (b0 == 0xFE && (b1 and 0xC0) == 0x80)
}

/**
 * Parses an IP literal without a DNS lookup: `InetAddress.getByName` never leaves the machine for
 * a syntactically valid literal. `HttpUrl` hands us the normalized host (IPv6 uncompressed and
 * bracket-free, a `%zone` suffix possible).
 */
private fun parseIpLiteral(host: String): InetAddress? {
    if (':' in host) return runCatching { InetAddress.getByName(host.substringBefore('%')) }.getOrNull()
    val parts = host.split('.')
    val isV4 =
        parts.size == IPV4_PARTS &&
            parts.all { part ->
                part.isNotEmpty() && part.length <= IPV4_PART_DIGITS && part.all(Char::isDigit) && part.toInt() <= 255
            }
    if (!isV4) return null
    return runCatching { InetAddress.getByName(host) }.getOrNull()
}

private const val IPV4_PARTS = 4
private const val IPV4_PART_DIGITS = 3
