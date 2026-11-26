package com.coderred.andclaw.proroot.installer

import java.io.File

data class TarInstallSpec(
    val assetName: String,
    val destinationDir: File,
    val permissionRootDir: File,
    val stripComponents: Int = 0,
)

