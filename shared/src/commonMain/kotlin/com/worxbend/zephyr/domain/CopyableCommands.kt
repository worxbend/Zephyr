package com.worxbend.zephyr.domain

fun PlannedSdkmanCommand.copyableCommand(): String =
    when (val typed = toTypedCommand()) {
        is TypedSdkmanCommand.Install -> "sdk install ${typed.candidate} ${typed.version}"
        is TypedSdkmanCommand.Uninstall -> "sdk uninstall ${typed.candidate} ${typed.version}"
        is TypedSdkmanCommand.SetDefault -> "sdk default ${typed.candidate} ${typed.version}"
        TypedSdkmanCommand.UpdateMetadata -> "sdk update"
        TypedSdkmanCommand.SelfUpdate -> "sdk selfupdate"
    }
