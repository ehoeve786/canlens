package com.ehoeve.canlens.core

/**
 * Which network a recordings upload may use. No Android types: the app turns [jobRequest] into the
 * JobScheduler request and [choose] into the socket it binds.
 *
 * Cellular is off unless the user allows it. When it is on, a VPN is used if one is up (so the
 * upload is not sent outside it); otherwise a validated unmetered Wi-Fi network; otherwise the
 * job's own network. Roaming is left out: the job asks for a network that is not roaming, and a
 * roaming network is never chosen.
 */
object UploadRoute {
    /** Settings › Recordings upload › Allow uploads over cellular. Off keeps today's Wi-Fi rule. */
    const val ALLOW_CELLULAR_DEFAULT = false

    /**
     * What the job asks Android for. [wifiOnly] false means any transport.
     * [notVpn] is the request builder's default; cellular uploads clear it so a VPN can be used.
     */
    data class JobRequest(
        val internet: Boolean,
        val validated: Boolean,
        val notMetered: Boolean,
        val notRoaming: Boolean,
        val wifiOnly: Boolean,
        val notVpn: Boolean,
    )

    /** Unmetered Wi-Fi, as the job is scheduled when cellular is not allowed. */
    val WIFI_ONLY = JobRequest(internet = true, validated = false, notMetered = true, notRoaming = false, wifiOnly = true, notVpn = true)

    /** Any validated network that is not roaming, including a VPN. [choose] then prefers Wi-Fi over cellular. */
    val ANY_VALIDATED = JobRequest(internet = true, validated = true, notMetered = false, notRoaming = true, wifiOnly = false, notVpn = false)

    fun jobRequest(allowCellular: Boolean): JobRequest = if (allowCellular) ANY_VALIDATED else WIFI_ONLY

    /**
     * One network the phone has. [id] is the platform handle.
     * [roaming] is the lack of the not-roaming capability.
     */
    data class Network(
        val id: Long,
        val wifi: Boolean = false,
        val cellular: Boolean = false,
        val vpn: Boolean = false,
        val internet: Boolean = false,
        val validated: Boolean = false,
        val unmetered: Boolean = false,
        val roaming: Boolean = false,
    )

    enum class Bind { NONE, JOB, NETWORK }

    /** [networkId] is set when [bind] is [Bind.NETWORK]: sockets go on that network, not the job's. */
    data class Choice(val bind: Bind, val networkId: Long? = null) {
        val uploads: Boolean get() = bind != Bind.NONE
    }

    /**
     * [jobNetworkId] is the network the job was given. Null does not upload: the process default
     * can be some other network, and this will not use it.
     *
     * Wi-Fi only: the job's network when it is unmetered Wi-Fi. An empty [networks] list trusts the
     * job's request (it already asked for that). Cellular allowed: a usable VPN if one is up, else
     * validated unmetered Wi-Fi that is not roaming, else the job's network when it has internet,
     * is validated, and is not roaming.
     */
    fun choose(allowCellular: Boolean, networks: List<Network>, jobNetworkId: Long?): Choice {
        if (jobNetworkId == null) return Choice(Bind.NONE)
        if (!allowCellular) return wifiOnly(networks, jobNetworkId)
        networks.firstOrNull { it.vpn && usable(it) }?.let { return bind(it, jobNetworkId) }
        preferredWifi(networks)?.let { return bind(it, jobNetworkId) }
        val job = networks.firstOrNull { it.id == jobNetworkId }
        // Capabilities could not be read: the job request already required a validated, non-roaming network.
        if (job == null) return Choice(Bind.JOB)
        return if (usable(job)) Choice(Bind.JOB) else Choice(Bind.NONE)
    }

    private fun bind(network: Network, jobNetworkId: Long) =
        if (network.id == jobNetworkId) Choice(Bind.JOB) else Choice(Bind.NETWORK, network.id)

    private fun wifiOnly(networks: List<Network>, jobNetworkId: Long): Choice {
        if (networks.isEmpty()) return Choice(Bind.JOB)
        val job = networks.firstOrNull { it.id == jobNetworkId } ?: return Choice(Bind.JOB)
        return if (job.wifi && job.internet && job.unmetered) Choice(Bind.JOB) else Choice(Bind.NONE)
    }

    /** Validated, unmetered, not roaming. A metered hotspot is not preferred over cellular. */
    private fun preferredWifi(networks: List<Network>): Network? =
        networks.firstOrNull { it.wifi && !it.vpn && it.internet && it.validated && it.unmetered && !it.roaming }

    private fun usable(n: Network) = n.internet && n.validated && !n.roaming
}
