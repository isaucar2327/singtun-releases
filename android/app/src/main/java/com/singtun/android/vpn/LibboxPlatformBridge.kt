package com.singtun.android.vpn

import android.content.Context
import android.net.ConnectivityManager
import android.net.InetAddresses
import android.net.IpPrefix
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.Process
import android.system.OsConstants
import android.util.Log
import io.nekohasekai.libbox.BridgeOptions
import io.nekohasekai.libbox.BridgeSession
import io.nekohasekai.libbox.ConnectionOwner
import io.nekohasekai.libbox.ExchangeContext
import io.nekohasekai.libbox.InterfaceUpdateListener
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.LocalDNSTransport
import io.nekohasekai.libbox.NetworkInterface
import io.nekohasekai.libbox.NetworkInterfaceIterator
import io.nekohasekai.libbox.NeighborUpdateListener
import io.nekohasekai.libbox.Notification
import io.nekohasekai.libbox.PlatformInterface
import io.nekohasekai.libbox.PlatformUser
import io.nekohasekai.libbox.ShellSession
import io.nekohasekai.libbox.StringIterator
import io.nekohasekai.libbox.TunOptions
import io.nekohasekai.libbox.WIFIState
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.UnknownHostException
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

private class ListStringIterator(private val items: List<String>) : StringIterator {
    private var index = 0
    override fun hasNext(): Boolean = index < items.size
    override fun len(): Int = items.size
    override fun next(): String = items[index++]
}

private class ListNetworkInterfaceIterator(private val items: List<NetworkInterface>) : NetworkInterfaceIterator {
    private var index = 0
    override fun hasNext(): Boolean = index < items.size
    override fun next(): NetworkInterface = items[index++]
}

