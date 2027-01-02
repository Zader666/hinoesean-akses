version = 3

cloudstream {
    description = "NontonAnimeID - Anime Sub Indo"
    authors = listOf("HinoeSean")
    status = 1
    tvTypes = listOf(
        "Anime",
        "AnimeMovie",
        "OVA"
    )
    language = "id"
    iconUrl = "https://s13.nontonanimeid.boats/favicon.ico"
}

dependencies {
    // loadLinks resolves servers/hosts in parallel with per-host
    // timeouts; coroutines is not on the compile classpath otherwise.
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
}
