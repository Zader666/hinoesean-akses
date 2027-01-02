version = 4

cloudstream {
    description = "Rebahin - Film & Series Sub Indo"
    authors = listOf("HinoeSean")
    status = 1
    tvTypes = listOf(
        "Movie",
        "TvSeries",
        "AsianDrama"
    )
    language = "id"
    iconUrl = "https://rebahin21.media/favicon.ico"
}

dependencies {
    // loadLinks uses per-embed timeouts; coroutines is not on the
    // compile classpath otherwise.
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
}
