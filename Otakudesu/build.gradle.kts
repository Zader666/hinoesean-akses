version = 3

cloudstream {
    description = "Otakudesu - Anime Sub Indo"
    authors = listOf("HinoeSean")
    status = 1
    tvTypes = listOf(
        "Anime",
        "AnimeMovie",
        "OVA"
    )
    language = "id"
    iconUrl = "https://otakudesu.host/favicon.ico"
}

dependencies {
    // loadLinks resolves mirrors/hosts in parallel with per-host
    // timeouts; coroutines is not on the compile classpath otherwise.
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
}
