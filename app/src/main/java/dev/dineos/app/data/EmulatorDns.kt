package dev.dineos.app.data

import okhttp3.Dns
import java.net.InetAddress

/** The emulator's name for the dev machine's loopback. */
const val EMULATOR_HOST = "10.0.2.2"

/** Local dev only. The API signs photo upload URLs for `localhost:8333` (that is the address a
 * browser on the dev machine can reach), and the host is part of the signature, so the URL cannot
 * be rewritten. Inside the emulator `localhost` is the emulator itself, so the upload was refused
 * and retried forever ("Sending 1 photo") unless `adb reverse tcp:8333 tcp:8333` had been run, and
 * that is lost whenever adb restarts. Resolving `localhost` to the dev machine keeps the URL and
 * its Host header as signed. Only when the app's own API is the emulator alias, so a release build
 * (https API) and a phone using adb reverse are untouched. */
class EmulatorDns(private val apiHost: String, private val system: Dns = Dns.SYSTEM) : Dns {
    override fun lookup(hostname: String): List<InetAddress> =
        if (apiHost == EMULATOR_HOST && hostname == "localhost") system.lookup(EMULATOR_HOST) else system.lookup(hostname)
}
