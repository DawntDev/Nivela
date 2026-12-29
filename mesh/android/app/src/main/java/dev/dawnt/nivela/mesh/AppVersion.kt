package dev.dawnt.nivela.mesh

import android.content.Context

/** La versión que se instaló, tal como está en `build.gradle.kts`. */
fun Context.appVersion(): String = packageManager.getPackageInfo(packageName, 0).versionName.orEmpty()