class LibboxPlatformBridge(
    private val vpnService: SingTunVpnService
) : PlatformInterface {

    companion object {
        private const val TAG = "SingTunBridge"
        private const val LINK_PROPS_DEBOUNCE_MS = 400L
        private const val MAX_UID_CACHE_SIZE = 512
    }

    private data class TrackedNetworkState(
        val caps: NetworkCapabilities?,
        val linkProps: LinkProperties?
    )

    private val connectivity = vpnService.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val monitorThread = HandlerThread("SingTunNetMonitor").apply {
        isDaemon = true
        start()
    }
    private val monitorHandler = Handler(monitorThread.looper)
    private val tunLock = Any()
    private val callbackLock = Any()
    private val interfaceLock = Any()
    private val monitorGeneration = AtomicLong(0L)
    private val trackedNetworks = ConcurrentHashMap<Network, TrackedNetworkState>()
    private val lastCapsSigByNetwork = ConcurrentHashMap<Network, Int>()
    private val uidPackagesCache = ConcurrentHashMap<Int, List<String>>()

    @Volatile
    private var packageRulesActive: Boolean = false

    @Volatile
    private var activeNetwork: Network? = null

    @Volatile
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    private var pendingLinkPropsRunnable: Runnable? = null

    private var lastNotifiedIfName: String? = null
    private var lastNotifiedIfIndex: Int = -1
    private var lastNotifiedExpensive: Boolean = false

    fun updatePackageRulesState(active: Boolean) {
        uidPackagesCache.clear()
        packageRulesActive = active
    }

    @Volatile
    var tunPfd: ParcelFileDescriptor? = null
        private set

    fun closeTunPfd() {
        synchronized(tunLock) {
            runCatching { tunPfd?.close() }
            tunPfd = null
        }
    }

    fun unregisterMonitor() {
        synchronized(callbackLock) {
            monitorGeneration.incrementAndGet()
            pendingLinkPropsRunnable?.let { monitorHandler.removeCallbacks(it) }
            pendingLinkPropsRunnable = null
            networkCallback?.let { cb ->
                runCatching { connectivity.unregisterNetworkCallback(cb) }
            }
            networkCallback = null
            trackedNetworks.clear()
            lastCapsSigByNetwork.clear()
        }
        activeNetwork = null
        synchronized(interfaceLock) {
            lastNotifiedIfName = null
            lastNotifiedIfIndex = -1
            lastNotifiedExpensive = false
        }
    }

    fun close() {
        unregisterMonitor()
        closeTunPfd()
        uidPackagesCache.clear()
        runCatching { monitorThread.quitSafely() }
    }

    private fun isPhysicalInternetNetwork(
        network: Network?,
        caps: NetworkCapabilities? = network?.let { runCatching { connectivity.getNetworkCapabilities(it) }.getOrNull() }
    ): Boolean {
        if (network == null || caps == null) return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
    }

    private fun scorePhysicalNetwork(
        network: Network,
        caps: NetworkCapabilities?,
        linkProps: LinkProperties?
    ): Int {
        if (!isPhysicalInternetNetwork(network, caps) || caps == null) return -1
        var score = 0
        if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) score += 1000
        if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)) score += 200
        score += when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> 100
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> 50
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> 10
            else -> 1
        }
        if (!linkProps?.interfaceName.isNullOrBlank()) score += 5
        return score
    }

    @Suppress("DEPRECATION")
    private fun findBestPhysicalNetwork(exclude: Network? = null): Network? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S && trackedNetworks.isNotEmpty()) {
            var bestNet: Network? = null
            var bestScore = -1
            for ((net, state) in trackedNetworks) {
                if (net == exclude) continue
                val caps = state.caps ?: runCatching { connectivity.getNetworkCapabilities(net) }.getOrNull()
                val lp = state.linkProps ?: runCatching { connectivity.getLinkProperties(net) }.getOrNull()
                val score = scorePhysicalNetwork(net, caps, lp)
                if (score > bestScore) {
                    bestScore = score
                    bestNet = net
                }
            }
            if (bestNet != null) return bestNet
        }

        val allNets = runCatching { connectivity.allNetworks }.getOrNull() ?: return null
        var bestNet: Network? = null
        var bestScore = -1
        for (net in allNets) {
            if (net == exclude) continue
            val caps = runCatching { connectivity.getNetworkCapabilities(net) }.getOrNull()
            val lp = runCatching { connectivity.getLinkProperties(net) }.getOrNull()
            val score = scorePhysicalNetwork(net, caps, lp)
            if (score > bestScore) {
                bestScore = score
                bestNet = net
            }
        }
        return bestNet
    }

    private fun resolveActivePhysicalNetwork(): Network? {
        val cached = activeNetwork
        if (isPhysicalInternetNetwork(cached)) return cached
        val sysActive = runCatching { connectivity.activeNetwork }.getOrNull()
        if (isPhysicalInternetNetwork(sysActive)) return sysActive
        return findBestPhysicalNetwork()
    }

    private fun updateVpnUnderlyingNetwork(network: Network?) {
        synchronized(tunLock) {
            updateVpnUnderlyingNetworkLocked(network)
        }
    }

    private fun updateVpnUnderlyingNetworkLocked(network: Network?) {
        if (tunPfd == null) return
        // Android VpnService contract: emptyArray() means offline (no underlying network),
        // whereas null means "follow system default network".
        val targets = network?.let { arrayOf(it) } ?: emptyArray()
        val applied = runCatching { vpnService.setUnderlyingNetworks(targets) }
            .onFailure { Log.w(TAG, "setUnderlyingNetworks failed: ${it.message}") }
            .getOrDefault(false)
        if (!applied && network != null) {
            Log.w(TAG, "vpnService.setUnderlyingNetworks returned false for network=$network")
        }
    }

    override fun usePlatformAutoDetectInterfaceControl(): Boolean = true

    override fun autoDetectInterfaceControl(fd: Int) {
        if (fd < 0) {
            val msg = "Geçersiz soket fd: $fd"
            Log.e(TAG, msg)
            throw IllegalArgumentException(msg)
        }
        val protected = runCatching { vpnService.protect(fd) }
            .onFailure { ex -> Log.e(TAG, "vpnService.protect($fd) threw", ex) }
            .getOrDefault(false)
        if (!protected) {
            val msg = "protect($fd) başarısız oldu"
            Log.e(TAG, msg)
            throw IllegalStateException(msg)
        }
    }

    override fun openTun(options: TunOptions): Int {
        if (VpnService.prepare(vpnService) != null) {
            throw IllegalStateException("VPN izni verilmemiş")
        }

        val builder = vpnService.Builder().apply {
            setSession("SingTun")
            if (options.mtu > 0) setMtu(options.mtu)

            var hasIpv6 = false
            val v4Addrs = options.inet4Address
            while (v4Addrs.hasNext()) {
                val p = v4Addrs.next()
                addAddress(p.address(), p.prefix())
            }
            val v6Addrs = options.inet6Address
            while (v6Addrs.hasNext()) {
                val p = v6Addrs.next()
                addAddress(p.address(), p.prefix())
                hasIpv6 = true
            }

            if (options.autoRoute) {
                var addedV4Route = false
                val v4Routes = options.inet4RouteAddress
                while (v4Routes.hasNext()) {
                    val p = v4Routes.next()
                    addRoute(p.address(), p.prefix())
                    addedV4Route = true
                }
                if (!addedV4Route) {
                    addRoute("0.0.0.0", 0)
                }

                var addedV6Route = false
                val v6Routes = options.inet6RouteAddress
                while (v6Routes.hasNext()) {
                    val p = v6Routes.next()
                    addRoute(p.address(), p.prefix())
                    addedV6Route = true
                }
                if (!addedV6Route && hasIpv6) {
                    addRoute("::", 0)
                }

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    val ex4 = options.inet4RouteExcludeAddress
                    while (ex4.hasNext()) {
                        val p = ex4.next()
                        runCatching {
                            excludeRoute(IpPrefix(InetAddress.getByName(p.address()), p.prefix()))
                        }
                    }
                    val ex6 = options.inet6RouteExcludeAddress
                    while (ex6.hasNext()) {
                        val p = ex6.next()
                        runCatching {
                            excludeRoute(IpPrefix(InetAddress.getByName(p.address()), p.prefix()))
                        }
                    }
                }
            }

            var addedDns = false
            val dnsServers = options.dnsServerAddress
            while (dnsServers.hasNext()) {
                val addr = dnsServers.next()
                if (addr.isNotBlank()) {
                    addDnsServer(addr)
                    addedDns = true
                }
            }
            if (!addedDns) {
                addDnsServer("172.19.0.2")
            }

            // Exclude our own app package to prevent VPN routing loops
            try {
                addDisallowedApplication(vpnService.packageName)
            } catch (ex: Exception) {
                Log.e(TAG, "addDisallowedApplication failed for ${vpnService.packageName}", ex)
                throw IllegalStateException("Uygulama döngü koruması uygulanamadı", ex)
            }
            val excluded = options.excludePackage
            while (excluded.hasNext()) {
                val pkg = excluded.next()
                if (pkg.isNotBlank() && pkg != vpnService.packageName) {
                    runCatching { addDisallowedApplication(pkg) }
                }
            }
        }

        synchronized(tunLock) {
            val oldPfd = tunPfd
            val underlyingAtEstablish = resolveActivePhysicalNetwork()
            if (underlyingAtEstablish == null) {
                Log.w(TAG, "No validated physical activeNetwork found during openTun; setting empty underlying networks")
            }
            builder.setUnderlyingNetworks(underlyingAtEstablish?.let { arrayOf(it) } ?: emptyArray())
            val pfd = builder.establish()
                ?: throw IllegalStateException("TUN arayüzü (VpnService.Builder.establish) başlatılamadı")
            tunPfd = pfd
            if (oldPfd != null && oldPfd !== pfd) {
                runCatching { oldPfd.close() }
            }
            return pfd.fd
        }
    }

    override fun localDNSTransport(): LocalDNSTransport = object : LocalDNSTransport {
        override fun raw(): Boolean = false

        override fun lookup(ctx: ExchangeContext, network: String, domain: String) {
            try {
                val cleanDomain = domain.trimEnd('.')
                val all = resolveActivePhysicalNetwork()?.getAllByName(cleanDomain)
                    ?: InetAddress.getAllByName(cleanDomain)
                val filtered = all.filter { addr ->
                    when (network) {
                        "ip4" -> addr is Inet4Address
                        "ip6" -> addr is Inet6Address
                        else -> true
                    }
                }.mapNotNull { it.hostAddress?.substringBefore('%') }

                if (all.isEmpty()) {
                    ctx.errorCode(3) // NXDOMAIN
                } else if (filtered.isEmpty()) {
                    // Domain exists for another address family (e.g. IPv4-only queried for AAAA)
                    ctx.success("")
                } else {
                    ctx.success(filtered.joinToString("\n"))
                }
            } catch (_: UnknownHostException) {
                ctx.errorCode(3) // NXDOMAIN
            } catch (_: Exception) {
                ctx.errnoCode(OsConstants.EAI_AGAIN)
            }
        }

        override fun exchange(ctx: ExchangeContext, message: ByteArray) {
            ctx.errnoCode(OsConstants.ENOSYS)
        }
    }

    private fun capsSignature(caps: NetworkCapabilities): Int {
        var mask = 0
        if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) mask = mask or (1 shl 0)
        if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) mask = mask or (1 shl 1)
        if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) mask = mask or (1 shl 2)
        if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)) mask = mask or (1 shl 3)
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) mask = mask or (1 shl 4)
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) mask = mask or (1 shl 5)
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) mask = mask or (1 shl 6)
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) mask = mask or (1 shl 7)
        return mask
    }

    private fun cancelPendingLinkProps() {
        synchronized(callbackLock) {
            pendingLinkPropsRunnable?.let { monitorHandler.removeCallbacks(it) }
            pendingLinkPropsRunnable = null
        }
    }

    override fun startDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
        if (!monitorThread.isAlive) return
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()

        val gen: Long
        val callback: ConnectivityManager.NetworkCallback
        synchronized(callbackLock) {
            pendingLinkPropsRunnable?.let { monitorHandler.removeCallbacks(it) }
            pendingLinkPropsRunnable = null
            networkCallback?.let { oldCb ->
                runCatching { connectivity.unregisterNetworkCallback(oldCb) }
            }
            networkCallback = null
            trackedNetworks.clear()
            lastCapsSigByNetwork.clear()
            gen = monitorGeneration.incrementAndGet()

            callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    if (monitorGeneration.get() != gen) return
                    cancelPendingLinkProps()
                    handlePhysicalNetworkUpdate(network, listener)
                }

                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    if (monitorGeneration.get() != gen) return
                    val newSig = capsSignature(caps)
                    val prevSig = lastCapsSigByNetwork.put(network, newSig)
                    if (prevSig != null && prevSig == newSig) return
                    cancelPendingLinkProps()
                    handlePhysicalNetworkUpdate(network, listener, caps = caps)
                }

                override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                    if (monitorGeneration.get() != gen) return
                    val runnable = Runnable {
                        if (monitorGeneration.get() != gen) return@Runnable
                        handlePhysicalNetworkUpdate(network, listener, linkProps = linkProperties)
                    }
                    synchronized(callbackLock) {
                        if (monitorGeneration.get() != gen) return
                        pendingLinkPropsRunnable?.let { monitorHandler.removeCallbacks(it) }
                        pendingLinkPropsRunnable = runnable
                        monitorHandler.postDelayed(runnable, LINK_PROPS_DEBOUNCE_MS)
                    }
                }

                override fun onLost(network: Network) {
                    if (monitorGeneration.get() != gen) return
                    cancelPendingLinkProps()
                    trackedNetworks.remove(network)
                    lastCapsSigByNetwork.remove(network)
                    if (activeNetwork != network) return
                    val fallback = findBestPhysicalNetwork(exclude = network)
                    activeNetwork = fallback
                    updateVpnUnderlyingNetwork(fallback)
                    if (fallback != null) {
                        notifyInterface(fallback, listener)
                    } else {
                        synchronized(interfaceLock) {
                            lastNotifiedIfName = null
                            lastNotifiedIfIndex = -1
                            lastNotifiedExpensive = false
                        }
                        listener.updateDefaultInterface("", -1, false, false)
                    }
                }
            }

            networkCallback = callback
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                connectivity.registerBestMatchingNetworkCallback(request, callback, monitorHandler)
            } else {
                connectivity.registerNetworkCallback(request, callback, monitorHandler)
            }
        }

        resolveActivePhysicalNetwork()?.let { net ->
            if (monitorGeneration.get() == gen) {
                activeNetwork = net
                updateVpnUnderlyingNetwork(net)
                notifyInterface(net, listener)
            }
        }
    }

    private fun handlePhysicalNetworkUpdate(
        network: Network,
        listener: InterfaceUpdateListener,
        caps: NetworkCapabilities? = runCatching { connectivity.getNetworkCapabilities(network) }.getOrNull(),
        linkProps: LinkProperties? = runCatching { connectivity.getLinkProperties(network) }.getOrNull()
    ) {
        if (!isPhysicalInternetNetwork(network, caps)) {
            trackedNetworks.remove(network)
            return
        }

        val targetNetwork: Network
        val targetCaps: NetworkCapabilities?
        val targetLinkProps: LinkProperties?

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            val prev = trackedNetworks[network]
            val mergedCaps = caps ?: prev?.caps
            val mergedProps = linkProps ?: prev?.linkProps
            trackedNetworks[network] = TrackedNetworkState(mergedCaps, mergedProps)
            val best = findBestPhysicalNetwork() ?: network
            targetNetwork = best
            if (best == network) {
                targetCaps = mergedCaps
                targetLinkProps = mergedProps
            } else {
                val bestState = trackedNetworks[best]
                targetCaps = bestState?.caps ?: runCatching { connectivity.getNetworkCapabilities(best) }.getOrNull()
                targetLinkProps = bestState?.linkProps ?: runCatching { connectivity.getLinkProperties(best) }.getOrNull()
            }
        } else {
            targetNetwork = network
            targetCaps = caps
            targetLinkProps = linkProps
        }

        val changedNetwork = activeNetwork != targetNetwork
        activeNetwork = targetNetwork
        if (changedNetwork) {
            updateVpnUnderlyingNetwork(targetNetwork)
        }
        notifyInterface(targetNetwork, listener, targetCaps, targetLinkProps)
    }

    private fun resolveInterfaceIndex(ifName: String): Int {
        val direct = runCatching { java.net.NetworkInterface.getByName(ifName)?.index ?: 0 }.getOrDefault(0)
        if (direct > 0) return direct
        val all = runCatching { Collections.list(java.net.NetworkInterface.getNetworkInterfaces()) }
            .getOrDefault(emptyList())
        return all.firstOrNull { it.name == ifName }?.index ?: 0
    }

    private fun notifyInterface(
        network: Network,
        listener: InterfaceUpdateListener,
        caps: NetworkCapabilities? = runCatching { connectivity.getNetworkCapabilities(network) }.getOrNull(),
        linkProps: LinkProperties? = runCatching { connectivity.getLinkProperties(network) }.getOrNull()
    ) {
        val ifName = linkProps?.interfaceName?.takeIf { it.isNotBlank() } ?: return
        val isExpensive = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == false
        synchronized(interfaceLock) {
            if (ifName == lastNotifiedIfName &&
                lastNotifiedIfIndex > 0 &&
                isExpensive == lastNotifiedExpensive
            ) {
                return
            }
        }
        val ifIndex = resolveInterfaceIndex(ifName)
        if (ifIndex <= 0) return
        synchronized(interfaceLock) {
            if (ifName == lastNotifiedIfName &&
                ifIndex == lastNotifiedIfIndex &&
                isExpensive == lastNotifiedExpensive
            ) {
                return
            }
            lastNotifiedIfName = ifName
            lastNotifiedIfIndex = ifIndex
            lastNotifiedExpensive = isExpensive
        }
        listener.updateDefaultInterface(ifName, ifIndex, isExpensive, false)
    }

    override fun closeDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
        unregisterMonitor()
    }

    @Suppress("DEPRECATION")
    override fun getInterfaces(): NetworkInterfaceIterator {
        val result = mutableListOf<NetworkInterface>()
        val javaIfaces = runCatching {
            Collections.list(java.net.NetworkInterface.getNetworkInterfaces())
        }.getOrDefault(emptyList())

        val physicalMetaByName = mutableMapOf<String, Pair<NetworkCapabilities?, LinkProperties?>>()
        val allNets = runCatching { connectivity.allNetworks }.getOrNull().orEmpty()
        for (net in allNets) {
            val caps = runCatching { connectivity.getNetworkCapabilities(net) }.getOrNull() ?: continue
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            ) {
                continue
            }
            val lp = runCatching { connectivity.getLinkProperties(net) }.getOrNull() ?: continue
            val lpName = lp.interfaceName?.takeIf { it.isNotBlank() } ?: continue
            physicalMetaByName[lpName] = caps to lp
        }

        for (iface in javaIfaces) {
            if (iface.index <= 0 || iface.name.isNullOrBlank()) continue
            if (runCatching { iface.isLoopback }.getOrDefault(false)) continue

            val addrs = iface.interfaceAddresses.mapNotNull { ia ->
                val addr = ia.address ?: return@mapNotNull null
                val rawIp = addr.hostAddress?.substringBefore('%') ?: return@mapNotNull null
                val prefixLen = ia.networkPrefixLength.toInt()
                val maxPrefix = if (addr is Inet4Address) 32 else 128
                if (prefixLen !in 0..maxPrefix) return@mapNotNull null
                "$rawIp/$prefixLen"
            }
            if (addrs.isEmpty()) continue

            val meta = physicalMetaByName[iface.name]
            val caps = meta?.first
            val lp = meta?.second
            val dnsServers = lp?.dnsServers
                ?.mapNotNull { it.hostAddress?.substringBefore('%')?.takeIf(String::isNotBlank) }
                .orEmpty()

            val inferredType = when {
                caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true -> Libbox.InterfaceTypeWIFI
                caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true -> Libbox.InterfaceTypeCellular
                caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true -> Libbox.InterfaceTypeEthernet
                iface.name.startsWith("wlan") || iface.name.startsWith("swlan") -> Libbox.InterfaceTypeWIFI
                iface.name.startsWith("rmnet") || iface.name.startsWith("ccmni") ||
                    iface.name.startsWith("pdp") || iface.name.startsWith("wwan") ||
                    iface.name.startsWith("clat") -> Libbox.InterfaceTypeCellular
                iface.name.startsWith("eth") -> Libbox.InterfaceTypeEthernet
                else -> Libbox.InterfaceTypeOther
            }
            val isMetered = when {
                caps != null -> !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                else -> inferredType == Libbox.InterfaceTypeCellular
            }

            val item = NetworkInterface().apply {
                index = iface.index
                name = iface.name
                mtu = runCatching { iface.mtu }.getOrDefault(1500).takeIf { it > 0 } ?: 1500
                addresses = ListStringIterator(addrs)
                var f = 0
                if (runCatching { iface.isUp }.getOrDefault(false)) f = f or 0x1 or 0x40
                if (runCatching { iface.isPointToPoint }.getOrDefault(false)) f = f or 0x10
                if (runCatching { iface.supportsMulticast() }.getOrDefault(false)) f = f or 0x1000
                flags = f
                type = inferredType
                dnsServer = ListStringIterator(dnsServers)
                gateway = ListStringIterator(emptyList())
                metered = isMetered
            }
            result.add(item)
        }
        return ListNetworkInterfaceIterator(result)
    }

    override fun findConnectionOwner(
        ipProtocol: Int,
        sourceAddress: String,
        sourcePort: Int,
        destinationAddress: String,
        destinationPort: Int
    ): ConnectionOwner {
        val owner = ConnectionOwner()
        if (!packageRulesActive || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return owner
        return runCatching {
            val srcAddr = InetAddresses.parseNumericAddress(sourceAddress)
            val dstAddr = InetAddresses.parseNumericAddress(destinationAddress)
            val src = InetSocketAddress(srcAddr, sourcePort)
            val dst = InetSocketAddress(dstAddr, destinationPort)
            val uid = connectivity.getConnectionOwnerUid(ipProtocol, src, dst)
            if (uid != Process.INVALID_UID && uid >= 0) {
                owner.userId = uid
                val pkgs = uidPackagesCache[uid] ?: run {
                    val resolved = vpnService.packageManager.getPackagesForUid(uid)
                        ?.filter { it.isNotBlank() }
                        .orEmpty()
                    if (uidPackagesCache.size >= MAX_UID_CACHE_SIZE) {
                        uidPackagesCache.clear()
                    }
                    uidPackagesCache[uid] = resolved
                    resolved
                }
                if (pkgs.isNotEmpty()) {
                    owner.setAndroidPackageNames(ListStringIterator(pkgs))
                }
            }
            owner
        }.getOrElse { owner }
    }

    override fun underNetworkExtension(): Boolean = false
    override fun includeAllNetworks(): Boolean = false
    override fun readWIFIState(): WIFIState? = null
    override fun clearDNSCache() {}
    override fun sendNotification(notification: Notification) {}
    override fun cancelNotification(identifier: String, typeID: Int) {}
    override fun startNeighborMonitor(listener: NeighborUpdateListener) {}
    override fun closeNeighborMonitor(listener: NeighborUpdateListener) {}
    override fun registerMyInterface(name: String) {}
    override fun usePlatformShell(): Boolean = false
    override fun checkPlatformShell() {}
    override fun openShellSession(
        user: PlatformUser,
        command: String,
        environ: StringIterator,
        term: String,
        rows: Int,
        cols: Int
    ): ShellSession = throw UnsupportedOperationException("Shell disabled")
    override fun lookupSFTPServer(): String = ""
    override fun lookupUser(username: String): PlatformUser = throw UnsupportedOperationException("User lookup disabled")
    override fun readSystemSSHHostKey(): String = ""
    override fun tailscaleHostname(): String = ""
    override fun usePlatformBridge(): Boolean = false
    override fun createBridge(options: BridgeOptions): BridgeSession = throw UnsupportedOperationException("Bridge disabled")
}
