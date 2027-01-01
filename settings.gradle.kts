rootProject.name = "HinoeSeanAkses"

// Every module directory containing a build.gradle.kts is included automatically
// unless listed in "disabled". Add new providers as new folders.
val disabled = listOf<String>()

File(rootDir, ".").eachDir { dir ->
    if (!disabled.contains(dir.name) && File(dir, "build.gradle.kts").exists()) {
        include(dir.name)
    }
}

fun File.eachDir(block: (File) -> Unit) {
    listFiles()?.filter { it.isDirectory }?.forEach { block(it) }
}
