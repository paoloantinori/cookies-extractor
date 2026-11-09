package com.cookiesextractor.app.spike

import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/** Background executor shared by the spike driver surfaces: cached pool so one
 * hung operation cannot starve the others. */
object SpikeDriverExec {
    val executor: ExecutorService = Executors.newCachedThreadPool()

    fun execute(block: () -> Unit) {
        executor.execute(block)
    }
}
