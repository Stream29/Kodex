@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.stream29.kodex.agentschedule.contract

import kotlin.js.JsModule

@JsModule("@js-joda/timezone")
private external object BrowserTimeZoneRules

// Loading this module installs IANA rules into @js-joda/core before the shared cron tests run.
@OptIn(ExperimentalStdlibApi::class)
@Suppress("DEPRECATION")
@EagerInitialization
private val timeZoneRules = BrowserTimeZoneRules
