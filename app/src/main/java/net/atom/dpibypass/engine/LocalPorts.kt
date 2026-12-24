package net.atom.dpibypass.engine

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket

/**
 * Motorun ve yönlendiricinin telefon içinde dinlediği kapılar. Olağan hâlde 1080 ve
 * 1081'dir; başka bir uygulama (ör. ByeDPI) bunları tutuyorsa boş bir kapı seçilir.
 * Eskiden motor açılamıyor, uygulama yine de "Bağlı" diyor ve internet kesiliyordu.
 */
object LocalPorts {
    const val PROXY = 1080
    const val ROUTER = 1081

    @Volatile var proxy = PROXY
        private set

    @Volatile var router = ROUTER
        private set

    /** Bağlanmadan hemen önce, motor kapalıyken çağrılır. */
    fun choose(free: (Int) -> Boolean = ::isFree, any: () -> Int = ::anyFree) {
        proxy = if (free(PROXY)) PROXY else any()
        router = if (proxy != ROUTER && free(ROUTER)) ROUTER else generateSequence(any).first { it != proxy }
    }

    private val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))

    internal fun isFree(port: Int): Boolean = runCatching {
        ServerSocket().use { it.reuseAddress = true; it.bind(InetSocketAddress(loopback, port)) }
    }.isSuccess

    private fun anyFree(): Int = ServerSocket(0, 1, loopback).use { it.localPort }
}
