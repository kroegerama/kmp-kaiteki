package com.kroegerama.kmp.kaiteki.compose.modifier

import androidx.compose.ui.Modifier

@Deprecated(
    message = "Compose UI provides keepScreenOn on all targets.",
    replaceWith = ReplaceWith("this.keepScreenOn()", "androidx.compose.ui.keepScreenOn"),
)
public actual fun Modifier.keepScreenOn(): Modifier = this
