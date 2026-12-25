package net.atom.dpibypass.vpn

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Bağlan/Kes komutlarını GELDİKLERİ SIRAYLA, birer birer çalıştırır.
 *
 * Her komut kendinden öncekinin bitmesini bekler; öncekiler iptal edilmiş olsa bile
 * sıra bozulmaz. Eskiden yalnız bir kilit vardı ve hızlıca Bağlan → Kes → Bağlan
 * denince ikinci "Bağlan" kilidi "Kes"ten önce alabiliyor, telefon bağlantısız ama
 * bildirimi asılı kalıyordu.
 *
 * Tek iş parçacığından (servisin ana iş parçacığı) kullanılır.
 */
internal class CommandQueue(private val scope: CoroutineScope) {
    private var tail: Job? = null
    private val connecting = mutableListOf<Job>()

    /** İptal edilmemiş bir bağlanma sürüyor ya da sırada bekliyor mu? */
    val isConnecting: Boolean get() = connecting.any { it.isActive }

    /** Bağlanma: arkasından gelen [stop] ya da [connect] (`replace`) ile iptal edilebilir. */
    fun connect(replace: Boolean = false, block: suspend () -> Unit): Job {
        if (replace) cancelConnecting()
        return submit(block).also { job ->
            connecting += job
            job.invokeOnCompletion { connecting -= job }
        }
    }

    /** Kapatma: süren bağlanmayı iptal eder, kendisi yarıda kesilmez. */
    fun stop(block: suspend () -> Unit): Job {
        cancelConnecting()
        return submit { withContext(NonCancellable) { block() } }
    }

    /** İç işlerin kapatması: kullanıcının daha yeni "Bağlan"ını iptal etmez, sıraya girer. */
    fun then(block: suspend () -> Unit): Job = submit { withContext(NonCancellable) { block() } }

    private fun cancelConnecting() = connecting.toList().forEach { it.cancel() }

    private fun submit(block: suspend () -> Unit): Job {
        val previous = tail
        // UNDISPATCHED: hemen iptal edilen bir komut da öncekini bekler; aksi hâlde
        // ondan sonraki, hâlâ süren bir kapatmanın önüne geçerdi.
        return scope.launch(start = CoroutineStart.UNDISPATCHED) {
            withContext(NonCancellable) { previous?.join() }
            ensureActive()
            block()
        }.also { tail = it }
    }
}
