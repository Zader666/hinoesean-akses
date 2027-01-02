version = 2

cloudstream {
    description = "Nganime - Anime Streaming Multi Provider"
    authors = listOf("HinoeSean")
    status = 1
    tvTypes = listOf(
        "Anime",
        "AnimeMovie",
        "OVA"
    )
    language = "en"
    iconUrl = "https://nganime.id/icon.png"
}

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
}
