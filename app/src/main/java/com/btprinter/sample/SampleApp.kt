package com.btprinter.sample

import android.app.Application
import com.btprinter.PrinterManager

class SampleApp : Application() {
    /** One shared connection for every screen. */
    lateinit var printer: PrinterManager
        private set

    override fun onCreate() {
        super.onCreate()
        printer = PrinterManager(this).apply { start() }
    }
}
