package org.thoughtcrime.securesms.net

import okhttp3.Dns
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import javax.net.SocketFactory

object Networking {

  @JvmStatic
  var isEnabled: Boolean = false

  @JvmStatic
  val socketFactory: SocketFactory = ProxySocketFactory {
    ensureNetworkEnabled()
    proxy.also { validateProxyAddress(it) }
  }

  @JvmStatic
  var socksProxy: SocksProxy? = null

  /**
   * VEILD: Reports whether this app's traffic currently goes through a VPN. When no SOCKS
   * proxy is set, connections are only allowed while this returns true; otherwise all
   * traffic is sent to [DUMMY_PROXY] and fails. Unset means "no VPN" (fail closed).
   */
  @JvmStatic
  @Volatile
  var vpnChecker: (() -> Boolean)? = null

  @JvmStatic
  fun isDirectConnectionAllowed(): Boolean = runCatching { vpnChecker?.invoke() ?: false }.getOrDefault(false)

  /**
   * A SOCKS [Proxy] instance pointing to the "discard" service on localhost (port 9),
   * effectively a black hole for outgoing network traffic.
   */
  @JvmStatic
  val DUMMY_PROXY = Proxy(Proxy.Type.SOCKS, InetSocketAddress.createUnresolved("localhost", 9))

  /**
   * Retrieves the current proxy configuration.
   *
   * It checks if a proxy is configured and attempts to create a [Proxy] instance
   * using the specified socket address. If the address is invalid or unavailable,
   * it defaults to [DUMMY_PROXY] to prevent IP leaks.
   *
   * If no proxy is configured, it returns [Proxy.NO_PROXY] to indicate direct
   * connection without a proxy.
   */
  @JvmStatic
  val proxy: Proxy
    get() {
      // VEILD: No proxy means the system VPN must be up, or nothing connects.
      val currentSocksProxy = socksProxy ?: return if (isDirectConnectionAllowed()) Proxy.NO_PROXY else DUMMY_PROXY
      return currentSocksProxy.makeProxy() ?: DUMMY_PROXY
    }

  @JvmStatic
  val proxySelectorForSocks = object : ProxySelector() {
    private val systemDefault = getDefault()

    override fun select(uri: URI?): List<Proxy> {
      return if (socksProxy != null) {
        // Do not chain to system proxy if SOCKS proxy is selected
        listOf(Proxy.NO_PROXY)
      } else {
        systemDefault.select(uri)
      }
    }

    override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) =
      systemDefault.connectFailed(uri, sa, ioe)
  }

  @JvmStatic
  val dns: Dns = DnsProxyAware()

  private fun ensureNetworkEnabled() {
    if (!isEnabled) throw IOException("Network is disabled")
  }

  private fun validateProxyAddress(proxy: Proxy) {
    if (proxy == DUMMY_PROXY) {
      if (socksProxy == null) throw IOException("No VPN active: Veil'd only connects through a VPN or proxy")
      throw IOException("Proxy socket address not available yet")
    }
  }

  private class DnsProxyAware : Dns {
    private val cloudflare: Dns = DohClient("https://1.1.1.1/dns-query", socketFactory, proxySelectorForSocks)
    private val quad9: Dns = DohClient("https://9.9.9.9/dns-query", socketFactory, proxySelectorForSocks)

    private val systemDnsResolver: Dns = SequentialDns(Dns.SYSTEM, cloudflare, quad9)
    private val dohDnsResolver: Dns = SequentialDns(cloudflare, quad9)

    override fun lookup(hostname: String): List<InetAddress> {
      ensureNetworkEnabled()
      return if (socksProxy == null) {
        // VEILD: Never resolve names outside the VPN.
        if (!isDirectConnectionAllowed()) throw java.net.UnknownHostException("No VPN active")
        systemDnsResolver.lookup(hostname)
      } else {
        dohDnsResolver.lookup(hostname)
      }
    }
  }
}
